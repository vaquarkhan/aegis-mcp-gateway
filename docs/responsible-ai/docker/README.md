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
# Open-source LLM default (Docker)

This folder runs an **open-source** model as the default for Responsible AI / LiteLLM work:

| Piece | Default |
| --- | --- |
| Model alias (what agents ask for) | `oss-llama` |
| Backend | [Ollama](https://ollama.com/) in Docker |
| Weights (smoke) | `llama3.2:1b` (override with `AEGIS_OSS_OLLAMA_TAG`) |
| OpenAI-compatible proxy | LiteLLM 1.105.0 on `http://127.0.0.1:4000` |

**No Amazon Bedrock or cloud API keys.** Aegis does not call the model; it only sees MCP tool
calls. The RAI harness default model id is `oss-llama` (override with `AEGIS_RAI_MODEL`).

## Validate

From the repository root (Docker Desktop / Linux containers):

```powershell
./docs/responsible-ai/docker/validate.ps1
```

That script: `compose up` → pull the Ollama tag → `GET /v1/models` must list `oss-llama` → one
`chat/completions` call must return text.

## Use any other open-source model

1. Pull it in Ollama, for example `docker compose exec ollama ollama pull qwen2.5:7b`.
2. Edit `litellm.yaml`: set `litellm_params.model` to `ollama/<tag>` (or point `api_base` at a
   self-hosted vLLM / llama.cpp OpenAI server).
3. Keep or rename `model_name` (`oss-llama` or your own alias).
4. Set `AEGIS_RAI_MODEL` to that `model_name`.

More providers (including optional Bedrock): [../PROVIDERS.md](../PROVIDERS.md).

## Stop

```powershell
docker compose -f docs/responsible-ai/docker/docker-compose.yml down
```
