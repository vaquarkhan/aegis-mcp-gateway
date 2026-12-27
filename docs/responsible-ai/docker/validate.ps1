# Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

<#
.SYNOPSIS
  Validates the open-source default LLM (oss-llama via Ollama) behind LiteLLM on Docker.
.EXAMPLE
  ./validate.ps1
#>
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$modelTag = if ($env:AEGIS_OSS_OLLAMA_TAG) { $env:AEGIS_OSS_OLLAMA_TAG } else { 'llama3.2:1b' }
$alias = if ($env:AEGIS_RAI_MODEL) { $env:AEGIS_RAI_MODEL } else { 'oss-llama' }
$master = 'sk-local-rai-oss'
$compose = Join-Path $here 'docker-compose.yml'

Write-Host "=== compose up ==="
docker compose -f $compose up -d
if ($LASTEXITCODE -ne 0) { throw 'docker compose up failed' }

Write-Host "=== wait for Ollama ==="
$ollamaReady = $false
for ($i = 0; $i -lt 60; $i++) {
  try {
    $r = Invoke-WebRequest -Uri 'http://127.0.0.1:11434/api/tags' -UseBasicParsing -TimeoutSec 3
    if ($r.StatusCode -eq 200) { $ollamaReady = $true; break }
  } catch {}
  Start-Sleep -Seconds 2
}
if (-not $ollamaReady) { throw 'Ollama did not become ready on :11434' }

Write-Host "=== pull open-source model $modelTag ==="
docker compose -f $compose exec -T ollama ollama pull $modelTag
if ($LASTEXITCODE -ne 0) { throw "ollama pull $modelTag failed" }

Write-Host "=== wait for LiteLLM ==="
$proxyReady = $false
for ($i = 0; $i -lt 60; $i++) {
  try {
    $r = Invoke-WebRequest -Uri 'http://127.0.0.1:4000/health/liveliness' -UseBasicParsing -TimeoutSec 3
    if ($r.StatusCode -eq 200) { $proxyReady = $true; break }
  } catch {}
  Start-Sleep -Seconds 2
}
if (-not $proxyReady) { throw 'LiteLLM did not become ready on :4000' }

Write-Host "=== list models ==="
$models = Invoke-RestMethod -Uri 'http://127.0.0.1:4000/v1/models' -Headers @{ Authorization = "Bearer $master" }
$ids = @($models.data | ForEach-Object { $_.id })
Write-Host ("models: " + ($ids -join ', '))
if ($ids -notcontains $alias) {
  throw "expected model alias '$alias' in proxy list; got: $($ids -join ', ')"
}

Write-Host "=== chat completions ($alias) ==="
$body = @{
  model = $alias
  messages = @(@{ role = 'user'; content = 'Reply with exactly the word OPENSOURCE and nothing else.' })
  max_tokens = 32
  temperature = 0
} | ConvertTo-Json -Depth 5
$chat = Invoke-RestMethod -Uri 'http://127.0.0.1:4000/v1/chat/completions' `
  -Method POST -Headers @{ Authorization = "Bearer $master"; 'Content-Type' = 'application/json' } `
  -Body $body
$text = [string]$chat.choices[0].message.content
Write-Host "reply: $text"
if ([string]::IsNullOrWhiteSpace($text)) { throw 'empty model reply' }

Write-Host ""
Write-Host "PASS open-source default LLM on Docker"
Write-Host "  alias=$alias ollama_tag=$modelTag"
Write-Host "  Set AEGIS_RAI_MODEL=$alias for the RAI harness (this is also the code default)."
exit 0
