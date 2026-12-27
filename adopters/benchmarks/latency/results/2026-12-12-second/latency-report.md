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

- Started 2026-12-12T06:44:34Z, finished 2026-12-12T07:00:56Z (UTC).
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
other programs used between 16.3 % and 85.8 % of the processor time. Work by other programs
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
| Baseline: straight to the backend | 2.82 (2.49 to 3.03) | 3.87 (3.47 to 5.73) | 3.25 (2.98 to 3.72) | 5.51 (4.34 to 6.95) |
| Allowed READ through Aegis | 10.51 (10.01 to 11.26) | 18.04 (16.70 to 18.69) | 5.21 (5.00 to 5.72) | 11.88 (7.02 to 12.46) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 7.69 (7.51 to 8.23) | 13.23 (12.31 to 14.82) | 2.00 (1.75 to 2.23) | 5.50 (2.68 to 6.37) |
| Added by Aegis: median of paired differences | 7.74 (7.49 to 8.17) | n/a | 2.08 (1.84 to 2.18) | n/a |
| Denied by policy, no backend call | 4.01 (3.83 to 4.33) | 8.65 (5.62 to 9.41) | 0.99 (0.93 to 1.02) | 2.94 (1.90 to 3.22) |
| Held, request already open | 4.04 (3.92 to 4.35) | 7.30 (5.49 to 8.82) | 1.21 (1.10 to 1.26) | 3.23 (2.11 to 3.85) |
| Held, new request | 4.41 (4.07 to 4.62) | 8.99 (5.92 to 10.68) | 1.43 (1.28 to 1.51) | 3.37 (2.77 to 9.16) |
| Reference: straight to the backend, connection kept open | 0.34 (0.32 to 0.36) | 0.75 (0.45 to 0.91) | 0.36 (0.34 to 0.37) | 1.10 (0.74 to 2.29) |
| Allowed minus that reference, difference of percentiles | 10.17 (9.69 to 10.90) | 17.13 (16.25 to 17.94) | 4.87 (4.64 to 5.35) | 9.59 (6.28 to 11.36) |

### Concurrency 8

| Figure | fsync on, p50 | fsync on, p99 | fsync off, p50 | fsync off, p99 |
| --- | --- | --- | --- | --- |
| Baseline: straight to the backend | 3.09 (2.94 to 3.74) | 11.20 (8.96 to 23.79) | 3.53 (3.39 to 4.00) | 16.12 (15.31 to 20.67) |
| Allowed READ through Aegis | 42.58 (29.53 to 43.44) | 100.08 (84.93 to 110.71) | 6.88 (6.58 to 7.36) | 30.12 (21.82 to 33.07) |
| Added by Aegis: allowed minus baseline, difference of percentiles | 39.64 (25.79 to 40.35) | 91.13 (61.14 to 99.51) | 3.19 (2.88 to 3.83) | 9.46 (5.70 to 17.76) |
| Denied by policy, no backend call | 22.95 (11.78 to 25.45) | 43.38 (26.57 to 56.12) | 1.56 (1.52 to 1.81) | 13.80 (12.59 to 19.85) |
| Held, request already open | 24.65 (11.91 to 25.82) | 46.08 (28.26 to 55.86) | 1.79 (1.66 to 1.80) | 12.59 (11.16 to 24.91) |
| Reference: straight to the backend, connection kept open | 0.49 (0.41 to 0.53) | 2.20 (2.14 to 6.52) | 0.52 (0.46 to 0.54) | 3.55 (3.21 to 7.69) |
| Allowed minus that reference, difference of percentiles | 42.17 (29.00 to 42.95) | 97.94 (78.41 to 108.51) | 6.34 (6.12 to 6.84) | 25.38 (18.60 to 26.57) |

### What the fsync costs

The same figure with `audit.fsync` on minus with it off, per run, in milliseconds: the p50 of a
case, and the median of the paired differences. An allowed call writes two journal records
(intent and result). A denied or held call writes one.

| Concurrency | Case | on minus off |
| --- | --- | --- |
| 1 | Added by Aegis, median of paired differences | 5.91 (5.41 to 5.99) |
| 1 | Allowed READ through Aegis | 5.50 (4.28 to 6.05) |
| 1 | Denied by policy (POLICY_DENIED) | 3.08 (2.81 to 3.33) |
| 1 | Held (APPROVAL_REQUIRED), request already open | 2.94 (2.66 to 3.14) |
| 1 | Held (APPROVAL_REQUIRED), new request | 3.11 (2.64 to 3.12) |
| 8 | Allowed READ through Aegis | 35.22 (22.66 to 36.86) |
| 8 | Denied by policy (POLICY_DENIED) | 21.43 (9.96 to 23.89) |
| 8 | Held (APPROVAL_REQUIRED), request already open | 22.99 (10.10 to 24.03) |

### Right after a gateway start

The headline figures are from a warm JVM. These are the 5000 calls of each kind that were sent
first after every gateway start and then discarded, at concurrency 1, in milliseconds.

| audit.fsync | Case | First call | p50 of calls 2 to 101 | p50 of the last 100 |
| --- | --- | --- | --- | --- |
| on | Allowed READ through Aegis | 164.00 (91.12 to 274.98) | 14.62 (9.59 to 17.63) | 10.04 (7.72 to 19.93) |
| on | Denied by policy (POLICY_DENIED) | 23.86 (17.61 to 24.28) | 4.48 (3.41 to 5.05) | 4.11 (3.49 to 4.43) |
| on | Held (APPROVAL_REQUIRED), request already open | 29.61 (25.91 to 30.39) | 4.59 (4.43 to 5.22) | 4.30 (3.26 to 4.46) |
| off | Allowed READ through Aegis | 169.89 (97.78 to 202.38) | 10.23 (6.67 to 12.30) | 5.99 (5.71 to 6.12) |
| off | Denied by policy (POLICY_DENIED) | 17.02 (17.00 to 17.41) | 1.54 (1.49 to 1.76) | 1.08 (1.07 to 1.20) |
| off | Held (APPROVAL_REQUIRED), request already open | 32.51 (20.08 to 37.58) | 1.95 (1.83 to 2.05) | 1.15 (1.10 to 1.19) |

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
| Processor time in use by all programs: before, at the start of each run, after | 16.3 %, 33.8 %, 85.8 %, 82.6 %, 85.3 % |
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
| baseline | 1 | 2000 | 1.12 | 2.82 | 3.34 | 3.87 | 5.95 | 2.79 | 0 | yes |
| baseline | 2 | 2000 | 1.32 | 2.49 | 2.90 | 3.47 | 5.85 | 2.50 | 0 | yes |
| baseline | 3 | 2000 | 1.57 | 3.03 | 4.03 | 5.73 | 9.80 | 3.16 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.23 | 0.34 | 0.39 | 0.75 | 2.51 | 0.35 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.13 | 0.32 | 0.37 | 0.45 | 1.65 | 0.31 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.22 | 0.36 | 0.45 | 0.91 | 5.42 | 0.38 | 0 | yes |
| allowed | 1 | 2000 | 7.89 | 10.51 | 12.27 | 18.69 | 190.66 | 10.95 | 0 | yes |
| allowed | 2 | 2000 | 5.58 | 10.01 | 11.10 | 16.70 | 31.62 | 10.02 | 0 | yes |
| allowed | 3 | 2000 | 9.11 | 11.26 | 13.30 | 18.04 | 74.92 | 11.62 | 0 | yes |
| denied | 1 | 2000 | 3.37 | 4.01 | 4.72 | 8.65 | 23.52 | 4.24 | 0 | yes |
| denied | 2 | 2000 | 1.71 | 3.83 | 4.24 | 5.62 | 86.00 | 3.92 | 0 | yes |
| denied | 3 | 2000 | 3.09 | 4.33 | 5.39 | 9.41 | 23.43 | 4.60 | 0 | yes |
| held_repeat | 1 | 2000 | 3.11 | 4.04 | 4.55 | 7.30 | 28.96 | 4.18 | 0 | yes |
| held_repeat | 2 | 2000 | 3.17 | 3.92 | 4.27 | 5.49 | 23.52 | 3.98 | 0 | yes |
| held_repeat | 3 | 2000 | 3.53 | 4.35 | 5.08 | 8.82 | 24.18 | 4.55 | 0 | yes |
| held_new | 1 | 400 | 3.74 | 4.41 | 5.54 | 10.68 | 24.04 | 4.74 | 0 | yes |
| held_new | 2 | 400 | 3.39 | 4.07 | 4.51 | 5.92 | 8.14 | 4.14 | 0 | yes |
| held_new | 3 | 400 | 3.74 | 4.62 | 5.93 | 8.99 | 20.78 | 4.99 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 7.74 | 9.38 | 15.31 | 8.16 | yes |
| 2 | 2000 | 7.49 | 8.70 | 14.16 | 7.51 | yes |
| 3 | 2000 | 8.17 | 10.16 | 14.93 | 8.46 | yes |

### audit.fsync on, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.29 | 3.09 | 4.90 | 11.20 | 33.34 | 3.45 | 0 | yes |
| baseline | 2 | 2000 | 1.22 | 2.94 | 4.79 | 8.96 | 30.70 | 3.29 | 0 | yes |
| baseline | 3 | 2000 | 1.34 | 3.74 | 7.57 | 23.79 | 47.76 | 4.80 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.16 | 0.49 | 1.10 | 2.20 | 6.19 | 0.62 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.15 | 0.41 | 0.88 | 2.14 | 7.75 | 0.52 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.18 | 0.53 | 1.80 | 6.52 | 15.82 | 0.91 | 0 | yes |
| allowed | 1 | 2000 | 9.31 | 43.44 | 83.28 | 110.71 | 290.18 | 50.66 | 0 | yes |
| allowed | 2 | 2000 | 11.22 | 42.58 | 81.97 | 100.08 | 185.68 | 49.74 | 0 | yes |
| allowed | 3 | 2000 | 7.12 | 29.53 | 46.30 | 84.93 | 104.95 | 30.75 | 0 | yes |
| denied | 1 | 2000 | 2.85 | 25.45 | 42.17 | 56.12 | 433.64 | 26.43 | 0 | yes |
| denied | 2 | 2000 | 3.71 | 22.95 | 39.42 | 43.38 | 69.50 | 23.42 | 0 | yes |
| denied | 3 | 2000 | 1.78 | 11.78 | 20.37 | 26.57 | 44.62 | 11.99 | 0 | yes |
| held_repeat | 1 | 2000 | 2.07 | 24.65 | 43.14 | 55.86 | 70.82 | 25.23 | 0 | yes |
| held_repeat | 2 | 2000 | 3.74 | 25.82 | 40.67 | 46.08 | 58.91 | 24.40 | 0 | yes |
| held_repeat | 3 | 2000 | 1.96 | 11.91 | 21.54 | 28.26 | 33.83 | 12.28 | 0 | yes |

### audit.fsync off, concurrency 1

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.78 | 3.25 | 3.66 | 4.34 | 14.83 | 3.21 | 0 | yes |
| baseline | 2 | 2000 | 1.95 | 3.72 | 4.30 | 5.51 | 11.00 | 3.70 | 0 | yes |
| baseline | 3 | 2000 | 1.72 | 2.98 | 4.25 | 6.95 | 20.38 | 3.23 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.27 | 0.36 | 0.41 | 0.74 | 2.13 | 0.37 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.19 | 0.37 | 0.59 | 2.29 | 14.35 | 0.46 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.21 | 0.34 | 0.46 | 1.10 | 2.74 | 0.38 | 0 | yes |
| allowed | 1 | 2000 | 3.32 | 5.00 | 5.91 | 7.02 | 22.52 | 5.05 | 0 | yes |
| allowed | 2 | 2000 | 3.74 | 5.72 | 7.30 | 11.88 | 27.40 | 5.96 | 0 | yes |
| allowed | 3 | 2000 | 3.40 | 5.21 | 6.98 | 12.46 | 26.55 | 5.57 | 0 | yes |
| denied | 1 | 2000 | 0.62 | 0.93 | 1.15 | 1.90 | 11.12 | 0.98 | 0 | yes |
| denied | 2 | 2000 | 0.66 | 1.02 | 1.51 | 2.94 | 13.93 | 1.16 | 0 | yes |
| denied | 3 | 2000 | 0.59 | 0.99 | 1.40 | 3.22 | 41.17 | 1.13 | 0 | yes |
| held_repeat | 1 | 2000 | 0.62 | 1.10 | 1.41 | 2.11 | 11.44 | 1.16 | 0 | yes |
| held_repeat | 2 | 2000 | 0.69 | 1.26 | 1.78 | 3.23 | 20.12 | 1.38 | 0 | yes |
| held_repeat | 3 | 2000 | 0.80 | 1.21 | 1.76 | 3.85 | 10.68 | 1.36 | 0 | yes |
| held_new | 1 | 400 | 0.83 | 1.28 | 1.57 | 2.77 | 4.16 | 1.33 | 0 | yes |
| held_new | 2 | 400 | 0.91 | 1.43 | 2.01 | 3.37 | 16.53 | 1.57 | 0 | yes |
| held_new | 3 | 400 | 0.89 | 1.51 | 2.82 | 9.16 | 14.57 | 1.96 | 0 | yes |

Paired differences (allowed minus baseline, request by request; these are percentiles of
differences):

| Run | pairs | median | p90 | p99 | mean | valid |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2000 | 1.84 | 2.80 | 3.83 | 1.84 | yes |
| 2 | 2000 | 2.08 | 3.59 | 7.62 | 2.26 | yes |
| 3 | 2000 | 2.18 | 3.89 | 9.11 | 2.34 | yes |

### audit.fsync off, concurrency 8

| Case | Run | n | min | p50 | p90 | p99 | max | mean | errors | valid |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 1 | 2000 | 1.36 | 3.39 | 6.11 | 16.12 | 142.37 | 4.34 | 0 | yes |
| baseline | 2 | 2000 | 1.34 | 3.53 | 6.79 | 20.67 | 91.91 | 4.50 | 0 | yes |
| baseline | 3 | 2000 | 1.69 | 4.00 | 6.70 | 15.31 | 68.60 | 4.68 | 0 | yes |
| direct_keepalive | 1 | 2000 | 0.16 | 0.46 | 1.15 | 3.21 | 15.78 | 0.65 | 0 | yes |
| direct_keepalive | 2 | 2000 | 0.16 | 0.52 | 1.21 | 3.55 | 42.57 | 0.74 | 0 | yes |
| direct_keepalive | 3 | 2000 | 0.16 | 0.54 | 1.48 | 7.69 | 189.99 | 1.12 | 0 | yes |
| allowed | 1 | 2000 | 2.83 | 6.58 | 11.50 | 21.82 | 93.29 | 7.58 | 0 | yes |
| allowed | 2 | 2000 | 2.64 | 7.36 | 14.60 | 30.12 | 58.51 | 8.79 | 0 | yes |
| allowed | 3 | 2000 | 2.87 | 6.88 | 14.88 | 33.07 | 108.95 | 8.73 | 0 | yes |
| denied | 1 | 2000 | 0.52 | 1.56 | 4.95 | 13.80 | 43.96 | 2.37 | 0 | yes |
| denied | 2 | 2000 | 0.43 | 1.52 | 4.13 | 12.59 | 35.31 | 2.25 | 0 | yes |
| denied | 3 | 2000 | 0.48 | 1.81 | 5.82 | 19.85 | 54.37 | 2.94 | 0 | yes |
| held_repeat | 1 | 2000 | 0.56 | 1.66 | 5.21 | 24.91 | 52.26 | 2.92 | 0 | yes |
| held_repeat | 2 | 2000 | 0.62 | 1.79 | 5.05 | 11.16 | 20.26 | 2.55 | 0 | yes |
| held_repeat | 3 | 2000 | 0.64 | 1.80 | 5.63 | 12.59 | 45.94 | 2.73 | 0 | yes |

## What was checked

- **Every answer.** Each measured response was checked after its timer stopped: the backend's
  exact body for the direct cases, `ALLOWED` with the backend's jobs, `POLICY_DENIED` at step 3,
  and `APPROVAL_REQUIRED` at step 4 with an approval request id. Requests with an unexpected
  answer: 0. A case with one is marked invalid and left out of the headline figures.
- **The journal.** After each gateway stopped, its journal was read and checked with
  `--verify-audit`. Journals that held exactly the calls that were sent (two records per allowed
  call, one per denied or held call, warm-up included) and verified: 6 of 6. Records in total: 243377.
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
  in the output folder took 1.17 (0.93 to 2.99) ms (p50; median, lowest and highest run), and 0.02 (0.02 to 0.03) ms
  without the fsync. The journal's cost per record is in the table "What the fsync costs".
  This shows that the operating system call is made and what it costs here. It cannot show that
  the device keeps the data through a power loss.
- **Cost of a connection.** At the start of each run, opening and closing one loopback
  connection to the backend, with no request, took 2.40 (1.03 to 2.71) ms (p50; median, lowest and highest run).
- **Warm-up.** 5000 calls of each kind after every gateway start, and 200 more requests at the start
  of every block (split over the workers, at least 50 each), were discarded. Median of the last
  third of a block over the median of its first third, lowest and highest over all gateway
  blocks: 0.323 and 1.899.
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

This invocation used: `bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out ..\_rai-e2e\story\latency-work\confirm-2026-12-12`.
