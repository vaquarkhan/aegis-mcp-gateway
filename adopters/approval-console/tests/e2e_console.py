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
"""End-to-end test of the approver console against a real gateway. Loopback only.

It starts four processes: the demo backend (demo/demo_backend.py), the gateway jar with
demo/aegis-console-demo.yaml, the console server (serve.py), and the gateway jar a second time
with tests/aegis-console-refusals.yaml. A requester then opens approval requests through the MCP
endpoint, and the script makes every call the console makes, the way a browser makes them: a
real CORS preflight first, then the call with the console's Origin header and the approver's own
token. Each check asserts the status and the parts of the body that console.js reads.

The second gateway gives the answers the demo configuration cannot: a grant refused for a quorum
and for a call that names no resource, a grant that runs out of time, a 429 with Retry-After, a
caller who approves some sources only, and a delegated identity that reads a queue.

    python e2e_console.py --jar ../../../aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar

Options:

    --node <node>    also feed the recorded answers of the gateway to console.js (check_recorded.js)
    --edge <msedge>  also run the two browser checks (selftest.html, corscheck.html) in headless
                     Edge or Chrome and read their result from the page
    --work <dir>     where logs, the journals and the recorded answers go (default: a temp folder)
    --console-port, --gateway-port, --backend-port, --second-port
                     other ports than 19200 to 19203
    --keep           keep the work folder

Every token and key is random, made at run time and passed to the processes in the environment.
Nothing secret is written to a file. Exit status 0 when every check passed; each check prints
PASS or FAIL with the evidence.
"""

import argparse
import calendar
import http.client
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
CONSOLE = os.path.dirname(HERE)
PROTOCOL = "2026-07-28"
DECISION = "io.github.vaquarkhan.aegis/decision"
# The ports written in demo/aegis-console-demo.yaml, index.html and tests/aegis-console-refusals.yaml.
DEFAULT_PORTS = {"console": 19200, "gateway": 19201, "backend": 19202, "second": 19203}
GRANT_REASONS = {
    "class": "grants are not allowed for DESTRUCTIVE calls",
    "quorum": "a request that needs a quorum cannot be answered with a grant",
    "resource": "a grant needs a call that names a resource; this one does not",
}
REQUEST_ID = re.compile(r"^apr_[0-9a-f]{32}$")
GRANT_ID = re.compile(r"^grt_[0-9a-f]{32}$")
INSTANT = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$")
SECRET_NAMES = ("AEGIS_APPROVAL_KEY", "AEGIS_MCP_TOKEN", "AEGIS_APPROVER_TOKEN", "AEGIS_SECOND_APPROVER_TOKEN",
                "AEGIS_OPERATOR_TOKEN")


def instant(value):
    """Seconds since the epoch for an instant as the gateway writes it, or None."""
    m = re.match(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(\.\d+)?Z$", str(value))
    if not m:
        return None
    return calendar.timegm(time.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S")) + float(m.group(2) or 0)


def port_free(port):
    s = socket.socket()
    try:
        s.bind(("127.0.0.1", port))
        return True
    except OSError:
        return False
    finally:
        s.close()


class Answer:
    def __init__(self, status, headers, text):
        self.status = status
        self.headers = headers
        self.text = text
        try:
            self.body = json.loads(text) if text else None
        except ValueError:
            self.body = None

    @property
    def error(self):
        return self.body.get("error") if isinstance(self.body, dict) else None

    def brief(self):
        return "HTTP %s %s" % (self.status, self.text[:300])


def http_call(port, method, path, headers=None, body=None, host=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    try:
        conn.putrequest(method, path, skip_host=host is not None)
        if host is not None:
            conn.putheader("Host", host)
        data = body.encode("utf-8") if isinstance(body, str) else body
        for k, v in (headers or {}).items():
            conn.putheader(k, v)
        if data is not None:
            conn.putheader("Content-Length", str(len(data)))
        conn.endheaders(data)
        r = conn.getresponse()
        text = r.read().decode("utf-8", "replace")
        return Answer(r.status, {k.lower(): v for k, v in r.getheaders()}, text)
    finally:
        conn.close()


class Run:
    def __init__(self, args):
        self.args = args
        self.ports = {"console": args.console_port, "gateway": args.gateway_port, "backend": args.backend_port}
        # The second gateway is started by the end-to-end test only, not by demo/run_demo.py.
        self.second = getattr(args, "second_port", DEFAULT_PORTS["second"])
        self.origin = "http://127.0.0.1:%d" % self.ports["console"]
        self.admin_base = "http://127.0.0.1:%d/aegis/v1" % self.ports["gateway"]
        self.work = os.path.abspath(args.work) if args.work else tempfile.mkdtemp(prefix="aegis-console-e2e-")
        os.makedirs(self.work, exist_ok=True)
        self.procs = []
        self.failures = 0
        self.checks = 0
        self.preflights = 0
        self.preflight_failures = []
        self.recorded = {}
        self.env = dict(os.environ, PYTHONUNBUFFERED="1", PYTHONUTF8="1")
        for name in SECRET_NAMES:
            self.env[name] = secrets.token_hex(32)
        self.fiona = self.env["AEGIS_APPROVER_TOKEN"]
        self.gary = self.env["AEGIS_SECOND_APPROVER_TOKEN"]
        self.dana = self.env["AEGIS_OPERATOR_TOKEN"]
        self.litellm = self.env["AEGIS_MCP_TOKEN"]

    # ---------------------------------------------------------------- plumbing

    def check(self, label, ok, evidence=""):
        self.checks += 1
        if not ok:
            self.failures += 1
        text = evidence if isinstance(evidence, str) else json.dumps(evidence, sort_keys=True)
        for secret in (self.env[n] for n in SECRET_NAMES):
            text = text.replace(secret, "<secret>")
        print("%s %s%s" % ("PASS" if ok else "FAIL", label, (": " + text[:500]) if text and not ok else ""))
        sys.stdout.flush()

    def start(self, name, cmd, ready_port, ready_path, seconds, cwd=None):
        log = open(os.path.join(self.work, name + ".log"), "wb")
        proc = subprocess.Popen(cmd, env=self.env, cwd=cwd or self.work, stdout=log, stderr=subprocess.STDOUT)
        self.procs.append((name, proc, log))
        with open(os.path.join(self.work, "pids.txt"), "a", encoding="utf-8") as f:
            f.write("%s %d\n" % (name, proc.pid))
        print("started %s, process id %d" % (name, proc.pid))
        deadline = time.time() + seconds
        while time.time() < deadline:
            if proc.poll() is not None:
                raise RuntimeError("%s exited with %s before it was ready; see %s.log" % (name, proc.returncode, name))
            try:
                if http_call(ready_port, "GET", ready_path).status == 200:
                    return proc
            except OSError:
                pass
            time.sleep(0.3)
        raise RuntimeError("%s was not ready within %ss; see %s.log" % (name, seconds, name))

    def stop(self):
        for name, proc, log in reversed(self.procs):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(15)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(15)
            log.close()
            print("stopped %s, process id %d" % (name, proc.pid))
        deadline = time.time() + 10
        ports = list(self.ports.values()) + [self.second]
        busy = [p for p in ports if not port_free(p)]
        while busy and time.time() < deadline:
            time.sleep(0.3)
            busy = [p for p in ports if not port_free(p)]
        self.check("the ports are free again", not busy, "still in use: %s" % busy)

    def backend_log(self):
        with open(os.path.join(self.work, "backend.log"), "rb") as f:
            return f.read().decode("utf-8", "replace")

    def config(self, source=None):
        """A copy of a gateway configuration in the work folder, with the ports of this run."""
        source = source or os.path.join(CONSOLE, "demo", "aegis-console-demo.yaml")
        with open(source, encoding="utf-8") as f:
            text = f.read()
        ports = dict(self.ports, second=self.second)
        for name, default in DEFAULT_PORTS.items():
            if ports[name] != default:
                text = text.replace("127.0.0.1:%d" % default, "127.0.0.1:%d" % ports[name])
                text = text.replace("port: %d}" % default, "port: %d}" % ports[name])
        path = os.path.join(self.work, os.path.basename(source))
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        return path

    # ---------------------------------------------------------------- the calls

    def mcp(self, token, tool, arguments, extra=None, port=None):
        """One tools/call as a requester. Returns the Aegis decision block and the text."""
        body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                "params": {"name": tool, "arguments": arguments,
                           "_meta": {"io.modelcontextprotocol/protocolVersion": PROTOCOL,
                                     "io.modelcontextprotocol/clientCapabilities": {}}}}
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                   "MCP-Protocol-Version": PROTOCOL, "Mcp-Method": "tools/call", "Mcp-Name": tool}
        headers.update(extra or {})
        a = http_call(port or self.ports["gateway"], "POST", "/mcp", headers, json.dumps(body))
        result = (a.body or {}).get("result") or {}
        decision = dict((result.get("_meta") or {}).get(DECISION) or {})
        decision["http"] = a.status
        decision["text"] = " ".join(c.get("text", "") for c in result.get("content", []) if isinstance(c, dict))
        if a.status != 200:
            decision["error"] = a.error
            decision["cors"] = a.headers.get("access-control-allow-origin")
        return decision

    def preflight(self, method, path, with_body, origin=None, port=None, base="/aegis/v1"):
        """The OPTIONS request a browser sends before a call with an Authorization header."""
        wanted = "authorization,content-type" if with_body else "authorization"
        return http_call(port or self.ports["gateway"], "OPTIONS", base + path, {
            "Origin": origin or self.origin,
            "Access-Control-Request-Method": method,
            "Access-Control-Request-Headers": wanted,
        })

    def console(self, method, path, token, body=None, record=None, port=None):
        """One call as console.js makes it: preflight, then Origin, Authorization and, for a grant, JSON."""
        pre = self.preflight(method, path, body is not None, port=port)
        self.preflights += 1
        allowed = [h.strip().lower() for h in pre.headers.get("access-control-allow-headers", "").split(",")]
        methods = [m.strip().upper() for m in pre.headers.get("access-control-allow-methods", "").split(",")]
        if not (pre.status == 204 and pre.headers.get("access-control-allow-origin") == self.origin
                and method in methods and "authorization" in allowed
                and (body is None or "content-type" in allowed)):
            self.preflight_failures.append("%s %s -> %s %s" % (method, path, pre.status, pre.headers))
        headers = {"Origin": self.origin, "Authorization": "Bearer " + token, "Accept": "application/json"}
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body)
        a = http_call(port or self.ports["gateway"], method, "/aegis/v1" + path, headers, data)
        if a.headers.get("access-control-allow-origin") != self.origin:
            self.preflight_failures.append("%s %s answered without Access-Control-Allow-Origin" % (method, path))
        if record:
            self.record(record, a)
        return a

    def record(self, name, a):
        """Keeps an answer for check_recorded.js: what a page can read of it."""
        self.recorded[name] = {"status": a.status, "body": a.body, "retryAfter": a.headers.get("retry-after")}

    def acting(self, method, path, user_headers, port=None, record=None):
        """A call by the client that acts for a user. The identity headers are not among the headers
        the CORS settings allow, so this is a portal back end and not a page: no preflight."""
        headers = {"Origin": self.origin, "Authorization": "Bearer " + self.litellm, "Accept": "application/json"}
        headers.update(user_headers)
        a = http_call(port or self.ports["gateway"], method, "/aegis/v1" + path, headers)
        if record:
            self.record(record, a)
        return a

    # ---------------------------------------------------------------- the checks

    def check_console_server(self):
        p = self.ports["console"]
        policy = ("default-src 'none'; script-src 'self'; style-src 'self'; connect-src http://127.0.0.1:%d; "
                  "base-uri 'none'; form-action 'none'; frame-ancestors 'none'" % self.ports["gateway"])
        a = http_call(p, "GET", "/")
        self.check("console server: the page is served with the full policy as a header",
                   a.status == 200 and a.headers.get("content-security-policy") == policy, a.headers)
        self.check("console server: the page names the same gateway in its own policy and in the admin base URL",
                   ("connect-src http://127.0.0.1:%d;" % self.ports["gateway"]) in a.text
                   and ('<meta name="aegis-admin-base" content="%s">' % self.admin_base) in a.text)
        self.check("console server: hardening headers",
                   a.headers.get("x-content-type-options") == "nosniff" and a.headers.get("x-frame-options") == "DENY"
                   and a.headers.get("referrer-policy") == "no-referrer" and a.headers.get("cache-control") == "no-store"
                   and a.headers.get("cross-origin-opener-policy") == "same-origin"
                   and "python" not in a.headers.get("server", "").lower(), a.headers)
        for path, kind in (("/console.js", "text/javascript"), ("/console.css", "text/css"), ("/demo.js", "text/javascript"),
                           ("/tests/selftest.html", "text/html"), ("/index.html", "text/html")):
            a = http_call(p, "GET", path)
            self.check("console server: %s is served as %s" % (path, kind),
                       a.status == 200 and a.headers.get("content-type", "").startswith(kind)
                       and a.headers.get("content-security-policy") == policy, a.brief())
        for path in ("/serve.py", "/README.md", "/demo/aegis-console-demo.yaml", "/tests/e2e_console.py", "/../serve.py",
                     "/..%2fserve.py", "/%2e%2e/serve.py", "/tests/", "/.git/config", "/tests/../serve.py",
                     "/console.js/", "/C:/Windows/win.ini"):
            a = http_call(p, "GET", path)
            self.check("console server: %s is not served" % path, a.status == 404, a.brief())
        a = http_call(p, "GET", "/", host="console.example.org")
        self.check("console server: another Host is refused", a.status == 421, a.brief())
        a = http_call(p, "GET", "/", host="127.0.0.1:%d" % (p + 1))
        self.check("console server: another port in Host is refused", a.status == 421, a.brief())
        a = http_call(p, "GET", "/", host="localhost:%d" % p)
        self.check("console server: localhost is accepted", a.status == 200, a.brief())
        a = http_call(p, "POST", "/", {"Content-Type": "application/x-www-form-urlencoded"}, "token=abc")
        self.check("console server: a POST is refused", a.status == 405, a.brief())
        a = http_call(p, "HEAD", "/console.js")
        self.check("console server: HEAD has headers and no body", a.status == 200 and a.text == "", a.brief())

    def check_cors(self):
        for method, with_body in (("GET", False), ("POST", False), ("POST", True)):
            a = self.preflight(method, "/approvals", with_body)
            self.check("preflight %s%s from the console origin is accepted" % (method, " with a JSON body" if with_body else ""),
                       a.status == 204 and a.headers.get("access-control-allow-origin") == self.origin
                       and "origin" in a.headers.get("vary", "").lower()
                       and a.headers.get("access-control-allow-credentials") is None, a.headers)
        a = self.preflight("GET", "/approvals", False, origin="http://127.0.0.1:%d" % (self.ports["console"] + 40))
        self.check("preflight from another origin is refused and names no allowed origin",
                   a.status == 403 and "access-control-allow-origin" not in a.headers, a.headers)
        a = self.preflight("DELETE", "/approvals", False)
        self.check("preflight for a method the console does not use is refused", a.status == 403, a.brief())
        a = http_call(self.ports["gateway"], "OPTIONS", "/aegis/v1/approvals", {
            "Origin": self.origin, "Access-Control-Request-Method": "GET",
            "Access-Control-Request-Headers": "authorization,x-other"})
        self.check("preflight for a header the console does not send is refused", a.status == 403, a.brief())
        a = http_call(self.ports["gateway"], "GET", "/aegis/v1/approvals", {
            "Origin": "http://127.0.0.1:%d" % (self.ports["console"] + 40), "Authorization": "Bearer " + self.fiona})
        self.check("a call from another origin is refused even with a good token",
                   a.status == 403 and a.error == "origin not allowed" and "access-control-allow-origin" not in a.headers,
                   a.brief())
        a = http_call(self.ports["gateway"], "GET", "/aegis/v1/approvals", {"Authorization": "Bearer " + self.fiona})
        self.check("a script without an Origin header still works (curl, a portal back end)", a.status == 200, a.brief())

    def check_mcp_route_refuses_the_console(self, port, label):
        """host.cors.routes: [admin]. The console origin is a browser origin on the admin route only."""
        stranger = "http://127.0.0.1:%d" % (self.ports["console"] + 40)
        for method, with_body in (("POST", True), ("GET", False)):
            a = self.preflight(method, "", with_body, port=port, base="/mcp")
            b = self.preflight(method, "", with_body, origin=stranger, port=port, base="/mcp")
            self.check("%s: preflight %s for the MCP route from the console origin is refused, like a stranger's" % (label, method),
                       a.status == 403 and a.error == "CORS preflight not allowed"
                       and not any(k.startswith("access-control-") for k in a.headers)
                       and (b.status, b.text) == (a.status, a.text), a.brief() + " " + str(a.headers))
        before = self.backend_log()
        tool = "demo_get_job"
        for name, token in (("a good token", self.dana), ("no token", "")):
            d = self.mcp(token, tool, {"jobId": "job-1"}, {"Origin": self.origin}, port=port)
            self.check("%s: an MCP call from the console origin with %s is refused before the credential is read" % (label, name),
                       d.get("http") == 403 and d.get("error") == "origin not allowed" and d.get("cors") is None, d)
        d = self.mcp(self.dana, tool, {"jobId": "job-1"}, {"Origin": stranger}, port=port)
        self.check("%s: it is the answer any other origin gets" % label,
                   d.get("http") == 403 and d.get("error") == "origin not allowed" and d.get("cors") is None, d)
        self.check("%s: none of these calls reached the backend" % label, self.backend_log() == before)
        d = self.mcp(self.dana, tool, {"jobId": "job-1"}, port=port)
        self.check("%s: an MCP client that sends no Origin header is served" % label,
                   d.get("outcome") == "ALLOWED" and "orders-enrichment" in d.get("text", ""), d)
        a = http_call(port, "GET", "/healthz", {"Origin": self.origin})
        self.check("%s: the health path sends no CORS header" % label,
                   a.status == 200 and not any(k.startswith("access-control-") for k in a.headers), a.headers)
        a = self.preflight("GET", "/whoami", False, port=port)
        self.check("%s: the admin route still accepts the console origin" % label,
                   a.status == 204 and a.headers.get("access-control-allow-origin") == self.origin, a.headers)

    def check_whoami(self):
        expect = {"actor": "fiona", "effectiveSubject": "fiona", "delegated": False, "approvesAllSources": False,
                  "approvesSources": ["demo"]}
        a = self.console("GET", "/whoami", self.fiona, record="whoami")
        self.check("whoami: an approver gets her own name and the sources she approves, and nothing else",
                   a.status == 200 and a.body == expect and a.headers.get("cache-control") == "no-store", a.brief())
        a = self.console("GET", "/whoami", self.dana, record="whoami-requester")
        self.check("whoami: the operator who is also on the committee", a.status == 200 and a.body == dict(expect, actor="dana",
                   effectiveSubject="dana"), a.brief())
        a = self.console("GET", "/whoami", self.litellm, record="whoami-nobody")
        self.check("whoami: a caller who approves nothing gets 200 with false and an empty list",
                   a.status == 200 and a.body == dict(expect, actor="litellm", effectiveSubject="litellm", approvesSources=[]),
                   a.brief())
        a = self.acting("GET", "/whoami", {"X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo"}, record="whoami-delegated")
        self.check("whoami: an identity asserted by a client is delegated",
                   a.status == 200 and a.body == dict(expect, actor="litellm", effectiveSubject="alice", delegated=True,
                                                      approvesSources=[]), a.brief())
        a = self.console("GET", "/whoami", "x" * 48)
        self.check("whoami: a bad token: 401", a.status == 401 and a.error == "authentication required", a.brief())
        a = self.console("POST", "/whoami", self.fiona)
        self.check("whoami: any other method: 404", a.status == 404 and a.error == "not found", a.brief())
        a = http_call(self.ports["gateway"], "GET", "/aegis/v1/whoami", {
            "Origin": "http://127.0.0.1:%d" % (self.ports["console"] + 40), "Authorization": "Bearer " + self.fiona})
        self.check("whoami: another origin: 403 without a CORS header",
                   a.status == 403 and a.error == "origin not allowed" and "access-control-allow-origin" not in a.headers,
                   a.brief())
        self.check("whoami: the answer carries no serverTime", "serverTime" not in (self.recorded["whoami"]["body"] or {}))

    def open_requests(self):
        """Four held calls: one through a client that acts for a user, three by an operator."""
        self.rid = str(uuid.uuid4())
        alice = {"X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo", "X-Request-Id": self.rid}
        made = [
            ("A", self.mcp(self.litellm, "demo_stop_job", {"jobId": "job-1"}, alice)),
            ("B", self.mcp(self.dana, "demo_stop_job", {"jobId": "job-2"})),
            ("C", self.mcp(self.dana, "demo_delete_job", {"jobId": "job-3"})),
            ("D", self.mcp(self.dana, "demo_stop_job", {"jobId": "job-4"})),
        ]
        self.ids = {}
        for name, d in made:
            ok = d.get("code") == "APPROVAL_REQUIRED" and REQUEST_ID.match(d.get("approvalRequestId") or "") is not None
            self.check("requester: call %s is held and names an approval request" % name, ok, d)
            self.ids[name] = d.get("approvalRequestId") or ""
            time.sleep(0.05)
        log = self.backend_log()
        self.check("nothing has been written to the backend yet", "POST " not in log and "DELETE " not in log, log)

    def check_request_shape(self, label, r):
        problems = []
        if not (isinstance(r, dict) and REQUEST_ID.match(str(r.get("id", "")))):
            problems.append("id")
        for key in ("status", "actor", "effectiveSubject", "issuer", "tool", "toolClass", "source", "argsDigest", "binding",
                    "createdAt", "expiresAt"):
            if not isinstance((r or {}).get(key), str) or not r.get(key):
                problems.append(key)
        for key in ("actorChain", "resources"):
            v = (r or {}).get(key)
            if not isinstance(v, list) or not all(isinstance(x, str) for x in v):
                problems.append(key)
        for key in ("createdAt", "expiresAt"):
            if not INSTANT.match(str((r or {}).get(key, ""))):
                problems.append(key + " format")
        if not isinstance(((r or {}).get("evidence") or {}).get("arguments"), dict):
            problems.append("evidence.arguments")
        for key in ("token", "caller", "receipt", "grantScope"):
            if key in (r or {}):
                problems.append("must not have " + key)
        self.check("%s: has the fields console.js reads, and no token or receipt" % label, not problems, problems)

    def check_queue(self):
        a = self.console("GET", "/approvals", self.fiona, record="list")
        pending = (a.body or {}).get("pending")
        self.check("list: 200 with a pending array, JSON, not cacheable",
                   a.status == 200 and isinstance(pending, list)
                   and a.headers.get("content-type", "").startswith("application/json")
                   and a.headers.get("cache-control") == "no-store", a.brief())
        exposed = [h.strip().lower() for h in a.headers.get("access-control-expose-headers", "").split(",")]
        self.check("list: Retry-After is exposed to the page, and Date no longer has to be", exposed == ["retry-after"], a.headers)
        self.check_server_time("list", a)
        pending = pending or []
        self.check("list: the four requests, oldest first",
                   [r.get("id") for r in pending] == [self.ids[k] for k in "ABCD"]
                   and [r.get("createdAt") for r in pending] == sorted(r.get("createdAt") for r in pending)
                   and "truncated" not in a.body, [r.get("id") for r in pending])
        for r in pending:
            self.check_request_shape("list entry %s" % r.get("tool"), r)
        by_id = {r.get("id"): r for r in pending}
        ra = by_id.get(self.ids["A"], {})
        self.check("list: who asked and for whom (a client acting for alice)",
                   ra.get("actor") == "litellm" and ra.get("effectiveSubject") == "alice" and ra.get("actorChain") == ["litellm"],
                   ra)
        self.check("list: the request id of the originating call", ra.get("correlationId") == self.rid, ra)
        self.check("list: the resources carry the id and the looked-up name",
                   ra.get("resources") == ["demo:job:job-1", "demo:job-name:orders-enrichment"], ra.get("resources"))
        self.check("list: resolvedResources names the looked-up name, and only that",
                   all(r.get("resolvedResources") == [r.get("resources", ["", ""])[1]]
                       and r["resolvedResources"][0].startswith("demo:job-name:") for r in pending),
                   [r.get("resolvedResources") for r in pending])
        self.check("list: grantable gives the limits of a MUTATE request to a reader who could decide it",
                   all(by_id.get(self.ids[k], {}).get("grantable") == {"allowed": True, "maxTtlSeconds": 3600, "maxUses": 5}
                       for k in "ABD"), [r.get("grantable") for r in pending])
        self.check("list: the arguments as the backend would receive them",
                   (ra.get("evidence") or {}).get("arguments") == {"jobId": "job-1"} and "preview" not in ra.get("evidence", {}),
                   ra.get("evidence"))
        rb = by_id.get(self.ids["B"], {})
        self.check("list: a direct requester has an empty chain and no request id",
                   rb.get("actor") == "dana" and rb.get("effectiveSubject") == "dana" and rb.get("actorChain") == []
                   and "correlationId" not in rb and "approvalsNeeded" not in rb, rb)
        rc = by_id.get(self.ids["C"], {})
        preview = (rc.get("evidence") or {}).get("preview")
        self.check("list: the DESTRUCTIVE request has the class, the gateway's preview and the quorum",
                   rc.get("toolClass") == "DESTRUCTIVE" and isinstance(preview, dict) and rc.get("receiptOrigin") == "gateway"
                   and rc.get("approvalsNeeded") == 2 and rc.get("approvers") == []
                   and "nightly-report" in json.dumps(preview), rc)
        self.check("list: grantable says why the DESTRUCTIVE request cannot be granted",
                   rc.get("grantable") == {"allowed": False, "reason": GRANT_REASONS["class"]}, rc.get("grantable"))
        a = self.console("GET", "/approvals", self.dana, record="list-requester")
        mine = {r.get("id"): r for r in (a.body or {}).get("pending", [])}
        self.check("list: the requester is not told whether her own requests can be granted, and is told for the others",
                   a.status == 200 and all("grantable" not in mine.get(self.ids[k], {"grantable": 1}) for k in "BCD")
                   and mine.get(self.ids["A"], {}).get("grantable", {}).get("allowed") is True,
                   {k: mine.get(self.ids[k], {}).get("grantable") for k in "ABCD"})

        a = self.console("GET", "/approvals/source/demo", self.fiona)
        self.check("list by source: the same four", a.status == 200
                   and [r.get("id") for r in (a.body or {}).get("pending", [])] == [self.ids[k] for k in "ABCD"], a.brief())
        a = self.console("GET", "/approvals/source/other", self.fiona)
        self.check("list by source: a source the approver does not cover",
                   a.status == 403 and a.error == "caller is not an approver for this source", a.brief())
        a = self.console("GET", "/approvals", self.litellm, record="list-not-approver")
        self.check("list: a caller who approves nothing", a.status == 403 and a.error == "caller is not in an approver group",
                   a.brief())

        a = self.console("GET", "/approvals/" + self.ids["C"], self.fiona, record="read")
        self.check("read: 200 with the same request", a.status == 200 and (a.body or {}).get("id") == self.ids["C"]
                   and (a.body or {}).get("status") == "PENDING", a.brief())
        self.check_request_shape("read", a.body)
        self.check_server_time("read", a)
        self.check("read: the same grantable and resolvedResources as in the list",
                   (a.body or {}).get("grantable") == rc.get("grantable")
                   and (a.body or {}).get("resolvedResources") == rc.get("resolvedResources"), a.brief())
        a = self.console("GET", "/approvals/" + self.ids["B"], self.dana)
        self.check("read: the requester reads her own request without grantable",
                   a.status == 200 and "grantable" not in (a.body or {"grantable": 1}) and "serverTime" in (a.body or {}),
                   a.brief())
        a = self.console("GET", "/approvals/apr_" + "0" * 32, self.fiona, record="read-unknown")
        self.check("read: an unknown id", a.status == 404 and a.error == "approval request not found or expired", a.brief())
        a = self.console("GET", "/nothing-here", self.fiona, record="no-route")
        self.check("any other path", a.status == 404 and a.error == "not found", a.brief())

    def check_server_time(self, label, a):
        """serverTime: an instant in the format of createdAt, and the clock of this computer."""
        value = (a.body or {}).get("serverTime")
        at = instant(value) if isinstance(value, str) else None
        skew = None if at is None else abs(time.time() - at)
        self.check("%s: serverTime is the gateway's clock, written like createdAt" % label, skew is not None and skew < 5,
                   "serverTime=%r skew=%s" % (value, skew))

    def check_auth(self):
        a = self.console("GET", "/approvals", "x" * 48, record="bad-token")
        self.check("bad token: 401 that the page can read, with a challenge",
                   a.status == 401 and a.error == "authentication required"
                   and a.headers.get("access-control-allow-origin") == self.origin
                   and "bearer" in a.headers.get("www-authenticate", "").lower(), a.brief())
        a = self.console("POST", "/approvals/%s/approve" % self.ids["A"], "x" * 48)
        self.check("bad token on a decision: 401 and nothing decided", a.status == 401, a.brief())
        a = http_call(self.ports["gateway"], "GET", "/aegis/v1/approvals", {"Origin": self.origin})
        self.check("no credential: 401", a.status == 401 and a.error == "authentication required", a.brief())

    def check_decisions(self):
        a = self.console("POST", "/approvals/%s/approve" % self.ids["B"], self.dana, record="approve-own")
        self.check("approve as the requester: 403, separation of duties",
                   a.status == 403 and a.error == "separation of duties: a requester cannot approve their own request", a.brief())
        a = self.console("POST", "/approvals/%s/grant" % self.ids["B"], self.dana, {"ttlSeconds": 600, "maxUses": 2})
        self.check("grant as the requester: 403, separation of duties",
                   a.status == 403 and a.error == "separation of duties: a requester cannot approve their own request", a.brief())
        a = http_call(self.ports["gateway"], "POST", "/aegis/v1/approvals/%s/approve" % self.ids["A"], {
            "Origin": self.origin, "Authorization": "Bearer " + self.litellm,
            "X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo"})
        self.check("approve as the client acting for the requester: 403",
                   a.status == 403 and a.error == "caller is not in an approver group", a.brief())

        a = self.console("POST", "/approvals/%s/approve" % self.ids["A"], self.fiona, record="approve")
        b = a.body or {}
        self.check("approve as an approver: 200, APPROVED, decided by fiona, no token",
                   a.status == 200 and b.get("status") == "APPROVED" and b.get("decidedBy") == "fiona"
                   and INSTANT.match(str(b.get("decidedAt"))) and INSTANT.match(str(b.get("tokenExpiresAt")))
                   and "token" not in b and b.get("id") == self.ids["A"], a.brief())
        self.check("approve: the answer of a decision has resolvedResources and neither grantable nor serverTime",
                   b.get("resolvedResources") == ["demo:job-name:orders-enrichment"] and "grantable" not in b
                   and "serverTime" not in b, a.brief())
        a = self.console("POST", "/approvals/%s/approve" % self.ids["A"], self.fiona, record="approve-again")
        self.check("approve a decided request: 409", a.status == 409 and a.error == "approval request was already decided", a.brief())
        a = self.console("POST", "/approvals/%s/deny" % self.ids["A"], self.gary)
        self.check("decline a decided request: 409", a.status == 409 and a.error == "approval request was already decided", a.brief())

        a = self.console("POST", "/approvals/%s/approve" % self.ids["C"], self.fiona, record="quorum-first")
        b = a.body or {}
        self.check("quorum: the first approval answers 200 and still PENDING, 1 of 2",
                   a.status == 200 and b.get("status") == "PENDING" and b.get("approvalsNeeded") == 2
                   and b.get("approvers") == ["fiona"] and "decidedBy" not in b and "token" not in b, a.brief())
        self.check("quorum: the answer of the first approval carries no grantable although the request is still pending",
                   "grantable" not in b and "serverTime" not in b, a.brief())
        a = self.console("GET", "/approvals", self.gary)
        seen = {r.get("id"): r for r in (a.body or {}).get("pending", [])}
        self.check("quorum: the next approver sees who has approved",
                   seen.get(self.ids["C"], {}).get("approvers") == ["fiona"] and self.ids["A"] not in seen, a.brief())
        a = self.console("POST", "/approvals/%s/approve" % self.ids["C"], self.fiona, record="quorum-repeat")
        self.check("quorum: the same approver again: 409",
                   a.status == 409 and a.error == "this approver has already approved this request", a.brief())
        a = self.console("POST", "/approvals/%s/grant" % self.ids["C"], self.gary, {"ttlSeconds": 600, "maxUses": 2},
                         record="grant-destructive")
        self.check("quorum: a grant is refused for the DESTRUCTIVE request",
                   a.status == 409 and a.error == "grants are not allowed for DESTRUCTIVE calls", a.brief())
        a = self.console("POST", "/approvals/%s/approve" % self.ids["C"], self.gary, record="quorum-last")
        b = a.body or {}
        self.check("quorum: the second approver completes it",
                   a.status == 200 and b.get("status") == "APPROVED" and b.get("approvers") == ["fiona", "gary"]
                   and b.get("decidedBy") == "fiona,gary" and b.get("approvalsNeeded") == 2 and "token" not in b, a.brief())

        a = self.console("POST", "/approvals/%s/deny" % self.ids["D"], self.fiona, record="deny")
        b = a.body or {}
        self.check("decline: 200, DENIED, decided by fiona",
                   a.status == 200 and b.get("status") == "DENIED" and b.get("decidedBy") == "fiona"
                   and INSTANT.match(str(b.get("decidedAt"))) and "token" not in b and "tokenExpiresAt" not in b, a.brief())
        a = self.console("GET", "/approvals/%s" % self.ids["D"], self.fiona)
        self.check("read a declined request: its status and who decided", a.status == 200
                   and (a.body or {}).get("status") == "DENIED", a.brief())

    def check_grants(self):
        path = "/approvals/%s/grant" % self.ids["B"]
        a = self.console("POST", path, self.fiona, {"ttlSeconds": "600"}, record="grant-bad-body")
        self.check("grant: a body without both numbers: 400", a.status == 400 and isinstance(a.error, str), a.brief())
        a = self.console("POST", path, self.fiona, {"ttlSeconds": 7200, "maxUses": 3}, record="grant-too-long")
        self.check("grant: longer than the gateway allows: 400 that names the limit",
                   a.status == 400 and a.error == "ttlSeconds must be between 1 and 3600", a.brief())
        a = self.console("POST", path, self.fiona, {"ttlSeconds": 600, "maxUses": 9}, record="grant-too-many")
        self.check("grant: more uses than the gateway allows: 400 that names the limit",
                   a.status == 400 and a.error == "maxUses must be between 1 and 5", a.brief())
        a = self.console("POST", path, self.fiona, {"ttlSeconds": 600, "maxUses": 3}, record="grant")
        b = a.body or {}
        grant = b.get("grant") or {}
        self.check("grant: 200, GRANTED, with the grant's id, end and uses",
                   a.status == 200 and b.get("status") == "GRANTED" and b.get("decidedBy") == "fiona"
                   and GRANT_ID.match(str(grant.get("id"))) and INSTANT.match(str(grant.get("expiresAt")))
                   and grant.get("maxUses") == 3 and "token" not in b, a.brief())
        self.grant_id = str(grant.get("id"))

        a = self.console("GET", "/approvals/grants", self.fiona, record="grants")
        grants = (a.body or {}).get("grants")
        g = grants[0] if isinstance(grants, list) and grants else {}
        self.check("list grants: one grant with what the screen shows",
                   a.status == 200 and isinstance(grants, list) and len(grants) == 1 and g.get("id") == self.grant_id
                   and g.get("tool") == "demo_stop_job" and g.get("toolClass") == "MUTATE" and g.get("source") == "demo"
                   and g.get("resources") == ["demo:job:job-2", "demo:job-name:clickstream-sessions"]
                   and g.get("approver") == "fiona" and g.get("actor") == "dana" and g.get("effectiveSubject") == "dana"
                   and g.get("maxUses") == 3 and g.get("uses") == 0 and INSTANT.match(str(g.get("expiresAt")))
                   and g.get("approvalRequestId") == self.ids["B"] and "caller" not in g and "scope" not in g, a.brief())
        self.check_server_time("list grants", a)
        self.check("list grants: a grant does not repeat resolvedResources", "resolvedResources" not in g, g)
        a = self.console("GET", "/approvals/grants/source/demo", self.gary)
        self.check("list grants by source: any approver for the source sees it",
                   a.status == 200 and [x.get("id") for x in (a.body or {}).get("grants", [])] == [self.grant_id], a.brief())
        a = self.console("GET", "/approvals/grants/source/other", self.fiona)
        self.check("list grants by source: a source the approver does not cover",
                   a.status == 403 and a.error == "caller is not an approver for this source", a.brief())

        d = self.mcp(self.dana, "demo_stop_job", {"jobId": "job-2"})
        self.check("requester: the granted call runs", d.get("outcome") == "ALLOWED"
                   and "POST /jobs/job-2/stop" in self.backend_log(), d)
        a = self.console("GET", "/approvals/grants", self.fiona, record="grants-used")
        self.check("list grants: the use is counted", ((a.body or {}).get("grants") or [{}])[0].get("uses") == 1, a.brief())

        a = self.console("POST", "/approvals/grants/%s/revoke" % self.grant_id, self.gary, record="revoke")
        b = a.body or {}
        self.check("revoke: 200, REVOKED, by the approver who revoked",
                   a.status == 200 and b.get("status") == "REVOKED" and b.get("revokedBy") == "gary"
                   and b.get("id") == self.grant_id and b.get("tool") == "demo_stop_job", a.brief())
        a = self.console("POST", "/approvals/grants/%s/revoke" % self.grant_id, self.gary, record="revoke-again")
        self.check("revoke again: 404", a.status == 404 and a.error == "grant not found or no longer in force", a.brief())
        a = self.console("GET", "/approvals/grants", self.fiona, record="grants-empty")
        self.check("list grants: none in force", a.status == 200 and (a.body or {}).get("grants") == [], a.brief())
        d = self.mcp(self.dana, "demo_stop_job", {"jobId": "job-2"})
        self.check("requester: after the revocation the call is held again",
                   d.get("code") == "APPROVAL_REQUIRED" and d.get("approvalRequestId") not in self.ids.values(), d)
        self.ids["E"] = d.get("approvalRequestId") or ""

    def check_effect(self):
        """What the decisions made in the console mean for the requester."""
        alice = {"X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo", "X-Request-Id": self.rid}
        d = self.mcp(self.litellm, "demo_stop_job", {"jobId": "job-1"}, alice)
        self.check("requester: the approved call runs when it is repeated", d.get("outcome") == "ALLOWED"
                   and "POST /jobs/job-1/stop" in self.backend_log(), d)
        d = self.mcp(self.litellm, "demo_stop_job", {"jobId": "job-1"}, alice)
        self.check("requester: an approval is for one call", d.get("code") == "APPROVAL_REQUIRED", d)
        self.ids["F"] = d.get("approvalRequestId") or ""
        d = self.mcp(self.dana, "demo_delete_job", {"jobId": "job-3"})
        self.check("requester: the DESTRUCTIVE call runs after two approvals, with the gateway's receipt",
                   d.get("outcome") == "ALLOWED" and "DELETE /jobs/job-3" in self.backend_log(), d)
        d = self.mcp(self.dana, "demo_stop_job", {"jobId": "job-4"})
        self.check("requester: a declined call is not run; it opens a new request",
                   d.get("code") == "APPROVAL_REQUIRED" and d.get("approvalRequestId") != self.ids["D"]
                   and "POST /jobs/job-4/stop" not in self.backend_log(), d)
        self.ids["G"] = d.get("approvalRequestId") or ""
        a = self.console("GET", "/approvals", self.fiona, record="list-after")
        self.check("list: only what is still waiting, oldest first",
                   [r.get("id") for r in (a.body or {}).get("pending", [])] == [self.ids[k] for k in "EFG"], a.brief())

    def check_second_gateway(self):
        """The answers the demo configuration cannot give, on a gateway with tests/aegis-console-refusals.yaml."""
        p = self.second
        label = "second gateway"

        def body(a):
            return a.body if isinstance(a.body, dict) else {}

        self.check_mcp_route_refuses_the_console(p, label + ", MCP route")

        # Who approves what.
        a = self.console("GET", "/whoami", self.fiona, port=p, record="second-whoami")
        self.check(label + ": whoami names both sources of an approver on two committees, in name order",
                   a.status == 200 and body(a).get("approvesSources") == ["demo", "plain"]
                   and body(a).get("approvesAllSources") is False and body(a).get("delegated") is False, a.brief())
        a = self.console("GET", "/whoami", self.gary, port=p)
        self.check(label + ": whoami names one source for an approver on one committee",
                   a.status == 200 and body(a).get("approvesSources") == ["demo"], a.brief())

        made = [("Q", "demo_stop_job", "job-1"), ("U", "plain_stop_job_untyped", "job-2"), ("T", "plain_stop_job", "job-4")]
        ids = {}
        for name, tool, job in made:
            d = self.mcp(self.dana, tool, {"jobId": job}, port=p)
            self.check(label + ": call %s (%s) is held" % (name, tool),
                       d.get("code") == "APPROVAL_REQUIRED" and REQUEST_ID.match(d.get("approvalRequestId") or "") is not None, d)
            ids[name] = d.get("approvalRequestId") or ""
            time.sleep(0.05)

        a = self.console("GET", "/approvals", self.fiona, port=p, record="second-list")
        seen = {r.get("id"): r for r in (a.body or {}).get("pending", [])}
        q, u, t = (seen.get(ids[k], {}) for k in "QUT")
        self.check(label + ": the approver on both committees sees the three requests",
                   a.status == 200 and [r.get("id") for r in body(a).get("pending", [])] == [ids[k] for k in "QUT"], a.brief())
        self.check(label + ": grantable gives the quorum as the reason, for a class that grants allow",
                   q.get("toolClass") == "MUTATE" and q.get("approvalsNeeded") == 2
                   and q.get("grantable") == {"allowed": False, "reason": GRANT_REASONS["quorum"]}, q)
        self.check(label + ": grantable gives the missing resource as the reason, and the request has no resource",
                   u.get("resources") == [] and "resolvedResources" not in u
                   and u.get("grantable") == {"allowed": False, "reason": GRANT_REASONS["resource"]}, u)
        self.check(label + ": grantable gives this gateway's limits for the request that can be granted",
                   t.get("grantable") == {"allowed": True, "maxTtlSeconds": 600, "maxUses": 2}
                   and t.get("resources") == ["plain:job:job-4"] and "resolvedResources" not in t, t)

        a = self.console("GET", "/approvals", self.gary, port=p)
        self.check(label + ": the approver on one committee sees that source only",
                   a.status == 200 and [r.get("id") for r in body(a).get("pending", [])] == [ids["Q"]], a.brief())
        a = self.console("GET", "/approvals/source/plain", self.gary, port=p, record="second-other-source")
        self.check(label + ": the queue of a source he does not approve: 403",
                   a.status == 403 and a.error == "caller is not an approver for this source", a.brief())
        a = self.console("GET", "/approvals/" + ids["U"], self.gary, port=p)
        self.check(label + ": a request of that source reads like an unknown id: 404",
                   a.status == 404 and a.error == "approval request not found or expired", a.brief())

        # A delegated identity whose user is on a committee: it reads and cannot decide.
        user = {"X-Aegis-User": "alice", "X-Aegis-Groups": "pmc:demo"}
        a = self.acting("GET", "/whoami", user, port=p, record="second-whoami-delegated")
        self.check(label + ": whoami of a delegated identity on a committee: delegated, with the source",
                   a.status == 200 and body(a) == {"actor": "litellm", "effectiveSubject": "alice", "delegated": True,
                                                  "approvesAllSources": False, "approvesSources": ["demo"]}, a.brief())
        a = self.acting("GET", "/approvals", user, port=p, record="second-list-delegated")
        entries = (a.body or {}).get("pending", [])
        self.check(label + ": the delegated identity can read the queue, and is not told about grants",
                   a.status == 200 and [r.get("id") for r in entries] == [ids["Q"]] and "grantable" not in entries[0]
                   and "serverTime" in body(a), a.brief())
        a = self.acting("GET", "/approvals/" + ids["Q"], user, port=p)
        self.check(label + ": it can read one request, without grantable",
                   a.status == 200 and body(a).get("id") == ids["Q"] and "grantable" not in body(a), a.brief())
        for action in ("approve", "deny"):
            a = self.acting("POST", "/approvals/%s/%s" % (ids["Q"], action), user, port=p, record="second-%s-delegated" % action)
            self.check(label + ": the delegated identity cannot %s: 403" % action,
                       a.status == 403 and a.error == "approvals must be made by a non-delegated identity", a.brief())

        # The two grant refusals, tried as well.
        a = self.console("POST", "/approvals/%s/grant" % ids["Q"], self.fiona, {"ttlSeconds": 60, "maxUses": 1}, port=p,
                         record="grant-quorum")
        self.check(label + ": a grant for the quorum request is refused with the text grantable gave",
                   a.status == 409 and a.error == q.get("grantable", {}).get("reason") == GRANT_REASONS["quorum"], a.brief())
        a = self.console("POST", "/approvals/%s/grant" % ids["U"], self.fiona, {"ttlSeconds": 60, "maxUses": 1}, port=p,
                         record="grant-no-resource")
        self.check(label + ": a grant for the call without a resource is refused with the text grantable gave",
                   a.status == 409 and a.error == u.get("grantable", {}).get("reason") == GRANT_REASONS["resource"], a.brief())
        a = self.console("GET", "/approvals", self.fiona, port=p)
        self.check(label + ": both requests are still waiting after the refused grants",
                   [r.get("id") for r in (a.body or {}).get("pending", [])] == [ids[k] for k in "QUT"], a.brief())
        a = self.console("POST", "/approvals/%s/grant" % ids["T"], self.fiona, {"ttlSeconds": 601, "maxUses": 1}, port=p)
        self.check(label + ": one second more than maxTtlSeconds of grantable: 400",
                   a.status == 400 and a.error == "ttlSeconds must be between 1 and 600", a.brief())
        a = self.console("POST", "/approvals/%s/grant" % ids["T"], self.fiona, {"ttlSeconds": 600, "maxUses": 3}, port=p)
        self.check(label + ": one use more than maxUses of grantable: 400",
                   a.status == 400 and a.error == "maxUses must be between 1 and 2", a.brief())

        # A grant that runs out of time.
        a = self.console("POST", "/approvals/%s/grant" % ids["T"], self.fiona, {"ttlSeconds": 2, "maxUses": 2}, port=p)
        made_at = time.time()
        grant_id = ((a.body or {}).get("grant") or {}).get("id", "")
        self.check(label + ": a grant for two seconds is made", a.status == 200 and body(a).get("status") == "GRANTED"
                   and GRANT_ID.match(grant_id) is not None, a.brief())
        a = self.console("GET", "/approvals/grants", self.fiona, port=p, record="grant-short")
        grants = (a.body or {}).get("grants") or [{}]
        self.check(label + ": it is in force, and ends within two seconds by the gateway's clock",
                   a.status == 200 and len(grants) == 1 and grants[0].get("id") == grant_id
                   and 0 < (instant(grants[0].get("expiresAt")) or 0) - (instant(body(a).get("serverTime")) or 0) <= 2,
                   a.brief())
        d = self.mcp(self.dana, "plain_stop_job", {"jobId": "job-4"}, port=p)
        self.check(label + ": the granted call runs while the grant is in force",
                   d.get("outcome") == "ALLOWED" and "POST /jobs/job-4/stop" in self.backend_log(), d)
        time.sleep(max(0.0, 2.4 - (time.time() - made_at)))
        a = self.console("GET", "/approvals/grants", self.fiona, port=p, record="grant-expired")
        self.check(label + ": after its end the grant is no longer listed, with one use left unspent",
                   a.status == 200 and body(a).get("grants") == [], a.brief())
        d = self.mcp(self.dana, "plain_stop_job", {"jobId": "job-4"}, port=p)
        self.check(label + ": after its end the same call is held again and opens a new request",
                   d.get("code") == "APPROVAL_REQUIRED" and d.get("approvalRequestId") not in ids.values(), d)
        a = self.console("POST", "/approvals/grants/%s/revoke" % grant_id, self.fiona, port=p, record="revoke-expired")
        self.check(label + ": a grant that has ended cannot be revoked: 404",
                   a.status == 404 and a.error == "grant not found or no longer in force", a.brief())

        # 429 with Retry-After: the address is locked out after too many rejected credentials.
        statuses = []
        for _ in range(8):
            a = self.console("GET", "/approvals", "x" * 48, port=p)
            statuses.append(a.status)
            if a.status == 429:
                break
        self.check(label + ": after more than three rejected credentials the address is refused with 429",
                   statuses[:4] == [401, 401, 401, 401] and statuses[-1] == 429 and len(statuses) <= 6, statuses)
        a = self.console("GET", "/approvals", self.fiona, port=p, record="too-many")
        wait = a.headers.get("retry-after", "")
        exposed = [h.strip().lower() for h in a.headers.get("access-control-expose-headers", "").split(",")]
        self.check(label + ": a good token is refused too while the address is locked out: 429 with Retry-After",
                   a.status == 429 and a.error == "too many failed authentication attempts from this address"
                   and wait.isdigit() and 1 <= int(wait) <= 3, a.brief() + " " + str(a.headers))
        self.check(label + ": the page can read the 429 and its Retry-After",
                   a.headers.get("access-control-allow-origin") == self.origin and "retry-after" in exposed, a.headers)
        if wait.isdigit():
            time.sleep(int(wait) + 0.4)
        a = self.console("GET", "/whoami", self.fiona, port=p)
        self.check(label + ": after Retry-After seconds the gateway answers again", a.status == 200, a.brief())

        out = subprocess.run([self.args.java, "-jar", os.path.abspath(self.args.jar), "--verify-audit",
                              os.path.join(self.work, "audit-refusals.jsonl")], capture_output=True, text=True, env=self.env)
        self.check(label + ": its audit journal verifies", out.returncode == 0 and out.stdout.strip().startswith("OK"),
                   out.stdout.strip())

    def check_journal(self):
        out = subprocess.run([self.args.java, "-jar", os.path.abspath(self.args.jar), "--verify-audit",
                              os.path.join(self.work, "audit.jsonl")], capture_output=True, text=True, env=self.env)
        self.check("the audit journal verifies", out.returncode == 0 and out.stdout.strip().startswith("OK"), out.stdout.strip())
        with open(os.path.join(self.work, "audit.jsonl"), encoding="utf-8") as f:
            events = [json.loads(line) for line in f if line.strip()]
        decided = [e for e in events if e.get("event") == "APPROVAL_DECISION"]
        refused = [e for e in events if e.get("event") == "APPROVAL_REFUSED"]
        self.check("every decision made through the console calls is journaled under the approver's name",
                   sorted(set(e.get("approver") for e in decided)) == ["fiona", "gary"] and len(decided) >= 5
                   and any(e.get("event") == "GRANT_REVOKED" and e.get("approver") == "gary" for e in events),
                   [(e.get("approver"), e.get("decision")) for e in decided])
        self.check("the refused attempts are journaled too", any(e.get("approver") == "dana" for e in refused), len(refused))

    def check_no_secret_on_disk(self):
        leaked = []
        for folder, _, files in os.walk(self.work):
            if "edge-profile" in folder:
                continue
            for name in files:
                with open(os.path.join(folder, name), "rb") as f:
                    data = f.read()
                for secret_name in SECRET_NAMES:
                    if self.env[secret_name].encode("ascii") in data:
                        leaked.append("%s in %s" % (secret_name, name))
        self.check("no token or key was written to the work folder", not leaked, leaked)

    def check_with_node(self):
        path = os.path.join(self.work, "recorded.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(self.recorded, f, indent=1, sort_keys=True)
        out = subprocess.run([self.args.node, os.path.join(HERE, "check_recorded.js"), path], capture_output=True, text=True,
                             encoding="utf-8")
        for line in out.stdout.splitlines():
            if line.startswith(("PASS ", "FAIL ")):
                self.check("console.js on the gateway's answers: " + line[5:], line.startswith("PASS "), line)
        self.check("console.js read every recorded answer", out.returncode == 0 and "PASS " in out.stdout,
                   (out.stdout + out.stderr)[-600:])

    def browser(self, name, url, marker):
        profile = os.path.join(self.work, "edge-profile")
        cmd = [self.args.edge, "--headless=new", "--disable-gpu", "--no-first-run", "--disable-extensions",
               "--disable-background-networking", "--disable-component-update",
               "--user-data-dir=" + profile, "--virtual-time-budget=40000", "--dump-dom", url]
        try:
            out = subprocess.run(cmd, capture_output=True, timeout=180)
            dom = out.stdout.decode("utf-8", "replace")
        except subprocess.TimeoutExpired:
            dom = ""
        with open(os.path.join(self.work, name + ".dom.html"), "w", encoding="utf-8") as f:
            f.write(dom)
        verdict = re.search(marker + r" (PASS|FAIL|RUNNING)[^<]*", dom)
        failed = [re.sub(r"&[a-z]+;", "?", m) for m in re.findall(r"<li>(FAIL .*?)</li>", dom)]
        self.check("browser: %s" % (verdict.group(0) if verdict else name + " gave no result"),
                   bool(verdict) and verdict.group(1) == "PASS", failed[:6])

    def check_in_browser(self):
        base = "http://127.0.0.1:%d" % self.ports["console"]
        self.browser("selftest", base + "/tests/selftest.html", "SELFTEST")
        self.browser("corscheck", base + "/tests/corscheck.html#base=" + self.admin_base, "CORSCHECK")

    # ---------------------------------------------------------------- the run

    def main(self):
        busy = [p for p in self.ports.values() if not port_free(p)]
        if busy:
            raise RuntimeError("port(s) in use: %s" % busy)
        py = sys.executable
        config = self.config()
        self.start("backend", [py, os.path.join(CONSOLE, "demo", "demo_backend.py"), "--port", str(self.ports["backend"])],
                   self.ports["backend"], "/jobs", 30)
        self.start("gateway", [self.args.java, "-jar", os.path.abspath(self.args.jar), "--config", config],
                   self.ports["gateway"], "/readyz", 120)
        serve = [py, os.path.join(CONSOLE, "serve.py"), "--port", str(self.ports["console"])]
        if self.ports["gateway"] != DEFAULT_PORTS["gateway"]:
            serve += ["--admin-base", self.admin_base]
        self.start("console", serve, self.ports["console"], "/", 30)

        self.start("gateway2", [self.args.java, "-jar", os.path.abspath(self.args.jar), "--config",
                                      self.config(os.path.join(HERE, "aegis-console-refusals.yaml"))],
                   self.second, "/readyz", 120)

        self.check_console_server()
        self.check_cors()
        self.check_mcp_route_refuses_the_console(self.ports["gateway"], "MCP route")
        self.check_whoami()
        self.open_requests()
        self.check_queue()
        self.check_auth()
        self.check_decisions()
        self.check_grants()
        self.check_effect()
        self.check_second_gateway()
        self.check("every console call passed a real preflight and was readable from the console origin (%d calls)"
                   % self.preflights, self.preflights > 50 and not self.preflight_failures, self.preflight_failures[:3])
        if self.args.node:
            self.check_with_node()
        if self.args.edge:
            self.check_in_browser()
        self.check_journal()
        self.check_no_secret_on_disk()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--jar", required=True, help="the gateway jar (aegis-gateway-<version>-all.jar)")
    ap.add_argument("--java", default="java")
    ap.add_argument("--node", help="node executable; also checks the recorded answers with console.js")
    ap.add_argument("--edge", help="msedge or chrome executable; also runs the browser checks")
    ap.add_argument("--work", help="work folder for logs and the journal")
    ap.add_argument("--keep", action="store_true", help="keep the work folder")
    ap.add_argument("--console-port", type=int, default=DEFAULT_PORTS["console"])
    ap.add_argument("--gateway-port", type=int, default=DEFAULT_PORTS["gateway"])
    ap.add_argument("--backend-port", type=int, default=DEFAULT_PORTS["backend"])
    ap.add_argument("--second-port", type=int, default=DEFAULT_PORTS["second"],
                    help="port of the second gateway (tests/aegis-console-refusals.yaml)")
    args = ap.parse_args()
    run = Run(args)
    try:
        run.main()
    except Exception as e:  # a setup failure is a failed run, with the logs kept
        run.check("setup and run", False, "%s: %s" % (type(e).__name__, e))
        args.keep = True
    finally:
        run.stop()
    if args.keep or args.work:
        print("work folder: " + run.work)
    else:
        shutil.rmtree(run.work, ignore_errors=True)
    print("%d of %d checks failed" % (run.failures, run.checks) if run.failures else "all %d checks passed" % run.checks)
    sys.exit(1 if run.failures else 0)


if __name__ == "__main__":
    main()
