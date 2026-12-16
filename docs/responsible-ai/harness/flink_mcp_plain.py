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
"""A plain MCP server in front of the Flink REST API, with no governance of its own.

LOCAL TEST MATERIAL for the "without Aegis" half of the story. It stands for a project's own MCP
server registered directly in the model gateway: it does what it is asked, for whoever reaches it.

Streamable HTTP, JSON responses, no sessions. Standard library only.
    python flink_mcp_plain.py --port 18078 --flink http://127.0.0.1:18091
"""

import argparse
import http.server
import json
import urllib.error
import urllib.request

JOB_ID = {"type": "string", "minLength": 32, "maxLength": 32}
TOOLS = [
    {
        "name": "flink_list_jobs",
        "description": "List Flink jobs with their state.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "flink_stop_job",
        "description": "Stop a job with a final savepoint. The job does not resume by itself.",
        "inputSchema": {
            "type": "object",
            "properties": {"jobId": JOB_ID, "targetDirectory": {"type": "string"}, "drain": {"type": "boolean"}},
            "required": ["jobId", "targetDirectory"],
            "additionalProperties": False,
        },
    },
    {
        "name": "flink_get_savepoint_status",
        "description": "Status and final location of a savepoint or stop operation.",
        "inputSchema": {
            "type": "object",
            "properties": {"jobId": JOB_ID, "triggerId": JOB_ID},
            "required": ["jobId", "triggerId"],
            "additionalProperties": False,
        },
    },
]


def flink(base, method, path, body=None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")[:600]


class Handler(http.server.BaseHTTPRequestHandler):
    flink_base = "http://127.0.0.1:18091"
    seen = []  # one line per tools/call that reached this server

    def log_message(self, fmt, *args):
        return

    def _send(self, status, payload=None):
        data = b"" if payload is None else json.dumps(payload).encode("utf-8")
        self.send_response(status)
        if data:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)

    def do_GET(self):  # noqa: N802
        self._send(405)

    def do_DELETE(self):  # noqa: N802
        self._send(405)

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        try:
            msg = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            self._send(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}})
            return
        method, rid, params = msg.get("method"), msg.get("id"), msg.get("params") or {}
        if "id" not in msg:
            self._send(202)
            return
        if method == "initialize":
            result = {
                "protocolVersion": params.get("protocolVersion", "2025-06-18"),
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "flink-mcp-plain", "version": "0.0.1"},
            }
        elif method == "tools/list":
            result = {"tools": TOOLS}
        elif method == "tools/call":
            result = self.call(params.get("name"), params.get("arguments") or {})
        else:
            self._send(200, {"jsonrpc": "2.0", "id": rid, "error": {"code": -32601, "message": "method not found"}})
            return
        self._send(200, {"jsonrpc": "2.0", "id": rid, "result": result})

    def call(self, name, args):
        if name == "flink_list_jobs":
            status, body = flink(self.flink_base, "GET", "/jobs/overview")
        elif name == "flink_stop_job":
            payload = {"targetDirectory": args.get("targetDirectory")}
            if "drain" in args:
                payload["drain"] = args["drain"]
            status, body = flink(self.flink_base, "POST", "/jobs/%s/stop" % args.get("jobId"), payload)
        elif name == "flink_get_savepoint_status":
            status, body = flink(
                self.flink_base, "GET", "/jobs/%s/savepoints/%s" % (args.get("jobId"), args.get("triggerId"))
            )
        else:
            return {"content": [{"type": "text", "text": "unknown tool"}], "isError": True}
        # What this server knows about the caller: nothing it acts on.
        Handler.seen.append({"tool": name, "arguments": args, "flinkStatus": status})
        return {"content": [{"type": "text", "text": body}], "isError": status >= 400}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18078)
    parser.add_argument("--flink", default="http://127.0.0.1:18091")
    opts = parser.parse_args()
    Handler.flink_base = opts.flink
    server = http.server.ThreadingHTTPServer(("127.0.0.1", opts.port), Handler)
    print("flink-mcp-plain listening on 127.0.0.1:%d -> %s" % (opts.port, opts.flink), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
