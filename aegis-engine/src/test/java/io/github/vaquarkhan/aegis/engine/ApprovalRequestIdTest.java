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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.CorrelationId;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The request id and trace id of the call that opened an approval request stay on that request, its
 * approval records, and the admin views. A later call that reuses the request does not replace
 * them.
 */
class ApprovalRequestIdTest {

  private static ToolCall create(String topic) {
    return new ToolCall("1", "create_topic", Map.of("topic", topic), Map.of(), "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  private static List<Map<String, Object>> events(EngineFixture f, String event) {
    return f.audit.records().stream().filter(r -> event.equals(r.get("event"))).toList();
  }

  @Test
  void approvalRecordsCarryTheRequestIdOfTheCallThatOpenedTheRequest() throws Exception {
    EngineFixture f = new EngineFixture();
    String id;
    try (CorrelationId.Scope ignored = CorrelationId.bind("req-opened-it")) {
      id = requestId(f.engine.call(OPERATOR, create("orders")));
    }
    // A later call reuses the request; it keeps the id of the call that opened it.
    try (CorrelationId.Scope ignored = CorrelationId.bind("req-came-later")) {
      assertEquals(id, requestId(f.engine.call(OPERATOR, create("orders"))));
    }
    Map<String, Object> shown = f.approvals.get(id, APPROVER);
    assertEquals("req-opened-it", shown.get("correlationId"));
    assertTrue(
        shown.get("traceId") instanceof String && !String.valueOf(shown.get("traceId")).isBlank());
    assertEquals(
        shown.get("correlationId"),
        f.approvals.pending(APPROVER).get(0).get("correlationId"),
        "the list route returns the same id");
    assertEquals(shown.get("traceId"), f.approvals.pending(APPROVER).get(0).get("traceId"));

    assertThrows(
        ApprovalService.ApprovalException.class,
        () -> f.approvals.decide(id, EngineFixture.ANALYST, true));
    f.approvals.decide(id, APPROVER, true);

    assertEquals("req-opened-it", events(f, "APPROVAL_REFUSED").get(0).get("correlationId"));
    assertEquals("req-opened-it", events(f, "APPROVAL_DECISION").get(0).get("correlationId"));
    assertEquals(shown.get("traceId"), events(f, "APPROVAL_REFUSED").get(0).get("traceId"));
    assertEquals(shown.get("traceId"), events(f, "APPROVAL_DECISION").get(0).get("traceId"));
    List<Map<String, Object>> held = events(f, "DECISION");
    assertEquals(id, held.get(0).get("approvalRequestId"), "the call names the request it opened");
    assertEquals(id, held.get(1).get("approvalRequestId"), "and the one it reused");
    assertEquals("req-opened-it", held.get(0).get("correlationId"));
    assertEquals("req-came-later", held.get(1).get("correlationId"));
    // One search for the request id finds the call and its approval.
    long found =
        f.audit.records().stream()
            .filter(r -> "req-opened-it".equals(r.get("correlationId")))
            .count();
    assertEquals(3, found, f.audit.records().toString());
  }

  @Test
  void aDryRunThatOpensARequestNamesItOnTheDryRunRecord() throws Exception {
    EngineFixture f = new EngineFixture();
    CallOutcome dry;
    try (CorrelationId.Scope ignored = CorrelationId.bind("req-dry-run")) {
      dry =
          f.engine.call(
              OPERATOR,
              new ToolCall(
                  "1",
                  "delete_topic",
                  Map.of("topic", "staging.tmp"),
                  Map.of(ControlTokens.META_DRY_RUN, true),
                  "2026-07-28"));
    }
    assertTrue(dry.allowed(), dry.decision().toString());
    String id = String.valueOf(dry.governance().get("approvalRequestId"));
    Map<String, Object> record = events(f, "DRY_RUN_RESULT").get(0);
    assertEquals(id, record.get("approvalRequestId"));
    assertEquals("req-dry-run", record.get("correlationId"));
    assertEquals("req-dry-run", f.approvals.get(id, APPROVER).get("correlationId"));
  }

  @Test
  void aRequestStoredBeforeThisChangeStillLoadsAndItsTokenStillVerifies() throws Exception {
    EngineFixture f = new EngineFixture();
    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    String key = "approval-req:" + id;
    Map<String, Object> stored =
        new LinkedHashMap<>(Json.parseObject(f.state.get(key).orElseThrow()));
    stored.remove("correlationId");
    stored.remove("traceId");
    f.state.put(key, Json.write(stored), Instant.parse(String.valueOf(stored.get("expiresAt"))));

    Map<String, Object> shown = f.approvals.get(id, APPROVER);
    assertEquals(id, shown.get("id"));
    assertNull(shown.get("correlationId"));
    assertNull(shown.get("traceId"));
    assertEquals(id, f.approvals.pending(APPROVER).get(0).get("id"));

    f.approvals.decide(id, APPROVER, true);
    Map<String, Object> decided = events(f, "APPROVAL_DECISION").get(0);
    assertEquals(id, decided.get("approvalRequestId"));
    assertFalse(decided.containsKey("correlationId"));
    assertFalse(decided.containsKey("traceId"));

    Map<String, Object> view = f.approvals.get(id, OPERATOR);
    String token = (String) view.get("token");
    Action action =
        new Action(
            "create_topic",
            ToolClass.MUTATE,
            "engine",
            List.of("kafka:topic:orders"),
            String.valueOf(view.get("argsDigest")));
    assertTrue(
        f.approvals.verify(OPERATOR, action, String.valueOf(view.get("binding")), token).ok(),
        "a request stored without the new fields still issues a token that verifies");
  }
}
