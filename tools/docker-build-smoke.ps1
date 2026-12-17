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
#
# Local smoke: build the official image (proves Windows/Linux checkout + Linux container path).
#   pwsh tools/docker-build-smoke.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root
Write-Host "Building aegis-gateway:2.0.0-SNAPSHOT from $root"
docker build -t aegis-gateway:2.0.0-SNAPSHOT .
if ($LASTEXITCODE -ne 0) { throw "docker build failed with exit $LASTEXITCODE" }
Write-Host "OK: docker build succeeded"
