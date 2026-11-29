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
# Apache SkyWalking: both front doors passed

[`aegis/canonical.yaml`](aegis/canonical.yaml) is the shipped profile. [`HOW-TO-RUN.md`](HOW-TO-RUN.md)
and the files beside it are what `SkyWalkingFrontDoorsTest` used. Official
`apache/skywalking-oap-server:9.7.0` (H2 storage) answered the profile's GraphQL reads through the own
host and through Knox. Retained results are in [`results/`](results/).

## Run it yourself

The files in this folder are the kept run. To leave a gateway listening, copy them; do not start the IDE against the engine, and do not use `-Keep` as the start command. `-Keep` re-runs the test, stops the processes, and overwrites these files.

1. From the repository root: `mvn -B -Preal-engines -DskipTests install`.
2. Start the engine with section 1 of [`HOW-TO-RUN.md`](HOW-TO-RUN.md). Use a host port you choose. The port written in that file is the free port from the kept run. Image tag: `apache/skywalking-oap-server:9.7.0` with `SW_STORAGE=h2`. Wait until `POST /graphql` with `{ version }` returns HTTP 200.
3. Copy [`aegis/own-host.yaml`](aegis/own-host.yaml) to a file you do not commit. Set `host.listen.port` to `8080` and set the engine address to your port.
4. Set `AEGIS_SIGNING_KEY` (at least 32 bytes) and `AEGIS_VALIDATION_TOKEN_READER`, `AEGIS_VALIDATION_TOKEN_OPERATOR`, `AEGIS_VALIDATION_TOKEN_APPROVER`, and `AEGIS_VALIDATION_TOKEN_OUTSIDER` (each at least 16 characters). The YAML names the variables; it does not contain the secrets.
5. Start Aegis so it stays up. The full command is in [`adopters/configurations/adapters/skywalking/README.md`](../../../adopters/configurations/adapters/skywalking/README.md).

| Copy | To |
| --- | --- |
| [`aegis/knox-aegis.yaml`](aegis/knox-aegis.yaml) | `$AEGIS_KNOX_HOME/conf/aegis/skywalking.yaml` |
| [`aegis/knox-topology.xml`](aegis/knox-topology.xml) | `$AEGIS_KNOX_HOME/conf/topologies/aegis-skywalking.xml` |
| `aegis-knox3-extension/target/aegis-knox3-extension-2.0.0-SNAPSHOT-knox-bundle.jar` | `$AEGIS_KNOX_HOME/ext/` |

Replace `${KNOX_HOME}` in the topology. Replace `REPLACE_WITH_YOUR_TOKEN` with the reader token. Install Knox with [`../knox/install-knox.ps1`](../knox/install-knox.ps1) or [`../knox/install-knox.sh`](../knox/install-knox.sh) before the Knox copies.

```bash
export AEGIS_KNOX_HOME=/path/to/knox-3.0.0
../run-example.sh skywalking --keep
```

Without `AEGIS_KNOX_HOME` the Knox run is reported as skipped, never as passed.

## What the test proves

The profile is read-only: SkyWalking OAP GraphQL has no mutations in this adapter.

| Step | Caller | Call | Own host | Knox |
| --- | --- | --- | --- | --- |
| 1 | `guest` (reader) | `skywalking_list_services` | allowed; GraphQL `getAllServices` payload | allowed |
| 2 | `admin` (outsider) | the same read | Aegis denies | Knox `AclsAuthz`: HTTP 403 |
| 3 | `guest` | `skywalking_service_instances` | allowed; GraphQL `getServiceInstances` payload | allowed |
| 4 | `admin` | the same read | denied | HTTP 403 |
| 5 | `guest` | `skywalking_query_traces` | allowed; GraphQL `traces` payload | allowed |
| 6 | `admin` | the same read | denied | HTTP 403 |

## Limits of this run

The OAP in this Keep has no reporting agents, and `aegis-validation` is a placeholder service id.
Every governed read returned `[]`. The run therefore shows that SkyWalking 9.7.0 accepts the three
GraphQL documents and their variables through both front doors, and that Aegis governs them. It does
not show that a real service id resolves, that instance or trace fields map, or that the time window
selects real telemetry. A Keep with seeded telemetry is follow-up work.
