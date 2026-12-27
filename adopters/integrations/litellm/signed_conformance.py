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
"""Conformance test for the signed path: LiteLLM signs a token for each MCP request, Aegis verifies it.

It starts three local processes on the ports conformance.py uses:

    client (this script) -> LiteLLM proxy :4000 -> relay and job service :18081 -> Aegis :18079

LiteLLM runs with its mcp_jwt_signer guardrail on. Aegis runs with host.identity.type: jwt against
LiteLLM's JWKS. No header is trusted and LiteLLM holds no bearer token for Aegis.

The relay is part of this script and shares the job service's port. It passes every request from
LiteLLM on to Aegis unchanged and notes the Authorization header, so the test can read the token
LiteLLM signed, judge the requests LiteLLM made without one, and present a real token to Aegis
directly, once as it is and once with a claim changed.

The run has two parts, with Aegis restarted in between:

    part 1  Aegis verifies the token and has no claim-to-group rule. A verified caller has no group.
    part 2  Aegis also maps the act.sub claim to a project group (claimGroups with mapFile).

So the same call is denied in part 1 and admitted in part 2, and the rule is what made the difference.

Two modes:

    without a database   The only LiteLLM key is the admin key. LiteLLM signs sub and act.sub with its
                         fallback values for that key, so the map names the fallback value. This
                         proves the mechanism on a real token. It does not prove that two teams
                         are kept apart.
    --with-database      The proxy gets DATABASE_URL from the environment. The script creates three
                         teams, and a user with one key in each, through LiteLLM's admin API. It
                         builds the map with team_map.py from LiteLLM's own team list and checks
                         that each key gets the group of its team and nothing else. The users and
                         keys are removed at the end. The environment under test must hold the
                         prisma package with a generated client. The script installs nothing, and
                         LiteLLM prepares the schema of an empty database itself when it starts.

Usage (standard library only; run it with any Python 3.10 or newer):

    python signed_conformance.py --aegis-jar <path>/aegis-gateway-2.0.0-SNAPSHOT-all.jar \
        --litellm <path>/venv/Scripts/litellm.exe

    --with-database        use the database named by the DATABASE_URL environment variable
    --tool-prefix auto     take the prefix LiteLLM puts in front of tool names from its listing
    --result-file <file>   also write the result as JSON (compat_matrix.py reads it)

Keys are made at run time and handed to the processes through their environment. LiteLLM makes its
own signing key pair when it starts. No key and no token is written to a file.

Exit code 0 when every check passes, 1 when a check fails, 2 on a setup problem.
"""

import argparse
import base64
import http.client
import http.server
import json
import os
import pathlib
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import uuid

HERE = pathlib.Path(__file__).resolve().parent
sys.dont_write_bytecode = True  # leave no __pycache__ beside the recipe files
sys.path.insert(0, str(HERE))
import conformance as base  # noqa: E402  (ports, process helpers and the result helpers of the header test)

BACKEND_PORT = base.BACKEND_PORT  # the job service and the relay
AEGIS_PORT = base.AEGIS_PORT
LITELLM_PORT = base.LITELLM_PORT
ISSUER = "http://127.0.0.1:%d" % LITELLM_PORT
AUDIENCE = "aegis"
JWKS_PATH = "/.well-known/jwks.json"
DISCOVERY_PATH = "/.well-known/openid-configuration"
MAP_FILE = "teams.json"

SERVER_PREFIX = base.SERVER_PREFIX
AEGIS_READ_TOOL = "demo_list_jobs"  # may be called by project:demo
AEGIS_WRITE_TOOL = "demo_stop_job"  # may be asked for by project:demo, and is held for approval
AEGIS_OTHER_TOOL = "other_list_jobs"  # may be called by project:other only
DEMO_GROUP = "project:demo"
OTHER_GROUP = "project:other"

# What LiteLLM signs as act.sub when a key has no team and no organisation: the last operand of
# `team_id or org_id or "litellm-proxy"` in mcp_jwt_signer.py. The admin key is such a key.
NO_TEAM_CLAIM = "litellm-proxy"

# Database mode: the three teams. team_map.py turns an alias into "project:<alias>" and is told to
# leave out aliases that start with "x-".
DEMO_ALIAS, OTHER_ALIAS, UNMAPPED_ALIAS = "demo", "other", "x-sandbox"
SKIP_PREFIX = "x-"
ACCESS_GROUP = "aegis-signed"  # LiteLLM's own switch for which team may reach the server record

LITELLM_CONFIG = """# Written by signed_conformance.py for one run.
general_settings:
  master_key: os.environ/LITELLM_MASTER_KEY
%(database)smcp_servers:
  aegis:
    # The relay of the test. It passes every request on to Aegis at 127.0.0.1:%(aegis)d/mcp.
    # A real setup names Aegis here.
    url: "http://127.0.0.1:%(relay)d/mcp"
    transport: "http"
    description: "Aegis MCP governance gateway"
    # No auth_type and no authentication_token: the signer sets the Authorization header.
    # The two x-aegis headers are copied on purpose, to show that Aegis does not believe them.
    extra_headers: ["x-aegis-user", "x-aegis-groups", "x-request-id", "traceparent"]
%(access)sguardrails:
  - guardrail_name: "mcp-jwt-signer"
    litellm_params:
      guardrail: mcp_jwt_signer
      mode: "pre_mcp_call"
      default_on: true
      issuer: "%(issuer)s"
      audience: "%(audience)s"
"""

AEGIS_CONFIG = """# Written by signed_conformance.py for one run.
gateway:
  name: aegis-litellm-signed
access:
  writeGroups: ["%(demo_group)s"]
  approverGroupsBySource:
    demo: ["pmc:demo"]
approval:
  keyEnv: AEGIS_APPROVAL_KEY
policy:
  rules:
    - {id: demo-read, groups: ["%(demo_group)s"], classes: [READ], tools: ["demo_*"]}
    - {id: demo-write, groups: ["%(demo_group)s"], classes: [MUTATE], resources: ["demo:job:*"]}
    - {id: other-read, groups: ["%(other_group)s"], classes: [READ], tools: ["other_*"]}
rateLimits:
  perCallerPerMinute: 240
  budgetPerHour: 4000
egress:
  allowCidrs: ["127.0.0.0/8"]
audit:
  file: audit.jsonl
server:
  correlationHeader: X-Request-Id
sources:
  - id: demo
    type: http
    baseUrl: http://127.0.0.1:%(backend)d
    tools:
      - name: %(read_tool)s
        description: List the jobs of the demo project.
        class: READ
        inputSchema: {type: object, properties: {}, additionalProperties: false}
        request: {method: GET, path: "/jobs"}
      - name: %(write_tool)s
        description: Stop one job of the demo project.
        class: MUTATE
        inputSchema:
          type: object
          properties:
            jobId: {type: string, minLength: 1, maxLength: 64}
          required: [jobId]
          additionalProperties: false
        request: {method: POST, path: "/jobs/{jobId}/stop"}
        resources: [{type: "demo:job", pointer: /jobId}]
  - id: other
    type: http
    baseUrl: http://127.0.0.1:%(backend)d
    tools:
      - name: %(other_tool)s
        description: List the jobs of the other project.
        class: READ
        inputSchema: {type: object, properties: {}, additionalProperties: false}
        request: {method: GET, path: "/other/jobs"}
host:
  listen: {host: 127.0.0.1, port: %(aegis)d}
  identity:
    type: jwt
    jwt:
      # The token LiteLLM signs for each MCP request, verified against LiteLLM's own JWKS.
      issuer: "%(issuer)s"
      audience: %(audience)s
      algorithms: [RS256]
      jwksUri: "%(issuer)s%(jwks_path)s"
%(claim_groups)s"""

CLAIM_GROUPS = """      claimGroups:
        # act.sub is the LiteLLM team id of the key. The file maps it to a project group.
        - {claim: /act/sub, mapFile: %s}
""" % MAP_FILE


# --------------------------------------------------------------------------- job service and relay


class Backend(http.server.BaseHTTPRequestHandler):
    """Two things on one port: the job service behind the tools, and the relay in front of Aegis."""

    protocol_version = "HTTP/1.1"
    seen = []  # requests that reached the job service
    relayed = []  # one entry per request that LiteLLM sent to Aegis
    lock = threading.Lock()

    def _answer(self, status, body):
        data = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _relay(self):
        body = self._body()
        lower = {k.lower(): v for k, v in self.headers.items()}
        entry = {
            "http": self.command,
            "rpc": None,
            "tool": None,
            "request_id": lower.get("x-request-id"),
            "asserted_user": lower.get("x-aegis-user"),
            "token": None,  # kept in memory only, never written to a file
            "claims": None,
            "header": None,
            "status": None,
        }
        try:
            message = json.loads(body.decode("utf-8")) if body else {}
            entry["rpc"] = message.get("method")
            entry["tool"] = (message.get("params") or {}).get("name")
        except (ValueError, AttributeError):
            pass
        authorization = lower.get("authorization", "")
        if authorization.lower().startswith("bearer "):
            entry["token"] = authorization.split(" ", 1)[1].strip()
            try:
                entry["header"], entry["claims"] = token_parts(entry["token"])
            except (ValueError, IndexError):
                pass
        forward = {k: v for k, v in self.headers.items() if k.lower() not in ("host", "content-length", "connection")}
        try:
            connection = http.client.HTTPConnection("127.0.0.1", AEGIS_PORT, timeout=60)
            connection.request(self.command, self.path, body=body or None, headers=forward)
            response = connection.getresponse()
            answer = response.read()
            headers = [
                (k, v)
                for k, v in response.getheaders()
                if k.lower() not in ("content-length", "transfer-encoding", "connection")
            ]
            status = response.status
            connection.close()
        except OSError:
            status, headers, answer = 502, [("Content-Type", "text/plain")], b"aegis is not reachable"
        entry["status"] = status
        with Backend.lock:
            Backend.relayed.append(entry)
        self.send_response(status)
        for k, v in headers:
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(answer)))
        self.end_headers()
        if answer:
            self.wfile.write(answer)

    # The job service owns three paths. Every other request is LiteLLM talking to Aegis and is
    # passed on, so LiteLLM gets Aegis's own answer for whatever it asks.

    def do_GET(self):  # noqa: N802 (http.server naming)
        if self.path == "/jobs":
            Backend.seen.append("GET " + self.path)
            return self._answer(200, {"jobs": [{"id": "job-1", "state": "RUNNING"}]})
        if self.path == "/other/jobs":
            Backend.seen.append("GET " + self.path)
            return self._answer(200, {"jobs": [{"id": "other-1", "state": "RUNNING"}]})
        return self._relay()

    def do_POST(self):  # noqa: N802
        if self.path.startswith("/jobs/") and self.path.endswith("/stop"):
            self._body()
            Backend.seen.append("POST " + self.path)
            return self._answer(200, {"state": "STOPPING"})
        return self._relay()

    def do_DELETE(self):  # noqa: N802
        return self._relay()

    def log_message(self, fmt, *args):  # keep the test output readable
        return


def relayed():
    with Backend.lock:
        return list(Backend.relayed)


def relayed_call(request_id, rpc="tools/call"):
    """The request LiteLLM sent to Aegis for one client request, found by its request id."""
    found = [r for r in relayed() if r["request_id"] == request_id and r["rpc"] == rpc]
    return found[-1] if found else None


# --------------------------------------------------------------------------- tokens


def b64url_decode(part):
    return base64.urlsafe_b64decode((part + "=" * (-len(part) % 4)).encode("ascii"))


def b64url_encode(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def token_parts(token):
    """(header, claims) of a JWT, read without verifying it."""
    header, payload = token.split(".")[:2]
    return json.loads(b64url_decode(header).decode("utf-8")), json.loads(b64url_decode(payload).decode("utf-8"))


def tampered(token, claim, value):
    """The same token with one claim changed. The header and the signature are kept."""
    header, payload, signature = token.split(".")
    claims = json.loads(b64url_decode(payload).decode("utf-8"))
    target = claims
    path = claim.split("/")
    for name in path[:-1]:
        target = target.setdefault(name, {})
    target[path[-1]] = value
    return ".".join([header, b64url_encode(json.dumps(claims, separators=(",", ":")).encode("utf-8")), signature])


def unsigned(claims, kid):
    """A token that says it needs no signature."""
    header = {"alg": "none", "typ": "JWT", "kid": kid}
    return ".".join(
        [
            b64url_encode(json.dumps(header, separators=(",", ":")).encode("utf-8")),
            b64url_encode(json.dumps(claims, separators=(",", ":")).encode("utf-8")),
            "",
        ]
    )


FORGE = """
import json, os, time
import jwt
from cryptography.hazmat.primitives.asymmetric import rsa
claims = json.loads(os.environ["FORGE_CLAIMS"])
now = int(time.time())
claims.update({"iat": now, "nbf": now, "exp": now + 300})
key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
print(jwt.encode(claims, key, algorithm="RS256", headers={"kid": os.environ["FORGE_KID"]}))
"""


def forged(python, claims, kid):
    """The same claims signed with a key that is made for this one token and never stored.

    It runs in the environment under test, which has PyJWT and cryptography because LiteLLM needs them.
    """
    env = dict(os.environ)
    env["FORGE_CLAIMS"] = json.dumps(claims)
    env["FORGE_KID"] = kid or ""
    out = subprocess.run([str(python), "-c", FORGE], env=env, capture_output=True, text=True, check=False)
    if out.returncode != 0 or out.stdout.count(".") != 2:
        raise base.SetupError("could not make a token signed by another key: " + out.stderr.strip()[-300:])
    return out.stdout.strip()


def token_summary(entry):
    """What a token says, without the token itself. Safe to write to the result file."""
    if entry is None or not entry.get("claims"):
        return None
    header, claims = entry["header"] or {}, entry["claims"]
    lifetime = None
    if isinstance(claims.get("exp"), int) and isinstance(claims.get("iat"), int):
        lifetime = claims["exp"] - claims["iat"]
    return {
        "alg": header.get("alg"),
        "has_kid": bool(header.get("kid")),
        "claim_names": sorted(claims.keys()),
        "iss": claims.get("iss"),
        "aud": claims.get("aud"),
        "sub": claims.get("sub"),
        "act": claims.get("act"),
        "scope": claims.get("scope"),
        "lifetime_seconds": lifetime,
    }


# --------------------------------------------------------------------------- requests


def mcp(key, method, params, headers=None):
    """One JSON-RPC request to LiteLLM's MCP endpoint with the given LiteLLM key."""
    all_headers = {
        "Authorization": "Bearer " + key,
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "x-mcp-servers": "aegis",
    }
    all_headers.update(headers or {})
    body = {"jsonrpc": "2.0", "id": 1, "method": method}
    if params is not None:
        body["params"] = params
    status, text = base.http_call("POST", "http://127.0.0.1:%d/mcp" % LITELLM_PORT, all_headers, body, timeout=120)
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
    if not isinstance(message, dict):
        message = {"raw": str(message)[:500]}
    return status, message


def aegis_direct(token):
    """One initialize request straight to Aegis, with the given bearer token or with none."""
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    body = {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2025-11-25",
            "capabilities": {},
            "clientInfo": {"name": "signed-conformance", "version": "1"},
        },
    }
    status, text = base.http_call("POST", "http://127.0.0.1:%d/mcp" % AEGIS_PORT, headers, body, timeout=30)
    return status, text[:300]


def admin_api(admin_key, method, path, body=None):
    """LiteLLM's admin API with the admin key. Returns (status, parsed JSON or a dict with the raw text)."""
    headers = {"Authorization": "Bearer " + admin_key, "Content-Type": "application/json"}
    status, text = base.http_call("POST" if method == "POST" else "GET", "http://127.0.0.1:%d%s" % (LITELLM_PORT, path), headers, body)
    try:
        return status, json.loads(text)
    except ValueError:
        return status, {"raw": text[:400]}


def env_python(launcher):
    folder = pathlib.Path(launcher).resolve().parent
    for name in ("python.exe", "python", "python3"):
        if (folder / name).exists():
            return folder / name
    raise base.SetupError("no python interpreter next to " + str(launcher))


def can_use_database(python):
    """True when the environment holds the prisma package with a generated client."""
    code = "import prisma.client, prisma.models"
    return subprocess.run([str(python), "-c", code], capture_output=True, text=True, check=False).returncode == 0


# --------------------------------------------------------------------------- database mode: teams and keys


def provision(admin_key, callers):
    """Three teams, and a user with one key in each, made through LiteLLM's admin API.

    Fills `callers` as it goes, so that what was made can be removed again if a later step fails.
    """
    status, listed = admin_api(admin_key, "GET", "/team/list")
    if isinstance(listed, dict):  # some versions wrap the list
        listed = listed.get("teams") or listed.get("data") or []
    if status != 200 or not isinstance(listed, list):
        raise base.SetupError("GET /team/list answered %s: %s" % (status, str(listed)[:300]))
    existing = {t.get("team_alias"): t.get("team_id") for t in listed if isinstance(t, dict)}
    run_tag = uuid.uuid4().hex[:8]  # users and keys are new on every run; the three teams are used again
    for name, alias in (("alice", DEMO_ALIAS), ("bob", OTHER_ALIAS), ("carol", UNMAPPED_ALIAS)):
        user = "%s-%s" % (name, run_tag)
        status, made = admin_api(admin_key, "POST", "/user/new", {"user_id": user, "auto_create_key": False})
        if status != 200:
            raise base.SetupError("POST /user/new for %s answered %s: %s" % (name, status, str(made)[:300]))
        callers[name] = {"user": user}
        team_id = existing.get(alias)
        if not team_id:
            status, made = admin_api(admin_key, "POST", "/team/new", {"team_alias": alias})
            team_id = made.get("team_id") if status == 200 else None
            if not team_id:
                raise base.SetupError("POST /team/new for %s answered %s: %s" % (alias, status, str(made)[:300]))
        # Which team may reach the server record is LiteLLM's own decision; grant it to all three,
        # so that what differs between them is decided by Aegis.
        status, updated = admin_api(
            admin_key,
            "POST",
            "/team/update",
            {"team_id": team_id, "object_permission": {"mcp_servers": [], "mcp_access_groups": [ACCESS_GROUP]}},
        )
        if status != 200:
            raise base.SetupError("POST /team/update for %s answered %s: %s" % (alias, status, str(updated)[:300]))
        status, made = admin_api(
            admin_key,
            "POST",
            "/key/generate",
            {"team_id": team_id, "user_id": user, "key_alias": "aegis-signed-" + user},
        )
        key = made.get("key") if status == 200 else None
        if not key:
            raise base.SetupError("POST /key/generate for %s answered %s: %s" % (name, status, str(made)[:300]))
        callers[name].update({"key": key, "team_id": team_id, "alias": alias})


def build_team_map(admin_key, run_dir):
    """Runs team_map.py from this folder against the proxy. Returns the map it wrote."""
    env = dict(os.environ)
    env["LITELLM_MASTER_KEY"] = admin_key
    out = subprocess.run(
        [
            sys.executable,
            "-B",
            str(HERE / "team_map.py"),
            "--litellm",
            "http://127.0.0.1:%d" % LITELLM_PORT,
            "--skip-prefix",
            SKIP_PREFIX,
            "--out",
            str(run_dir / MAP_FILE),
        ],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    if out.returncode != 0:
        raise base.SetupError("team_map.py failed: " + (out.stderr or out.stdout).strip()[-400:])
    return json.loads((run_dir / MAP_FILE).read_text(encoding="utf-8"))


def remove_callers(admin_key, callers):
    """Takes the keys and users of this run out of the proxy's database again. The teams stay."""
    keys = [c["key"] for c in callers.values() if c.get("key")]
    if keys:
        admin_api(admin_key, "POST", "/key/delete", {"keys": keys})
    users = [c["user"] for c in callers.values() if c.get("user")]
    if users:
        admin_api(admin_key, "POST", "/user/delete", {"user_ids": users})


# --------------------------------------------------------------------------- the checks


def call(key, tool, arguments=None, headers=None):
    """A tools/call with a request id of its own. Returns (request id, message)."""
    request_id = "signed-" + uuid.uuid4().hex
    all_headers = {"x-request-id": request_id}
    all_headers.update(headers or {})
    _, message = mcp(key, "tools/call", {"name": tool, "arguments": arguments or {}}, all_headers)
    return request_id, message


def denied_with(message, code):
    return base.is_error(message) and code in base.result_text(message)


def journal_for(run_dir, request_id):
    return [r for r in base.journal(run_dir) if r.get("correlationId") == request_id]


def part_one(run_dir, checks, key, tools, observed):
    """Aegis verifies the token and has no claim-to-group rule."""
    without_token = [r for r in relayed() if r["token"] is None]
    observed["requests_without_token"] = sorted(
        "%s %s -> %s" % (r["http"], r["rpc"] or "", r["status"]) for r in without_token
    )
    checks.check(
        "every request the proxy sent without a token while it started was answered 401 by Aegis",
        all(r["status"] == 401 for r in without_token),
        observed["requests_without_token"],
    )
    _, listed = mcp(key, "tools/list", {})
    observed["tool_prefix"] = base.prefix_seen(listed)
    if tools["prefix"] == "auto":
        tools["prefix"] = SERVER_PREFIX if observed["tool_prefix"] is None else observed["tool_prefix"]
    for name in ("read", "write", "other"):
        tools[name] = tools["prefix"] + tools["aegis_" + name]
    checks.check(
        "tools/list through the proxy works after those refusals: a verified caller without a group is"
        " offered the two read tools and not the write tool",
        base.tool_names(listed) == sorted([tools["read"], tools["other"]]),
        listed,
    )
    before = list(Backend.seen)
    request_id, called = call(key, tools["read"])
    checks.check(
        "without a claim-to-group rule the read call is denied with POLICY_DENIED",
        denied_with(called, "POLICY_DENIED"),
        called,
    )
    checks.check("that denied call did not reach the backend", Backend.seen == before, Backend.seen)
    return request_id


def part_two(run_dir, checks, key, tools, expected, observed):
    """Aegis also maps act.sub to a project group. `expected` names the caller the key stands for."""
    _, listed = mcp(key, "tools/list", {})
    checks.check(
        "with the rule, tools/list offers the mapped group its write tool as well",
        base.tool_names(listed) == sorted([tools["read"], tools["write"], tools["other"]]),
        listed,
    )
    before = list(Backend.seen)
    read_id, called = call(key, tools["read"])
    checks.check(
        "the same read call is now admitted and returns the backend result",
        not base.is_error(called) and "job-1" in base.result_text(called),
        called,
    )
    checks.check("the admitted call reached the backend once", Backend.seen == before + ["GET /jobs"], Backend.seen)

    sent = relayed_call(read_id)
    token = token_summary(sent)
    observed["token"] = token
    status, text = base.http_call("GET", ISSUER + JWKS_PATH)
    try:
        key_ids = [k.get("kid") for k in json.loads(text).get("keys", [])]
    except ValueError:
        key_ids = []
    checks.check(
        "the token on that call is RS256, signed with the key the proxy publishes, for the configured issuer"
        " and audience, and lives 300 seconds or less",
        token is not None
        and token["alg"] == "RS256"
        and (sent["header"] or {}).get("kid") in key_ids
        and token["iss"] == ISSUER
        and token["aud"] == AUDIENCE
        and token["lifetime_seconds"] is not None
        and 0 < token["lifetime_seconds"] <= 300,
        token,
    )
    claims = (sent or {}).get("claims") or {}
    token_sub = claims.get("sub")
    token_team = (claims.get("act") or {}).get("sub") if isinstance(claims.get("act"), dict) else None
    checks.check(
        "the token names the caller this key stands for: sub is %s and act.sub is %s"
        % (expected["sub_text"], expected["team_text"]),
        token_sub is not None
        and (expected["sub"] is None or token_sub == expected["sub"])
        and token_team == expected["team"],
        token,
    )
    records = journal_for(run_dir, read_id)
    observed["journal"] = [
        {k: r.get(k) for k in ("event", "actor", "effectiveSubject", "issuer", "authMethod", "actorChain", "outcome")}
        for r in records
    ]
    checks.check(
        "Aegis journals the caller from the token: the user is its sub, the actor is its act.sub, the method is"
        " jwt:RS256 and the issuer is the proxy",
        len(records) >= 1
        and token_sub is not None
        and all(
            r.get("effectiveSubject") == token_sub
            and r.get("actor") == token_team
            and r.get("authMethod") == "jwt:RS256"
            and r.get("issuer") == ISSUER
            for r in records
        ),
        observed["journal"] or base.journal(run_dir)[-2:],
    )

    # A client that names another user and another group in headers. LiteLLM copies them to Aegis.
    before = list(Backend.seen)
    spoof = {"x-aegis-user": "mallory", "x-aegis-groups": OTHER_GROUP}
    spoof_id, called = call(key, tools["other"], headers=spoof)
    sent_spoof = relayed_call(spoof_id)
    records = journal_for(run_dir, spoof_id)
    everything = json.dumps(base.journal(run_dir))
    checks.check(
        "a user and a group named in request headers reach Aegis and are not believed: the call is decided and"
        " journaled for the caller in the token",
        sent_spoof is not None
        and sent_spoof["asserted_user"] == "mallory"
        and denied_with(called, "POLICY_DENIED")
        and len(records) >= 1
        and all(r.get("effectiveSubject") == token_sub and r.get("actor") == token_team for r in records)
        and "mallory" not in everything
        and Backend.seen == before,
        (called, [(r.get("effectiveSubject"), r.get("actor")) for r in records], sent_spoof and sent_spoof["asserted_user"]),
    )
    _, called = call(key, tools["other"])
    checks.check(
        "a call outside the mapped group is refused with POLICY_DENIED and does not reach the backend",
        denied_with(called, "POLICY_DENIED") and Backend.seen == before,
        (called, Backend.seen),
    )
    _, called = call(key, tools["write"], {"jobId": "job-1"})
    checks.check(
        "a write by a caller in the mapped group is held with APPROVAL_REQUIRED and does not reach the backend",
        denied_with(called, "APPROVAL_REQUIRED") and Backend.seen == before,
        (called, Backend.seen),
    )
    return sent


def direct_checks(checks, python, sent, other_team):
    """Aegis asked directly: no token, a real token, and three tokens that are not the proxy's."""
    status, text = aegis_direct(None)
    checks.check("a request to Aegis without a token is answered 401", status == 401, (status, text))
    token = (sent or {}).get("token")
    if not token:
        for name in (
            "the token the proxy signed is accepted by Aegis when it is presented directly",
            "the same token with one claim changed is answered 401",
            "a token with the same claims and key id, signed by another key, is answered 401",
            "a token with the same claims that claims to need no signature is answered 401",
        ):
            checks.check(name, False, "no token was seen on the admitted call, so this could not be tried")
        return
    status, text = aegis_direct(token)
    checks.check(
        "the token the proxy signed is accepted by Aegis when it is presented directly", status == 200, (status, text)
    )
    # The claim that decides the group, pointed at another team.
    status, text = aegis_direct(tampered(token, "act/sub", other_team))
    checks.check("the same token with one claim changed is answered 401", status == 401, (status, text))
    kid = (sent["header"] or {}).get("kid")
    status, text = aegis_direct(forged(python, sent["claims"], kid))
    checks.check(
        "a token with the same claims and key id, signed by another key, is answered 401", status == 401, (status, text)
    )
    status, text = aegis_direct(unsigned(sent["claims"], kid))
    checks.check(
        "a token with the same claims that claims to need no signature is answered 401", status == 401, (status, text)
    )


def other_callers(run_dir, checks, admin_key, callers, tools, team_map, observed):
    """Database mode only: the other team, a team that is not in the map, and the admin key."""
    checks.check(
        "team_map.py mapped the two project teams from the proxy's own team list and left the third out",
        team_map.get(callers["alice"]["team_id"]) == DEMO_GROUP
        and team_map.get(callers["bob"]["team_id"]) == OTHER_GROUP
        and callers["carol"]["team_id"] not in team_map,
        {"teams_in_map": len(team_map), "groups": sorted(set(team_map.values()))},
    )
    bob, carol = callers["bob"], callers["carol"]
    _, listed = mcp(bob["key"], "tools/list", {})
    before = list(Backend.seen)
    own_id, own = call(bob["key"], tools["other"])
    reached = list(Backend.seen)
    _, foreign = call(bob["key"], tools["read"])
    sent = relayed_call(own_id)
    claims = (sent or {}).get("claims") or {}
    checks.check(
        "a key of the other team gets the other group and nothing else: its own read is admitted, the read of"
        " the demo project is denied with POLICY_DENIED, and the write tool is not offered",
        not base.is_error(own)
        and "other-1" in base.result_text(own)
        and reached == before + ["GET /other/jobs"]
        and denied_with(foreign, "POLICY_DENIED")
        and Backend.seen == reached
        and base.tool_names(listed) == sorted([tools["read"], tools["other"]])
        and claims.get("sub") == bob["user"]
        and (claims.get("act") or {}).get("sub") == bob["team_id"],
        (own, foreign, base.tool_names(listed), token_summary(sent)),
    )
    before = list(Backend.seen)
    first_id, first = call(carol["key"], tools["read"])
    _, second = call(carol["key"], tools["other"])
    sent = relayed_call(first_id)
    claims = (sent or {}).get("claims") or {}
    checks.check(
        "a key of a team that is not in the map is verified and gets no group: both reads are denied with"
        " POLICY_DENIED",
        denied_with(first, "POLICY_DENIED")
        and denied_with(second, "POLICY_DENIED")
        and Backend.seen == before
        and (claims.get("act") or {}).get("sub") == carol["team_id"],
        (first, second, token_summary(sent)),
    )
    admin_id, called = call(admin_key, tools["read"])
    sent = relayed_call(admin_id)
    observed["admin_key_token"] = token_summary(sent)
    claims = (sent or {}).get("claims") or {}
    checks.check(
        "the admin key's token names no team (act.sub is %s) and gets no group: the read is denied with"
        " POLICY_DENIED" % NO_TEAM_CLAIM,
        denied_with(called, "POLICY_DENIED")
        and Backend.seen == before
        and (claims.get("act") or {}).get("sub") == NO_TEAM_CLAIM,
        (called, observed["admin_key_token"]),
    )
    records = journal_for(run_dir, own_id) + journal_for(run_dir, first_id)
    pairs = {(r.get("effectiveSubject"), r.get("actor")) for r in records}
    checks.check(
        "each key's calls are journaled under its own user and its own team",
        pairs == {(bob["user"], bob["team_id"]), (carol["user"], carol["team_id"])},
        sorted(str(p) for p in pairs),
    )


# --------------------------------------------------------------------------- main


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--aegis-jar", required=True, help="aegis-gateway-<version>-all.jar")
    parser.add_argument("--litellm", required=True, help="the litellm launcher of the environment under test")
    parser.add_argument("--java", default="java")
    parser.add_argument("--run-dir", help="where configs, logs and the audit journal go (default: a temp dir)")
    parser.add_argument(
        "--with-database",
        action="store_true",
        help="give the proxy the database named by the DATABASE_URL environment variable, and test with keys and"
        " teams made in it",
    )
    parser.add_argument(
        "--tool-prefix",
        default=SERVER_PREFIX,
        help='what LiteLLM puts in front of an Aegis tool name (default "%s"), or "auto" to take it from the'
        " first listing" % SERVER_PREFIX,
    )
    parser.add_argument("--startup-seconds", type=int, help="time allowed for the proxy to start (default 180, 900 with a database)")
    parser.add_argument("--result-file", help="also write the result as JSON to this file (compat_matrix.py reads it)")
    args = parser.parse_args()

    checks = base.Checks()
    backend = aegis = litellm = None
    version = None
    observed = {}
    callers = {}
    admin_key = "sk-" + secrets.token_hex(24)
    run_dir = pathlib.Path(args.run_dir) if args.run_dir else pathlib.Path(tempfile.mkdtemp(prefix="aegis-litellm-signed-"))
    mode = "with a database" if args.with_database else "without a database"

    def write_result(setup_problem=None):
        if not args.result_file:
            return
        result = {
            "litellm": version,
            "path": "signed",
            "database": bool(args.with_database),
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

    def start_aegis(config, log_name, env):
        log = run_dir / log_name
        with open(log, "w", encoding="utf-8") as out:
            process = subprocess.Popen(
                [args.java, "-jar", args.aegis_jar, "--config", str(run_dir / config)],
                cwd=str(run_dir),
                env=env,
                stdout=out,
                stderr=subprocess.STDOUT,
            )
        base.wait_for("http://127.0.0.1:%d/healthz" % AEGIS_PORT, "Aegis", process, log, 60)
        return process

    try:
        if not pathlib.Path(args.aegis_jar).is_file():
            raise base.SetupError("no such jar: " + args.aegis_jar)
        if not pathlib.Path(args.litellm).is_file():
            raise base.SetupError("no such litellm launcher: " + args.litellm)
        args.aegis_jar = str(pathlib.Path(args.aegis_jar).resolve())  # Java is started in the run folder
        version = base.litellm_version(args.litellm)
        python = env_python(args.litellm)
        print("LiteLLM version under test: %s, signed path, %s" % (version, mode))
        if args.with_database:
            if not os.environ.get("DATABASE_URL"):
                raise base.SetupError("--with-database needs the DATABASE_URL environment variable")
            if not can_use_database(python):
                raise base.SetupError(
                    "the environment under test has no prisma package with a generated client, so LiteLLM %s"
                    " cannot use a database from it. Install prisma and run `prisma generate` with LiteLLM's"
                    " schema, or run without --with-database." % version
                )
        for port in (BACKEND_PORT, AEGIS_PORT, LITELLM_PORT):
            if not base.port_is_free(port):
                raise base.SetupError("port %d is in use; this test uses fixed ports" % port)

        run_dir.mkdir(parents=True, exist_ok=True)
        stale = run_dir / "audit.jsonl"
        if stale.exists():
            stale.unlink()
        values = {
            "backend": BACKEND_PORT,
            "relay": BACKEND_PORT,
            "aegis": AEGIS_PORT,
            "issuer": ISSUER,
            "audience": AUDIENCE,
            "jwks_path": JWKS_PATH,
            "demo_group": DEMO_GROUP,
            "other_group": OTHER_GROUP,
            "read_tool": AEGIS_READ_TOOL,
            "write_tool": AEGIS_WRITE_TOOL,
            "other_tool": AEGIS_OTHER_TOOL,
        }
        (run_dir / "aegis-signed-part1.yaml").write_text(AEGIS_CONFIG % dict(values, claim_groups=""), encoding="utf-8")
        (run_dir / "aegis-signed-part2.yaml").write_text(
            AEGIS_CONFIG % dict(values, claim_groups=CLAIM_GROUPS), encoding="utf-8"
        )
        (run_dir / "litellm-signed.yaml").write_text(
            LITELLM_CONFIG
            % dict(
                values,
                database="  database_url: os.environ/DATABASE_URL\n" if args.with_database else "",
                access='    access_groups: ["%s"]\n' % ACCESS_GROUP if args.with_database else "",
            ),
            encoding="utf-8",
        )

        env = dict(os.environ)
        env["LITELLM_MASTER_KEY"] = admin_key
        env["AEGIS_APPROVAL_KEY"] = secrets.token_hex(32)
        env["PYTHONUTF8"] = "1"  # litellm prints a banner that cp1252 consoles cannot encode
        env["LITELLM_LOCAL_MODEL_COST_MAP"] = "True"  # LiteLLM reads its bundled price list and does not fetch one
        env.pop("MCP_JWT_SIGNING_KEY", None)  # LiteLLM makes a key pair of its own for this run
        if not args.with_database:
            env.pop("DATABASE_URL", None)
        else:
            # LiteLLM runs the prisma command of its own environment to prepare the database.
            env["PATH"] = str(pathlib.Path(args.litellm).resolve().parent) + os.pathsep + env.get("PATH", "")
            if os.name == "nt":
                # LiteLLM watches the database engine with os.kill(pid, 0), which on Windows is not a
                # harmless probe. With the watchdog on, the proxy can stop itself a few minutes in.
                env.setdefault("PRISMA_HEALTH_WATCHDOG_ENABLED", "false")

        server = http.server.ThreadingHTTPServer(("127.0.0.1", BACKEND_PORT), Backend)
        backend = server
        threading.Thread(target=server.serve_forever, daemon=True).start()

        aegis = start_aegis("aegis-signed-part1.yaml", "aegis-part1.log", env)
        litellm_log = run_dir / "litellm.log"
        with open(litellm_log, "w", encoding="utf-8") as out:
            litellm = subprocess.Popen(
                [
                    args.litellm,
                    "--config",
                    str(run_dir / "litellm-signed.yaml"),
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
        startup = args.startup_seconds or (900 if args.with_database else 180)
        base.wait_for(
            "http://127.0.0.1:%d/health/liveliness" % LITELLM_PORT, "LiteLLM", litellm, litellm_log, startup
        )
        time.sleep(4)  # let the proxy finish the requests it makes on its own when it starts

        status, text = base.http_call("GET", ISSUER + JWKS_PATH)
        try:
            keys = json.loads(text).get("keys", [])
        except ValueError:
            keys = []
        checks.check(
            "the proxy publishes one RSA signing key with a key id at " + JWKS_PATH,
            status == 200 and len(keys) == 1 and keys[0].get("kty") == "RSA" and bool(keys[0].get("kid")),
            (status, text[:300]),
        )
        status, text = base.http_call("GET", ISSUER + DISCOVERY_PATH)
        try:
            observed["discovery_jwks_uri"] = json.loads(text).get("jwks_uri")
        except ValueError:
            observed["discovery_jwks_uri"] = None

        tools = {
            "prefix": args.tool_prefix,
            "aegis_read": AEGIS_READ_TOOL,
            "aegis_write": AEGIS_WRITE_TOOL,
            "aegis_other": AEGIS_OTHER_TOOL,
        }
        if args.with_database:
            provision(admin_key, callers)
            team_map = build_team_map(admin_key, run_dir)
            key = callers["alice"]["key"]
            expected = {
                "sub": callers["alice"]["user"],
                "team": callers["alice"]["team_id"],
                "sub_text": "the key's user",
                "team_text": "the key's team id",
            }
            other_team = callers["bob"]["team_id"]
        else:
            team_map = {NO_TEAM_CLAIM: DEMO_GROUP}
            (run_dir / MAP_FILE).write_text(json.dumps(team_map, indent=2) + "\n", encoding="utf-8")
            key = admin_key
            expected = {
                "sub": None,
                "team": NO_TEAM_CLAIM,
                "sub_text": "set",
                "team_text": "the signer's value for a key without a team, " + NO_TEAM_CLAIM,
            }
            other_team = "another-team"

        part_one(run_dir, checks, key, tools, observed)

        base.stop(aegis)
        deadline = time.time() + 20
        while time.time() < deadline and not base.port_is_free(AEGIS_PORT):
            time.sleep(0.25)
        aegis = start_aegis("aegis-signed-part2.yaml", "aegis-part2.log", env)

        sent = part_two(run_dir, checks, key, tools, expected, observed)
        direct_checks(checks, python, sent, other_team)
        if args.with_database:
            other_callers(run_dir, checks, admin_key, callers, tools, team_map, observed)

        observed["backend_requests"] = list(Backend.seen)
        everything = relayed()
        observed["requests_with_token"] = len([r for r in everything if r["token"] is not None])
        # The proxy also sends requests without a token between the checks. A request that arrived
        # while Aegis was being restarted was answered by the relay (502) and says nothing about Aegis.
        later = [r for r in everything if r["token"] is None][len(observed["requests_without_token"]):]
        observed["requests_without_token_later"] = sorted(
            "%s %s -> %s" % (r["http"], r["rpc"] or "", r["status"]) for r in later
        )
        checks.check(
            "every request the proxy sent without a token during the checks was answered 401 by Aegis as well",
            all(r["status"] == 401 for r in later if r["status"] != 502),
            observed["requests_without_token_later"],
        )
        records = base.journal(run_dir)
        observed["mcp_protocol_versions"] = sorted({str(r["protocolVersion"]) for r in records if r.get("protocolVersion")})
        observed["auth_methods"] = sorted({str(r["authMethod"]) for r in records if r.get("authMethod")})
    except base.SetupError as e:
        print("SETUP PROBLEM: " + str(e))
        write_result(setup_problem=str(e))
        return 2
    finally:
        if callers and litellm is not None and litellm.poll() is None:
            remove_callers(admin_key, callers)
        base.stop(litellm)
        base.stop(aegis)
        if backend is not None:
            backend.shutdown()
            backend.server_close()

    write_result()
    failed = checks.failed
    print("")
    print("Run directory (configs, logs, audit journal): " + str(run_dir))
    token = observed.get("token") or {}
    print(
        "Token on the admitted call: sub %r, act.sub %r, lifetime %s s, claims %s"
        % (token.get("sub"), (token.get("act") or {}).get("sub"), token.get("lifetime_seconds"), token.get("claim_names"))
    )
    print(
        "Requests the proxy sent without a token: %d while it started, %d during the checks"
        % (len(observed.get("requests_without_token", [])), len(observed.get("requests_without_token_later", [])))
    )
    print("%d checks, %d failed, LiteLLM %s, signed path, %s" % (len(checks.rows), len(failed), version, mode))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
