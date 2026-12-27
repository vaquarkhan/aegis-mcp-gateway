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
# Changelog

## 2.0.0 (unreleased)
- **Audit journal, single caller (#227):** with `audit.fsync` on, the group-commit gather window
  now opens only while appends overlap. A journal with a single caller forces each record at once
  instead of waiting one millisecond first, which took about 2.2 ms off an allowed READ and 1.1 ms
  off a denied or held call for one caller on Linux. Concurrent callers group as before. See F59.
- **Keep-alive latency on Linux (#225):** the own-host server now sets the JDK property
  `sun.net.httpserver.nodelay` unless the operator set it. Without it, every call on a kept-open
  connection waited about 50 ms on Linux for a delayed acknowledgement, whatever the call did.
  `KeepAliveLatencyTest` starts the gateway in a JVM of its own and fails when the median call on
  one kept-open connection is 20 ms or more.
- Responsible AI agent harness defaults to open-source `oss-llama` (Ollama + LiteLLM in
  `docs/responsible-ai/docker/`). Override with `AEGIS_RAI_MODEL`. No Amazon Bedrock dependency.
  Docker smoke: `docs/responsible-ai/docker/validate.ps1`. Provider recipes:
  `docs/responsible-ai/PROVIDERS.md`.
- `docker build` works from Windows and Linux checkouts: the image build strips CRLF from text
  sources before Maven/Spotless, and `.gitattributes` keeps source files LF on every OS so Docker
  Desktop (Linux containers) is not tripped by Windows line endings.
- A ci-cd-review workload profile for the GitHub Actions API ships as contract-tested configuration
  (Closes #141). Ten tools: five reads, four approved writes (re-run a workflow, re-run failed jobs,
  cancel a run, approve or reject pending deployments), and one workflow-run delete that also needs a
  dry-run receipt. Log-download endpoints are not exposed. `CiCdReviewProfileTest` drives every tool.
  With issue-triage and security-scans, all three named Responsible AI workload profiles from #141 now
  ship. The deployable adapter inventory is now 30 configurations and 153 tools. A real two-door run
  against GitHub is not in this tree.
- A security-scans workload profile for the GitHub Code Scanning, Dependabot and Secret Scanning
  APIs ships as contract-tested configuration (Refs #141). Ten tools: five reads, four approved writes
  (update a code scanning alert, dismiss or reopen a Dependabot alert, resolve a secret scanning
  alert), and one analysis delete that also needs a dry-run receipt. No tool reads a secret scanning
  alert, and the secret scanning write returns only the new state. `SecurityScansProfileTest` drives
  every tool.
- **Signed-identity quickstart (#182):** `adopters/integrations/litellm/signed-quickstart/` ships
  ready Aegis and LiteLLM configs plus `quickstart.py up` so the JWT/JWKS claim-to-group path comes
  up locally in one command. The model gateway tutorial and Responsible AI integration guide point
  to it.
- **Approve or decline from chat and mail (#181):** optional `approval.notify.consoleUrl` puts
  `openUrl` / `approveUrl` / `declineUrl` on notification events so a mail or chat bridge can open
  the reference console on that request. Links carry only the request id (and an intent hint); never
  a credential. See F62.
- **Approver console coverage notes (#179):** the reference console README states that Safari and
  a real screen reader were not run on the maintainer matrix, and pins HTTP 500/503 handling in
  unit tests and the browser self-test (live broken-gateway 5xx remain out of e2e).
- **Approval notification worker pool (#178):** `approval.notify` delivers events on a small
  bounded background pool instead of a single thread, so a slow receiver does not delay later
  events. Still best effort, two attempts, one endpoint. See F49.
- **StateStore compare-and-set (#177):** `StateStore.compareAndSet` on memory, Derby and
  PostgreSQL. Grant use advances the grant's stored `uses` count in one CAS; preview/receipt
  writes and decisions CAS the request record so a concurrent stale pending write cannot undo a
  decision. In-memory conditional entry writes take one monitor so the read and write are one
  critical section. See F61.
- **Full approval queue is `RATE_LIMITED` (#176):** when a caller has already opened 100 new
  approval requests in an hour, the tool call is denied with `RATE_LIMITED` (step 6), not
  `APPROVAL_REQUIRED`, so clients can back off without parsing the reason. See F60 and
  `docs/DENY-CODES.md`.
- **Audit journal group commit (#175):** with `audit.fsync` on, concurrent appends share one
  `force` for records that join the gather window; each caller still returns only after its own
  record is durable (S7). See F59.
- **Pinned HTTP connection reuse (#174):** optional `egress.reuseConnections` (default off). When
  enabled, `PinnedHttp` may keep-alive reuse a socket only for the exact address the egress pin
  approved on that call; every call still resolves and classifies DNS answers, so a rebinding
  answer that fails the check never uses the pool. Ignored with `egress.proxy`. See S8 and F58.
- **JDBC metadata identity and exact scoping (#74):**
  - `jdbc_list_tables` and `jdbc_describe_table` normalize catalog, schema, and table identifiers against `DatabaseMetaData` identifier rules, fail closed on ambiguous case matches or missing schemas when multiple schemas define the same table, and return resolved `catalog`, `schema`, and `table` fields on `jdbc_describe_table`.
  - Exact `schema` and `table` filters escape SQL `LIKE` wildcards (`%` and `_`) using `DatabaseMetaData.getSearchStringEscape()`, failing closed when a wildcard character is present and the driver provides no usable escape character.
  - Added `maxMetadataRows` (default `max(10000, maxRows + 1)`) so metadata scans fail closed rather than returning partial results, and primary-key lookups fail closed when primary-key rows exceed `maxRows`.
  - Updated shipped Hive and Calcite adopter profiles (`hive.yaml`, `calcite.yaml`, and their `own-host` / `knox` copies) to require `schema` on `jdbc_list_tables` and `jdbc_describe_table` and bind `schema` + `table` resource pointers (`<prefix>:table:<schema>.<table>`).

- `host.cors.routes` (`mcp`, `admin` or both; for example `[admin]`) limits the CORS policy to the
  listed routes, so the origin of an approver console is not allowed on the MCP endpoint of the
  gateway's own listener. Without the key nothing changes. An unknown value, an empty list, or the
  key without `allowedOrigins` stops startup. It does not change `server.allowedOrigins`, which
  stays one list for the MCP handler and the admin API, and it does not apply behind Apache Knox.
  See `docs/CONFIGURATION.md`.
- Approvals API additions for an approver's screen, all additive. `GET /whoami` answers the
  caller's own name, whether the identity is delegated, and the sources it approves. A pending
  request read by a caller who could decide it carries `grantable`: the limits a grant may have, or
  the reason the grant route would refuse. The list answers and the read of one request carry
  `serverTime`. An existing field keeps its meaning. See `docs/APPROVALS-API.md`.
- `claimGroups[].mapFile` (#149) reads the map from a claim value to a group from a JSON file at
  startup, validated like an inline `map`. A missing file, a file that is not a JSON object, an empty
  one or a bad entry stops startup with the entry named, and so does `map` together with `mapFile`
  on one rule. `adopters/integrations/litellm/team_map.py` builds the file from LiteLLM's team list;
  it sends the admin key only to an https or loopback address, follows no redirect, and writes
  nothing when two teams share an alias.
- Aegis can be registered as one MCP server in LiteLLM proxy 1.105.0 (#138). The recipe, the two
  configuration files and a conformance test for list and call are in
  `adopters/integrations/litellm/`. The test is bound to that LiteLLM version. See
  `docs/RESPONSIBLE-AI-INTEGRATION.md`.
- Aegis behind a model gateway, run end to end once (2026-12-11), on one machine, with a local
  LiteLLM 1.105.0 proxy started from LLMAO's code with LLMAO's hooks, a model on Amazon Bedrock and
  a local Apache Flink 1.20.1 MiniCluster, with test names as requester and approvers. It was not
  run behind Knox, with LLMAO's portal or with a token issued by the ASF. The write-up and its
  evidence are in `docs/responsible-ai/`.

- A stdio MCP child that exits after a timeout no longer fails the next call on the replacement
  child. The reader of the stopped process ignores that exit once the client has started a new one.
- A second JWT issuer (`host.identity.secondary.jwt`, #163) is tried only when the primary identity
  refuses the request. Each issuer keeps its own issuer, audience, algorithms and key. Startup logs
  a warning that a person must carry the same name on both issuers.
- `approval.promoteOnRetry` (off by default, #163) lets the same caller complete an approved call by
  repeating it, without collecting the token from the admin API. The journal marks such a call with
  `approvalPromoted`. An approved request whose token expired unused no longer blocks a new request
  for the same call.
- Approval records carry the request id and trace id of the call that opened the request (#144).
  The approval routes return those ids. A held call's journal record, and a dry run that opens a
  request, name the request with `approvalRequestId`. A request reused by a later call keeps the
  ids of the call that opened it. Requests stored before this change still load and still verify.
- `approval.notify` (off unless `url` is set, #145) posts a signed event when a request opens and
  when it is decided. The event names the request and holds no argument map, preview, token or
  receipt. Delivery is best effort and never changes a call or a decision. Results are counted in
  `aegis_approval_notifications_total`.
- `vrp.previewOnHold` (off by default, #146) lets a client that sends no control value complete a
  DESTRUCTIVE call: the gateway runs the dry run when the call is held, shows the preview to the
  approvers, and keeps the receipt for the repeated call (`receiptOrigin: gateway`). Startup fails
  if the switch is on and `vrp.enabled` is false. With the switch off, a DESTRUCTIVE call still
  needs the client's own receipt. MUTATE is unchanged.
- `resources[].lookup` (#147) adds a second typed resource read from a READ tool of the same
  source, so policy can name a Flink job by name after its id changes. The lookup is off unless
  configured. It sends only the selected value, journals `LOOKUP_INTENT` before the backend is
  contacted, fails closed with `SCOPE_DENIED`, and binds the looked-up resource into approvals,
  receipts and `resolvedResources`. A scope denial after a lookup names the resource type, not the
  value. The offline policy test takes the value from the case (`lookups`).
- `--evidence <requestId>` (#148) verifies a journal and writes everything it holds about one
  request as one JSON document: the call records, the approval records linked to them, the head
  hash, optional records of another JSON-lines log, and a digest. The journal is read once.
  `journal.verified` is `chain`, or `chain+checkpoints` when `--checkpoints` is given. A journal
  or checkpoint file that does not verify writes no bundle. An unknown request id exits 3.
- `approval.quorum` and `approval.quorumBySource` (#151) set how many different approvers a class
  needs. A request stays pending until then. Each approval is journaled as `APPROVAL_DECISION` with
  `approvalCount` and `approvalsNeeded`. One decline closes the request. The same person, however
  the name is spelled, counts once. A vote counts only after the journal holds it. Startup warns
  when a source has a quorum, because group membership cannot be counted. With no quorum configured,
  one approver still decides.
- `approval.grants` (off unless the section is present, #150) lets an approver answer a request
  with a time-boxed grant: `POST /approvals/{id}/grant` with `ttlSeconds` and `maxUses`. A grant
  covers the same caller, the same tool and exactly the resources the request named; the other
  arguments may differ between uses. It is limited by `maxTtlSeconds` (default 3600, at most 86400),
  `maxUses` (default 10, at most 100) and `classes` (default `MUTATE`; never `READ`). A call that
  names no resource, and a request that needs a quorum, cannot be granted. Each use is journaled
  with `grantId`, `grantUse` and `approvedBy`. Taking a use checks the grant again: a call at or
  after the end time, beyond the last use or after a revocation gets no use and opens an approval
  request as usual. `GET /approvals/grants`, `GET /approvals/grants/source/{source}` and
  `POST /approvals/grants/{grantId}/revoke` list and end grants; a revocation is journaled as
  `GRANT_REVOKED` before it takes effect. New request status: `GRANTED`.

- Claim-to-group rules map verified JWT claims to Aegis groups
  (`host.identity.jwt.claimGroups`, #137). A `prefix` rule maps a string or list claim, a
  `whenTrue` rule maps a boolean claim, and a `map` rule maps an exact value. The claim can be a
  nested path such as `/act/sub`. The rules were exercised with locally signed tokens shaped like
  an ASF sign-in result, not with a token issued by the ASF.

- A named, authenticated client can state which user a call is for
  (`host.identity.assertion`, #139). The result is always a delegated identity, so it
  can never approve. The trusted client is believed; the user is not verified.

- A request id from the calling system is journaled as `correlationId`, exported on the
  span, and used as the trace id when it is a UUID and no `traceparent` was sent
  (`server.correlationHeader`, #140). A valid configured header wins over a client's
  `_meta` correlation id.

- Approver groups can be set per source, and `GET /approvals/source/{source}` lists one
  project's pending requests (`access.approverGroupsBySource`, #142). Pending lists are
  oldest first, capped at 500 and no longer hidden behind decided requests. The routes a
  portal calls are in `docs/APPROVALS-API.md`.

- An issue-triage workload profile for the GitHub Issues API ships as contract-tested
  configuration (#141). Ten tools: five reads, four approved writes, and one comment delete
  that also needs a dry-run receipt. `IssueTriageProfileTest` drives every tool. A real
  two-door run against GitHub is not in this tree.

- Source NOTICE now contains project attribution only; trademark guidance is in the README.
  All four shaded bundles assemble binary-specific LICENSE/NOTICE files without resource collisions,
  retain upstream and nested legal texts, and verify their legal content and dependency inventory
  during `mvn verify`. The source LICENSE contains only Apache-2.0; pgJDBC and OnGres terms
  appear in generated binary legal files. Version-pinned reviews include native and pre-shaded components.
- CodeQL hygiene: ERROR audit-path logs sanitize request ids via `LogSafe`; result-handle ciphertext
  buffers use `Math.addExact`; admin path splitting no longer uses anchored slash `replaceAll`; the
  JWT weak-RSA test documents an intentional 1024-bit key; the JDBC flood test uses a prepared
  statement. The SBOM aggregate job continues on Maven Central 429 flakes (tracked with #49).
- SkyWalking 9.7.0 now has a retained two-door run. `SkyWalkingFrontDoorsTest` starts the official
  OAP image with H2 storage, governs the three GraphQL reads through the own host and Knox, and
  asserts structured GraphQL data lists and the retained audit chains; the OAP has no reporting
  agents, so the run proves schema and variable compatibility, not non-empty telemetry mapping.
  The keep gate refuses to keep a run whose audit journals fail `--verify-audit`. The catalog
  wording is now 29 retained runs: 28 adopter profiles plus the Spark and Iceberg tutorial scenario.
  The 28 in the older entries below is the count before this run.
- Hello World reports ready only after both the gateway and the inventory service answer, and the Bash
  launcher no longer needs `seq`. Generated Knox tutorials stop the demo LDAP process their shell started,
  and Kiro setup explains how to Base64-encode the local Knox demo credentials.
- A self-contained Hello World starts the example inventory service and leaves Aegis listening, and the
  generated tutorials put the source plugin jar on the classpath and read Knox's exported certificate
  from the Knox installation.
- The Kafka tutorial reads Apache's GPG-style SHA-512 file and tells the Connect terminal to set
  `KAFKA_HOME`. The Spark and Iceberg Knox script stops the demo LDAP process it started.
- Tutorial wording now matches the scripts and the retained Iceberg Keep. The Spark and Iceberg IDE
  README uses the reader token you set, the Keep attests one reader scope denial, the local tutorial
  index links to the repository folder, and the Kafka and Spark clients are 59 and 38 lines.
- A2A stays an opt-in two-door test. It is not counted in the 28 retained runs, because this tree
  has no saved A2A results and the test is skipped without `AEGIS_A2A_PYTHON`.
- `-Keep` copies a run only when both doors passed with no skipped tests and the new transcripts, audits,
  and configurations are all present. Hello World does not report ready while the inventory service is down.
  The catalog wording is 28 retained runs: 27 profiles plus the Spark and Iceberg tutorial scenario.
- The Spark and Iceberg retained run is dated 2026-10-04 (US Central). The HBase front-door test pins
  the only published `dajobe/hbase` digest.
- Cursor and Kiro setup now says which JSON to copy into the open project, and that the agent is on
  Aegis only after the gateway is still listening and the editor lists that server's tools.
- Adopter READMEs now say which file to copy, where it goes, and which command leaves the gateway
  listening. The catalog YAML hostnames are not a local engine, and `run-example -Keep` remains the
  test that stops its processes and overwrites retained evidence.
- Atlas, Cassandra, Impala, and Paimon are the remaining product-stack runs, listed under
  [Future roadmap: remaining target verification](docs/ROADMAP.md#future-roadmap-remaining-target-verification).
- Ranger Admin 2.9.0 now has a retained two-door run. `RangerFrontDoorsTest` starts the official
  Admin and database images, governs the public v2 service and policy reads through the own host and
  Knox, and deletes a scratch policy only after approval.
- HiveServer2 4.0.1 now has a retained two-door run. `HiveFrontDoorsTest` starts the official
  Hive image, governs JDBC reads through the own host and Knox, and refuses a write smuggled into
  the read-only SQL tool.
- Getting-started and tutorial fixes for a first run on Windows: the Hello World page starts the
  inventory service and Aegis, the Kafka start script survives a JVM stderr banner, connector
  registration has a PowerShell command, and the Spark and Iceberg Knox steps trust the exported
  certificate without leaving the tutorial directory. Generated project tutorials define `$REPO` and
  state that `-Keep` overwrites retained evidence and does not leave a gateway listening. The Spark
  and Iceberg SDK client imports `httpx2`, which is what `mcp` 2.2.0 installs.
- The Superset front-door test seeds two charts from a local SQLite table when the public
  example-data download is unavailable, so the own-host run does not depend on that host.
- The validation report now points later runs, typed sources, and distribution follow-up at the roadmap.
- GitHub Pages renders Mermaid diagrams in the architecture and tutorial pages.
- The architecture sequence diagram no longer uses a semicolon inside a message, which Mermaid 11.12.0 treats as the end of the statement.
- Repository links on the published site use the branch GitHub Pages is building, so replacing that branch does not leave the site pointed at a removed name.
- The OTLP drain test's local collector reads the POST off the accept thread and answers with a
  fixed-length body, so a Windows JDK does not time out the export and report zero spans.
- Host trust anchor for the server catalog: `--require-server-catalog <review.pub>`,
  `AEGIS_REQUIRE_SERVER_CATALOG_KEY` or `-Daegis.requireServerCatalogKey` (an absolute path, read from
  the host environment) makes `serverCatalog` mandatory and fixes its review key, so editing the
  configuration cannot drop or swap the catalog.
- Rollback protection for signed files: the server catalog, `catalog.manifest` and break-glass orders
  accept an optional signed `"serial"` (`--serial <n>` on `--server-catalog-create`,
  `--manifest-create` and `--break-glass-create`). The highest accepted serial per kind is kept in the
  state store (`SignedSerial`) through the optional `HighWaterStateStore` capability; a lower or
  missing serial is then refused at startup. The bundled memory, Derby and PostgreSQL providers make
  the update atomic; an external provider without that capability refuses numbered files rather than
  weakening rollback protection. Durable with
  `derby-local` and `postgres` state. One atomic high-water update means a candidate that arrives
  after a higher serial is refused across PostgreSQL replicas.
- Offline policy test: `--policy-test <aegis.yaml> <cases.json>` evaluates callers, tools and arguments
  through exposure, schema, resource, scope and policy steps without a backend, audit or approval
  (`GovernanceEngine.explain`), and exits 1 when a case does not match its `expect`.
- Egress for plugin sources: `ToolSource.configuredEndpoints()` (a default method, so existing plugins
  compile unchanged) lets a plugin report its configured endpoints. The Kafka Admin source reports each
  bootstrap server as `tcp://host:port` and the Spark Connect source its server; their configured
  hosts join the allow list like an HTTP `baseUrl`, and every call checks them and every DNS answer.
  Kafka brokers advertised after bootstrap are constrained by listener configuration and network policy.
  A malformed
  `bootstrapServers` entry now stops startup.
- Step-up for tool scopes: on the own host, a JWT caller refused for missing `actionScopes` gets HTTP
  403 with `WWW-Authenticate: Bearer error="insufficient_scope", scope="<route scopes> <tool scopes>"`;
  the body is still the JSON-RPC result with `SCOPE_DENIED`.
- Token exchange: an inspectable three-part issued JWT must carry a non-blank string `sub` equal to the
  caller's subject; a compact encrypted JWE is refused because its subject cannot be checked.
- Knox host: a topology whose Aegis configuration failed to load now tries again on a later request
  once 10 seconds (`KnoxGatewayRegistry.RETRY_AFTER`) have passed, so a corrected file takes effect
  without redeploying the topology. A built gateway is still kept until the topology is undeployed.
- New tests: `tracing.otlp` wiring end to end against a local collector
  (`GatewayFactoryTest`), and a real second JVM refused by the Derby lock (`DerbyStateStoreTest`).
- Module reference page: each module now opens with what it is, why it exists, what you get and when
  to use it, and the module map has an at-a-glance table.
- Priority-zero security remediation: bounded wildcard evaluation fails closed instead of treating an
  exhausted matcher as an unmatched allow; promotion explicitly documents and reports at-most-once
  approval/receipt consumption when audit intent cannot be recorded; duplicate S19 evidence is renamed
  H12; and unbound G03 validation is `recorded-unattested` pending candidate-bound raw evidence.
- Per-tool OAuth action scopes: `tools[].actionScopes` requires exact verified scopes at step 2, before
  resource scopes, policy, approval, credentials and the backend (`SCOPE_DENIED` with
  `requiredActionScopes` and `missingActionScopes`). Verified JWT scopes now ride on `CallerIdentity`
  (names only); static, SPIFFE, stdio and Knox identities carry none, so they are denied scoped tools.
  The requirement joins the approval and dry-run binding only when present, so bindings of unscoped
  tools are unchanged.
- Offline signed server catalog (`serverCatalog`, off by default): an Ed25519-signed register of which
  configured sources start, bound to each source's configuration digest, with each server's exact tool
  pins. Non-ACTIVE servers are never constructed or discovered; unpinned tools are never bound;
  pinning becomes signed-only: an inline or manifest pin the catalog does not carry, including a
  `prompt:` pin, stops startup. Startup-only, with no admin route and no runtime URL registration.
  Validated against real Flink, Iceberg, Spark and Kafka through the own host and Knox 3.0.0; the
  real-engine harness gains `SignedServers`, `FrontDoor.catalog`, and run records kept per scenario folder.
- [examples/break-glass-mcp-servers](examples/break-glass-mcp-servers/README.md): four independent
  break-glass MCP servers (Spark, Kafka, Iceberg, Flink), one folder each. In every folder the
  checked-in `aegis.yaml` is the server: the shipped profile with local addresses plus `catalog`,
  `serverCatalog` (with a commented `breakGlass` block) and `host`. Each folder has its own engine
  launcher and `Run-EndToEnd.ps1`, `Start-McpServer.ps1` and `Stop-McpServer.ps1`; `Run-All.ps1` runs
  all four. Locally, 2026-10-07: 4 of 4 servers passed (68 checks against real engines; denials must carry the
  expected Aegis deny code, and an order signed with the review key is refused). Results stay in the
  git-ignored `run/` folders.
- Break-glass containment orders (`serverCatalog.breakGlass`): signed with a separate key, contain-only,
  at most 24 hours, and an expired order refuses startup. New offline commands:
  `--server-catalog-create`, `--server-catalog-verify`, `--break-glass-create`, `--break-glass-verify`
  (sign with `--manifest-sign`).

- Clarified [docs/COVERAGE-0.1-VS-2.0.md](docs/COVERAGE-0.1-VS-2.0.md): 0.1 naming (not “1.0”), product-shape
  table, 152/155/165 arithmetic, Kafka+Connect under one profile, and Keep vs coverage distinction.
- Track Hive, Paimon, Cassandra, Ranger, Impala, and Atlas two-door Keeps only on
  [docs/ROADMAP.md](docs/ROADMAP.md); removed incomplete `HiveFrontDoorsTest` scaffold (no half-done Keep code).
- Force-track retained Keep `*-transcript.log` files under `examples/adopters/*/results/` (global `*.log`
  ignores previously dropped them from commits and broke documentation link checks).
- JDBC `driverClass` loads with the thread context class loader so engine drivers supplied as Knox/own-host
  plugin jars resolve at startup (Hive FrontDoors and other JDBC adopters).
- Spark Connect `missingTokenEnvironmentFailsStartup` test normalizes line endings before patching shipped YAML
  (Windows CRLF no longer skips the `tokenEnv` injection).
- Regenerated all 25 IDE project tutorials from kept two-door runs (`tools/build-project-tutorials.py`).
- Roadmap: explicit **Future work: remaining target verification** for Hive, Paimon, Cassandra, Ranger,
  Impala, Atlas (with acceptance criteria), plus future typed sources (Arrow/Beam) and D7/D28. Hive
  `apache/hive:4.0.1` HS2 Docker + beeline connectivity proven; FrontDoors Keep remains roadmap work
  ([ADOPTER-REAL-ENGINE-STATUS.md](docs/evidence/ADOPTER-REAL-ENGINE-STATUS.md)).
- HTML [Hello World guide](docs/guide/hello-world.html): how to add Aegis to an IDE development cycle and put
  governed MCP in front of an existing MCP server or Apache project; linked from the landing page,
  handbook, and developer guide.
- HTML [security and threat-model guide](docs/guide/security.html) for GitHub Pages: trust zones Z1 to Z6,
  STRIDE/TM01-TM10, OWASP MCP handling, S1 to S31 highlights, and the 227-test validation summary; linked
  from the landing page, handbook, developer guide, and README.
- Clarified remaining adopter Keep vs ASF process: Hive is already JDBC (same family as Calcite);
  Spark Connect is not a generic gRPC path for Atlas/Ranger/Arrow/Beam; Arrow/Beam/Hudi/Ozone/Kudu false
  HTTP facades remain **closed defects** (removed), with typed sources listed as future features.
  ASF provenance/SBOM/grant/publish items moved out of the day-to-day engineering defect list in
  [docs/ROADMAP.md](docs/ROADMAP.md) and [docs/evidence/ADOPTER-REAL-ENGINE-STATUS.md](docs/evidence/ADOPTER-REAL-ENGINE-STATUS.md).
- FrontDoors defect follow-ups: Superset chart-id seeding parses `result[].id` only and confirms charts
  via GET; `superset_get_chart` + TOOL dry-run for delete; Doris `show_proc?path=/` and
  `/backends` path corrections (inventory now 116 adapter tools).
- Generated IDE-ready tutorials for the ten newly Keep-verified adopters (Airflow, CouchDB, Doris, Druid,
  Hadoop, HBase, NiFi, Pinot, Storm, Superset), bringing the project-tutorial set to twenty-five plus
  Spark+Iceberg. See [docs/TUTORIALS.md](docs/TUTORIALS.md).
- Plain-language [tutorials README](adopters/tutorials/README.md) and per-project `ide/README.md` files
  explaining what the VS Code / Kiro / Cursor MCP JSON files mean for new users; developer README in
  each core Maven module (for example [aegis-config/README.md](aegis-config/README.md)); Helm chart
  README expanded with install and values examples.
- Real two-door Keep runs retained for Airflow 2.9.3, Doris 4.1.3, Druid 28.0.1, Storm 2.6.2, and
  Superset 4.0.2 (own host and Knox), in addition to the earlier Docker Keep set (CouchDB, Pinot,
  Hadoop HDFS, HBase, NiFi). Stack-blocked adapters remain Atlas, Cassandra, Hive, Impala, Paimon,
  and Ranger. See [docs/evidence/ADOPTER-REAL-ENGINE-STATUS.md](docs/evidence/ADOPTER-REAL-ENGINE-STATUS.md).
- New configuration-driven architecture: one governance engine (`aegis-engine`), MCP protocol for the
  2025 and 2026-07-28 revisions (`aegis-mcp`), strict declarative configuration (`aegis-config`), and
  two front doors: the own-host gateway (`aegis-gateway`) and an optional Apache Knox 3.0 extension
  (`aegis-knox3-extension`).
- The 0.1 per-engine Java modules (`mcp-gateway-core`, `mcp-gateway-dist`, `mcp-adapter-*`) are
  removed from this line. Their 2.0 successors are named configuration profiles under
  `adopters/configurations/` and shared typed sources (JDBC, ZooKeeper, Spark Connect, Kafka Admin).
  The 0.1 source remains in Git history. See [docs/HISTORY.md](docs/HISTORY.md) and
  [docs/COVERAGE-0.1-VS-2.0.md](docs/COVERAGE-0.1-VS-2.0.md).
- Arrow, Beam, Hudi, Kudu, and Ozone are planned typed sources and are not part of this release.
- Stricter startup validation: enumerated values (`unlistedTools`, rule `effect`, credential `type`,
  `era`, `catalog.mode`, screening and hook modes, `defaultClass`, `server.versions`) accept only their
  documented names; the OPA URL is checked like other off-host endpoints, including `egress`; OAuth
  metadata keys without `oauth.resource` stop startup.
- Per-caller backend credentials: `credentials.type: token-exchange` exchanges the caller's verified
  inbound JWT for a backend-audience token (RFC 8693) on each call, with caching, a subject check and
  no fallback. Verified against Keycloak 26.8.0 standard token exchange
  ([evidence](docs/evidence/TOKEN-EXCHANGE-KEYCLOAK.md)). Own host only.
- New `aegis-source-a2a` plugin (`type: a2a`): one A2A 1.0 agent as one governed tool over JSON-RPC
  `SendMessage`, with a same-origin rule for the card's endpoint. Verified through both front doors
  against an agent built on the official `a2a-sdk` 1.2.1 (`A2aAgentFrontDoorsTest`); new profile
  `adopters/configurations/a2a/`.
- New command `--openapi-draft <openapi> <draft.yaml>`: a reviewable configuration with every tool
  `DESTRUCTIVE` and a deny-all policy. Run on the Apache Iceberg 1.10.1 REST catalog document against
  the official catalog server (`OpenApiDraftIcebergTest`).
- Input schemas: local `$ref`s are resolved and enforced; a remote `$ref` is never fetched and the
  call is denied with `INVALID_INPUT`. Regression tests for bug classes published against other MCP
  gateways (remote `$ref`, expression-language response filters, run-time backend registration).
- Reference hook services in `adopters/hooks/` (PII guard, secrets guard, change window; Python
  standard library), with a live end-to-end run against the gateway jar that CI repeats on every push.
- Fix outbound HTTP redirect handling: `BoundedHttp` returns 3xx status with an empty body instead of
  failing while reading a closed stream (downstream MCP proxy and egress tests).
- Fix Knox adopter runs: `run-example.ps1` / `run-example.sh` build typed-source `plugin.classpath`
  artifacts with `-Preal-engines` before front-door tests; document 0.1 versus 2.0 engine coverage in
  [docs/COVERAGE-0.1-VS-2.0.md](docs/COVERAGE-0.1-VS-2.0.md); retain [2026-10-05 E2E validation](docs/evidence/E2E-VALIDATION-2026-10-05.md).
- Container image (`Dockerfile`, non-root, digest-pinned bases) and a Helm chart (`charts/aegis`,
  StatefulSet with one journal volume per replica, render-time safety checks). The chart is linted and
  schema-checked and its rendered configuration starts the gateway; the image is built in CI, not
  locally.
- `SECURITY.md` describes the advisory process after a report: triage with CVSS 4.0, fix in the
  advisory's private fork with a regression test, release, then advisory and CVE.
- Product [threat model](docs/THREAT-MODEL.md) with trust-zone SVG
  ([`aegis-threat-model.svg`](docs/assets/aegis-threat-model.svg)), DFD, STRIDE-by-zone analysis,
  detailed TM01-TM10 abuse cases, OWASP MCP handling matrix, and
  [security validation evidence](docs/evidence/SECURITY-VALIDATION.md) documenting the 227-test
  focused S1-S31 suite and per-class proof catalogue; linked from Security, Handbook, Validation,
  and governance mapping.
- Test rename: `KnoxAclBodyBlindnessTest` is now `KnoxAclRouteScopeTest` (same assertions).
- New key `output.allowBinary` (default `false`): tool results with image, audio or blob parts are
  withheld unless allowed. Existing tools that return images need `output.allowBinary: true`.
- One audit journal file has one writer per host, including within one JVM.
- `jdbc_execute_statement` runs exactly one statement, using the shared statement splitter.
- Audit head export: `audit.checkpoint` writes `{seq, head}` to a separate file, the gateway refuses to
  reopen a truncated or regenerated journal, and `--verify-audit <journal> --checkpoints <file>` checks
  every exported head.
- Signed catalog manifests: `catalog.manifest` (Ed25519) supplies authoritative pins, and the gateway
  jar gains `--manifest-keygen`, `--manifest-create`, `--manifest-sign` and `--manifest-verify`.
- Secret sources: `secrets.source: env | file | vault` (KV v2) and the `SecretProviderFactory` SPI.
  Missing-secret messages now say "not set by secrets.source" instead of naming the environment.
- Mutual TLS and SPIFFE on the own host: `host.tls.clientAuth: require` with `clientCaFile`, and
  `identity.type: spiffe`. `McpHttpRequest` gains a `peerCertificates` component; the four-argument
  constructor is unchanged.
- The default build runs the `kafka-admin` test against a real Kafka 3.9.1 KRaft broker;
  `MockAdminClient` and the `KafkaAdminToolSourceFactory.adminFactory` test seam are removed, and
  `examples/aegis-validation-kafka-server` is now part of the default build.
- `TwoGatewayProcessesPostgresIT`: two gateway processes on one PostgreSQL namespace
  ([evidence](docs/evidence/POSTGRES-TWO-GATEWAYS.md)).
- Module reference page (`docs/guide/modules.html`) and [ADR-002](docs/adr/ADR-002-KNOX-3.1-JAKARTA-TARGET.md)
  on the Knox 3.1 Jakarta target. Findings are logged as D18 to D26 in [docs/DEFECT-LOG.md](docs/DEFECT-LOG.md).
- Evidence and limits are recorded in [docs/VALIDATION.md](docs/VALIDATION.md),
  [docs/evidence/CLAIMS-MATRIX.md](docs/evidence/CLAIMS-MATRIX.md), and the complete per-adopter
  evidence/status index in [examples/adopters/README.md](examples/adopters/README.md).

## 0.1.0

- Multi-module Aegis MCP Governance Gateway (Java 17)
- Core interceptor chain (10 steps), auth, FinOps, catalog integrity, YAML manifests
- Flink adapter (REST + SQL Gateway) with offline HTTP test-double tests
- Kafka adapter with AdminClient, Schema Registry HTTP, and DLQ inspect
- Spark adapter with History Server, Livy submit/kill, optional SQL HTTP
- Iceberg adapter with REST catalog reads/mutates, credential redaction, VRP dry-run
- OAuth resource server with JWKS JWT validation (Nimbus)
- Dist shade jar, Docker, Helm charts
- Docs (`getting-started`, `operations`, `adapters`, DESIGN, LLD, RESEARCH) and examples
