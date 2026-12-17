<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors

  Licensed under the Apache License, Version 2.0 (the "License");
  you may not use this file except in compliance with the License.
  You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

    10|  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->
# Signed-identity quickstart (LiteLLM → Aegis)

One command brings up the **verified** identity path: LiteLLM's `mcp_jwt_signer` signs a short-lived
token for each MCP request, Aegis verifies it against LiteLLM's JWKS, and `claimGroups` maps
`act.sub` to a project group. No `x-aegis-user` / `x-aegis-groups` headers, and no static bearer
from the proxy to Aegis.

The folder above this one ships the **asserted-header** recipe. Prefer this quickstart when you
want verified identity out of the box. Proof of the mechanism across LiteLLM versions is
[`../signed_conformance.py`](../signed_conformance.py); this folder is the leave-it-running bring-up.

## Files

| File | What it is |
| --- | --- |
| [`aegis-signed.yaml`](aegis-signed.yaml) | Aegis: `identity.type: jwt`, JWKS, `claimGroups` → `teams.json` |
| [`litellm-signed.yaml`](litellm-signed.yaml) | LiteLLM: `mcp_servers.aegis` without a bearer, `mcp_jwt_signer` on |
| [`teams.json`](teams.json) | Maps LiteLLM's no-team fallback `litellm-proxy` → `project:demo` |
| [`quickstart.py`](quickstart.py) | `up` / `down` / `status` / `smoke` (Python stdlib only) |

Ports: LiteLLM `4000`, Aegis `18079`, job service `18081` (the tutorial
[`job_service.py`](../../../tutorials/rai-model-gateway/job_service.py)).

## Prerequisites

- JDK 17+, and the gateway jar (`mvn -B -DskipTests install` from the repository root)
- Python 3.10+
- `litellm[proxy]==1.105.0` (the reference version; see [`../COMPATIBILITY.md`](../COMPATIBILITY.md))
- Free ports 4000, 18079 and 18081

## One command

From the repository root (adjust the litellm launcher path for your venv):

```text
python adopters/integrations/litellm/signed-quickstart/quickstart.py up ^
  --aegis-jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar ^
  --litellm path/to/venv/Scripts/litellm.exe
```

On Unix use `\` continuations and `bin/litellm`. The script writes secrets into
`signed-quickstart/work/env.txt` (gitignored), starts the three processes, and leaves them running.

```text
python adopters/integrations/litellm/signed-quickstart/quickstart.py smoke
python adopters/integrations/litellm/signed-quickstart/quickstart.py down
```

`smoke` calls `tools/list` and an allowed READ through LiteLLM with the master key only. The
journal should show `authMethod` starting with `jwt:`.

## How to call it

Use the LiteLLM master key from `work/env.txt`. Do **not** send `x-aegis-user` or
`x-aegis-groups`: identity comes from the signed token.

With database-backed LiteLLM teams, rebuild `teams.json` with
[`../team_map.py`](../team_map.py) from LiteLLM's own team list instead of the no-team fallback map
checked in here.

## Related

- Asserted-header recipe: [`../README.md`](../README.md)
- Model gateway tutorial (asserted loopback): [`docs/TUTORIAL-RAI-MODEL-GATEWAY.md`](../../../../docs/TUTORIAL-RAI-MODEL-GATEWAY.md)
- Integration guide: [`docs/RESPONSIBLE-AI-INTEGRATION.md`](../../../../docs/RESPONSIBLE-AI-INTEGRATION.md)
- End-to-end signed story: [`docs/responsible-ai/responcible-ai-with-aegis.md`](../../../../docs/responsible-ai/responcible-ai-with-aegis.md)
