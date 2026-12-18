# Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Stand-in backend for the latency benchmark (bench.py in this folder).

It answers the two requests the benchmark tools of aegis-latency.yaml make, with a fixed body
and no work behind it:

    GET  /jobs                 two jobs, as JSON
    POST /jobs/<id>/stop       one job, as JSON (the benchmark expects this never to be called)

It is built to be cheap and countable, not to be a server anyone should use:

  * a fixed pool of threads, each of which accepts a connection and serves it until it closes, so
    no thread is created per request;
  * it honours "Connection: close" and otherwise keeps the connection open, so a caller chooses
    how it connects;
  * it prints nothing per request;
  * it counts connections and requests and keeps the head of the last request, so the benchmark
    can read back what reached the backend and replay exactly that request:

        GET /__stats           {"connections": n, "requests": {"GET /jobs": n, ...}}
        GET /__last            the request line and headers of the last counted request

Requests to /__stats and /__last are not counted. It listens on 127.0.0.1 only and has no
authentication.

Python standard library only (Python 3.10 or newer):

    python stub_backend.py --port 19100
"""

import argparse
import json
import os
import re
import socket
import threading

JOBS = json.dumps(
    {"jobs": [{"id": "job-1", "state": "RUNNING"}, {"id": "job-2", "state": "RUNNING"}]},
    separators=(",", ":"),
).encode("utf-8")
STOP = re.compile(r"^/jobs/([A-Za-z0-9._-]{1,64})/stop$")
MAX_HEAD = 64 * 1024


class Counters:
    """What reached the backend. Internal requests (/__stats, /__last) are left out."""

    def __init__(self):
        self.lock = threading.Lock()
        self.connections = 0
        self.requests = {}
        self.last_head = b""

    def count(self, key, head, first_on_connection):
        with self.lock:
            self.requests[key] = self.requests.get(key, 0) + 1
            self.last_head = head
            if first_on_connection:
                self.connections += 1

    def snapshot(self):
        with self.lock:
            return {"connections": self.connections, "requests": dict(self.requests)}


def response(status, reason, body, content_type, close):
    head = "HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n" % (
        status,
        reason,
        content_type,
        len(body),
    )
    if close:
        head += "Connection: close\r\n"
    return head.encode("ascii") + b"\r\n" + body


def serve_connection(conn, counters):
    """Serves requests on one connection until the peer closes it or asks for it to be closed."""
    # The socket stays blocking, with no Python timeout. A Python timeout turns every receive into
    # a select() followed by a receive, which is slower and, on Windows, less regular.
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    buffered = b""
    counted_connection = False
    while True:
        while b"\r\n\r\n" not in buffered:
            if len(buffered) > MAX_HEAD:
                return
            chunk = conn.recv(65536)
            if not chunk:
                return
            buffered += chunk
        head, _, buffered = buffered.partition(b"\r\n\r\n")
        lines = head.decode("iso-8859-1").split("\r\n")
        parts = lines[0].split(" ")
        if len(parts) != 3:
            return
        method, path, version = parts
        headers = {}
        for line in lines[1:]:
            name, _, value = line.partition(":")
            headers[name.strip().lower()] = value.strip()
        length = int(headers.get("content-length") or 0)
        while len(buffered) < length:
            chunk = conn.recv(65536)
            if not chunk:
                return
            buffered += chunk
        buffered = buffered[length:]
        close = version == "HTTP/1.0" or "close" in headers.get("connection", "").lower()

        if method == "GET" and path == "/__stats":
            body = json.dumps(counters.snapshot()).encode("utf-8")
            out = response(200, "OK", body, "application/json", close)
        elif method == "GET" and path == "/__last":
            with counters.lock:
                body = counters.last_head
            out = response(200, "OK", body, "text/plain", close)
        else:
            counters.count(method + " " + path, head, not counted_connection)
            counted_connection = True
            if method == "GET" and path == "/jobs":
                out = response(200, "OK", JOBS, "application/json", close)
            elif method == "POST" and STOP.match(path):
                job = STOP.match(path).group(1)
                body = json.dumps({"id": job, "state": "STOPPED"}).encode("utf-8")
                out = response(200, "OK", body, "application/json", close)
            else:
                out = response(404, "Not Found", b'{"error":"not found"}', "application/json", close)
        conn.sendall(out)
        if close:
            return


def acceptor(listener, counters):
    while True:
        try:
            conn, _ = listener.accept()
        except OSError:
            return
        try:
            serve_connection(conn, counters)
        except (OSError, ValueError):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument(
        "--threads",
        type=int,
        default=32,
        help="connections served at the same time (default 32)",
    )
    args = parser.parse_args()
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    if os.name != "nt":
        # bench.py starts a new backend on the same port for every run. Outside Windows the port
        # cannot be bound again while closed connections of the previous backend are still in
        # TIME_WAIT, unless the listener asks for it. On Windows the option means something else
        # (two listeners on one port), so it is left out there.
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(("127.0.0.1", args.port))
    listener.listen(256)
    counters = Counters()
    threads = [
        threading.Thread(target=acceptor, args=(listener, counters), daemon=True)
        for _ in range(args.threads)
    ]
    for thread in threads:
        thread.start()
    print("stand-in backend listening on http://127.0.0.1:%d" % args.port, flush=True)
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        pass
    finally:
        listener.close()


if __name__ == "__main__":
    main()
