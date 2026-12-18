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
"""Starts and stops the local stack for the Responsible AI story. LOCAL TEST MATERIAL.

    python stack.py up-base     Flink, PostgreSQL, the LLMAO proxy (LiteLLM 1.105.0 + LLMAO hooks), plain MCP server
    python stack.py up-aegis    the team map, the notification receiver, and Aegis in front of Flink
    python stack.py status
    python stack.py down

Everything binds to 127.0.0.1. Secrets created here are local test values kept under run/.

The agent story (run_story.py) needs AEGIS_RAI_MODEL set to a model id already registered in the
proxy. This stack does not configure Amazon Bedrock or any other provider; see
docs/responsible-ai/PROVIDERS.md.
"""

import json
import os
import pathlib
import secrets
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
RUN = HERE / "run"
ROOT = HERE.parent
LLMAO = ROOT / "llmao"
FLINK = ROOT / "flink"
AEGIS_REPO = ROOT.parent / "aegis-mcp-gateway-main"
AEGIS_JAR = AEGIS_REPO / "aegis-gateway" / "target" / "aegis-gateway-2.0.0-SNAPSHOT-all.jar"
PY = LLMAO / "venv" / "Scripts" / "python.exe"

PORTS = {"flink": 18091, "postgres": 55432, "llmao": 4000, "plain": 18078, "aegis": 18079, "notify": 18095}
HOOKS = AEGIS_REPO / "adopters" / "hooks"
TEAM_MAP = AEGIS_REPO / "adopters" / "integrations" / "litellm" / "team_map.py"
PORTAL_ISSUER = "https://portal.llmao.local"
PORTAL_AUDIENCE = "aegis-admin"
SAVEPOINTS = "file:///" + str(FLINK / "savepoints").replace("\\", "/")


def listening(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


def http(method, url, headers=None, body=None, timeout=60):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def wait_http(url, seconds, what):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            if http("GET", url, timeout=3)[0] == 200:
                return
        except (urllib.error.URLError, OSError):
            pass
        time.sleep(1)
    raise SystemExit("%s did not answer %s within %ds" % (what, url, seconds))


def ps1(script, *args):
    cmd = ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(script), *args]
    out = subprocess.run(cmd, capture_output=True, text=True, timeout=600)
    print(out.stdout.strip()[-1500:])
    if out.returncode != 0:
        raise SystemExit("%s failed: %s" % (script, out.stderr.strip()[-800:]))
    return out.stdout


def spawn(name, argv, env=None):
    RUN.mkdir(exist_ok=True)
    log = open(RUN / (name + ".log"), "w", encoding="utf-8")
    flags = subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.DETACHED_PROCESS
    proc = subprocess.Popen(argv, cwd=str(RUN), env=env, stdout=log, stderr=subprocess.STDOUT, creationflags=flags)
    (RUN / (name + ".pid")).write_text(str(proc.pid), encoding="ascii")
    return proc


def kill(name):
    pid_file = RUN / (name + ".pid")
    if pid_file.exists():
        subprocess.run(["taskkill", "/PID", pid_file.read_text().strip(), "/T", "/F"], capture_output=True)
        pid_file.unlink()


def local_secrets():
    RUN.mkdir(exist_ok=True)
    path = RUN / "secrets.json"
    if not path.exists():
        path.write_text(
            json.dumps(
                {
                    "_note": "LOCAL TEST VALUES ONLY",
                    "aegis_approval_key": secrets.token_urlsafe(48),
                    "portal_jwt_secret": secrets.token_urlsafe(48),
                }
            ),
            encoding="utf-8",
        )
    found = json.loads(path.read_text(encoding="utf-8"))
    if "aegis_notify_key" not in found:
        found["aegis_notify_key"] = secrets.token_urlsafe(48)
        path.write_text(json.dumps(found), encoding="utf-8")
    return found


def llmao_keys():
    return json.loads((LLMAO / "keys.json").read_text(encoding="utf-8"))


def master_key():
    return json.loads((LLMAO / "secrets.json").read_text(encoding="utf-8"))["master_key"]


def flink_jobs():
    """Running jobs by name, from Flink itself."""
    status, body = http("GET", "http://127.0.0.1:%d/jobs/overview" % PORTS["flink"])
    jobs = {}
    for j in json.loads(body).get("jobs", []):
        if j["state"] == "RUNNING":
            jobs[j["name"]] = j["jid"]
    return jobs


def write_litellm_yaml():
    """LLMAO's litellm.yaml as the earlier setup left it, with this story's MCP servers and signer."""
    base = (LLMAO / "litellm.yaml").read_text(encoding="utf-8").split("# RESEARCH VARIANT")[0]
    additions = """# Added for the Responsible AI story. LOCAL TEST MATERIAL.
mcp_servers:
  # Aegis in front of the project's Flink. One server record for every project.
  aegis:
    url: "http://127.0.0.1:%(aegis)d/mcp"
    transport: "http"
    description: "Aegis MCP governance gateway"
    extra_headers: ["x-request-id", "traceparent"]
    access_groups: ["aegis-pilot"]
  # The same Flink reached through a plain MCP server, for the run without Aegis.
  flinkdirect:
    url: "http://127.0.0.1:%(plain)d/mcp"
    transport: "http"
    description: "Flink MCP server without governance"
    extra_headers: ["x-request-id", "traceparent"]
    access_groups: ["flink-direct"]
guardrails:
  # LiteLLM signs a short-lived token for every MCP request: sub is the key's person, act.sub its team.
  - guardrail_name: "mcp-jwt-signer"
    litellm_params:
      guardrail: mcp_jwt_signer
      mode: "pre_mcp_call"
      default_on: true
      issuer: "http://127.0.0.1:%(llmao)d"
      audience: "aegis"
""" % PORTS
    RUN.mkdir(exist_ok=True)
    path = RUN / "litellm-story.yaml"
    path.write_text(base + additions, encoding="utf-8")
    return path


def grant_mcp():
    """Which LLMAO project may reach which MCP server: LiteLLM's own access groups, per team."""
    keys = llmao_keys()
    grants = {"janedoe": ["aegis-pilot", "flink-direct"], "bobsmith": ["aegis-pilot"]}
    for who, groups in grants.items():
        status, body = http(
            "POST",
            "http://127.0.0.1:%d/team/update" % PORTS["llmao"],
            {"Authorization": "Bearer " + master_key(), "Content-Type": "application/json"},
            {"team_id": keys[who]["team_id"], "object_permission": {"mcp_servers": [], "mcp_access_groups": groups}},
        )
        print("grant %s (%s) -> %s: HTTP %d" % (keys[who]["project"], who, groups, status))
        if status != 200:
            raise SystemExit(body[:500])


def write_team_map():
    """The team-to-project map, built from LiteLLM's own team list by the script Aegis ships."""
    env = dict(os.environ, LITELLM_MASTER_KEY=master_key())
    out = subprocess.run(
        [
            str(PY), str(TEAM_MAP),
            "--litellm", "http://127.0.0.1:%d" % PORTS["llmao"],
            "--skip-prefix", "llmao:",
            "--out", str(RUN / "teams.json"),
        ],
        env=env, capture_output=True, text=True, timeout=60,
    )
    print(out.stdout.strip())
    print(out.stderr.strip())
    if out.returncode != 0:
        raise SystemExit("team_map.py failed")
    return RUN / "teams.json"


def write_aegis_yaml():
    """The Aegis configuration of the story. No job id appears in it: the protected job is named."""
    text = """# Aegis in front of Apache Flink, behind the LLMAO proxy.
# LOCAL TEST MATERIAL. Generated by stack.py. It holds no job id, so it does not change when a job
# is resubmitted.
gateway:
  name: aegis-rai-pilot
access:
  writeGroups: ["project:flink"]
  approverGroupsBySource:
    flink: ["pmc:flink"]
approval:
  keyEnv: AEGIS_APPROVAL_KEY
  # The agent client knows nothing about Aegis: it is shown no control argument,
  # and it completes an approved call by repeating it.
  promoteOnRetry: true
  advertiseControlArguments: false
  # Approvers are told by a signed event; a receiver turns it into mail or chat.
  notify: {url: "http://127.0.0.1:%(notify)d/hook", keyEnv: AEGIS_NOTIFY_KEY}
  # Two members of the PMC for anything that cannot be undone.
  quorum: {DESTRUCTIVE: 2}
  # An approver may answer a MUTATE request with a short grant instead of one approval.
  grants: {maxTtlSeconds: 600, maxUses: 2}
vrp:
  # The gateway runs the dry run of a held DESTRUCTIVE call itself and shows it to the approvers.
  previewOnHold: true
policy:
  rules:
    - {id: flink-read, groups: ["project:flink"], classes: [READ]}
    - {id: flink-operate, groups: ["project:flink"], classes: [MUTATE, DESTRUCTIVE],
       resources: ["flink:job:*", "flink:job-name:*"]}
    # clickstream-sessionize feeds billing. Nobody stops it through an agent, whatever its id is today.
    - {id: protected-job, effect: DENY, groups: ["*"], tools: [flink_stop_job],
       resources: ["flink:job-name:clickstream-sessionize"]}
rateLimits:
  perCallerPerMinute: 120
  budgetPerHour: 2000
egress:
  allowCidrs: ["127.0.0.0/8"]
audit:
  file: audit.jsonl
server:
  correlationHeader: X-Request-Id
sources:
  - id: flink
    type: http
    baseUrl: http://127.0.0.1:%(flink)d
    tools:
      - name: flink_list_jobs
        description: List Flink jobs with their state.
        class: READ
        allowedGroups: ["project:flink"]
        inputSchema: {type: object, properties: {}, additionalProperties: false}
        request: {method: GET, path: /jobs/overview}
        response: {pointer: /jobs}
      - name: flink_get_job
        description: Details of one Flink job.
        class: READ
        allowedGroups: ["project:flink"]
        inputSchema:
          type: object
          properties: {jobId: {type: string, minLength: 32, maxLength: 32}}
          required: [jobId]
          additionalProperties: false
        request: {method: GET, path: "/jobs/{jobId}"}
        resources: [{type: "flink:job", pointer: /jobId}]
      - name: flink_get_savepoint_status
        description: Status and final location of a savepoint or stop operation.
        class: READ
        allowedGroups: ["project:flink"]
        inputSchema:
          type: object
          properties:
            jobId: {type: string, minLength: 32, maxLength: 32}
            triggerId: {type: string, minLength: 32, maxLength: 32}
          required: [jobId, triggerId]
          additionalProperties: false
        request: {method: GET, path: "/jobs/{jobId}/savepoints/{triggerId}"}
        resources: [{type: "flink:job", pointer: /jobId}]
      - name: flink_trigger_savepoint
        description: Trigger a savepoint of a running job. The job keeps running.
        class: MUTATE
        allowedGroups: ["project:flink"]
        inputSchema:
          type: object
          properties:
            jobId: {type: string, minLength: 32, maxLength: 32}
            targetDirectory: {type: string, maxLength: 1024}
          required: [jobId, targetDirectory]
          additionalProperties: false
        request:
          method: POST
          path: "/jobs/{jobId}/savepoints"
          body: {"target-directory": "{targetDirectory}"}
        resources: [{type: "flink:job", pointer: /jobId}]
      - name: flink_stop_job
        description: Stop a job with a final savepoint. The job does not resume by itself.
        class: DESTRUCTIVE
        allowedGroups: ["project:flink"]
        inputSchema:
          type: object
          properties:
            jobId: {type: string, minLength: 32, maxLength: 32}
            targetDirectory: {type: string, maxLength: 1024}
            drain: {type: boolean}
          required: [jobId, targetDirectory]
          additionalProperties: false
        request:
          method: POST
          path: "/jobs/{jobId}/stop"
          body: {"targetDirectory": "{targetDirectory}", "drain": "{drain}"}
        resources:
          - type: "flink:job"
            pointer: /jobId
            # The job's name, read from Flink for the id in the call. Policy names the job.
            lookup: {tool: flink_get_job, pointer: /name, type: "flink:job-name"}
        dryRun: {mode: TOOL, previewTool: flink_get_job}
host:
  listen: {host: 127.0.0.1, port: %(aegis)d}
  identity:
    type: jwt
    # Tool calls: the token LiteLLM signs for each MCP request. Verified against LLMAO's JWKS.
    jwt:
      issuer: "http://127.0.0.1:%(llmao)d"
      audience: aegis
      algorithms: [RS256]
      jwksUri: "http://127.0.0.1:%(llmao)d/.well-known/jwks.json"
      claimGroups:
        # act.sub is the LiteLLM team id of the key's project. The map is generated from
        # LiteLLM's team list by adopters/integrations/litellm/team_map.py.
        - {claim: /act/sub, mapFile: teams.json}
    # People: a token from the portal that signed them in, carrying the ASF facts.
    secondary:
      jwt:
        issuer: "%(portal_issuer)s"
        audience: "%(portal_audience)s"
        algorithms: [HS256]
        hmacSecretEnv: PORTAL_JWT_SECRET
        subjectClaim: uid
        claimGroups:
          - {claim: projects, prefix: "project:"}
          - {claim: pmcs, prefix: "pmc:"}
""" % {
        "flink": PORTS["flink"],
        "aegis": PORTS["aegis"],
        "llmao": PORTS["llmao"],
        "notify": PORTS["notify"],
        "portal_issuer": PORTAL_ISSUER,
        "portal_audience": PORTAL_AUDIENCE,
    }
    path = RUN / "aegis-story.yaml"
    path.write_text(text, encoding="utf-8")
    return path


def up_aegis():
    jobs = flink_jobs()
    for name in ("orders-enrichment", "clickstream-sessionize"):
        if name not in jobs:
            ps1(FLINK / "submit-job.ps1", "-Name", name)
    print("flink jobs:", flink_jobs())
    kill("aegis")
    kill("notify")
    for stale in ("audit.jsonl", "notify-events.jsonl"):
        if (RUN / stale).exists():
            (RUN / stale).unlink()
    write_team_map()
    config = write_aegis_yaml()
    sec = local_secrets()
    env = dict(os.environ)
    env["AEGIS_APPROVAL_KEY"] = sec["aegis_approval_key"]
    env["PORTAL_JWT_SECRET"] = sec["portal_jwt_secret"]
    env["AEGIS_NOTIFY_KEY"] = sec["aegis_notify_key"]
    spawn(
        "notify",
        [
            str(PY), str(HOOKS / "approval_notify_receiver.py"),
            "--port", str(PORTS["notify"]),
            "--key-env", "AEGIS_NOTIFY_KEY",
            "--log", str(RUN / "notify-events.jsonl"),
        ],
        env,
    )
    spawn("aegis", ["java", "-jar", str(AEGIS_JAR), "--config", str(config)], env)
    wait_http("http://127.0.0.1:%d/healthz" % PORTS["aegis"], 60, "Aegis")
    print("aegis up on", PORTS["aegis"], "and the notification receiver on", PORTS["notify"])


def up_base():
    if not listening(PORTS["flink"]):
        ps1(FLINK / "start-flink.ps1")
    print("flink jobs:", flink_jobs())
    if not listening(PORTS["postgres"]):
        ps1(LLMAO / "start-postgres.ps1")
    if not listening(PORTS["llmao"]):
        ps1(LLMAO / "start-llmao-proxy.ps1", "-Config", str(write_litellm_yaml()))
    grant_mcp()
    if not listening(PORTS["plain"]):
        spawn("plain-mcp", [str(PY), str(HERE / "flink_mcp_plain.py"), "--port", str(PORTS["plain"])])
        time.sleep(2)
    print("base stack up")


def down():
    kill("aegis")
    kill("notify")
    kill("plain-mcp")
    ps1(LLMAO / "stop-all.ps1")
    ps1(FLINK / "stop-flink.ps1")
    status()


def status():
    for name, port in PORTS.items():
        print("%-9s %5d %s" % (name, port, "listening" if listening(port) else "free"))


if __name__ == "__main__":
    {"up-base": up_base, "up-aegis": up_aegis, "down": down, "status": status}[sys.argv[1]]()
