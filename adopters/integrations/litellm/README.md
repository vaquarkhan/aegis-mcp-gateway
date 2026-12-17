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
# Aegis as one MCP server behind LiteLLM proxy

How to register an Aegis gateway as one MCP server record in LiteLLM proxy, and a conformance test
that proves list and call work through that path.

**Tested versions.** The same two configuration files and the same conformance test were run
against four LiteLLM releases on 2026-12-12 (UTC): 1.104.9, 1.105.0, 1.109.5 and 1.113.2. Each one
passed all 21 checks. [The signed path](#the-signed-path-no-asserted-headers) was run against the
same four releases and passed as well. [`COMPATIBILITY.md`](COMPATIBILITY.md) has both tables, what
the recipe depends on, what differs between those releases, and one command that checks any other
version. 1.105.0 stays the reference version, because it is the one LLMAO pins and the one the
end-to-end run used.

LiteLLM's MCP support was under `litellm/proxy/_experimental/` in 1.104.9 and 1.105.0 and is under
`litellm/proxy/mcp_server/` in 1.109.5 and 1.113.2. A feature that is still moving can change again
between releases, which is expected. For a version that is not in the matrix, run the check first.

Aegis is registered as a server here. It does not list, discover or register other servers.

## Files

| File | What it is |
| --- | --- |
| [`litellm-config.yaml`](litellm-config.yaml) | LiteLLM side: one `mcp_servers` entry named `aegis` |
| [`aegis-litellm.yaml`](aegis-litellm.yaml) | Aegis side: LiteLLM's token, the headers it may assert, a request id header, and two demo tools |
| [`conformance.py`](conformance.py) | Starts a job service, Aegis and LiteLLM with those two files and checks list and call through LiteLLM |
| [`signed_conformance.py`](signed_conformance.py) | The same idea for the signed path: starts a job service, Aegis with `identity.type: jwt` and LiteLLM with its signer on, and checks who Aegis admits and whom it journals |
| [`compat_matrix.py`](compat_matrix.py) | Runs `conformance.py`, and with `--mode both` also `signed_conformance.py`, against a list of LiteLLM versions, each in its own environment, and writes the results as JSON and as tables |
| [`COMPATIBILITY.md`](COMPATIBILITY.md) | The versions that were run, what the recipe depends on, and what Aegis needs from any proxy in front of it |
| [`team_map.py`](team_map.py) | For the signed path: builds the map from LiteLLM team id to project group |
| [`signed-quickstart/`](signed-quickstart/) | One-command local bring-up of the signed path (configs + `quickstart.py up`) |

## The registration

On the LiteLLM side, one entry:

```yaml
mcp_servers:
  aegis:
    url: "http://127.0.0.1:18079/mcp"
    transport: "http"
    auth_type: "bearer_token"
    authentication_token: os.environ/AEGIS_MCP_TOKEN
    extra_headers: ["x-aegis-user", "x-aegis-groups", "x-request-id", "traceparent"]
```

On the Aegis side, three things:

```yaml
server:
  correlationHeader: X-Request-Id          # journal LiteLLM's request id
host:
  identity:
    type: static
    static:
      tokens:
        - {tokenEnv: AEGIS_MCP_TOKEN, actor: litellm, groups: []}
    assertion:                             # LiteLLM says who each call is for
      trustedActors: [litellm]
      userHeader: X-Aegis-User
      groupsHeader: X-Aegis-Groups
      allowedGroups: ["project:*", "demo-readers"]
      required: false
```

`required: false` is needed with LiteLLM. LiteLLM opens sessions of its own that carry no client
headers: a tool listing when it starts, and from time to time a session that only initializes before
an operation. All four tested versions do this. With `required: true` Aegis
refuses those and LiteLLM reports the server as forbidden. Give LiteLLM's own identity no groups, as
above, so a call without a user can do nothing: it can list the read tools and every call is denied.

No database is needed for this. With no database, LiteLLM's admin key (`master_key`) is the only
usable LiteLLM key.

## What a LiteLLM client sees

| Request to LiteLLM `/mcp` | Result |
| --- | --- |
| `tools/list` | Aegis tools named `aegis-<tool>`, and only those Aegis offers to the asserted user. A user without write access does not see write tools |
| `tools/call`, allowed | The backend result |
| `tools/call`, denied by Aegis | HTTP 200, a tool result with `isError: true` and the text `Aegis denied this call: <CODE> (step <n>). <reason>`. The code is one of the [stable deny codes](../../../docs/DENY-CODES.md) |
| `tools/call` for a write tool | `APPROVAL_REQUIRED` with the approval request id in the text |

The `aegis-` in front of a tool name is LiteLLM's default: the server name, then `-`. LiteLLM can be
set to use another separator (`MCP_TOOL_PREFIX_SEPARATOR`) or a three-character prefix
(`LITELLM_USE_SHORT_MCP_TOOL_PREFIX`), and its source says the short prefix is planned to become the
default in a later release. A client should call a tool by the name `tools/list` returned, and not
build the name itself.

Aegis answers a denial with HTTP 200 on purpose. LiteLLM turns any other status from an upstream
server into a generic error and drops the body, so the deny code would be lost.

To pass an approval token, a dry-run flag or a dry-run receipt through LiteLLM, send them as the
tool arguments `approvalToken`, `dryRun` and `dryRunReceipt`. LiteLLM drops a client's `_meta` keys
other than `traceparent`. Aegis removes those three arguments before the backend sees the call.

## What LiteLLM sends to Aegis

Observed with 1.105.0 against a recording server and then against Aegis. On 2026-12-12 the same was
seen with 1.104.9, 1.105.0, 1.109.5 and 1.113.2 through a recording forwarder placed between LiteLLM
and Aegis (see [`COMPATIBILITY.md`](COMPATIBILITY.md#what-the-recipe-depends-on)):

- `initialize` offering MCP `2025-11-25`, then `notifications/initialized`. Aegis answers with that
  version and a session id. The revision offered comes from the MCP SDK that LiteLLM installs
  (`mcp` 2.3.0 in all four environments), not from the LiteLLM version itself.
- One new session for each list and each call, plus one more `tools/list` in the same session after
  a successful call.
- A `GET` for a server-sent event stream after `initialize`, and a `DELETE` when the session ends.
  Aegis answers the `GET` with 405, which LiteLLM tolerates.
- The bearer token, `mcp-protocol-version`, `mcp-session-id`, and the headers named in
  `extra_headers` when the client sent them. Nothing else from the client reaches Aegis: no LiteLLM
  key, no user id, no team id, no request id unless it is in `extra_headers`.

## Run the conformance test

You need a JDK 17 or newer, the Aegis gateway jar, and a Python environment with the reference
LiteLLM version.

```bash
mvn -B -pl aegis-gateway -am install -DskipTests            # from the repository root
python -m venv venv
venv/bin/pip install "litellm[proxy]==1.105.0"               # Windows: venv\Scripts\pip
python adopters/integrations/litellm/conformance.py \
    --aegis-jar "$PWD/aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar" \
    --litellm venv/bin/litellm                               # Windows: venv\Scripts\litellm.exe
```

The script needs ports 4000, 18079 and 18081 free. It uses the two configuration files in this
folder unchanged, prints one line per check, and exits 0 when all pass. It refuses to report a pass
for any other LiteLLM version unless you add `--allow-other-version`, and then says so in its last
line. Give the jar as a full path, because the script starts Java in its run folder.

The script sets two variables for the proxy it starts. `PYTHONUTF8=1` lets the proxy print its
banner on a Windows console that could not encode it otherwise. `LITELLM_LOCAL_MODEL_COST_MAP=True` makes the proxy read the price list that
ships with it and not fetch one. Set both yourself when you start the proxy by hand.

If LiteLLM is set to name tools differently (see the note on the `aegis-` prefix above), add
`--tool-prefix auto`. The test then takes the prefix from the first `tools/list` answer and still
requires exactly the same tools for each user.

## Check another LiteLLM version

One command creates an isolated environment for each version with [uv](https://docs.astral.sh/uv/),
runs the conformance test against it, and writes `results.json` and `results.md` into the work
folder. Nothing is installed into your own Python.

```bash
python adopters/integrations/litellm/compat_matrix.py \
    --aegis-jar "$PWD/aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar" \
    --work-dir /tmp/aegis-litellm-compat --release-dates 1.105.0 1.113.2
```

Add `--mode both` to run the signed test for each version as well. It then also writes
`results-signed.json` and `results-signed.md`.
[`COMPATIBILITY.md`](COMPATIBILITY.md#check-a-version-yourself) explains the options and where the
logs go.

What it checks, through LiteLLM's own MCP endpoint:

1. `tools/list` returns the read and the write tool for a project member, the read tool only for a
   reader, and never the write tool without a user.
2. A read call is admitted and returns the backend result.
3. A user outside the project, and a call without a user, are denied with `POLICY_DENIED`.
4. A reader calling the write tool is denied with `READONLY_CALLER`.
5. A project member calling the write tool is denied with `APPROVAL_REQUIRED`, and no denied call
   reaches the backend.
6. The committee's queue shows the request; the requester cannot approve it; a committee member can.
7. The same call with the approval token is admitted once, and a second use is refused.
8. The Aegis journal records each call for the right user, with the request id and trace id that the
   client sent to LiteLLM.

## Known gaps

- **Collecting the approval token.** Aegis shows the token only to the requester, which on this path
  is "LiteLLM acting for the user". LiteLLM has no route to the Aegis admin API. The conformance test
  fetches the token straight from Aegis with LiteLLM's Aegis credential and the user's headers. A
  real client should not hold that credential: set `approval.promoteOnRetry: true` on the gateway
  and repeat the call after the approval. See
  [Approval without carrying a token](../../../docs/CONFIGURATION.md#approval-without-carrying-a-token).
- **Who may name a user.** `extra_headers` copies what the LiteLLM client sent, as it is meant to.
  In this recipe Aegis believes those headers, so anyone holding a LiteLLM key can name any user and
  any group that `allowedGroups` permits. Keep `allowedGroups` narrow, or use the signed path below.
- **This recipe was not run with database-backed LiteLLM keys and teams.** The signed path below
  was.
- **Windows.** The LiteLLM 1.105.0 I installed did not start on a console that could not encode its
  banner. Set `PYTHONUTF8=1`; the conformance script does.

## The signed path: no asserted headers

LiteLLM can sign a token for each MCP request (its `mcp_jwt_signer` guardrail). Aegis then verifies
who the call is for and nobody has to be believed. It was run with database-backed keys: the token
is built from the key's user and team.

To bring that path up locally and leave it running, use the
[`signed-quickstart/`](signed-quickstart/) folder (`quickstart.py up`). The conformance script below
proves the mechanism and then tears the stack down.

```yaml
# LiteLLM
mcp_servers:
  aegis:
    url: "http://127.0.0.1:18079/mcp"
    transport: "http"
    extra_headers: ["x-request-id", "traceparent"]
    access_groups: ["aegis-pilot"]
guardrails:
  - guardrail_name: "mcp-jwt-signer"
    litellm_params:
      guardrail: mcp_jwt_signer
      mode: "pre_mcp_call"
      default_on: true
      issuer: "http://127.0.0.1:4000"
      audience: "aegis"
```

```yaml
# Aegis
host:
  identity:
    type: jwt
    jwt:
      issuer: "http://127.0.0.1:4000"
      audience: aegis
      jwksUri: "http://127.0.0.1:4000/.well-known/jwks.json"
      claimGroups:
        - claim: /act/sub                  # the LiteLLM team id of the key
          map: {"<team id>": "project:flink"}
```

The map from team id to project group can come from a file that
[`team_map.py`](team_map.py) builds from LiteLLM's own team list:

```bash
LITELLM_MASTER_KEY=sk-... python team_map.py --litellm http://127.0.0.1:4000 --out teams.json
```

```yaml
      claimGroups:
        - {claim: /act/sub, mapFile: teams.json}
```

A client behind LiteLLM needs no knowledge of Aegis when the gateway sets
`approval.promoteOnRetry: true`, `approval.advertiseControlArguments: false` and
`vrp.previewOnHold: true`: a held call is completed by repeating it after the approval.

Observed with 1.105.0: the token is RS256, lives 300 seconds, has `sub` set to the key's user and
`act.sub` set to the key's team id. The signing key is read from `MCP_JWT_SIGNING_KEY`, and the
public key is served at `/.well-known/jwks.json`. LiteLLM also opens sessions of its own that carry
no token (a probe before an operation). Aegis answers those 401. Listing and calling for a key were
not affected by that in the run.

The signed path is in the compatibility matrix as well. On 2026-12-12 (UTC)
[`signed_conformance.py`](signed_conformance.py) was run against 1.104.9, 1.105.0, 1.109.5 and
1.113.2, once without a database, with LiteLLM's admin key (`master_key`), and once with
database-backed keys and teams. Each release passed all 20 checks without a database and all 25
with one, and the token had the same shape in all four.
[`COMPATIBILITY.md`](COMPATIBILITY.md#the-signed-token-path) has the table, what differs between
the releases and what each of the two modes proves.

To run the signed test against one environment:

```bash
python adopters/integrations/litellm/signed_conformance.py \
    --aegis-jar "$PWD/aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar" \
    --litellm venv/bin/litellm                               # Windows: venv\Scripts\litellm.exe
```

It needs the same three ports as the header test. It writes its configuration files into its run
folder, makes its keys at run time and hands them to the processes through their environment.
Without a database it uses LiteLLM's admin key (`master_key`). With `--with-database` it reads
`DATABASE_URL` from the environment, creates three teams, and a user with one key in each, and
removes the users and keys at the end. The environment then needs the `prisma` package with a
generated client, which the script does not install.

This path was run end to end. The run was made once, on one machine, with LiteLLM 1.105.0 and
LLMAO's hooks, a Bedrock model and a local Apache Flink 1.20.1 MiniCluster. The requester and the
approvers are test names played by a script. It was not run behind Knox, with LLMAO's portal or with
a real ASF-issued token, and neither load nor latency was measured. The configs, the transcripts and
the journal are in
[Responsible AI with Aegis](../../../docs/responsible-ai/responcible-ai-with-aegis.md).
