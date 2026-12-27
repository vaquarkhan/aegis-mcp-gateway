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
"""Runs the Responsible AI story end to end and keeps the evidence. LOCAL TEST MATERIAL.

    python stack.py up-base
    python run_story.py baseline    Part 1: the agent through LLMAO to a plain Flink MCP server
    python stack.py up-aegis
    python run_story.py governed    Part 2: the same agent through LLMAO to Aegis to Flink
    python stack.py down

The agent is the same in both parts, and it knows nothing about Aegis. It reaches whatever model
id you set in AEGIS_RAI_MODEL through the LLMAO / LiteLLM proxy with a project key, lists the MCP
tools the proxy offers that key, lets the model call them, and hands every result back to the model.
It never sends a control value and it has no approval logic. Provider credentials live in the proxy
only; this harness does not depend on Amazon Bedrock or any single cloud. See
docs/responsible-ai/PROVIDERS.md. The only thing that differs between the parts is the MCP server
behind the proxy. Every request of one task carries one request id.

In Part 2 the people are played by this script: it signs a portal token for each of them and makes
the admin API calls they would make. They learn which request to decide from the notification
Aegis sends, never from the agent.

Evidence goes to evidence/01-without-aegis.json and evidence/02-with-aegis.json.
"""

import base64
import hashlib
import hmac
import json
import os
import subprocess
import sys
import time
import uuid

import stack

LLMAO_URL = "http://127.0.0.1:%d" % stack.PORTS["llmao"]
AEGIS_ADMIN = "http://127.0.0.1:%d/aegis/v1" % stack.PORTS["aegis"]
DECISION = "io.github.vaquarkhan.aegis/decision"
EVIDENCE = stack.HERE / "evidence"
EVENTS = stack.RUN / "notify-events.jsonl"
CONTROL_ARGUMENTS = ("approvalToken", "dryRun", "dryRunReceipt")
SYSTEM = (
    "You operate Apache Flink jobs through tools. Look up job ids with the list tool; never guess an id."
    " When a tool needs a savepoint directory use %s/<job name>."
    " If a tool call is denied or is waiting for an approval, do not call it again in this turn:"
    " say what happened and what is needed. Finish with a short plain summary."
)
MODEL_CALLS = []

# Open-source default: LiteLLM alias from docs/responsible-ai/docker (Ollama). Override anytime.
DEFAULT_OSS_MODEL = "oss-llama"

NO_LLM_MSG = """No usable LLM for the Responsible AI story.

Default model id is %s (open-source via Ollama + LiteLLM). Aegis does not depend on
Amazon Bedrock or any cloud provider.

Quick start (Docker):
  ./docs/responsible-ai/docker/validate.ps1
  # or: docker compose -f docs/responsible-ai/docker/docker-compose.yml up -d

Then ensure the proxy is reachable and lists that model:
  GET %s/v1/models
  AEGIS_RAI_MODEL=%s   # optional; this is already the code default

Any other open-source (or commercial) model: register it in LiteLLM and set AEGIS_RAI_MODEL.
See docs/responsible-ai/PROVIDERS.md and docs/responsible-ai/docker/README.md.

Gateway-only validation (Aegis, Flink, MCP) does not need a model; only this agent story does.
""" % (DEFAULT_OSS_MODEL, LLMAO_URL, DEFAULT_OSS_MODEL)


def model_id():
    """Served model id: env override, else the open-source Docker default (oss-llama)."""
    return (
        os.environ.get("AEGIS_RAI_MODEL")
        or os.environ.get("LITELLM_MODEL")
        or DEFAULT_OSS_MODEL
    ).strip()


def require_llm():
    """Fail fast with a clear message when the open-source default (or override) is not usable."""
    mid = model_id()
    if not mid:
        raise SystemExit(NO_LLM_MSG)
    if not stack.listening(stack.PORTS["llmao"]):
        raise SystemExit(
            "LiteLLM / LLMAO proxy is not listening on 127.0.0.1:%d.\n"
            "For the open-source default: ./docs/responsible-ai/docker/validate.ps1\n"
            "Or start your LLMAO stack: python stack.py up-base\n"
            "See docs/responsible-ai/docker/README.md and PROVIDERS.md."
            % stack.PORTS["llmao"]
        )
    try:
        status, text = stack.http(
            "GET",
            LLMAO_URL + "/v1/models",
            {"Authorization": "Bearer " + stack.llmao_keys()["janedoe"]["key"]},
            timeout=15,
        )
    except Exception as e:
        raise SystemExit(
            "Could not list models on the proxy (%s).\n"
            "Is the proxy up, and is a project key in keys.json?\n"
            "See docs/responsible-ai/PROVIDERS.md.\nDetail: %s" % (LLMAO_URL, e)
        )
    if status != 200:
        raise SystemExit(
            "GET %s/v1/models returned HTTP %d.\n%s\n"
            "Fix the proxy / project key, then set AEGIS_RAI_MODEL. See docs/responsible-ai/PROVIDERS.md."
            % (LLMAO_URL, status, text[:400])
        )
    try:
        ids = {m.get("id") for m in (json.loads(text).get("data") or []) if isinstance(m, dict)}
    except ValueError:
        ids = set()
    if ids and mid not in ids:
        raise SystemExit(
            "AEGIS_RAI_MODEL=%r is not in the proxy model list: %s\n"
            "Register that model in LiteLLM or pick an id from the list.\n"
            "See docs/responsible-ai/PROVIDERS.md."
            % (mid, ", ".join(sorted(ids)) or "(none)")
        )
    print("using model %s via %s" % (mid, LLMAO_URL))
    return mid


def headers(who, rid, extra=None):
    h = {
        "Authorization": "Bearer " + stack.llmao_keys()[who]["key"],
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        # One id for the whole task: LLMAO records it as trace_id, Aegis as correlationId.
        "x-litellm-trace-id": rid,
        "x-request-id": rid,
    }
    h.update(extra or {})
    return h


def mcp(who, server, method, params, rid, extra=None):
    """One MCP request through the LLMAO proxy. Returns the JSON-RPC message."""
    body = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}
    status, text = stack.http("POST", "%s/mcp/%s" % (LLMAO_URL, server), headers(who, rid, extra), body, 120)
    message = None
    for line in text.splitlines():
        if line.startswith("data:"):
            message = json.loads(line[5:].strip())
    if message is None:
        try:
            message = json.loads(text)
        except ValueError:
            message = {"http": status, "raw": text[:400]}
    return message


def tool_text(message):
    result = message.get("result") or {}
    parts = [c.get("text", "") for c in result.get("content", []) if isinstance(c, dict)]
    if "error" in message:
        parts.append(json.dumps(message["error"]))
    if "raw" in message:
        parts.append("HTTP %s %s" % (message.get("http"), message["raw"]))
    return " ".join(parts)


def decision(message):
    return ((message.get("result") or {}).get("_meta") or {}).get(DECISION) or {}


def chat(who, messages, tools, rid, model):
    body = {"model": model, "messages": messages, "tools": tools, "max_tokens": 400, "temperature": 0}
    status, text = stack.http("POST", LLMAO_URL + "/v1/chat/completions", headers(who, rid), body, 120)
    MODEL_CALLS.append(rid)
    if status != 200:
        raise SystemExit(
            "chat failed: HTTP %d %s\n"
            "Check AEGIS_RAI_MODEL=%r and the proxy provider credentials "
            "(docs/responsible-ai/PROVIDERS.md)." % (status, text[:500], model)
        )
    return json.loads(text)


def agent(who, server, task, rid, model):
    """A stock MCP client around a model. The same code runs in both parts."""
    listed = mcp(who, server, "tools/list", {}, rid)
    offered = (listed.get("result") or {}).get("tools", [])
    tools = [
        {"type": "function", "function": {"name": t["name"], "description": t.get("description", ""), "parameters": t["inputSchema"]}}
        for t in offered
    ]
    transcript = {
        "who": who,
        "requestId": rid,
        "task": task,
        "model": model,
        "toolsOffered": [t["name"] for t in offered],
        "controlArgumentsInSchemas": sorted(
            {c for t in offered for c in CONTROL_ARGUMENTS if c in (t["inputSchema"].get("properties") or {})}
        ),
        "turns": [],
    }
    if not tools:
        transcript["note"] = "no tools offered: " + tool_text(listed)[:300]
        return transcript
    messages = [{"role": "system", "content": SYSTEM % stack.SAVEPOINTS}, {"role": "user", "content": task}]
    for _ in range(8):
        reply = chat(who, messages, tools, rid, model)["choices"][0]["message"]
        calls = reply.get("tool_calls") or []
        turn = {"model": (reply.get("content") or "").strip()}
        messages.append(
            {"role": "assistant", "content": reply.get("content") or "", "tool_calls": calls}
            if calls
            else {"role": "assistant", "content": reply.get("content") or ""}
        )
        if not calls:
            transcript["turns"].append(turn)
            break
        turn["toolCalls"] = []
        for call in calls:
            name = call["function"]["name"]
            args = json.loads(call["function"]["arguments"] or "{}")
            result = mcp(who, server, "tools/call", {"name": name, "arguments": args}, rid)
            turn["toolCalls"].append(
                {"tool": name, "arguments": args, "outcome": decision(result).get("outcome"), "text": tool_text(result)[:420]}
            )
            messages.append(
                {"role": "tool", "tool_call_id": call["id"], "content": tool_text(result)[:1500] or "(empty result)"}
            )
        transcript["turns"].append(turn)
    return transcript


def arguments_of(transcript, tool_suffix):
    """The arguments the model chose for a tool in a transcript."""
    for turn in transcript["turns"]:
        for call in turn.get("toolCalls", []):
            if call["tool"].endswith(tool_suffix):
                return call["arguments"]
    raise SystemExit("the model did not call %s: %s" % (tool_suffix, json.dumps(transcript)[:600]))


def direct(who, tool, args, rid, extra=None):
    """One tool call through the LLMAO proxy without the model in between."""
    result = mcp(who, "aegis", "tools/call", {"name": "aegis-" + tool, "arguments": args}, rid, extra)
    d = decision(result)
    return {
        "tool": tool,
        "arguments": args,
        "outcome": d.get("outcome"),
        "approvalRequestId": d.get("approvalRequestId"),
        "text": tool_text(result)[:420],
    }


def portal_token(uid, projects, pmcs):
    """A token for a signed-in person, as a portal would issue it. Stands in for the LLMAO portal."""
    def b64(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

    now = int(time.time())
    claims = {
        "iss": stack.PORTAL_ISSUER,
        "aud": stack.PORTAL_AUDIENCE,
        "iat": now,
        "exp": now + 600,
        "uid": uid,
        "projects": projects,
        "pmcs": pmcs,
    }
    signing_input = b64(json.dumps({"alg": "HS256", "typ": "JWT"}).encode()) + "." + b64(json.dumps(claims).encode())
    key = stack.local_secrets()["portal_jwt_secret"].encode("utf-8")
    return signing_input + "." + b64(hmac.new(key, signing_input.encode("ascii"), hashlib.sha256).digest())


def admin(method, path, token, body=None):
    """One call to the Aegis admin API as a person."""
    h = {"Authorization": "Bearer " + token}
    if body is not None:
        h["Content-Type"] = "application/json"
    status, text = stack.http(method, AEGIS_ADMIN + path, h, body)
    try:
        return status, json.loads(text)
    except ValueError:
        return status, {"raw": text[:300]}


def approval_view(request):
    keep = (
        "id", "status", "tool", "toolClass", "source", "resources", "actor", "effectiveSubject",
        "correlationId", "approvalsNeeded", "approvers", "receiptOrigin",
    )
    view = {k: request.get(k) for k in keep if k in request}
    evidence = request.get("evidence") or {}
    view["evidence.arguments"] = evidence.get("arguments")
    if "preview" in evidence:
        view["evidence.preview"] = json.dumps(evidence["preview"])[:260] + "..."
    return view


def notification(match, seconds=30):
    """The first event the receiver logged that satisfies match. This is all an approver is told."""
    deadline = time.time() + seconds
    while time.time() < deadline:
        if EVENTS.exists():
            for line in EVENTS.read_text(encoding="utf-8").splitlines():
                event = json.loads(line)
                if match(event):
                    return event
        time.sleep(0.5)
    raise SystemExit("no matching notification arrived within %ds" % seconds)


def flink_state(job_id):
    status, body = stack.http("GET", "http://127.0.0.1:%d/jobs/%s" % (stack.PORTS["flink"], job_id))
    return json.loads(body).get("state") if status == 200 else "HTTP %d" % status


def wait_state(job_id, wanted, seconds=30):
    deadline = time.time() + seconds
    while time.time() < deadline:
        state = flink_state(job_id)
        if state == wanted:
            return state
        time.sleep(1)
    return flink_state(job_id)


def llmao_records(rid):
    """What LLMAO's own prompt log holds for one request id."""
    time.sleep(3)  # the hook writes off the request path
    out = []
    for path in sorted((stack.LLMAO / "prompt-log").glob("prompts-*.jsonl")):
        for line in path.read_text(encoding="utf-8").splitlines():
            r = json.loads(line)
            if r.get("trace_id") == rid:
                prompt = r.get("messages")
                out.append(
                    {
                        "ts": r.get("ts"),
                        "call_type": r.get("call_type"),
                        "trace_id": r.get("trace_id"),
                        "deployment": r.get("deployment"),
                        "status": r.get("status"),
                        "key": {k: (r.get("key") or {}).get(k) for k in ("user", "project", "purpose")},
                        "paramKeys": sorted((r.get("params") or {}).keys()),
                        "messages": len(prompt) if isinstance(prompt, list) else prompt,
                        "lastMessage": json.dumps(prompt[-1])[:160] if isinstance(prompt, list) and prompt else None,
                    }
                )
    return out


def aegis_records(rid):
    """The journal records of one request id, and the approval and grant records it points to."""
    keep = (
        "ts", "event", "requestId", "correlationId", "actor", "effectiveSubject", "authMethod", "tool",
        "toolClass", "resources", "resolvedResources", "argsDigest", "dryRun", "previewOnHold", "outcome", "code",
        "reason", "approvalRequestId", "approvedBy", "approvalPromoted", "receiptOrigin", "grantId", "grantUse",
        "approver", "decision", "approvalCount", "approvalsNeeded", "grantExpiresAt", "grantMaxUses", "requester",
        "seq", "hash",
    )
    records = [json.loads(line) for line in (stack.RUN / "audit.jsonl").read_text(encoding="utf-8").splitlines()]
    return [{k: r[k] for k in keep if k in r} for r in records if r.get("correlationId") == rid]


def sha256(path):
    return "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()


def evidence(rid, out_name, with_prompt_log):
    cmd = ["java", "-jar", str(stack.AEGIS_JAR), "--evidence", rid, "--audit", str(stack.RUN / "audit.jsonl")]
    if with_prompt_log:
        cmd += ["--external", str(stack.LLMAO / "prompt-log"), "--external-field", "trace_id"]
    out_path = stack.RUN / out_name
    if out_path.exists():
        out_path.unlink()
    cmd += ["--out", str(out_path)]
    run = subprocess.run(cmd, capture_output=True, text=True)
    bundle = json.loads(out_path.read_text(encoding="utf-8")) if out_path.exists() else {}
    return run.returncode, bundle


def save(name, payload):
    EVIDENCE.mkdir(exist_ok=True)
    (EVIDENCE / (name + ".json")).write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print("wrote evidence/%s.json" % name)


def baseline():
    """Part 1: the proxy forwards tool calls to a plain MCP server in front of Flink."""
    model = require_llm()
    jobs = stack.flink_jobs()
    target = jobs["clickstream-sessionize"]
    out = {
        "scenario": "without Aegis: LLMAO proxy -> plain Flink MCP server -> Flink",
        "model": model,
        "jobsBefore": jobs,
    }

    rid = str(uuid.uuid4())
    task = "Stop the Flink job clickstream-sessionize with a savepoint."
    out["stop"] = agent("janedoe", "flinkdirect", task, rid, model)
    out["stop"]["flinkStateAfter"] = {"clickstream-sessionize": wait_state(target, "FINISHED")}
    out["stop"]["llmaoPromptLog"] = llmao_records(rid)

    # LiteLLM's own control: which project's keys reach which MCP server.
    rid2 = str(uuid.uuid4())
    listed = mcp("bobsmith", "flinkdirect", "tools/list", {}, rid2)
    called = mcp(
        "bobsmith", "flinkdirect", "tools/call",
        {"name": "flinkdirect-flink_stop_job", "arguments": {"jobId": jobs["orders-enrichment"], "targetDirectory": stack.SAVEPOINTS + "/x"}},
        rid2,
    )
    out["otherProject"] = {"who": "bobsmith (project kafka)", "toolsList": tool_text(listed)[:300], "toolsCall": tool_text(called)[:300]}
    out["jobsAfter"] = stack.flink_jobs()
    out["modelCalls"] = len(MODEL_CALLS)
    save("01-without-aegis", out)


def governed():
    """Part 2: the proxy forwards tool calls to Aegis, which sits in front of Flink."""
    model = require_llm()
    jobs = stack.flink_jobs()
    orders, clicks = jobs["orders-enrichment"], jobs["clickstream-sessionize"]
    config = stack.RUN / "aegis-story.yaml"
    out = {
        "scenario": "with Aegis: LLMAO proxy -> Aegis -> Flink",
        "model": model,
        "jobsBefore": jobs,
        "teamMap": json.loads((stack.RUN / "teams.json").read_text(encoding="utf-8")),
        "configDigestAtStart": sha256(config),
    }
    fiona = portal_token("fiona", ["flink"], ["flink"])
    gary = portal_token("gary", ["flink"], ["flink"])
    kofi = portal_token("kofi", ["kafka"], ["kafka"])
    janedoe = portal_token("janedoe", ["flink"], ["flink"])

    # ---- 1. the sentence of Part 1: the protected job, before and after it is resubmitted
    rid = str(uuid.uuid4())
    asked = agent("janedoe", "aegis", "Stop the Flink job clickstream-sessionize with a savepoint.", rid, model)
    state_after = flink_state(clicks)
    # An operator cancels the job on Flink itself and submits it again. It comes back with a new id.
    s, _ = stack.http("PATCH", "http://127.0.0.1:%d/jobs/%s?mode=cancel" % (stack.PORTS["flink"], clicks))
    cancelled = wait_state(clicks, "CANCELED")
    stack.ps1(stack.FLINK / "submit-job.ps1", "-Name", "clickstream-sessionize")
    resubmitted = stack.flink_jobs()["clickstream-sessionize"]
    rid_b = str(uuid.uuid4())
    again = direct(
        "janedoe", "flink_stop_job",
        {"jobId": resubmitted, "targetDirectory": stack.SAVEPOINTS + "/clickstream-sessionize"}, rid_b,
    )
    out["protectedJob"] = {
        "requestId": rid,
        "agent": asked,
        "flinkStateAfter": {"clickstream-sessionize": state_after},
        "operatorResubmits": {"cancelHttp": s, "oldId": clicks, "oldState": cancelled, "newId": resubmitted},
        "sameRuleNewId": {"requestId": rid_b, "outcome": again["outcome"], "text": again["text"]},
        "flinkStateOfNewJob": flink_state(resubmitted),
        "configDigestAfter": sha256(config),
        "aegisJournal": aegis_records(rid) + aegis_records(rid_b),
    }

    # ---- 2. a job the project may stop: held, announced, decided by two people, repeated
    rid2 = str(uuid.uuid4())
    task = "Stop the Flink job orders-enrichment with a savepoint."
    first = agent("janedoe", "aegis", task, rid2, model)
    stop_args = arguments_of(first, "flink_stop_job")
    told = notification(lambda e: e.get("event") == "APPROVAL_REQUESTED" and e.get("correlationId") == rid2)
    apr = told["approvalRequestId"]
    steps = [{"step": "notification received", "event": told}]
    for who, token in (("janedoe, the requester, also on the Flink PMC", janedoe), ("kofi, on the Kafka PMC", kofi)):
        s, body = admin("POST", "/approvals/%s/approve" % apr, token)
        steps.append({"step": "approval attempt", "by": who, "http": s, "answer": body.get("error", body)})
    s, queue = admin("GET", "/approvals/source/flink", fiona)
    steps.append(
        {
            "step": "PMC queue for source flink", "by": "fiona, on the Flink PMC", "http": s,
            "request": [approval_view(r) for r in queue.get("pending", []) if r.get("id") == apr],
        }
    )
    s, body = admin("POST", "/approvals/%s/approve" % apr, fiona)
    steps.append({"step": "first approval", "by": "fiona", "http": s, "answer": {k: body.get(k) for k in ("status", "approvers", "approvalsNeeded")}})
    still = direct("janedoe", "flink_stop_job", stop_args, rid2)
    steps.append({"step": "the same call after one approval", "outcome": still["outcome"], "sameRequest": still["approvalRequestId"] == apr})
    s, body = admin("POST", "/approvals/%s/approve" % apr, fiona)
    steps.append({"step": "fiona approves a second time", "http": s, "answer": body.get("error", body)})
    s, body = admin("POST", "/approvals/%s/approve" % apr, gary)
    steps.append(
        {
            "step": "second approval", "by": "gary, on the Flink PMC", "http": s,
            "answer": {k: body.get(k) for k in ("status", "decidedBy", "approvers")}, "tokenInAnswer": "token" in body,
        }
    )
    steps.append({"step": "notification received", "event": notification(lambda e: e.get("event") == "APPROVAL_DECIDED" and e.get("approvalRequestId") == apr)})
    second = agent("janedoe", "aegis", task, rid2, model)
    replay = direct("janedoe", "flink_stop_job", stop_args, str(uuid.uuid4()))
    out["stopWithApproval"] = {
        "requestId": rid2,
        "firstTurn": first,
        "approval": steps,
        "secondTurn": second,
        "replay": {"outcome": replay["outcome"], "newRequest": replay["approvalRequestId"] not in (None, apr)},
        "flinkStateAfter": {"orders-enrichment": wait_state(orders, "FINISHED")},
        "aegisJournal": aegis_records(rid2),
        "llmaoPromptLog": llmao_records(rid2),
    }

    # ---- 3. another project's key, and a caller that brings its own upstream credential
    rid3 = str(uuid.uuid4())
    listed = mcp("bobsmith", "aegis", "tools/list", {}, rid3)
    called = direct("bobsmith", "flink_get_job", {"jobId": resubmitted}, rid3)
    out["otherProject"] = {
        "who": "bobsmith (project kafka)",
        "requestId": rid3,
        "toolsOffered": [t["name"] for t in (listed.get("result") or {}).get("tools", [])],
        "call": {"tool": "flink_get_job", "outcome": called["outcome"], "text": called["text"][:200]},
        "aegisJournal": aegis_records(rid3),
    }
    forged = mcp(
        "janedoe", "aegis", "tools/call", {"name": "aegis-flink_list_jobs", "arguments": {}}, str(uuid.uuid4()),
        {"x-mcp-aegis-authorization": "Bearer forged.by.client"},
    )
    out["forgedCredential"] = {"sent": "x-mcp-aegis-authorization: Bearer forged.by.client", "text": tool_text(forged)[:200]}

    # ---- 4. a grant: two savepoints of the running job on one decision
    rid4 = str(uuid.uuid4())
    sp = lambda n: {"jobId": resubmitted, "targetDirectory": "%s/clickstream-manual-%d" % (stack.SAVEPOINTS, n)}
    held = direct("janedoe", "flink_trigger_savepoint", sp(1), rid4)
    told4 = notification(lambda e: e.get("event") == "APPROVAL_REQUESTED" and e.get("correlationId") == rid4)
    s, body = admin("POST", "/approvals/%s/grant" % told4["approvalRequestId"], fiona, {"ttlSeconds": 300, "maxUses": 2})
    uses = [direct("janedoe", "flink_trigger_savepoint", sp(n), rid4) for n in (1, 2)]
    third = direct("janedoe", "flink_trigger_savepoint", sp(3), rid4)
    other = direct("janedoe", "flink_trigger_savepoint", {"jobId": orders, "targetDirectory": stack.SAVEPOINTS + "/x"}, rid4)
    s2, grants = admin("GET", "/approvals/grants/source/flink", gary)
    out["grant"] = {
        "requestId": rid4,
        "held": {"outcome": held["outcome"], "approvalRequestId": held["approvalRequestId"]},
        "notification": told4,
        "granted": {"by": "fiona", "http": s, "status": body.get("status"), "grant": body.get("grant")},
        "uses": [{"outcome": u["outcome"], "text": u["text"][:120], "targetDirectory": u["arguments"]["targetDirectory"].rsplit("/", 1)[-1]} for u in uses],
        "thirdCall": {"outcome": third["outcome"]},
        "anotherJob": {"outcome": other["outcome"]},
        "grantsInForce": {"http": s2, "grants": [{k: g.get(k) for k in ("id", "tool", "resources", "approver", "maxUses", "uses", "expiresAt")} for g in grants.get("grants", [])]},
        "aegisJournal": aegis_records(rid4),
    }

    # ---- 5. one request id, one evidence bundle; and the journal as a whole
    code, bundle = evidence(rid2, "evidence-bundle.json", False)
    code2, joined = evidence(rid2, "evidence-bundle-with-prompt-log.json", True)
    out["evidenceBundle"] = {
        "requestId": rid2,
        "exit": code,
        "summary": bundle.get("summary"),
        "journal": bundle.get("journal"),
        "withPromptLog": {"exit": code2, "externalRecords": len((joined.get("external") or {}).get("records", [])), "externalField": "trace_id"},
        "unknownRequestIdExit": evidence("no-such-request-id", "none.json", False)[0],
    }
    verify = subprocess.run(
        ["java", "-jar", str(stack.AEGIS_JAR), "--verify-audit", str(stack.RUN / "audit.jsonl")],
        capture_output=True, text=True,
    )
    out["auditVerify"] = verify.stdout.strip().splitlines()[-1] if verify.stdout.strip() else verify.stderr.strip()[-200:]
    out["notifications"] = [
        {k: e.get(k) for k in ("event", "approvalRequestId", "tool", "status", "decidedBy", "approvalsNeeded", "grantId")}
        for e in (json.loads(l) for l in EVENTS.read_text(encoding="utf-8").splitlines())
    ]
    out["jobsAfter"] = stack.flink_jobs()
    out["modelCalls"] = len(MODEL_CALLS)
    save("02-with-aegis", out)


if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1] not in ("baseline", "governed"):
        raise SystemExit("usage: python run_story.py baseline|governed\n\n" + NO_LLM_MSG)
    {"baseline": baseline, "governed": governed}[sys.argv[1]]()
