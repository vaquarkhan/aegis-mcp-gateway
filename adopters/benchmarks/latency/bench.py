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
"""Latency benchmark of the Aegis action path: how much time does the gateway add to a tool call?

It starts a stand-in backend (stub_backend.py) and the gateway jar on 127.0.0.1, measures, stops
everything it started and writes three files to the output folder:

    latency-result.json     environment, settings, statistics per case and per run, checks
    latency-samples.json    every measured sample, in nanoseconds
    latency-report.md       the same figures as tables, with what was checked

Cases, each with audit.fsync on (the gateway's default) and off, at every concurrency level:

    baseline          the HTTP request the gateway makes to the backend, replayed straight to the
                      backend the way the gateway sends it
    allowed           a READ call through the gateway that is allowed. At concurrency 1 it
                      alternates with the baseline in one loop, which also gives the difference
                      request by request
    direct_keepalive  the baseline request over one connection that stays open (a reference)
    denied            a READ call that policy denies (POLICY_DENIED), no backend involved
    held_repeat       a write call that is held (APPROVAL_REQUIRED) and reuses its open request
    held_new          a write call that is held and opens a new approval request (concurrency 1)
    allowed_via_litellm   only with --litellm: the allowed READ sent to a LiteLLM proxy that has
                      the gateway registered as an MCP server (concurrency 1, reported apart)

Usage (Python 3.10 or newer, standard library only; Java 17 or newer on the PATH or in --java):

    python bench.py --jar <path>/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out <folder>

README.md in this folder explains every argument and how to read the output.

Exit code 0 when every case is valid, 1 when a case is invalid or the jar changed during the
invocation, 2 on a setup problem.
"""

import argparse
import ctypes
import datetime
import gc
import hashlib
import http.client
import json
import math
import multiprocessing
import multiprocessing.connection
import os
import pathlib
import platform
import queue
import secrets
import shutil
import socket
import statistics
import subprocess
import sys
import tempfile
import threading
import time

HERE = pathlib.Path(__file__).resolve().parent
PROTOCOL = "2026-07-28"
META_VERSION = "io.modelcontextprotocol/protocolVersion"
DECISION = "io.github.vaquarkhan.aegis/decision"
READ_TOOL = "bench_list_jobs"
WRITE_TOOL = "bench_stop_job"
# What stub_backend.py answers to GET /jobs.
JOBS = {"jobs": [{"id": "job-1", "state": "RUNNING"}, {"id": "job-2", "state": "RUNNING"}]}
JOBS_BYTES = json.dumps(JOBS, separators=(",", ":")).encode("utf-8")

# The gateway lets one caller open 100 new approval requests an hour. Above that it still answers
# APPROVAL_REQUIRED, with another reason and no request id. The held_new case stays below the
# limit: NEW_CALLERS callers, each opening NEW_PER_CALLER new requests per gateway start.
APPROVAL_LIMIT_PER_CALLER_PER_HOUR = 100
NEW_CALLERS = 5
NEW_PER_CALLER = 90
NEW_WARMUP = 50

# A JVM compiles the code it runs most while it is running, on threads of its own. On a small
# machine those threads take a processor from the thread that answers a request, and that call
# is slow by several milliseconds. After the warm-up calls the benchmark therefore keeps sending
# rounds of SETTLE_CALLS calls of each kind until the compiler threads of the gateway used less
# than SETTLE_QUIET of one processor in SETTLE_ROUNDS rounds in a row.
SETTLE_CALLS = 1000
SETTLE_QUIET = 0.01
SETTLE_ROUNDS = 3

SECRET_NAMES = (
    ["BENCH_APPROVAL_KEY", "BENCH_READER_TOKEN", "BENCH_OUTSIDER_TOKEN", "BENCH_WRITER_TOKEN"]
    + ["BENCH_WRITER_NEW_%d_TOKEN" % n for n in range(1, NEW_CALLERS + 1)]
    + ["BENCH_PROXY_TOKEN"]
)
# The optional model gateway block is bound to the one LiteLLM version it was written against.
TESTED_LITELLM = "1.105.0"
PROXY_WARMUP = 50
CASES = ["baseline", "direct_keepalive", "allowed", "denied", "held_repeat", "held_new"]
ALL_CASES = CASES + ["allowed_via_litellm"]
CASE_TITLES = {
    "baseline": "Baseline: the gateway's backend request, sent straight to the backend",
    "direct_keepalive": "Reference: the same request over a connection that stays open",
    "allowed": "Allowed READ through Aegis",
    "denied": "Denied by policy (POLICY_DENIED)",
    "held_repeat": "Held (APPROVAL_REQUIRED), request already open",
    "held_new": "Held (APPROVAL_REQUIRED), new request",
}
NO_WINDOW = 0x08000000 if os.name == "nt" else 0


class SetupError(Exception):
    """The environment is not usable; nothing was measured."""


# --------------------------------------------------------------------------- the client


class Wire:
    """One HTTP/1.1 connection over a blocking socket. Every measured request uses this class.

    The socket has no Python timeout on purpose. A Python timeout makes the socket non-blocking
    and puts a select() before every operation; on the Windows machine this was written on that
    gave some new connections an extra 15 to 25 ms that belongs to the client, not to the server.
    A request that never returns is ended by the deadline of its block instead.
    """

    def __init__(self, port):
        self.address = ("127.0.0.1", port)
        self.sock = None
        self.buffered = b""
        self.connects = 0

    def connect(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.connect(self.address)
        self.sock = sock
        self.buffered = b""
        self.connects += 1

    def close(self):
        if self.sock is not None:
            try:
                self.sock.close()
            finally:
                self.sock = None

    def _more(self):
        chunk = self.sock.recv(65536)
        if not chunk:
            raise ConnectionError("the server closed the connection inside a response")
        self.buffered += chunk

    def _line(self):
        while b"\r\n" not in self.buffered:
            self._more()
        line, _, self.buffered = self.buffered.partition(b"\r\n")
        return line

    def _take(self, count):
        while len(self.buffered) < count:
            self._more()
        data, self.buffered = self.buffered[:count], self.buffered[count:]
        return data

    def exchange(self, request):
        """Sends one request in one write and reads one response. Returns (status, headers, body)."""
        self.sock.sendall(request)
        while b"\r\n\r\n" not in self.buffered:
            self._more()
        head, _, self.buffered = self.buffered.partition(b"\r\n\r\n")
        lines = head.split(b"\r\n")
        status = int(lines[0].split(b" ", 2)[1])
        headers = {}
        for line in lines[1:]:
            name, _, value = line.partition(b":")
            headers[name.strip().lower().decode("ascii")] = value.strip().decode("iso-8859-1")
        if "chunked" in headers.get("transfer-encoding", "").lower():
            parts = []
            while True:
                size = int(self._line().split(b";")[0], 16)
                if size == 0:
                    while self._line():  # trailers, then the empty line
                        pass
                    break
                parts.append(self._take(size))
                self._take(2)
            body = b"".join(parts)
        elif "content-length" in headers:
            body = self._take(int(headers["content-length"]))
        else:
            parts = [self.buffered]
            self.buffered = b""
            while True:
                chunk = self.sock.recv(65536)
                if not chunk:
                    break
                parts.append(chunk)
            body = b"".join(parts)
        return status, headers, body


def mcp_request(port, token, tool, arguments):
    """The bytes of one stateless MCP tools/call (revision 2026-07-28) for the gateway."""
    body = json.dumps(
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {"name": tool, "arguments": arguments, "_meta": {META_VERSION: PROTOCOL}},
        },
        separators=(",", ":"),
    ).encode("utf-8")
    head = (
        "POST /mcp HTTP/1.1\r\n"
        "Host: 127.0.0.1:%d\r\n"
        "Authorization: Bearer %s\r\n"
        "Content-Type: application/json\r\n"
        "Accept: application/json\r\n"
        "MCP-Protocol-Version: %s\r\n"
        "Mcp-Method: tools/call\r\n"
        "Mcp-Name: %s\r\n"
        "Content-Length: %d\r\n\r\n" % (port, token, PROTOCOL, tool, len(body))
    ).encode("ascii")
    return head + body


def decision_of(body):
    message = json.loads(body)
    result = message.get("result") or {}
    return result, (result.get("_meta") or {}).get(DECISION) or {}


def check_backend(status, headers, body):
    if status != 200 or body != JOBS_BYTES:
        return "backend answered HTTP %d %r" % (status, body[:120])
    return None


def check_allowed(status, headers, body):
    result, decision = decision_of(body)
    if (
        status != 200
        or decision.get("outcome") != "ALLOWED"
        or result.get("isError") is not False
        or result.get("structuredContent") != JOBS
    ):
        return "expected ALLOWED with the backend's jobs, got HTTP %d %r" % (status, body[:300])
    return None


def check_denied(status, headers, body):
    result, decision = decision_of(body)
    if (
        status != 200
        or decision.get("code") != "POLICY_DENIED"
        or decision.get("step") != 3
        or result.get("isError") is not True
    ):
        return "expected POLICY_DENIED at step 3, got HTTP %d %r" % (status, body[:300])
    return None


def check_held(status, headers, body):
    """Returns (error, approval request id). The id tells a held call from an over-limit answer."""
    result, decision = decision_of(body)
    request_id = decision.get("approvalRequestId")
    if (
        status != 200
        or decision.get("code") != "APPROVAL_REQUIRED"
        or decision.get("step") != 4
        or result.get("isError") is not True
        or not str(request_id or "").startswith("apr_")
    ):
        return "expected APPROVAL_REQUIRED with a request id, got HTTP %d %r" % (status, body[:300]), None
    return None, request_id


def check_via_proxy(status, headers, body):
    """The LiteLLM proxy answers as an event stream: the last data line holds the message."""
    message = None
    for line in body.decode("utf-8", "replace").splitlines():
        if line.startswith("data:"):
            message = line[5:].strip()
    if message is None:
        return "expected an event stream from the proxy, got HTTP %d %r" % (status, body[:300])
    return check_allowed(status, headers, message)


class Leg:
    """One kind of request a worker sends: where, how it connects, what it expects."""

    def __init__(self, spec, worker):
        self.kind = spec["kind"]
        self.persistent = spec["persistent"]
        self.request = spec.get("request")
        self.tokens = spec.get("tokens")
        self.port = spec["port"]
        self.worker = worker
        self.wire = Wire(self.port)
        self.sent = 0
        self.errors = 0
        self.examples = []
        self.ids = set()
        self.id_count = 0

    def build(self, i):
        # held_new: a job id nobody asked about before, so the call opens a new approval request.
        token = self.tokens[i % len(self.tokens)]
        return mcp_request(self.port, token, WRITE_TOOL, {"jobId": "new-%d-%d" % (self.worker, i)})

    def once(self, i):
        """One request. Returns nanoseconds, or None when the request failed."""
        request = self.request if self.request is not None else self.build(i)
        wire = self.wire
        self.sent += 1
        try:
            if self.persistent:
                start = time.perf_counter_ns()
                status, headers, body = wire.exchange(request)
                elapsed = time.perf_counter_ns() - start
            else:
                # The sequence the gateway performs for one backend call: connect, send, read,
                # close. All four are inside the timer.
                start = time.perf_counter_ns()
                wire.connect()
                status, headers, body = wire.exchange(request)
                wire.close()
                elapsed = time.perf_counter_ns() - start
            error = None
            if self.persistent and "close" in headers.get("connection", "").lower():
                error = "the server closed a connection that was meant to stay open"
            elif self.kind in ("baseline", "direct_keepalive"):
                error = check_backend(status, headers, body)
            elif self.kind == "allowed":
                error = check_allowed(status, headers, body)
            elif self.kind == "allowed_via_litellm":
                error = check_via_proxy(status, headers, body)
            elif self.kind == "denied":
                error = check_denied(status, headers, body)
            else:
                error, request_id = check_held(status, headers, body)
                if request_id:
                    self.ids.add(request_id)
                    self.id_count += 1
        except (OSError, ValueError, IndexError, AttributeError, TypeError) as e:
            error = "%s: %s" % (type(e).__name__, e)
            elapsed = None
            wire.close()
            if self.persistent:
                try:
                    wire.connect()
                except OSError:
                    pass
        if error:
            self.errors += 1
            if len(self.examples) < 3:
                self.examples.append(error)
            return None
        return elapsed


def end_with_parent():
    """Ends this worker process when the process that started it is gone.

    A worker whose coordinator was killed can otherwise wait for ever for an answer from it. The
    thread sleeps in one operating system wait and takes no part in the measurement.
    """
    parent = multiprocessing.parent_process()
    if parent is None:
        return

    def watch():
        multiprocessing.connection.wait([parent.sentinel])
        os._exit(3)

    threading.Thread(target=watch, name="parent-watch", daemon=True).start()


def worker_main(spec, worker, barrier, done, stop, results):
    """One worker process: its own connections, warm-up, measured requests, then cool-down."""
    report = {"worker": worker, "fatal": None}
    end_with_parent()
    try:
        legs = [Leg(leg, worker) for leg in spec["legs"]]
        for leg in legs:
            if leg.persistent:
                leg.wire.connect()
        warmup, total = spec["warmup"], spec["warmup"] + spec["samples"]
        samples = [[] for _ in legs]
        forward = list(range(len(legs)))
        backward = forward[::-1]
        gc.disable()
        barrier.wait(120)
        i = 0
        while True:
            if i >= total:
                if i == total:
                    done.set()
                # Keep the load on until every worker has its samples, so the last measured
                # requests of a slow worker still see the full concurrency.
                if not spec["cooldown"] or stop.is_set():
                    break
            if sum(leg.errors for leg in legs) > 50:
                raise RuntimeError("more than 50 failed requests, giving up")
            # With two legs (the paired block) the order alternates, so neither always goes first.
            for n in (backward if i % 2 else forward):
                elapsed = legs[n].once(i)
                if warmup <= i < total and elapsed is not None:
                    samples[n].append(elapsed)
            i += 1
        report["legs"] = [
            {
                "kind": leg.kind,
                "samples": samples[n],
                "sent": leg.sent,
                "errors": leg.errors,
                "examples": leg.examples,
                "connects": leg.wire.connects,
                "ids": sorted(leg.ids)[:3],
                "distinct_ids": len(leg.ids),
                "id_count": leg.id_count,
            }
            for n, leg in enumerate(legs)
        ]
        for leg in legs:
            leg.wire.close()
    except Exception as e:  # noqa: BLE001 (the coordinator must always get an answer)
        report["fatal"] = "%s: %s" % (type(e).__name__, e)
        barrier.abort()
    finally:
        done.set()
        results.put(report)


def run_block(ctx, legs, concurrency, warmup, samples, timeout):
    """Runs one block with `concurrency` worker processes. Returns the workers' reports."""
    barrier = ctx.Barrier(concurrency)
    stop = ctx.Event()
    results = ctx.Queue()
    spec = {"legs": legs, "warmup": warmup, "samples": samples, "cooldown": concurrency > 1}
    workers = []
    for n in range(concurrency):
        done = ctx.Event()
        process = ctx.Process(target=worker_main, args=(spec, n, barrier, done, stop, results))
        process.start()
        workers.append((process, done))
    deadline = time.monotonic() + timeout
    reports, problem = [], None
    try:
        for process, done in workers:
            while not done.wait(0.5):
                if not process.is_alive() or time.monotonic() > deadline:
                    break
        stop.set()
        for _ in workers:
            try:
                reports.append(results.get(timeout=max(1.0, deadline - time.monotonic())))
            except queue.Empty:
                problem = "a worker did not report within %d s" % timeout
                break
    finally:
        stop.set()
        for process, _ in workers:
            process.join(5)
            if process.is_alive():
                process.terminate()
                process.join(5)
    for report in reports:
        if report.get("fatal"):
            problem = problem or ("worker %d: %s" % (report["worker"], report["fatal"]))
    return sorted(reports, key=lambda r: r["worker"]), problem


# --------------------------------------------------------------------------- statistics


def ms(nanoseconds):
    return round(nanoseconds / 1e6, 3)


def percentile(ordered, q):
    """Nearest rank: the smallest sample with at least q of the samples at or below it."""
    return ordered[max(1, math.ceil(q * len(ordered))) - 1]


def summarize(samples):
    """n, min, p50, p90, p99, max and mean in milliseconds. p99 needs at least 100 samples."""
    ordered = sorted(samples)
    n = len(ordered)
    if n == 0:
        return {"n": 0}
    return {
        "n": n,
        "min_ms": ms(ordered[0]),
        "p50_ms": ms(percentile(ordered, 0.50)),
        "p90_ms": ms(percentile(ordered, 0.90)),
        "p99_ms": ms(percentile(ordered, 0.99)) if n >= 100 else None,
        "max_ms": ms(ordered[-1]),
        "mean_ms": ms(sum(ordered) / n),
    }


def drift(samples):
    """Median of the last third over the median of the first third of one worker's samples."""
    third = len(samples) // 3
    if third < 20:
        return None
    return round(statistics.median(samples[-third:]) / statistics.median(samples[:third]), 3)


def spread(values):
    """Median, lowest and highest of one figure over the runs."""
    values = [v for v in values if v is not None]
    if not values:
        return None
    return {
        "median": round(statistics.median(values), 3),
        "min": round(min(values), 3),
        "max": round(max(values), 3),
        "runs": values,
    }


# --------------------------------------------------------------------------- processes and ports


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.5)
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            return False
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        try:
            probe.bind(("127.0.0.1", port))
        except OSError:
            return False
    return True


def setup_get(port, path, timeout=3.0):
    """A plain GET for set-up and checks. Never used for a measured request."""
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        connection.request("GET", path)
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def start(command, cwd, env, log):
    with open(log, "wb") as sink:
        return subprocess.Popen(
            command, cwd=str(cwd), env=env, stdout=sink, stderr=subprocess.STDOUT,
            stdin=subprocess.DEVNULL, creationflags=NO_WINDOW,
        )


def wait_ready(port, path, process, what, log, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise SetupError("%s exited during start-up; see %s" % (what, log))
        try:
            if setup_get(port, path)[0] == 200:
                return
        except OSError:
            pass
        time.sleep(0.2)
    raise SetupError("%s did not answer on port %d within %d s; see %s" % (what, port, seconds, log))


def stop_process(process):
    """Ends a process this script started, by its process id."""
    if process is None or process.poll() is not None:
        return
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False,
        )
    else:
        process.terminate()
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=15)


def wait_free(ports, seconds=15):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if all(port_is_free(port) for port in ports):
            return True
        time.sleep(0.3)
    return False


def end_children_with_this_process():
    """On Windows, makes every process started from here end when this process ends.

    This process joins a job object that ends its members when its last handle closes. The only
    handle is held here, so it closes when this process ends, also when it is killed. Processes
    started afterwards are members of the job. Returns True when that is in place. On other
    systems, and when Windows refuses, it returns False: a benchmark that is killed can then
    leave the gateway and the backend running (a benchmark that ends by itself, or is
    interrupted from the keyboard, stops them in every case).
    """
    if os.name != "nt":
        return False
    try:
        class Basic(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_int64), ("PerJobUserTimeLimit", ctypes.c_int64),
                ("LimitFlags", ctypes.c_uint32), ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", ctypes.c_uint32),
                ("Affinity", ctypes.c_size_t), ("PriorityClass", ctypes.c_uint32),
                ("SchedulingClass", ctypes.c_uint32),
            ]

        class Extended(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", Basic), ("IoInfo", ctypes.c_uint64 * 6),
                ("ProcessMemoryLimit", ctypes.c_size_t), ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t), ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateJobObjectW.restype = ctypes.c_void_p
        kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p]
        kernel32.SetInformationJobObject.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p, ctypes.c_uint32]
        kernel32.AssignProcessToJobObject.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
        kernel32.GetCurrentProcess.restype = ctypes.c_void_p
        job = kernel32.CreateJobObjectW(None, None)
        if not job:
            return False
        limits = Extended()
        limits.BasicLimitInformation.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        # 9 is JobObjectExtendedLimitInformation.
        if not kernel32.SetInformationJobObject(job, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
            return False
        return bool(kernel32.AssignProcessToJobObject(job, kernel32.GetCurrentProcess()))
    except (OSError, AttributeError, TypeError, ValueError):
        return False


# --------------------------------------------------------------------------- the environment


def utc_now():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def cpu_busy_percent(seconds=1.0):
    """Share of processor time that was not idle over a short interval, for the whole machine."""
    try:
        if os.name == "nt":
            class FileTime(ctypes.Structure):
                _fields_ = [("low", ctypes.c_uint32), ("high", ctypes.c_uint32)]

            def read():
                times = [FileTime(), FileTime(), FileTime()]
                ctypes.windll.kernel32.GetSystemTimes(*[ctypes.byref(t) for t in times])
                return [(t.high << 32) | t.low for t in times]

            before = read()
            time.sleep(seconds)
            after = read()
            idle = after[0] - before[0]
            total = (after[1] - before[1]) + (after[2] - before[2])  # kernel time includes idle
        else:
            def read():
                with open("/proc/stat", encoding="ascii") as f:
                    return [int(x) for x in f.readline().split()[1:]]

            before = read()
            time.sleep(seconds)
            after = read()
            delta = [b - a for a, b in zip(before, after)]
            idle, total = delta[3] + delta[4], sum(delta)
        return round(100.0 * (1.0 - idle / total), 1) if total > 0 else None
    except (OSError, AttributeError, ValueError, IndexError):
        return None


def jit_cpu_ns(pid):
    """Processor time, in nanoseconds, that the JIT compiler threads of a JVM have used so far.

    Read from /proc, so Linux only. None where it cannot be told: another operating system, a
    --java that is a wrapper which does not become the JVM, a JVM that names its threads another
    way.
    """
    total, found = 0, False
    try:
        threads = os.listdir("/proc/%d/task" % pid)
    except OSError:
        return None
    for thread in threads:
        try:
            with open("/proc/%d/task/%s/comm" % (pid, thread), encoding="ascii", errors="replace") as f:
                if "CompilerThre" not in f.read():
                    continue
            with open("/proc/%d/task/%s/schedstat" % (pid, thread), encoding="ascii") as f:
                total += int(f.read().split()[0])
            found = True
        except (OSError, ValueError, IndexError):
            continue
    return total if found else None


WINDOWS_FACTS = (
    "$ErrorActionPreference='SilentlyContinue';"
    "$cpu=Get-CimInstance Win32_Processor|Select-Object -First 1 Name,NumberOfCores,NumberOfLogicalProcessors;"
    "$os=Get-CimInstance Win32_OperatingSystem|Select-Object Caption,Version,BuildNumber,OSArchitecture,TotalVisibleMemorySize;"
    "$disks=@(Get-PhysicalDisk|Select-Object FriendlyName,MediaType,BusType);"
    "$battery=Get-CimInstance Win32_Battery|Select-Object -First 1 BatteryStatus;"
    "$security=@(Get-CimInstance -Namespace root/SecurityCenter2 -ClassName AntiVirusProduct|ForEach-Object{$_.displayName});"
    "$plan=(powercfg /getactivescheme|Out-String).Trim();"
    "[pscustomobject]@{cpu=$cpu;os=$os;disks=$disks;battery=$battery;security=$security;plan=$plan}"
    "|ConvertTo-Json -Depth 4 -Compress"
)


def machine_facts(out_dir):
    """Operating system, processor, memory and disk, as far as they can be told."""
    facts = {
        "os": platform.platform(),
        "os_version": platform.version(),
        "architecture": platform.machine(),
        "cpu_model": platform.processor() or "not determined",
        "physical_cores": "not determined",
        "logical_processors": os.cpu_count(),
        "ram_gib": "not determined",
        "disks": "not determined",
        "output_folder_drive": pathlib.Path(out_dir).resolve().anchor,
        "power": "not determined",
        "security_software": "not determined",
        "python": "%s %s" % (platform.python_implementation(), platform.python_version()),
        "timer": "time.perf_counter_ns, resolution %.0e s" % time.get_clock_info("perf_counter").resolution,
    }
    if os.name == "nt":
        try:
            done = subprocess.run(
                ["powershell", "-NoProfile", "-NonInteractive", "-Command", WINDOWS_FACTS],
                capture_output=True, text=True, timeout=90, check=False, creationflags=NO_WINDOW,
            )
            data = json.loads(done.stdout)
            cpu, system = data.get("cpu") or {}, data.get("os") or {}
            facts["os"] = "%s, version %s" % (system.get("Caption"), system.get("Version"))
            facts["cpu_model"] = str(cpu.get("Name") or "").strip() or facts["cpu_model"]
            facts["physical_cores"] = cpu.get("NumberOfCores")
            facts["logical_processors"] = cpu.get("NumberOfLogicalProcessors")
            facts["ram_gib"] = round(int(system.get("TotalVisibleMemorySize")) / 1048576.0, 1)
            facts["disks"] = [
                "%s (%s, %s)" % (d.get("FriendlyName"), d.get("MediaType"), d.get("BusType"))
                for d in data.get("disks") or []
            ] or "not determined"
            status = (data.get("battery") or {}).get("BatteryStatus")
            supply = {None: "no battery reported", 2: "on mains power"}.get(status, "on battery")
            facts["power"] = "%s; %s" % (supply, data.get("plan") or "power plan not determined")
            facts["security_software"] = data.get("security") or "none reported"
        except (OSError, ValueError, TypeError, subprocess.SubprocessError):
            pass
    else:
        try:
            with open("/proc/cpuinfo", encoding="utf-8") as f:
                models = [line.split(":", 1)[1].strip() for line in f if line.startswith("model name")]
            if models:
                facts["cpu_model"] = models[0]
            with open("/proc/meminfo", encoding="ascii") as f:
                facts["ram_gib"] = round(int(f.readline().split()[1]) / 1048576.0, 1)
        except (OSError, ValueError, IndexError):
            pass
    return facts


def java_version(java):
    try:
        done = subprocess.run(
            [java, "-version"], capture_output=True, text=True, timeout=60, check=False,
            creationflags=NO_WINDOW,
        )
    except OSError as e:
        raise SetupError("cannot run %s: %s" % (java, e)) from e
    lines = [x.strip() for x in (done.stderr + done.stdout).splitlines() if x.strip()]
    lines = [x for x in lines if not x.startswith("Picked up")]
    if done.returncode != 0 or not lines:
        raise SetupError("%s -version failed" % java)
    return lines


def fsync_probe(folder, count=200):
    """What one small append costs in this folder with and without forcing it to the disk.

    It is a yardstick for the journal figures, measured with os.fsync in this process. It cannot
    tell whether the device itself honours the flush.
    """
    path = pathlib.Path(folder) / "fsync-probe.tmp"
    line = b"x" * 899 + b"\n"  # about the size of one journal record
    forced, plain = [], []
    with open(path, "ab", buffering=0) as f:
        fd = f.fileno()
        for _ in range(count):
            begin = time.perf_counter_ns()
            os.write(fd, line)
            os.fsync(fd)
            forced.append(time.perf_counter_ns() - begin)
        for _ in range(count):
            begin = time.perf_counter_ns()
            os.write(fd, line)
            plain.append(time.perf_counter_ns() - begin)
    path.unlink()
    forced.sort()
    plain.sort()
    return {
        "appends": count,
        "bytes_per_append": len(line),
        "append_and_fsync_p50_ms": ms(percentile(forced, 0.5)),
        "append_and_fsync_p90_ms": ms(percentile(forced, 0.9)),
        "append_only_p50_ms": ms(percentile(plain, 0.5)),
    }


def connect_probe(port, count=300):
    """What opening and closing one loopback connection to the backend costs, with no request."""
    taken = []
    for _ in range(count):
        begin = time.perf_counter_ns()
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.connect(("127.0.0.1", port))
        sock.close()
        taken.append(time.perf_counter_ns() - begin)
    taken = sorted(taken[count // 3:])
    return {"connections": len(taken), "connect_and_close_p50_ms": ms(percentile(taken, 0.5)),
            "connect_and_close_p90_ms": ms(percentile(taken, 0.9))}


# --------------------------------------------------------------------------- one gateway start


def backend_counters(port):
    status, body = setup_get(port, "/__stats")
    if status != 200:
        raise SetupError("the stand-in backend did not report its counters")
    data = json.loads(body)
    requests = data.get("requests") or {}
    return {
        "connections": data.get("connections", 0),
        "get_jobs": requests.get("GET /jobs", 0),
        "other": sum(v for k, v in requests.items() if k != "GET /jobs"),
    }


def journal_counts(path):
    """Records per event and outcome, and per caller and protocol revision."""
    counts, callers = {}, {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            record = json.loads(line)
            key = "%s %s" % (record.get("event"), record.get("outcome"))
            counts[key] = counts.get(key, 0) + 1
            who = "%s, MCP %s" % (record.get("actor"), record.get("protocolVersion"))
            callers[who] = callers.get(who, 0) + 1
    return counts, callers


def litellm_version(launcher):
    """The version of the litellm package that the given launcher runs."""
    folder = pathlib.Path(launcher).resolve().parent
    for name in ("python.exe", "python", "python3"):
        python = folder / name
        if python.exists():
            done = subprocess.run(
                [str(python), "-c", "import importlib.metadata as m; print(m.version('litellm'))"],
                capture_output=True, text=True, timeout=120, check=False, creationflags=NO_WINDOW,
            )
            if done.returncode == 0:
                return done.stdout.strip()
    raise SetupError("could not read the litellm version next to " + str(launcher))


class GatewayRun:
    """Everything measured against one gateway process (one run, one audit.fsync setting)."""

    def __init__(self, args, ctx, ports, tokens, folder, fsync, env, register, pid=None):
        self.args, self.ctx, self.ports, self.tokens = args, ctx, ports, tokens
        self.folder, self.fsync, self.env, self.register = folder, fsync, env, register
        self.pid = pid
        self.settled = {"measured": False, "rounds": 0, "seconds": 0.0, "quiet": None}
        self.proxy_key = "sk-" + secrets.token_hex(32)
        self.sent = {"allowed": 0, "denied": 0, "held": 0}
        self.cases = {}
        self.samples = {}
        self.after_start = {}
        self.warmup_samples = {}
        self.notes = []
        self.captured = None

    def legs_for(self, case):
        gateway, backend = self.ports["gateway"], self.ports["backend"]
        allowed = {"kind": "allowed", "port": gateway, "persistent": True,
                   "request": mcp_request(gateway, self.tokens["BENCH_READER_TOKEN"], READ_TOOL, {})}
        if case == "allowed":
            return [allowed]
        # The baseline connects the way the gateway did: a new connection per request when the
        # request the gateway sent carries "Connection: close".
        closes = self.captured is not None and b"connection: close" in self.captured.lower()
        direct = {"kind": "baseline", "port": backend, "persistent": not closes, "request": self.captured}
        if case == "baseline":
            return [direct]
        if case == "direct_keepalive":
            lines = [x for x in self.captured.split(b"\r\n") if not x.lower().startswith(b"connection:")]
            return [{"kind": "direct_keepalive", "port": backend, "persistent": True,
                     "request": b"\r\n".join(lines)}]
        if case == "denied":
            return [{"kind": "denied", "port": gateway, "persistent": True,
                     "request": mcp_request(gateway, self.tokens["BENCH_OUTSIDER_TOKEN"], READ_TOOL, {})}]
        if case == "held_repeat":
            return [{"kind": "held_repeat", "port": gateway, "persistent": True,
                     "request": mcp_request(gateway, self.tokens["BENCH_WRITER_TOKEN"], WRITE_TOOL,
                                            {"jobId": "job-1"})}]
        if case == "held_new":
            return [{"kind": "held_new", "port": gateway, "persistent": True, "request": None,
                     "tokens": [self.tokens["BENCH_WRITER_NEW_%d_TOKEN" % n]
                                for n in range(1, NEW_CALLERS + 1)]}]
        if case == "paired":
            return [direct, allowed]
        if case == "allowed_via_litellm":
            # LiteLLM offers a tool of the server "aegis" under the name aegis-<tool>.
            proxy = self.ports["litellm"]
            body = json.dumps(
                {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                 "params": {"name": "aegis-" + READ_TOOL, "arguments": {}}}, separators=(",", ":"),
            ).encode("utf-8")
            head = (
                "POST /mcp HTTP/1.1\r\n"
                "Host: 127.0.0.1:%d\r\n"
                "Authorization: Bearer %s\r\n"
                "Content-Type: application/json\r\n"
                "Accept: application/json, text/event-stream\r\n"
                "x-mcp-servers: aegis\r\n"
                "Content-Length: %d\r\n\r\n" % (proxy, self.proxy_key, len(body))
            ).encode("ascii")
            return [{"kind": "allowed_via_litellm", "port": proxy, "persistent": True, "request": head + body}]
        raise ValueError(case)

    def block(self, case, concurrency, warmup, samples):
        """Runs one block and checks it against the backend's counters. Returns the leg records."""
        legs = self.legs_for(case)
        before = backend_counters(self.ports["backend"])
        compiling, clock = self.jit(), time.perf_counter_ns()
        reports, problem = run_block(self.ctx, legs, concurrency, warmup, samples, self.args.block_timeout)
        jit_share = self.jit_share(compiling, clock)
        after = backend_counters(self.ports["backend"])
        seen = {k: after[k] - before[k] for k in after}
        records = []
        for n, leg in enumerate(legs):
            parts = [r["legs"][n] for r in reports if not r.get("fatal")]
            sent = sum(p["sent"] for p in parts)
            record = {
                "kind": leg["kind"],
                "workers": concurrency,
                "sent": sent,
                "errors": sum(p["errors"] for p in parts),
                "error_examples": [e for p in parts for e in p["examples"]][:3],
                "connections_opened_by_client": sum(p["connects"] for p in parts),
                "samples": [s for p in parts for s in p["samples"]],
                "drift_last_third_over_first_third": drift(parts[0]["samples"]) if parts else None,
                # Processor time of the gateway's JIT compiler threads during the block, as a
                # share of one processor. None where it cannot be told, and for a direct case.
                "jit_cpu_share": None if leg["kind"] in ("baseline", "direct_keepalive") else jit_share,
                "problems": [problem] if problem else [],
            }
            if leg["kind"] in ("allowed", "allowed_via_litellm"):
                # One call through the proxy must be one tool call in the gateway's journal.
                self.sent["allowed"] += sent
            elif leg["kind"] == "denied":
                self.sent["denied"] += sent
            elif leg["kind"] in ("held_repeat", "held_new"):
                self.sent["held"] += sent
                distinct = len({i for p in parts for i in p["ids"]}) if leg["kind"] == "held_repeat" else sum(
                    p["distinct_ids"] for p in parts)
                record["approval_requests_seen"] = distinct
                answered = sum(p["id_count"] for p in parts)
                if leg["kind"] == "held_repeat" and answered and distinct != 1:
                    record["problems"].append("the repeated call did not reuse one approval request")
                if leg["kind"] == "held_new" and distinct != answered:
                    record["problems"].append("a call that should open a new approval request reused one")
            if leg["persistent"] and record["connections_opened_by_client"] != concurrency:
                record["problems"].append("a connection that was meant to stay open was opened again")
            records.append(record)
        # What the backend saw during the block.
        to_backend = sum(r["sent"] for r in records
                         if r["kind"] in ("baseline", "direct_keepalive", "allowed", "allowed_via_litellm"))
        backend = {"requests": seen["get_jobs"], "connections": seen["connections"], "other_requests": seen["other"]}
        for record in records:
            record["backend_during_block"] = backend
        if seen["get_jobs"] != to_backend or seen["other"] != 0:
            for record in records:
                record["problems"].append(
                    "the backend saw %d GET /jobs and %d other requests, expected %d and 0"
                    % (seen["get_jobs"], seen["other"], to_backend))
        return records

    def jit(self):
        return jit_cpu_ns(self.pid) if self.pid else None

    def jit_share(self, compiling_before, clock_before):
        """Share of one processor the gateway's JIT compiler threads used since the two readings."""
        compiling, elapsed = self.jit(), time.perf_counter_ns() - clock_before
        if compiling is None or compiling_before is None or elapsed <= 0:
            return None
        return round((compiling - compiling_before) / elapsed, 4)

    def settle(self):
        """Keeps warming the gateway until its JIT compiler has gone quiet, or the time is up.

        The warm-up calls sent one kind after the other, and the compiler starts again when a new
        kind begins. A round here sends all three kinds, so a quiet round means quiet for all of
        them. The calls are journaled and counted like every other call and are in no figure.
        """
        limit = self.args.settle_seconds
        self.settled["measured"] = self.jit() is not None
        if not self.settled["measured"] or limit <= 0:
            return
        began, quiet, rounds = time.perf_counter(), 0, 0
        while quiet < SETTLE_ROUNDS and time.perf_counter() - began < limit:
            compiling, clock = self.jit(), time.perf_counter_ns()
            for case in ("allowed", "denied", "held_repeat"):
                record = self.block(case, 1, 0, SETTLE_CALLS)[0]
                if record["errors"] or record["problems"]:
                    raise SetupError("warm-up of %s failed: %s %s" % (case, record["error_examples"], record["problems"]))
            share = self.jit_share(compiling, clock)
            rounds += 1
            quiet = quiet + 1 if share is not None and share < SETTLE_QUIET else 0
        self.settled.update({"rounds": rounds, "seconds": round(time.perf_counter() - began, 1),
                             "quiet": quiet >= SETTLE_ROUNDS})
        print("    warm-up went on for %d rounds, %.0f s; JIT compiler quiet at the end: %s" % (
            rounds, self.settled["seconds"], "yes" if self.settled["quiet"] else "NO"), flush=True)

    def record_case(self, name, concurrency, record):
        samples = record.pop("samples")
        record["valid"] = record["errors"] == 0 and not record["problems"] and len(samples) > 0
        record.update(summarize(samples))
        key = "c%d" % concurrency
        self.cases.setdefault(key, {})[name] = record
        self.samples.setdefault(key, {})[name] = samples
        return samples

    def measure(self):
        args = self.args
        # Warm the JVM with every kind of gateway call before anything is measured. These calls
        # are timed too, but only to show what a call costs right after a start; they are in no
        # other figure.
        for case in ("allowed", "denied", "held_repeat"):
            record = self.block(case, 1, 0, args.warmup)[0]
            if record["errors"] or record["problems"]:
                raise SetupError("warm-up of %s failed: %s %s" % (case, record["error_examples"], record["problems"]))
            series = record["samples"]
            self.warmup_samples[case] = series
            self.after_start[case] = {
                "calls": len(series),
                "first_call_ms": ms(series[0]),
                "calls_2_to_101_p50_ms": ms(percentile(sorted(series[1:101]), 0.5)) if len(series) > 1 else None,
                "last_100_p50_ms": ms(percentile(sorted(series[-100:]), 0.5)),
            }
            if case == "allowed":
                # The request the gateway just made to the backend becomes the baseline request.
                status, head = setup_get(self.ports["backend"], "/__last")
                if status != 200 or not head.startswith(b"GET /jobs HTTP/1.1\r\n"):
                    raise SetupError("could not read back the gateway's backend request: %r" % head[:200])
                self.captured = head + b"\r\n\r\n"
        self.settle()
        for concurrency in args.levels:
            each_warmup = max(50, args.block_warmup // concurrency)
            each_samples = math.ceil(args.samples / concurrency)
            if concurrency == 1:
                # One loop sends the baseline and the allowed call in turn. Both then see the same
                # state of the machine, which matters: the cost of a new connection, which is in
                # both, was found to change from one minute to the next.
                direct, through = self.block("paired", 1, each_warmup, args.samples)
                opened_by_gateway = through["backend_during_block"]["connections"] - (
                    0 if self.legs_for("baseline")[0]["persistent"] else direct["sent"])
                through["backend_connections_per_call"] = (
                    round(opened_by_gateway / through["sent"], 3) if through["sent"] else None)
                a = self.record_case("baseline", 1, direct)
                b = self.record_case("allowed", 1, through)
                pairs = {"valid": direct["valid"] and through["valid"] and len(a) == len(b), "n": min(len(a), len(b))}
                if pairs["valid"]:
                    differences = sorted(y - x for x, y in zip(a, b))
                    pairs.update({
                        "median_ms": ms(percentile(differences, 0.5)),
                        "p90_ms": ms(percentile(differences, 0.9)),
                        "p99_ms": ms(percentile(differences, 0.99)) if len(differences) >= 100 else None,
                        "mean_ms": ms(sum(differences) / len(differences)),
                    })
                self.cases["c1"]["paired_difference"] = pairs
                for name in ("baseline", "allowed"):
                    self.show(1, name)
                print("    c1  %-19s n=%-5s median of allowed minus baseline=%s ms" % (
                    "paired difference", pairs["n"], pairs.get("median_ms")), flush=True)
            for case in CASES:
                if case in ("baseline", "allowed") and concurrency == 1:
                    continue
                if case == "held_new":
                    if concurrency != 1:
                        continue
                    record = self.block(case, 1, NEW_WARMUP, min(args.samples, NEW_CALLERS * NEW_PER_CALLER - NEW_WARMUP))[0]
                else:
                    record = self.block(case, concurrency, each_warmup, each_samples)[0]
                if case == "allowed":
                    backend = record["backend_during_block"]
                    record["backend_connections_per_call"] = (
                        round(backend["connections"] / backend["requests"], 3) if backend["requests"] else None)
                self.record_case(case, concurrency, record)
                self.show(concurrency, case)
            if concurrency == 1 and args.litellm:
                self.through_proxy()

    def show(self, concurrency, case):
        record = self.cases["c%d" % concurrency][case]
        print("    %-3s %-19s n=%-5s p50=%s ms p99=%s ms errors=%d %s" % (
            "c%d" % concurrency, case, record.get("n"), record.get("p50_ms"), record.get("p99_ms"),
            record["errors"], "" if record["valid"] else "INVALID " + "; ".join(record["problems"])),
            flush=True)

    def through_proxy(self):
        """The optional model gateway block: the allowed READ through a LiteLLM proxy, concurrency 1."""
        args = self.args
        config = (HERE / "litellm-latency.yaml").read_text(encoding="utf-8")
        (self.folder / "litellm-latency.yaml").write_text(
            config.replace("__GATEWAY_PORT__", str(self.ports["gateway"])), encoding="utf-8")
        env = dict(self.env, BENCH_PROXY_KEY=self.proxy_key, PYTHONUTF8="1")
        # The proxy then reads its bundled price list and does not fetch one.
        env["LITELLM_LOCAL_MODEL_COST_MAP"] = "True"
        log = self.folder / "litellm.log"
        proxy = start([args.litellm, "--config", str(self.folder / "litellm-latency.yaml"),
                       "--host", "127.0.0.1", "--port", str(self.ports["litellm"])], self.folder, env, log)
        self.register("LiteLLM proxy", proxy)
        record = None
        try:
            wait_ready(self.ports["litellm"], "/health/liveliness", proxy, "the LiteLLM proxy", log, 300)
            record = self.block("allowed_via_litellm", 1, PROXY_WARMUP, min(args.samples, args.litellm_samples))[0]
        except SetupError as e:
            # The optional block must not cost the figures of the gateway itself: the case is
            # recorded as invalid, with the reason, and the invocation goes on.
            record = {"kind": "allowed_via_litellm", "workers": 1, "sent": 0, "errors": 0, "error_examples": [],
                      "connections_opened_by_client": 0, "samples": [],
                      "drift_last_third_over_first_third": None, "problems": [str(e)]}
        finally:
            stop_process(proxy)
        if not wait_free([self.ports["litellm"]]):
            raise SetupError("port %d was still in use after the proxy was stopped" % self.ports["litellm"])
        self.record_case("allowed_via_litellm", 1, record)
        self.show(1, "allowed_via_litellm")

    def check_journal(self, java, jar):
        """After the gateway has stopped: every call must be in the journal, and it must verify."""
        path = self.folder / "audit.jsonl"
        counts, callers = journal_counts(path)
        expected = {
            "ALLOW_INTENT ALLOWED": self.sent["allowed"],
            "EXECUTION_RESULT ALLOWED": self.sent["allowed"],
            "DECISION DENIED:POLICY_DENIED:step3": self.sent["denied"],
            "DECISION DENIED:APPROVAL_REQUIRED:step4": self.sent["held"],
        }
        done = subprocess.run(
            [java, "-jar", str(jar), "--verify-audit", str(path)],
            capture_output=True, text=True, timeout=600, check=False, creationflags=NO_WINDOW,
        )
        lines = [x.strip() for x in done.stdout.splitlines() if x.strip()]
        verify = lines[-1] if lines else "no output (exit code %d)" % done.returncode
        check = {
            "records": sum(counts.values()),
            "bytes": path.stat().st_size,
            "counts": counts,
            "records_by_caller_and_protocol": callers,
            "expected_counts": expected,
            "counts_match": counts == expected,
            "verify_audit": verify,
            "verified": done.returncode == 0 and verify.startswith("OK records=%d" % sum(counts.values())),
        }
        if not check["counts_match"] or not check["verified"]:
            self.notes.append("the journal does not hold exactly the calls that were sent, or does not verify")
            for level in self.cases.values():
                for name, record in level.items():
                    if name not in ("baseline", "direct_keepalive") and "valid" in record:
                        record["valid"] = False
                        record.setdefault("problems", []).append("journal check failed")
        return check


def render_config(ports, fsync):
    text = (HERE / "aegis-latency.yaml").read_text(encoding="utf-8")
    return (
        text.replace("__BACKEND_PORT__", str(ports["backend"]))
        .replace("__GATEWAY_PORT__", str(ports["gateway"]))
        .replace("__AUDIT_FSYNC__", "true" if fsync else "false")
    )


# --------------------------------------------------------------------------- summary and report


def build_summary(runs, levels):
    """Median and range over the runs for every figure, and the derived figures."""
    summary = {}
    for fsync in ("on", "off"):
        for level in levels:
            key = "c%d" % level
            block = {}
            per_run = [run["fsync_" + fsync]["cases"].get(key, {}) for run in runs]
            for name in [n for n in ALL_CASES if any(n in r for r in per_run)]:
                valid = [r[name] for r in per_run if name in r and r[name].get("valid")]
                block[name] = {
                    "valid_runs": len(valid),
                    "runs": len(per_run),
                    "n_per_run": [r["n"] for r in valid],
                    "errors": sum(r[name].get("errors", 0) for r in per_run if name in r),
                }
                for figure in ("min_ms", "p50_ms", "p90_ms", "p99_ms", "max_ms", "mean_ms"):
                    block[name][figure] = spread([r.get(figure) for r in valid])

            def difference(a, b, figure):
                values = []
                for r in per_run:
                    if a in r and b in r and r[a].get("valid") and r[b].get("valid"):
                        if r[a].get(figure) is not None and r[b].get(figure) is not None:
                            values.append(round(r[a][figure] - r[b][figure], 3))
                return spread(values)

            # Differences of percentiles, per run: p50 minus p50 and p99 minus p99.
            block["added_p50_ms"] = difference("allowed", "baseline", "p50_ms")
            block["added_p99_ms"] = difference("allowed", "baseline", "p99_ms")
            block["added_over_keepalive_p50_ms"] = difference("allowed", "direct_keepalive", "p50_ms")
            block["added_over_keepalive_p99_ms"] = difference("allowed", "direct_keepalive", "p99_ms")
            if level == 1:
                pairs = [r.get("paired_difference", {}) for r in per_run]
                block["paired_median_ms"] = spread([p.get("median_ms") for p in pairs if p.get("valid")])
                block["paired_mean_ms"] = spread([p.get("mean_ms") for p in pairs if p.get("valid")])
            summary.setdefault("fsync_" + fsync, {})[key] = block
    # What forcing each record to the disk costs: the same case with fsync on minus fsync off.
    cost = {}
    for level in levels:
        key = "c%d" % level
        cost[key] = {}
        for name in ("allowed", "denied", "held_repeat", "held_new"):
            values = []
            for run in runs:
                on = run["fsync_on"]["cases"].get(key, {}).get(name)
                off = run["fsync_off"]["cases"].get(key, {}).get(name)
                if on and off and on.get("valid") and off.get("valid"):
                    values.append(round(on["p50_ms"] - off["p50_ms"], 3))
            if values:
                cost[key][name] = spread(values)
        if level == 1:
            values = []
            for run in runs:
                on = run["fsync_on"]["cases"].get(key, {}).get("paired_difference", {})
                off = run["fsync_off"]["cases"].get(key, {}).get("paired_difference", {})
                if on.get("valid") and off.get("valid"):
                    values.append(round(on["median_ms"] - off["median_ms"], 3))
            if values:
                cost[key]["paired"] = spread(values)
    summary["fsync_cost_p50_ms"] = cost
    # The discarded calls right after a gateway start.
    after = {}
    for fsync in ("on", "off"):
        after["fsync_" + fsync] = {}
        for name in ("allowed", "denied", "held_repeat"):
            series = [run["fsync_" + fsync]["after_start"].get(name) for run in runs]
            series = [s for s in series if s]
            after["fsync_" + fsync][name] = {
                figure: spread([s[figure] for s in series])
                for figure in ("first_call_ms", "calls_2_to_101_p50_ms", "last_100_p50_ms")
            }
    summary["after_start"] = after
    return summary


def two(value):
    return "n/a" if value is None else "%.2f" % value


def cell(figure):
    """Median of the runs, with the lowest and the highest run."""
    if not figure:
        return "n/a"
    if len(figure["runs"]) == 1:
        return two(figure["median"])
    return "%s (%s to %s)" % (two(figure["median"]), two(figure["min"]), two(figure["max"]))


def table(header, rows):
    lines = ["| " + " | ".join(header) + " |", "| " + " | ".join("---" for _ in header) + " |"]
    for row in rows:
        assert len(row) == len(header), row
        lines.append("| " + " | ".join(str(x) for x in row) + " |")
    return lines


def figure_row(title, name, on, off):
    def pick(block, figure):
        return cell((block.get(name) or {}).get(figure))
    return [title, pick(on, "p50_ms"), pick(on, "p99_ms"), pick(off, "p50_ms"), pick(off, "p99_ms")]


def headline_rows(summary, level):
    on, off = summary["fsync_on"]["c%d" % level], summary["fsync_off"]["c%d" % level]
    rows = [
        figure_row("Baseline: straight to the backend", "baseline", on, off),
        figure_row("Allowed READ through Aegis", "allowed", on, off),
        ["Added by Aegis: allowed minus baseline, difference of percentiles",
         cell(on.get("added_p50_ms")), cell(on.get("added_p99_ms")),
         cell(off.get("added_p50_ms")), cell(off.get("added_p99_ms"))],
    ]
    if level == 1:
        rows.append(["Added by Aegis: median of paired differences",
                     cell(on.get("paired_median_ms")), "n/a", cell(off.get("paired_median_ms")), "n/a"])
    rows.append(figure_row("Denied by policy, no backend call", "denied", on, off))
    rows.append(figure_row("Held, request already open", "held_repeat", on, off))
    if level == 1:
        rows.append(figure_row("Held, new request", "held_new", on, off))
    rows.append(figure_row("Reference: straight to the backend, connection kept open", "direct_keepalive", on, off))
    rows.append(["Allowed minus that reference, difference of percentiles",
                 cell(on.get("added_over_keepalive_p50_ms")), cell(on.get("added_over_keepalive_p99_ms")),
                 cell(off.get("added_over_keepalive_p50_ms")), cell(off.get("added_over_keepalive_p99_ms"))])
    return rows


FIGURE_HEADER = ["Figure", "fsync on, p50", "fsync on, p99", "fsync off, p50", "fsync off, p99"]

# The report starts with the project's license header, so that a report can be kept in the
# repository as it was written.
REPORT_HEADER = [
    "<!--",
    "  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors",
    "",
    "  Licensed under the Apache License, Version 2.0 (the \"License\");",
    "  you may not use this file except in compliance with the License.",
    "  You may obtain a copy of the License at",
    "",
    "      http://www.apache.org/licenses/LICENSE-2.0",
    "",
    "  Unless required by applicable law or agreed to in writing, software",
    "  distributed under the License is distributed on an \"AS IS\" BASIS,",
    "  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.",
    "  See the License for the specific language governing permissions and",
    "  limitations under the License.",
    "-->",
]


def build_report(result):
    env, args, summary = result["environment"], result["arguments"], result["summary"]
    levels, runs, checks = args["levels"], result["runs"], result["checks"]
    out = list(REPORT_HEADER)
    add = out.append
    add("# Aegis action-path latency: report of one benchmark invocation")
    add("")
    add("Written by `adopters/benchmarks/latency/bench.py`. Every figure below is computed from")
    add("`latency-result.json` and `latency-samples.json`, which the same invocation wrote.")
    add("")
    add("- Started %s, finished %s (UTC)." % (result["started_utc"], result["finished_utc"]))
    add("- Full runs: %d. A full run starts a new backend and, for each `audit.fsync` setting, a new" % len(runs))
    add("  gateway process with a new journal.")
    add("- Result: %s." % ("every case valid" if result["all_valid"] else "AT LEAST ONE CASE IS INVALID, see the checks"))
    add("")
    add("## What these numbers are")
    add("")
    add("These are numbers from one machine, on loopback, with a backend that does no work, from %d" % len(runs))
    add("full %s on the date above. They show the order of magnitude of the gateway's own work on this" % (
        "run" if len(runs) == 1 else "runs"))
    add("machine and how much of it is the journal's fsync. They are not a throughput claim, not a load")
    add("or soak test, and not a number for any other machine, network or backend.")
    add("")
    busy = [x for x in env.get("cpu_busy_percent_samples") or [] if x is not None]
    if busy:
        add("The machine was not reserved for the measurement. In one-second samples taken before the")
        add("first run, at the start of each run and after the last, while the benchmark itself was idle,")
        add("other programs used between %s %% and %s %% of the processor time. Work by other programs" % (
            min(busy), max(busy)))
        add("makes the figures higher and less regular, the high percentiles most of all.")
    else:
        add("How busy the machine was with other programs could not be read.")
    add("")
    add("## Headline figures")
    add("")
    add("Milliseconds, from a warm JVM. Each cell is the median of the runs, with the lowest and the")
    add("highest run in brackets, so the bracket is the spread between runs. `audit.fsync` on is the")
    add("gateway's default.")
    add("")
    add("\"Added\" is a difference of percentiles: the p50 of the allowed calls minus the p50 of the")
    add("baseline, and the same for p99. It is not a percentile of differences. At concurrency 1 the")
    add("baseline and the allowed call alternate in one loop, so both see the same state of the machine,")
    add("and the median of the paired differences (allowed minus baseline, request by request) is given")
    add("as well. Above concurrency 1 the baseline and the allowed calls are separate blocks, one after")
    add("the other, so that difference also carries whatever changed on the machine between the two.")
    add("Figures are rounded to 0.01 ms, so a displayed difference can differ by 0.01 from the difference")
    add("of two displayed figures.")
    for level in levels:
        add("")
        add("### Concurrency %d" % level)
        add("")
        out.extend(table(FIGURE_HEADER, headline_rows(summary, level)))
    add("")
    add("### What the fsync costs")
    add("")
    add("The same figure with `audit.fsync` on minus with it off, per run, in milliseconds: the p50 of a")
    add("case, and the median of the paired differences. An allowed call writes two journal records")
    add("(intent and result). A denied or held call writes one.")
    add("")
    rows = []
    for level in levels:
        cost = summary["fsync_cost_p50_ms"]["c%d" % level]
        if "paired" in cost:
            rows.append([str(level), "Added by Aegis, median of paired differences", cell(cost["paired"])])
        for name in ("allowed", "denied", "held_repeat", "held_new"):
            if name in cost:
                rows.append([str(level), CASE_TITLES[name], cell(cost[name])])
    out.extend(table(["Concurrency", "Case", "on minus off"], rows))
    add("")
    add("### Right after a gateway start")
    add("")
    add("The headline figures are from a warm JVM. These are the %d calls of each kind that were sent" % args["warmup"])
    add("first after every gateway start and then discarded, at concurrency 1, in milliseconds.")
    add("")
    rows = []
    for fsync in ("on", "off"):
        for name in ("allowed", "denied", "held_repeat"):
            figures = summary["after_start"]["fsync_" + fsync][name]
            rows.append([fsync, CASE_TITLES[name], cell(figures["first_call_ms"]),
                         cell(figures["calls_2_to_101_p50_ms"]), cell(figures["last_100_p50_ms"])])
    out.extend(table(["audit.fsync", "Case", "First call", "p50 of calls 2 to 101", "p50 of the last 100"], rows))
    add("")
    add("### Model gateway flow: a LiteLLM proxy in front")
    add("")
    proxy = result.get("litellm")
    if proxy:
        on, off = summary["fsync_on"]["c1"], summary["fsync_off"]["c1"]
        add("One allowed READ sent to a LiteLLM %s proxy that has the gateway registered as one MCP server," % proxy["version"])
        add("at concurrency 1, in milliseconds. The first row is the time of the whole flow. It includes")
        add("LiteLLM's own per-call session handling toward the gateway and its event stream answer. It is")
        add("not a measurement of LiteLLM and not latency added by Aegis. The second row is the same READ")
        add("sent straight to Aegis during the same gateway start, for scale.")
        add("")
        out.extend(table(FIGURE_HEADER, [
            figure_row("Through the LiteLLM proxy and Aegis", "allowed_via_litellm", on, off),
            figure_row("Straight to Aegis", "allowed", on, off),
        ]))
    else:
        add("Not run in this invocation (no `--litellm`).")
    add("")
    add("## The cases")
    add("")
    add("- **Baseline.** The HTTP request the gateway sends to the backend for the READ tool. It is read")
    add("  back from the backend after a gateway call and replayed straight to the backend, connecting")
    add("  the way the gateway does. In this invocation that was %s."
        % ("a new connection for every request, with `Connection: close`" if checks["gateway_closes_backend_connection"]
           else "over a connection that stays open"))
    add("  At concurrency 1 it alternates with the allowed call in one loop.")
    add("- **Allowed READ through Aegis.** `tools/call` of a READ tool by a caller that policy allows. The")
    add("  full chain, one backend call, two journal records.")
    add("- **Denied by policy.** The same call by a caller that no policy rule names: `POLICY_DENIED` at")
    add("  step 3, one journal record, no backend call.")
    add("- **Held, request already open.** A MUTATE call that needs approval, repeated by one caller. The")
    add("  first call opens the approval request and every later call reuses it. One journal record.")
    add("- **Held, new request.** A MUTATE call with a job id that was not used before, so every call")
    add("  opens a new approval request. One journal record.")
    add("- **Reference.** The baseline request over one connection that stays open, which is what a")
    add("  client that calls the backend itself can do.")
    add("")
    add("## Environment")
    add("")
    rows = [
        ["Operating system", env["os"]],
        ["Processor", "%s, %s cores, %s logical processors" % (env["cpu_model"], env["physical_cores"], env["logical_processors"])],
        ["Memory", "%s GiB" % env["ram_gib"]],
        ["Disks", "; ".join(env["disks"]) if isinstance(env["disks"], list) else env["disks"]],
        ["Output folder on", env["output_folder_drive"]],
        ["Power", env["power"]],
        ["Security software reported by the OS", ", ".join(env["security_software"]) if isinstance(env["security_software"], list) else env["security_software"]],
        ["Processor time in use by all programs: before, at the start of each run, after",
         ", ".join("%s %%" % x for x in env.get("cpu_busy_percent_samples") or [])],
        ["JDK", "; ".join(env["java_version"])],
        ["JAVA_TOOL_OPTIONS", env["java_tool_options"] or "not set"],
        ["Python", env["python"]],
        ["Timer", env["timer"]],
        ["Gateway jar", "`%s`, %d bytes" % (env["jar"]["name"], env["jar"]["bytes"])],
        ["Gateway jar SHA-256", "`%s`" % env["jar"]["sha256"]],
        ["Gateway jar unchanged at the end", "yes" if checks["jar_unchanged"] else "NO"],
    ]
    out.extend(table(["Item", "Value"], rows))
    add("")
    add("## Settings")
    add("")
    out.extend(table(["Setting", "Value"], [[k, str(v)] for k, v in result["settings"].items()]))
    add("")
    add("The exact gateway configuration of both settings is in `latency-result.json` under")
    add("`gateway_configuration`.")
    add("")
    add("## Every case, every run")
    add("")
    add("Milliseconds. `n` is the number of measured samples, after the warm-up was discarded.")
    add("p99 is not given for fewer than 100 samples.")
    for fsync in ("on", "off"):
        for level in levels:
            add("")
            add("### audit.fsync %s, concurrency %d" % (fsync, level))
            add("")
            rows = []
            for name in ALL_CASES:
                for index, run in enumerate(runs, 1):
                    record = run["fsync_" + fsync]["cases"].get("c%d" % level, {}).get(name)
                    if record is None:
                        continue
                    rows.append([name, str(index), str(record.get("n", 0)), two(record.get("min_ms")),
                                 two(record.get("p50_ms")), two(record.get("p90_ms")), two(record.get("p99_ms")),
                                 two(record.get("max_ms")), two(record.get("mean_ms")), str(record["errors"]),
                                 "yes" if record["valid"] else "NO"])
            out.extend(table(["Case", "Run", "n", "min", "p50", "p90", "p99", "max", "mean", "errors", "valid"], rows))
            if level == 1:
                add("")
                rows = []
                for index, run in enumerate(runs, 1):
                    pairs = run["fsync_" + fsync]["cases"].get("c1", {}).get("paired_difference", {})
                    rows.append([str(index), str(pairs.get("n", 0)), two(pairs.get("median_ms")), two(pairs.get("p90_ms")),
                                 two(pairs.get("p99_ms")), two(pairs.get("mean_ms")), "yes" if pairs.get("valid") else "NO"])
                add("Paired differences (allowed minus baseline, request by request; these are percentiles of")
                add("differences):")
                add("")
                out.extend(table(["Run", "pairs", "median", "p90", "p99", "mean", "valid"], rows))
    add("")
    add("## What was checked")
    add("")
    add("- **Every answer.** Each measured response was checked after its timer stopped: the backend's")
    add("  exact body for the direct cases, `ALLOWED` with the backend's jobs, `POLICY_DENIED` at step 3,")
    add("  and `APPROVAL_REQUIRED` at step 4 with an approval request id. Requests with an unexpected")
    add("  answer: %d. A case with one is marked invalid and left out of the headline figures." % checks["errors_total"])
    add("- **The journal.** After each gateway stopped, its journal was read and checked with")
    add("  `--verify-audit`. Journals that held exactly the calls that were sent (two records per allowed")
    add("  call, one per denied or held call, warm-up included) and verified: %d of %d. Records in total: %d."
        % (checks["journals_ok"], checks["journals"], checks["journal_records_total"]))
    add("- **The backend.** The stand-in backend counts what reaches it. A block of denied or held calls")
    add("  that reached the backend, or any request other than `GET /jobs`, makes the case invalid.")
    add("  Backend connections per allowed call, lowest and highest over all blocks: %s and %s."
        % (checks["backend_connections_per_call_min"], checks["backend_connections_per_call_max"]))
    add("- **Connection reuse.** Calls to the gateway and the keep-alive reference use one connection per")
    add("  worker for a whole block. A block in which a worker had to open a second connection is invalid.")
    add("  The baseline opens a connection per request when the gateway does, and its timer covers")
    add("  connect, send, read and close.")
    add("- **Approval requests.** `held_repeat` repeats one call of one caller and must see one request id.")
    add("  `held_new` uses %d callers and %d new requests per caller per gateway start, below the gateway's"
        % (NEW_CALLERS, NEW_PER_CALLER))
    add("  limit of %d new requests per caller per hour, and every call must return a new id."
        % APPROVAL_LIMIT_PER_CALLER_PER_HOUR)
    add("- **Is the fsync real.** At the start of each run, one append of %d bytes followed by `os.fsync`"
        % checks["fsync_probe"]["bytes_per_append"])
    add("  in the output folder took %s ms (p50; median, lowest and highest run), and %s ms"
        % (cell(checks["fsync_probe"]["append_and_fsync_p50_ms"]), cell(checks["fsync_probe"]["append_only_p50_ms"])))
    add("  without the fsync. The journal's cost per record is in the table \"What the fsync costs\".")
    add("  This shows that the operating system call is made and what it costs here. It cannot show that")
    add("  the device keeps the data through a power loss.")
    add("- **Cost of a connection.** At the start of each run, opening and closing one loopback")
    add("  connection to the backend, with no request, took %s ms (p50; median, lowest and highest run)."
        % cell(checks["connect_probe_p50_ms"]))
    add("- **Warm-up.** %d calls of each kind after every gateway start, and %d more requests at the start"
        % (args["warmup"], args["block_warmup"]))
    add("  of every block (split over the workers, at least 50 each), were discarded. Median of the last")
    add("  third of a block over the median of its first third, lowest and highest over all gateway")
    add("  blocks: %s and %s." % (checks["drift_min"], checks["drift_max"]))
    jit = checks.get("jit")
    if jit and jit["measured"]:
        add("- **Was the JVM still compiling.** The JIT compiler runs on threads of its own and, on a small")
        add("  machine, takes a processor from the thread that answers a request. After the warm-up calls,")
        add("  rounds of %d calls of each kind were sent until those threads used less than %g %% of one"
            % (SETTLE_CALLS, 100 * SETTLE_QUIET))
        add("  processor in %d rounds in a row, for at most %s s: %s to %s rounds per gateway start, at most"
            % (SETTLE_ROUNDS, args.get("settle_seconds"), jit["settle_rounds_min"], jit["settle_rounds_max"]))
        add("  %s s, quiet at the end in %d of %d starts. In the measured blocks the compiler threads used at"
            % (jit["settle_seconds_max"], jit["quiet_at_end_of_warmup"], jit["gateway_starts"]))
        add("  most %s %% of one processor, and %d of %d blocks were at or above %g %%. The busiest block:"
            % (two(100 * jit["cpu_share_max_in_a_block"]) if jit["cpu_share_max_in_a_block"] is not None else "n/a",
               jit["blocks_above_quiet"], jit["blocks"], 100 * SETTLE_QUIET))
        add("  %s. The share of every block is in the result file as `jit_cpu_share`."
            % jit["cpu_share_max_block"])
        add("  A block with a high share has a longer tail (p99, max) than the same gateway has once it")
        add("  has run for a while. The warm-up cannot reach every block: a new approval request per call")
        add("  is limited to %d calls per gateway start, and a higher concurrency runs other code."
            % (NEW_CALLERS * NEW_PER_CALLER))
    elif jit:
        add("- **Was the JVM still compiling.** Not measured here: the processor time of the JIT compiler")
        add("  threads is read from `/proc`, on Linux. The JVM may still have been compiling during the")
        add("  measured blocks, which lengthens the tail (p99, max) on a machine with few processors.")
    add("- **Ports and processes.** Ports %s were free before the start and free again at the end: %s."
        % (", ".join(str(p) for p in result["ports"].values()), "yes" if checks["ports_free_at_end"] else "NO"))
    add("  Every process was stopped by the process id recorded in the result file. Processes tied to")
    add("  the benchmark's own process, so that they end with it even when it is killed: %s."
        % ("yes" if checks["processes_end_with_benchmark"] else "no"))
    if checks["problems"]:
        add("")
        add("Problems found:")
        add("")
        for problem in checks["problems"]:
            add("- " + problem)
    add("")
    add("## What this does not measure")
    add("")
    add("- TLS: every listener spoke plain HTTP.")
    add("- JWT verification, with or without a remote JWKS: callers used static tokens.")
    add("- A durable or shared state store: state was in memory.")
    add("- A remote policy engine: policy was the built-in rules, with no OPA call.")
    add("- Hooks: none were configured.")
    add("- Approval completion: no request was approved, so no approved write was run.")
    add("- The Knox host: only the gateway's own host was used.")
    add("- Load: there is no throughput figure, no ramp and no long run.")
    add("")
    add("## Get your own number")
    add("")
    add("```")
    add("python adopters/benchmarks/latency/bench.py --jar aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar --out <folder>")
    add("```")
    add("")
    add("This invocation used: `%s`." % " ".join(result["command_line"]))
    add("")
    return "\n".join(out)


# --------------------------------------------------------------------------- main


def parse_arguments():
    parser = argparse.ArgumentParser(
        description="Latency benchmark of the Aegis action path. Loopback only.",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--jar", required=True, help="the gateway jar (aegis-gateway-<version>-all.jar)")
    parser.add_argument("--java", default="java", help="the java executable, 17 or newer")
    parser.add_argument("--port-base", type=int, default=19100,
                        help="first of the consecutive ports used on 127.0.0.1: backend, gateway and, "
                             "with --litellm, the proxy")
    parser.add_argument("--samples", type=int, default=2000,
                        help="measured requests per case, split evenly over the workers")
    parser.add_argument("--warmup", type=int, default=5000,
                        help="calls of each kind (allowed, denied, held) sent and discarded after every "
                             "gateway start, to warm the JVM")
    parser.add_argument("--settle-seconds", type=int, default=180,
                        help="after the warm-up calls, the longest time to go on warming until the JIT "
                             "compiler of the gateway is quiet (read from /proc, Linux only); 0 turns it off")
    parser.add_argument("--block-warmup", type=int, default=200,
                        help="requests discarded at the start of every block, split over the workers "
                             "(at least 50 each)")
    parser.add_argument("--concurrency", default="1,8",
                        help="concurrency levels, comma separated; each worker is one process with one connection")
    parser.add_argument("--runs", type=int, default=3, help="full runs")
    parser.add_argument("--out", default=None,
                        help="output folder (default: a new folder under the system temporary folder)")
    parser.add_argument("--litellm", default=None,
                        help="path of the litellm launcher; adds the model gateway block (written against "
                             "litellm[proxy]==" + TESTED_LITELLM + ")")
    parser.add_argument("--litellm-samples", type=int, default=300,
                        help="measured requests of the model gateway block")
    parser.add_argument("--block-timeout", type=int, default=900,
                        help="seconds after which a block that has not finished is ended and marked invalid")
    parser.add_argument("--keep-journals", action="store_true",
                        help="keep each audit.jsonl after it was checked (tens of megabytes each)")
    args = parser.parse_args()
    try:
        args.levels = sorted({int(x) for x in args.concurrency.split(",") if x.strip()})
    except ValueError:
        parser.error("--concurrency must be a comma separated list of numbers")
    if not args.levels or args.levels[0] != 1 or args.levels[-1] > 16:
        parser.error("--concurrency must include 1 and no level above 16")
    if min(args.samples, args.warmup, args.block_warmup, args.runs, args.litellm_samples) < 1:
        parser.error("--samples, --warmup, --block-warmup, --runs and --litellm-samples must be at least 1")
    if args.warmup < 100:
        parser.error("--warmup must be at least 100")
    if args.settle_seconds < 0:
        parser.error("--settle-seconds must not be negative")
    return args


def main():
    args = parse_arguments()
    jar = pathlib.Path(args.jar).resolve()
    if not jar.is_file():
        print("SETUP PROBLEM: no gateway jar at %s" % jar)
        return 2
    if args.litellm and not pathlib.Path(args.litellm).is_file():
        print("SETUP PROBLEM: no litellm launcher at %s" % args.litellm)
        return 2
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = pathlib.Path(args.out).resolve() if args.out else pathlib.Path(tempfile.gettempdir()) / ("aegis-latency-" + stamp)
    out.mkdir(parents=True, exist_ok=True)
    ports = {"backend": args.port_base, "gateway": args.port_base + 1}
    if args.litellm:
        ports["litellm"] = args.port_base + 2
    ctx = multiprocessing.get_context("spawn")
    tied = end_children_with_this_process()
    started = []
    records = []

    def register(what, process, run_number=None):
        started.append(process)
        records.append({"what": what, "run": run_number, "pid": process.pid})

    result = {
        "schema": 1,
        "started_utc": utc_now(),
        "command_line": [pathlib.Path(sys.argv[0]).name] + sys.argv[1:],
        "arguments": {"samples": args.samples, "warmup": args.warmup, "block_warmup": args.block_warmup,
                      "settle_seconds": args.settle_seconds,
                      "levels": args.levels, "runs": args.runs, "port_base": args.port_base,
                      "litellm_samples": args.litellm_samples if args.litellm else None},
        "ports": ports,
        "processes_started": records,
        "runs": [],
    }
    status = 0
    all_samples = []
    connect_probes = []
    free = False
    try:
        busy = [port for port in ports.values() if not port_is_free(port)]
        if busy:
            raise SetupError("port(s) %s on 127.0.0.1 are in use; choose another --port-base" % busy)
        environment = machine_facts(out)
        environment["java_version"] = java_version(args.java)
        environment["java_tool_options"] = os.environ.get("JAVA_TOOL_OPTIONS")
        environment["jar"] = {"name": jar.name, "bytes": jar.stat().st_size, "sha256": sha256_of(jar)}
        # One-second samples of how busy the machine is, taken while the benchmark itself is idle:
        # before the first run, at the start of every run and after the last.
        environment["cpu_busy_percent_samples"] = [cpu_busy_percent()]
        result["environment"] = environment
        if args.litellm:
            result["litellm"] = {"version": litellm_version(args.litellm), "written_against": TESTED_LITELLM}
        result["settings"] = {
            "MCP protocol revision": PROTOCOL + " (stateless: no initialize, no session)",
            "Caller identity": "static bearer tokens, made for this invocation, passed by environment variable",
            "audit.fsync": "true (the default) and false, one gateway process each",
            "audit.includeArguments": "default (false)",
            "State store": "default (memory)",
            "rateLimits": "not set (off)",
            "host.limits": "not set (off)",
            "Argument screening": "default (ENFORCE)",
            "Policy": "built-in rules, no OPA",
            "Hooks, TLS, tracing export, audit checkpoints": "not configured",
            "approval.promoteOnRetry": "default (false)",
            "Gateway worker threads": "default (32)",
            "Client": "one process per worker, one blocking socket per connection, time.perf_counter_ns around each request",
            "Client connections to the gateway": "one per worker, kept open for a whole block",
            "Samples per case": "%d, split over the workers; %d for a new approval request" % (
                args.samples, min(args.samples, NEW_CALLERS * NEW_PER_CALLER - NEW_WARMUP)),
            "Warm-up": "%d calls of each kind after a gateway start, then rounds of %d of each kind until the "
                       "gateway's JIT compiler is quiet (at most %d s, Linux only), %d requests per block" % (
                           args.warmup, SETTLE_CALLS, args.settle_seconds, args.block_warmup),
            "Percentiles": "nearest rank",
            "LiteLLM proxy": ("version %s, one block per gateway start, %d samples" % (
                result["litellm"]["version"], min(args.samples, args.litellm_samples))) if args.litellm else "not used",
        }
        result["gateway_configuration"] = {"fsync_on": render_config(ports, True), "fsync_off": render_config(ports, False)}
        base_env = dict(os.environ)
        for run_number in range(1, args.runs + 1):
            print("run %d of %d" % (run_number, args.runs), flush=True)
            log = out / ("backend-run-%d.log" % run_number)
            backend = start([sys.executable, str(HERE / "stub_backend.py"), "--port", str(ports["backend"])],
                            out, base_env, log)
            register("stand-in backend", backend, run_number)
            wait_ready(ports["backend"], "/__stats", backend, "the stand-in backend", log, 30)
            environment["cpu_busy_percent_samples"].append(cpu_busy_percent())
            # Two yardsticks, taken at the start of every run: a connection and an fsync.
            run = {"run": run_number, "connect_probe": connect_probe(ports["backend"]), "fsync_probe": fsync_probe(out)}
            connect_probes.append(run["connect_probe"]["connect_and_close_p50_ms"])
            run_samples = {}
            for fsync in (True, False):
                name = "fsync_on" if fsync else "fsync_off"
                folder = out / ("run-%d-%s" % (run_number, name.replace("_", "-")))
                if folder.exists():
                    shutil.rmtree(folder)
                folder.mkdir(parents=True)
                (folder / "aegis-latency.yaml").write_text(render_config(ports, fsync), encoding="utf-8")
                tokens = {secret: secrets.token_hex(32) for secret in SECRET_NAMES}
                gateway_env = dict(base_env, **tokens)
                print("  audit.fsync %s" % ("on" if fsync else "off"), flush=True)
                gateway = start([args.java, "-jar", str(jar), "--config", str(folder / "aegis-latency.yaml")],
                                folder, gateway_env, folder / "aegis.log")
                register("gateway, audit.fsync %s" % ("on" if fsync else "off"), gateway, run_number)
                began = utc_now()
                wait_ready(ports["gateway"], "/healthz", gateway, "the gateway", folder / "aegis.log", 120)
                one = GatewayRun(args, ctx, ports, tokens, folder, fsync, gateway_env,
                                 lambda what, process, n=run_number: register(what, process, n), gateway.pid)
                one.measure()
                stop_process(gateway)
                if not wait_free([ports["gateway"]]):
                    raise SetupError("port %d was still in use after the gateway was stopped" % ports["gateway"])
                journal = one.check_journal(args.java, jar)
                if not args.keep_journals:
                    (folder / "audit.jsonl").unlink()
                run[name] = {
                    "started_utc": began,
                    "finished_utc": utc_now(),
                    "backend_request_replayed": one.captured.decode("iso-8859-1"),
                    "after_start": one.after_start,
                    "jit_settle": one.settled,
                    "cases": one.cases,
                    "journal": journal,
                    "notes": one.notes,
                }
                run_samples[name] = dict(one.samples, discarded_after_start=one.warmup_samples)
            stop_process(backend)
            result["runs"].append(run)
            all_samples.append(run_samples)
        environment["cpu_busy_percent_samples"].append(cpu_busy_percent())
        # Every gateway process loaded the jar anew. The figures are one measurement only if the
        # jar was the same file from the first start to the last.
        environment["jar"]["sha256_at_end"] = sha256_of(jar)
    except SetupError as e:
        print("SETUP PROBLEM: %s" % e)
        status = 2
    except KeyboardInterrupt:
        print("interrupted")
        status = 2
    finally:
        for process in started:
            stop_process(process)
        free = wait_free(list(ports.values()))
    result["finished_utc"] = utc_now()
    if status == 2:
        print("ports %s free at the end: %s" % (list(ports.values()), free))
        return 2

    runs = result["runs"]
    result["summary"] = build_summary(runs, args.levels)
    gateway_runs = [run[name] for run in runs for name in ("fsync_on", "fsync_off")]
    records_all = [(name, record) for g in gateway_runs for level in g["cases"].values()
                   for name, record in level.items() if "errors" in record]
    per_call = [r["backend_connections_per_call"] for _, r in records_all if r.get("backend_connections_per_call") is not None]
    drifts = [r["drift_last_third_over_first_third"] for name, r in records_all
              if name not in ("baseline", "direct_keepalive")
              and r.get("drift_last_third_over_first_third") is not None]
    # Was the JVM still compiling while it was measured? Per gateway start: how long the warm-up
    # went on. Per measured block: the share of one processor the compiler threads used.
    settles = [g["jit_settle"] for g in gateway_runs]
    shares = [(record["jit_cpu_share"], "run %d, %s, %s, %s" % (run["run"], name, level, case))
              for run in runs for name in ("fsync_on", "fsync_off")
              for level, cases in run[name]["cases"].items() for case, record in cases.items()
              if record.get("jit_cpu_share") is not None]
    busiest = max(shares) if shares else (None, None)
    problems = []
    jar_facts = result["environment"]["jar"]
    jar_unchanged = jar_facts.get("sha256_at_end") == jar_facts["sha256"]
    if not jar_unchanged:
        problems.append("the gateway jar changed during the invocation (SHA-256 at the end: %s), so the "
                        "gateway processes did not all run the same build" % jar_facts.get("sha256_at_end"))
    for run in runs:
        for name in ("fsync_on", "fsync_off"):
            for level, cases in run[name]["cases"].items():
                for case, record in cases.items():
                    for problem in record.get("problems", []) + record.get("error_examples", []):
                        problems.append("run %d, %s, %s, %s: %s" % (run["run"], name, level, case, problem))
            if not (run[name]["journal"]["counts_match"] and run[name]["journal"]["verified"]):
                problems.append("run %d, %s: journal %s, counts %s, expected %s" % (
                    run["run"], name, run[name]["journal"]["verify_audit"], run[name]["journal"]["counts"],
                    run[name]["journal"]["expected_counts"]))
    result["checks"] = {
        "errors_total": sum(r["errors"] for _, r in records_all),
        "journals": len(gateway_runs),
        "journals_ok": sum(1 for g in gateway_runs if g["journal"]["counts_match"] and g["journal"]["verified"]),
        "journal_records_total": sum(g["journal"]["records"] for g in gateway_runs),
        "backend_connections_per_call_min": min(per_call) if per_call else None,
        "backend_connections_per_call_max": max(per_call) if per_call else None,
        "gateway_closes_backend_connection": all(
            "connection: close" in g["backend_request_replayed"].lower() for g in gateway_runs),
        "fsync_probe": {
            "bytes_per_append": runs[0]["fsync_probe"]["bytes_per_append"],
            "append_and_fsync_p50_ms": spread([run["fsync_probe"]["append_and_fsync_p50_ms"] for run in runs]),
            "append_only_p50_ms": spread([run["fsync_probe"]["append_only_p50_ms"] for run in runs]),
        },
        "connect_probe_p50_ms": spread(connect_probes),
        "drift_min": min(drifts) if drifts else None,
        "drift_max": max(drifts) if drifts else None,
        "jit": {
            "measured": bool(settles) and all(s["measured"] for s in settles),
            "gateway_starts": len(settles),
            "quiet_at_end_of_warmup": sum(1 for s in settles if s["quiet"]),
            "settle_rounds_min": min(s["rounds"] for s in settles) if settles else None,
            "settle_rounds_max": max(s["rounds"] for s in settles) if settles else None,
            "settle_seconds_max": max(s["seconds"] for s in settles) if settles else None,
            "cpu_share_max_in_a_block": busiest[0],
            "cpu_share_max_block": busiest[1],
            "blocks_above_quiet": sum(1 for share, _ in shares if share >= SETTLE_QUIET),
            "blocks": len(shares),
        },
        "ports_free_at_end": free,
        "processes_end_with_benchmark": tied,
        "jar_unchanged": jar_unchanged,
        "problems": problems,
    }
    result["all_valid"] = jar_unchanged and all(record.get("valid") for _, record in records_all) and all(
        g["cases"].get("c1", {}).get("paired_difference", {"valid": True})["valid"] for g in gateway_runs)
    with open(out / "latency-result.json", "w", encoding="utf-8") as f:
        json.dump(result, f, indent=2)
        f.write("\n")
    with open(out / "latency-samples.json", "w", encoding="utf-8") as f:
        json.dump({"unit": "nanoseconds", "runs": all_samples}, f, separators=(",", ":"))
        f.write("\n")
    with open(out / "latency-report.md", "w", encoding="utf-8", newline="\n") as f:
        f.write(build_report(result))
    print("")
    for level in args.levels:
        for fsync in ("on", "off"):
            block = result["summary"]["fsync_" + fsync]["c%d" % level]
            print("concurrency %d, audit.fsync %-3s: baseline p50 %s, allowed p50 %s, added p50 %s, added p99 %s (ms)" % (
                level, fsync, cell(block["baseline"]["p50_ms"]), cell(block["allowed"]["p50_ms"]),
                cell(block["added_p50_ms"]), cell(block["added_p99_ms"])))
    print("")
    print("result : %s" % (out / "latency-result.json"))
    print("samples: %s" % (out / "latency-samples.json"))
    print("report : %s" % (out / "latency-report.md"))
    print("ports %s free at the end: %s" % (list(ports.values()), free))
    if not result["all_valid"]:
        print("AT LEAST ONE CASE IS INVALID; see the report")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
