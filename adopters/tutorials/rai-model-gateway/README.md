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
# Model gateway tutorial: the files

The two files that
[Tutorial: put Aegis behind a model gateway](../../../docs/TUTORIAL-RAI-MODEL-GATEWAY.md) adds to the
LiteLLM registration recipe. The tutorial has every command and the answer I got for each. This
page says what the files are and does not repeat the commands.

Aegis is not an Apache project. Nothing here is a statement by, or an endorsement from, the Apache
Software Foundation, the LLMAO project or LiteLLM.

This tutorial uses the **asserted-header** path so the setup stays small. For verified identity
(LiteLLM signs, Aegis verifies JWKS), use the
[`signed-quickstart`](../../integrations/litellm/signed-quickstart/README.md) instead.

## Files

| File | What it is |
| --- | --- |
| [`aegis-tutorial.yaml`](aegis-tutorial.yaml) | The Aegis side of the tutorial from its step 2 on: the recipe's Aegis configuration with one key added |
| [`job_service.py`](job_service.py) | A stand-in for a backend. It holds two jobs in memory, answers the two requests of the demo tools and prints every request it receives |

Used unchanged from [`adopters/integrations/litellm`](../../integrations/litellm/README.md):

| File | Used for |
| --- | --- |
| [`litellm-config.yaml`](../../integrations/litellm/litellm-config.yaml) | The LiteLLM side in every step of the tutorial |
| [`aegis-litellm.yaml`](../../integrations/litellm/aegis-litellm.yaml) | The Aegis side in step 1, the conformance test |
| [`conformance.py`](../../integrations/litellm/conformance.py) | Step 1 |

## What `aegis-tutorial.yaml` adds

One key. I compared the two files after loading them as YAML, and nothing else differs. The
comments at the top of the file differ.

```diff
 approval:
   keyEnv: AEGIS_APPROVAL_KEY
+  promoteOnRetry: true
```

| Key | Why |
| --- | --- |
| `approval.promoteOnRetry: true` | A client behind the LiteLLM proxy has no route to the Aegis admin API, so it cannot collect an approval token. With this key it repeats the same call after the approval and Aegis uses the stored token itself. See [Approval without carrying a token](../../../docs/CONFIGURATION.md#approval-without-carrying-a-token) |

The recipe file already has what else the tutorial needs: an approver with her own token (`fiona`,
in `pmc:demo`), the headers the proxy may assert, and the request id header. Its write tool is of
class MUTATE, so the tutorial needs no dry run and does not set `vrp.previewOnHold`.

## Ports and variables

| What | Value |
| --- | --- |
| Job service | `127.0.0.1:18081`, the `baseUrl` of the source in `aegis-tutorial.yaml` |
| Aegis | `127.0.0.1:18079`, `host.listen` in `aegis-tutorial.yaml` and the `url` in `litellm-config.yaml` |
| LiteLLM proxy | `127.0.0.1:4000`, given on its command line |
| `AEGIS_MCP_TOKEN` | The token the proxy presents to Aegis. Read by both |
| `AEGIS_APPROVER_TOKEN` | The approver's own token. Read by Aegis |
| `AEGIS_APPROVAL_KEY` | The key Aegis signs approval tokens with, at least 32 bytes |
| `LITELLM_MASTER_KEY` | LiteLLM's admin key (`master_key`). Read by the proxy |

No token is in a file. The tutorial makes random demo values in the terminal.

## The job service

```text
GET  /jobs                 the two jobs and their state
POST /jobs/<id>/stop       sets one job to STOPPED
```

It listens on `127.0.0.1` only and has no authentication. It is a teaching backend: put nothing
else behind it. It takes one option, `--port`, for the case that 18081 is taken. Change the
`baseUrl` in your copy of `aegis-tutorial.yaml` to match.

## What this is not

A production setup. The tokens are demo values, every hop is plain HTTP on the loopback address,
state is kept in memory, and the user of a call is asserted by the proxy and not verified. The
tutorial's section "Where this goes in production" says what changes.
