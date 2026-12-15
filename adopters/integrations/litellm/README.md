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

**Tested version.** The two configuration files and the conformance test were run against
`litellm[proxy]==1.105.0`, the version LLMAO pins. The recipe is bound to that version. Another
LiteLLM release may name the same keys differently or change how MCP tools are listed. This folder
does not claim a result for any other release.

LiteLLM's MCP support was under `litellm/proxy/_experimental/` in 1.105.0. A feature that is still
moving can change again between releases, which is expected.

Aegis is registered as a server here. It does not list, discover or register other servers.

## Files

| File | What it is |
| --- | --- |
| [`litellm-config.yaml`](litellm-config.yaml) | LiteLLM side: one `mcp_servers` entry named `aegis` |
| [`aegis-litellm.yaml`](aegis-litellm.yaml) | Aegis side: LiteLLM's token, the headers it may assert, a request id header, and two demo tools |
| [`conformance.py`](conformance.py) | Starts a job service, Aegis and LiteLLM with those two files and checks list and call through LiteLLM |
| [`team_map.py`](team_map.py) | Builds the map from LiteLLM team id to project group, for `claimGroups[].mapFile` |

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
an operation. 1.105.0 does this. With `required: true` Aegis refuses those and LiteLLM reports the
server as forbidden. Give LiteLLM's own identity no groups, as above, so a call without a user can
do nothing: it can list the read tools and every call is denied.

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

Observed with 1.105.0 against a recording server and then against Aegis:

- `initialize` offering MCP `2025-11-25`, then `notifications/initialized`. Aegis answers with that
  version and a session id. The revision offered comes from the MCP SDK that LiteLLM installs, not
  from the LiteLLM version itself.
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
banner on a Windows console that could not encode it otherwise. `LITELLM_LOCAL_MODEL_COST_MAP=True`
makes the proxy read the price list that ships with it and not fetch one. Set both yourself when
you start the proxy by hand.

If LiteLLM is set to name tools differently (see the note on the `aegis-` prefix above), add
`--tool-prefix auto`. The test then takes the prefix from the first `tools/list` answer and still
requires exactly the same tools for each user.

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

## The team map

A token that names a caller's team by id (for example the `act.sub` claim of a signed token) needs
a map from that id to a group. `claimGroups[].mapFile` reads the map from a JSON file at startup, so
a new project does not mean editing the Aegis configuration.
[`team_map.py`](team_map.py) builds that file from LiteLLM's own team list. A team alias becomes the
group `project:<alias>`:

```bash
LITELLM_MASTER_KEY=sk-... python team_map.py --litellm http://127.0.0.1:4000 --out teams.json
```

```yaml
host:
  identity:
    jwt:
      claimGroups:
        - {claim: /act/sub, mapFile: teams.json}
```

- The script uses the Python standard library only. It reads the team list and changes nothing in
  LiteLLM.
- The admin key is sent only to the address given with `--litellm`. That address must be https, or
  http on a loopback address, and a redirect is not followed, so the key does not reach any other
  URL.
- A team is left out, and named on stderr, when its alias is not a plain name or starts with a
  prefix given with `--skip-prefix`. Two teams with the same alias stop the script with exit status
  1 and nothing is written.
- Aegis reads the file at startup. Restart the gateway after the file changes. A file that is
  missing, empty, or holds a bad entry stops startup with that entry named; `map` and `mapFile` on
  one rule stop startup too. See [Claims to groups](../../../docs/CONFIGURATION.md#claims-to-groups).

## Known gaps

- **Collecting the approval token.** Aegis shows the token only to the requester, which on this path
  is "LiteLLM acting for the user". LiteLLM has no route to the Aegis admin API. The conformance test
  fetches the token straight from Aegis with LiteLLM's Aegis credential and the user's headers. A
  real client that only talks to LiteLLM cannot collect that token.
- **Who may name a user.** `extra_headers` copies what the LiteLLM client sent, as it is meant to.
  In this recipe Aegis believes those headers, so anyone holding a LiteLLM key can name any user and
  any group that `allowedGroups` permits. Keep `allowedGroups` narrow.
- **This recipe was not run with database-backed LiteLLM keys and teams.**
- **Windows.** The LiteLLM 1.105.0 I installed did not start on a console that could not encode its
  banner. Set `PYTHONUTF8=1`; the conformance script does.
