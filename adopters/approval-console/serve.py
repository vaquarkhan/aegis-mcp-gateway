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
"""Serve the approver console on this computer, to try it. A development convenience.

It serves the files of this folder on 127.0.0.1 and sends the security headers a real host
should send. It is not a production server: put the files behind your own web server for that.

    python serve.py                                   # http://127.0.0.1:19200
    python serve.py --port 19210
    python serve.py --admin-base https://gateway.example.org/aegis/v1

What it does and does not do:

- It listens on 127.0.0.1 only. There is no option to listen anywhere else.
- It refuses a request whose Host header is not 127.0.0.1 or localhost with this port, so a web
  page on another site cannot reach it through a DNS name that points at this computer.
- It answers GET and HEAD for .html, .css, .js and .png files of this folder. Nothing else.
- It never sees a token: the page sends the token to the gateway, not to this server.
- The gateway address comes from index.html. With --admin-base, the two lines of index.html that
  name the gateway are replaced in the copy that is served; the file on disk is not changed.

Python standard library only (Python 3.10 or newer).
"""

import argparse
import http.server
import os
import re
import sys
import urllib.parse

ROOT = os.path.dirname(os.path.abspath(__file__))
TYPES = {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".png": "image/png",
}
SEGMENT = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")
META_BASE = re.compile(r'(<meta name="aegis-admin-base" content=")([^"]*)(">)')
META_CONNECT = re.compile(r"(<meta http-equiv=\"Content-Security-Policy\" content=\"[^\"]*connect-src )([^;\"]+)(;)")


def origin_of(admin_base):
    """The origin of an admin base URL, or an error text."""
    parts = urllib.parse.urlsplit(admin_base)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        return None, "the admin base URL has to start with http:// or https:// and name a host"
    if parts.username or parts.password or parts.query or parts.fragment:
        return None, "the admin base URL has no user name, password, query or fragment"
    if not re.match(r"^[A-Za-z0-9.\-\[\]:]+$", parts.netloc):
        return None, "the admin base URL names a host the server does not accept"
    return "%s://%s" % (parts.scheme, parts.netloc), None


def policy(origin):
    """The Content-Security-Policy of the console, for one gateway origin."""
    return (
        "default-src 'none'; script-src 'self'; style-src 'self'; connect-src %s; "
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'" % origin
    )


def load_index(admin_base):
    """index.html as it is served, and the gateway origin it names."""
    with open(os.path.join(ROOT, "index.html"), "rb") as f:
        page = f.read().decode("utf-8")
    if len(META_BASE.findall(page)) != 1 or len(META_CONNECT.findall(page)) != 1:
        sys.exit("index.html does not have the two lines that name the gateway")
    if admin_base:
        origin, problem = origin_of(admin_base)
        if problem:
            sys.exit(problem)
        page = META_BASE.sub(lambda m: m.group(1) + admin_base.rstrip("/") + m.group(3), page)
        page = META_CONNECT.sub(lambda m: m.group(1) + origin + m.group(3), page)
    origin, problem = origin_of(META_BASE.search(page).group(2))
    if problem:
        sys.exit("index.html: " + problem)
    if META_CONNECT.search(page).group(2).strip() != origin:
        sys.exit("index.html: connect-src and the admin base URL name different gateways")
    return page.encode("utf-8"), origin


def make_handler(index, origin, port):
    hosts = {"127.0.0.1:%d" % port, "localhost:%d" % port}

    class Console(http.server.BaseHTTPRequestHandler):
        server_version = "aegis-console-dev"
        sys_version = ""
        protocol_version = "HTTP/1.1"

        def _send(self, status, content_type, body):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Content-Security-Policy", policy(origin))
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("X-Frame-Options", "DENY")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Cross-Origin-Opener-Policy", "same-origin")
            self.send_header("Cross-Origin-Resource-Policy", "same-origin")
            self.send_header("Permissions-Policy", "camera=(), geolocation=(), microphone=()")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def _refuse(self, status, text):
            self._send(status, "text/plain; charset=utf-8", (text + "\n").encode("utf-8"))

        def _serve(self):
            if self.headers.get("Host", "") not in hosts:
                self._refuse(421, "this server answers for 127.0.0.1 and localhost only")
                return
            path = self.path.split("?", 1)[0].split("#", 1)[0]
            if path == "/":
                self._send(200, TYPES[".html"], index)
                return
            segments = path.split("/")[1:]
            if not segments or not all(SEGMENT.match(s) for s in segments):
                self._refuse(404, "not found")
                return
            if segments == ["index.html"]:
                self._send(200, TYPES[".html"], index)
                return
            target = os.path.realpath(os.path.join(ROOT, *segments))
            content_type = TYPES.get(os.path.splitext(target)[1].lower())
            inside = os.path.commonpath([ROOT, target]) == ROOT
            if not content_type or not inside or not os.path.isfile(target):
                self._refuse(404, "not found")
                return
            with open(target, "rb") as f:
                self._send(200, content_type, f.read())

        def do_GET(self):  # noqa: N802 (http.server naming)
            self._serve()

        def do_HEAD(self):  # noqa: N802
            self._serve()

        def send_error(self, code, message=None, explain=None):  # every other method, bad requests
            self.close_connection = True
            self._refuse(405 if code == 501 else code, "not supported")

        def log_message(self, fmt, *args):
            print("console server: " + fmt % args, flush=True)

    return Console


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, default=19200)
    parser.add_argument("--admin-base", help="gateway admin base URL to serve the page for, instead of the one in index.html")
    args = parser.parse_args()
    index, origin = load_index(args.admin_base)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(index, origin, args.port))
    print("approver console on http://127.0.0.1:%d for the gateway at %s" % (args.port, origin), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
