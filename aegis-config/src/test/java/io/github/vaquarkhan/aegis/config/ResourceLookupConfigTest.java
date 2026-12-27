/*
 * Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.vaquarkhan.aegis.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.vaquarkhan.aegis.engine.CallOutcome;
import io.github.vaquarkhan.aegis.engine.GovernanceEngine;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code resources[].lookup} from configuration: a job is protected by name across a resubmission,
 * a failed lookup denies and the write endpoint is not reached, the looked-up value is bound into
 * the approval request and the journal, and a configuration mistake stops startup with the key
 * named.
 */
class ResourceLookupConfigTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV = Map.of("AEGIS_SIGNING_KEY", "k".repeat(48));

  private static final CallerIdentity AGENT =
      CallerIdentity.of("janedoe", Set.of("project:flink"), "idp", "jwt");
  private static final CallerIdentity APPROVER =
      CallerIdentity.of("fiona", Set.of("approvers"), "idp", "jwt");

  private static final String ORDERS = "a".repeat(32);
  private static final String CLICKS = "b".repeat(32);
  private static final String CLICKS_RESUBMITTED = "c".repeat(32);
  private static final String UNKNOWN_JOB = "d".repeat(32);

  private BuildContext ctx() {
    return BuildContext.defaults(dir).withEnv(ENV::get);
  }

  /** Job ids change, job names stay; an unknown id answers 404. */
  private static HttpServer flink(Map<String, String> jobNames, List<String> seen)
      throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          String path = ex.getRequestURI().getPath();
          seen.add(ex.getRequestMethod() + " " + path);
          String[] parts = path.split("/");
          String name = parts.length > 2 ? jobNames.get(parts[2]) : null;
          int status = name == null ? 404 : 200;
          String body =
              name == null
                  ? "{\"errors\":[\"Job not found\"]}"
                  : "GET".equals(ex.getRequestMethod())
                      ? "{\"jid\":\"" + parts[2] + "\",\"name\":\"" + name + "\"}"
                      : "{\"request-id\":\"" + "e".repeat(32) + "\"}";
          byte[] b = body.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(status, b.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
          }
        });
    s.start();
    return s;
  }

  private static String config(int flinkPort) {
    return """
        {
          "gateway": {"name": "lookup"},
          "access": {
            "writeGroups": ["project:flink"],
            "approverGroups": ["approvers"]},
          "approval": {"keyEnv": "AEGIS_SIGNING_KEY"},
          "policy": {"rules": [
            {"id": "flink-read", "groups": ["project:flink"], "classes": ["READ"]},
            {"id": "flink-operate", "groups": ["project:flink"], "classes": ["MUTATE", "DESTRUCTIVE"],
             "resources": ["flink:job:*", "flink:job-name:*"]},
            {"id": "protected-job", "effect": "DENY", "groups": ["*"], "tools": ["flink_stop_job"],
             "resources": ["flink:job-name:clickstream-*"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "audit.jsonl"},
          "sources": [
            {"id": "flink", "type": "http", "baseUrl": "http://127.0.0.1:%d",
             "tools": [
               {"name": "flink_get_job", "description": "Details of one job.", "class": "READ",
                "inputSchema": {"type": "object", "properties": {"jobId": {"type": "string"}},
                                "required": ["jobId"]},
                "request": {"method": "GET", "path": "/jobs/{jobId}"},
                "resources": [{"type": "flink:job", "pointer": "/jobId"}]},
               {"name": "flink_stop_job", "description": "Stop a job with a savepoint.",
                "class": "DESTRUCTIVE",
                "inputSchema": {"type": "object",
                                "properties": {"jobId": {"type": "string"},
                                               "targetDirectory": {"type": "string"}},
                                "required": ["jobId", "targetDirectory"], "additionalProperties": false},
                "request": {"method": "POST", "path": "/jobs/{jobId}/stop",
                            "body": {"targetDirectory": "{targetDirectory}"}},
                "resources": [{"type": "flink:job", "pointer": "/jobId",
                               "lookup": {"tool": "flink_get_job", "pointer": "/name",
                                          "type": "flink:job-name"}}],
                "dryRun": {"mode": "TOOL", "previewTool": "flink_get_job"}}]}]
        }"""
        .formatted(flinkPort);
  }

  private static ToolCall stop(String jobId) {
    return new ToolCall(
        "1",
        "flink_stop_job",
        Map.of("jobId", jobId, "targetDirectory", "file:///savepoints/x"),
        Map.of(),
        "2026-07-28");
  }

  private static long posts(List<String> seen) {
    return seen.stream().filter(s -> s.startsWith("POST ")).count();
  }

  private List<Map<String, Object>> journal() throws Exception {
    List<Map<String, Object>> out = new ArrayList<>();
    for (String line : Files.readAllLines(dir.resolve("audit.jsonl"))) {
      if (!line.isBlank()) {
        out.add(Json.parseObject(line));
      }
    }
    return out;
  }

  @Test
  void aProtectedJobStaysProtectedByNameAndAFailedLookupNeverReachesTheWrite() throws Exception {
    Map<String, String> jobNames = new ConcurrentHashMap<>();
    jobNames.put(ORDERS, "orders-enrichment");
    jobNames.put(CLICKS, "clickstream-sessionize");
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    HttpServer flink = flink(jobNames, seen);
    try (Gateway g =
        GatewayFactory.build(Json.parseObject(config(flink.getAddress().getPort())), ctx())) {
      GovernanceEngine engine = g.engine();

      CallOutcome held = engine.call(AGENT, stop(ORDERS));
      assertEquals(DenyCodes.APPROVAL_REQUIRED, held.decision().code(), held.decision().toString());
      Map<String, Object> queued = engine.approvals().pending(APPROVER, "flink").requests().get(0);
      assertEquals(
          List.of("flink:job:" + ORDERS, "flink:job-name:orders-enrichment"),
          queued.get("resources"),
          "resources[].lookup: the job by id and by name");
      assertEquals(List.of("flink:job-name:orders-enrichment"), queued.get("resolvedResources"));
      Map<String, Object> lookupIntent =
          journal().stream()
              .filter(r -> "LOOKUP_INTENT".equals(r.get("event")))
              .findFirst()
              .orElseThrow();
      assertEquals("flink_get_job", lookupIntent.get("lookupTool"));
      assertEquals("flink:job-name", lookupIntent.get("lookupType"));
      assertEquals(List.of("flink:job:" + ORDERS), lookupIntent.get("resources"));
      assertEquals("GET /jobs/" + ORDERS, seen.get(0));
      assertEquals(0, posts(seen), seen.toString());

      CallOutcome clicks = engine.call(AGENT, stop(CLICKS));
      assertEquals(DenyCodes.POLICY_DENIED, clicks.decision().code(), clicks.decision().toString());
      assertTrue(clicks.decision().reason().contains("protected-job"), clicks.decision().reason());
      jobNames.remove(CLICKS);
      jobNames.put(CLICKS_RESUBMITTED, "clickstream-sessionize");
      assertEquals(
          DenyCodes.POLICY_DENIED, engine.call(AGENT, stop(CLICKS_RESUBMITTED)).decision().code());
      CallOutcome unknown = engine.call(AGENT, stop(UNKNOWN_JOB));
      assertEquals(
          DenyCodes.SCOPE_DENIED, unknown.decision().code(), unknown.decision().toString());
      assertTrue(
          unknown.decision().reason().contains("flink:job-name"), unknown.decision().reason());
      assertEquals(0, posts(seen), "a denied call never reaches the write endpoint: " + seen);

      assertEquals(
          DenyCodes.SCOPE_DENIED,
          engine.explain(AGENT, stop(CLICKS_RESUBMITTED)).decision().code());
      assertEquals(
          DenyCodes.POLICY_DENIED,
          engine
              .explain(
                  AGENT,
                  stop(CLICKS_RESUBMITTED),
                  Map.of("flink:job-name", "clickstream-sessionize"))
              .decision()
              .code());
      GovernanceEngine.Explanation orders =
          engine.explain(AGENT, stop(ORDERS), Map.of("flink:job-name", "orders-enrichment"));
      assertTrue(orders.decision().allowed());
      assertTrue(orders.approvalRequired());
      assertEquals(
          DenyCodes.SCOPE_DENIED,
          engine
              .explain(AGENT, stop(ORDERS), Map.of("flink:job-name", "bad*name"))
              .decision()
              .code());
    } finally {
      flink.stop(0);
    }
  }

  /**
   * The configuration with a lookup tool that takes the job under {@code id}, not {@code jobId}.
   */
  private static String configWithRenamedLookupArgument(int flinkPort, String lookupArgument) {
    String renamed =
        config(flinkPort)
            .replace(
                "{\"type\": \"object\", \"properties\": {\"jobId\": {\"type\": \"string\"}},",
                "{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"string\"}},")
            .replace("\"required\": [\"jobId\"]},", "\"required\": [\"id\"]},")
            .replace("\"path\": \"/jobs/{jobId}\"},", "\"path\": \"/jobs/{id}\"},")
            .replace("\"pointer\": \"/jobId\"}]},", "\"pointer\": \"/id\"}]},")
            .replace(
                "\"dryRun\": {\"mode\": \"TOOL\", \"previewTool\": \"flink_get_job\"}",
                "\"dryRun\": {\"mode\": \"GATEWAY\"}");
    return lookupArgument == null
        ? renamed
        : renamed.replace(
            "\"type\": \"flink:job-name\"}}],",
            "\"type\": \"flink:job-name\", \"argument\": \"" + lookupArgument + "\"}}],");
  }

  @Test
  void aLookupToolThatTakesTheValueUnderAnotherNameIsGivenItThroughLookupArgument()
      throws Exception {
    Map<String, String> jobNames = new ConcurrentHashMap<>();
    jobNames.put(ORDERS, "orders-enrichment");
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    HttpServer flink = flink(jobNames, seen);
    int port = flink.getAddress().getPort();
    try {
      String withArgument = configWithRenamedLookupArgument(port, "id");
      assertTrue(withArgument.contains("\"argument\": \"id\""), "the key was applied");
      assertTrue(withArgument.contains("/jobs/{id}"), "the lookup tool was renamed");
      Map<String, Object> cfg = new LinkedHashMap<>(Json.parseObject(withArgument));
      cfg.put("audit", Map.of("file", "audit.jsonl"));
      try (Gateway g = GatewayFactory.build(cfg, ctx())) {
        CallOutcome held = g.engine().call(AGENT, stop(ORDERS));
        assertEquals(
            DenyCodes.APPROVAL_REQUIRED, held.decision().code(), held.decision().toString());
        assertEquals(
            List.of("flink:job:" + ORDERS, "flink:job-name:orders-enrichment"),
            g.engine().approvals().pending(APPROVER, "flink").requests().get(0).get("resources"));
        assertEquals("GET /jobs/" + ORDERS, seen.get(0), "the value went where the tool reads it");
      }

      Map<String, Object> without =
          new LinkedHashMap<>(Json.parseObject(configWithRenamedLookupArgument(port, null)));
      without.put("audit", Map.of("file", "audit-without.jsonl"));
      Exception refused = null;
      try {
        GatewayFactory.build(without, ctx()).close();
      } catch (Exception e) {
        refused = e;
      }
      assertNotNull(refused, "startup must fail when the lookup tool does not take the argument");
      assertTrue(
          refused.getMessage().contains("lookup.argument 'jobId' is not a property"),
          refused.getMessage());
    } finally {
      flink.stop(0);
    }
  }

  @Test
  void aScopeDenialAfterALookupNamesTheResourceTypeAndNotTheLookedUpValue() throws Exception {
    Map<String, String> jobNames = new ConcurrentHashMap<>();
    jobNames.put(CLICKS, "clickstream-sessionize");
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    HttpServer flink = flink(jobNames, seen);
    try {
      Map<String, Object> cfg =
          new LinkedHashMap<>(Json.parseObject(config(flink.getAddress().getPort())));
      cfg.put(
          "scopes",
          List.of(
              Map.of(
                  "groups",
                  List.of("project:flink"),
                  "resources",
                  List.of("flink:job:*", "flink:job-name:orders-*"))));
      try (Gateway g = GatewayFactory.build(cfg, ctx())) {
        CallOutcome denied = g.engine().call(AGENT, stop(CLICKS));
        assertEquals(
            DenyCodes.SCOPE_DENIED, denied.decision().code(), denied.decision().toString());
        assertEquals(
            "resource attribute flink:job-name is out of scope", denied.decision().reason());
        String sentToTheClient = Json.write(denied.toMcpResult());
        assertFalse(sentToTheClient.contains("clickstream"), sentToTheClient);
        Map<String, Object> decision =
            journal().stream()
                .filter(r -> "DECISION".equals(r.get("event")))
                .findFirst()
                .orElseThrow();
        assertEquals(
            List.of("flink:job-name:clickstream-sessionize"), decision.get("resolvedResources"));
        assertEquals(0, posts(seen), seen.toString());
      }
    } finally {
      flink.stop(0);
    }
  }

  @Test
  void mistakesStopStartupWithTheKeyNamed() throws Exception {
    String good = config(18091);
    Map<String, String> mistakes = new LinkedHashMap<>();
    String lookup = "\"tool\": \"flink_get_job\", \"pointer\": \"/name\"";
    mistakes.put(
        good.replace(lookup, "\"tool\": \"flink_stop_job\", \"pointer\": \"/name\""),
        "must be a different tool");
    mistakes.put(good.replace(lookup, "\"tool\": \"flink_get_job\""), "lookup.pointer");
    mistakes.put(
        good.replace("\"type\": \"flink:job-name\"", "\"type\": \"flink:job\""), "must differ");
    mistakes.put(
        good.replaceFirst(
            "\"pointer\": \"/jobId\",\\s+\"lookup\"",
            "\"pointers\": [\"/jobId\", \"/targetDirectory\"], \"lookup\""),
        "exactly one pointer");
    String lookupType = "\"type\": \"flink:job-name\"}}],";
    mistakes.put(
        good.replace(lookupType, "\"type\": \"flink:job-name\", \"argument\": \"jobID\"}}],"),
        "lookup.argument 'jobID' is not a property of that tool's input schema");
    mistakes.put(
        good.replace(lookupType, "\"type\": \"flink:job-name\", \"argument\": \" \"}}],"),
        "lookup");
    mistakes.put(
        good.replace(
                "{\"type\": \"object\", \"properties\": {\"jobId\": {\"type\": \"string\"}},",
                "{\"type\": \"object\", \"properties\": {\"jobId\": {\"type\": \"string\"},"
                    + " \"cluster\": {\"type\": \"string\"}},")
            .replace("\"required\": [\"jobId\"]},", "\"required\": [\"jobId\", \"cluster\"]},"),
        "requires the argument 'cluster', and a lookup sends only 'jobId'");
    int n = 0;
    for (Map.Entry<String, String> e : mistakes.entrySet()) {
      assertNotEquals(good, e.getKey(), "the mistake was applied: " + e.getValue());
      Map<String, Object> cfg = new LinkedHashMap<>(Json.parseObject(e.getKey()));
      cfg.put("audit", Map.of("file", "mistake-" + (n++) + ".jsonl"));
      Exception thrown = null;
      try {
        GatewayFactory.build(cfg, ctx()).close();
      } catch (Exception ex) {
        thrown = ex;
      }
      assertNotNull(thrown, "startup must fail for: " + e.getValue());
      String message = thrown.getMessage() + " | cause: " + thrown.getCause();
      assertTrue(message.contains(e.getValue()), e.getValue() + " not named in: " + message);
    }
  }
}
