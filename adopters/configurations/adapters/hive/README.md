<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
  Licensed under the Apache License, Version 2.0
  https://www.apache.org/licenses/LICENSE-2.0
-->
# Apache Hive adopter

`hive.yaml` governs six HiveServer2 JDBC metadata and read-query operations.

## Why this source

### Why this is a `jdbc` source and not an `http` one

`hive.yaml` previously declared an `http` source against `hiveserver2:10002` with `POST /sql` and `DELETE /queries/{queryId}`. Neither endpoint exists. Port `10002` is HiveServer2's **web UI**, which serves HTML for humans; Hive has no REST control API at all. The endpoints were invented, the test harness was written from the same assumption, and the suite passed. That defect and the audit that found it are recorded in `docs/DEFECT-LOG.md`.

Hive's real programmable surface is SQL over HiveServer2, reached with the Hive JDBC driver (`aegis-source-jdbc`). Using `jdbc` is structurally safer: every metadata read (`jdbc_list_catalogs`, `jdbc_list_schemas`, `jdbc_list_tables`, `jdbc_describe_table`, `jdbc_server_info`) is a typed call on `java.sql.DatabaseMetaData` checked by the compiler rather than an unvalidated URL path.

### Operator security controls

* **Read-only HiveServer2 credentials (`HIVE_USER` / `HIVE_PASSWORD`):** Make the gateway's HiveServer2 account **READ-ONLY** unless writes are intentionally required. The `sql-readonly` hook is an indicator, not a guarantee: `SELECT my_udf()` passes a keyword check, and a UDF can still write.
* **Explicit SQL guard binding (`hooks`):** Free-text SQL cannot be classified by reading configuration keys alone, so `sql-readonly` is bound explicitly in `hooks` (`mode: ENFORCE`). `jdbc_run_query` also applies the same classifier inside its executor so a deployment that omits the hook section is still refused rather than silently ungoverned.
* **Why `kill_query` is absent:** Aegis 0.1 offered `kill_query` as `DELETE /queries/{id}`, which does not exist on HiveServer2. Hive can only cancel a running statement through the JDBC `Statement` handle of the session that started it, which a separate stateless gateway call cannot reach (recorded in `docs/COVERAGE-0.1-VS-2.0.md` rather than faked).
* **Why `list_sessions` / web UI reads are absent:** Port `10002` serves HTML, not JSON. Returning a scraped web UI page to a model turns a monitoring endpoint into a prompt-injection vector.

## Run it

`hive.yaml` in this folder is the profile. Its address is a service hostname. That name does not resolve on a laptop, and this file has no listener. Copy the kept own-host file, then change the address and the port.

1. From the repository root, build: `mvn -B -Preal-engines -DskipTests install`.
2. Start the engine with section 1 of [`examples/adopters/hive/HOW-TO-RUN.md`](../../../../examples/adopters/hive/HOW-TO-RUN.md). The host port in that command is the free port from the kept run. Pick your own host port and use it in the configuration below. The same scenario is written out in [`docs/tutorials/hive.md`](../../../../docs/tutorials/hive.md).
3. Copy [`examples/adopters/hive/aegis/own-host.yaml`](../../../../examples/adopters/hive/aegis/own-host.yaml) to a file you do not commit. In that copy set `host.listen.port` to `8080` (the kept file says `port: 0`) and set the engine address to the port you published.
4. In that terminal set `AEGIS_SIGNING_KEY` (at least 32 bytes) and these tokens (each at least 16 characters): `AEGIS_VALIDATION_TOKEN_READER` (`guest`), `AEGIS_VALIDATION_TOKEN_OPERATOR` (`sam`), `AEGIS_VALIDATION_TOKEN_APPROVER` (`tom`), `AEGIS_VALIDATION_TOKEN_OUTSIDER` (`admin`).

Also set `HIVE_USER` and `HIVE_PASSWORD`.
5. Start Aegis from the repository root. This process stays up.

Hive is JDBC. The gateway jar alone does not contain the driver. On Windows the classpath separator is `;`. On bash it is `:`.

```powershell
$src = "aegis-source-jdbc/target/aegis-source-jdbc-2.0.0-SNAPSHOT.jar"
$hive = "$env:USERPROFILE\.m2\repository\org\apache\hive\hive-jdbc\4.0.1\hive-jdbc-4.0.1-standalone.jar"
java -cp "aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar;$src;$hive" `
  io.github.vaquarkhan.aegis.gateway.Main --config <path to your copy of own-host.yaml>
```

Those two jars are the plugin list recorded in `examples/adopters/hive/HOW-TO-RUN.md`. Copy both into `$AEGIS_KNOX_HOME/ext/` for the Knox door.

The log line `Aegis gateway listening on http://127.0.0.1:8080/mcp` is the URL the editor calls. `examples/adopters/run-example.ps1 hive -Keep` re-checks both doors and then stops them. `-Keep` overwrites the retained evidence. It is not the way to leave a gateway up.

6. Copy one IDE file into the project the agent opens:

| Editor | Copy | To |
| --- | --- | --- |
| Cursor | [`adopters/tutorials/hive/ide/cursor/mcp.json`](../../../tutorials/hive/ide/cursor/mcp.json) | `.cursor/mcp.json` |
| VS Code | [`adopters/tutorials/hive/ide/vscode/mcp.json`](../../../tutorials/hive/ide/vscode/mcp.json) | `.vscode/mcp.json` |
| VS Code through Knox | [`adopters/tutorials/hive/ide/vscode/mcp.knox.json`](../../../tutorials/hive/ide/vscode/mcp.knox.json) | `.vscode/mcp.json` |
| Kiro | [`adopters/tutorials/hive/ide/kiro/mcp.json`](../../../tutorials/hive/ide/kiro/mcp.json) | `.kiro/settings/mcp.json` |

Replace `REPLACE_WITH_YOUR_TOKEN` with the reader token when the assistant should act as `guest`. Reload MCP. You are ready when the gateway log still says `Aegis gateway listening on http://127.0.0.1:8080/mcp` and the editor lists the server from that JSON with its tools. Then name that server in the agent chat. The agent calls Aegis, not the engine URL.

7. Knox door, after `examples/adopters/knox/install-knox.ps1` or `install-knox.sh` and `AEGIS_KNOX_HOME`:

| Copy | To |
| --- | --- |
| `aegis-knox3-extension/target/aegis-knox3-extension-2.0.0-SNAPSHOT-knox-bundle.jar` | `$AEGIS_KNOX_HOME/ext/` |
| [`examples/adopters/hive/aegis/knox-aegis.yaml`](../../../../examples/adopters/hive/aegis/knox-aegis.yaml) | `$AEGIS_KNOX_HOME/conf/aegis/hive.yaml` |
| [`examples/adopters/hive/aegis/knox-topology.xml`](../../../../examples/adopters/hive/aegis/knox-topology.xml) | `$AEGIS_KNOX_HOME/conf/topologies/aegis-hive.xml` |

Replace `${KNOX_HOME}` in the topology copy. In `$AEGIS_KNOX_HOME/conf/gateway-site.xml` set `gateway.port` to `8443` and `gateway.host` to `127.0.0.1`. From the Knox directory run `java -jar bin/knoxcli.jar create-master`, `java -jar bin/knoxcli.jar create-cert --hostname localhost`, `java -jar bin/ldap.jar conf`, and `java -jar bin/gateway.jar`.

## Evidence

Both front doors passed. The Surefire report, transcripts, and the files the test loaded are in [`examples/adopters/hive/`](../../../../examples/adopters/hive/).
