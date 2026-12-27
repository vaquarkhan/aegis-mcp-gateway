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
# Security scans (GitHub Code Scanning, Dependabot and Secret Scanning APIs): profile supported, no real two-door run yet

Status: **contract-tested only**. No retained real two-door run exists for this profile. Nothing in
this folder was captured from a run, and there is no `results/` folder.

Aegis loads and governs
[`security-scans.yaml`](../../../adopters/configurations/adapters/security-scans/security-scans.yaml), a
Responsible AI workload profile for an agent that reads GitHub security alerts, dismisses or reopens
them, and deletes a code scanning analysis.
[`SecurityScansProfileTest`](../../aegis-examples/src/test/java/io/github/vaquarkhan/aegis/examples/SecurityScansProfileTest.java)
in the default build checks every request the profile renders and the governance around it against a
local contract harness. That test never contacts GitHub.

## Files in this folder

| File | What it is |
| --- | --- |
| [`aegis/canonical.yaml`](aegis/canonical.yaml) | exact reference copy of the shipped profile, not configuration captured from a run |
| [`aegis/own-host.yaml`](aegis/own-host.yaml) | written by hand: the shipped profile plus a loopback listener and one static token per person |
| [`HOW-TO-RUN.md`](HOW-TO-RUN.md) | written by hand: how to try the profile against a test repository of your own |

There is no `aegis/knox-aegis.yaml` and no `aegis/knox-topology.xml`. In the other folders those two
files are what a Knox run loaded. No Knox run of this profile has happened, so there is nothing to keep.

## What the contract test proves

- The method, path, query and JSON body of all ten tools, as the GitHub REST API documents them.
- The dismissal values are exactly GitHub's documented ones, and any other value is refused.
- A security reader may read and is refused every write.
- A triager's write stops with `APPROVAL_REQUIRED`. After a different person approves, the same call
  runs once, and a second use of the same approval is refused.
- A triager cannot delete an analysis. A maintainer can, with an approval and a dry-run receipt. The
  dry run reads the exact analysis and deletes nothing.
- The secret scanning tool returns the new state of the alert and never the secret that GitHub sent back.
- A call for a repository outside the allow-listed patterns is denied for every role.
- An argument that links to a host outside the egress allow-list is refused.

It does not prove that GitHub accepts these requests, that the token permissions are sufficient, or
that the response shapes are what the test harness returns.

## What a real two-door run needs

1. A GitHub token with the Code scanning alerts, Dependabot alerts and Secret scanning alerts
   permissions (read and write) on a test repository that can be written to freely. A fine-grained
   personal access token limited to that one repository is enough.
2. Seed data in that repository, created outside Aegis: code scanning enabled with at least one
   alert and one analysis that the run may delete, a Dependabot alert, and a secret scanning alert
   with a token that is already revoked.
3. A front-door test in `examples/aegis-validation`, like `CouchdbFrontDoorsTest`, that points the
   repository patterns in the policy at the test repository and maps the harness personas to this
   profile's groups. The harness has a reader, an operator, an approver and an outsider. This
   profile's delete needs a maintainer, so the operator has to carry the maintainer group, or the
   harness needs a fifth persona.
4. Network access from the test machine to `api.github.com`, and for the Knox door a stock Apache
   Knox 3.0.0 with `AEGIS_KNOX_HOME` set.

Until that run is kept, this profile stays in the "not run" rows of the
[adopter catalog](../README.md).
