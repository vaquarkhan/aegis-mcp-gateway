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
# Latency benchmark of the action path

How much time does Aegis add to a tool call? `bench.py` starts a stand-in backend and the gateway
jar on `127.0.0.1`, sends the same call with and without the gateway in between, and writes the
figures together with what it checked.

The recorded runs are under [`results/`](results/): three invocations on one machine, each with its
own report. This page says what the benchmark measures, how to run it and how to read its output.

### How to read the numbers

The benchmark isolates the gateway's own work on loopback. A real deployment is more favourable,
because the backend and the network are the larger part of a call.

- The governance work itself is small: with the journal write measured separately, an allowed READ
  added about 1.7 ms at the median on the recorded machine. That is the whole chain: identity,
  schema, typed scope, policy, egress, limits and screening.
- The default figure also includes one durable journal write (`audit.fsync` on). It depends on the
  disk and falls on faster local storage and with group commit.

A READ pays only the governance compute, and reads are not approved. A write runs the backend action
and, by default, a human approval, so a few milliseconds of governance and one durable write sit
comfortably beside those. The figure for a chosen server, disk and backend comes from running this
benchmark there.

Aegis is not an Apache project. Nothing here is a statement by, or an endorsement from, the Apache
Software Foundation, the LLMAO project or LiteLLM.

## What it measures

Every `tools/call` goes through a fixed chain of controls
([Architecture, section 4](../../../docs/ARCHITECTURE.md#4-the-tool-chain-and-its-ordering)), and
every decision is appended to the audit journal, by default with an fsync
(`audit.fsync` in the [configuration reference](../../../docs/CONFIGURATION.md#controls)). The
benchmark times single requests from the client side, for these cases:

| Case | What is sent | What it shows |
| --- | --- | --- |
| `baseline` | The HTTP request the gateway makes to the backend for the READ tool, sent straight to the backend, connecting the way the gateway connects | The backend call alone |
| `allowed` | `tools/call` of the READ tool by a caller that policy allows, through the gateway | The full chain, one backend call and two journal records (intent and result) |
| `denied` | The same call by a caller that no policy rule names. The answer is `POLICY_DENIED` | A decision and its one journal record. The backend is not called |
| `held_repeat` | A MUTATE call that needs approval, repeated by one caller. The answer is `APPROVAL_REQUIRED` | A held call that reuses its open approval request |
| `held_new` | A MUTATE call with a job id that was not used before, so each call opens a new approval request. Concurrency 1 only | A held call that opens a request |
| `direct_keepalive` | The baseline request over one connection that stays open | A reference: what a client that calls the backend itself can do |
| `allowed_via_litellm` | Only with `--litellm`: the allowed READ sent to a LiteLLM proxy that has the gateway registered as an MCP server. Concurrency 1 only | The time of the whole model gateway flow, reported apart |

Each case is measured with `audit.fsync` on (the default) and off, and at concurrency 1 and 8.

The latency that Aegis adds is `allowed` minus `baseline`:

- as a difference of percentiles: p50 of `allowed` minus p50 of `baseline`, and the same for p99.
  This is not a percentile of differences;
- at concurrency 1 also as the median of the paired differences. There `baseline` and `allowed`
  alternate in one loop, so each allowed call has a baseline request next to it, taken a few
  milliseconds earlier or later.

Above concurrency 1 the two are separate blocks, one after the other, and only the difference of
percentiles exists.

## Files

| File | What it is |
| --- | --- |
| [`bench.py`](bench.py) | The benchmark. Python standard library only. Starts, measures, stops, writes the result |
| [`stub_backend.py`](stub_backend.py) | The stand-in backend. It answers `GET /jobs` with a fixed body, counts what reaches it and keeps the head of the last request |
| [`aegis-latency.yaml`](aegis-latency.yaml) | Template of the gateway configuration. `bench.py` fills in the two ports and the `audit.fsync` value |
| [`litellm-latency.yaml`](litellm-latency.yaml) | Template of the LiteLLM proxy configuration, used only with `--litellm` |
| [`results/2026-12-12/latency-result.json`](results/2026-12-12/latency-result.json) | The result file of the recorded run, as `bench.py` wrote it |
| [`results/2026-12-12/latency-report.md`](results/2026-12-12/latency-report.md) | The report of the recorded run, as `bench.py` wrote it |
| [`results/2026-12-12-second/latency-result.json`](results/2026-12-12-second/latency-result.json) | The result file of a second invocation on the same date, without `--litellm` |
| [`results/2026-12-12-second/latency-report.md`](results/2026-12-12-second/latency-report.md) | The report of that second invocation |
| [`results/2026-12-12-third/latency-result.json`](results/2026-12-12-third/latency-result.json) | The result file of a third invocation on the same date, without `--litellm` |
| [`results/2026-12-12-third/latency-report.md`](results/2026-12-12-third/latency-report.md) | The report of that third invocation |

No token is in a file. `bench.py` makes random demo tokens for every gateway start and passes them
to the processes it starts as environment variables.

## Run it

You need Python 3.10 or newer, Java 17 or newer, the gateway jar
(see [Build and verify](../../../README.md#build-and-verify)) and two free ports on `127.0.0.1`.
Nothing is installed and nothing leaves the machine. From the repository root:

```
python adopters/benchmarks/latency/bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out <folder>
```

`<folder>` is where the result goes. Use a folder outside the repository. The run prints one line
per block and ends with the paths of the three files it wrote. With the defaults it took 16 to
18 minutes on the machine of the recorded run, and about 20 minutes with the model gateway
block:

```
python adopters/benchmarks/latency/bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out <folder> --litellm <path to the litellm launcher>
```

| Argument | Default | Meaning |
| --- | --- | --- |
| `--jar` | required | The gateway jar, `aegis-gateway-<version>-all.jar` |
| `--java` | `java` | The Java executable |
| `--port-base` | `19100` | First of the consecutive ports used on `127.0.0.1`: the backend, the gateway and, with `--litellm`, the proxy. Each port is checked to be free before anything starts |
| `--samples` | `2000` | Measured requests per case, split evenly over the workers. `held_new` has at most 400 |
| `--warmup` | `5000` | Calls of each kind (allowed, denied, held) that are sent and discarded after every gateway start, to warm the JVM |
| `--settle-seconds` | `180` | After the warm-up calls, the longest time to go on warming until the JIT compiler of the gateway is quiet. Linux only. `0` turns it off |
| `--block-warmup` | `200` | Requests discarded at the start of every block, split over the workers, at least 50 each |
| `--concurrency` | `1,8` | Concurrency levels. Each worker is one process with one connection. Level 1 is required |
| `--runs` | `3` | Full runs. A full run starts a new backend and, for each `audit.fsync` setting, a new gateway with a new journal |
| `--out` | a new folder under the system temporary folder | Output folder |
| `--litellm` | not set | Path of the `litellm` launcher. Adds the model gateway block |
| `--litellm-samples` | `300` | Measured requests of the model gateway block |
| `--block-timeout` | `900` | Seconds after which a block that has not finished is ended and marked invalid |
| `--keep-journals` | off | Keep each `audit.jsonl` after it was checked. They are tens of megabytes each |

Exit code 0 means every case is valid. 1 means at least one case is invalid, or the jar changed
while the benchmark ran. 2 means a set-up problem (a port in use, no jar, a process that did not
start); no result file is written then.

For a first look, `--samples 300 --warmup 500 --runs 1` finishes in about two minutes. Do not
publish figures from such a run: the JVM is not warm after 500 calls.

## How it measures

- **Timer.** `time.perf_counter_ns` around each request, in the client. The clock stops when the
  last byte of the response has been read. The answer is checked after the clock has stopped.
- **Client.** One class sends every measured request, over a blocking socket, in one write. Each
  worker is its own process, so workers do not share an interpreter lock.
- **Connections.** Calls to the gateway use one connection per worker that stays open for a whole
  block. The gateway itself opens a new connection to an HTTP backend for every call and sends
  `Connection: close`. The baseline therefore does the same, and its clock covers connect, send,
  read and close. `direct_keepalive` shows the backend call without that.
- **The baseline request.** After the first allowed calls, `bench.py` reads the head of the
  request the gateway sent from the stand-in backend and replays exactly those bytes.
- **Baseline and allowed in one loop.** At concurrency 1 a worker sends the baseline and the
  allowed call in turn and changes which of the two goes first on every round. The reason is that
  both contain one new connection, and the cost of a new connection can change from one minute to
  the next. Measured in two blocks, that change would end up in the difference.
- **Warm-up.** The calls named under `--warmup` and `--block-warmup` are discarded. The report
  shows what the discarded calls right after a start cost, because a cold JVM is much slower.
- **Waiting for the JIT compiler.** A count of calls does not say that the JVM is warm. The JIT
  compiler runs on threads of its own and goes on compiling for some time after the warm-up
  calls. On a machine with few processors its threads share them with the thread that answers a
  request, and the tail figures of a run then depend on how far that work has got. After the warm-up
  calls, `bench.py` therefore sends rounds of 1000 calls of each kind until the compiler threads
  of the gateway used less than 1 % of one processor in three rounds in a row, for at most
  `--settle-seconds`. It reads the processor time of those threads from `/proc`, so this works on
  Linux only. The report says how long it took, whether the compiler was quiet at the end, and
  the highest share the compiler used in a measured block; the result file has the share of every
  block as `jit_cpu_share`. Blocks with a new approval request per call and blocks at a higher
  concurrency run code the warm-up did not, so their share can be above 1 %.
- **Samples and runs.** 2000 measured samples per case and three full runs by default. Figures are
  computed per run. The report gives the median of the runs with the lowest and the highest run.
- **Percentiles.** Nearest rank. n, min, p50, p90, p99, max and mean are reported per case and
  run. p99 is not given for fewer than 100 samples.
- **Concurrency above 1.** All workers start together. A worker that has its samples keeps
  sending until every worker has them, so the last samples still see the full concurrency.

## What it checks

A figure is only reported for a case that passed every check. A case that did not is marked
invalid in the report and left out of the summary. It is never averaged in.

- Every measured answer is the expected one: the backend's exact body, `ALLOWED` with the
  backend's jobs, `POLICY_DENIED` at step 3, `APPROVAL_REQUIRED` at step 4 with a request id.
- The backend saw exactly the requests that were meant to reach it, and none from a denied or
  held call.
- A connection that was meant to stay open was not opened a second time.
- After each gateway stops, its journal holds exactly the calls that were sent, two records per
  allowed call and one per denied or held call, and passes `--verify-audit`.
- A repeated held call always returns the same approval request id. A call that should open a
  new request always returns a new one.

## The approval limit

One caller can open 100 new approval requests an hour
([Approvals API](../../../docs/APPROVALS-API.md)). Above that the gateway still answers
`APPROVAL_REQUIRED`, with HTTP 200, another reason and no approval request id. A test that looks
only at the deny code does not notice. The benchmark handles it in three ways:

- `held_repeat` repeats one call. A repeated identical call reuses its open request, so this case
  opens one request per gateway start, however many samples it takes.
- `held_new` uses five callers and stops at 90 new requests per caller per gateway start. That
  gives 400 measured samples after 50 that are discarded. This is the one case with fewer than
  2000 samples.
- Both cases require an approval request id in every answer, so an answer from above the limit
  would make the case invalid.

## How to read the output

| File | Content |
| --- | --- |
| `latency-report.md` | The figures as tables, the environment, the settings and the checks. Start here. It begins with the project's license header, so it can be kept in the repository as written |
| `latency-result.json` | The same, for programs: statistics per case and per run, the summary, the exact gateway configuration, the process ids, the journal checks |
| `latency-samples.json` | Every measured sample in nanoseconds, and the discarded calls after each gateway start |
| `run-<n>-fsync-on`, `run-<n>-fsync-off` | The configuration each gateway was started with and its log |

In the report:

- **Headline figures** has one table per concurrency level. A cell such as `5.10 (4.90 to 5.60)`
  is the median of the runs with the lowest and the highest run. The bracket is the spread
  between runs. If the brackets of two figures overlap, the runs do not tell them apart.
- **Added by Aegis** is there twice at concurrency 1, as described above. The two should be close.
  Above concurrency 1 there is only the difference of percentiles between two blocks, which also
  carries whatever changed on the machine between them. Read it as an order of magnitude.
- **What the fsync costs** is the same case with `audit.fsync` on minus off. Compare it with the
  fsync yardstick under "What was checked": an allowed call writes two records, the others one.
  For the allowed call at concurrency 1, read the row of the paired differences. The row of its
  p50 also contains the backend connection, and the cost of a new connection can differ between
  the two gateway starts. The denied and held cases make no backend connection.
- **What these numbers are** says how busy the machine was with other programs. The benchmark
  cannot tell what they were. On a busy machine, repeat the run and compare.
- **Right after a gateway start** shows the discarded calls. Use it if your gateway is restarted
  often or called rarely.
- **Every case, every run** has n, min, p50, p90, p99, max, mean, the error count and whether the
  case is valid.
- At concurrency 8 with `audit.fsync` on, the figures are mostly waiting time for the journal,
  which writes and forces one record at a time.

## The stand-in backend

The tutorial's `job_service.py` is not used. It prints a line for every request, starts a thread
for every connection and has nothing the benchmark could read back. `stub_backend.py` answers the
same `GET /jobs`, does as little as it can per request, keeps a connection open when the caller
asks for that, and counts connections and requests. Its work is in every figure, the baseline
included, so it drops out of the difference.

## The model gateway block

`--litellm <path to the litellm launcher>` adds one block per gateway start. `bench.py` starts a
LiteLLM proxy with `litellm-latency.yaml`, sends the allowed READ to the proxy's MCP endpoint and
stops the proxy again. It was written against `litellm[proxy]==1.105.0` and run with no other
version.

The figure is the time of the whole flow: client, proxy, Aegis, backend. It includes LiteLLM's own
per-call session handling toward Aegis and its event stream answer. It is not a measurement of
LiteLLM, and the difference to the direct call is not latency added by Aegis. The block sets
`LITELLM_LOCAL_MODEL_COST_MAP`, so the proxy reads its bundled price list. `bench.py` does not
check what else the proxy contacts. One check outside the benchmark, which sampled the proxy's
connections while it started and served calls, saw none to an address other than `127.0.0.1`.
That was a sample, not a proof.

If the proxy does not start, only this case is marked invalid, with the reason, and the other
cases are measured as usual.

## What it does not tell you

- A number for your machine, your network or your backend. The stand-in backend does no work and
  everything is on loopback. Run the benchmark where the gateway will run.
- Throughput. There is no ramp, no saturation search and no long run. It is not a load or soak
  test.
- The cost of TLS, of JWT verification with a remote JWKS, of a durable or shared state store, of
  a remote policy engine, of hooks, or of the Knox host. None of them is in the configuration.
- What an approved write costs. No request is approved.
- Whether the disk keeps a forced record through a power loss. The benchmark shows what the
  fsync call costs, not what the device does with it.
- How far a figure moves from one hour to the next. The brackets show the spread between the
  runs of one invocation. On the machine of the recorded run, which was busy with other work,
  two later invocations landed outside the brackets of the first. Run it more than once before
  quoting a figure.

## Ports and processes

`bench.py` uses `--port-base` and the next port, plus one more with `--litellm`, on `127.0.0.1`
only. It records the process id of everything it starts in `latency-result.json`, stops each one
by that id, also when it is interrupted from the keyboard, and reports at the end whether its
ports are free again.

A benchmark that is killed cannot stop anything itself. On Windows `bench.py` therefore ties the
processes it starts to its own process with a job object, so they end when it ends, however it
ends. The report says whether that was in place. On other systems a killed benchmark can leave
the backend, the gateway and the proxy running; look for listeners on its ports. Worker processes
end by themselves on every system when the benchmark is gone.
