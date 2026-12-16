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
"""Conformance test: Aegis registered as one MCP server behind LiteLLM proxy.

It starts three local processes with the two configuration files in this folder, unchanged:

    client (this script) -> LiteLLM proxy :4000 -> Aegis :18079 -> job service :18081

and checks, through LiteLLM's own MCP endpoint, that tools/list returns only the tools Aegis admits
for the asserted user and that a governed tools/call is admitted or denied with the stable deny
code. It then reads the Aegis audit journal to confirm who each call was recorded for and which
request id it carries.

A result belongs to one LiteLLM version. The script reads the installed version and refuses to
report a pass for any version other than the pinned one unless --allow-other-version is given, in
which case the summary says the run is not the pinned one. compat_matrix.py in this folder runs
this test for a list of versions, each in its own environment; COMPATIBILITY.md records the
versions that were run and what they gave.

Usage (standard library only; run it with any Python 3.10 or newer):

    python conformance.py --aegis-jar <path>/aegis-gateway-2.0.0-SNAPSHOT-all.jar \
        --litellm <path>/venv/Scripts/litellm.exe

    --tool-prefix auto     take the prefix LiteLLM puts in front of tool names from its listing
    --result-file <file>   also write the result as JSON

Give the jar as a full path: Java is started in the run folder. The script sets PYTHONUTF8=1 and
LITELLM_LOCAL_MODEL_COST_MAP=True for the proxy it starts.

Exit code 0 when every check passes, 1 when a check fails, 2 on a setup problem.
"""

import argparse
import http.server
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

TESTED_LITELLM = "1.105.0"

HERE = pathlib.Path(__file__).resolve().parent
BACKEND_PORT = 18081  # sources[0].baseUrl in aegis-litellm.yaml
AEGIS_PORT = 18079  # host.listen.port in aegis-litellm.yaml, mcp_servers.aegis.url in litellm-config.yaml
LITELLM_PORT = 4000

# Local test values, not secrets. They exist only for the lifetime of this run.
ENV = {
    "LITELLM_MASTER_KEY": "sk-local-conformance-1234567890",
    "AEGIS_MCP_TOKEN": "aegis-conformance-litellm-token-0123456789",
    "AEGIS_APPROVER_TOKEN": "aegis-conformance-approver-token-0123456789",
    "AEGIS_APPROVAL_KEY": "aegis-conformance-approval-signing-key-0123456789abcdef",
}

# LiteLLM lists upstream tools as <server name><separator><tool>. With the default settings of
# every version in COMPATIBILITY.md that is "aegis-<tool>". The prefix is LiteLLM's to choose
# (MCP_TOOL_PREFIX_SEPARATOR, LITELLM_USE_SHORT_MCP_TOOL_PREFIX), so --tool-prefix can name another
# one, or "auto" to take the prefix LiteLLM puts in front of the read tool in the first listing.
SERVER_PREFIX = "aegis-"
AEGIS_READ_TOOL = "demo_list_jobs"  # the names in aegis-litellm.yaml
AEGIS_WRITE_TOOL = "demo_stop_job"
READ_TOOL = SERVER_PREFIX + AEGIS_READ_TOOL
WRITE_TOOL = SERVER_PREFIX + AEGIS_WRITE_TOOL
REQUEST_ID = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01"

WRITER = {"x-aegis-user": "alice", "x-aegis-groups": "project:demo"}
READER = {"x-aegis-user": "rita", "x-aegis-groups": "demo-readers"}
OUTSIDER = {"x-aegis-user": "oscar", "x-aegis-groups": "project:other"}


class SetupError(Exception):
    """The environment is not usable; nothing about conformance was learned."""


# --------------------------------------------------------------------------- job service


class JobService(http.server.BaseHTTPRequestHandler):
    """The backend behind the two demo tools. Records every request that reaches it."""

    seen = []

    def _answer(self, body):
        data = json.dumps(body).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):  # noqa: N802 (http.server naming)
        JobService.seen.append("GET " + self.path)
        self._answer({"jobs": [{"id": "job-1", "state": "RUNNING"}]})

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        JobService.seen.append("POST " + self.path)
        self._answer({"state": "STOPPING"})

    def log_message(self, fmt, *args):  # keep the test output readable
        return


# --------------------------------------------------------------------------- helpers


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) != 0


def http_call(method, url, headers=None, body=None, timeout=60):
    """Returns (status, text). Never raises for an HTTP status."""
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def wait_for(url, what, process, log, seconds):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if process.poll() is not None:
            raise SetupError(what + " exited during startup; see " + str(log))
        try:
            status, _ = http_call("GET", url, timeout=3)
            if status == 200:
                return
        except (urllib.error.URLError, OSError):
            pass
        time.sleep(0.5)
    raise SetupError(what + " did not answer " + url + " within " + str(seconds) + " s; see " + str(log))


def stop(process):
    if process is None or process.poll() is not None:
        return
    if os.name == "nt":
        # The litellm launcher starts a child interpreter; end the whole tree.
        subprocess.run(
            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
    else:
        process.terminate()
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.kill()


def litellm_version(litellm_exe):
    """The version of the litellm package that the given launcher runs."""
    folder = pathlib.Path(litellm_exe).resolve().parent
    for name in ("python.exe", "python", "python3"):
        python = folder / name
        if python.exists():
            out = subprocess.run(
                [str(python), "-c", "import importlib.metadata as m; print(m.version('litellm'))"],
                capture_output=True,
                text=True,
                check=False,
            )
            if out.returncode == 0:
                return out.stdout.strip()
            raise SetupError("could not read the litellm version: " + out.stderr.strip()[:300])
    raise SetupError("no python interpreter next to " + str(litellm_exe))


def mcp(method, params, headers):
    """One stateless JSON-RPC request to LiteLLM's MCP endpoint. Returns (http status, message)."""
    all_headers = {
        "Authorization": "Bearer " + ENV["LITELLM_MASTER_KEY"],
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "x-mcp-servers": "aegis",
    }
    all_headers.update(headers)
    body = {"jsonrpc": "2.0", "id": 1, "method": method}
    if params is not None:
        body["params"] = params
    status, text = http_call(
        "POST", "http://127.0.0.1:%d/mcp" % LITELLM_PORT, all_headers, body, timeout=120
    )
    message = None
    for line in text.splitlines():  # the endpoint answers as a server-sent event stream
        if line.startswith("data:"):
            try:
                message = json.loads(line[5:].strip())
            except ValueError:
                pass
    if message is None:
        try:
            message = json.loads(text)
        except ValueError:
            message = {"raw": text[:500]}
    return status, message


def tool_names(message):
    return sorted(t.get("name", "") for t in (message.get("result") or {}).get("tools", []))


def result_text(message):
    result = message.get("result") or {}
    parts = [c.get("text", "") for c in result.get("content", []) if isinstance(c, dict)]
    if "error" in message:
        parts.append(json.dumps(message["error"]))
    return " ".join(parts)


def is_error(message):
    return bool((message.get("result") or {}).get("isError")) or "error" in message


def aegis_admin(method, path, token, extra=None):
    headers = {"Authorization": "Bearer " + token}
    headers.update(extra or {})
    status, text = http_call(
        method, "http://127.0.0.1:%d/aegis/v1%s" % (AEGIS_PORT, path), headers, None
    )
    try:
        return status, json.loads(text)
    except ValueError:
        return status, {"raw": text[:300]}


def journal(run_dir):
    records = []
    path = run_dir / "audit.jsonl"
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                records.append(json.loads(line))
    return records


class Checks:
    def __init__(self):
        self.rows = []

    def check(self, name, ok, detail=""):
        self.rows.append((name, bool(ok), detail))
        print(("PASS  " if ok else "FAIL  ") + name + ("" if ok else "\n      " + str(detail)[:900]))

    @property
    def failed(self):
        return [r for r in self.rows if not r[1]]


# --------------------------------------------------------------------------- the test


def prefix_seen(listed):
    """What LiteLLM put in front of the Aegis read tool in a listing, or None when it is not listed."""
    for name in tool_names(listed):
        if name.endswith(AEGIS_READ_TOOL):
            return name[: -len(AEGIS_READ_TOOL)]
    return None


def run_checks(run_dir, checks, tool_prefix=SERVER_PREFIX):
    """Runs every check. Returns what was seen but is not itself a check (for the result file)."""
    # 1. tools/list: only what Aegis admits for the asserted user.
    _, listed = mcp("tools/list", {}, WRITER)
    seen = prefix_seen(listed)
    if tool_prefix == "auto":
        tool_prefix = SERVER_PREFIX if seen is None else seen
    read_tool = tool_prefix + AEGIS_READ_TOOL
    write_tool = tool_prefix + AEGIS_WRITE_TOOL
    checks.check(
        "tools/list for a project member returns the read and the write tool",
        tool_names(listed) == sorted([read_tool, write_tool]),
        listed,
    )
    _, listed = mcp("tools/list", {}, READER)
    checks.check(
        "tools/list for a reader returns the read tool only",
        tool_names(listed) == [read_tool],
        listed,
    )
    _, listed = mcp("tools/list", {}, {})
    checks.check(
        "tools/list without an asserted user never shows the write tool",
        # Under any prefix: a listing that names the write tool differently must not pass unnoticed.
        not any(name.endswith(AEGIS_WRITE_TOOL) for name in tool_names(listed)),
        listed,
    )

    # 2. tools/call: admitted, or denied with the stable deny code in the tool result.
    correlated = dict(READER)
    correlated["x-request-id"] = REQUEST_ID
    correlated["traceparent"] = TRACEPARENT
    _, called = mcp("tools/call", {"name": read_tool, "arguments": {}}, correlated)
    checks.check(
        "a governed READ call is admitted and returns the backend result",
        not is_error(called) and "job-1" in result_text(called),
        called,
    )
    checks.check("the admitted call reached the backend once", JobService.seen == ["GET /jobs"], JobService.seen)

    _, called = mcp("tools/call", {"name": read_tool, "arguments": {}}, OUTSIDER)
    checks.check(
        "a user outside the project is denied with POLICY_DENIED",
        is_error(called) and "POLICY_DENIED" in result_text(called),
        called,
    )
    _, called = mcp("tools/call", {"name": read_tool, "arguments": {}}, {})
    checks.check(
        "a call without an asserted user is denied with POLICY_DENIED",
        is_error(called) and "POLICY_DENIED" in result_text(called),
        called,
    )
    job = {"jobId": "job-1"}
    _, called = mcp("tools/call", {"name": write_tool, "arguments": job}, READER)
    checks.check(
        "a reader calling the write tool is denied with READONLY_CALLER",
        is_error(called) and "READONLY_CALLER" in result_text(called),
        called,
    )
    _, called = mcp("tools/call", {"name": write_tool, "arguments": job}, WRITER)
    text = result_text(called)
    checks.check(
        "a project member calling the write tool is denied with APPROVAL_REQUIRED",
        is_error(called) and "APPROVAL_REQUIRED" in text,
        called,
    )
    checks.check("no denied call reached the backend", JobService.seen == ["GET /jobs"], JobService.seen)

    # 3. The approval loop. The committee member decides on the Aegis admin API with her own token.
    status, queue = aegis_admin("GET", "/approvals/source/demo", ENV["AEGIS_APPROVER_TOKEN"])
    pending = queue.get("pending", []) if status == 200 else []
    checks.check(
        "the committee's queue shows the request with the tool, the job and who asked",
        len(pending) == 1
        and pending[0].get("tool") == "demo_stop_job"
        and pending[0].get("resources") == ["demo:job:job-1"]
        and pending[0].get("effectiveSubject") == "alice"
        and pending[0].get("actor") == "litellm",
        queue,
    )
    approval_id = pending[0]["id"] if pending else "apr_missing"
    status, own = aegis_admin(
        "POST",
        "/approvals/%s/approve" % approval_id,
        ENV["AEGIS_MCP_TOKEN"],
        {"X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo"},
    )
    checks.check("the requester cannot approve their own request", status == 403, (status, own))
    status, decided = aegis_admin(
        "POST", "/approvals/%s/approve" % approval_id, ENV["AEGIS_APPROVER_TOKEN"]
    )
    checks.check(
        "the committee member approves; the answer carries no token",
        status == 200 and decided.get("status") == "APPROVED" and "token" not in decided,
        (status, decided),
    )
    # The token is shown only to the requester, which here is LiteLLM acting for alice. LiteLLM has
    # no route to the Aegis admin API, so this step uses LiteLLM's Aegis credential directly. See
    # "Known gaps" in README.md.
    status, view = aegis_admin(
        "GET",
        "/approvals/%s" % approval_id,
        ENV["AEGIS_MCP_TOKEN"],
        {"X-Aegis-User": "alice", "X-Aegis-Groups": "project:demo"},
    )
    token = view.get("token")
    checks.check("the requester can collect the approval token", status == 200 and bool(token), (status, view))
    # LiteLLM drops client _meta keys, so the token travels as the approvalToken argument.
    with_token = dict(job)
    with_token["approvalToken"] = token or "missing"
    _, called = mcp("tools/call", {"name": write_tool, "arguments": with_token}, WRITER)
    checks.check(
        "the same call with the approval token is admitted through LiteLLM",
        not is_error(called) and "STOPPING" in result_text(called),
        called,
    )
    checks.check(
        "the backend saw the approved call, without the token argument",
        JobService.seen == ["GET /jobs", "POST /jobs/job-1/stop"],
        JobService.seen,
    )
    _, called = mcp("tools/call", {"name": write_tool, "arguments": with_token}, WRITER)
    checks.check(
        "the token is single use",
        is_error(called) and len(JobService.seen) == 2,
        called,
    )

    # 4. The Aegis journal: who each call was recorded for, and the request id that joins records.
    records = journal(run_dir)
    correlated_records = [r for r in records if r.get("correlationId") == REQUEST_ID]
    checks.check(
        "the X-Request-Id sent to LiteLLM is on the Aegis audit records of that call",
        len(correlated_records) >= 1
        and all(r.get("effectiveSubject") == "rita" and r.get("actor") == "litellm" for r in correlated_records),
        correlated_records[:2] or records[-3:],
    )
    checks.check(
        "the traceparent sent to LiteLLM decides the Aegis trace id",
        len(correlated_records) >= 1 and all(r.get("traceId") == TRACE_ID for r in correlated_records),
        [r.get("traceId") for r in correlated_records],
    )
    subjects = {r.get("effectiveSubject") for r in records if r.get("tool", "").startswith("demo_")}
    checks.check(
        "calls through one LiteLLM credential are recorded per user",
        {"alice", "rita", "oscar"} <= subjects,
        sorted(str(s) for s in subjects),
    )
    events = {r.get("event") for r in records}
    checks.check(
        "the approval decision and the refused self-approval are journaled",
        "APPROVAL_DECISION" in events and "APPROVAL_REFUSED" in events,
        sorted(str(e) for e in events),
    )
    return {
        "tool_prefix": seen,
        # The MCP revision Aegis recorded for the calls LiteLLM made.
        "mcp_protocol_versions": sorted({str(r["protocolVersion"]) for r in records if r.get("protocolVersion")}),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--aegis-jar", required=True, help="aegis-gateway-<version>-all.jar")
    parser.add_argument("--litellm", required=True, help="the litellm launcher of the environment under test")
    parser.add_argument("--java", default="java")
    parser.add_argument("--run-dir", help="where configs, logs and the audit journal go (default: a temp dir)")
    parser.add_argument("--allow-other-version", action="store_true")
    parser.add_argument(
        "--tool-prefix",
        default=SERVER_PREFIX,
        help='what LiteLLM puts in front of an Aegis tool name (default "%s"), or "auto" to take it from the'
        " first listing" % SERVER_PREFIX,
    )
    parser.add_argument("--result-file", help="also write the result as JSON to this file (compat_matrix.py reads it)")
    args = parser.parse_args()

    checks = Checks()
    backend = aegis = litellm = None
    version = None
    pinned = False
    observed = {}
    run_dir = pathlib.Path(args.run_dir) if args.run_dir else pathlib.Path(tempfile.mkdtemp(prefix="aegis-litellm-"))

    def write_result(setup_problem=None):
        if not args.result_file:
            return
        result = {
            "litellm": version,
            "reference_version": TESTED_LITELLM,
            "is_reference_version": pinned,
            "tool_prefix_option": args.tool_prefix,
            "setup_problem": setup_problem,
            "checks": [
                {"name": name, "ok": ok, "detail": "" if ok else str(detail)[:2000]} for name, ok, detail in checks.rows
            ],
            "observed": observed,  # not checks: what was seen on the way, for the compatibility notes
        }
        path = pathlib.Path(args.result_file)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")

    try:
        if not pathlib.Path(args.aegis_jar).is_file():
            raise SetupError("no such jar: " + args.aegis_jar)
        if not pathlib.Path(args.litellm).is_file():
            raise SetupError("no such litellm launcher: " + args.litellm)
        version = litellm_version(args.litellm)
        pinned = version == TESTED_LITELLM
        print("LiteLLM version under test: %s (this test is pinned to %s)" % (version, TESTED_LITELLM))
        if not pinned and not args.allow_other_version:
            raise SetupError(
                "this conformance test is bound to litellm %s; found %s. Install the pinned version, or pass"
                " --allow-other-version to try another one (the result is then not the pinned result)."
                " COMPATIBILITY.md lists the versions that were run; compat_matrix.py runs a list of them."
                % (TESTED_LITELLM, version)
            )
        for port in (BACKEND_PORT, AEGIS_PORT, LITELLM_PORT):
            if not port_is_free(port):
                raise SetupError("port %d is in use; the recipe's configuration files use fixed ports" % port)

        run_dir.mkdir(parents=True, exist_ok=True)
        for name in ("aegis-litellm.yaml", "litellm-config.yaml"):
            shutil.copyfile(HERE / name, run_dir / name)
        stale = run_dir / "audit.jsonl"
        if stale.exists():
            stale.unlink()
        env = dict(os.environ)
        env.update(ENV)
        env["PYTHONUTF8"] = "1"  # litellm 1.105.0 prints a banner that cp1252 consoles cannot encode
        env["LITELLM_LOCAL_MODEL_COST_MAP"] = "True"  # LiteLLM reads its bundled price list and does not fetch one

        server = http.server.ThreadingHTTPServer(("127.0.0.1", BACKEND_PORT), JobService)
        backend = server
        threading.Thread(target=server.serve_forever, daemon=True).start()

        aegis_log = run_dir / "aegis.log"
        with open(aegis_log, "w", encoding="utf-8") as out:
            aegis = subprocess.Popen(
                [args.java, "-jar", args.aegis_jar, "--config", str(run_dir / "aegis-litellm.yaml")],
                cwd=str(run_dir),
                env=env,
                stdout=out,
                stderr=subprocess.STDOUT,
            )
        wait_for("http://127.0.0.1:%d/healthz" % AEGIS_PORT, "Aegis", aegis, aegis_log, 60)

        litellm_log = run_dir / "litellm.log"
        with open(litellm_log, "w", encoding="utf-8") as out:
            litellm = subprocess.Popen(
                [
                    args.litellm,
                    "--config",
                    str(run_dir / "litellm-config.yaml"),
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(LITELLM_PORT),
                ],
                cwd=str(run_dir),
                env=env,
                stdout=out,
                stderr=subprocess.STDOUT,
            )
        wait_for(
            "http://127.0.0.1:%d/health/liveliness" % LITELLM_PORT, "LiteLLM", litellm, litellm_log, 180
        )

        observed.update(run_checks(run_dir, checks, args.tool_prefix))
    except SetupError as e:
        print("SETUP PROBLEM: " + str(e))
        write_result(setup_problem=str(e))
        return 2
    finally:
        stop(litellm)
        stop(aegis)
        if backend is not None:
            backend.shutdown()
            backend.server_close()

    write_result()
    failed = checks.failed
    print("")
    print("Run directory (configs, logs, audit journal): " + str(run_dir))
    if args.tool_prefix != SERVER_PREFIX:
        print(
            "Tool name prefix: --tool-prefix %s, LiteLLM listed the read tool with %r"
            % (args.tool_prefix, observed.get("tool_prefix"))
        )
    if not pinned:
        print("Versions recorded as passing are in COMPATIBILITY.md; compat_matrix.py runs this test for a list of versions.")
    print(
        "%d checks, %d failed, LiteLLM %s%s"
        % (len(checks.rows), len(failed), version, "" if pinned else " (NOT the pinned version)")
    )
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
