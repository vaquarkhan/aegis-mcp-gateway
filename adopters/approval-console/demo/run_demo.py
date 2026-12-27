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
"""Run the approver console demo on this computer, with real requests to decide.

It starts the demo backend, the gateway with aegis-console-demo.yaml and the console server, all
on 127.0.0.1. An operator and a client acting for a user then make four calls that the gateway
holds. The script prints the address of the console and a token for each approver, and waits.
Open the address, paste a token, and decide.

    python run_demo.py --jar ../../../aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar

Stop it with Ctrl+C. It stops the three processes and removes its work folder.

The tokens are random and are made when the script starts. They work for this run only, on this
computer only. They are printed so that they can be pasted into the console; nothing is written
to a file. With --hide-tokens they are not printed (for an automated run).
"""

import argparse
import os
import shutil
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # leave no cache folder next to the test it borrows from
sys.path.insert(0, os.path.join(os.path.dirname(HERE), "tests"))
import e2e_console  # noqa: E402  (the plumbing of the end-to-end test: start, stop, MCP calls)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--jar", required=True, help="the gateway jar (aegis-gateway-<version>-all.jar)")
    ap.add_argument("--java", default="java")
    ap.add_argument("--seconds", type=int, default=0, help="stop after this many seconds (default: run until Ctrl+C)")
    ap.add_argument("--hide-tokens", action="store_true", help="do not print the tokens")
    args = ap.parse_args()
    args.node = args.edge = args.work = None
    args.keep = False
    args.console_port = e2e_console.DEFAULT_PORTS["console"]
    args.gateway_port = e2e_console.DEFAULT_PORTS["gateway"]
    args.backend_port = e2e_console.DEFAULT_PORTS["backend"]
    run = e2e_console.Run(args)
    busy = [p for p in run.ports.values() if not e2e_console.port_free(p)]
    if busy:
        sys.exit("port(s) in use: %s" % busy)
    console = os.path.dirname(HERE)
    try:
        run.start("backend", [sys.executable, os.path.join(HERE, "demo_backend.py")], run.ports["backend"], "/jobs", 30)
        run.start("gateway", [args.java, "-jar", os.path.abspath(args.jar), "--config", run.config()],
                  run.ports["gateway"], "/readyz", 120)
        run.start("console", [sys.executable, os.path.join(console, "serve.py")], run.ports["console"], "/", 30)
        run.open_requests()
        show = (lambda token: "(not printed)") if args.hide_tokens else (lambda token: token)
        print("")
        print("The console is at  %s" % run.origin)
        print("The gateway admin base URL is already filled in:  %s" % run.admin_base)
        print("")
        print("Four requests are waiting. Sign in with one of these tokens:")
        print("  fiona, an approver:                            %s" % show(run.fiona))
        print("  gary, a second approver (for the quorum):      %s" % show(run.gary))
        print("  dana, who asked for three of the requests:     %s" % show(run.dana))
        print("")
        print("Press Ctrl+C to stop.")
        sys.stdout.flush()
        deadline = time.time() + args.seconds if args.seconds > 0 else None
        while deadline is None or time.time() < deadline:
            time.sleep(0.5)
    except KeyboardInterrupt:
        print("")
    finally:
        run.stop()
        shutil.rmtree(run.work, ignore_errors=True)


if __name__ == "__main__":
    main()
