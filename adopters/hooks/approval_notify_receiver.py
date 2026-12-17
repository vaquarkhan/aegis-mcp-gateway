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
"""Reference receiver for Aegis approval notifications (config key approval.notify).

Aegis posts a small JSON event when an approval request opens and when it is decided. This service
checks that the event really came from the gateway and is fresh, then hands it on. Here "hands it
on" means one line on stdout and, with --log, one line in a file. A real deployment replaces
deliver() with a mail, a chat message or a call to its portal.

Python standard library only.

    python approval_notify_receiver.py --port 18095 --key-env AEGIS_NOTIFY_KEY [--log events.jsonl]

What the gateway sends:

    POST <url>
    X-Aegis-Event: APPROVAL_REQUESTED | APPROVAL_DECIDED
    X-Aegis-Timestamp: <unix seconds>
    X-Aegis-Signature: sha256=<hex HMAC-SHA256 of "<timestamp>.<body>" with the shared key>

The event names the request (id, source, tool, class, resources, requester, expiry, the request id
of the originating call) and carries a deliveryId that is unique to the event. When the gateway was
configured with approval.notify.consoleUrl it also carries openUrl and, for a new request,
approveUrl and declineUrl: deep links into the reference console that name only the request id
(and an intent hint). They never carry a credential; the decision still needs the approver's own
authenticated call. The event holds no argument map and no preview. To show those, call the Aegis
admin API as the approver: GET /aegis/v1/approvals/<approvalRequestId>.

The resources are values taken from the call's arguments (and from a backend lookup when one is
configured). They are sent as they are, so the summary quotes and shortens them.

An event whose deliveryId was already taken is answered 2xx and not handed on again. That covers a
second attempt by the gateway and a captured event that somebody sends again.

A receiver answers 2xx when it has taken the event. Aegis tries twice and then gives up; a lost
event never changes the outcome of a tool call, and the request is still in the approver's queue.
"""

import argparse
import hashlib
import hmac
import json
import os
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 64 * 1024
MAX_AGE_SECONDS = 300
MAX_SEEN = 10000
MAX_SHOWN = 120
UNIX_SECONDS = re.compile(r"^[0-9]{1,12}$")


def signature(key, timestamp, body):
    """The value Aegis puts after "sha256=" for this key, timestamp and body."""
    return hmac.new(key, timestamp.encode("utf-8") + b"." + body, hashlib.sha256).hexdigest()


def verify(key, timestamp, presented, body, now=None):
    """None when the event is authentic and fresh, else a short reason."""
    if not timestamp or not presented:
        return "missing timestamp or signature"
    if not UNIX_SECONDS.match(timestamp):
        return "timestamp is not a number"
    now = time.time() if now is None else now
    if abs(now - int(timestamp)) > MAX_AGE_SECONDS:
        return "timestamp is too old or too far ahead"
    if not presented.startswith("sha256="):
        return "unknown signature scheme"
    if not hmac.compare_digest(presented[7:], signature(key, timestamp, body)):
        return "signature does not match"
    return None


def shown(value):
    """A value from the event as it may appear in a line people read: printable and bounded."""
    text = "".join(c if c.isprintable() else "?" for c in str(value))
    return text if len(text) <= MAX_SHOWN else text[:MAX_SHOWN] + "..."


class Seen:
    """The delivery ids taken in the last MAX_AGE_SECONDS, so that none is handed on twice."""

    def __init__(self):
        self.lock = threading.Lock()
        self.ids = {}

    def first_time(self, delivery_id, now=None):
        now = time.time() if now is None else now
        with self.lock:
            for old in [k for k, t in self.ids.items() if now - t > 2 * MAX_AGE_SECONDS]:
                del self.ids[old]
            if delivery_id in self.ids:
                return False
            if len(self.ids) >= MAX_SEEN:
                del self.ids[min(self.ids, key=self.ids.get)]  # only signed events get here
            self.ids[delivery_id] = now
            return True


def summary(event):
    """One line a person can read, from the fields the gateway sends."""
    who = shown(event.get("effectiveSubject") or event.get("requester") or "someone")
    what = "%s (%s)" % (shown(event.get("tool")), shown(event.get("toolClass")))
    # A resource is text a caller or a backend chose. Quoted, it cannot pass as part of the notice.
    on = ", ".join('"%s"' % shown(r) for r in (event.get("resources") or [])) or "no named resource"
    if event.get("event") == "APPROVAL_REQUESTED":
        need = event.get("approvalsNeeded")
        line = "%s asks to run %s on %s. Request %s for source %s, open until %s%s." % (
            who,
            what,
            on,
            event.get("approvalRequestId"),
            event.get("source"),
            event.get("expiresAt"),
            ", needs %s approvers" % need if need else "",
        )
        # Deep links (request id only) for mail/chat: open, or focus Approve / Decline in the console.
        approve = event.get("approveUrl")
        decline = event.get("declineUrl")
        open_url = event.get("openUrl")
        if approve and decline:
            line += " Approve: %s Decline: %s" % (approve, decline)
        elif open_url:
            line += " Open: %s" % open_url
        return line
    line = "Request %s by %s for %s on %s is %s, decided by %s." % (
        event.get("approvalRequestId"),
        who,
        what,
        on,
        event.get("status"),
        event.get("decidedBy"),
    )
    if event.get("openUrl"):
        line += " Open: %s" % event.get("openUrl")
    return line


def make_handler(key, log_path, out=sys.stdout):
    seen = Seen()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):  # noqa: N802 (name set by http.server)
            declared = self.headers.get("Content-Length") or "0"
            length = int(declared) if UNIX_SECONDS.match(declared) else 0
            if length <= 0 or length > MAX_BODY:
                return self.answer(413, "body missing or too large")
            body = self.rfile.read(length)
            problem = verify(
                key, self.headers.get("X-Aegis-Timestamp"), self.headers.get("X-Aegis-Signature"), body
            )
            if problem:
                return self.answer(401, problem)
            try:
                event = json.loads(body)
            except ValueError:
                return self.answer(400, "body is not JSON")
            if not isinstance(event, dict) or event.get("event") != self.headers.get("X-Aegis-Event"):
                return self.answer(400, "event does not match its header")
            delivery_id = event.get("deliveryId")
            if isinstance(delivery_id, str) and delivery_id and not seen.first_time(delivery_id):
                return self.answer(204, None)  # taken before: a second attempt or a replay
            deliver(event, log_path, out)
            self.answer(204, None)

        def answer(self, status, problem):
            data = b"" if problem is None else json.dumps({"error": problem}).encode("utf-8")
            self.send_response(status)
            if data:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, fmt, *args):  # quiet: deliver() is the record
            pass

    return Handler


def deliver(event, log_path, out=sys.stdout):
    """Replace this with a mail, a chat message or a call to your portal."""
    print(summary(event), file=out, flush=True)
    if log_path:
        with open(log_path, "a", encoding="utf-8") as f:
            f.write(json.dumps(event, sort_keys=True) + "\n")


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=18095)
    p.add_argument("--key-env", default="AEGIS_NOTIFY_KEY", help="environment variable holding the shared key")
    p.add_argument("--log", help="append each accepted event to this JSON-lines file")
    a = p.parse_args()
    key = os.environ.get(a.key_env, "").encode("utf-8")
    if len(key) < 32:
        sys.exit("%s must hold the shared key (at least 32 bytes), the same value the gateway reads" % a.key_env)
    server = ThreadingHTTPServer((a.host, a.port), make_handler(key, a.log))
    print("approval notification receiver on http://%s:%d" % (a.host, a.port), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
