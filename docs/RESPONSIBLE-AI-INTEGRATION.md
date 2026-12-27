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
# Responsible AI integration

How an agent that reaches models through a model gateway (LLMAO, built on LiteLLM) reaches governed
tools through Aegis. The model gateway decides which model an agent may call. Aegis decides which
action a tool call may take, for whom, and with whose approval. Aegis does not become a model
gateway and does not grow a user interface.

Aegis is not an Apache project. This page is the author's own work and is not a position of the
Apache Software Foundation, the LLMAO project or any Apache project.

```text
committer -> agent client -> model gateway (LiteLLM) -> Aegis -> the project's MCP server or REST API
                                   |                      |
                              prompt log            audit journal, span
                                   +---- one request id ---+
```

This is the third of the three request flows into Aegis. The other two are an MCP client that
connects to the own host, and a client that comes through an Apache Knox topology. Here the model
gateway is a caller in front of the own host:

![Three request flows into Aegis: own host, Apache Knox, and a model gateway in front of the own host](assets/aegis-three-flows.svg)

## 1. What ships and how it was checked

| Piece | What Aegis does | Checked by |
| --- | --- | --- |
| ASF identity bridge | Maps `uid`, `projects`, `pmcs`, `isMember`, `isChair` in a verified token to a caller and groups (F42) | `AsfIdentityBridgeTest` |
| Registration in LiteLLM | A recipe and two conformance tests, one for forwarded headers and one for the signed token, plus a [signed-identity quickstart](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/signed-quickstart/README.md) that leaves the verified path running locally. The reference version is `litellm[proxy]==1.105.0`, and the [compatibility matrix](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/COMPATIBILITY.md) lists the releases both were run against | [`conformance.py`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/conformance.py) and [`signed_conformance.py`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/signed_conformance.py), run against the real proxy |
| Caller identity from the agent | A named, authenticated client states which user a call is for (F43) | `IdentityAssertionTest`, `ResponsibleAiIntegrationTest` |
| One request id | The model gateway's request id is on the audit record and the span (F45), and on the approval records of a request that call opened (F48) | `CorrelationIdTest`, `CorrelationHeaderTest`, `ApprovalRequestIdTest`, `ResponsibleAiIntegrationTest` |
| Workload profiles | Issue triage against the GitHub Issues API, and security scans against the GitHub Code Scanning, Dependabot and Secret Scanning APIs, 10 typed tools each | `IssueTriageProfileTest`, `SecurityScansProfileTest` |
| Approvals in a portal | One project's queue, and that project's committee as its approvers (F44) | `SourceApproversTest`, `PortalApprovalsApiTest`, `ResponsibleAiIntegrationTest` |
| People on a second issuer | Approvers sign in elsewhere and reach the admin API with that issuer's token (F46) | `AsfIdentityBridgeTest`, `GatewayHostTest` |
| Approval without carrying a token | The repeated call uses the stored approval (F47) | `PromoteOnRetryTest` |
| Approver notification | A signed event when a request opens and when it is decided (F49) | `ApprovalNotifyTest`, `ApprovalNotifyConfigTest`, `ApprovalWebhookTest` |
| Preview on hold | The gateway runs the dry run of a held DESTRUCTIVE call and keeps the receipt (F50) | `PreviewOnHoldTest`, `ApprovalRaceTest`, `PreviewOnHoldConfigTest` |
| Resource lookups | Policy names a job by a stable attribute, not only by the id in the call (F51) | `ResourceLookupTest`, `ResourceLookupConfigTest`, `PolicyTestCommandTest` |
| Evidence bundle | One JSON document for one request id, written only after the journal verifies (F52) | `EvidenceCommandTest`, `AuditCheckpointTest` |
| Approver quorum | A class can need more than one different approver (`approval.quorum`, F54) | `ApprovalQuorumTest`, `ApprovalRaceTest`, `ApprovalQuorumConfigTest` |

The end-to-end run is written up, with its evidence, in
[Responsible AI with Aegis](responsible-ai/responcible-ai-with-aegis.md): a local proxy started from
LLMAO's code (LiteLLM 1.105.0 with LLMAO's hooks and database-backed project keys), **any model that
proxy serves** (`AEGIS_RAI_MODEL`; no Bedrock dependency — see
[PROVIDERS.md](responsible-ai/PROVIDERS.md)), Aegis and a local Apache Flink 1.20.1 MiniCluster
(one JVM, REST on 127.0.0.1), once without Aegis and once with it.

What has not been run: LLMAO's portal, a real ASF-issued token, RAI Governor as the client, and any
of this behind Knox. The run was made once, on one machine. The requester and the approvers are test
names played by a script, and neither load nor latency was measured. Section 8 lists the open
points.

## 2. ASF identity bridge

The ASF sign-in service describes a committer with these fields (its documented result):

```json
{"uid": "janedoe", "isMember": false, "isChair": true,
 "pmcs": ["httpd", "openoffice", "zeppelin"],
 "projects": ["accumulo", "httpd", "ignite", "openoffice", "zeppelin"]}
```

That result is JSON from a one-time code exchange. It is not a signed token, and Aegis does not call
the sign-in service. Something in front has to sign the user in and issue a token that carries these
fields: the model gateway, or an OIDC bridge. Aegis then verifies that token like any other JWT and
maps the fields to groups.

```yaml
host:
  identity:
    type: jwt
    jwt:
      issuer: https://llmao.apache.example          # whoever signs the token
      audience: https://aegis.apache.example/mcp    # this gateway, and only this gateway
      jwksUri: https://llmao.apache.example/.well-known/jwks.json
      subjectClaim: uid                             # the committer id is the caller
      claimGroups:
        - {claim: projects, prefix: "project:"}     # committer of flink  -> project:flink
        - {claim: pmcs, prefix: "pmc:"}             # PMC member of flink -> pmc:flink
        - {claim: isMember, whenTrue: asf-members}
        - {claim: isChair, whenTrue: asf-chairs}

access:
  writeGroups: ["project:flink"]                    # committers may ask for writes
  approverGroupsBySource:
    flink: ["pmc:flink"]                            # the PMC approves, and only for flink

policy:
  rules:
    - {id: flink-read, groups: ["project:flink"], classes: [READ], tools: ["flink_*"]}
    - {id: flink-write, groups: ["project:flink"], classes: [MUTATE, DESTRUCTIVE], resources: ["flink:job:*"]}
```

With this, `janedoe` above is the caller `janedoe` in groups `project:httpd`, `pmc:httpd`,
`asf-chairs` and so on. She is not in `project:flink`, so the Flink rules do not match her, and she is
not in `pmc:flink`, so she cannot see or decide a Flink approval.

Rules worth knowing:

- A committer who is on a project and also on its PMC is in both groups. Separation of duties still
  holds: nobody approves a request they made, whatever groups they are in.
- A token whose `projects` or `pmcs` holds something that is not a plain name is refused. Nothing odd
  becomes a group. See [Claims to groups](CONFIGURATION.md#claims-to-groups).
- The caller's token is never sent to a backend. Backends get the gateway's service credential, or a
  token from RFC 8693 token exchange when that is configured.

## 3. Registering Aegis in LiteLLM

The recipe, the two configuration files and the conformance test are in
[`adopters/integrations/litellm`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/README.md).
The reference version is `litellm[proxy]==1.105.0`, the version LLMAO pins. The same files also
passed all 21 checks with 1.104.9, 1.109.5 and 1.113.2 on 2026-12-12; the
[compatibility matrix](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/COMPATIBILITY.md)
has the results and one command that checks another version. In short:

- LiteLLM registers Aegis as one MCP server over Streamable HTTP with one bearer token.
- LiteLLM negotiates MCP `2025-11-25` with Aegis and opens a new session for each operation.
- A denial comes back as a normal tool result with `isError: true` and the stable deny code in its
  text, so the LiteLLM client can read it.
- LiteLLM forwards the request headers listed in `extra_headers`. Three of them matter here: the
  asserted user, the asserted groups and the request id.

## 4. Caller identity from the agent

If every call arrives under the model gateway's one token, Aegis sees one caller. There are two ways
to tell it who the call is for.

| Way | What Aegis trusts | Use it when |
| --- | --- | --- |
| A signed token for the user (`identity.type: jwt`, section 2) | The issuer's signature | The client can obtain and present a token for each user |
| Asserted by a trusted client (`identity.assertion`) | The named client | The client holds one credential and can only say who the user is |

The recipe in section 3 uses the second way. LiteLLM holds one Aegis token and forwards the user and
groups that its client sent. Aegis believes those headers only when they come from that named
client.

The second way, for a client called `agent-runtime`:

```yaml
host:
  identity:
    type: static
    static:
      tokens:
        - {tokenEnv: AGENT_RUNTIME_TOKEN, actor: agent-runtime, groups: []}
    assertion:
      trustedActors: [agent-runtime]
      userHeader: X-Aegis-User
      groupsHeader: X-Aegis-Groups
      allowedGroups: ["project:*", "pmc:*"]
```

The client then sends, with its own token:

```http
POST /mcp
Authorization: Bearer <agent-runtime token>
X-Aegis-User: janedoe
X-Aegis-Groups: project:httpd,pmc:httpd
```

What Aegis guarantees about such a call:

- It is governed as `janedoe`, and recorded as "agent-runtime acting for janedoe". Two users on the
  same client connection get their own decisions, rate limits and approval requests.
- `janedoe` gets only groups that match `allowedGroups`. A group outside them refuses the request.
- An assertion header from any other caller refuses the request. It is never ignored.
- The identity is delegated, so it cannot approve anything. `janedoe` cannot approve her own request
  through the client, and the client cannot approve for a PMC member either.

What it does not guarantee: that `janedoe` is really the person at the other end. The client is
believed. Details are in
[Identity asserted by a trusted client](CONFIGURATION.md#identity-asserted-by-a-trusted-client).

For verified identity instead of asserted headers, use the signed path: LiteLLM's `mcp_jwt_signer`
issues a short-lived JWT per MCP request, and Aegis verifies it against the proxy JWKS and maps
`act.sub` to a project group. A ready configuration and one-command local bring-up are in
[`adopters/integrations/litellm/signed-quickstart`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/signed-quickstart/README.md).

People who approve can arrive with a token from another issuer. `identity.secondary.jwt` is tried
only when the primary identity does not accept the request. Each issuer checks its own signing
keys. A person must carry the same name on both issuers.

```yaml
host:
  identity:
    type: jwt
    jwt:                                   # tool calls
      issuer: https://llmao.apache.example
      audience: aegis
      jwksUri: https://llmao.apache.example/.well-known/jwks.json
    secondary:
      jwt:                                 # people, signed in at the portal
        issuer: https://portal.apache.example
        audience: aegis-admin
        jwksUri: https://portal.apache.example/jwks
        subjectClaim: uid
        claimGroups:
          - {claim: pmcs, prefix: "pmc:"}
```

See [A second issuer](CONFIGURATION.md#a-second-issuer).

## 5. One request id

Set the header the model gateway uses for its request id:

```yaml
server:
  correlationHeader: X-Request-Id
```

Aegis then writes that id to every audit record of the request as `correlationId`, returns it in the
decision block, and exports it on the span as `aegis.correlation_id`. The approval records of a
request that call opened carry the same id. To find the action a prompt led to, search the journal
for the prompt log's request id.

If the id is a UUID and the request carries no W3C `traceparent`, Aegis also uses it as the trace id,
so the trace view and the journal agree without extra work. A `traceparent` always wins. See
[Correlation id](CONFIGURATION.md#correlation-id).

## 6. Approvals in a portal

A portal shows a project's pending approvals and lets its PMC members decide them. The routes,
schemas and error texts are in [APPROVALS-API.md](APPROVALS-API.md). This section is the order of
work for a portal team.

**1. Give each project its own approvers.** One line per source, as in section 2:
`access.approverGroupsBySource: {flink: ["pmc:flink"]}`.

**2. Call the API as the person, not as the portal.** A decision needs the approver's own verified
credential. A portal that authenticates as itself and only asserts who the approver is will be
refused with `approvals must be made by a non-delegated identity`. Pass the PMC member's token
through.

**3. List the project's queue.**

```http
GET /aegis/v1/approvals/source/flink
Authorization: Bearer <the PMC member's token>
```

The answer is `{"pending": [...]}`, oldest first. Each entry has what a person needs to decide:

| Show | Field |
| --- | --- |
| What would run | `tool`, `toolClass`, `resources`, `evidence.arguments` |
| What it would do, if the requester ran a dry run | `evidence.preview` |
| Who asked | `effectiveSubject`, and `actor` when a client acted for them |
| How long is left | `expiresAt` |

**4. Approve or decline.**

```http
POST /aegis/v1/approvals/apr_3f.../approve      (or /deny)
Authorization: Bearer <the PMC member's token>
```

A 200 answer has the new `status`. It never has a token. Map the other answers with the table in
[APPROVALS-API.md](APPROVALS-API.md#3-error-to-screen-message).

**5. Nothing else is needed from the portal.** The requester collects the token with
`GET /approvals/{id}` and repeats the same call. A requester that cannot reach the admin API, such
as an agent behind the model gateway, just repeats the call when the gateway sets
`approval.promoteOnRetry: true` (see
[Approval without carrying a token](CONFIGURATION.md#approval-without-carrying-a-token)). The portal
cannot run the action and should not try to hand the token over.

Things that go wrong in practice:

- **A 403 for the requester.** The person who asked is on the PMC and tries to approve their own
  request. Show the message and move on; another member has to decide.
- **A 404 on a request that is in someone else's list.** The viewer is on another project's PMC.
  The API does not say whether the id exists.
- **A 409.** Two members clicked at the same time. Refresh the list. With a quorum, a 200
  with `status: PENDING` means that person's approval counted and another person still has to
  approve. The same person approving again also answers 409.
- **A long queue.** A list holds at most 500 requests. When more are pending the answer also has
  `truncated: true`; decide some and list again.
- **Browser calls.** A page that calls the API from the browser needs its origin in
  `server.allowedOrigins`, and in `host.cors.allowedOrigins` for preflight.

## 7. Workload profiles: issue triage, security scans and CI/CD review

The first Responsible AI workload profile governs an agent that reads, labels, comments on and closes
issues through the GitHub Issues API. It has five read tools, four write tools that need an approval,
and one destructive tool (delete a comment) that also needs a dry run. Every tool is tied to the
resource `github:repo:<owner>/<repo>`, so policy limits the agent to the repositories you name.

The profile and its guide are in
[`adopters/configurations/adapters/issue-triage`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/configurations/adapters/issue-triage/README.md).
It is contract-tested. No retained run against GitHub with write access exists yet.

The second profile governs an agent that triages security alerts through the GitHub Code Scanning,
Dependabot and Secret Scanning APIs. It has five read tools, four write tools that need an approval
(update a code scanning alert, dismiss or reopen a Dependabot alert, resolve a secret scanning alert),
and one destructive tool (delete a code scanning analysis) that also needs a dry run. It has no tool that
reads a secret scanning alert, and the secret scanning write returns only the new state, so the agent never
sees a leaked secret. Every tool is tied to the resource `github:repo:<owner>/<repo>`.

The profile and its guide are in
[`adopters/configurations/adapters/security-scans`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/configurations/adapters/security-scans/README.md).
It is contract-tested. No retained run against GitHub with write access exists yet.

The third profile governs an agent that reviews CI/CD through the GitHub Actions API. It has five read
tools, four write tools that need an approval (re-run a workflow, re-run failed jobs, cancel a run,
approve or reject pending deployments), and one destructive tool (delete a workflow run) that also needs
a dry run. It has no tool that downloads workflow or job logs: those endpoints redirect to a binary
archive and can carry secrets that leaked into the log. Every tool is tied to the resource
`github:repo:<owner>/<repo>`.

The profile and its guide are in
[`adopters/configurations/adapters/ci-cd-review`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/configurations/adapters/ci-cd-review/README.md).
It is contract-tested. No retained run against GitHub with write access exists yet. With this profile,
all three named Responsible AI workload profiles from issue #141 now ship.

## 8. Open points

- **The portal's token.** The ASF sign-in result is JSON, not a signed token. For approvers to reach
  the admin API, the portal has to sign a short token for Aegis or call the admin API for the person.
  `host.identity.secondary.jwt` (F46) accepts that token beside the model gateway's. A person must
  carry the same name on both issuers; the gateway cannot check this.
- **Control values through LiteLLM.** LiteLLM 1.105.0 drops a client's `_meta` keys other than
  `traceparent`. The dry-run switch and receipt therefore travel as the `dryRun` and `dryRunReceipt`
  arguments, which Aegis accepts and removes before the backend sees them. A client should take
  these out of the tool schema it shows the model and set them itself, or the gateway can stop
  advertising them (`approval.advertiseControlArguments: false`).
- **Fetching the approval token through LiteLLM.** A client that only talks to LiteLLM cannot
  collect the token from the admin API. `approval.promoteOnRetry` (F47) removes the need. Without
  it, the client needs its own path to `GET /approvals/{id}`.
- **Header assertion through LiteLLM is as strong as LiteLLM's own client check.** `extra_headers`
  copies what the LiteLLM client sent. With header assertion, Aegis believes what the client sent,
  so whoever holds a LiteLLM key can name any user. Prefer a signed token for the user
  (`identity.type: jwt`) where the client can carry one.
- **A signed assertion.** For clients other than LiteLLM, a per-request token signed by the client
  would let Aegis verify the user and not only believe the client. It is on the
  [roadmap](ROADMAP.md).
- **Knox.** Claim mapping and identity assertion are own-host features. Behind Knox, identity and
  groups come from the topology. The correlation id and source approvers live in the shared handler
  and engine, and have not been run behind Knox.
