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
"""The job service of the model gateway tutorial: a stand-in for a backend with jobs.

It holds two jobs in memory and answers the two requests the demo tools of aegis-tutorial.yaml
make:

    GET  /jobs                 the jobs and their state
    POST /jobs/<id>/stop       stop one job

It prints one line for every request it receives, so its log shows exactly what reached the
backend. It listens on 127.0.0.1 only and has no authentication: it is a teaching backend, and
nothing else should be put behind it.

Python standard library only (Python 3.10 or newer):

    python job_service.py              # 127.0.0.1:18081, the port aegis-tutorial.yaml points at
    python job_service.py --port 18091
"""

import argparse
import http.server
import json
import re
import threading

STOP = re.compile(r"^/jobs/([A-Za-z0-9._-]{1,64})/stop$")


class JobService(http.server.BaseHTTPRequestHandler):
    """Two jobs, kept in memory for the lifetime of the process."""

    jobs = {"job-1": "RUNNING", "job-2": "RUNNING"}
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

    def do_GET(self):  # noqa: N802 (http.server naming)
        self._seen()
        if self.path != "/jobs":
            self._answer(404, {"error": "not found"})
            return
        with JobService.lock:
            jobs = [{"id": job, "state": state} for job, state in sorted(JobService.jobs.items())]
        self._answer(200, {"jobs": jobs})

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        self._seen()
        match = STOP.match(self.path)
        if not match:
            self._answer(404, {"error": "not found"})
            return
        job = match.group(1)
        with JobService.lock:
            if job not in JobService.jobs:
                self._answer(404, {"error": "no such job"})
                return
            JobService.jobs[job] = "STOPPED"
        self._answer(200, {"id": job, "state": "STOPPED"})

    def log_message(self, fmt, *args):  # the line printed by _seen is the log
        return


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, default=18081)
    args = parser.parse_args()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", args.port), JobService)
    print("job service listening on http://127.0.0.1:%d" % args.port, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
