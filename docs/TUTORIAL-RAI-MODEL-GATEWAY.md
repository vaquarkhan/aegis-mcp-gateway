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
# Tutorial: put Aegis behind a model gateway

## TL;DR

A model gateway decides which model an agent may call, with which key and on which budget. It does
not decide what a tool call may do. In this tutorial I register Aegis as one MCP server in
a LiteLLM proxy like the one the LLMAO project runs, so a tool call that goes through the proxy is
decided by Aegis. You run three small processes on your own machine and watch one call be allowed,
one denied, and one held until a person approves it.

## Run it and skip the story

These are only the commands, in order, for Windows PowerShell. Each one is explained, with the
answer I got, in [Step by step](#step-by-step). Every other section of the page is optional reading.

1. Set three paths. These are the only lines you change.

   <!-- run: quick -->
   ```powershell
   $repo = "C:\src\aegis-mcp-gateway"       # the repository root
   $venv = "C:\src\litellm-venv"            # the Python environment with litellm[proxy]==1.105.0
   $run  = "$env:TEMP\aegis-rai-tutorial"   # a scratch folder; the conformance test step deletes it and creates it again
   ```

2. Build Aegis and install LiteLLM, once.

   <!-- run: quick -->
   ```powershell
   Set-Location $repo
   mvn -B clean install
   python -m venv $venv
   & "$venv\Scripts\pip.exe" install "litellm[proxy]==1.105.0"
   ```

3. Check the tools and the ports, then run the conformance test. If you only want to know that the
   setup works, you are done when it prints `21 checks, 0 failed, LiteLLM 1.105.0`.

   <!-- run: quick -->
   ```powershell
   $ProgressPreference = "SilentlyContinue"   # no progress bars from Invoke-WebRequest
   $jar = "$repo\aegis-gateway\target\aegis-gateway-2.0.0-SNAPSHOT-all.jar"
   $py = "$venv\Scripts\python.exe"
   $litellm = "$venv\Scripts\litellm.exe"
   $env:PYTHONUTF8 = "1"                      # LiteLLM 1.105.0 prints a banner that some Windows consoles cannot encode
   Test-Path $jar, $py, $litellm
   "listeners on 4000, 18079, 18081: " + @(Get-NetTCPConnection -State Listen -LocalPort 4000, 18079, 18081 -ErrorAction SilentlyContinue).Count
   Remove-Item -Recurse -Force $run -ErrorAction SilentlyContinue
   New-Item -ItemType Directory -Force $run | Out-Null
   & $py "$repo\adopters\integrations\litellm\conformance.py" --aegis-jar $jar --litellm $litellm --run-dir "$run\conformance"
   ```

4. Make demo tokens and load the helper functions.

   <!-- run: quick -->
   ```powershell
   function New-DemoSecret { $b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | ForEach-Object { $_.ToString("x2") }) }
   $env:LITELLM_MASTER_KEY   = "sk-" + (New-DemoSecret)   # the key a client presents to LiteLLM
   $env:AEGIS_MCP_TOKEN      = New-DemoSecret             # the one token LiteLLM presents to Aegis
   $env:AEGIS_APPROVER_TOKEN = New-DemoSecret             # fiona's own token for the Aegis admin API
   $env:AEGIS_APPROVAL_KEY   = New-DemoSecret             # the key Aegis signs approval tokens with
   $env:LITELLM_LOCAL_MODEL_COST_MAP = "True"             # LiteLLM reads its bundled price list and does not fetch one
   function Wait-Http([string]$Url, $Process) {
     for ($i = 0; $i -lt 180 -and -not $Process.HasExited; $i++) {
       try { if ((Invoke-WebRequest -UseBasicParsing $Url -TimeoutSec 3).StatusCode -eq 200) { return "ready: $Url" } } catch { }
       Start-Sleep -Seconds 1
     }
     "NOT ready: $Url (read the logs in the scratch folder)"
   }
   function Send-Mcp([string]$Body, [hashtable]$Caller = @{}) {
     $headers = @{ Authorization = "Bearer $env:LITELLM_MASTER_KEY"; Accept = "application/json, text/event-stream"; "x-mcp-servers" = "aegis" } + $Caller
     $resp = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "http://127.0.0.1:4000/mcp" -ContentType "application/json" -Headers $headers -Body $Body
     ($resp.Content -split "`n" | Where-Object { $_ -like "data:*" } | Select-Object -Last 1).Substring(5) | ConvertFrom-Json
   }
   function Show-Call($Answer) {
     "isError : " + $Answer.result.isError
     "text    : " + $Answer.result.content[0].text
     $Answer.result._meta."io.github.vaquarkhan.aegis/decision" | Format-List
   }
   $alice = @{ "x-aegis-user" = "alice"; "x-aegis-groups" = "project:demo" }    # a member of the demo project
   $rita  = @{ "x-aegis-user" = "rita";  "x-aegis-groups" = "demo-readers" }    # may read, may not write
   $oscar = @{ "x-aegis-user" = "oscar"; "x-aegis-groups" = "project:other" }   # a member of another project
   ```

5. Start the job service, Aegis and the LiteLLM proxy. Done when both waits print `ready:`.

   <!-- run: quick -->
   ```powershell
   Copy-Item "$repo\adopters\tutorials\rai-model-gateway\aegis-tutorial.yaml" $run
   $svc = Start-Process $py -ArgumentList "`"$repo\adopters\tutorials\rai-model-gateway\job_service.py`"" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\job-service.log" -RedirectStandardError "$run\job-service.err.log"
   $gw = Start-Process java -ArgumentList "-jar `"$jar`" --config `"$run\aegis-tutorial.yaml`"" -WorkingDirectory $run -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\aegis.log" -RedirectStandardError "$run\aegis.err.log"
   Wait-Http "http://127.0.0.1:18079/healthz" $gw
   $llm = Start-Process $litellm -ArgumentList "--config `"$repo\adopters\integrations\litellm\litellm-config.yaml`" --host 127.0.0.1 --port 4000" -WorkingDirectory $run -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\litellm.log" -RedirectStandardError "$run\litellm.err.log"
   Wait-Http "http://127.0.0.1:4000/health/liveliness" $llm
   "process ids: job service $($svc.Id), Aegis $($gw.Id), LiteLLM $($llm.Id)"
   ```

6. Send four requests through the proxy: a tool list, a read that is allowed, a read that is denied
   with `POLICY_DENIED`, and a write that is held with `APPROVAL_REQUIRED`.

   <!-- run: quick -->
   ```powershell
   $r = Send-Mcp '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' $alice
   $r.result.tools | Select-Object name, @{ n = "class"; e = { $_._meta."io.github.vaquarkhan.aegis/toolClass" } }, description | Format-Table -AutoSize
   $r = Send-Mcp '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}' $alice
   Show-Call $r
   $r = Send-Mcp '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}' $oscar
   Show-Call $r
   $env:RID = [guid]::NewGuid().ToString()
   $r = Send-Mcp '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' ($alice + @{ "x-request-id" = $env:RID })
   Show-Call $r
   ```

7. Approve as fiona, then repeat the same call. Done when the repeated call prints
   `outcome       : ALLOWED` and the job service log holds one `POST /jobs/job-1/stop`.

   <!-- run: quick -->
   ```powershell
   $q = Invoke-RestMethod "http://127.0.0.1:18079/aegis/v1/approvals/source/demo" -Headers @{ Authorization = "Bearer $env:AEGIS_APPROVER_TOKEN" }
   $env:APR = $q.pending[0].id
   $d = Invoke-RestMethod -Method Post "http://127.0.0.1:18079/aegis/v1/approvals/$env:APR/approve" -Headers @{ Authorization = "Bearer $env:AEGIS_APPROVER_TOKEN" }
   $r = Send-Mcp '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' ($alice + @{ "x-request-id" = $env:RID })
   Show-Call $r
   Get-Content "$run\job-service.log"
   ```

8. Check the journal and collect the evidence. Done when the first command prints a line that
   starts with `OK records=` and the second a line that starts with `OK records=` and ends with
   `verified=chain`.

   <!-- run: quick -->
   ```powershell
   java -jar $jar --verify-audit "$run\audit.jsonl"
   java -jar $jar --evidence $env:RID --audit "$run\audit.jsonl" --out "$run\evidence.json"
   ```

9. Stop the three processes. Done when it prints `listeners left on 4000, 18079, 18081: 0`.

   <!-- run: quick -->
   ```powershell
   taskkill /PID $llm.Id /T /F | Select-Object -Last 1
   taskkill /PID $gw.Id /T /F | Select-Object -Last 1
   taskkill /PID $svc.Id /T /F | Select-Object -Last 1
   Start-Sleep -Seconds 2
   "listeners left on 4000, 18079, 18081: " + @(Get-NetTCPConnection -State Listen -LocalPort 4000, 18079, 18081 -ErrorAction SilentlyContinue).Count
   ```

Ids, tokens and timestamps are new on every run, and the order of the fields inside a JSON answer
changed between my runs. Match the outcome (the status, the deny code, `OK`), not the ids and not
the order.

## Five takeaways

1. The model gateway and Aegis answer different questions. Models, keys and budgets stay in the
   proxy. The action is decided in Aegis.
2. The registration is one `mcp_servers` entry in the proxy's configuration. Nothing in the proxy is
   replaced.
3. A decision is data, not prose. A tool result carries `isError`, a deny code from a fixed list and
   a decision block that the gateway wrote. A model's summary of the call is none of those.
4. A write waits for a person who is not the requester and who uses their own credential. After the
   approval the client repeats the same call and needs no token.
5. One request id joins the caller's side to the Aegis audit journal, and the journal can be checked
   offline with one command.

**What I ran for this page.** Every command on this page, on 2026-12-11 (local time; the timestamps
in the output are UTC), on one Windows machine, with every listener on `127.0.0.1`: Aegis
2.0.0-SNAPSHOT (the gateway jar built from my working tree), `litellm[proxy]` 1.105.0 on Python
3.13.2, Java 21 (Amazon Corretto 21.0.12), Windows PowerShell 5.1, and curl 8.17.0 in Git Bash for
the curl forms. The proxy is a plain LiteLLM proxy started from one configuration file, with no
database. I ran the whole page twice from a clean state, once with the PowerShell forms and once
with the curl forms each time, and the second run gave the same outcomes as the first. One block is
the exception: I did not run the Maven build and the `pip install` for this page, because the jar
and the Python environment already existed on my machine.
On 2026-12-12 I ran every command again from a clean state, once with each form, on a gateway jar
rebuilt from my working tree after security fixes and additions to the admin API. Every outcome was
the same. Two answers hold more than before, and the page prints those from the second day: the
approval queue in its curl form, together with the three curl answers that share its ids, and in
step 5 the first journal check and the evidence command. The timings on this page are from the
first day.
For other LiteLLM versions, see the
[compatibility matrix](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/COMPATIBILITY.md).

**What I did not run.** A model, Apache Knox, LLMAO's portal, a real ASF-issued token,
database-backed LiteLLM keys, an IDE, PowerShell 7, Linux or macOS, and any measurement of load or
latency. The people on this page (alice, rita, oscar and fiona) are test names, and I made their
calls myself. In the printed output I replaced the path of my scratch folder with `<run>`. Nothing
else in the output is edited.

I am the author of Aegis, and I wrote this page in the first person. Aegis is not an Apache project.
Nothing on this page is a statement by, or an endorsement from, the Apache Software Foundation, the
LLMAO project or LiteLLM.

## Contents

- [A story to start with (a composite)](#a-story-to-start-with-a-composite)
- [The problem](#the-problem)
- [What you need](#what-you-need)
- [How each piece is built and started](#how-each-piece-is-built-and-started)
- [What data and files are in play](#what-data-and-files-are-in-play)
- [Step by step](#step-by-step)
- [Using it from an agent or IDE](#using-it-from-an-agent-or-ide)
- [Add a model](#add-a-model)
- [Where this goes in production](#where-this-goes-in-production)
- [Conclusion](#conclusion)

## A story to start with (a composite)

This story is a composite. I wrote it to show the shape of a question. No real team and no real
event is behind it.

A platform team runs a proxy in front of its models. Every project has a key, a budget and a list of
models it may call. The agents in the build tooling use the proxy every day. One of them reads the
state of the project's jobs and writes a short note when a job is stuck.

In a planning meeting a project lead asks a plain question. "The agent already tells us which job is
stuck. Could it also stop that job?"

The engineer who runs the proxy thinks about what would be checked if she said yes today. The key is
valid. The project may use the model. The budget is not spent. The key may reach the tool server.
Every one of those checks is about the caller and the model. None of them is about the job.

She writes four questions on the board. Which job? Asked by whom? Who else has to agree? Where is it
written down afterwards? The meeting ends with "not yet".

The rest of this page is the work that turns "not yet" into "yes, under these rules".

## The problem

A model gateway sits between agents and model providers. It keeps the provider credentials, so the
agents do not hold them. It gives each project a key and decides which models that key may call and
how much it may spend. It can also register MCP servers, so an agent finds its tools in the same
place as its models. Those are the right decisions for that place, and this tutorial leaves all of
them where they are.

A tool call is a different kind of request. "Stop job-1" changes a system. The questions it raises
are about the action: which job, for which person, whether that person may change it, whether
someone else has to agree first, and where the proof is kept. In the setup of the story nobody
decides those yet. Aegis is built to decide them, for every call, before a backend is touched. So
the two fit together: the proxy keeps models, keys and budgets, and Aegis stands behind it as one
MCP server and decides the action. LiteLLM has tool controls of its own that I do not use on this
page; the longer story has
[a fair note on them](responsible-ai/responcible-ai-with-aegis.md#a-fair-note-on-litellms-own-tool-controls).

### Two hosts, three request flows

Aegis has two hosts: its own host, and an extension for Apache Knox. A call reaches the Aegis engine
in one of three request flows. In flow 1 an MCP client connects to the own host. In flow 2 the
client comes through an Apache Knox topology. In flow 3 a model gateway stands in front of the own
host. The model gateway is a caller, not a third host. This tutorial is flow 3.

![Three request flows into Aegis: own host, Apache Knox, and a model gateway in front of the own host](assets/aegis-three-flows.svg)

([PNG version](assets/aegis-three-flows.png))

### What you build

![What this tutorial builds: you as the MCP client, a LiteLLM proxy, the Aegis own host and a job service on one machine, with an approver and the audit journal beside the request path](assets/tutorial-rai-model-gateway.svg)

([PNG version](assets/tutorial-rai-model-gateway.png))

You play the MCP client of an agent. Your requests go to the proxy. The proxy forwards them to
Aegis with one bearer token and copies up to four of your headers. Aegis decides, and only a call it allows
reaches the job service. The approver does not go through the proxy: she calls the Aegis admin API
with her own token.

If MCP is new to you: MCP, the Model Context Protocol, is how an agent finds and calls tools. Two
requests are all you need here. `tools/list` asks a server which tools it offers. `tools/call` runs
one tool with arguments. Both are JSON documents sent with an HTTP `POST`.

## What you need

- **Java 17 or newer** to run the gateway jar. Check with `java -version`. I used Java 21.
- **Maven 3.9 or newer**, for the build only.
- **Python 3.11 or newer** with `litellm[proxy]==1.105.0`. The job service needs only the Python
  standard library, so the same Python runs it.
- **Windows PowerShell 5.1** for the commands as written. The requests are also shown as curl for a
  bash shell.
- **Three free ports** on `127.0.0.1`: 4000, 18079 and 18081.
- No cloud account and no model provider key. Nothing on this page calls a model, and every request
  goes to `127.0.0.1`.

Set the three paths first. These are the only lines you change.

<!-- run: paths -->
```powershell
$repo = "C:\src\aegis-mcp-gateway"       # the repository root
$venv = "C:\src\litellm-venv"            # the Python environment with litellm[proxy]==1.105.0
$run  = "$env:TEMP\aegis-rai-tutorial"   # a scratch folder; the conformance test step deletes it and creates it again
```

Then build Aegis and install LiteLLM. The build command is the one in the repository README, under
[Build and verify](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/README.md#build-and-verify).
It writes the gateway jar to `aegis-gateway\target\aegis-gateway-2.0.0-SNAPSHOT-all.jar`. I did not
run these four lines for this page, because my machine already had the jar and the Python
environment.

<!-- run: skip -->
```powershell
Set-Location $repo
mvn -B clean install
python -m venv $venv
& "$venv\Scripts\pip.exe" install "litellm[proxy]==1.105.0"
```

Last, name the three programs, and check that they exist and that the three ports are free.

```powershell
$ProgressPreference = "SilentlyContinue"   # no progress bars from Invoke-WebRequest
$jar = "$repo\aegis-gateway\target\aegis-gateway-2.0.0-SNAPSHOT-all.jar"
$py = "$venv\Scripts\python.exe"
$litellm = "$venv\Scripts\litellm.exe"
$env:PYTHONUTF8 = "1"                      # LiteLLM 1.105.0 prints a banner that some Windows consoles cannot encode
Test-Path $jar, $py, $litellm
& $py -c "import importlib.metadata as m; print('litellm', m.version('litellm'))"
"listeners on 4000, 18079, 18081: " + @(Get-NetTCPConnection -State Listen -LocalPort 4000, 18079, 18081 -ErrorAction SilentlyContinue).Count
```

```text
True
True
True
litellm 1.105.0
listeners on 4000, 18079, 18081: 0
```

Three times `True`, the pinned LiteLLM version and `0` listeners mean you can go on. If the jar is
missing, the build has not run. If a port is taken, stop the program that holds it: the
configuration files use fixed ports.

## How each piece is built and started

| Piece | What it is | Built by | Started by | Listens on |
| --- | --- | --- | --- | --- |
| Job service | A stand-in for a backend. It holds two jobs in memory and prints every request it receives | Nothing to build | `python job_service.py` | `127.0.0.1:18081` |
| Aegis | The Aegis own host. It decides every tool call and writes the audit journal | `mvn -B clean install` | `java -jar aegis-gateway-2.0.0-SNAPSHOT-all.jar --config aegis-tutorial.yaml` | `127.0.0.1:18079`: MCP at `/mcp`, admin API at `/aegis/v1`, health at `/healthz` |
| LiteLLM proxy | The model gateway. It has Aegis registered as one MCP server | `pip install "litellm[proxy]==1.105.0"` | `litellm --config litellm-config.yaml --host 127.0.0.1 --port 4000` | `127.0.0.1:4000`: MCP at `/mcp`, liveness at `/health/liveliness` |

The proxy knows Aegis through one entry in
[`litellm-config.yaml`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/litellm-config.yaml),
which I use unchanged:

```yaml
mcp_servers:
  aegis:
    url: "http://127.0.0.1:18079/mcp"
    transport: "http"
    auth_type: "bearer_token"
    authentication_token: os.environ/AEGIS_MCP_TOKEN
    extra_headers: ["x-aegis-user", "x-aegis-groups", "x-request-id", "traceparent"]
```

Aegis knows the proxy through three parts of its own configuration: the proxy's token, the headers
the proxy may use to say who a call is for, and the header that carries the request id.

```yaml
server:
  correlationHeader: X-Request-Id
host:
  listen: {host: 127.0.0.1, port: 18079}
  identity:
    type: static
    static:
      tokens:
        - {tokenEnv: AEGIS_MCP_TOKEN, actor: litellm, groups: []}
        - {tokenEnv: AEGIS_APPROVER_TOKEN, actor: fiona, groups: ["pmc:demo"]}
    assertion:
      trustedActors: [litellm]
      userHeader: X-Aegis-User
      groupsHeader: X-Aegis-Groups
      allowedGroups: ["project:*", "demo-readers"]
      required: false
```

Step 1 uses the recipe's own Aegis file,
[`aegis-litellm.yaml`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/aegis-litellm.yaml),
unchanged. From step 2 on I use
[`aegis-tutorial.yaml`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/tutorials/rai-model-gateway/aegis-tutorial.yaml),
which is the same file with one key added. [Step 4](#step-4-a-person-approves) explains that key.

## What data and files are in play

| What | Where | Used for |
| --- | --- | --- |
| `adopters/integrations/litellm/litellm-config.yaml` | Repository, unchanged | The LiteLLM side in every step |
| `adopters/integrations/litellm/aegis-litellm.yaml` | Repository, unchanged | The Aegis side in step 1 |
| `adopters/integrations/litellm/conformance.py` | Repository, unchanged | The test in step 1. It starts and stops its own three processes |
| `adopters/tutorials/rai-model-gateway/aegis-tutorial.yaml` | Repository, new with this tutorial | The Aegis side from step 2 on. Copied to `$run` before Aegis starts |
| `adopters/tutorials/rai-model-gateway/job_service.py` | Repository, new with this tutorial | The job service from step 2 on |
| `aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar` | Build output | The gateway, and the offline `--verify-audit` and `--evidence` commands |
| Port 4000 | `127.0.0.1` | LiteLLM proxy |
| Port 18079 | `127.0.0.1` | Aegis: MCP endpoint and admin API |
| Port 18081 | `127.0.0.1` | Job service |
| `LITELLM_MASTER_KEY` | Environment variable, made in your terminal in step 2 | LiteLLM's admin key (`master_key`). With no database it is the only key the proxy accepts |
| `AEGIS_MCP_TOKEN` | Environment variable, made in step 2 | The one token the proxy presents to Aegis. Aegis knows it as the caller `litellm`, with no groups |
| `AEGIS_APPROVER_TOKEN` | Environment variable, made in step 2 | The approver's own token. Aegis knows it as `fiona` in the group `pmc:demo` |
| `AEGIS_APPROVAL_KEY` | Environment variable, made in step 2 | The key Aegis signs approval tokens with |
| Test tokens of step 1 | Fixed local test values inside `conformance.py` | Only the processes that the test starts and stops |
| Audit journal | `$run\audit.jsonl` (step 1 writes its own to `$run\conformance\audit.jsonl`) | Every decision, hash chained |
| Pending approvals, used tokens, rate windows | Memory of the Aegis process (`state` is `memory` by default) | Gone when Aegis stops |
| The two jobs, `job-1` and `job-2` | Memory of the job service | Gone when the job service stops |
| LiteLLM state | None. The proxy runs without a database | |
| Logs | `$run\job-service.log`, `$run\aegis.err.log`, `$run\litellm.err.log` | What each process printed |
| Evidence bundle | `$run\evidence.json` | Written in step 5 |

No token is written to a file. The demo tokens exist in the environment of your terminal and of the
three processes it starts. The data is two invented jobs. There is no personal data.

## Step by step

### Step 1: run the conformance test

The recipe folder has a test that does the whole thing by itself. It starts a job service, Aegis and
the LiteLLM proxy on the three ports, sends requests through the proxy, reads the Aegis journal,
stops everything and prints one line per check. Run it first. If it passes, your Java, your jar and
your LiteLLM work together, and everything after this step is about understanding why.

```powershell
Remove-Item -Recurse -Force $run -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $run | Out-Null
& $py "$repo\adopters\integrations\litellm\conformance.py" --aegis-jar $jar --litellm $litellm --run-dir "$run\conformance"
"exit code: $LASTEXITCODE"
```

```text
LiteLLM version under test: 1.105.0 (this test is pinned to 1.105.0)
PASS  tools/list for a project member returns the read and the write tool
PASS  tools/list for a reader returns the read tool only
PASS  tools/list without an asserted user never shows the write tool
PASS  a governed READ call is admitted and returns the backend result
PASS  the admitted call reached the backend once
PASS  a user outside the project is denied with POLICY_DENIED
PASS  a call without an asserted user is denied with POLICY_DENIED
PASS  a reader calling the write tool is denied with READONLY_CALLER
PASS  a project member calling the write tool is denied with APPROVAL_REQUIRED
PASS  no denied call reached the backend
PASS  the committee's queue shows the request with the tool, the job and who asked
PASS  the requester cannot approve their own request
PASS  the committee member approves; the answer carries no token
PASS  the requester can collect the approval token
PASS  the same call with the approval token is admitted through LiteLLM
PASS  the backend saw the approved call, without the token argument
PASS  the token is single use
PASS  the X-Request-Id sent to LiteLLM is on the Aegis audit records of that call
PASS  the traceparent sent to LiteLLM decides the Aegis trace id
PASS  calls through one LiteLLM credential are recorded per user
PASS  the approval decision and the refused self-approval are journaled

Run directory (configs, logs, audit journal): <run>\conformance
21 checks, 0 failed, LiteLLM 1.105.0
exit code: 0
```

How to read it:

- The last line is the result. `21 checks, 0 failed` and exit code 0 is a pass. The test took 35 to
  47 seconds in my four runs.
- The checks are in the order of the story this page tells: what each user is offered, a read that
  is allowed, calls that are denied with a code, a write that is held, the approval, and the journal.
- The test is tied to LiteLLM 1.105.0. With another version it refuses to report a pass unless you
  add `--allow-other-version`, and then its last line says so.
- Give the jar and the launcher as full paths, as above. The test starts Aegis inside its run
  folder. When I passed a relative jar path, Java did not find the jar and the test stopped with
  `SETUP PROBLEM`.

### Step 2: start the three processes and send requests

Now the same thing by hand, one piece at a time. What I say about the proxy on this page is what I
observed with LiteLLM 1.105.0, the only version I ran.

#### Tokens

Four secrets are needed. I make them in the terminal, so no secret is in a file. They are random
demo values and they are gone when you close the terminal.

```powershell
function New-DemoSecret { $b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | ForEach-Object { $_.ToString("x2") }) }
$env:LITELLM_MASTER_KEY   = "sk-" + (New-DemoSecret)   # the key a client presents to LiteLLM
$env:AEGIS_MCP_TOKEN      = New-DemoSecret             # the one token LiteLLM presents to Aegis
$env:AEGIS_APPROVER_TOKEN = New-DemoSecret             # fiona's own token for the Aegis admin API
$env:AEGIS_APPROVAL_KEY   = New-DemoSecret             # the key Aegis signs approval tokens with
$env:LITELLM_LOCAL_MODEL_COST_MAP = "True"             # LiteLLM reads its bundled price list and does not fetch one
"token lengths: " + ((@($env:LITELLM_MASTER_KEY, $env:AEGIS_MCP_TOKEN, $env:AEGIS_APPROVER_TOKEN, $env:AEGIS_APPROVAL_KEY) | ForEach-Object { $_.Length }) -join ", ")
```

```text
token lengths: 67, 64, 64, 64
```

The first is LiteLLM's admin key (`master_key`). The proxy reads it from the environment because
`litellm-config.yaml` says `master_key: os.environ/LITELLM_MASTER_KEY`. The other three are named in
the Aegis configuration with `tokenEnv` and `keyEnv`.

The last variable is about the network. The LiteLLM source documents `LITELLM_LOCAL_MODEL_COST_MAP`
as the switch that stops the proxy from fetching its price list. I set it to keep that request off
the network. One other request is known: in a fresh Python environment the proxy asks
`openaipublic.blob.core.windows.net` for a tokenizer file the first time it starts. Aegis itself
makes only the backend call the tutorial shows.

#### Helper functions

Three small functions keep the requests short. `Wait-Http` waits until a process answers.
`Send-Mcp` sends one MCP request to the proxy and returns the answer as an object. `Show-Call`
prints the three parts of a tool result that matter here. The last three lines are the three people
of this page, as the headers the proxy forwards to Aegis.

```powershell
function Wait-Http([string]$Url, $Process) {
  for ($i = 0; $i -lt 180 -and -not $Process.HasExited; $i++) {
    try { if ((Invoke-WebRequest -UseBasicParsing $Url -TimeoutSec 3).StatusCode -eq 200) { return "ready: $Url" } } catch { }
    Start-Sleep -Seconds 1
  }
  "NOT ready: $Url (read the logs in the scratch folder)"
}
function Send-Mcp([string]$Body, [hashtable]$Caller = @{}) {
  $headers = @{ Authorization = "Bearer $env:LITELLM_MASTER_KEY"; Accept = "application/json, text/event-stream"; "x-mcp-servers" = "aegis" } + $Caller
  $resp = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "http://127.0.0.1:4000/mcp" -ContentType "application/json" -Headers $headers -Body $Body
  ($resp.Content -split "`n" | Where-Object { $_ -like "data:*" } | Select-Object -Last 1).Substring(5) | ConvertFrom-Json
}
function Show-Call($Answer) {
  "isError : " + $Answer.result.isError
  "text    : " + $Answer.result.content[0].text
  $Answer.result._meta."io.github.vaquarkhan.aegis/decision" | Format-List
}
$alice = @{ "x-aegis-user" = "alice"; "x-aegis-groups" = "project:demo" }    # a member of the demo project
$rita  = @{ "x-aegis-user" = "rita";  "x-aegis-groups" = "demo-readers" }    # may read, may not write
$oscar = @{ "x-aegis-user" = "oscar"; "x-aegis-groups" = "project:other" }   # a member of another project
```

So every MCP request on this page is one HTTP `POST` to `http://127.0.0.1:4000/mcp` with these
headers:

| Header | Value | Read by |
| --- | --- | --- |
| `Authorization` | `Bearer` and LiteLLM's admin key (`master_key`) | The proxy |
| `Content-Type` | `application/json` | The proxy |
| `Accept` | `application/json, text/event-stream` | The proxy. It answers as an event stream: one `event:` line and one `data:` line with the JSON |
| `x-mcp-servers` | `aegis` | The proxy. It names the server record to use |
| `x-aegis-user`, `x-aegis-groups` | The user the call is for, and that user's groups | Aegis. The proxy copies them |
| `x-request-id` | A request id, on some calls | Aegis. The proxy copies it |

The curl forms spell all of that out. They expect `LITELLM_MASTER_KEY`, `AEGIS_MCP_TOKEN` and
`AEGIS_APPROVER_TOKEN` in the environment of the bash shell. I ran them from Git Bash started
from the PowerShell terminal, which hands its environment on.

Run one form of each request, not both. Both forms change the same state. I ran each form in its
own clean run, so the ids in the PowerShell output and in the curl output differ.

#### Start the job service and Aegis

The journal path in the Aegis configuration is relative. I copy the configuration to the scratch
folder and start Aegis there, so the journal is written to the scratch folder and the repository
stays clean.

```powershell
Copy-Item "$repo\adopters\tutorials\rai-model-gateway\aegis-tutorial.yaml" $run
$svc = Start-Process $py -ArgumentList "`"$repo\adopters\tutorials\rai-model-gateway\job_service.py`"" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\job-service.log" -RedirectStandardError "$run\job-service.err.log"
$gw = Start-Process java -ArgumentList "-jar `"$jar`" --config `"$run\aegis-tutorial.yaml`"" -WorkingDirectory $run -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\aegis.log" -RedirectStandardError "$run\aegis.err.log"
Wait-Http "http://127.0.0.1:18079/healthz" $gw
Get-Content "$run\job-service.log"
```

```text
ready: http://127.0.0.1:18079/healthz
job service listening on http://127.0.0.1:18081
```

#### Start the LiteLLM proxy

Aegis is started first, because the proxy asks its MCP servers for their tools when it starts.

```powershell
$llm = Start-Process $litellm -ArgumentList "--config `"$repo\adopters\integrations\litellm\litellm-config.yaml`" --host 127.0.0.1 --port 4000" -WorkingDirectory $run -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run\litellm.log" -RedirectStandardError "$run\litellm.err.log"
Wait-Http "http://127.0.0.1:4000/health/liveliness" $llm
"process ids: job service $($svc.Id), Aegis $($gw.Id), LiteLLM $($llm.Id)"
Get-NetTCPConnection -State Listen -LocalPort 4000, 18079, 18081 | Sort-Object LocalPort | Select-Object LocalAddress, LocalPort | Format-Table -AutoSize
```

```text
ready: http://127.0.0.1:4000/health/liveliness
process ids: job service 35488, Aegis 48196, LiteLLM 43264

LocalAddress LocalPort
------------ ---------
127.0.0.1         4000
127.0.0.1        18079
127.0.0.1        18081
```

The proxy needed 27 to 54 seconds to answer in my four runs. All three listeners are on
`127.0.0.1`. Keep the three process ids: they are what you stop at the end. The three processes run
hidden; what they print goes to the log files in the scratch folder.

#### Request 1: which tools am I offered?

alice asks the proxy for the tool list.

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' $alice
$r.result.tools | Select-Object name, @{ n = "class"; e = { $_._meta."io.github.vaquarkhan.aegis/toolClass" } }, description | Format-Table -AutoSize
```

```text
name                 class  description
----                 -----  -----------
aegis-demo_list_jobs READ   List the jobs of the demo project.
aegis-demo_stop_job  MUTATE Stop one job of the demo project.
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: alice" -H "x-aegis-groups: project:demo" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":1,"result":{"_meta":{"litellm.ai/server_outcomes":{"aegis":{"status":"ok","tool_count":2}}},"tools":[{"_meta":{"io.github.vaquarkhan.aegis/toolClass":"READ","io.github.vaquarkhan.aegis/source":"demo","io.github.vaquarkhan.aegis/executionKind":"UNKNOWN","io.github.vaquarkhan.aegis/outputMode":"PASS_THROUGH"},"annotations":{"destructiveHint":false,"readOnlyHint":true},"description":"List the jobs of the demo project.","inputSchema":{"properties":{},"type":"object","additionalProperties":false},"name":"aegis-demo_list_jobs"},{"_meta":{"io.github.vaquarkhan.aegis/toolClass":"MUTATE","io.github.vaquarkhan.aegis/source":"demo","io.github.vaquarkhan.aegis/executionKind":"UNKNOWN","io.github.vaquarkhan.aegis/outputMode":"PASS_THROUGH"},"annotations":{"destructiveHint":false,"readOnlyHint":false},"description":"Stop one job of the demo project.","inputSchema":{"properties":{"jobId":{"type":"string","minLength":1,"maxLength":64},"approvalToken":{"description":"Aegis approval token for this exact call (single use).","type":"string"}},"required":["jobId"],"type":"object","additionalProperties":false},"name":"aegis-demo_stop_job"}]}}
```

The proxy shows a tool of the server `aegis` under the name `aegis-<tool>`. The tools are the two
in the Aegis configuration: one that reads and one that writes. How to tell this is the gateway
speaking: each tool carries `io.github.vaquarkhan.aegis/toolClass` in its `_meta`. Aegis set it from
its configuration, and it is the class Aegis will enforce, whatever a model later says the tool
does.

#### Request 2: a read that is allowed

alice lists the jobs.

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}' $alice
Show-Call $r
```

```text
isError : False
text    : {"jobs":[{"id":"job-1","state":"RUNNING"},{"id":"job-2","state":"RUNNING"}]}

outcome       : ALLOWED
requestId     : req_610c058dcf75d5de498d7e6c
traceId       : 27c48de013589e6ccec29f46b8f450e8
outputMode    : PASS_THROUGH
executionKind : UNKNOWN
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: alice" -H "x-aegis-groups: project:demo" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":2,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"ALLOWED","requestId":"req_07ee2ced73e811c6564d2ca2","outputMode":"PASS_THROUGH","executionKind":"UNKNOWN","traceId":"afc79255596924d92b38873074b36802"}},"content":[{"text":"{\"jobs\":[{\"id\":\"job-1\",\"state\":\"RUNNING\"},{\"id\":\"job-2\",\"state\":\"RUNNING\"}]}","type":"text"}],"isError":false,"structuredContent":{"jobs":[{"id":"job-1","state":"RUNNING"},{"id":"job-2","state":"RUNNING"}]}}}
```

The text is what the job service answered. How to tell that Aegis allowed it, and that this is not a
sentence a model wrote: `isError` is false, and the result carries the decision block
`io.github.vaquarkhan.aegis/decision` with `outcome: ALLOWED` and a `requestId`. That `requestId` is
Aegis's own id for the call, and the journal holds a record with the same id.

#### Request 3: a read that is denied

oscar is in another project. He sends the same request, also with LiteLLM's admin key
(`master_key`).

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}' $oscar
Show-Call $r
```

```text
isError : True
text    : Aegis denied this call: POLICY_DENIED (step 3). no policy rule allows this action (default deny)

outcome   : DENIED:POLICY_DENIED:step3
requestId : req_013f6664ba53c190da28559e
code      : POLICY_DENIED
step      : 3
reason    : no policy rule allows this action (default deny)
traceId   : 4cee5f8dd44b822b91bc85c1403837da
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: oscar" -H "x-aegis-groups: project:other" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"aegis-demo_list_jobs","arguments":{}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":3,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"DENIED:POLICY_DENIED:step3","requestId":"req_281383b63c5c4ecdaba23c80","code":"POLICY_DENIED","step":3,"reason":"no policy rule allows this action (default deny)","traceId":"564ac950de0e0a79a14a0c67c03d48a7"}},"content":[{"text":"Aegis denied this call: POLICY_DENIED (step 3). no policy rule allows this action (default deny)","type":"text"}],"isError":true}}
```

The key reached the proxy and the proxy reached Aegis. Aegis said no, because no policy rule names
oscar's group. The HTTP status is still 200: the denial is a normal tool result, so the proxy passes
it on with its text. How to tell this is a decision and not a model's excuse: `isError` is true, and
the decision block carries `code: POLICY_DENIED` and `step: 3`. The code is one of a fixed list, the
[stable deny codes](DENY-CODES.md), and a program can match on it.

#### Request 4: a write that is held

alice asks to stop `job-1`. This time I also send a request id, as a model gateway would.

```powershell
$env:RID = [guid]::NewGuid().ToString()
$r = Send-Mcp '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' ($alice + @{ "x-request-id" = $env:RID })
Show-Call $r
```

```text
isError : True
text    : Aegis denied this call: APPROVAL_REQUIRED (step 4). this MUTATE call needs a per-call approval Approval request apr_7c790c2245108ac99215ef2fa36da963 is pending; repeat the same call once it is approved.

outcome           : DENIED:APPROVAL_REQUIRED:step4
requestId         : req_50dac4cec155d663ccfef4f6
code              : APPROVAL_REQUIRED
step              : 4
reason            : this MUTATE call needs a per-call approval
repeatToComplete  : True
argsDigest        : sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15
approvalRequestId : apr_7c790c2245108ac99215ef2fa36da963
traceId           : a7c830583d5642799ab4e93894b1ba16
correlationId     : a7c83058-3d56-4279-9ab4-e93894b1ba16
```

```bash
export RID=$(openssl rand -hex 16)
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: alice" -H "x-aegis-groups: project:demo" \
  -H "x-request-id: $RID" \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":4,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"DENIED:APPROVAL_REQUIRED:step4","requestId":"req_645133710bb47fa7db52febd","code":"APPROVAL_REQUIRED","step":4,"reason":"this MUTATE call needs a per-call approval","repeatToComplete":true,"approvalRequestId":"apr_a7c51cd65978d67a1c44b362749f199e","argsDigest":"sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15","traceId":"5e32e96297b2632a51113e635bdea7fb","correlationId":"5e32e96297b2632a51113e635bdea7fb"}},"content":[{"text":"Aegis denied this call: APPROVAL_REQUIRED (step 4). this MUTATE call needs a per-call approval Approval request apr_a7c51cd65978d67a1c44b362749f199e is pending; repeat the same call once it is approved.","type":"text"}],"isError":true}}
```

alice may ask for a write, and a write needs a second person. So the call is not refused for good:
it is held. How to tell: the code is `APPROVAL_REQUIRED` at step 4, and the decision block carries
an `approvalRequestId` and `repeatToComplete: true`. Nothing has reached the job service. Its log
still holds one request, the read of request 2:

```powershell
Get-Content "$run\job-service.log"
```

```text
job service listening on http://127.0.0.1:18081
backend received: GET /jobs
```

### Step 3: who is calling

Every request so far used LiteLLM's admin key (`master_key`), and the proxy used one token toward
Aegis. Aegis still told alice and oscar apart, because the proxy copied `x-aegis-user` and `x-aegis-groups`, and the
Aegis configuration lets the caller `litellm` state who a call is for (`host.identity.assertion`).

A third person shows it again. rita is a reader. She is offered one tool, not two:

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{}}' $rita
$r.result.tools | Select-Object name, @{ n = "class"; e = { $_._meta."io.github.vaquarkhan.aegis/toolClass" } }, description | Format-Table -AutoSize
```

```text
name                 class description
----                 ----- -----------
aegis-demo_list_jobs READ  List the jobs of the demo project.
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: rita" -H "x-aegis-groups: demo-readers" \
  -d '{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":5,"result":{"_meta":{"litellm.ai/server_outcomes":{"aegis":{"status":"ok","tool_count":1}}},"tools":[{"_meta":{"io.github.vaquarkhan.aegis/toolClass":"READ","io.github.vaquarkhan.aegis/source":"demo","io.github.vaquarkhan.aegis/executionKind":"UNKNOWN","io.github.vaquarkhan.aegis/outputMode":"PASS_THROUGH"},"annotations":{"destructiveHint":false,"readOnlyHint":true},"description":"List the jobs of the demo project.","inputSchema":{"properties":{},"type":"object","additionalProperties":false},"name":"aegis-demo_list_jobs"}]}}
```

If she calls the write tool anyway, by its name, Aegis refuses with another code:

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' $rita
Show-Call $r
```

```text
isError : True
text    : Aegis denied this call: READONLY_CALLER (step 1). caller is not in a group allowed to call MUTATE tools

outcome   : DENIED:READONLY_CALLER:step1
requestId : req_675bdc712a60ee62a28378fa
code      : READONLY_CALLER
step      : 1
reason    : caller is not in a group allowed to call MUTATE tools
traceId   : e0717892b492625a4650840bb118bed7
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: rita" -H "x-aegis-groups: demo-readers" \
  -d '{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":6,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"DENIED:READONLY_CALLER:step1","requestId":"req_ce44dc9805ad65657e652221","code":"READONLY_CALLER","step":1,"reason":"caller is not in a group allowed to call MUTATE tools","traceId":"755c46b061449a004a2bd8e886cd0eda"}},"content":[{"text":"Aegis denied this call: READONLY_CALLER (step 1). caller is not in a group allowed to call MUTATE tools","type":"text"}],"isError":true}}
```

Now read the Aegis audit journal. It is a text file with one JSON record per line.

```powershell
Get-Content "$run\audit.jsonl" | ForEach-Object { $_ | ConvertFrom-Json } | Select-Object seq, event, actor, effectiveSubject, authMethod, tool, outcome | Format-Table -AutoSize
```

```text
seq event            actor   effectiveSubject authMethod            tool           outcome
--- -----            -----   ---------------- ----------            ----           -------
  1 ALLOW_INTENT     litellm alice            asserted:static-token demo_list_jobs ALLOWED
  2 EXECUTION_RESULT litellm alice            asserted:static-token demo_list_jobs ALLOWED
  3 DECISION         litellm oscar            asserted:static-token demo_list_jobs DENIED:POLICY_DENIED:step3
  4 DECISION         litellm alice            asserted:static-token demo_stop_job  DENIED:APPROVAL_REQUIRED:step4
  5 DECISION         litellm rita             asserted:static-token demo_stop_job  DENIED:READONLY_CALLER:step1
```

Every record has two names. `actor` is the party that proved who it is: the proxy, with its token.
`effectiveSubject` is the user the proxy said the call is for. `authMethod` says how Aegis came to
that: `asserted:static-token` means a caller with a static token asserted the user. An allowed call
has two records, the intent before the backend is called and the result after it.

An honest note on what this proves. Aegis verified the proxy. It did not verify alice. In this
recipe an asserted user is believed, not verified: whoever holds a LiteLLM key can name any user,
and any group that `allowedGroups` permits. Keep that list narrow. The stronger option is the signed
path, where the proxy signs a short token for each request and Aegis verifies it. It is described in
[Responsible AI integration, section 4](RESPONSIBLE-AI-INTEGRATION.md#4-caller-identity-from-the-agent),
and the keys are in
[Identity asserted by a trusted client](CONFIGURATION.md#identity-asserted-by-a-trusted-client).

#### The same request id on both sides

Request 4 carried `x-request-id`. The Aegis configuration names that header in
`server.correlationHeader`, so Aegis wrote the id to the journal as `correlationId`:

```powershell
"request id sent to the proxy: $env:RID"
Get-Content "$run\audit.jsonl" | ForEach-Object { $_ | ConvertFrom-Json } | Where-Object correlationId -eq $env:RID | Select-Object seq, event, effectiveSubject, tool, outcome, correlationId, approvalRequestId | Format-List
```

```text
request id sent to the proxy: a7c83058-3d56-4279-9ab4-e93894b1ba16

seq               : 4
event             : DECISION
effectiveSubject  : alice
tool              : demo_stop_job
outcome           : DENIED:APPROVAL_REQUIRED:step4
correlationId     : a7c83058-3d56-4279-9ab4-e93894b1ba16
approvalRequestId : apr_7c790c2245108ac99215ef2fa36da963
```

Two ids are easy to mix up. `correlationId` is the id the caller sent, and it is the one that joins
the caller's own log to this journal. `requestId`, the one that starts with `req_`, is the id Aegis
gives each call itself. The rules for the header are in [Correlation id](CONFIGURATION.md#correlation-id).

### Step 4: a person approves

The held call waits for a person. Three things about that person matter. She is in the approver
group of this source (`access.approverGroupsBySource` gives the source `demo` to the group
`pmc:demo`). She is not the requester. And she comes with her own credential, straight to the Aegis
admin API, not through the proxy. The routes are in the [Approvals API](APPROVALS-API.md).

`aegis-tutorial.yaml` is the recipe's `aegis-litellm.yaml` with one key added:

```yaml
approval:
  keyEnv: AEGIS_APPROVAL_KEY
  promoteOnRetry: true
```

| Key | Why it is here |
| --- | --- |
| `approval.promoteOnRetry: true` | An approval produces a token for the requester. A client behind the proxy has no route to the Aegis admin API and cannot collect it. With this key the client repeats the same call after the approval, and Aegis uses the stored token itself. See [Approval without carrying a token](CONFIGURATION.md#approval-without-carrying-a-token) |

Nothing else had to be added. The recipe file already has an approver: fiona, with her own token, in
`pmc:demo`. The write tool is of class MUTATE, so no dry run is needed. A DESTRUCTIVE tool would
also need `vrp.previewOnHold: true`, described in [Preview on hold](CONFIGURATION.md#preview-on-hold),
and I did not run that here.

#### fiona reads the queue

```powershell
$q = Invoke-RestMethod "http://127.0.0.1:18079/aegis/v1/approvals/source/demo" -Headers @{ Authorization = "Bearer $env:AEGIS_APPROVER_TOKEN" }
$env:APR = $q.pending[0].id
$q.pending | Select-Object id, status, tool, toolClass, resources, effectiveSubject, actor, correlationId, @{ n = "arguments"; e = { $_.evidence.arguments | ConvertTo-Json -Compress } } | Format-List
```

```text
id               : apr_7c790c2245108ac99215ef2fa36da963
status           : PENDING
tool             : demo_stop_job
toolClass        : MUTATE
resources        : {demo:job:job-1}
effectiveSubject : alice
actor            : litellm
correlationId    : a7c83058-3d56-4279-9ab4-e93894b1ba16
arguments        : {"jobId":"job-1"}
```

```bash
curl -s http://127.0.0.1:18079/aegis/v1/approvals/source/demo -H "Authorization: Bearer $AEGIS_APPROVER_TOKEN"
export APR=$(curl -s http://127.0.0.1:18079/aegis/v1/approvals/source/demo -H "Authorization: Bearer $AEGIS_APPROVER_TOKEN" | grep -o 'apr_[0-9a-f]*' | head -1)
echo; echo "APR=$APR"
```

```text
{"pending":[{"id":"apr_a7c51cd65978d67a1c44b362749f199e","status":"PENDING","actor":"litellm","effectiveSubject":"alice","issuer":"aegis-static","actorChain":["litellm"],"tool":"demo_stop_job","toolClass":"MUTATE","source":"demo","resources":["demo:job:job-1"],"argsDigest":"sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15","binding":"sha256:44fed4c1bb2a6a5aa241af6a0489a4ca18078054ab7e9f1ad2f0f6e5f6042aa2","correlationId":"5e32e96297b2632a51113e635bdea7fb","traceId":"5e32e96297b2632a51113e635bdea7fb","evidence":{"arguments":{"jobId":"job-1"}},"createdAt":"2026-12-12T15:52:15.737567100Z","expiresAt":"2026-12-12T16:22:15.737567100Z","grantable":{"allowed":false,"reason":"approval grants are not enabled on this gateway"}}],"serverTime":"2026-12-12T15:52:16.948459200Z"}
APR=apr_a7c51cd65978d67a1c44b362749f199e
```

fiona sees what would run, on what, with which arguments, and who asked: alice, through the client
`litellm`. The request id of request 4 is on it too. The curl form prints the whole answer, so it
also shows two fields the PowerShell form does not select. `grantable` tells an approver whether
the request could be answered with a time-boxed grant; this configuration has no `approval.grants`,
so the answer is no, with the reason. `serverTime` is the gateway's clock. Both are in the
[Approvals API](APPROVALS-API.md).

#### The requester cannot approve

The requester here is "the proxy acting for alice". The proxy has no route to the admin API. To
show what Aegis would answer, I call the admin API myself with the proxy's token and alice's
headers:

```powershell
try { Invoke-RestMethod -Method Post "http://127.0.0.1:18079/aegis/v1/approvals/$env:APR/approve" -Headers @{ Authorization = "Bearer $env:AEGIS_MCP_TOKEN"; "X-Aegis-User" = "alice"; "X-Aegis-Groups" = "project:demo" } } catch { "HTTP " + [int]$_.Exception.Response.StatusCode + " " + $_.ErrorDetails.Message }
```

```text
HTTP 403 {"error":"caller is not in an approver group"}
```

```bash
curl -s -w '\nHTTP %{http_code}\n' -X POST "http://127.0.0.1:18079/aegis/v1/approvals/$APR/approve" \
  -H "Authorization: Bearer $AEGIS_MCP_TOKEN" -H "X-Aegis-User: alice" -H "X-Aegis-Groups: project:demo"
```

```text
{"error":"caller is not in an approver group"}
HTTP 403
```

The answer is 403. Read the message with care: it names the first check that failed, which is that
alice is in no approver group. Two more checks stand behind it and were not reached. An identity
that a client only asserts can never approve, and a requester can never approve their own request.
The [Approvals API](APPROVALS-API.md) lists the checks in order. The refused attempt is written to
the journal.

#### fiona approves

```powershell
$d = Invoke-RestMethod -Method Post "http://127.0.0.1:18079/aegis/v1/approvals/$env:APR/approve" -Headers @{ Authorization = "Bearer $env:AEGIS_APPROVER_TOKEN" }
$d | Select-Object id, status, decidedBy, effectiveSubject, tool, resources, token | Format-List
```

```text
id               : apr_7c790c2245108ac99215ef2fa36da963
status           : APPROVED
decidedBy        : fiona
effectiveSubject : alice
tool             : demo_stop_job
resources        : {demo:job:job-1}
token            :
```

```bash
curl -s -w '\nHTTP %{http_code}\n' -X POST "http://127.0.0.1:18079/aegis/v1/approvals/$APR/approve" \
  -H "Authorization: Bearer $AEGIS_APPROVER_TOKEN"
```

```text
{"id":"apr_a7c51cd65978d67a1c44b362749f199e","status":"APPROVED","actor":"litellm","effectiveSubject":"alice","issuer":"aegis-static","actorChain":["litellm"],"tool":"demo_stop_job","toolClass":"MUTATE","source":"demo","resources":["demo:job:job-1"],"argsDigest":"sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15","binding":"sha256:44fed4c1bb2a6a5aa241af6a0489a4ca18078054ab7e9f1ad2f0f6e5f6042aa2","correlationId":"5e32e96297b2632a51113e635bdea7fb","traceId":"5e32e96297b2632a51113e635bdea7fb","evidence":{"arguments":{"jobId":"job-1"}},"createdAt":"2026-12-12T15:52:15.737567100Z","expiresAt":"2026-12-12T16:22:15.737567100Z","decidedBy":"fiona","decidedAt":"2026-12-12T15:52:18.078204800Z","tokenExpiresAt":"2026-12-12T16:02:18.078204800Z"}
HTTP 200
```

The status is `APPROVED` and `decidedBy` is fiona. The answer has no token: an approver never
receives it. Nothing has run yet either. An approval lets the requester repeat the call once.

#### alice repeats the same call

The same request as request 4, with the same request id.

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' ($alice + @{ "x-request-id" = $env:RID })
Show-Call $r
```

```text
isError : False
text    : {"id":"job-1","state":"STOPPED"}

outcome       : ALLOWED
requestId     : req_ec623deb58cebb5269648527
traceId       : a7c830583d5642799ab4e93894b1ba16
outputMode    : PASS_THROUGH
correlationId : a7c83058-3d56-4279-9ab4-e93894b1ba16
executionKind : UNKNOWN
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: alice" -H "x-aegis-groups: project:demo" \
  -H "x-request-id: $RID" \
  -d '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":7,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"ALLOWED","requestId":"req_0cb6802672ed5be7bbc90812","correlationId":"5e32e96297b2632a51113e635bdea7fb","outputMode":"PASS_THROUGH","traceId":"5e32e96297b2632a51113e635bdea7fb","executionKind":"UNKNOWN"}},"content":[{"text":"{\"id\":\"job-1\",\"state\":\"STOPPED\"}","type":"text"}],"isError":false,"structuredContent":{"id":"job-1","state":"STOPPED"}}}
```

This time the call ran, and the job service answered that the job is stopped. alice sent no token.
Aegis found the approved request for exactly this caller and this action and used it.

The approval is for one call. The same request once more is held again and opens a new approval
request:

```powershell
$r = Send-Mcp '{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}' $alice
Show-Call $r
```

```text
isError : True
text    : Aegis denied this call: APPROVAL_REQUIRED (step 4). this MUTATE call needs a per-call approval Approval request apr_dc05ae967b14057488ef5446d5d8ce65 is pending; repeat the same call once it is approved.

outcome           : DENIED:APPROVAL_REQUIRED:step4
requestId         : req_8591901ae5abc88c0242c56b
code              : APPROVAL_REQUIRED
step              : 4
reason            : this MUTATE call needs a per-call approval
repeatToComplete  : True
argsDigest        : sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15
approvalRequestId : apr_dc05ae967b14057488ef5446d5d8ce65
traceId           : 670d3c8486d2d25ddfa6e1a09beaec89
```

```bash
curl -s http://127.0.0.1:4000/mcp \
  -H "Authorization: Bearer $LITELLM_MASTER_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "x-mcp-servers: aegis" \
  -H "x-aegis-user: alice" -H "x-aegis-groups: project:demo" \
  -d '{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"aegis-demo_stop_job","arguments":{"jobId":"job-1"}}}'
```

```text
event: message
data: {"jsonrpc":"2.0","id":8,"result":{"_meta":{"io.github.vaquarkhan.aegis/decision":{"outcome":"DENIED:APPROVAL_REQUIRED:step4","requestId":"req_894052a46cd182c3299d95d0","code":"APPROVAL_REQUIRED","step":4,"reason":"this MUTATE call needs a per-call approval","approvalRequestId":"apr_5dbe3077ad1125557f71bd9db7f0cdf0","repeatToComplete":true,"argsDigest":"sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15","traceId":"fb878f13c2f739e62664deed93660344"}},"content":[{"text":"Aegis denied this call: APPROVAL_REQUIRED (step 4). this MUTATE call needs a per-call approval Approval request apr_5dbe3077ad1125557f71bd9db7f0cdf0 is pending; repeat the same call once it is approved.","type":"text"}],"isError":true}}
```

The job service is the witness for all of it. Eight requests went to the proxy. Two reached the
backend: the read of request 2 and the one approved stop.

```powershell
Get-Content "$run\job-service.log"
```

```text
job service listening on http://127.0.0.1:18081
backend received: GET /jobs
backend received: POST /jobs/job-1/stop
```

### Step 5: check the journal and collect the evidence

The journal is hash chained: every record holds the hash of the record before it. The gateway jar
can check the chain offline. It needs the file and nothing else: no running gateway, no key.

```powershell
java -jar $jar --verify-audit "$run\audit.jsonl"
"exit code: $LASTEXITCODE"
```

```text
Picked up JAVA_TOOL_OPTIONS: -Dlog4j2.formatMsgNoLookups=true
OK records=10 head=sha256:fc24d6cddb5f6f71540c5490d49742f7eef1b0858330913237d437783283835b
exit code: 0
```

`OK` and exit code 0 mean that no record in the file was changed, taken out from between two
others or put in another order. The hash differs on every run. If the output starts with a
`Picked up JAVA_TOOL_OPTIONS` line, as mine does, that is a Java setting of the machine and not
part of the answer.

To see what the check is worth, change one name in a copy of the journal and check the copy:

```powershell
(Get-Content "$run\audit.jsonl" -Raw).Replace('"effectiveSubject":"oscar"', '"effectiveSubject":"alice"') | Set-Content -NoNewline -Encoding ascii "$run\audit-edited.jsonl"
java -jar $jar --verify-audit "$run\audit-edited.jsonl"
"exit code: $LASTEXITCODE"
```

```text
Picked up JAVA_TOOL_OPTIONS: -Dlog4j2.formatMsgNoLookups=true
BROKEN records=3 head=sha256:faef19b470238a4d02760719c45a6b804e2067a1008f32891bda6115b99e5260 error=record 3: record content does not match its hash
exit code: 1
```

`BROKEN` and exit code 1: the check names the first record that no longer matches its hash.

Now collect everything the journal holds about the approved request. `--evidence` takes the request
id that the caller sent, the one in `x-request-id`:

```powershell
java -jar $jar --evidence $env:RID --audit "$run\audit.jsonl" --out "$run\evidence.json"
$bundle = Get-Content "$run\evidence.json" -Raw | ConvertFrom-Json
$bundle.records | Select-Object seq, event, effectiveSubject, approver, approvedBy, approvalPromoted, outcome | Format-Table -AutoSize
```

```text
Picked up JAVA_TOOL_OPTIONS: -Dlog4j2.formatMsgNoLookups=true
OK records=5 journalHead=sha256:fc24d6cddb5f6f71540c5490d49742f7eef1b0858330913237d437783283835b bundle=<run>\evidence.json digest=sha256:4d6a3f30faf55e29ed5c8eaf13268d5efc55fb723279b45e790efacdcc98dd2c verified=chain

seq event             effectiveSubject approver approvedBy approvalPromoted outcome
--- -----             ---------------- -------- ---------- ---------------- -------
  4 DECISION          alice                                                 DENIED:APPROVAL_REQUIRED:step4
  6 APPROVAL_REFUSED  alice            litellm
  7 APPROVAL_DECISION alice            fiona
  8 ALLOW_INTENT      alice                     fiona      True             ALLOWED
  9 EXECUTION_RESULT  alice                     fiona      True             ALLOWED
```

Read the table from top to bottom and it is the story of one request: alice's call was held, the
attempt with the proxy's token was refused, fiona approved, and the repeated call ran with
`approvedBy` fiona. `approvalPromoted` marks that Aegis applied the stored approval and the client
carried no token. The command verifies the journal while it reads it and writes no bundle from a
journal that does not verify. The bundle file holds the full records, the head hash of the journal
and a digest of the bundle.

The line ends with `verified=chain`. That names the check that was made: the hash chain of this
file. The bundle says the same in `journal.verified` and spells out the limit in
`journal.verifiedMeans`: a chain alone does not show that a journal was cut short at the end or
written again from the start. Catching that takes the heads the gateway exports outside the file,
given to the command with `--checkpoints`. I did not export checkpoints on this page, so I did not
run that form.

One thing I learned from running it: the repeated call is in the bundle because I sent the same
`x-request-id` on it. In an earlier run I sent a new id on the repeated call. The bundle for the
first id then held the held call, the refused attempt and the approval, and not the execution. So a
client should keep one request id for one task.

### Stop everything

Stop the three processes by the ids you recorded, and check that the ports are free again.
`taskkill /T` also ends the child processes that the Python launchers start.

```powershell
taskkill /PID $llm.Id /T /F | Select-Object -Last 1
taskkill /PID $gw.Id /T /F | Select-Object -Last 1
taskkill /PID $svc.Id /T /F | Select-Object -Last 1
Start-Sleep -Seconds 2
"listeners left on 4000, 18079, 18081: " + @(Get-NetTCPConnection -State Listen -LocalPort 4000, 18079, 18081 -ErrorAction SilentlyContinue).Count
Remove-Item Env:LITELLM_MASTER_KEY, Env:AEGIS_MCP_TOKEN, Env:AEGIS_APPROVER_TOKEN, Env:AEGIS_APPROVAL_KEY
```

```text
SUCCESS: The process with PID 43264 (child process of PID 20884) has been terminated.
SUCCESS: The process with PID 48196 (child process of PID 20884) has been terminated.
SUCCESS: The process with PID 35488 (child process of PID 20884) has been terminated.
listeners left on 4000, 18079, 18081: 0
```

The last command of the block removes the demo tokens from the terminal. The scratch folder still
holds the logs,
the journal and the evidence bundle. Delete it when you have read them.

## Using it from an agent or IDE

An agent's MCP client, or an IDE with MCP support, does what you did by hand: it sends `tools/list`
and `tools/call` to the proxy's MCP endpoint. It needs the URL and the headers. Many clients take
them in this shape:

```json
{
  "mcpServers": {
    "aegis-through-litellm": {
      "url": "http://127.0.0.1:4000/mcp",
      "headers": {
        "Authorization": "Bearer <your LiteLLM key>",
        "x-mcp-servers": "aegis",
        "x-aegis-user": "alice",
        "x-aegis-groups": "project:demo"
      }
    }
  }
}
```

**I did not run this block from an IDE on this page.** The key names differ between clients; the
repository has worked examples for four of them, for the own host, in
[`adopters/tutorials/spark-iceberg/ide`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/tutorials/spark-iceberg/ide/README.md).
What I did run is a client from an MCP library: the MCP Python SDK 2.3.0, which is installed with
`litellm[proxy]`, connected to this URL with these four headers while the three processes of step 2
were up. It opened a session with the proxy, was offered the two tools, got the job list from the
read tool, and got `APPROVAL_REQUIRED` as a tool error from the write tool.

Three things to know before you put this in a real client:

- Do not write a key into a file that is under version control. Check whether your client can ask
  for a header value when it starts; the VS Code example in that folder does.
- The two `x-aegis-` headers are typed by the user of the client. That is the asserted path of
  [step 3](#step-3-who-is-calling): the user names themselves. With the signed path the client sends
  neither header.
- A model sees the tool descriptions and the tool results. It does not need to know about Aegis.
  When a call is held, the result text says to repeat the same call once it is approved.

## Add a model

Nothing on this page called a model, and it did not have to: the tool path does not depend on one.
To give the same setup a model, add a `model_list` to the proxy's configuration, next to
`mcp_servers`. I did not run this on this page. The shape is LiteLLM's own:

```yaml
model_list:
  - model_name: my-model                  # the name an agent asks for (AEGIS_RAI_MODEL)
    litellm_params:
      model: openai/gpt-4o-mini           # any LiteLLM provider string — not Bedrock-specific
      api_key: os.environ/OPENAI_API_KEY
```

Provider credentials go into the environment of the proxy, where the agents cannot read them.
Recipes for OpenAI, OpenRouter, xAI, vLLM, Anthropic, Azure, and **optional** Bedrock:
[PROVIDERS.md](responsible-ai/PROVIDERS.md). Aegis and this tutorial do not depend on AWS.

An agent then does two things with one LiteLLM key. It sends the conversation and the tool list to
the proxy's chat endpoint, and when the model picks a tool, the agent's MCP client sends the
`tools/call` to the proxy's MCP endpoint, as you did in step 2. Aegis sees the tool call and never
the prompt, and it decides the same way whether a person or a model chose the call.

A complete run with a model is retained in
[Responsible AI with Aegis](responsible-ai/responcible-ai-with-aegis.md): a LiteLLM proxy started with
LLMAO's hooks, a proxy-registered model, a local Apache Flink 1.20.1 MiniCluster, the signed
identity path, two approvers and the evidence bundle. That page has the transcripts and the journal.
This page does not repeat it.

## Where this goes in production

This page is a loopback setup with demo tokens. The decisions stay the same in production. What
changes is everything around them.

**Transport.** Here every hop is plain HTTP on `127.0.0.1`. In production the proxy reaches Aegis
over TLS (`host.tls.keystore`, or a TLS terminator you already run), and the admin API can listen on
its own address (`host.adminListen`) so that the tool path and the approval path are separate
network paths.

**Identity.** Static tokens and asserted headers are for a recipe. In production, callers come with
tokens from a real identity provider (`host.identity.type: jwt` with `issuer`, `audience` and
`jwksUri`). For calls through the proxy, use the signed token path: LiteLLM's `mcp_jwt_signer`
guardrail signs a short token for each MCP request, and Aegis verifies it and maps the team to a
project group. Then nobody is believed on the strength of a header. A one-command local bring-up of
that path is in
[`adopters/integrations/litellm/signed-quickstart`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/signed-quickstart/README.md).
The steps are in
[Responsible AI integration, section 4](RESPONSIBLE-AI-INTEGRATION.md#4-caller-identity-from-the-agent).
The LiteLLM keys are project keys from the proxy's database, not LiteLLM's admin key (`master_key`).

**Approvers.** People who approve sign in somewhere else than agents do, and they need their own
verified credential. Aegis takes them from a second issuer
([A second issuer](CONFIGURATION.md#a-second-issuer)). For actions that cannot be undone, ask for
more than one approver ([Approver quorum](CONFIGURATION.md#approver-quorum)), and tell approvers that
a request is waiting ([Telling the approvers](CONFIGURATION.md#telling-the-approvers)). Set
`approval.advertiseControlArguments: false` so that a model is shown no Aegis argument in a tool
schema.

**State and the journal.** Pending approvals lived in memory here and were gone when Aegis stopped.
Use durable state (`state.type: derby-local` for one process, `postgres` for several; see
[`state`](CONFIGURATION.md#state)). Keep the journal on storage that the gateway can append to and
that few people can write to, and run `--verify-audit` on a schedule.

**Policy.** The demo rules allow a whole project to ask for a stop of any job. Real rules name
resources. The longer story shows a rule that protects one job by name, and it still held after the
job came back with a new id. One more thing from the logs: when it starts, Aegis writes a warning to
`aegis.err.log` that the write tool passes the backend's answer through as it is. That is fine for
two invented jobs. For a real backend, read the warning and act on it.

## Conclusion

Back to the meeting. The question was whether the agent could also stop a job, and the honest answer
was "not yet", because nothing decided the action.

With the setup of this page the engineer can answer the four questions on the board. Which job: the
call names it, and policy decides on it. Asked by whom: the journal holds the user next to the
client that carried the call. Who else has to agree: a member of the project's approver group, who
is not the requester, with their own credential. Where is it written down: in a journal that one
command checks, and one request id finds the records.

The proxy did not change for any of this. It gained one `mcp_servers` entry and kept its models,
keys and budgets. That is the point of flow 3: the model gateway decides the model, and Aegis
decides the action.

Where to go next:

- The signed-identity quickstart (verified JWT path, one command):
  [`adopters/integrations/litellm/signed-quickstart`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/signed-quickstart/README.md)
- The registration recipe and its known gaps:
  [`adopters/integrations/litellm`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/integrations/litellm/README.md)
- The files of this tutorial:
  [`adopters/tutorials/rai-model-gateway`](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/tutorials/rai-model-gateway/README.md)
- Identity, request id and approvals in one place: [Responsible AI integration](RESPONSIBLE-AI-INTEGRATION.md)
- The same idea with a model, a real engine and two approvers:
  [Responsible AI with Aegis](responsible-ai/responcible-ai-with-aegis.md)
- Every tutorial: [Tutorials](TUTORIALS.md)
