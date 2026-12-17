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
import io.github.vaquarkhan.aegis.config.approval.ApprovalWebhook;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code approval.notify}: a signed event when a request opens and when it is decided, startup
 * checks for the destination, and a down receiver that leaves the call unchanged.
 */
class ApprovalNotifyConfigTest {

  @TempDir Path dir;

  private static final String NOTIFY_KEY = "n".repeat(40);
  private static final Map<String, String> ENV =
      Map.of(
          "AEGIS_SIGNING_KEY", "k".repeat(48), "NOTIFY_KEY", NOTIFY_KEY, "SHORT_KEY", "too-short");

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

  private static HttpServer receiver(List<String[]> deliveries) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/hook",
        ex -> {
          deliveries.add(
              new String[] {
                ex.getRequestHeaders().getFirst(ApprovalWebhook.EVENT_HEADER),
                ex.getRequestHeaders().getFirst(ApprovalWebhook.TIMESTAMP_HEADER),
                ex.getRequestHeaders().getFirst(ApprovalWebhook.SIGNATURE_HEADER),
                new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
              });
          ex.sendResponseHeaders(204, -1);
          ex.close();
        });
    s.start();
    return s;
  }

  private static String url(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort();
  }

  private static String config(String backend, String notify) {
    return """
        {
          "gateway": {"name": "notify"},
          "access": {
            "writeGroups": ["operators"],
            "approverGroups": ["approvers"]},
          "approval": {
            "keyEnv": "AEGIS_SIGNING_KEY"%s},
          "policy": {"rules": [
            {"id": "r", "groups": ["*"], "classes": ["READ", "MUTATE"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "notify.jsonl"},
          "sources": [
            {"id": "s", "type": "http", "baseUrl": "%s",
             "tools": [
               {"name": "echo", "description": "Echo.", "class": "MUTATE",
                "inputSchema": {"type": "object",
                  "properties": {"tag": {"type": "string"}},
                  "required": ["tag"]},
                "request": {"method": "POST", "path": "/echo", "body": {"tag": "{tag}"}},
                "resources": [{"type": "demo:tag", "pointer": "/tag"}]}]}]}
        """
        .formatted(notify, backend);
  }

  private static ToolCall echo(String tag) {
    return new ToolCall("1", "echo", Map.of("tag", tag), Map.of(), "");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  private static void await(List<?> deliveries, int count) throws Exception {
    long deadline = System.currentTimeMillis() + 15_000;
    while (deliveries.size() < count && System.currentTimeMillis() < deadline) {
      Thread.sleep(25);
    }
    assertEquals(count, deliveries.size(), deliveries.toString());
  }

  @Test
  void openingAndDecidingARequestPostSignedEventsWithoutArguments() throws Exception {
    List<String[]> deliveries = Collections.synchronizedList(new ArrayList<>());
    HttpServer backend = backend();
    HttpServer receiver = receiver(deliveries);
    try {
      String notify =
          ", \"notify\": {\"url\": \"" + url(receiver) + "/hook\", \"keyEnv\": \"NOTIFY_KEY\"}";
      try (Gateway g =
          GatewayFactory.build(Json.parseObject(config(url(backend), notify)), ctx())) {
        String id = requestId(g.engine().call(OPERATOR, echo("orders")));
        await(deliveries, 1);
        String[] told = deliveries.get(0);
        assertEquals("APPROVAL_REQUESTED", told[0]);
        assertEquals(
            "sha256="
                + ApprovalWebhook.sign(
                    NOTIFY_KEY.getBytes(StandardCharsets.UTF_8),
                    told[1],
                    told[3].getBytes(StandardCharsets.UTF_8)),
            told[2]);
        Map<String, Object> event = Json.parseObject(told[3]);
        assertEquals(id, event.get("approvalRequestId"));
        assertEquals("olga", event.get("requester"));
        assertEquals(List.of("demo:tag:orders"), event.get("resources"));
        assertTrue(String.valueOf(event.get("deliveryId")).matches("ntf_[0-9a-f]{32}"), told[3]);
        for (String secret : List.of("evidence", "token", "receipt", "binding", "arguments")) {
          assertFalse(event.containsKey(secret), secret + " must not be in " + event);
        }
        assertFalse(told[3].contains("\"preview\""), told[3]);
        assertFalse(told[3].contains("\"token\""), told[3]);

        ApprovalService approvals = g.engine().approvals();
        assertEquals("APPROVED", approvals.decide(id, APPROVER, true).get("status"));
        await(deliveries, 2);
        assertEquals("APPROVAL_DECIDED", deliveries.get(1)[0]);
        Map<String, Object> decided = Json.parseObject(deliveries.get(1)[3]);
        assertEquals("APPROVED", decided.get("status"));
        assertFalse(event.get("deliveryId").equals(decided.get("deliveryId")));

        long deadline = System.currentTimeMillis() + 15_000;
        while (g.metrics().approvalNotifications("sent") < 2
            && System.currentTimeMillis() < deadline) {
          Thread.sleep(25);
        }
        assertTrue(g.metrics().approvalNotifications("sent") >= 2);
        assertTrue(
            g.metrics()
                .renderPrometheus()
                .contains("aegis_approval_notifications_total{result=\"sent\"}"));
      }
    } finally {
      backend.stop(0);
      receiver.stop(0);
    }
  }

  @Test
  void aReceiverThatIsDownLeavesTheCallUnchangedAndIncreasesTheFailedMetric() throws Exception {
    HttpServer backend = backend();
    HttpServer closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int deadPort = closed.getAddress().getPort();
    closed.stop(0);
    try {
      String notify =
          ", \"notify\": {\"url\": \"http://127.0.0.1:"
              + deadPort
              + "/hook\", \"keyEnv\": \"NOTIFY_KEY\", \"timeoutMs\": 200}";
      try (Gateway g =
          GatewayFactory.build(Json.parseObject(config(url(backend), notify)), ctx())) {
        CallOutcome held = g.engine().call(OPERATOR, echo("payments"));
        String id = requestId(held);
        assertEquals(DenyCodes.APPROVAL_REQUIRED, held.decision().code());
        long deadline = System.currentTimeMillis() + 15_000;
        while (g.metrics().approvalNotifications("failed") < 1
            && System.currentTimeMillis() < deadline) {
          Thread.sleep(25);
        }
        assertTrue(
            g.metrics().approvalNotifications("failed") >= 1, g.metrics().renderPrometheus());
        assertEquals("APPROVED", g.engine().approvals().decide(id, APPROVER, true).get("status"));
        deadline = System.currentTimeMillis() + 15_000;
        while (g.metrics().approvalNotifications("failed") < 2
            && System.currentTimeMillis() < deadline) {
          Thread.sleep(25);
        }
        assertTrue(g.metrics().approvalNotifications("failed") >= 2);
      }
    } finally {
      backend.stop(0);
    }
  }

  @Test
  void notificationCanBeSentWhenMetricsAreDisabled() throws Exception {
    List<String[]> deliveries = Collections.synchronizedList(new ArrayList<>());
    HttpServer backend = backend();
    HttpServer receiver = receiver(deliveries);
    try {
      Map<String, Object> cfg =
          new LinkedHashMap<>(
              Json.parseObject(
                  config(
                      url(backend),
                      ", \"notify\": {\"url\": \""
                          + url(receiver)
                          + "/hook\", \"keyEnv\": \"NOTIFY_KEY\"}")));
      cfg.put("metrics", Map.of("enabled", false));
      try (Gateway g = GatewayFactory.build(cfg, ctx())) {
        assertEquals(null, g.metrics());
        requestId(g.engine().call(OPERATOR, echo("orders")));
        await(deliveries, 1);
        assertEquals("APPROVAL_REQUESTED", deliveries.get(0)[0]);
      }
    } finally {
      backend.stop(0);
      receiver.stop(0);
    }
  }

  @Test
  void mistakesStopStartupWithTheKeyNamed() throws Exception {
    HttpServer backend = backend();
    try {
      String good =
          config(
              url(backend),
              ", \"notify\": {\"url\": \"http://127.0.0.1:18092/hook\", \"keyEnv\": \"NOTIFY_KEY\"}");
      Map<String, String> mistakes = new LinkedHashMap<>();
      mistakes.put(
          good.replace("http://127.0.0.1:18092/hook", "https://203.0.113.9/hook"),
          "approval.notify.url");
      mistakes.put(
          good.replace("http://127.0.0.1:18092/hook", "http://portal.example.org/hook"),
          "approval.notify.url must be https");
      mistakes.put(
          good.replace("\"keyEnv\": \"NOTIFY_KEY\"", "\"keyEnv\": \"SHORT_KEY\""), "32 bytes");
      mistakes.put(
          good.replace("\"keyEnv\": \"NOTIFY_KEY\"", "\"keyEnv\": \"UNSET_KEY\""), "UNSET_KEY");
      mistakes.put(
          good.replace(
              "\"keyEnv\": \"NOTIFY_KEY\"", "\"keyEnv\": \"NOTIFY_KEY\", \"timeoutMs\": 5"),
          "approval.notify.timeoutMs");
      mistakes.put(
          good.replace("\"url\": \"http://127.0.0.1:18092/hook\", ", ""),
          "approval.notify.url is required");
      mistakes.put(
          good.replace("\"keyEnv\": \"NOTIFY_KEY\"", "\"keyEnv\": \"NOTIFY_KEY\", \"extra\": true"),
          "unknown key");
      mistakes.put(good.replace("http://127.0.0.1:18092/hook", "not a uri"), "approval.notify.url");
      mistakes.put(
          good.replace(
              "\"keyEnv\": \"NOTIFY_KEY\"",
              "\"keyEnv\": \"NOTIFY_KEY\", \"consoleUrl\": \"https://user:pass@approvals.example.org/\""),
          "approval.notify.consoleUrl must not carry a user or password");
      mistakes.put(
          good.replace(
              "\"keyEnv\": \"NOTIFY_KEY\"",
              "\"keyEnv\": \"NOTIFY_KEY\", \"consoleUrl\": \"https://approvals.example.org/#x\""),
          "approval.notify.consoleUrl must not carry a fragment");
      mistakes.put(
          good.replace(
              "\"keyEnv\": \"NOTIFY_KEY\"",
              "\"keyEnv\": \"NOTIFY_KEY\", \"consoleUrl\": \"ftp://approvals.example.org/\""),
          "approval.notify.consoleUrl must be an http or https URL");
      mistakes.put(
          good.replace("\"url\": \"http://127.0.0.1:18092/hook\", ", "")
              .replace(
                  "\"keyEnv\": \"NOTIFY_KEY\"",
                  "\"consoleUrl\": \"https://approvals.example.org/\", \"keyEnv\": \"NOTIFY_KEY\""),
          "approval.notify.url is required");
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
