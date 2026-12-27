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
# Responsible AI with Aegis

One agent is asked to stop a Flink job, first with the tool call going straight from the model
gateway to an MCP server, then with Aegis in between. The agent is the same program in both
runs and has no code for Aegis. Its system prompt tells the model not to repeat a call that was
denied or is waiting for an approval. Each run was made once, on one machine, with a local LiteLLM
1.105.0 proxy started from LLMAO's code with LLMAO's hooks, **any model registered in that proxy**,
and a local Apache Flink 1.20.1 MiniCluster (one JVM, REST on 127.0.0.1). The requester and the
approvers are test names played by a script. Nothing was run behind Knox, with LLMAO's portal or
with a real ASF-issued token, and neither load nor latency was measured.

**Default model is open-source (`oss-llama` via Ollama + LiteLLM in Docker).** No Bedrock or cloud
dependency. Aegis never calls a model. Override with `AEGIS_RAI_MODEL`. Validate:
`./docs/responsible-ai/docker/validate.ps1`. Recipes: [PROVIDERS.md](PROVIDERS.md),
[docker/README.md](docker/README.md).

Start with the story: [Responsible AI with Aegis: one agent, one Flink cluster, two runs](responcible-ai-with-aegis.md).

| Folder / file | What is in it |
|---|---|
| [PROVIDERS.md](PROVIDERS.md) | How to use OpenAI, OpenRouter, xAI, vLLM, Anthropic, Azure; optional Bedrock |
| `images` | The five diagrams of the story, as SVG and PNG |
| `evidence` | The transcripts of both runs and the Aegis journal (historical; one retained run used Bedrock) |
| `rerun` | The same files from the repeat of 12 December 2026 on a later build, compared with the first run in [RERUN.md](RERUN.md) |
| `config` | The Aegis configuration and the lines added to the proxy configuration |
| `harness` | The scripts that ran the story (`AEGIS_RAI_MODEL` required for the agent) |

Aegis is not an Apache project. This material is the author's own work and is not a position of the
Apache Software Foundation or of any Apache project.
