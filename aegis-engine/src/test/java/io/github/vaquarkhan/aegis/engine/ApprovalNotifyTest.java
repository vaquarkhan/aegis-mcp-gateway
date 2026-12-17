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
package io.github.vaquarkhan.aegis.engine;

import static io.github.vaquarkhan.aegis.engine.EngineFixture.APPROVER;
import static io.github.vaquarkhan.aegis.engine.EngineFixture.OPERATOR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.model.CorrelationId;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.observe.DecisionMetrics;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An approval notifier hears that a request opened and that it was decided. The event names the
 * request and never carries evidence, a token or a receipt. A notifier that fails changes nothing.
 */
class ApprovalNotifyTest {

  private static ToolCall create(String topic) {
    return new ToolCall("1", "create_topic", Map.of("topic", topic), Map.of(), "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  @Test
  void aNotifierHearsOfTheRequestAndTheDecisionAndNeverOfItsContent() throws Exception {
    EngineFixture f = new EngineFixture();
    List<Map<String, Object>> told = new ArrayList<>();
    f.approvals.notifier(told::add);
    f.approvals.consoleUrl("https://approvals.example.org/");
    String id;
    try (CorrelationId.Scope ignored = CorrelationId.bind("req-opened-it")) {
      id = requestId(f.engine.call(OPERATOR, create("orders")));
      requestId(f.engine.call(OPERATOR, create("orders")));
    }
    assertEquals(1, told.size(), "a reused request is not announced again");
    assertEquals("APPROVAL_REQUESTED", told.get(0).get("event"));
    assertEquals(id, told.get(0).get("approvalRequestId"));
    assertEquals("olga", told.get(0).get("requester"));
    assertEquals(List.of("kafka:topic:orders"), told.get(0).get("resources"));
    assertEquals("req-opened-it", told.get(0).get("correlationId"));
    assertEquals(
        "https://approvals.example.org/#request=" + id,
        told.get(0).get("openUrl"),
        String.valueOf(told.get(0)));
    assertEquals(
        "https://approvals.example.org/#request=" + id + "&intent=approve",
        told.get(0).get("approveUrl"));
    assertEquals(
        "https://approvals.example.org/#request=" + id + "&intent=decline",
        told.get(0).get("declineUrl"));

    f.approvals.decide(id, APPROVER, true);
    assertEquals(2, told.size());
    assertEquals("APPROVAL_DECIDED", told.get(1).get("event"));
    assertEquals("APPROVED", told.get(1).get("status"));
    assertEquals("bob", told.get(1).get("decidedBy"));
    assertEquals(
        "https://approvals.example.org/#request=" + id,
        told.get(1).get("openUrl"),
        String.valueOf(told.get(1)));
    assertFalse(told.get(1).containsKey("approveUrl"), "a decided event has no approve action");
    assertFalse(told.get(1).containsKey("declineUrl"), "a decided event has no decline action");
    // Each event has an id of its own, so a receiver can tell a repeat or a replay from a new one.
    for (Map<String, Object> event : told) {
      assertTrue(
          String.valueOf(event.get("deliveryId")).matches("ntf_[0-9a-f]{32}"), event.toString());
    }
    assertFalse(told.get(0).get("deliveryId").equals(told.get(1).get("deliveryId")));
    for (Map<String, Object> event : told) {
      for (String secret :
          List.of("evidence", "token", "receipt", "binding", "caller", "arguments")) {
        assertFalse(event.containsKey(secret), secret + " must not be in " + event);
      }
      String open = String.valueOf(event.get("openUrl"));
      assertFalse(
          open.contains("token") || open.contains("Token") || open.contains("Bearer"), open);
    }

    // A notifier that fails changes nothing.
    f.approvals.notifier(
        e -> {
          throw new IllegalStateException("receiver down");
        });
    String next = requestId(f.engine.call(OPERATOR, create("payments")));
    assertEquals("APPROVED", f.approvals.decide(next, APPROVER, true).get("status"));
  }

  @Test
  void notificationMetricsStayOffThePrometheusTextUntilAnEventIsCounted() {
    DecisionMetrics metrics = new DecisionMetrics();
    assertEquals(0, metrics.approvalNotifications("sent"));
    assertFalse(metrics.renderPrometheus().contains("aegis_approval_notifications_total"));
    metrics.approvalNotification("sent");
    metrics.approvalNotification("failed");
    metrics.approvalNotification("dropped");
    assertEquals(1, metrics.approvalNotifications("sent"));
    assertEquals(1, metrics.approvalNotifications("failed"));
    assertEquals(1, metrics.approvalNotifications("dropped"));
    String text = metrics.renderPrometheus();
    assertTrue(text.contains("aegis_approval_notifications_total{result=\"sent\"} 1"), text);
    assertTrue(text.contains("aegis_approval_notifications_total{result=\"failed\"} 1"), text);
    assertTrue(text.contains("aegis_approval_notifications_total{result=\"dropped\"} 1"), text);
  }
}
