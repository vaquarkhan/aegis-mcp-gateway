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
# Aegis action-path latency: report of one benchmark invocation

Written by `adopters/benchmarks/latency/bench.py`. Every figure below is computed from
`latency-result.json` and `latency-samples.json`, which the same invocation wrote.

- Started 2026-12-12T06:21:48Z, finished 2026-12-12T06:42:10Z (UTC).
- Full runs: 3. A full run starts a new backend and, for each `audit.fsync` setting, a new
  gateway process with a new journal.
- Result: every case valid.

## What these numbers are

These are numbers from one machine, on loopback, with a backend that does no work, from 3
full runs on the date above. They show the order of magnitude of the gateway's own work on this
machine and how much of it is the journal's fsync. They are not a throughput claim, not a load
or soak test, and not a number for any other machine, network or backend.

The machine was not reserved for the measurement. In one-second samples taken before the
first run, at the start of each run and after the last, while the benchmark itself was idle,
other programs used between 48.1 % and 84.8 % of the processor time. Work by other programs
makes the figures higher and less regular, the high percentiles most of all.

## Headline figures

Milliseconds, from a warm JVM. Each cell is the median of the runs, with the lowest and the
highest run in brackets, so the bracket is the spread between runs. `audit.fsync` on is the
gateway's default.

"Added" is a difference of percentiles: the p50 of the allowed calls minus the p50 of the
baseline, and the same for p99. It is not a percentile of differences. At concurrency 1 the
baseline and the allowed call alternate in one loop, so both see the same state of the machine,
and the median of the paired differences (allowed minus baseline, request by request) is given
as well. Above concurrency 1 the baseline and the allowed calls are separate blocks, one after
the other, so that difference also carries whatever changed on the machine between the two.
Figures are rounded to 0.01 ms, so a displayed difference can differ by 0.01 from the difference
of two displayed figures.

### Concurrency 1

| Figure | fsync on, p50 | fsync on, p99 | fsync off, p50 | fsync off, p99 |
| --- | --- | --- | --- | --- |
| Baseline: straight to the backend | 2.29 (2.28 to 2.44) | 3.33 (3.30 to 3.51) | 3.67 (3.05 to 3.84) | 4.99 (4.45 to 5.00) |
| Allowed READ through Aegis | 9.52 (9.46 to 9.53) | 13.52 (13.35 to 13.94) | 5.13 (4.90 to 5.47) | 7.68 (7.14 to 9.05) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 7.18 (7.08 to 7.24) | 10.04 (10.02 to 10.61) | 1.62 (1.46 to 1.85) | 2.69 (2.69 to 4.05) |
| Added by Aegis: median of paired differences | 7.17 (7.10 to 7.27) | n/a | 1.76 (1.48 to 1.90) | n/a |
| Denied by policy, no backend call | 3.48 (3.42 to 3.71) | 5.36 (5.06 to 5.74) | 0.90 (0.85 to 0.90) | 2.43 (2.09 to 3.11) |
| Held, request already open | 3.64 (3.45 to 3.65) | 5.99 (5.49 to 8.21) | 1.06 (1.01 to 1.09) | 2.70 (2.55 to 3.22) |
| Held, new request | 3.45 (3.40 to 4.22) | 5.90 (4.90 to 11.07) | 1.25 (1.03 to 1.29) | 2.73 (2.36 to 2.74) |
| Reference: straight to the backend, connection kept open | 0.26 (0.25 to 0.29) | 0.48 (0.39 to 0.67) | 0.34 (0.31 to 0.36) | 0.78 (0.68 to 0.84) |
| Allowed minus that reference, difference of percentiles | 9.24 (9.22 to 9.26) | 13.05 (12.68 to 13.54) | 4.77 (4.59 to 5.13) | 6.99 (6.30 to 8.27) |

### Concurrency 8

| Figure | fsync on, p50 | fsync on, p99 | fsync off, p50 | fsync off, p99 |
| --- | --- | --- | --- | --- |
| Baseline: straight to the backend | 3.10 (3.03 to 3.76) | 9.39 (7.89 to 14.45) | 3.22 (3.16 to 3.22) | 10.93 (8.73 to 13.57) |
| Allowed READ through Aegis | 27.40 (23.97 to 38.35) | 82.20 (67.07 to 91.03) | 6.43 (6.21 to 6.99) | 21.66 (18.19 to 25.86) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 24.37 (20.21 to 35.26) | 74.31 (52.62 to 81.64) | 3.27 (3.00 to 3.77) | 12.93 (4.62 to 14.93) |
| Denied by policy, no backend call | 16.31 (10.07 to 27.31) | 53.03 (21.81 to 61.19) | 1.46 (1.40 to 1.48) | 12.21 (7.73 to 24.29) |
| Held, request already open | 21.36 (13.00 to 21.57) | 49.96 (44.72 to 68.50) | 1.46 (1.35 to 1.48) | 12.53 (10.82 to 21.79) |
| Reference: straight to the backend, connection kept open | 0.46 (0.41 to 0.53) | 2.75 (2.50 to 13.58) | 0.54 (0.40 to 0.58) | 2.36 (2.17 to 2.97) |
| Allowed minus that reference, difference of percentiles | 26.87 (23.56 to 37.89) | 79.45 (53.49 to 88.52) | 5.85 (5.68 to 6.59) | 19.30 (15.21 to 23.69) |

### What the fsync costs

The same figure with `audit.fsync` on minus with it off, per run, in milliseconds: the p50 of a
case, and the median of the paired differences. An allowed call writes two journal records
(intent and result). A denied or held call writes one.

| Concurrency | Case | on minus off |
| --- | --- | --- |
| 1 | Added by Aegis, median of paired differences | 5.34 (5.27 to 5.79) |
| 1 | Allowed READ through Aegis | 4.40 (4.06 to 4.56) |
| 1 | Denied by policy (POLICY_DENIED) | 2.59 (2.52 to 2.86) |
| 1 | Held (APPROVAL_REQUIRED), request already open | 2.55 (2.40 to 2.63) |
| 1 | Held (APPROVAL_REQUIRED), new request | 2.37 (2.16 to 2.98) |
| 8 | Allowed READ through Aegis | 20.97 (17.76 to 31.37) |
| 8 | Denied by policy (POLICY_DENIED) | 14.83 (8.67 to 25.85) |
| 8 | Held (APPROVAL_REQUIRED), request already open | 19.91 (11.53 to 20.22) |

### Right after a gateway start

The headline figures are from a warm JVM. These are the 5000 calls of each kind that were sent
first after every gateway start and then discarded, at concurrency 1, in milliseconds.

| audit.fsync | Case | First call | p50 of calls 2 to 101 | p50 of the last 100 |
| --- | --- | --- | --- | --- |
| on | Allowed READ through Aegis | 136.16 (116.65 to 138.66) | 15.49 (14.22 to 16.92) | 9.90 (7.38 to 11.39) |
| on | Denied by policy (POLICY_DENIED) | 19.70 (18.81 to 22.77) | 4.42 (2.68 to 4.45) | 3.96 (3.71 to 3.99) |
| on | Held (APPROVAL_REQUIRED), request already open | 27.48 (25.08 to 27.49) | 4.58 (4.57 to 4.79) | 3.44 (3.21 to 3.81) |
| off | Allowed READ through Aegis | 134.46 (86.89 to 141.04) | 10.01 (8.48 to 10.86) | 5.96 (5.46 to 6.25) |
| off | Denied by policy (POLICY_DENIED) | 15.86 (14.44 to 16.00) | 1.32 (1.27 to 1.47) | 0.93 (0.93 to 0.99) |
| off | Held (APPROVAL_REQUIRED), request already open | 29.05 (25.19 to 29.75) | 1.91 (1.80 to 1.92) | 1.04 (0.96 to 1.04) |

### Model gateway flow: a LiteLLM proxy in front

One allowed READ sent to a LiteLLM 1.105.0 proxy that has the gateway registered as one MCP server,
at concurrency 1, in milliseconds. The first row is the time of the whole flow. It includes
LiteLLM's own per-call session handling toward the gateway and its event stream answer. It is
not a measurement of LiteLLM and not latency added by Aegis. The second row is the same READ
sent straight to Aegis during the same gateway start, for scale.

| Figure | fsync on, p50 | fsync on, p99 | fsync off, p50 | fsync off, p99 |
| --- | --- | --- | --- | --- |
| Through the LiteLLM proxy and Aegis | 65.14 (55.70 to 81.17) | 101.03 (95.57 to 130.67) | 74.14 (73.55 to 74.84) | 103.92 (103.91 to 139.82) |
| Straight to Aegis | 9.52 (9.46 to 9.53) | 13.52 (13.35 to 13.94) | 5.13 (4.90 to 5.47) | 7.68 (7.14 to 9.05) |

## The cases

- **Baseline.** The HTTP request the gateway sends to the backend for the READ tool. It is read
  back from the backend after a gateway call and replayed straight to the backend, connecting
  the way the gateway does. In this invocation that was a new connection for every request, with `Connection: close`.
  At concurrency 1 it alternates with the allowed call in one loop.
- **Allowed READ through Aegis.** `tools/call` of a READ tool by a caller that policy allows. The
  full chain, one backend call, two journal records.
- **Denied by policy.** The same call by a caller that no policy rule names: `POLICY_DENIED` at
  step 3, one journal record, no backend call.
- **Held, request already open.** A MUTATE call that needs approval, repeated by one caller. The
  first call opens the approval request and every later call reuses it. One journal record.
- **Held, new request.** A MUTATE call with a job id that was not used before, so every call
  opens a new approval request. One journal record.
- **Reference.** The baseline request over one connection that stays open, which is what a
  client that calls the backend itself can do.

## Environment

| Item | Value |
| --- | --- |
| Operating system | Microsoft Windows 11 |
| Processor | Intel(R) Core(TM) Ultra 7 165U, 12 cores, 14 logical processors |
| Memory | 31.4 GiB |
| Disks | SAMSUNG MZVL4512HBLU-00BH1 (SSD, NVMe) |
| Output folder on | C:\ |
| Power | on mains power; Power Scheme GUID: 381b4222-f694-41f0-9685-ff5bb260df2e  (Balanced) |
| Security software reported by the OS | endpoint security active during the run (vendor names withheld) |
| Processor time in use by all programs: before, at the start of each run, after | 57.3 %, 48.1 %, 84.8 %, 68.3 %, 73.4 % |
| JDK | openjdk version "21.0.12.1" 2026-08-18 LTS; OpenJDK Runtime Environment Corretto-21.0.12.12.1 (build 21.0.12.1+12-LTS); OpenJDK 64-Bit Server VM Corretto-21.0.12.12.1 (build 21.0.12.1+12-LTS, mixed mode, sharing) |
| JAVA_TOOL_OPTIONS | -Dlog4j2.formatMsgNoLookups=true |
| Python | CPython 3.13.2 |
| Timer | time.perf_counter_ns, resolution 1e-07 s |
| Gateway jar | `aegis-gateway-2.0.0-SNAPSHOT-all.jar`, 5941509 bytes |
| Gateway jar SHA-256 | `b20c1a7e8cf0162289d4f9e000566d804463911e0860c294cc3aa24c6c316a9e` |
| Gateway jar unchanged at the end | yes |

## Settings

| Setting | Value |
| --- | --- |
| MCP protocol revision | 2026-07-28 (stateless: no initialize, no session) |
| Caller identity | static bearer tokens, made for this invocation, passed by environment variable |
| audit.fsync | true (the default) and false, one gateway process each |
| audit.includeArguments | default (false) |
| State store | default (memory) |
| rateLimits | not set (off) |
| host.limits | not set (off) |
| Argument screening | default (ENFORCE) |
| Policy | built-in rules, no OPA |
| Hooks, TLS, tracing export, audit checkpoints | not configured |
| approval.promoteOnRetry | default (false) |
| Gateway worker threads | default (32) |
| Client | one process per worker, one blocking socket per connection, time.perf_counter_ns around each request |
| Client connections to the gateway | one per worker, kept open for a whole block |
| Samples per case | 2000, split over the workers; 400 for a new approval request |
| Warm-up | 5000 calls of each kind after a gateway start, 200 requests per block |
| Percentiles | nearest rank |
| LiteLLM proxy | version 1.105.0, one block per gateway start, 300 samples |

The exact gateway configuration of both settings is in `latency-result.json` under
`gateway_configuration`.

## Every case, every run

Milliseconds. `n` is the number of measured samples, after the warm-up was discarded.
p99 is not given for fewer than 100 samples.

### audit.fsync on, concurrency 1

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.10 | 2.44 | 3.04 | 3.51 | 5.84 | 2.44 | 0 | yes |
| baseline | 2 | 2000 | 0.96 | 2.29 | 2.81 | 3.30 | 5.22 | 2.27 | 0 | yes |
| baseline | 3 | 2000 | 1.08 | 2.28 | 2.85 | 3.33 | 5.15 | 2.29 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.10 | 0.26 | 0.33 | 0.48 | 1.50 | 0.26 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.13 | 0.29 | 0.37 | 0.67 | 1.61 | 0.30 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.11 | 0.25 | 0.32 | 0.39 | 1.84 | 0.25 | 0 | yes |
| allowed | 1 | 2000 | 5.07 | 9.52 | 10.71 | 13.52 | 30.32 | 9.54 | 0 | yes |
| allowed | 2 | 2000 | 4.89 | 9.53 | 10.64 | 13.35 | 28.93 | 9.38 | 0 | yes |
| allowed | 3 | 2000 | 4.91 | 9.46 | 10.58 | 13.94 | 31.00 | 9.39 | 0 | yes |
| denied | 1 | 2000 | 3.02 | 3.71 | 4.08 | 5.74 | 25.30 | 3.80 | 0 | yes |
| denied | 2 | 2000 | 1.54 | 3.48 | 3.86 | 5.06 | 10.21 | 3.38 | 0 | yes |
| denied | 3 | 2000 | 1.39 | 3.42 | 3.85 | 5.36 | 23.55 | 3.34 | 0 | yes |
| held_repeat | 1 | 2000 | 2.29 | 3.45 | 4.38 | 8.21 | 23.90 | 3.76 | 0 | yes |
| held_repeat | 2 | 2000 | 1.58 | 3.64 | 4.09 | 5.99 | 28.69 | 3.55 | 0 | yes |
| held_repeat | 3 | 2000 | 1.47 | 3.65 | 4.21 | 5.49 | 23.57 | 3.52 | 0 | yes |
| held_new | 1 | 400 | 3.75 | 4.22 | 5.57 | 11.07 | 23.67 | 4.71 | 0 | yes |
| held_new | 2 | 400 | 1.62 | 3.45 | 3.98 | 5.90 | 24.79 | 3.48 | 0 | yes |
| held_new | 3 | 400 | 1.40 | 3.40 | 3.80 | 4.90 | 9.22 | 3.29 | 0 | yes |
| allowed_via_litellm | 1 | 300 | 49.95 | 65.14 | 82.64 | 95.57 | 126.54 | 67.75 | 0 | yes |
| allowed_via_litellm | 2 | 300 | 43.35 | 55.70 | 73.39 | 101.03 | 111.41 | 58.64 | 0 | yes |
| allowed_via_litellm | 3 | 300 | 58.50 | 81.17 | 103.66 | 130.67 | 158.09 | 84.42 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 7.10 | 8.26 | 10.84 | 7.10 | yes |
| 2 | 2000 | 7.27 | 8.36 | 10.73 | 7.11 | yes |
| 3 | 2000 | 7.17 | 8.34 | 11.53 | 7.10 | yes |

### audit.fsync on, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.30 | 3.03 | 4.83 | 7.89 | 11.33 | 3.33 | 0 | yes |
| baseline | 2 | 2000 | 1.47 | 3.76 | 6.50 | 14.45 | 34.59 | 4.36 | 0 | yes |
| baseline | 3 | 2000 | 1.14 | 3.10 | 5.10 | 9.39 | 35.29 | 3.45 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.14 | 0.53 | 1.13 | 2.75 | 4.41 | 0.66 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.17 | 0.41 | 1.07 | 13.58 | 254.37 | 1.18 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.16 | 0.46 | 1.03 | 2.50 | 31.68 | 0.64 | 0 | yes |
| allowed | 1 | 2000 | 6.33 | 27.40 | 41.38 | 82.20 | 94.91 | 27.49 | 0 | yes |
| allowed | 2 | 2000 | 6.13 | 23.97 | 34.34 | 67.07 | 95.58 | 23.52 | 0 | yes |
| allowed | 3 | 2000 | 6.44 | 38.35 | 72.75 | 91.03 | 111.83 | 42.64 | 0 | yes |
| denied | 1 | 2000 | 1.93 | 16.31 | 36.49 | 53.03 | 70.33 | 19.03 | 0 | yes |
| denied | 2 | 2000 | 1.87 | 10.07 | 17.56 | 21.81 | 36.79 | 10.39 | 0 | yes |
| denied | 3 | 2000 | 2.19 | 27.31 | 43.95 | 61.19 | 70.90 | 26.67 | 0 | yes |
| held_repeat | 1 | 2000 | 1.94 | 21.57 | 37.73 | 49.96 | 77.05 | 21.70 | 0 | yes |
| held_repeat | 2 | 2000 | 1.86 | 13.00 | 34.73 | 68.50 | 137.29 | 16.39 | 0 | yes |
| held_repeat | 3 | 2000 | 1.94 | 21.36 | 36.08 | 44.72 | 62.54 | 21.11 | 0 | yes |

### audit.fsync off, concurrency 1

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 2.06 | 3.84 | 4.31 | 4.99 | 6.09 | 3.76 | 0 | yes |
| baseline | 2 | 2000 | 2.14 | 3.67 | 4.36 | 5.00 | 19.65 | 3.69 | 0 | yes |
| baseline | 3 | 2000 | 1.41 | 3.05 | 3.59 | 4.45 | 7.88 | 3.05 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.22 | 0.34 | 0.39 | 0.68 | 9.63 | 0.35 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.16 | 0.36 | 0.42 | 0.78 | 16.66 | 0.37 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.13 | 0.31 | 0.37 | 0.84 | 2.13 | 0.32 | 0 | yes |
| allowed | 1 | 2000 | 3.39 | 5.47 | 6.51 | 7.68 | 12.60 | 5.50 | 0 | yes |
| allowed | 2 | 2000 | 3.49 | 5.13 | 6.45 | 9.05 | 18.35 | 5.29 | 0 | yes |
| allowed | 3 | 2000 | 2.87 | 4.90 | 5.79 | 7.14 | 8.98 | 4.95 | 0 | yes |
| denied | 1 | 2000 | 0.57 | 0.85 | 1.12 | 3.11 | 19.88 | 0.96 | 0 | yes |
| denied | 2 | 2000 | 0.55 | 0.90 | 1.21 | 2.09 | 11.56 | 0.96 | 0 | yes |
| denied | 3 | 2000 | 0.45 | 0.90 | 1.16 | 2.43 | 21.20 | 0.98 | 0 | yes |
| held_repeat | 1 | 2000 | 0.69 | 1.06 | 1.29 | 2.55 | 17.48 | 1.11 | 0 | yes |
| held_repeat | 2 | 2000 | 0.70 | 1.09 | 1.35 | 2.70 | 165.91 | 1.25 | 0 | yes |
| held_repeat | 3 | 2000 | 0.53 | 1.01 | 1.50 | 3.22 | 21.59 | 1.13 | 0 | yes |
| held_new | 1 | 400 | 0.90 | 1.25 | 1.53 | 2.73 | 6.61 | 1.32 | 0 | yes |
| held_new | 2 | 400 | 0.96 | 1.29 | 1.60 | 2.36 | 2.91 | 1.34 | 0 | yes |
| held_new | 3 | 400 | 0.60 | 1.03 | 1.39 | 2.74 | 3.28 | 1.08 | 0 | yes |
| allowed_via_litellm | 1 | 300 | 54.60 | 74.84 | 83.04 | 103.92 | 108.43 | 75.38 | 0 | yes |
| allowed_via_litellm | 2 | 300 | 57.87 | 73.55 | 83.77 | 103.91 | 258.72 | 75.15 | 0 | yes |
| allowed_via_litellm | 3 | 300 | 43.22 | 74.14 | 89.08 | 139.82 | 201.15 | 73.53 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 1.76 | 2.90 | 3.92 | 1.74 | yes |
| 2 | 2000 | 1.48 | 2.81 | 5.54 | 1.60 | yes |
| 3 | 2000 | 1.90 | 2.84 | 3.98 | 1.90 | yes |

### audit.fsync off, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.32 | 3.16 | 4.97 | 8.73 | 39.78 | 3.50 | 0 | yes |
| baseline | 2 | 2000 | 1.38 | 3.22 | 5.22 | 13.57 | 34.66 | 3.71 | 0 | yes |
| baseline | 3 | 2000 | 1.44 | 3.22 | 5.17 | 10.93 | 36.02 | 3.64 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.19 | 0.58 | 1.17 | 2.36 | 9.21 | 0.70 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.15 | 0.54 | 1.16 | 2.97 | 7.09 | 0.68 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.15 | 0.40 | 0.89 | 2.17 | 10.27 | 0.53 | 0 | yes |
| allowed | 1 | 2000 | 2.55 | 6.43 | 11.46 | 21.66 | 220.69 | 7.54 | 0 | yes |
| allowed | 2 | 2000 | 2.95 | 6.21 | 10.66 | 18.19 | 28.98 | 7.01 | 0 | yes |
| allowed | 3 | 2000 | 2.96 | 6.99 | 12.67 | 25.86 | 51.52 | 8.16 | 0 | yes |
| denied | 1 | 2000 | 0.49 | 1.48 | 5.82 | 24.29 | 72.83 | 2.89 | 0 | yes |
| denied | 2 | 2000 | 0.51 | 1.40 | 3.85 | 12.21 | 25.29 | 2.06 | 0 | yes |
| denied | 3 | 2000 | 0.47 | 1.46 | 4.10 | 7.73 | 24.66 | 2.02 | 0 | yes |
| held_repeat | 1 | 2000 | 0.52 | 1.35 | 4.60 | 21.79 | 44.40 | 2.53 | 0 | yes |
| held_repeat | 2 | 2000 | 0.54 | 1.48 | 3.97 | 12.53 | 53.82 | 2.16 | 0 | yes |
| held_repeat | 3 | 2000 | 0.55 | 1.46 | 4.36 | 10.82 | 19.30 | 2.16 | 0 | yes |

## What was checked

- **Every answer.** Each measured response was checked after its timer stopped: the backend's
  exact body for the direct cases, `ALLOWED` with the backend's jobs, `POLICY_DENIED` at step 3,
  and `APPROVAL_REQUIRED` at step 4 with an approval request id. Requests with an unexpected
  answer: 0. A case with one is marked invalid and left out of the headline figures.
- **The journal.** After each gateway stopped, its journal was read and checked with
  `--verify-audit`. Journals that held exactly the calls that were sent (two records per allowed
  call, one per denied or held call, warm-up included) and verified: 6 of 6. Records in total: 245059.
- **The backend.** The stand-in backend counts what reaches it. A block of denied or held calls
  that reached the backend, or any request other than `GET /jobs`, makes the case invalid.
  Backend connections per allowed call, lowest and highest over all blocks: 1.0 and 1.0.
- **Connection reuse.** Calls to the gateway and the keep-alive reference use one connection per
  worker for a whole block. A block in which a worker had to open a second connection is invalid.
  The baseline opens a connection per request when the gateway does, and its timer covers
  connect, send, read and close.
- **Approval requests.** `held_repeat` repeats one call of one caller and must see one request id.
  `held_new` uses 5 callers and 90 new requests per caller per gateway start, below the gateway's
  limit of 100 new requests per caller per hour, and every call must return a new id.
- **Is the fsync real.** At the start of each run, one append of 900 bytes followed by `os.fsync`
  in the output folder took 2.68 (2.58 to 2.94) ms (p50; median, lowest and highest run), and 0.02 (0.02 to 0.03) ms
  without the fsync. The journal's cost per record is in the table "What the fsync costs".
  This shows that the operating system call is made and what it costs here. It cannot show that
  the device keeps the data through a power loss.
- **Cost of a connection.** At the start of each run, opening and closing one loopback
  connection to the backend, with no request, took 2.39 (1.11 to 2.42) ms (p50; median, lowest and highest run).
- **Warm-up.** 5000 calls of each kind after every gateway start, and 200 more requests at the start
  of every block (split over the workers, at least 50 each), were discarded. Median of the last
  third of a block over the median of its first third, lowest and highest over all gateway
  blocks: 0.678 and 1.663.
- **Ports and processes.** Ports 19100, 19101, 19102 were free before the start and free again at the end: yes.
  Every process was stopped by the process id recorded in the result file. Processes tied to
  the benchmark's own process, so that they end with it even when it is killed: yes.

## What this does not measure

- TLS: every listener spoke plain HTTP.
- JWT verification, with or without a remote JWKS: callers used static tokens.
- A durable or shared state store: state was in memory.
- A remote policy engine: policy was the built-in rules, with no OPA call.
- Hooks: none were configured.
- Approval completion: no request was approved, so no approved write was run.
- The Knox host: only the gateway's own host was used.
- Load: there is no throughput figure, no ramp and no long run.

## Get your own number

```
python adopters/benchmarks/latency/bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out <folder>
```

This invocation used: `bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out ..\_rai-e2e\story\latency-work\run-2026-12-12 --litellm ..\_rai-e2e\llmao\venv\Scripts\litellm.exe`.
