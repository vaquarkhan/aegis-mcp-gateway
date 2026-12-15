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
 * {@code approval.quorum}: two different approvers for a class, startup checks for a bad quorum,
 * and a startup that succeeds when group membership cannot be counted.
 */
class ApprovalQuorumConfigTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV = Map.of("AEGIS_SIGNING_KEY", "k".repeat(48));

  private static final CallerIdentity OPERATOR =
      CallerIdentity.of("olga", Set.of("operators"), "idp", "jwt");
  private static final CallerIdentity FIRST =
      CallerIdentity.of("bob", Set.of("approvers"), "idp", "jwt");
  private static final CallerIdentity SECOND =
      CallerIdentity.of("carol", Set.of("approvers"), "idp", "jwt");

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
          "gateway": {"name": "quorum"},
          "access": {
            "writeGroups": ["operators"],
            "approverGroups": ["approvers"]},
          "approval": {
            "keyEnv": "AEGIS_SIGNING_KEY",
            "promoteOnRetry": true%s},
          "policy": {"rules": [
            {"id": "r", "groups": ["*"], "classes": ["READ", "MUTATE", "DESTRUCTIVE"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "quorum.jsonl"},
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

  private static ToolCall echo(String tag) {
    return new ToolCall("1", "echo", Map.of("tag", tag), Map.of(), "");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  @Test
  void twoDifferentApproversReleaseACallThatAQuorumHeld() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(config(url(backend), ", \"quorum\": {\"MUTATE\": 2}")), ctx())) {
      ApprovalService approvals = g.engine().approvals();
      assertEquals(2, approvals.largestQuorum("s"));
      String id = requestId(g.engine().call(OPERATOR, echo("orders")));
      Map<String, Object> first = approvals.decide(id, FIRST, true);
      assertEquals("PENDING", first.get("status"));
      assertEquals(2L, first.get("approvalsNeeded"));
      assertEquals(id, requestId(g.engine().call(OPERATOR, echo("orders"))));
      assertEquals("APPROVED", approvals.decide(id, SECOND, true).get("status"));
      CallOutcome ran = g.engine().call(OPERATOR, echo("orders"));
      assertTrue(ran.allowed(), ran.decision().toString());
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void withNoQuorumConfiguredOneApproverStillDecides() throws Exception {
    HttpServer backend = backend();
    try (Gateway g = GatewayFactory.build(Json.parseObject(config(url(backend), "")), ctx())) {
      String id = requestId(g.engine().call(OPERATOR, echo("orders")));
      Map<String, Object> decided = g.engine().approvals().decide(id, FIRST, true);
      assertEquals("APPROVED", decided.get("status"));
      assertFalse(decided.containsKey("approvalsNeeded"));
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void aQuorumStartsWhenGroupMembershipCannotBeCounted() throws Exception {
    HttpServer backend = backend();
    try (Gateway g =
        GatewayFactory.build(
            Json.parseObject(
                config(
                    url(backend),
                    ", \"requiredFor\": [\"MUTATE\", \"DESTRUCTIVE\"], \"quorum\": {\"DESTRUCTIVE\": 2}")),
            ctx())) {
      assertEquals(2, g.engine().approvals().largestQuorum("s"));
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void mistakesStopStartupWithTheKeyNamed() throws Exception {
    HttpServer backend = backend();
    try {
      String good = config(url(backend), ", \"quorum\": {\"DESTRUCTIVE\": 2}");
      Map<String, String> mistakes = new LinkedHashMap<>();
      mistakes.put(good.replace("{\"DESTRUCTIVE\": 2}", "{\"READ\": 2}"), "approval.quorum.READ");
      mistakes.put(
          good.replace("{\"DESTRUCTIVE\": 2}", "{\"DESTRUCTIVE\": 11}"), "between 1 and 10");
      mistakes.put(
          good.replace("{\"DESTRUCTIVE\": 2}", "{\"SOMETIMES\": 2}"), "is not a tool class");
      mistakes.put(
          good.replace("{\"DESTRUCTIVE\": 2}", "[2]"), "approval.quorum must be an object");
      mistakes.put(
          config(url(backend), ", \"quorumBySource\": {\"kafka\": {\"MUTATE\": 2}}"),
          "quorumBySource.kafka");
      mistakes.put(
          config(url(backend), ", \"quorumBySource\": [1]"), "approval.quorumBySource must be");
      for (Map.Entry<String, String> m : mistakes.entrySet()) {
        ConfigException e =
            assertThrows(
                ConfigException.class,
                () -> GatewayFactory.build(Json.parseObject(m.getKey()), ctx()),
                m.getValue());
        assertTrue(e.getMessage().contains(m.getValue()), e.getMessage());
      }
    } finally {
      backend.stop(0);
    }
  }
}
