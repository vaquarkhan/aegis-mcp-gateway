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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.vaquarkhan.aegis.engine.CallOutcome;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code vrp.previewOnHold}: a stock client completes a held DESTRUCTIVE call, startup refuses the
 * switch without receipts, and leaving the switch off keeps the earlier behaviour.
 */
class PreviewOnHoldConfigTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV = Map.of("AEGIS_SIGNING_KEY", "k".repeat(48));

  private static final CallerIdentity OPERATOR =
      CallerIdentity.of("olga", Set.of("operators"), "idp", "jwt");
  private static final CallerIdentity APPROVER =
      CallerIdentity.of("bob", Set.of("approvers"), "idp", "jwt");

  private BuildContext ctx() {
    return BuildContext.defaults(dir).withEnv(ENV::get);
  }

  private static HttpServer backend(AtomicInteger posts) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          if ("POST".equals(ex.getRequestMethod())) {
            posts.incrementAndGet();
          }
          byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(200, b.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
          }
        });
    s.start();
    return s;
  }

  private static String config(String backend, boolean previewOnHold, boolean vrpEnabled) {
    return """
        {
          "gateway": {"name": "preview"},
          "access": {
            "writeGroups": ["operators"],
            "approverGroups": ["approvers"]},
          "approval": {
            "keyEnv": "AEGIS_SIGNING_KEY",
            "promoteOnRetry": true,
            "advertiseControlArguments": false},
          "vrp": {"previewOnHold": %s, "enabled": %s},
          "policy": {"rules": [
            {"id": "r", "groups": ["*"], "classes": ["READ", "MUTATE", "DESTRUCTIVE"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "preview.jsonl"},
          "sources": [
            {"id": "s", "type": "http", "baseUrl": "%s",
             "tools": [
               {"name": "drop", "description": "Drop a table.", "class": "DESTRUCTIVE",
                "inputSchema": {"type": "object",
                  "properties": {"name": {"type": "string"}},
                  "required": ["name"]},
                "request": {"method": "POST", "path": "/drop", "body": {"name": "{name}"}},
                "resources": [{"type": "demo:table", "pointer": "/name"}]}]}]}
        """
        .formatted(previewOnHold, vrpEnabled, backend);
  }

  private static ToolCall drop(String name) {
    return new ToolCall("1", "drop", Map.of("name", name), Map.of(), "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  private List<Map<String, Object>> journal() throws Exception {
    List<Map<String, Object>> out = new ArrayList<>();
    for (String line : Files.readAllLines(dir.resolve("preview.jsonl"))) {
      if (!line.isBlank()) {
        out.add(Json.parseObject(line));
      }
    }
    return out;
  }

  @Test
  void previewOnHoldWithoutReceiptsStopsStartup() {
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () ->
                GatewayFactory.build(
                    Json.parseObject(config("http://127.0.0.1:1", true, false)), ctx()));
    assertTrue(e.getMessage().contains("vrp.previewOnHold"), e.getMessage());
    assertTrue(e.getMessage().contains("has no effect with vrp.enabled: false"), e.getMessage());
  }

  @Test
  void aStockClientCompletesAHeldDestructiveCallThroughTheFactory() throws Exception {
    AtomicInteger posts = new AtomicInteger();
    HttpServer backend = backend(posts);
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config("http://127.0.0.1:" + backend.getAddress().getPort(), true, true)),
            ctx())) {
      Map<String, Object> advertised =
          g.engine().listTools(OPERATOR).stream()
              .filter(t -> "drop".equals(t.get("name")))
              .findFirst()
              .orElseThrow();
      String schema = Json.write(advertised.get("inputSchema"));
      assertFalse(schema.contains("dryRun"), schema);
      assertFalse(schema.contains("dryRunReceipt"), schema);

      CallOutcome held = g.engine().call(OPERATOR, drop("orders"));
      String id = requestId(held);
      assertEquals(true, held.decision().data().get("previewOnHold"), held.decision().toString());
      assertEquals(0, posts.get(), "the gateway preview does not reach the backend");
      Map<String, Object> queued = g.engine().approvals().pending(APPROVER).get(0);
      assertEquals(id, queued.get("id"));
      assertTrue(((Map<?, ?>) queued.get("evidence")).containsKey("preview"), queued.toString());
      assertFalse(queued.containsKey("receipt"));
      assertEquals("gateway", queued.get("receiptOrigin"));

      g.engine().approvals().decide(id, APPROVER, true);
      CallOutcome run = g.engine().call(OPERATOR, drop("orders"));
      assertTrue(run.allowed(), run.decision().toString());
      assertEquals(1, posts.get());

      CallOutcome again = g.engine().call(OPERATOR, drop("orders"));
      assertEquals(
          DenyCodes.APPROVAL_REQUIRED, again.decision().code(), again.decision().toString());
      assertEquals(1, posts.get());
    } finally {
      backend.stop(0);
    }

    List<Map<String, Object>> records = journal();
    Map<String, Object> preview =
        records.stream()
            .filter(r -> "DRY_RUN_RESULT".equals(r.get("event")))
            .findFirst()
            .orElseThrow();
    assertEquals(true, preview.get("previewOnHold"));
    // The later hold runs another gateway preview, which also writes ALLOW_INTENT.
    Map<String, Object> intent =
        records.stream()
            .filter(r -> "ALLOW_INTENT".equals(r.get("event")))
            .filter(r -> "gateway".equals(r.get("receiptOrigin")))
            .findFirst()
            .orElseThrow();
    assertEquals(true, intent.get("approvalPromoted"));
  }

  @Test
  void withTheSwitchOffTheRepeatedCallStillNeedsAReceipt() throws Exception {
    AtomicInteger posts = new AtomicInteger();
    HttpServer backend = backend(posts);
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config("http://127.0.0.1:" + backend.getAddress().getPort(), false, true)),
            ctx())) {
      CallOutcome held = g.engine().call(OPERATOR, drop("payments"));
      String id = requestId(held);
      assertFalse(held.decision().data().containsKey("previewOnHold"));
      assertFalse(
          ((Map<?, ?>) g.engine().approvals().pending(APPROVER).get(0).get("evidence"))
              .containsKey("preview"));
      g.engine().approvals().decide(id, APPROVER, true);
      CallOutcome noReceipt = g.engine().call(OPERATOR, drop("payments"));
      assertEquals(
          DenyCodes.VRP_FAILED, noReceipt.decision().code(), noReceipt.decision().toString());
      assertEquals(0, posts.get());
    } finally {
      backend.stop(0);
    }
  }
}
