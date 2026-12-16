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
"""Stand-in backend for the approver console demo: a few jobs, kept in memory.

It is the job service of the model gateway tutorial with two requests added, so that the demo has
a destructive action with a preview and a job name the gateway can look up:

    GET    /jobs               the jobs and their state
    GET    /jobs/<id>          one job: id, name, state, records
    POST   /jobs/<id>/stop     stop one job
    DELETE /jobs/<id>          delete one job

It prints one line for every request it receives, so its log shows exactly what reached the
backend. It listens on 127.0.0.1 only and has no authentication: it is a teaching backend, and
nothing else should be put behind it.

Python standard library only (Python 3.10 or newer):

    python demo_backend.py              # 127.0.0.1:19202, the port aegis-console-demo.yaml points at
    python demo_backend.py --port 19212
"""

import argparse
import http.server
import json
import re
import threading

JOB = re.compile(r"^/jobs/([A-Za-z0-9._-]{1,64})$")
STOP = re.compile(r"^/jobs/([A-Za-z0-9._-]{1,64})/stop$")


def first_jobs():
    return {
        "job-1": {"name": "orders-enrichment", "state": "RUNNING", "records": 48210},
        "job-2": {"name": "clickstream-sessions", "state": "RUNNING", "records": 1902233},
        "job-3": {"name": "nightly-report", "state": "RUNNING", "records": 312},
        "job-4": {"name": "search-index-rebuild", "state": "RUNNING", "records": 77005},
    }


class JobService(http.server.BaseHTTPRequestHandler):
    """Four jobs, kept in memory for the lifetime of the process."""

    jobs = first_jobs()
    lock = threading.Lock()

    def _answer(self, status, body):
        data = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _seen(self):
        print("backend received: %s %s" % (self.command, self.path), flush=True)

    @staticmethod
    def _view(job_id, job):
        return {"id": job_id, "name": job["name"], "state": job["state"], "records": job["records"]}

    def do_GET(self):  # noqa: N802 (http.server naming)
        self._seen()
        if self.path == "/jobs":
            with JobService.lock:
                jobs = [self._view(job_id, job) for job_id, job in sorted(JobService.jobs.items())]
            self._answer(200, {"jobs": jobs})
            return
        match = JOB.match(self.path)
        if not match:
            self._answer(404, {"error": "not found"})
            return
        with JobService.lock:
            job = JobService.jobs.get(match.group(1))
            if job is None:
                self._answer(404, {"error": "no such job"})
                return
            self._answer(200, self._view(match.group(1), job))

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        self._seen()
        match = STOP.match(self.path)
        if not match:
            self._answer(404, {"error": "not found"})
            return
        with JobService.lock:
            job = JobService.jobs.get(match.group(1))
            if job is None:
                self._answer(404, {"error": "no such job"})
                return
            job["state"] = "STOPPED"
            self._answer(200, self._view(match.group(1), job))

    def do_DELETE(self):  # noqa: N802
        self._seen()
        match = JOB.match(self.path)
        if not match:
            self._answer(404, {"error": "not found"})
            return
        with JobService.lock:
            job = JobService.jobs.pop(match.group(1), None)
        if job is None:
            self._answer(404, {"error": "no such job"})
            return
        self._answer(200, {"id": match.group(1), "name": job["name"], "state": "DELETED"})

    def log_message(self, fmt, *args):  # the line printed by _seen is the log
        return


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, default=19202)
    args = parser.parse_args()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", args.port), JobService)
    print("demo backend listening on http://127.0.0.1:%d" % args.port, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
