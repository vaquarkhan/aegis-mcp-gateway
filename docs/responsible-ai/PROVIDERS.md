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
# Model providers for the Responsible AI story

Aegis does not call a model. The agent in
[`harness/run_story.py`](harness/run_story.py) calls your **LiteLLM / LLMAO proxy** with an
OpenAI-compatible `POST /v1/chat/completions`. Whatever models that proxy already serves will work.
There is **no dependency on Amazon Bedrock** (or on any other single cloud).

## Default: open-source LLM (`oss-llama`)

The harness default model id is **`oss-llama`**: an open-source model behind Ollama, fronted by
LiteLLM. No cloud keys. Docker smoke validation:

```powershell
./docs/responsible-ai/docker/validate.ps1
```

Details: [docker/README.md](docker/README.md). Override the Ollama tag with `AEGIS_OSS_OLLAMA_TAG`
(default `llama3.2:1b`). Point `litellm.yaml` at any other Ollama / vLLM / llama.cpp model — keep or
rename the `oss-llama` alias.

## If the default LLM is not reachable

When the proxy is down or `oss-llama` is not registered, the harness exits before any agent turn and
prints how to start the Docker open-source stack (or how to set `AEGIS_RAI_MODEL` to another id).

Gateway-only checks (Flink, Aegis, MCP, Knox) do not need a model. Only the agent story does.

## Environment

| Variable | Required | Meaning |
| --- | --- | --- |
| `AEGIS_RAI_MODEL` | no (defaults to `oss-llama`) | Model id the proxy exposes |
| `LITELLM_MODEL` | optional alias | Used only if `AEGIS_RAI_MODEL` is unset |
| `AEGIS_OSS_OLLAMA_TAG` | no | Ollama tag for Docker validate (default `llama3.2:1b`) |

Provider credentials (API keys, cloud roles, vLLM URLs) belong in the **proxy** configuration, not in
Aegis and not in this harness.

```powershell
# use the open-source default
python run_story.py baseline

# or any other registered id
$env:AEGIS_RAI_MODEL = 'my-model-id'
python run_story.py baseline
```

## Register a model in LiteLLM (any provider)

LiteLLM accepts a `model_list` entry (or a DB-backed deployment when LLMAO uses
`store_model_in_db`). The agent only needs the **alias** you put in `model_name` / the served id.

### Self-hosted OpenAI-compatible (vLLM, Ollama, llama.cpp, …) — recommended

```yaml
model_list:
  - model_name: oss-llama                 # harness default
    litellm_params:
      model: ollama/llama3.2:1b           # or hosted_vllm/<name>, openai/<served-name>
      api_base: http://ollama:11434       # host path: http://127.0.0.1:11434
```

```powershell
# any other open-source tag
$env:AEGIS_OSS_OLLAMA_TAG = 'qwen2.5:7b'
# edit litellm.yaml model line to match, then:
./docs/responsible-ai/docker/validate.ps1
```

### OpenAI

```yaml
model_list:
  - model_name: gpt-4o-mini
    litellm_params:
      model: openai/gpt-4o-mini
      api_key: os.environ/OPENAI_API_KEY
```

### OpenRouter / xAI (and similar OpenAI-compatible commercial routers)

```yaml
model_list:
  - model_name: openrouter-auto
    litellm_params:
      model: openrouter/auto
      api_key: os.environ/OPENROUTER_API_KEY
```

Apache LLMAO production direction uses LiteLLM in front of **self-hosted vLLM** plus paid accounts
such as **xAI** and **OpenRouter** (see [llm.apache.org](https://llm.apache.org/help/faq)). Point
`OPENAI_BASE_URL` at the proxy and use a PAT; Aegis still sits on the MCP tool path, not on
inference.

### Anthropic (direct API)

```yaml
model_list:
  - model_name: claude-haiku
    litellm_params:
      model: anthropic/claude-haiku-4-5-20251001
      api_key: os.environ/ANTHROPIC_API_KEY
```

### Azure OpenAI

```yaml
model_list:
  - model_name: azure-gpt
    litellm_params:
      model: azure/<deployment-name>
      api_base: https://YOUR.openai.azure.com
      api_version: "2024-02-15-preview"
      api_key: os.environ/AZURE_OPENAI_API_KEY
```

## Optional: Amazon Bedrock (not required)

Use Bedrock only when you already have AWS credentials and want that backend for a later test.
Nothing in Aegis or this harness imports the AWS SDK or reads `AWS_*` variables.

```yaml
model_list:
  - model_name: claude-haiku-4-5
    litellm_params:
      model: bedrock/us.anthropic.claude-haiku-4-5-20251001-v1:0
      # credentials: default AWS chain (env, profile, or instance role)
```

```powershell
$env:AEGIS_RAI_MODEL = 'claude-haiku-4-5'
# Ensure the proxy process can call Bedrock (for example AWS_PROFILE or an instance role).
python run_story.py baseline
```

The retained evidence under [`evidence/`](evidence/) and [`rerun/`](rerun/) was produced once with
that Bedrock deployment. That is a historical record of one run, not a product requirement.

## Check the proxy before the story

```powershell
# List models (Docker default master key, or your LLMAO project key)
curl.exe -s http://127.0.0.1:4000/v1/models -H "Authorization: Bearer sk-local-rai-oss"
```

If the list is empty or your chosen id is missing, fix the proxy registration first. The harness
refuses to start the agent until the default (`oss-llama`) or `AEGIS_RAI_MODEL` is listed and the
proxy answers.
