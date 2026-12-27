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
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code approval.grants}: off unless the section is present, the limits it sets, the classes it
 * covers, and the startup checks for a bad section.
 */
class ApprovalGrantsConfigTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV = Map.of("AEGIS_SIGNING_KEY", "k".repeat(48));

  private static final CallerIdentity OPERATOR =
      CallerIdentity.of("olga", Set.of("operators"), "idp", "jwt");
  private static final CallerIdentity APPROVER =
      CallerIdentity.of("bob", Set.of("approvers"), "idp", "jwt");

  private BuildContext ctx() {
    return BuildContext.defaults(dir).withEnv(ENV::get);
  }

  private static HttpServer backend() throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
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

  private static String url(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort();
  }

  private static String config(String backend, String approvalExtra) {
    return """
        {
          "gateway": {"name": "grants"},
          "access": {
            "writeGroups": ["operators"],
            "approverGroups": ["approvers"]},
          "approval": {
            "keyEnv": "AEGIS_SIGNING_KEY"%s},
          "policy": {"rules": [
            {"id": "r", "groups": ["*"], "classes": ["READ", "MUTATE", "DESTRUCTIVE"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "grants.jsonl"},
          "sources": [
            {"id": "s", "type": "http", "baseUrl": "%s",
             "tools": [
               {"name": "echo", "description": "Echo.", "class": "MUTATE",
                "inputSchema": {"type": "object",
                  "properties": {"tag": {"type": "string"}},
                  "required": ["tag"]},
                "request": {"method": "POST", "path": "/echo", "body": {"tag": "{tag}"}},
                "resources": [{"type": "demo:tag", "pointer": "/tag"}]},
               {"name": "drop", "description": "Drop.", "class": "DESTRUCTIVE",
                "inputSchema": {"type": "object",
                  "properties": {"tag": {"type": "string"}},
                  "required": ["tag"]},
                "request": {"method": "POST", "path": "/drop", "body": {"tag": "{tag}"}},
                "resources": [{"type": "demo:tag", "pointer": "/tag"}]}]}]}
        """
        .formatted(approvalExtra, backend);
  }

  private static ToolCall call(String tool, String tag) {
    return new ToolCall("1", tool, Map.of("tag", tag), Map.of(), "");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  @Test
  void grantsAreOffUnlessTheSectionIsPresent() throws Exception {
    HttpServer backend = backend();
    try (Gateway g = GatewayFactory.build(Json.parseObject(config(url(backend), "")), ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("echo", "orders")));
      ApprovalService.ApprovalException e =
          assertThrows(
              ApprovalService.ApprovalException.class, () -> approvals.grant(id, APPROVER, 60, 1));
      assertEquals(409, e.status());
      assertTrue(e.getMessage().contains("not enabled"), e.getMessage());
      // The request is still open and an ordinary approval still works.
      assertEquals("APPROVED", approvals.decide(id, APPROVER, true).get("status"));
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void aConfiguredGrantRunsItsUsesAndThenHoldsTheNextCall() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config(url(backend), ", \"grants\": {\"maxTtlSeconds\": 600, \"maxUses\": 2}")),
            ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("echo", "orders")));
      Map<String, Object> granted = approvals.grant(id, APPROVER, 600, 2);
      assertEquals("GRANTED", granted.get("status"));
      assertFalse(granted.containsKey("token"));
      assertFalse(granted.containsKey("grantScope"));
      assertTrue(g.engine().call(OPERATOR, call("echo", "orders")).allowed());
      assertTrue(g.engine().call(OPERATOR, call("echo", "orders")).allowed());
      // The uses are spent, and another resource was never covered.
      requestId(g.engine().call(OPERATOR, call("echo", "orders")));
      requestId(g.engine().call(OPERATOR, call("echo", "payments")));
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void theConfiguredLimitsBoundWhatAnApproverMayChoose() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config(url(backend), ", \"grants\": {\"maxTtlSeconds\": 120, \"maxUses\": 2}")),
            ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("echo", "orders")));
      assertEquals(400, grantStatus(approvals, id, 121, 1));
      assertEquals(400, grantStatus(approvals, id, 60, 3));
      assertEquals(400, grantStatus(approvals, id, 0, 1));
      assertEquals(400, grantStatus(approvals, id, 60, 0));
      assertEquals("GRANTED", approvals.grant(id, APPROVER, 120, 2).get("status"));
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void onlyMutateIsGrantableUnlessClassesSaysOtherwise() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(Json.parseObject(config(url(backend), ", \"grants\": {}")), ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("drop", "orders")));
      ApprovalService.ApprovalException e =
          assertThrows(
              ApprovalService.ApprovalException.class, () -> approvals.grant(id, APPROVER, 60, 1));
      assertEquals(409, e.status());
      assertTrue(e.getMessage().contains("DESTRUCTIVE"), e.getMessage());
    } finally {
      backend.stop(0);
    }
    HttpServer second = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config(url(second), ", \"grants\": {\"classes\": [\"MUTATE\", \"DESTRUCTIVE\"]}")),
            ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("drop", "orders")));
      assertEquals("GRANTED", approvals.grant(id, APPROVER, 60, 1).get("status"));
    } finally {
      second.stop(0);
    }
  }

  @Test
  void aQuorumRequestCannotBeAnsweredWithAGrant() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(config(url(backend), ", \"quorum\": {\"MUTATE\": 2}, \"grants\": {}")),
            ctx())) {
      ApprovalService approvals = g.engine().approvals();
      String id = requestId(g.engine().call(OPERATOR, call("echo", "orders")));
      ApprovalService.ApprovalException e =
          assertThrows(
              ApprovalService.ApprovalException.class, () -> approvals.grant(id, APPROVER, 60, 1));
      assertEquals(409, e.status());
      assertTrue(e.getMessage().contains("quorum"), e.getMessage());
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void mistakesStopStartupWithTheKeyNamed() throws Exception {
    HttpServer backend = backend();
    try {
      Map<String, String> mistakes = new LinkedHashMap<>();
      mistakes.put(", \"grants\": {\"classes\": [\"READ\"]}", "MUTATE and/or DESTRUCTIVE");
      mistakes.put(", \"grants\": {\"classes\": []}", "MUTATE and/or DESTRUCTIVE");
      mistakes.put(", \"grants\": {\"classes\": [\"SOMETIMES\"]}", "approval.grants");
      mistakes.put(", \"grants\": {\"maxTtlSeconds\": 0}", "a grant lifetime must be between");
      mistakes.put(", \"grants\": {\"maxTtlSeconds\": 86401}", "a grant lifetime must be between");
      mistakes.put(", \"grants\": {\"maxUses\": 0}", "grant uses must be between 1 and 100");
      mistakes.put(", \"grants\": {\"maxUses\": 101}", "grant uses must be between 1 and 100");
      mistakes.put(", \"grants\": {\"ttl\": 60}", "unknown key");
      for (Map.Entry<String, String> m : mistakes.entrySet()) {
        ConfigException e =
            assertThrows(
                ConfigException.class,
                () ->
                    GatewayFactory.build(Json.parseObject(config(url(backend), m.getKey())), ctx()),
                m.getKey());
        assertTrue(e.getMessage().contains(m.getValue()), e.getMessage());
      }
    } finally {
      backend.stop(0);
    }
  }

  private static int grantStatus(ApprovalService approvals, String id, long ttl, long uses) {
    return assertThrows(
            ApprovalService.ApprovalException.class, () -> approvals.grant(id, APPROVER, ttl, uses))
        .status();
  }
}
