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
"""One-command local bring-up of the signed LiteLLM → Aegis identity path.

Starts the tutorial job service, Aegis with identity.type: jwt against LiteLLM's JWKS, and a
LiteLLM proxy with mcp_jwt_signer on. Leaves the stack running until `down`.

    python quickstart.py up --aegis-jar <jar> --litellm <litellm-launcher>
    python quickstart.py smoke
    python quickstart.py down

Python 3.10+, standard library only. Ports: LiteLLM 4000, Aegis 18079, job service 18081.
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
PARENT = HERE.parent
JOB_SERVICE = HERE.parents[2] / "tutorials" / "rai-model-gateway" / "job_service.py"

BACKEND_PORT = 18081
AEGIS_PORT = 18079
LITELLM_PORT = 4000
READ_TOOL = "aegis-demo_list_jobs"


class SetupError(Exception):
    pass


def port_is_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def http_call(method, url, headers=None, body=None, timeout=30):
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
            raise SetupError("%s exited during startup; see %s" % (what, log))
        try:
            status, _ = http_call("GET", url, timeout=3)
            if status == 200:
                return
        except (urllib.error.URLError, OSError):
            pass
        time.sleep(0.5)
    raise SetupError("%s did not answer %s within %s s; see %s" % (what, url, seconds, log))


def stop_pid(pid: int) -> None:
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/PID", str(pid), "/T", "/F"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
    else:
        try:
            os.kill(pid, 15)
        except OSError:
            return
        deadline = time.time() + 15
        while time.time() < deadline:
            try:
                os.kill(pid, 0)
            except OSError:
                return
            time.sleep(0.2)
        try:
            os.kill(pid, 9)
        except OSError:
            pass


def run_dir(args) -> pathlib.Path:
    return pathlib.Path(args.run_dir).resolve()


def load_env_file(path: pathlib.Path) -> dict:
    env = {}
    if not path.is_file():
        return env
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        env[key] = value
    return env


def cmd_up(args) -> int:
    jar = pathlib.Path(args.aegis_jar)
    litellm = pathlib.Path(args.litellm)
    if not jar.is_file():
        raise SetupError("no such jar: " + str(jar))
    if not litellm.is_file():
        raise SetupError("no such litellm launcher: " + str(litellm))
    if not JOB_SERVICE.is_file():
        raise SetupError("missing job service at " + str(JOB_SERVICE))
    for port in (BACKEND_PORT, AEGIS_PORT, LITELLM_PORT):
        if not port_is_free(port):
            raise SetupError("port %d is in use; run `quickstart.py down` or free the port" % port)

    work = run_dir(args)
    work.mkdir(parents=True, exist_ok=True)
    for name in ("aegis-signed.yaml", "litellm-signed.yaml", "teams.json"):
        shutil.copyfile(HERE / name, work / name)
    stale = work / "audit.jsonl"
    if stale.exists():
        stale.unlink()

    master = "sk-local-signed-" + secrets.token_hex(12)
    approval = secrets.token_hex(32)
    (work / "env.txt").write_text(
        "\n".join(
            [
                "LITELLM_MASTER_KEY=" + master,
                "AEGIS_APPROVAL_KEY=" + approval,
                "",
            ]
        ),
        encoding="utf-8",
    )

    env = dict(os.environ)
    env["LITELLM_MASTER_KEY"] = master
    env["AEGIS_APPROVAL_KEY"] = approval
    env["PYTHONUTF8"] = "1"
    env["LITELLM_LOCAL_MODEL_COST_MAP"] = "True"
    env.pop("MCP_JWT_SIGNING_KEY", None)  # LiteLLM mints its own key pair
    env.pop("DATABASE_URL", None)

    python = sys.executable
    backend_log = work / "backend.log"
    aegis_log = work / "aegis.log"
    litellm_log = work / "litellm.log"

    with open(backend_log, "w", encoding="utf-8") as out:
        backend = subprocess.Popen(
            [python, str(JOB_SERVICE), "--port", str(BACKEND_PORT)],
            cwd=str(work),
            env=env,
            stdout=out,
            stderr=subprocess.STDOUT,
        )
    with open(aegis_log, "w", encoding="utf-8") as out:
        aegis = subprocess.Popen(
            [args.java, "-jar", str(jar.resolve()), "--config", str(work / "aegis-signed.yaml")],
            cwd=str(work),
            env=env,
            stdout=out,
            stderr=subprocess.STDOUT,
        )
    wait_for("http://127.0.0.1:%d/healthz" % AEGIS_PORT, "Aegis", aegis, aegis_log, 60)

    with open(litellm_log, "w", encoding="utf-8") as out:
        litellm_proc = subprocess.Popen(
            [
                str(litellm.resolve()),
                "--config",
                str(work / "litellm-signed.yaml"),
                "--host",
                "127.0.0.1",
                "--port",
                str(LITELLM_PORT),
            ],
            cwd=str(work),
            env=env,
            stdout=out,
            stderr=subprocess.STDOUT,
        )
    wait_for(
        "http://127.0.0.1:%d/health/liveliness" % LITELLM_PORT,
        "LiteLLM",
        litellm_proc,
        litellm_log,
        180,
    )
    time.sleep(3)

    (work / "pids.txt").write_text(
        "\n".join([str(backend.pid), str(aegis.pid), str(litellm_proc.pid), ""]),
        encoding="utf-8",
    )

    print("Signed identity stack is up.")
    print("  job service  http://127.0.0.1:%d" % BACKEND_PORT)
    print("  Aegis        http://127.0.0.1:%d/mcp  (JWT vs LiteLLM JWKS)" % AEGIS_PORT)
    print("  LiteLLM      http://127.0.0.1:%d/mcp" % LITELLM_PORT)
    print("  master key   in %s (LITELLM_MASTER_KEY)" % (work / "env.txt"))
    print("Call through LiteLLM with that master key only — no x-aegis-* headers.")
    print("Smoke:  python quickstart.py smoke --run-dir %s" % work)
    print("Stop:   python quickstart.py down --run-dir %s" % work)
    return 0


def cmd_down(args) -> int:
    work = run_dir(args)
    pids_file = work / "pids.txt"
    if not pids_file.is_file():
        print("nothing to stop (no %s)" % pids_file)
        return 0
    pids = []
    for line in pids_file.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line.isdigit():
            pids.append(int(line))
    for pid in reversed(pids):
        stop_pid(pid)
    pids_file.unlink(missing_ok=True)
    print("stopped %d process(es)" % len(pids))
    return 0


def cmd_status(args) -> int:
    work = run_dir(args)
    print("run dir: %s" % work)
    for name, url in (
        ("job service", "http://127.0.0.1:%d/jobs" % BACKEND_PORT),
        ("Aegis", "http://127.0.0.1:%d/healthz" % AEGIS_PORT),
        ("LiteLLM", "http://127.0.0.1:%d/health/liveliness" % LITELLM_PORT),
    ):
        try:
            status, _ = http_call("GET", url, timeout=3)
            print("%s: HTTP %s" % (name, status))
        except (urllib.error.URLError, OSError) as e:
            print("%s: down (%s)" % (name, e.__class__.__name__))
    return 0


def cmd_smoke(args) -> int:
    work = run_dir(args)
    env = load_env_file(work / "env.txt")
    master = env.get("LITELLM_MASTER_KEY") or os.environ.get("LITELLM_MASTER_KEY")
    if not master:
        raise SetupError("no LITELLM_MASTER_KEY in %s or the environment; run `up` first" % (work / "env.txt"))

    headers = {
        "Authorization": "Bearer " + master,
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "x-mcp-servers": "aegis",
    }
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}
    status, text = http_call(
        "POST", "http://127.0.0.1:%d/mcp" % LITELLM_PORT, headers, body, timeout=120
    )
    if status != 200:
        raise SetupError("tools/list HTTP %s: %s" % (status, text[:300]))
    message = None
    for line in text.splitlines():
        if line.startswith("data:"):
            message = json.loads(line[5:].strip())
            break
    if not message or "result" not in message:
        raise SetupError("tools/list did not return a result: %s" % text[:300])
    names = [t.get("name") for t in message["result"].get("tools", [])]
    if READ_TOOL not in names:
        raise SetupError("expected %s in tools/list; got %s" % (READ_TOOL, names))

    call = {
        "jsonrpc": "2.0",
        "id": 2,
        "method": "tools/call",
        "params": {"name": READ_TOOL, "arguments": {}},
    }
    status, text = http_call(
        "POST", "http://127.0.0.1:%d/mcp" % LITELLM_PORT, headers, call, timeout=120
    )
    if status != 200:
        raise SetupError("tools/call HTTP %s: %s" % (status, text[:300]))
    message = None
    for line in text.splitlines():
        if line.startswith("data:"):
            message = json.loads(line[5:].strip())
            break
    if not message or "result" not in message:
        raise SetupError("tools/call did not return a result: %s" % text[:300])
    if message["result"].get("isError"):
        raise SetupError("tools/call was denied: %s" % message["result"])

    journal = work / "audit.jsonl"
    if journal.is_file():
        auth = None
        for line in journal.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            rec = json.loads(line)
            if rec.get("tool") == "demo_list_jobs" and rec.get("event") in (
                "ALLOW_INTENT",
                "EXECUTION_RESULT",
                "DECISION",
            ):
                auth = rec.get("authMethod") or auth
        if auth and not str(auth).startswith("jwt:"):
            raise SetupError("journal authMethod was %r; expected jwt:…" % auth)
        if auth:
            print("smoke ok: tools/list and demo_list_jobs allowed; authMethod=%s" % auth)
            return 0
    print("smoke ok: tools/list and demo_list_jobs allowed through LiteLLM (no x-aegis-* headers)")
    return 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--run-dir", default=str(HERE / "work"), help="runtime folder (default: ./work)")
    sub = p.add_subparsers(dest="cmd", required=True)

    up = sub.add_parser("up", help="start job service, Aegis and LiteLLM; leave them running")
    up.add_argument("--aegis-jar", required=True, help="path to aegis-gateway-*-all.jar")
    up.add_argument("--litellm", required=True, help="path to the litellm launcher")
    up.add_argument("--java", default="java", help="Java executable (default: java)")

    sub.add_parser("down", help="stop processes started by up")
    sub.add_parser("status", help="probe the three local ports")
    sub.add_parser("smoke", help="tools/list + allowed READ through LiteLLM with the master key only")

    args = p.parse_args(argv)
    try:
        if args.cmd == "up":
            return cmd_up(args)
        if args.cmd == "down":
            return cmd_down(args)
        if args.cmd == "status":
            return cmd_status(args)
        if args.cmd == "smoke":
            return cmd_smoke(args)
    except SetupError as e:
        print("SETUP PROBLEM: " + str(e), file=sys.stderr)
        return 2
    return 1


if __name__ == "__main__":
    sys.exit(main())
