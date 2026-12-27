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
# LiteLLM versions and the Aegis registration recipe

The [recipe](README.md) registers Aegis as one MCP server in a LiteLLM proxy like the one the LLMAO
project runs. This page records which LiteLLM releases the recipe was run against, what the recipe
depends on in LiteLLM, what differs between those releases, and what Aegis needs from any proxy in
front of it. It also gives one command that checks a version on your own machine.

**Scope of this page.** Four LiteLLM releases, tested on 2026-12-12 (UTC), on one Windows 11
machine, with Python 3.13.2, Java 21 and the gateway jar `aegis-gateway-2.0.0-SNAPSHOT-all.jar`.
Every listener was on `127.0.0.1`, and no model and no model provider key was used. Two paths were
run for each release, from one command:

- The header-assertion path of the recipe. The proxy was a plain LiteLLM proxy started from
  [`litellm-config.yaml`](litellm-config.yaml), with no database.
- [The signed-token path](#the-signed-token-path), twice: without a database, where LiteLLM's admin
  key (`master_key`) is the only key, and with database-backed keys and teams in a local PostgreSQL.

Both tables on this page are from one run of that command, made after the gateway jar was rebuilt
with security fixes. A run of the header-assertion path earlier that day, with the jar as it was
before, gave the same 21 of 21 for all four releases. A result here is a statement about these
versions, that day and that machine, and nothing more.

Aegis is not an Apache project. Nothing on this page is a statement by, or an endorsement from, the
Apache Software Foundation, the LLMAO project or LiteLLM.

## Result in short

- All four releases passed all 21 checks of [`conformance.py`](conformance.py) with the same two
  configuration files. No per-version variant of the recipe was needed.
- LiteLLM moved its MCP code out of the experimental package between 1.105.0 and 1.109.5. The
  configuration keys the recipe uses are read the same way before and after the move.
- What LiteLLM sent to Aegis, and what a client of LiteLLM received, was the same in all four.
- One thing is known to change later: the prefix LiteLLM puts in front of tool names. The
  conformance test can now follow it (`--tool-prefix auto`).
- The signed-token path passed in all four releases as well, in both of its modes: 20 of 20 checks
  without a database and 25 of 25 with database-backed keys and teams.
- The signer reads the same options and builds the same claims in all four. For a database key the
  token names the key's user and the key's team id. For LiteLLM's admin key (`master_key`) it
  names `default_user_id` and no team.

## The matrix

Produced by [`compat_matrix.py`](compat_matrix.py). Every cell is copied from the `results.json` and
`results.md` that the runner wrote in its work folder. This table is the header-assertion path. The
signed path has [a table of its own](#the-signed-path-matrix).

| LiteLLM | Uploaded to PyPI | Checks passed | Result | Tested (UTC) | MCP SDK | Python | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1.104.9 | 2026-11-10 | 21 of 21 | pass | 2026-12-12T17:12:23Z | 2.3.0 | 3.13.2 | tool prefix `aegis-`; MCP revision 2025-11-25 |
| 1.105.0 | 2026-10-11 | 21 of 21 | pass | 2026-12-12T17:15:20Z | 2.3.0 | 3.13.2 | tool prefix `aegis-`; MCP revision 2025-11-25 |
| 1.109.5 | 2026-11-25 | 21 of 21 | pass | 2026-12-12T17:18:38Z | 2.3.0 | 3.13.2 | tool prefix `aegis-`; MCP revision 2025-11-25 |
| 1.113.2 | 2026-12-11 | 21 of 21 | pass | 2026-12-12T17:21:49Z | 2.3.0 | 3.13.2 | tool prefix `aegis-`; MCP revision 2025-11-25 |

How to read the columns:

- **Uploaded to PyPI** is the UTC day on which the release became installable. The runner finds it
  by asking uv to resolve the version with a cut-off date (`--exclude-newer`) and narrowing the date.
- **MCP SDK** is the `mcp` package that the install resolved that day. LiteLLM asks for a range, so
  the same LiteLLM version can come with a newer SDK on a later day.
- **Notes** holds two things the test saw but does not judge: the prefix LiteLLM put in front of the
  tool names, and the MCP revision Aegis recorded for the calls.

Why these four:

| Version | Why it was chosen |
| --- | --- |
| 1.105.0 | The reference version. LLMAO pins it, and the end-to-end run used it |
| 1.113.2 | The newest stable release PyPI offered on the test day |
| 1.109.5 | The last release of the 1.109 line, about half way between the two above. With it, the move of the MCP code can be placed between 1.105.0 and 1.109.5 |
| 1.104.9 | The nearest release below 1.105.0. It is a later patch of the earlier line, uploaded after 1.105.0 |

The versions were found with uv alone, by resolving `litellm` with a range, for example
`litellm<1.105.0`. PyPI offered no stable release in the 1.107 line that day.

Where the logs are, under the runner's work folder:

| Path | Content |
| --- | --- |
| `results.json` | Every version, every check with its name and outcome, the versions of uv, Java, Python and the MCP SDK, and the SHA-256 of the jar and of the three recipe files |
| `results.md` | The table above |
| `logs/install-<version>.log`, `logs/install-<version>-packages.log` | What uv did to create the environment and what it installed |
| `logs/conformance-<version>.log` | The output of `conformance.py`, one line per check |
| `runs/<version>/` | The two configuration files as used, `aegis.log`, `litellm.log`, the Aegis audit journal `audit.jsonl` and `conformance-result.json` |
| `results-signed.json`, `results-signed.md` | The same two files for the signed path: one run without a database for each version, and one with a database |
| `logs/signed-<version>-without-database.log`, `logs/signed-<version>-with-database.log` | The output of `signed_conformance.py`, one line per check |
| `runs-signed/<version>-without-database/`, `runs-signed/<version>-with-database/` | The configuration files the test wrote, `aegis-part1.log`, `aegis-part2.log`, `litellm.log`, the map `teams.json`, the journal `audit.jsonl` and `signed-result.json` |

## Check a version yourself

One command, from the repository root. It needs [uv](https://docs.astral.sh/uv/), a JDK 17 or
newer, the gateway jar and any Python 3.10 or newer to run the script. The ports 4000, 18079 and
18081 must be free.

```powershell
python adopters\integrations\litellm\compat_matrix.py --aegis-jar aegis-gateway\target\aegis-gateway-2.0.0-SNAPSHOT-all.jar --work-dir "$env:TEMP\aegis-litellm-compat" --release-dates 1.104.9 1.105.0 1.109.5 1.113.2
```

```bash
python adopters/integrations/litellm/compat_matrix.py --aegis-jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --work-dir /tmp/aegis-litellm-compat --release-dates 1.104.9 1.105.0 1.109.5 1.113.2
```

Replace the version list with the versions you care about. The command prints the table and exits
with 0 when every version passed every check, 1 when a check failed, and 2 when a version could not
be installed or started.

That command runs the header-assertion path. Add `--mode both` to run the signed path for each
version as well, without a database. The command then writes `results-signed.json` and
`results-signed.md` beside the other two files:

```powershell
python adopters\integrations\litellm\compat_matrix.py --aegis-jar aegis-gateway\target\aegis-gateway-2.0.0-SNAPSHOT-all.jar --work-dir "$env:TEMP\aegis-litellm-compat" --release-dates --mode both 1.104.9 1.105.0 1.109.5 1.113.2
```

```bash
python adopters/integrations/litellm/compat_matrix.py --aegis-jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --work-dir /tmp/aegis-litellm-compat --release-dates --mode both 1.104.9 1.105.0 1.109.5 1.113.2
```

To also run the signed path with database-backed keys and teams, add `--signed-database` and one
`--signed-use-env <version>=<path>` for each version. Three things are yours to prepare, because
the runner installs no database software and downloads no database engine:

- A PostgreSQL server, and one empty database for each version. LiteLLM changes the schema of its
  database between releases, so two releases must not share one.
- The address in the `DATABASE_URL` environment variable of the shell that starts the runner.
  Write `{version}` where the database name differs, for example
  `postgresql://<user>:<password>@127.0.0.1:5432/litellm_{version}`. The runner puts the version
  there with dots as underscores (`litellm_1_105_0`). The address is handed to the proxy through
  its environment. It is not written to a log or a result file.
- For each version, an environment that holds `litellm[proxy]` at that version and the `prisma`
  package with a client generated from that version's own `litellm/proxy/schema.prisma`. That is
  what LiteLLM needs to use a database. A version without such an environment gets the result
  `not-run` for the database row, and its row without a database stands.

What the runner does and does not do:

- It creates one environment per version under `<work-dir>/envs` with `uv venv` and
  `uv pip install "litellm[proxy]==<version>"`. The uv cache is kept under the work folder too.
  Nothing is installed into the Python that runs the script or into any other environment.
- It runs one version at a time, because the recipe uses fixed ports. It checks the ports before
  each run and again after it.
- It stops what it started. `conformance.py` ends the proxy and the gateway itself. If a run takes
  longer than `--timeout` seconds (900 by default) the runner ends the whole process tree.
- It can be run again. A complete environment is used again, an incomplete one is built again, and
  the run folder and the result files are replaced.
- It sets `PYTHONUTF8=1` and `LITELLM_LOCAL_MODEL_COST_MAP=True` for the proxy, so the proxy reads
  the price list that ships with it and does not fetch one.
- It takes `DATABASE_URL` out of the proxy's environment for the header path and for the signed run
  without a database. LiteLLM reads that variable by itself, and those two runs are meant to have
  no database.
- It does not keep LiteLLM from fetching one tokenizer file. In a new environment of these four
  releases, expect one request to `openaipublic.blob.core.windows.net` during the first run of
  the proxy. [How the database runs were made](#how-the-database-runs-were-made) says why, and
  how the test day dealt with it.

Options:

| Option | Meaning |
| --- | --- |
| `--work-dir <folder>` | Where environments, the uv cache, logs and results go. Default: `aegis-litellm-compat` in the temporary folder |
| `--use-env <version>=<path>` | Use an existing environment that already holds that version. It is not changed |
| `--release-dates` | Also look up the PyPI upload day of each version |
| `--uv <path>`, `--java <path>` | The executables, when they are not on `PATH` |
| `--python <version>` | The Python that uv should use for new environments, for example `3.13` |
| `--allow-python-download` | Let uv download a Python when none fits. Off by default, so only an installed interpreter is used |
| `--tool-prefix auto` | Passed to the tests. See [the tool name prefix](#the-tool-name-prefix) |
| `--timeout <seconds>` | Time allowed for one test run. A signed run with a database gets twice that, because the proxy prepares the empty database first |
| `--mode header`, `signed` or `both` | Which path to run. The default is `header` |
| `--signed-database` | Also run the signed path with database-backed keys and teams. Needs `DATABASE_URL` in the environment |
| `--signed-use-env <version>=<path>` | The environment for the run with a database. It is not changed |

On the test machine each environment showed as 550 to 760 MB. uv links files between its cache and
the environments, so the four environments and the cache together took about 1.4 GB. To remove
everything, delete the work folder.

## What the recipe depends on

Each row is something the recipe or the conformance test relies on. The kind says how firm it is:

- **MCP standard**: part of the Model Context Protocol, and stable. Any conforming client or proxy
  does it.
- **LiteLLM configuration**: a documented LiteLLM feature. It is a key, header or endpoint that
  LiteLLM reads from the operator's configuration or from a client request, and LiteLLM's public
  documentation describes these. The documentation was not opened on the test day, because the test
  allowed package downloads only, so this label rests on the source of the four releases.
- **LiteLLM behaviour**: an internal of LiteLLM's MCP code, which was in the experimental package up
  to 1.105.0. It is what the proxy was seen to do, and nothing promises it. This is where a release
  may differ, and that is to be expected.

The source column gives the place in LiteLLM 1.105.0, relative to the `litellm` package. The last
column says whether all four releases agreed.

### Configuration keys

| Dependency | Kind | Source in 1.105.0 | Same in all four |
| --- | --- | --- | --- |
| `general_settings.master_key`, and `os.environ/NAME` as a value | LiteLLM configuration | `proxy/proxy_server.py` 6697 to 6699 | Yes |
| `mcp_servers` as a map from server name to settings | LiteLLM configuration | `proxy/proxy_server.py` 7068 and 7078 | Yes |
| A server name without the prefix separator, so no hyphen | LiteLLM behaviour | `proxy/_experimental/mcp_server/utils.py` 502 to 514 | Yes |
| `url` | LiteLLM configuration | `proxy/_experimental/mcp_server/mcp_server_manager.py` 2448 | Yes |
| `transport: "http"`, which is Streamable HTTP and also the default | LiteLLM configuration; the transport is MCP standard | same file, 2629; `types/mcp.py` 27 to 30 | Yes |
| `auth_type: "bearer_token"` | LiteLLM configuration | same file, 2475; `types/mcp.py` 44 | Yes |
| `authentication_token`, read from the environment. `auth_value` is read when it is absent | LiteLLM configuration | same file, 2631 | Yes |
| `description` | LiteLLM configuration | same file, 2423 to 2424 | Yes |
| `extra_headers`: names of client request headers to copy to the upstream server | LiteLLM configuration | same file, 2633, and the copy loop at 1207 to 1215 | Yes |

### What a client of LiteLLM relies on

| Dependency | Kind | Source in 1.105.0 | Same in all four |
| --- | --- | --- | --- |
| MCP at `/mcp` on the proxy, with LiteLLM's admin key (`master_key`) as the bearer token | LiteLLM configuration | `proxy/_experimental/mcp_server/server.py` | Yes |
| A single JSON-RPC `POST` without `initialize` first is answered. The test uses this. A client that sends `initialize` first is answered too | LiteLLM behaviour | same file, 602 to 606 and 653 | Yes |
| The `x-mcp-servers: aegis` request header selects the server | LiteLLM configuration | `proxy/_types.py` 4953 | Yes, the constant moved (see below) |
| Tool names are the server name, `-`, then the Aegis tool name | LiteLLM behaviour, with a change announced in the source | `proxy/_experimental/mcp_server/utils.py` 46 to 47, 81 to 82, 292 to 333 | Yes |
| A tool result from Aegis reaches the client as it is: `isError`, the text, and the decision block in `_meta` | MCP standard | Observed, not read from source | Yes |
| `/health/liveliness` answers 200 when the proxy is up. Only the test uses it | LiteLLM configuration | `proxy/health_endpoints/_health_endpoints.py` 1960 | Yes |

### What Aegis sees from LiteLLM

| Dependency | Kind | Source in 1.105.0 | Same in all four |
| --- | --- | --- | --- |
| `Authorization: Bearer <token>` on every upstream request | LiteLLM configuration | `experimental_mcp_client/client.py` 739 to 741 | Yes |
| `initialize` offering MCP `2025-11-25`. In its default mode LiteLLM lets the MCP SDK choose the revision and accepts what the server answers from a fixed list | MCP standard for the negotiation; the revision comes from the SDK | same file, 543 to 548; `types/mcp.py` 65 to 66 | Yes, with SDK 2.3.0 in all four |
| A new session for each operation: `initialize`, `notifications/initialized`, a `GET` for a stream that Aegis answers with 405, the operation, then `DELETE` | The messages are MCP standard. One session per operation is LiteLLM behaviour | same file, 677 to 693, 817 to 833, 878 to 927 | Yes |
| Sessions without client headers: a tool listing at startup, and from time to time a session that only initializes | LiteLLM behaviour | `proxy/_experimental/mcp_server/mcp_server_manager.py` 2308 to 2370 | Yes |
| The headers named in `extra_headers` are on every request of the session, when the client sent them. No other client header and no LiteLLM key reaches Aegis | LiteLLM behaviour | same file, 1207 to 1215 | Yes |
| From a client's `_meta`, only `traceparent` and `tracestate` are passed on. A `progressToken` is added on the LiteLLM side | LiteLLM behaviour | `proxy/_experimental/mcp_server/server.py` 249 to 268 | Yes |
| An upstream answer with another HTTP status becomes a tool result with `isError: true` and a generic text. The body is not passed on | LiteLLM behaviour | `experimental_mcp_client/client.py` 874 to 876 and 958 | Yes |

The recipe already absorbs the three rows that are plain behaviour and matter most:

- Sessions without client headers are allowed by `required: false`, and LiteLLM's own identity has
  no groups, so such a session can list the read tools and call nothing.
- Control values travel as the tool arguments `approvalToken`, `dryRun` and `dryRunReceipt`, because
  `_meta` keys do not pass.
- Aegis answers a denial with HTTP 200 and a tool result, because the body of any other status
  would not pass.

How the last column was filled. The configuration rows come from reading the same lines in each
installed release. The behaviour rows come from a recording forwarder that was placed between
LiteLLM and Aegis for one extra run per version. It noted every upstream request for seven
operations: a listing with a user, a listing without one, an allowed call, a denied call, a call
with extra `_meta` keys, a call that the forwarder answered with HTTP 403, and an `initialize` from
the client. The notes were the same for all four releases, apart from the place of the `GET`, which
runs beside the other requests. The forwarder is a scratch tool of that test day and is not in this
repository, so treat those rows as observed once.

## Differences between the four releases

None of these changed a result. They are listed so that a reader knows what moved.

| Difference | Releases | Effect on the recipe |
| --- | --- | --- |
| The MCP server code is in `litellm/proxy/_experimental/mcp_server/` (72 and 78 Python files) in 1.104.9 and 1.105.0. In 1.109.5 and 1.113.2 it is in `litellm/proxy/mcp_server/` (86 and 90 files), and the old package is one file that points to the new one. The client code moved from `litellm/experimental_mcp_client/` to `litellm/mcp_client/` | Between 1.105.0 and 1.109.5 | None. The recipe uses configuration, not imports. Code that imports the old path should move to the new one |
| The `x-mcp-servers` header name is defined in `proxy/_types.py` (line 4804 in 1.104.9, 4953 in 1.105.0) and later in `types/proxy/auth/special_headers.py` (line 14 in 1.109.5 and 1.113.2) | Between 1.105.0 and 1.109.5 | None. The header is the same |
| The lines that read the recipe's keys moved, and read the same keys with the same defaults. `authentication_token`: `mcp_server_manager.py` 2577, 2631, 2813, 3024. `extra_headers`: 2579, 2633, 2815, 3026. `transport`: 2575, 2629, 2811, 3022. `mcp_servers`: `proxy_server.py` 6852, 7068, 7510, 7626 | All four, in version order | None |
| More keys are read for each server over time. 1.104.9 does not read `protocol_version` or `pinned_tools`. 1.109.5 adds `rpm` and three `id_jag_` keys. 1.113.2 adds `events`, `tool_name_to_display_name` and `tool_name_to_description` | All four | None. The recipe sets none of them |
| The upstream MCP revision can be set with `protocol_version` from 1.105.0 on (`mcp_server_manager.py` 2603 to 2604, 2772 to 2774 in 1.109.5, 2983 to 2985 in 1.113.2). The default is `auto`. 1.104.9 has no such key and always lets the SDK choose (`experimental_mcp_client/client.py` 581). From 1.109.5 the value `2026-07-28` is accepted as well (`types/mcp.py` 66) | 1.104.9, then 1.105.0, then 1.109.5 and later | None. The recipe leaves the default, and all four offered `2025-11-25` |
| The MCP SDK requirement is `mcp>=2.2.0,<3` in 1.104.9 and 1.105.0 and `mcp>=2.3.0,<3` in 1.109.5 and 1.113.2. In 1.113.2 the `proxy` extra also installs a separate `litellm-proxy` package of the same version | See the left column | None. All four environments resolved `mcp` 2.3.0 on the test day |

Nothing was found that the recipe could not absorb, so no version is listed as unsupported.

### The tool name prefix

All four releases name an Aegis tool `aegis-<tool>` by default. All four also carry the same note in
their source (`utils.py`, lines 81 to 82 in 1.105.0 and 103 to 104 in 1.113.2): a three-character
prefix, switched on with `LITELLM_USE_SHORT_MCP_TOOL_PREFIX`, is opt-in now and is planned to become
the default in a later release. `MCP_TOOL_PREFIX_SEPARATOR` changes the `-`.

That makes the literal `aegis-` an accident of today's default and not something the integration
needs. What the integration needs is that each user is offered exactly the tools Aegis admits for
that user, and that a tool can be called by the name it was listed under. The conformance test was
changed to say so:

- By default it still expects `aegis-`, so a matrix run proves the default naming.
- With `--tool-prefix auto` it takes the prefix from the first `tools/list` answer. The checks stay
  exact: the listing for a project member must hold the read and the write tool and nothing else,
  under that one prefix.
- The check "tools/list without an asserted user never shows the write tool" now matches the write
  tool's name under any prefix, so it holds whichever naming a release uses. This is stricter than
  before.

This was tried with 1.113.2 and `LITELLM_USE_SHORT_MCP_TOOL_PREFIX=true`, in two extra runs of the
runner that used the 1.113.2 environment of the matrix through `--use-env`. They are not rows of the
matrix, because the proxy was not in its default setting.

| Run | Prefix LiteLLM listed | Checks passed | Result |
| --- | --- | --- | --- |
| Default `--tool-prefix` | `xBl-` | 19 of 21 | fail: the two listing checks that compare names |
| `--tool-prefix auto` | `xBl-` | 21 of 21 | pass |

In the first run the other 19 checks passed. They call the tools by their `aegis-` names, and
LiteLLM 1.113.2 still accepted those names while it listed the short ones.

No check was removed, and no check was made to accept less for the versions in the matrix.

### What changed in the conformance test

The test had passed 21 of 21 with 1.105.0 before any change, and it passes 21 of 21 with 1.105.0
after them. The changes, all of them:

| Change | Why | Effect on a check |
| --- | --- | --- |
| `--tool-prefix`, default `aegis-`, or `auto` | The prefix is LiteLLM's default and is announced to change | None by default. With `auto` the listing checks and the calls use the prefix LiteLLM listed |
| "tools/list without an asserted user never shows the write tool" looks for the write tool under any prefix | The old form could pass unnoticed when the prefix was not `aegis-` | Stricter |
| `--result-file` writes the outcome of every check as JSON | The runner reads it | None |
| The proxy is started with `LITELLM_LOCAL_MODEL_COST_MAP=True` | The proxy then reads the price list that ships with it and does not fetch one | None |
| A line that points to this page when the version is not 1.105.0 | So a reader finds the matrix | None |

## What is still tied to a version

- **The four versions.** Nothing older than 1.104.9 and nothing between the tested releases was
  run. Where the `mcp_servers` keys first appeared was not established.
- **The MCP SDK.** The revision LiteLLM offers to Aegis comes from the `mcp` package, which is
  installed from a range. A later install of the same LiteLLM version can bring a newer SDK. Aegis
  answers `initialize` for the revisions 2025-03-26 to 2025-11-25.
- **`protocol_version: "2026-07-28"`.** LiteLLM 1.109.5 and later can be told to use it. The recipe
  does not set it, and it was not run.
- **The tool name prefix.** See above. A client that builds tool names itself depends on the
  default.
- **The pinned test.** `conformance.py` still treats 1.105.0 as the reference and asks for
  `--allow-other-version` for anything else. The runner passes that flag.
- **The platform.** Windows 11 and Python 3.13.2 only. Linux and macOS were not run for this page.
- **Database-backed keys.** The header path of the matrix used LiteLLM's admin key (`master_key`)
  and no database. The signed path was run both ways.
- **The Prisma client.** The database runs used `prisma` 0.15.0 with its engines 5.17.0 in all
  four environments. LiteLLM asks for a range (`prisma>=0.11.0,<1.0`, in its `extra-proxy` extra),
  so another install can bring another version.

## The signed-token path

The recipe's second path uses LiteLLM's `mcp_jwt_signer` guardrail. LiteLLM signs a short-lived
token for each MCP request, and Aegis verifies it against the JWKS that LiteLLM serves. No header
is believed, and LiteLLM holds no bearer token for Aegis. The
[README](README.md#the-signed-path-no-asserted-headers) has the configuration.

[`signed_conformance.py`](signed_conformance.py) tests this path for one release. The runner runs
it for a list of releases with `--mode both`.

### The signed-path matrix

Every cell is copied from the `results-signed.json` and `results-signed.md` that the runner wrote
in its work folder, in the same run as [the matrix above](#the-matrix).

| LiteLLM | Database | Checks passed | Result | Tested (UTC) | Notes |
| --- | --- | --- | --- | --- | --- |
| 1.104.9 | without | 20 of 20 | pass | 2026-12-12T17:12:50Z | admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 36 signed requests |
| 1.104.9 | with | 25 of 25 | pass | 2026-12-12T17:13:27Z | database key token: sub `alice-baa41f37`, act.sub a team id, 300 s; admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 67 signed requests; prisma 0.15.0; existing environment |
| 1.105.0 | without | 20 of 20 | pass | 2026-12-12T17:15:49Z | admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 36 signed requests |
| 1.105.0 | with | 25 of 25 | pass | 2026-12-12T17:16:47Z | database key token: sub `alice-ede75547`, act.sub a team id, 300 s; admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 67 signed requests; prisma 0.15.0; existing environment |
| 1.109.5 | without | 20 of 20 | pass | 2026-12-12T17:19:10Z | admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 61 signed requests |
| 1.109.5 | with | 25 of 25 | pass | 2026-12-12T17:19:47Z | database key token: sub `alice-0da9f94d`, act.sub a team id, 300 s; admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 117 signed requests; prisma 0.15.0; existing environment |
| 1.113.2 | without | 20 of 20 | pass | 2026-12-12T17:22:24Z | admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 61 signed requests |
| 1.113.2 | with | 25 of 25 | pass | 2026-12-12T17:23:08Z | database key token: sub `alice-da2d9cd4`, act.sub a team id, 300 s; admin key token: sub `default_user_id`, act.sub `litellm-proxy`, 300 s; requests without a token: 1 at startup, 1 during the checks; 117 signed requests; prisma 0.15.0; existing environment |

How to read the columns:

- **Database** says which of the two modes the row is.
  [The two modes prove different things](#what-each-mode-proves).
- **Notes** holds what the test saw. First, what the token on the admitted call named: `sub`,
  `act.sub` and its lifetime. A team id is not printed, because it is new on every run, and the
  user of a database key carries a suffix that is new on every run. Then the number of requests
  LiteLLM sent to Aegis without a token, while it started and during the checks, and the number of
  signed requests in the whole run. A row with a database also names the `prisma` version, and
  `existing environment` says that the run used an environment given with `--signed-use-env`.

### What the signed test does

The test starts a job service, Aegis and the proxy on the ports of the header test. The proxy runs
with the signer on, and with `issuer` and `audience` set as in the README. Aegis runs with
`host.identity.type: jwt`, the same issuer and audience, and `jwksUri` pointing at the proxy's
`/.well-known/jwks.json`. LiteLLM makes its own signing key pair when it starts. The test holds no
signing key, and it writes no key and no token to a file.

One thing is added for the test. A relay stands between LiteLLM and Aegis, on the port of the job
service. It passes every request of LiteLLM on unchanged and notes the `Authorization` header. That
is how the test reads the token LiteLLM signed, judges the requests LiteLLM made without one, and
presents a real token to Aegis directly. A real setup names Aegis in `mcp_servers` and has no
relay.

The run has two parts, and Aegis is restarted between them:

- **Part 1.** Aegis verifies the token and has no claim-to-group rule. A verified caller has no
  group.
- **Part 2.** Aegis also maps `act.sub` to a project group, with `claimGroups` and a `mapFile`.

The same read call is denied in part 1 and admitted in part 2. So the rule is what admitted it.

The checks, in the order they run:

| Group | Checks |
| --- | --- |
| The key | The proxy publishes one RSA signing key with a key id at `/.well-known/jwks.json` |
| Part 1 | Every request the proxy sent without a token while it started was answered 401. A tool listing through the proxy works after those refusals, and a verified caller without a group is offered the two read tools and not the write tool. The read call is denied with `POLICY_DENIED` and does not reach the backend |
| Part 2 | The listing now offers the write tool as well. The same read call is admitted and reaches the backend once. The token on that call is RS256, signed with the published key, for the configured issuer and audience, and lives 300 seconds or less. The token names the caller the key stands for. The Aegis journal names that caller: `effectiveSubject` is the token's `sub`, `actor` is its `act.sub`, `authMethod` is `jwt:RS256` and `issuer` is the proxy |
| Headers | The client sends `x-aegis-user` and `x-aegis-groups` that name another user and another group, and LiteLLM copies them to Aegis. The call is still decided and journaled for the caller in the token |
| The group | A call to the tool of another group is refused with `POLICY_DENIED`. A write by the mapped group is held with `APPROVAL_REQUIRED`. Neither reaches the backend |
| Aegis asked directly | Without a token: 401. With the token LiteLLM signed, as it is: accepted. The same token with `act.sub` changed: 401. The same claims and key id signed by another key: 401. The same claims with `alg` set to `none`: 401 |
| With a database only | `team_map.py` maps the two project teams and leaves the third out. A key of the other team gets that team's group and nothing else. A key of a team that is not in the map gets no group. The admin key's token names no team and gets no group. Each key's calls are journaled under its own user and team |
| The whole run | Every request the proxy sent without a token during the checks was answered 401 as well |

That is 20 checks without a database and 25 with one.

The requests without a token are LiteLLM's own. When it starts, it lists the tools of each server
with no client behind the request. Later, when a client opens a session with the proxy and the
server record has no `instructions`, LiteLLM opens an upstream session that only initializes, to
read the instructions of the server, at most once in ten seconds (`mcp_server_manager.py` 2308 to
2370 in 1.105.0; the same probe is at line 2317 in 1.104.9, 2525 in 1.109.5 and 2736 in 1.113.2).
Neither request goes through the signer. Aegis answers 401, LiteLLM notes the failure in its log,
and the client request that followed was answered in every run. The source says the second kind is
skipped when the server record sets `instructions`. That was not run.

Before the matrix was run, an earlier form of the test, with 19 checks, was run twice against
1.105.0 with something taken away, to see that its checks can fail. Without the claim-to-group rule
in part 2, the four checks that need the group failed. With another audience in the Aegis
configuration, 15 of the 19 checks failed. Both runs used changed copies of the script that are not
in this repository.

### What each mode proves

**Without a database.** LiteLLM's admin key (`master_key`) is the only key. LiteLLM signs that key
as the user `default_user_id`, its name for the admin, and as the team `litellm-proxy`, the value
the signer uses for a key without a team and without an organisation. All four releases did this.
The map of this mode therefore gives the project group to the value `litellm-proxy`.

This mode shows, for one release:

- The signer produces a token that Aegis verifies against the JWKS the same proxy serves.
- Aegis admits a call only with such a token. A request without a token, a changed token, a token
  signed by another key and an unsigned token are all answered 401.
- The caller in the Aegis journal is the caller in the token. A header that names someone else
  changes nothing.
- A claim-to-group rule on `act.sub` decides the call: denied without the rule, admitted with it.
- The requests LiteLLM makes without a token do not disturb a listing or a call.

It does not show that two teams are kept apart, because this mode has one caller. Its map is a way
to exercise the rule and not a map to deploy: every key without a team carries the same value, and
the admin key is one of them.

**With a database.** The test creates three teams, and a user with one key in each, through
LiteLLM's admin API. It builds the map with [`team_map.py`](team_map.py) from LiteLLM's own team
list. This mode shows, in addition:

- The token names the key's user as `sub` and the key's team id as `act.sub`.
- `team_map.py` reads the team list of that release and writes a map that Aegis accepts.
- A key gets the group of its own team and nothing else. The read of the other project is denied.
- A key of a team that is not in the map is verified and gets no group.
- The admin key gets no group, because its token names no team.
- Each key's calls are journaled under its own user and its own team.

### The signer in the four releases

The signer was read in each installed release. The file is
`litellm/proxy/guardrails/guardrail_hooks/mcp_jwt_signer/mcp_jwt_signer.py` in all four. Line
numbers are those of 1.105.0, and a path without a folder is that file.

The same in all four:

| What | How it is decided | Source in 1.105.0 |
| --- | --- | --- |
| Configuration | The guardrail `mcp_jwt_signer` with the mode `pre_mcp_call`. The same 17 options are read in all four. The recipe sets `issuer` and `audience` | `__init__.py` in the same folder; `types/guardrails.py` 137 |
| Signing key | `MCP_JWT_SIGNING_KEY`, as PEM text or as `file://` and a path. Without it an RSA 2048 key pair is made at startup, so the key changes when the proxy restarts | 249, 140, 295 |
| Key id | The first 16 hex characters of the SHA-256 of the public key | 168 |
| Algorithm | RS256, with the key id in the `kid` header | 246, 869 |
| `iss` | The `issuer` option, else `MCP_JWT_ISSUER`, else `LITELLM_EXTERNAL_URL`, else `litellm` | 307 |
| `aud` | The `audience` option, else `MCP_JWT_AUDIENCE`, else `mcp` | 309, 248 |
| `iat`, `nbf`, `exp` | The time of signing, and `ttl_seconds` after it. The default is 300 seconds | 711, 247, 311 |
| `sub` | The first source in `end_user_claim_sources` that has a value. By default that is the subject of a verified incoming token, then the user id of the key. A key without a user gets `apikey:` and a hash of the key | 330, 719, 611 |
| `act.sub` | The team id of the key, else its organisation id, else `litellm-proxy` | 729 |
| `scope` | `mcp:tools/call mcp:tools/<tool>:call` for a call and `mcp:tools/list` for a listing, unless `allowed_scopes` is set | 739 |
| `email`, `end_user_id` | Present only when the key has them | 724, 735 |
| Where the token goes | Into the `Authorization` header of the upstream request, for calls and for listings | 128, 877 |
| JWKS | `/.well-known/jwks.json` on the proxy. `/.well-known/openid-configuration` names it as `jwks_uri` | `proxy/_experimental/mcp_server/discoverable_endpoints.py` 2900 and 2873 |
| The admin key | LiteLLM gives it the user id `default_user_id` and no team. So `sub` is `default_user_id` and `act.sub` is `litellm-proxy` | `constants.py` 1738; `proxy/auth/user_api_key_auth.py` 778 |

What differs. A difference between releases of a feature that is still moving is expected, and
none of these changed a result:

| Difference | Releases | Effect on the signed path |
| --- | --- | --- |
| The JWKS and discovery routes moved with the MCP code. They are in `proxy/_experimental/mcp_server/discoverable_endpoints.py` (lines 2855 and 2828 in 1.104.9, 2900 and 2873 in 1.105.0) and later in `proxy/mcp_server/discoverable_endpoints.py` (3433 and 3406 in 1.109.5, 3519 and 3492 in 1.113.2) | Between 1.105.0 and 1.109.5 | None. The two addresses are the same |
| A listing whose hook data holds no `extra_headers` is passed on unsigned (`mcp_jwt_signer.py` 809 in 1.105.0, 814 in 1.109.5, 818 in 1.113.2). 1.104.9 has no such line | From 1.105.0 | None seen. A listing for a key was signed in all four |
| The guardrail's `timeout` is handed to the signer (`__init__.py` 65) and used when the signer itself fetches another issuer's keys | From 1.105.0 | None. The recipe does not use the options that verify an incoming token |
| The helper that signs a listing reads the client's own bearer through `MCPRequestHandler.guardrail_bearer_from_raw_headers` (line 946). Before, it read the `Authorization` header itself (937 in 1.105.0) | 1.113.2 | None. That value is used only by the options that verify an incoming token |
| The constructor arguments are typed differently, and JSON answers are decoded through a helper | 1.109.5, then 1.113.2 | None |
| The number of signed requests LiteLLM sent for the same client requests. Without a database: 36 in 1.104.9 and 1.105.0; 61 in 1.109.5 and 1.113.2. With a database: 67 in 1.104.9 and 1.105.0; 117 in 1.109.5 and 1.113.2. A recording of the request order, made with a scratch probe earlier that day, showed that 1.109.5 and 1.113.2 open one more signed session, which lists the tools, before a call | 1.109.5 and 1.113.2 | None. No outcome changed |

### How the database runs were made

Nothing was downloaded for the database runs on the test day:

- PostgreSQL 17.6 was already on the machine as unpacked binaries. A new cluster was made in a
  scratch folder, listening on `127.0.0.1:55432`, with one empty database for each release.
- For each release a second environment was made with uv and the network switched off
  (`--offline`). It holds `litellm[proxy]` at that version, from the uv cache of the matrix, and
  `prisma` 0.15.0, from the uv cache of the machine. The matrix environments were not changed.
- The Prisma client was generated in each of those environments from that release's own
  `litellm/proxy/schema.prisma`, with the Prisma command line tool and engines 5.17.0 that an
  earlier run had left on the machine.
- LiteLLM prepared each empty database itself when it started. Its log shows 189 migrations
  applied in 1.104.9, 195 in 1.105.0, 225 in 1.109.5 and 269 in 1.113.2.
- For the whole command, `HTTP_PROXY` and `HTTPS_PROXY` pointed at a closed loopback port, and
  `NO_PROXY` named the loopback addresses. A download would have failed and not happened.
- One download was tried and refused, in an earlier run of the day. LiteLLM keeps the tokenizer
  data of tiktoken in its own package folder and ships the `cl100k_base` file there. In these four
  wheels that copy has 1,781,382 bytes, and tiktoken expects the file of 1,681,126 bytes. The
  difference is one byte for each line. tiktoken removes a copy it does not accept and fetches the
  file from `openaipublic.blob.core.windows.net`. In the new environments the fetch was refused,
  and LiteLLM tried again for each tool listing, about 24 seconds each time, with no effect on any
  check. For the run in the table, the accepted file was copied from the matrix environment of the
  same version. There the file carries the time of the first header run in that environment, on
  2026-12-11, so LiteLLM fetched it then.
- On Windows the test sets `PRISMA_HEALTH_WATCHDOG_ENABLED=false` for the proxy in this mode. The
  end-to-end run with 1.105.0 had found that the proxy stops itself after a few minutes on Windows
  with that watchdog on. All four releases read the variable. Whether the stop still happens was
  not tried here.

On another machine the usual way applies: install `prisma` beside `litellm[proxy]` and run
`prisma generate` with LiteLLM's schema. That downloads the Prisma engines, which is why the runner
does not do it for you.

### What the signed-path result does not show

- **An approval.** The test stops at the held write. On the signed path a person who approves
  needs a token from a second issuer. That was run end to end with 1.105.0 only.
- **A signing key that outlives a restart.** Every run used a key pair LiteLLM made at startup.
  `MCP_JWT_SIGNING_KEY` was used in the end-to-end run with 1.105.0 only.
- **The signer's other options.** `end_user_claim_sources`, the claim operations, the channel
  token and the options that verify an incoming token were not set.
- **An organisation in `act.sub`.** No key had an organisation and no team.
- **A token of the proxy's key with a wrong audience, or one that has expired.** The test holds no
  signing key, so it cannot make one. The run with another audience in the Aegis configuration,
  described above, was made once, with 1.105.0.
- **LiteLLM refusing a team.** All three teams were allowed to reach the server record in LiteLLM
  (`access_groups`), so that what differs between them is decided by Aegis.
- **The direct path.** The relay was between LiteLLM and Aegis in every signed run. The header
  path, where LiteLLM talks to Aegis directly, is the first matrix.
- **Anything beyond one run.** One run for each release and mode, on Windows 11 with Python 3.13.2.

## What Aegis needs from a proxy in front of it

Aegis speaks standard MCP over Streamable HTTP. A different LiteLLM release, or a different proxy,
works in front of it when the following holds. Each point names the Aegis setting that it meets.

**1. Standard MCP over Streamable HTTP to the gateway's `/mcp`.**

- `POST` with one JSON-RPC message per request. Batches are refused.
- `initialize` with a revision from 2025-03-26 to 2025-11-25, then `notifications/initialized`.
  Aegis answers with a session id in `Mcp-Session-Id`, and the proxy sends it back on later
  requests of that session.
- Aegis answers a `GET` for a server-sent event stream with 405. The proxy must tolerate that.
- `DELETE` ends the session.
- Aegis also serves the revision 2026-07-28, which has no session. That was not run for this page.

**2. A bearer credential on every request.**

- `Authorization: Bearer <token>`, and the token is one that `host.identity` knows. In the recipe it
  is a static token: `host.identity.static.tokens` with `tokenEnv: AEGIS_MCP_TOKEN`.
- A wrong or missing token is answered 401, whatever else the request carries.
- Give that identity no groups, so the proxy can do nothing in its own name.

**3. Who the call is for, in one of two forms.**

- *Forwarded headers.* The proxy copies two headers from its own client onto the request that
  carries `tools/list` or `tools/call`: the user (`host.identity.assertion.userHeader`, here
  `X-Aegis-User`) and the user's groups (`groupsHeader`, here `X-Aegis-Groups`, comma separated).
  The proxy's identity must be in `trustedActors`, and each group must match `allowedGroups`. Each
  header may appear once. If the proxy also makes requests of its own without a user, set
  `required: false`. Aegis believes these headers, so the proxy has to be the one that decides what
  its clients may send.
- *A signed token.* The proxy presents a JWT for the user as the bearer credential, and Aegis
  verifies it: `host.identity.type: jwt` with `issuer`, `audience` and `jwksUri`, and `claimGroups`
  to turn claims into groups. Nobody has to be believed. Use this form where the proxy offers it.

**4. A request id header.**

- One header with the proxy's request id, named in `server.correlationHeader`, here `X-Request-Id`.
  Aegis accepts 1 to 128 characters from letters, digits and `. _ : -`, and writes the value to
  every audit record of the request.
- Optional: a W3C `traceparent` header. When present it decides the Aegis trace id.

**5. The answer is passed back as it is.**

- A denial is an HTTP 200 answer with a tool result: `isError: true`, the text
  `Aegis denied this call: <CODE> (step <n>). <reason>`, and a decision block in `_meta`. The proxy
  must hand that result to its client unchanged.
- Tool arguments must reach Aegis unchanged. The approval token, the dry-run switch and the dry-run
  receipt travel as the arguments `approvalToken`, `dryRun` and `dryRunReceipt` when the proxy does
  not pass `_meta`. Aegis removes them before the backend sees the call.

LiteLLM met all five points in the four tested releases, with the recipe's two files. To see
whether another release or another proxy meets them, run the conformance test: its 21 checks are
these five points seen from the client's side.
