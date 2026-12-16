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

- Started 2026-12-12T07:05:59Z, finished 2026-12-12T07:24:25Z (UTC).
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
other programs used between 46.3 % and 86.0 % of the processor time. Work by other programs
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
| Baseline: straight to the backend | 2.95 (2.29 to 3.07) | 4.92 (3.30 to 5.17) | 3.14 (2.11 to 3.83) | 5.69 (3.55 to 7.95) |
| Allowed READ through Aegis | 11.16 (10.08 to 11.53) | 21.82 (20.45 to 27.13) | 5.44 (3.79 to 5.93) | 10.49 (5.67 to 12.08) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 8.21 (7.79 to 8.46) | 17.15 (16.65 to 22.21) | 2.10 (1.68 to 2.30) | 4.12 (2.12 to 4.80) |
| Added by Aegis: median of paired differences | 8.22 (7.80 to 8.45) | n/a | 2.08 (1.67 to 2.24) | n/a |
| Denied by policy, no backend call | 4.27 (3.71 to 4.41) | 8.81 (6.95 to 11.71) | 0.98 (0.49 to 1.09) | 4.04 (1.29 to 4.09) |
| Held, request already open | 4.40 (3.97 to 4.79) | 9.83 (7.94 to 24.77) | 1.24 (0.87 to 1.30) | 3.78 (3.51 to 7.06) |
| Held, new request | 4.67 (3.81 to 4.95) | 9.66 (8.07 to 11.74) | 1.53 (1.18 to 1.58) | 3.59 (2.22 to 5.29) |
| Reference: straight to the backend, connection kept open | 0.38 (0.30 to 0.39) | 0.66 (0.50 to 0.97) | 0.37 (0.23 to 0.39) | 1.07 (0.38 to 1.09) |
| Allowed minus that reference, difference of percentiles | 10.78 (9.78 to 11.13) | 21.17 (19.95 to 26.16) | 5.07 (3.56 to 5.55) | 9.40 (5.29 to 11.01) |

### Concurrency 8

| Figure | fsync on, p50 | fsync on, p99 | fsync off, p50 | fsync off, p99 |
| --- | --- | --- | --- | --- |
| Baseline: straight to the backend | 3.93 (3.12 to 4.19) | 12.21 (11.29 to 24.72) | 3.42 (3.34 to 3.82) | 14.75 (13.81 to 24.09) |
| Allowed READ through Aegis | 46.83 (40.88 to 48.58) | 129.17 (92.56 to 147.68) | 7.34 (5.78 to 7.96) | 31.33 (21.36 to 44.52) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 42.64 (37.76 to 44.65) | 104.45 (81.27 to 135.47) | 3.52 (2.44 to 4.54) | 16.58 (7.55 to 20.43) |
| Denied by policy, no backend call | 30.48 (22.96 to 31.85) | 70.08 (48.06 to 154.36) | 1.84 (1.64 to 2.12) | 46.62 (20.80 to 99.05) |
| Held, request already open | 28.44 (23.33 to 29.92) | 73.16 (44.25 to 74.54) | 1.70 (1.28 to 1.91) | 25.28 (13.66 to 38.65) |
| Reference: straight to the backend, connection kept open | 0.57 (0.50 to 0.57) | 3.46 (2.88 to 3.68) | 0.55 (0.36 to 0.56) | 7.25 (5.87 to 9.61) |
| Allowed minus that reference, difference of percentiles | 46.26 (40.37 to 48.01) | 125.71 (89.68 to 144.00) | 6.78 (5.42 to 7.41) | 21.72 (15.49 to 37.28) |

### What the fsync costs

The same figure with `audit.fsync` on minus with it off, per run, in milliseconds: the p50 of a
case, and the median of the paired differences. An allowed call writes two journal records
(intent and result). A denied or held call writes one.

| Concurrency | Case | on minus off |
| --- | --- | --- |
| 1 | Added by Aegis, median of paired differences | 6.14 (6.13 to 6.21) |
| 1 | Allowed READ through Aegis | 6.09 (5.23 to 6.29) |
| 1 | Denied by policy (POLICY_DENIED) | 3.22 (3.18 to 3.42) |
| 1 | Held (APPROVAL_REQUIRED), request already open | 3.17 (3.10 to 3.48) |
| 1 | Held (APPROVAL_REQUIRED), new request | 3.14 (2.63 to 3.37) |
| 8 | Allowed READ through Aegis | 38.87 (35.10 to 41.24) |
| 8 | Denied by policy (POLICY_DENIED) | 28.84 (20.84 to 30.02) |
| 8 | Held (APPROVAL_REQUIRED), request already open | 26.53 (22.05 to 28.21) |

### Right after a gateway start

The headline figures are from a warm JVM. These are the 5000 calls of each kind that were sent
first after every gateway start and then discarded, at concurrency 1, in milliseconds.

| audit.fsync | Case | First call | p50 of calls 2 to 101 | p50 of the last 100 |
| --- | --- | --- | --- | --- |
| on | Allowed READ through Aegis | 173.85 (137.25 to 187.88) | 17.31 (16.68 to 17.47) | 11.38 (11.13 to 11.95) |
| on | Denied by policy (POLICY_DENIED) | 24.06 (17.76 to 28.69) | 4.94 (4.22 to 5.40) | 4.23 (3.90 to 4.30) |
| on | Held (APPROVAL_REQUIRED), request already open | 29.69 (27.59 to 33.11) | 5.15 (4.70 to 5.17) | 4.29 (3.23 to 4.53) |
| off | Allowed READ through Aegis | 156.05 (97.64 to 176.67) | 10.80 (8.79 to 11.72) | 6.14 (4.77 to 6.42) |
| off | Denied by policy (POLICY_DENIED) | 17.87 (16.23 to 19.80) | 1.58 (1.39 to 1.79) | 1.21 (0.97 to 1.25) |
| off | Held (APPROVAL_REQUIRED), request already open | 25.23 (21.38 to 39.40) | 2.09 (1.75 to 2.13) | 1.20 (0.77 to 1.41) |

### Model gateway flow: a LiteLLM proxy in front

Not run in this invocation (no `--litellm`).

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
| Processor time in use by all programs: before, at the start of each run, after | 46.3 %, 57.3 %, 86.0 %, 85.3 %, 56.9 % |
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
| LiteLLM proxy | not used |

The exact gateway configuration of both settings is in `latency-result.json` under
`gateway_configuration`.

## Every case, every run

Milliseconds. `n` is the number of measured samples, after the warm-up was discarded.
p99 is not given for fewer than 100 samples.

### audit.fsync on, concurrency 1

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.91 | 3.07 | 3.62 | 4.92 | 17.45 | 3.12 | 0 | yes |
| baseline | 2 | 2000 | 1.68 | 2.95 | 3.72 | 5.17 | 8.34 | 3.02 | 0 | yes |
| baseline | 3 | 2000 | 1.21 | 2.29 | 2.77 | 3.30 | 20.40 | 2.32 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.28 | 0.39 | 0.47 | 0.97 | 7.79 | 0.41 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.22 | 0.38 | 0.45 | 0.66 | 2.24 | 0.39 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.13 | 0.30 | 0.37 | 0.50 | 1.95 | 0.30 | 0 | yes |
| allowed | 1 | 2000 | 7.41 | 11.53 | 14.53 | 27.13 | 96.87 | 12.26 | 0 | yes |
| allowed | 2 | 2000 | 8.50 | 11.16 | 12.88 | 21.82 | 170.03 | 11.64 | 0 | yes |
| allowed | 3 | 2000 | 8.18 | 10.08 | 12.15 | 20.45 | 122.72 | 10.78 | 0 | yes |
| denied | 1 | 2000 | 3.08 | 4.41 | 5.78 | 11.71 | 365.62 | 5.06 | 0 | yes |
| denied | 2 | 2000 | 2.85 | 4.27 | 5.32 | 8.81 | 24.98 | 4.53 | 0 | yes |
| denied | 3 | 2000 | 2.69 | 3.71 | 4.15 | 6.95 | 23.76 | 3.86 | 0 | yes |
| held_repeat | 1 | 2000 | 3.50 | 4.40 | 5.36 | 9.83 | 25.51 | 4.69 | 0 | yes |
| held_repeat | 2 | 2000 | 3.63 | 4.79 | 8.11 | 24.77 | 164.81 | 6.12 | 0 | yes |
| held_repeat | 3 | 2000 | 3.01 | 3.97 | 4.53 | 7.94 | 30.65 | 4.15 | 0 | yes |
| held_new | 1 | 400 | 4.00 | 4.67 | 5.52 | 8.07 | 13.46 | 4.89 | 0 | yes |
| held_new | 2 | 400 | 3.92 | 4.95 | 6.71 | 11.74 | 16.58 | 5.39 | 0 | yes |
| held_new | 3 | 400 | 3.23 | 3.81 | 4.33 | 9.66 | 10.99 | 4.02 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 8.45 | 11.42 | 23.96 | 9.14 | yes |
| 2 | 2000 | 8.22 | 9.86 | 18.80 | 8.61 | yes |
| 3 | 2000 | 7.80 | 9.70 | 18.38 | 8.46 | yes |

### audit.fsync on, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.51 | 3.93 | 7.08 | 12.21 | 21.29 | 4.50 | 0 | yes |
| baseline | 2 | 2000 | 1.75 | 4.19 | 8.96 | 24.72 | 45.43 | 5.37 | 0 | yes |
| baseline | 3 | 2000 | 1.29 | 3.12 | 5.72 | 11.29 | 27.85 | 3.69 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.17 | 0.57 | 1.26 | 3.68 | 23.40 | 0.76 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.18 | 0.57 | 1.32 | 3.46 | 20.01 | 0.78 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.16 | 0.50 | 1.23 | 2.88 | 13.18 | 0.67 | 0 | yes |
| allowed | 1 | 2000 | 11.13 | 48.58 | 94.86 | 147.68 | 306.42 | 57.99 | 0 | yes |
| allowed | 2 | 2000 | 9.64 | 46.83 | 89.58 | 129.17 | 312.81 | 55.36 | 0 | yes |
| allowed | 3 | 2000 | 9.99 | 40.88 | 74.38 | 92.56 | 134.84 | 45.61 | 0 | yes |
| denied | 1 | 2000 | 2.01 | 30.48 | 66.13 | 154.36 | 433.09 | 36.27 | 0 | yes |
| denied | 2 | 2000 | 3.15 | 31.85 | 52.97 | 70.08 | 132.38 | 31.89 | 0 | yes |
| denied | 3 | 2000 | 1.95 | 22.96 | 39.01 | 48.06 | 173.97 | 22.99 | 0 | yes |
| held_repeat | 1 | 2000 | 2.59 | 29.92 | 50.31 | 73.16 | 220.01 | 30.36 | 0 | yes |
| held_repeat | 2 | 2000 | 4.06 | 28.44 | 48.52 | 74.54 | 340.17 | 29.33 | 0 | yes |
| held_repeat | 3 | 2000 | 3.78 | 23.33 | 39.10 | 44.25 | 56.70 | 23.75 | 0 | yes |

### audit.fsync off, concurrency 1

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.78 | 3.14 | 4.10 | 5.69 | 10.34 | 3.27 | 0 | yes |
| baseline | 2 | 2000 | 1.96 | 3.83 | 5.17 | 7.95 | 14.09 | 4.01 | 0 | yes |
| baseline | 3 | 2000 | 1.01 | 2.11 | 2.93 | 3.55 | 4.75 | 2.17 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.21 | 0.37 | 0.48 | 1.09 | 13.94 | 0.40 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.23 | 0.39 | 0.49 | 1.07 | 2.76 | 0.42 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.10 | 0.23 | 0.30 | 0.38 | 2.52 | 0.24 | 0 | yes |
| allowed | 1 | 2000 | 3.35 | 5.44 | 7.38 | 10.49 | 24.23 | 5.70 | 0 | yes |
| allowed | 2 | 2000 | 3.49 | 5.93 | 7.99 | 12.08 | 44.29 | 6.26 | 0 | yes |
| allowed | 3 | 2000 | 2.25 | 3.79 | 4.72 | 5.67 | 8.65 | 3.84 | 0 | yes |
| denied | 1 | 2000 | 0.61 | 0.98 | 1.50 | 4.04 | 13.51 | 1.15 | 0 | yes |
| denied | 2 | 2000 | 0.70 | 1.09 | 1.79 | 4.09 | 8.45 | 1.26 | 0 | yes |
| denied | 3 | 2000 | 0.28 | 0.49 | 0.69 | 1.29 | 3.36 | 0.53 | 0 | yes |
| held_repeat | 1 | 2000 | 0.75 | 1.24 | 1.85 | 3.51 | 6.45 | 1.37 | 0 | yes |
| held_repeat | 2 | 2000 | 0.81 | 1.30 | 2.02 | 3.78 | 5.97 | 1.46 | 0 | yes |
| held_repeat | 3 | 2000 | 0.39 | 0.87 | 1.27 | 7.06 | 11.72 | 1.01 | 0 | yes |
| held_new | 1 | 400 | 0.97 | 1.53 | 2.23 | 3.59 | 5.39 | 1.68 | 0 | yes |
| held_new | 2 | 400 | 1.06 | 1.58 | 2.88 | 5.29 | 10.49 | 1.88 | 0 | yes |
| held_new | 3 | 400 | 0.85 | 1.18 | 1.50 | 2.22 | 2.32 | 1.23 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 2.24 | 4.11 | 7.33 | 2.43 | yes |
| 2 | 2000 | 2.08 | 4.36 | 8.13 | 2.25 | yes |
| 3 | 2000 | 1.67 | 2.65 | 3.57 | 1.68 | yes |

### audit.fsync off, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.53 | 3.82 | 7.22 | 14.75 | 43.78 | 4.53 | 0 | yes |
| baseline | 2 | 2000 | 1.35 | 3.42 | 7.69 | 24.09 | 216.45 | 5.19 | 0 | yes |
| baseline | 3 | 2000 | 1.24 | 3.34 | 6.43 | 13.81 | 19.72 | 3.98 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.21 | 0.56 | 1.36 | 9.61 | 135.60 | 1.05 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.17 | 0.55 | 1.44 | 7.25 | 46.05 | 0.95 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.12 | 0.36 | 1.22 | 5.87 | 36.35 | 0.69 | 0 | yes |
| allowed | 1 | 2000 | 2.70 | 7.34 | 14.79 | 31.33 | 61.83 | 8.95 | 0 | yes |
| allowed | 2 | 2000 | 2.96 | 7.96 | 17.90 | 44.52 | 165.05 | 10.55 | 0 | yes |
| allowed | 3 | 2000 | 2.21 | 5.78 | 12.23 | 21.36 | 28.02 | 7.01 | 0 | yes |
| denied | 1 | 2000 | 0.53 | 1.64 | 5.60 | 20.80 | 59.46 | 2.97 | 0 | yes |
| denied | 2 | 2000 | 0.49 | 1.84 | 10.62 | 99.05 | 271.28 | 6.07 | 0 | yes |
| denied | 3 | 2000 | 0.41 | 2.12 | 12.82 | 46.62 | 152.51 | 5.42 | 0 | yes |
| held_repeat | 1 | 2000 | 0.58 | 1.70 | 5.88 | 25.28 | 64.25 | 3.23 | 0 | yes |
| held_repeat | 2 | 2000 | 0.64 | 1.91 | 7.23 | 38.65 | 144.59 | 4.18 | 0 | yes |
| held_repeat | 3 | 2000 | 0.41 | 1.28 | 4.41 | 13.66 | 26.72 | 2.13 | 0 | yes |

## What was checked

- **Every answer.** Each measured response was checked after its timer stopped: the backend's
  exact body for the direct cases, `ALLOWED` with the backend's jobs, `POLICY_DENIED` at step 3,
  and `APPROVAL_REQUIRED` at step 4 with an approval request id. Requests with an unexpected
  answer: 0. A case with one is marked invalid and left out of the headline figures.
- **The journal.** After each gateway stopped, its journal was read and checked with
  `--verify-audit`. Journals that held exactly the calls that were sent (two records per allowed
  call, one per denied or held call, warm-up included) and verified: 6 of 6. Records in total: 242782.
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
  in the output folder took 2.95 (2.88 to 3.13) ms (p50; median, lowest and highest run), and 0.03 (0.03 to 0.03) ms
  without the fsync. The journal's cost per record is in the table "What the fsync costs".
  This shows that the operating system call is made and what it costs here. It cannot show that
  the device keeps the data through a power loss.
- **Cost of a connection.** At the start of each run, opening and closing one loopback
  connection to the backend, with no request, took 2.41 (1.51 to 2.87) ms (p50; median, lowest and highest run).
- **Warm-up.** 5000 calls of each kind after every gateway start, and 200 more requests at the start
  of every block (split over the workers, at least 50 each), were discarded. Median of the last
  third of a block over the median of its first third, lowest and highest over all gateway
  blocks: 0.317 and 1.584.
- **Ports and processes.** Ports 19100, 19101 were free before the start and free again at the end: yes.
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

This invocation used: `bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out ..\_rai-e2e\story\latency-work\third-2026-12-12`.
