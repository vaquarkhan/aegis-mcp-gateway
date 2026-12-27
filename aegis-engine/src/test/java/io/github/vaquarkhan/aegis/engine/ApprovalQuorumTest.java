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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Approver quorum: a class that needs more than one different approver, one vote per person, and
 * one decline that closes the request.
 */
class ApprovalQuorumTest {

  private static final CallerIdentity SECOND_APPROVER =
      CallerIdentity.of("carol", Set.of("approvers"), "test-idp", "jwt");

  /** The same account as {@link EngineFixture#APPROVER}, spelled differently. */
  private static final CallerIdentity APPROVER_RESPELLED =
      CallerIdentity.of("BOB", Set.of("approvers"), "test-idp", "jwt");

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
  void aQuorumOfTwoNeedsTwoDifferentApprovers() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true).quorum(Map.of(ToolClass.MUTATE, 2), Map.of());
    String id = requestId(f.engine.call(OPERATOR, create("orders")));

    Map<String, Object> first = f.approvals.decide(id, APPROVER, true);
    assertEquals("PENDING", first.get("status"), "one approval is not a decision");
    assertEquals(2L, first.get("approvalsNeeded"));
    assertEquals(List.of("bob"), first.get("approvers"));
    assertFalse(first.containsKey("token"));
    assertEquals(
        id, requestId(f.engine.call(OPERATOR, create("orders"))), "the call is still held");

    // The same person does not count twice, however the name is spelled.
    for (CallerIdentity again : List.of(APPROVER, APPROVER_RESPELLED)) {
      ApprovalService.ApprovalException e =
          assertThrows(
              ApprovalService.ApprovalException.class, () -> f.approvals.decide(id, again, true));
      assertEquals(409, e.status(), e.getMessage());
    }
    assertEquals(
        List.of("bob"),
        f.approvals.pending(SECOND_APPROVER).get(0).get("approvers"),
        "the queue shows how far the request has come");

    Map<String, Object> second = f.approvals.decide(id, SECOND_APPROVER, true);
    assertEquals("APPROVED", second.get("status"));
    assertEquals("bob,carol", second.get("decidedBy"));

    CallOutcome run = f.engine.call(OPERATOR, create("orders"));
    assertTrue(run.allowed(), run.decision().toString());
    assertEquals("bob,carol", events(f, "ALLOW_INTENT").get(0).get("approvedBy"));

    List<Map<String, Object>> votes = events(f, "APPROVAL_DECISION");
    assertEquals(2, votes.size(), "each approval is journaled");
    assertEquals(1L, votes.get(0).get("approvalCount"));
    assertEquals(2L, votes.get(0).get("approvalsNeeded"));
    assertEquals(2L, votes.get(1).get("approvalCount"));
    assertEquals(2, events(f, "APPROVAL_REFUSED").size(), "so is each repeated attempt");
  }

  @Test
  void oneDeclineClosesARequestAndAClassWithoutAQuorumIsUnchanged() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.quorum(
        Map.of(ToolClass.DESTRUCTIVE, 3), Map.of("engine", Map.of(ToolClass.MUTATE, 2)));
    assertEquals(3, f.approvals.largestQuorum("engine"));

    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    f.approvals.decide(id, APPROVER, true);
    assertEquals("DENIED", f.approvals.decide(id, SECOND_APPROVER, false).get("status"));
    ApprovalService.ApprovalException late =
        assertThrows(
            ApprovalService.ApprovalException.class,
            () -> f.approvals.decide(id, SECOND_APPROVER, true));
    assertEquals(409, late.status(), late.getMessage());

    // The requester is refused under a quorum exactly as without one.
    String own = requestId(f.engine.call(OPERATOR, create("payments")));
    CallerIdentity requesterWhoApproves =
        CallerIdentity.of("olga", Set.of("approvers"), "test-idp", "jwt");
    assertEquals(
        403,
        assertThrows(
                ApprovalService.ApprovalException.class,
                () -> f.approvals.decide(own, requesterWhoApproves, true))
            .status());

    EngineFixture plain = new EngineFixture();
    String single = requestId(plain.engine.call(OPERATOR, create("orders")));
    Map<String, Object> decided = plain.approvals.decide(single, APPROVER, true);
    assertEquals("APPROVED", decided.get("status"));
    assertFalse(decided.containsKey("approvalsNeeded"), "no quorum, no new field");
    assertThrows(
        IllegalArgumentException.class,
        () -> plain.approvals.quorum(Map.of(ToolClass.MUTATE, 0), Map.of()));
  }
}
