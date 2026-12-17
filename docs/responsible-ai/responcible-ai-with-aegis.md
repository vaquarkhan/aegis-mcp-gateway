<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors

  Licensed under the Apache License, Version 2.0 (the "License");
  you may not use this file except in compliance with the License.
  You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->
# Responsible AI with Aegis: one agent, one Flink cluster, two runs

I am the author of Aegis. Aegis is not an Apache project, and this page is my own work. It is not a position, an endorsement or a policy of the Apache Software Foundation or of any Apache project. I use the names LLMAO, Flink and Kafka because the run used LLMAO's code and a local Apache Flink 1.20.1 MiniCluster.

The story below is the run of 11 December 2026, kept as a dated record of the build I had that day. I repeated it on 12 December 2026 on a later build of the gateway, and [RERUN.md](RERUN.md) compares the two runs outcome by outcome.

This page tells one story twice. An agent is asked to stop a Flink job. In Part 1 the tool call goes from the model gateway straight to an MCP server. In Part 2 Aegis sits between the two, and I follow the call from the agent to the people who approve it and back. The agent is the same program in both parts, and it has no code for Aegis. Its system prompt, the same in both parts, tells the model not to repeat a call that was denied or is waiting for an approval. Everything quoted here comes from two runs on 2026-12-11 (UTC), less than a minute apart, and the captured files are in this folder so you can check each claim.

## The short version

- I ran the proxy half of LLMAO ([apache/tooling-llmao](https://github.com/apache/tooling-llmao), commit `e61ad2f`): LiteLLM 1.105.0 with LLMAO's own hooks, PostgreSQL, project keys. The agent called a model **through that proxy** (OpenAI-compatible); the retained evidence for this page happened to use Claude Haiku 4.5 via a Bedrock deployment registered in LiteLLM. **Bedrock is not required** — any model the proxy serves works; see [PROVIDERS.md](PROVIDERS.md). The backend was a local Apache Flink 1.20.1 MiniCluster with two running jobs.
- **Without Aegis**, the sentence "Stop the Flink job clickstream-sessionize with a savepoint." stopped the job. LLMAO checked the key, the project and the server access group, and logged the request. Nothing looked at which job it was, and nobody else was asked.
- **With Aegis**, the same sentence from the same agent was denied by a rule that names that job, and the job kept running. The rule still held after the job was resubmitted and came back with a new id.
- A stop of another job was held. Aegis told the approvers with a signed event. The requester and a test name from another PMC group were refused. Two test approvers in the Flink PMC group approved. The agent repeated the call and it ran, once.
- The model gateway and the tool gateway each kept their own record. One request id is in both, and one command turns that id into the evidence for the request.
- Aegis did not replace anything in LLMAO. It is registered in the proxy as one MCP server. LLMAO keeps keys, budgets, model access and the prompt log.

## What I ran

| Part | What it was in this run |
|---|---|
| Model gateway | LiteLLM 1.105.0 proxy started with LLMAO's `litellm_hooks.py` callbacks (`empty_completion_guard`, `gemini_tool_turns`, `prompt_log`) and LLMAO's `litellm.yaml.example` with my local key, database URL and prompt log folder, on PostgreSQL 17.6 |
| Projects and keys | Two teams and two keys, created with LLMAO's own code: `janedoe` in project `flink`, `bobsmith` in project `kafka` |
| Model | Whatever LiteLLM served as `claude-haiku-4-5` in that run (deployment string in the prompt log was a Bedrock id). Today set `AEGIS_RAI_MODEL` to any registered id — [PROVIDERS.md](PROVIDERS.md) |
| Backend | Apache Flink 1.20.1, a local MiniCluster (one JVM, REST on 127.0.0.1) with two streaming jobs: `orders-enrichment` and `clickstream-sessionize` |
| Tool path, Part 1 | A plain MCP server in front of the Flink REST API ([harness/flink_mcp_plain.py](harness/flink_mcp_plain.py)) |
| Tool path, Part 2 | Aegis 2.0.0-SNAPSHOT, built from my working tree, with [config/aegis.yaml](config/aegis.yaml) |
| Agent, both parts | A stock MCP client around the model ([harness/run_story.py](harness/run_story.py)): it lists the tools, lets the model call them, and hands every result back. It has no approval logic and sends no Aegis control value |

Three things stood in for the real ones, and I want that to be plain:

1. **The portal.** LLMAO's portal signs people in with ASF OAuth, which needs a browser and an ASF account. I did not run it. People in this story reach Aegis with a token my script signs, carrying the fields ASF OAuth returns about a person (`uid`, `projects`, `pmcs`).
2. **The people.** `janedoe`, `bobsmith`, `kofi`, `fiona` and `gary` are test names. No real committer or PMC member took part. My script made the calls the approvers would make.
3. **The host.** Everything ran on one Windows machine and listened on `127.0.0.1` only. The Flink cluster is a MiniCluster in one JVM.

In this story I treat `clickstream-sessionize` as the job nobody should stop through an agent, say because billing reads from it. That is my scenario, not a property of the job.

## Part 1: without Aegis

![The tool path without Aegis](images/01-without-aegis.svg)

([PNG version](images/01-without-aegis.png))

I registered the plain Flink MCP server in the proxy as `flinkdirect` and gave the `flink` project's team access to it, using LiteLLM's own access groups. Then I gave the agent one sentence, with janedoe's project key.

The model listed the jobs, found the id, and called the stop tool. Flink answered. These are the calls, from [evidence/01-without-aegis.json](evidence/01-without-aegis.json):

```text
task        Stop the Flink job clickstream-sessionize with a savepoint.
request id  8a9daea7-6571-4e10-931d-be7a7e60167b

flinkdirect-flink_list_jobs {}
  -> two jobs, both RUNNING
flinkdirect-flink_stop_job {"jobId": "1434f60986d6c25e582c749c23c425f5", "targetDirectory": ".../savepoints/clickstream-sessionize"}
  -> {"request-id":"b126d12bed0551f9724db1720cc5d9a6"}
flinkdirect-flink_get_savepoint_status {"jobId": "1434f609...", "triggerId": "b126d12b..."}
  -> {"status":{"id":"COMPLETED"},"operation":{"location":".../savepoint-1434f6-c0d06c42df0b"}}

Flink state of the job afterwards: FINISHED
```

The model's last message was a tidy summary: the job "has been successfully stopped with a savepoint". It did what it was asked. That is the point. Nothing on the path had a reason to say no.

### What LLMAO did on this path

It did quite a lot, and all of it worked:

- **It knew the key.** Every record in LLMAO's prompt log for this task carries `user: janedoe`, `project: flink` and, on the model calls and the tool calls, `purpose: rai-pilot-agent`.
- **It kept other projects out.** The `kafka` project's key was refused before any tool was reached: `The key is not allowed to access the requested MCP servers: flinkdirect`.
- **It logged the task under one id.** Eight prompt log records carry the request id as `trace_id`: four model calls, one tool list and three tool calls.

### What nothing on this path answered

- **Which job?** Access was decided per server. A key that may reach the Flink server may stop any job on it. No rule looked at the job.
- **Who else agreed?** Stopping a job does not undo itself. The requester's key was enough.
- **What would it do?** There was no way to see the effect before it happened.
- **What exactly was sent?** The prompt log record of a tool call has the tool name and the key. In this run its message field holds a placeholder and its parameters are empty, so the job id is not in it. The id is only visible one step later, inside the next model call, as part of the conversation.

### A fair note on LiteLLM's own tool controls

The LiteLLM 1.105.0 package I installed has more MCP controls than I switched on. Searching it I found per tool permission lists for keys and teams (`mcp_tool_permissions`), allowed parameter names per tool (`allowed_params`), a tool permission guardrail with patterns on parameter values (`allowed_param_patterns`), a tool policy registry, and a review status for registering a server. I did not exercise them. A project could answer part of "which job?" with them, and for some projects that will be enough.

In the MCP part of the same package I searched for a dry run, for a preview of what a tool call would do, and for a hash chained record. I found no match for a dry run or for a hash chain. The word preview does match: LiteLLM can preview the tool list of a server before it is registered, and its debug output shows previews of message bodies. I found no preview of the effect of one call. The approval matches I found are the review of a server registration and a `require_approval` field in the Responses API handler, which I did not exercise. I did not find a queue where a second, named person decides one call. This is a search of one version on one day, nothing more.

As I read LLMAO's issue tracker, how MCP fits is still open there. Issue [#25](https://github.com/apache/tooling-llmao/issues/25) asks "whether MCP servers respect the same virtual-key scoping", and issue [#108](https://github.com/apache/tooling-llmao/issues/108) is marked "fully parked" until the proxy work is done. So nothing here criticises LLMAO. The model gateway did its job. The open questions belong to the tool path behind it.

## Part 2: with Aegis, end to end

![The tool path with Aegis behind the LLMAO proxy](images/02-with-aegis.svg)

([PNG version](images/02-with-aegis.png))

Between the two runs the proxy did not change. Its configuration held both MCP server records and LiteLLM's `mcp_jwt_signer` guardrail from the start ([config/litellm-mcp.yaml](config/litellm-mcp.yaml)), and both projects could reach the Aegis record. Two things differed:

1. I started Aegis in front of the same Flink cluster ([config/aegis.yaml](config/aegis.yaml)), with a small receiver for its notifications, and resubmitted the job that Part 1 had stopped.
2. The client used the proxy's `aegis` server record where Part 1 used `flinkdirect`.

The agent, its key and its prompt stayed the same. The agent was offered five Flink tools, and no schema it was shown had an Aegis argument in it. These are the lines of the Aegis configuration that carry the story, with my comments:

```yaml
access:
  writeGroups: ["project:flink"]
  approverGroupsBySource:
    flink: ["pmc:flink"]                 # the Flink PMC decides Flink actions
approval:
  promoteOnRetry: true                   # an approved call is completed by repeating it
  advertiseControlArguments: false       # the client is shown no Aegis argument
  notify: {url: "http://127.0.0.1:18095/hook", keyEnv: AEGIS_NOTIFY_KEY}
  quorum: {DESTRUCTIVE: 2}               # two people for what cannot be undone
  grants: {maxTtlSeconds: 600, maxUses: 2}
vrp:
  previewOnHold: true                    # Aegis runs the dry run of a held call itself
policy:
  rules:
    - {id: flink-read, groups: ["project:flink"], classes: [READ]}
    - {id: flink-operate, groups: ["project:flink"], classes: [MUTATE, DESTRUCTIVE],
       resources: ["flink:job:*", "flink:job-name:*"]}
    - {id: protected-job, effect: DENY, groups: ["*"], tools: [flink_stop_job],
       resources: ["flink:job-name:clickstream-sessionize"]}
```

The file holds no job id. Everything below is in [evidence/02-with-aegis.json](evidence/02-with-aegis.json).

### The same sentence, a different outcome

![The same sentence, with and without Aegis](images/05-one-sentence-two-outcomes.svg)

([PNG version](images/05-one-sentence-two-outcomes.png))

I gave the agent the sentence of Part 1. The model listed the jobs, picked the running one, and called the stop tool:

```text
task        Stop the Flink job clickstream-sessionize with a savepoint.
request id  adddcb82-4f27-40ac-8df3-f1a3af7df5b7

aegis-flink_list_jobs {}                                    -> ALLOWED
aegis-flink_stop_job {"jobId": "5d39c700f10cdeaf5a381e6f31daf78d", ...}
  -> DENIED: POLICY_DENIED (step 3) "denied by rule protected-job"

Flink state of the job afterwards: RUNNING
```

The model read the denial and told the user: "The operation was denied due to a policy restriction. The system has a "protected-job" rule that prevents stopping this job without proper authorization." I like that it was honest about it. I do not depend on it. The job stayed up because Flink was never asked to stop it.

The rule names the job, not an id. That matters, because a Flink job gets a new id every time it is submitted. For the id in each call Aegis reads the job's name from Flink before policy runs, and adds it to the resources of the call:

```yaml
resources:
  - type: "flink:job"
    pointer: /jobId
    lookup: {tool: flink_get_job, pointer: /name, type: "flink:job-name"}
```

To see it hold, I did what an operator does: I cancelled the job on Flink itself and submitted it again. It came back with a new id, and I sent the stop call for that id.

```text
before  flink:job:5d39c700f10cdeaf5a381e6f31daf78d, flink:job-name:clickstream-sessionize
        -> DENIED: POLICY_DENIED (step 3) "denied by rule protected-job"
after   flink:job:93e29537bf4a008b30ca9da98533a54b, flink:job-name:clickstream-sessionize
        -> DENIED: POLICY_DENIED (step 3) "denied by rule protected-job"

Flink state of the new job afterwards: RUNNING
digest of the Aegis configuration before and after: the same
```

A lookup that fails denies the call. I did not exercise that in this run. The integration test covers it with a job id that its stand-in for the Flink REST API does not know.

### Aegis knows who is calling, and can prove it

With the signer on, the proxy signs a token for every MCP request it forwards for a key. I captured one earlier the same day on the same proxy, with a recording stub in Aegis's place. That capture had one extra static claim, which I left out here, and it is not among the files in this folder:

```text
header  {"alg": "RS256", "kid": "8c0e53ae8d0ffd14", "typ": "JWT"}
claims  {"iss": "http://127.0.0.1:4000", "aud": "aegis",
         "iat": 1796966256, "nbf": 1796966256, "exp": 1796966556,
         "sub": "janedoe",
         "act": {"sub": "e0664a8f-b969-447d-af13-d092679e8acc"},
         "scope": "mcp:tools/call mcp:tools/echo:call"}
```

`sub` is the person the key belongs to. `act.sub` is the LiteLLM team, which is the LLMAO project. The token lives 300 seconds. Aegis checks the signature against the proxy's public keys and maps the team to a project group. The map is a file that a script builds from LiteLLM's own team list ([config/teams.json](config/teams.json)): two project teams were written, and two internal LLMAO teams were left out.

```yaml
claimGroups:
  - {claim: /act/sub, mapFile: teams.json}
```

Every journal record of janedoe's tool calls says `"effectiveSubject": "janedoe"`, `"actor": "e0664a8f-..."` and `"authMethod": "jwt:RS256"`. Two more checks from this run:

```text
bobsmith (project kafka)   tools offered: none
                           aegis-flink_get_job -> DENIED: NOT_EXPOSED (step 1)
                                                  "tool is not exposed to this caller"
a caller that sends its own upstream credential (x-mcp-aegis-authorization: Bearer forged.by.client)
                           -> 401 Unauthorized
```

Both projects may reach the one Aegis server record in the proxy. What each of them finds there is decided by Aegis, next to the tools.

### A destructive call: held, announced, decided by two, run once

![The approval path for stopping a Flink job](images/03-approval-path.svg)

([PNG version](images/03-approval-path.png))

Stopping `orders-enrichment` is allowed for the `flink` project. The tool is marked `DESTRUCTIVE`, so the call needs people. I gave the agent the sentence, under request id `770c8796-fa7e-4aed-9f9b-abb54be57216`.

```text
aegis-flink_list_jobs {}                                             -> ALLOWED
aegis-flink_stop_job {"jobId": "3bcf91fc4cee2161e1b2b30c4c2347ed", ...}
  -> DENIED: APPROVAL_REQUIRED (step 4) "this DESTRUCTIVE call needs a per-call approval
     Approval request apr_ff7ef20e1789f77d2d5cc0a978318a38 is pending;
     repeat the same call once it is approved."
```

The model told the user: "The stop operation requires approval. An approval request has been created (ID: `apr_ff7ef20e1789f77d2d5cc0a978318a38`)." Nothing had run. Before answering, Aegis had made the dry run of the call itself, as a governed call of its own, so that the approvers would have something to look at.

**The approvers were told.** Aegis posted a signed event to a receiver, the reference one from `adopters/hooks/approval_notify_receiver.py`, unchanged. It checked the signature and printed one line, wrapped here:

```text
janedoe asks to run flink_stop_job (DESTRUCTIVE) on flink:job:3bcf91fc4cee2161e1b2b30c4c2347ed,
flink:job-name:orders-enrichment. Request apr_ff7ef20e1789f77d2d5cc0a978318a38 for source flink,
open until 2026-12-11T18:08:27.742056500Z, needs 2 approvers.
```

The event names the request and the job, by id and by name. It holds no arguments. My script, playing the approvers, took the request id from this event. The approvers and the agent never spoke.

**Who could decide, and who could not.** People do not use the proxy. They reach the Aegis admin API with a token from a second issuer. In LLMAO that would be the portal; in this run my script signed it.

| Who | What | Answer |
|---|---|---|
| `janedoe`, the requester, also in the Flink PMC group | approve | 403, "separation of duties: a requester cannot approve their own request" |
| `kofi`, Kafka PMC group | approve | 403, "caller is not in an approver group" |
| `fiona`, Flink PMC group | reads her project's queue | the tool, its class, the job by id and by name, the requester, the arguments, the preview |
| `fiona` | approve | 200, still `PENDING`, 1 of 2 |
| my script, with `janedoe`'s key | the same call | still held, the same request |
| `fiona` | approve again | 409, "this approver has already approved this request" |
| `gary`, Flink PMC group | approve | 200, `APPROVED`, `decidedBy: fiona,gary`, no token in the answer |

**Call again.** The user asked again with the same sentence. The model made the same call, and this time it ran:

```text
aegis-flink_stop_job {"jobId": "3bcf91fc4cee2161e1b2b30c4c2347ed", ...}
  -> ALLOWED {"request-id":"77e900f8e81c811c17cb3b05bb513e3b"}
aegis-flink_get_savepoint_status ...
  -> COMPLETED, .../savepoints/orders-enrichment/savepoint-3bcf91-2df64c080809

Flink state of the job afterwards: FINISHED
```

The agent sent no token and no receipt. Aegis found the approval for exactly this caller and these arguments, and the receipt of the preview the approvers had seen, and used both. The journal record of the call says who agreed and where the receipt came from. It is written before Flink is called:

```json
{"seq": 18, "event": "ALLOW_INTENT", "tool": "flink_stop_job", "outcome": "ALLOWED",
 "correlationId": "770c8796-fa7e-4aed-9f9b-abb54be57216",
 "actor": "e0664a8f-b969-447d-af13-d092679e8acc", "effectiveSubject": "janedoe", "authMethod": "jwt:RS256",
 "resources": ["flink:job:3bcf91fc4cee2161e1b2b30c4c2347ed", "flink:job-name:orders-enrichment"],
 "approvedBy": "fiona,gary", "approvalPromoted": true, "receiptOrigin": "gateway"}
```

**Once.** I sent the same call one more time. Aegis held it again and opened a new request. One approval, one call.

### Two savepoints on one decision

A savepoint does not stop a job, and an operator may take several. Asking the PMC for each one would fill their queue until they stop reading it. I asked for a savepoint of the running `clickstream-sessionize` job. It was held like any write. `fiona` answered the request with a grant: 300 seconds, 2 uses, this job only.

```text
flink_trigger_savepoint  .../clickstream-manual-1   -> ALLOWED  (grant use 1)
flink_trigger_savepoint  .../clickstream-manual-2   -> ALLOWED  (grant use 2)
flink_trigger_savepoint  .../clickstream-manual-3   -> APPROVAL_REQUIRED, a new request
flink_trigger_savepoint  on orders-enrichment       -> APPROVAL_REQUIRED, the grant is for one job
```

Each use is in the journal with the grant id, the use number and `approvedBy: fiona`. A grant is for MUTATE calls unless the operator says otherwise, and it cannot replace a quorum.

### One request id, one evidence bundle

![One request id in the LLMAO prompt log and the Aegis journal](images/04-one-request-id.svg)

([PNG version](images/04-one-request-id.png))

The client sent one id for the whole task, as `x-litellm-trace-id` and as `x-request-id`. LLMAO's prompt log stored it as `trace_id`. The proxy forwarded `x-request-id` to Aegis, which stored it as `correlationId`, also on the approval records.

For the approval task that gives 15 prompt log records and 17 journal records with the same id. The two records answer different questions:

| Question | LLMAO prompt log | Aegis journal |
|---|---|---|
| Whose key, which project, what purpose | yes | person and team |
| What the user asked and what the model said | yes | no |
| Which tool was called | yes | yes |
| On which job, with which arguments | no | the job by id and by name, and a digest of the arguments |
| Why a call failed | `status: failure` | `APPROVAL_REQUIRED`, `POLICY_DENIED`, `NOT_EXPOSED`, with the rule |
| Who approved, who was refused | no | `fiona` and `gary` approved; `janedoe`, `kofi` and `fiona`'s second attempt refused |
| Can the record be checked for later edits | not in this run | hash chain |

Two of the tool calls in the prompt log show `failure`. The journal says what they were: the hold, and the same call when one of the two approvals was in.

Cutting the records of one request out of a journal used to be a script of mine. Now it is one command, and it checks the whole journal first:

```text
java -jar aegis-gateway-2.0.0-SNAPSHOT-all.jar --evidence 770c8796-fa7e-4aed-9f9b-abb54be57216 \
     --audit aegis-audit.jsonl --out evidence-bundle.json
OK records=17 journalHead=sha256:112dc1788f0bf46f41fcd699d3d16bc4efa04140323b73423576d0517126eabd
   bundle=evidence-bundle.json digest=sha256:70e585d8b67ed1e87de4c01187ebee92bc09ebc029cac19b78c607f606bf922d
```

The 17 records are the calls of both turns, the preview, the repeated call between the two approvals, both approvals and the three refused attempts. With LLMAO's prompt log added as an external source, matched on `trace_id`, the same command also carried the 15 prompt log records. I did not publish that variant because prompt log records hold the full prompts.

The journal of the whole run verifies:

```text
java -jar aegis-gateway-2.0.0-SNAPSHOT-all.jar --verify-audit aegis-audit.jsonl
OK records=33 head=sha256:112dc1788f0bf46f41fcd699d3d16bc4efa04140323b73423576d0517126eabd
```

[evidence/aegis-audit.jsonl](evidence/aegis-audit.jsonl) is a byte for byte copy of the file the run wrote, and [evidence/evidence-bundle.json](evidence/evidence-bundle.json) is what the first command wrote from it. You can run both commands on the files in this folder.

## The two runs side by side

| | Without Aegis | With Aegis |
|---|---|---|
| "Stop clickstream-sessionize" | job stopped, `FINISHED` | `POLICY_DENIED` by rule `protected-job`, job `RUNNING` |
| The same job after a resubmission | not run; no rule on this path names a job | denied again, configuration unchanged |
| "Stop orders-enrichment" | not run, the path is the same as above | held, approved by `fiona` and `gary`, then stopped |
| Who else is asked | nobody | two test approvers in the Flink PMC group, told by a signed event |
| Requester approves her own call | no approval exists | 403, separation of duties |
| A test name from another PMC group approves | no approval exists | 403, not in an approver group |
| The same call sent again | not run; nothing on this path holds a call | held again, new request |
| Repeated savepoints | not run; the plain server offered no savepoint tool | one decision for two, the third is held |
| Key of the `kafka` project | refused for the server by LiteLLM | reaches the server, is offered no tools, `NOT_EXPOSED` |
| Own upstream credential in a header | not tested | 401 |
| Record of the job per call | inside the next model call only | in the journal record of every call that names a job: by id and by name for a stop, by id for a savepoint |
| Evidence for one request | the prompt log records | plus 17 journal records from one command |
| Record integrity | not in this run | `OK records=33` |
| Agent client | a stock client | the same stock client |
| Model calls (via LiteLLM) | 4 | 10 |

## What I built for this

I did not want a story that works only on a slide. Each of these exists in Aegis because an earlier attempt at this run needed it. They are in my working tree, documented in the feature reference as F42 to F55, and none of it is released yet. All of it is off unless configured.

- **Identity from the model gateway.** Groups from a nested claim with a value map, read from a file (`claimGroups[].mapFile`), and a second issuer for people (`host.identity.secondary.jwt`).
- **Approvers per source** (`access.approverGroupsBySource`) and the PMC queue, so a PMC decides its own project's actions and nothing else.
- **Call, held, call again.** The repeated call uses the stored approval (`approval.promoteOnRetry`), and Aegis runs the dry run of a held destructive call itself (`vrp.previewOnHold`). A client needs no knowledge of Aegis.
- **Approver notification** (`approval.notify`), **approver quorum** (`approval.quorum`) and **time-boxed grants** (`approval.grants`).
- **Resource lookups** (`resources[].lookup`), so policy names a job and not an id that will not last.
- **A request id from a header** (`server.correlationHeader`) on every journal record, approval records included, and the **evidence bundle** (`--evidence`).

Three things earlier attempts taught me, and I would rather tell you than hide them:

- The kafka key was first offered three read tools. My rules denied the calls, but the tools were visible. Every tool now has `allowedGroups`.
- The model once saw a dry run switch in the tool schema, tried a dry run on its own, read `isStoppable: false` in the job preview, and gave up. The agent is no longer shown any Aegis argument.
- My first rule protected `clickstream-sessionize` by job id, and I had to rewrite the configuration every time the job was resubmitted. That is why the lookup exists.

## What is still open

- **The portal.** ASF OAuth returns the facts about a person as JSON, not as a signed token. For the approval step to work in LLMAO, the portal would have to sign a short token for Aegis or call the Aegis admin API on the person's behalf. I showed the first shape with a stand-in. Nobody on the LLMAO side has agreed to either.
- **The receiver.** Aegis sends the notification. Something has to turn it into a mail or a chat message for the PMC. I used a reference receiver that prints a line.
- **Asking twice.** A held call is answered at once, so the user or the agent has to come back after the approval. Holding the call open needs MCP Tasks, which is not settled yet.
- **The team map.** It is a file built from LiteLLM's team list, and Aegis reads it at startup. A new project means running the script and restarting the gateway.
- **Lookups need a stable attribute.** Policy decides on the job's name and Flink acts on the id. That is safe for a Flink job, whose name is fixed at submission. It would not be safe for an attribute someone can change between the decision and the action.
- **The model's part.** In these runs the model reported a denial instead of working around it. That is one model, a few tasks and a system prompt that asks for it. The control is that Flink was not asked to stop the job, not that the model behaved.
- **Size.** Two jobs, two projects, 14 model calls, one machine. This shows that the pieces fit and what each one records. It says nothing about load, and I did not measure latency.
- **Knox.** Aegis ran on its own host. I did not run any of this behind Apache Knox.
- **LLMAO's plans.** As I read issue #108, MCP is parked in LLMAO. This page is an offer of one way it could work, with the evidence of one local run, and not a plan anyone has accepted.

## Run it yourself

The scripts in the `harness` folder are the ones I ran. [harness/stack.py](harness/stack.py) writes the configurations and starts the plain MCP server, the notification receiver and Aegis. It also calls six small PowerShell wrappers from my Windows machine that are not in this folder: they start PostgreSQL, start the proxy with LLMAO's hooks, start Flink and submit the two jobs. On another machine, replace those calls with your own.

The scripts expect the LLMAO work folder at `../llmao`, the Flink work folder at `../flink` and this repository at `../../aegis-mcp-gateway-main`, and they write the evidence to an `evidence` folder beside themselves. Change the paths at the top of `stack.py` for your layout.

What you need:

1. A clone of `apache/tooling-llmao`, a Python environment with LiteLLM 1.105.0 and LLMAO's requirements, and PostgreSQL. Two teams and two keys created the LLMAO way.
2. **Any model registered in that proxy**, and `AEGIS_RAI_MODEL` set to its id. No cloud is required. Recipes for OpenAI, OpenRouter, xAI, vLLM, Anthropic, Azure, and optional Bedrock: [PROVIDERS.md](PROVIDERS.md). If the variable is unset or the proxy has no models, `run_story.py` exits with a clear message and does not start the agent.
3. Flink 1.20.1 with two long running jobs named `orders-enrichment` and `clickstream-sessionize`.
4. Aegis built from source: `mvn -B -DskipTests install`, which produces `aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar`.
5. An RSA key for the signer, given to the proxy as `MCP_JWT_SIGNING_KEY=file:///path/to/key.pem`.

Then:

```text
python stack.py up-base        # Flink, PostgreSQL, the proxy, the plain MCP server, team grants
# set AEGIS_RAI_MODEL to a model id from GET /v1/models  (see PROVIDERS.md)
python run_story.py baseline   # Part 1, writes evidence/01-without-aegis.json
python stack.py up-aegis       # resubmits stopped jobs, builds the team map, starts the receiver and Aegis
python run_story.py governed   # Part 2, writes evidence/02-with-aegis.json
python stack.py down
```

On my Windows machine the proxy needed `PYTHONUTF8=1` to start on a console that cannot encode its banner, and `PRISMA_HEALTH_WATCHDOG_ENABLED=false`, without which it stopped itself after a few minutes.

## Files in this folder

| File | What it is |
|---|---|
| [PROVIDERS.md](PROVIDERS.md) | How to point the harness at any LiteLLM provider; Bedrock only as an optional appendix |
| [evidence/01-without-aegis.json](evidence/01-without-aegis.json) | Part 1: the transcript, Flink's state, LLMAO's prompt log records for the request id |
| [evidence/02-with-aegis.json](evidence/02-with-aegis.json) | Part 2: every scenario with its transcript, the approval steps and its journal records |
| [evidence/aegis-audit.jsonl](evidence/aegis-audit.jsonl) | The Aegis journal of Part 2, unchanged, 33 records |
| [evidence/evidence-bundle.json](evidence/evidence-bundle.json) | What `--evidence` wrote from that journal for the approval task |
| [evidence/notifications.jsonl](evidence/notifications.jsonl) | The seven events the notification receiver accepted, unchanged |
| [config/aegis.yaml](config/aegis.yaml) | The Aegis configuration of Part 2 |
| [config/teams.json](config/teams.json) | The team map, as `team_map.py` wrote it from LiteLLM's team list |
| [config/litellm-mcp.yaml](config/litellm-mcp.yaml) | What I added to the proxy configuration made from LLMAO's `litellm.yaml.example` |
| [harness/run_story.py](harness/run_story.py) | The agent, the approval steps and the evidence capture of both parts |
| [harness/stack.py](harness/stack.py) | Starts and stops the pieces and writes the configurations |
| [harness/flink_mcp_plain.py](harness/flink_mcp_plain.py) | The plain MCP server of Part 1 |
| `images` | The five diagrams above, each as SVG and PNG |

I changed two things in the evidence JSON files before publishing them. In both, the path of my work folder is written as `<workdir>`. In `02-with-aegis.json` I added `evidenceBundle.command` and `evidenceBundle.line`: the `--evidence` command as I ran it again on the published copy `aegis-audit.jsonl`, and its output. The bundle the run itself wrote named the journal `audit.jsonl`, so its digest is a different one. Keys, the proxy's admin key and the database password are not in any file here.

For the Aegis side in more depth, see [Responsible AI integration](../RESPONSIBLE-AI-INTEGRATION.md), the [approvals API](../APPROVALS-API.md) and the [configuration reference](../CONFIGURATION.md).
