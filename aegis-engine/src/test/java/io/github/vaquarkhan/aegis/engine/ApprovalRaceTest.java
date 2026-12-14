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
import static io.github.vaquarkhan.aegis.engine.EngineFixture.KEY;
import static io.github.vaquarkhan.aegis.engine.EngineFixture.OPERATOR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.engine.spi.AuditSink;
import io.github.vaquarkhan.aegis.engine.state.InMemoryStateStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Two operations on one approval request at the same moment. Each test places one operation between
 * two steps of the other with {@link HookedStateStore}, so the interleaving is the same on every
 * run.
 */
class ApprovalRaceTest {

  private static final CallerIdentity SECOND_APPROVER =
      CallerIdentity.of("carol", Set.of("approvers"), "test-idp", "jwt");

  private static final Action ACTION =
      new Action("create_topic", ToolClass.MUTATE, "kafka", List.of(), "sha256:args");
  private static final String BINDING = ACTION.binding("gw", "sha256:def");

  private final EngineFixture.MutableClock clock = new EngineFixture.MutableClock();
  private final InMemoryStateStore backing = new InMemoryStateStore(clock, 10_000);
  private final HookedStateStore store = new HookedStateStore(backing);

  private ApprovalService service(AuditSink journal) {
    return new ApprovalService(
        KEY,
        store,
        Set.of("approvers"),
        Duration.ofMinutes(30),
        Duration.ofMinutes(10),
        clock,
        journal,
        "gw");
  }

  private static int status(Runnable r) {
    return assertThrows(ApprovalService.ApprovalException.class, r::run).status();
  }

  @Test
  void aDecisionThatReachesTheStoreAsTheRequestExpiresCannotReplaceAnEarlierOne() {
    ApprovalService approvals = service(r -> {});
    String id = (String) approvals.request(OPERATOR, ACTION, BINDING, Map.of()).get("id");
    assertEquals("APPROVED", approvals.decide(id, APPROVER, true).get("status"));

    // A second approver passes the expiry check, and the request expires before the decision is
    // stored. The marker of the first decision is still there.
    store.before(
        HookedStateStore.Op.PUT_IF_ABSENT,
        "approval-decided:",
        () -> clock.advance(Duration.ofMinutes(31)));
    assertEquals(409, status(() -> approvals.decide(id, SECOND_APPROVER, false)));
  }

  @Test
  void aReceiptWrittenWhileADecisionIsMadeDoesNotPutTheRequestBackToPending() {
    ApprovalService approvals = service(r -> {});
    String id = (String) approvals.request(OPERATOR, ACTION, BINDING, Map.of()).get("id");

    // The requester's call has read the pending request; before it writes the receipt, an
    // approver approves.
    store.after(
        HookedStateStore.Op.GET, "approval-req:", () -> approvals.decide(id, APPROVER, true));
    assertFalse(approvals.attachReceipt(OPERATOR, BINDING, "receipt-of-a-preview"));

    Map<String, Object> seen = approvals.get(id, OPERATOR);
    assertEquals("APPROVED", seen.get("status"));
    assertTrue(seen.containsKey("token"), "the approval and its token are still there");
  }

  @Test
  void aRequesterWriteThatLandsAfterTheDecisionDoesNotLeaveADecidedRequestPending() {
    ApprovalService approvals = service(r -> {});
    String id = (String) approvals.request(OPERATOR, ACTION, BINDING, Map.of()).get("id");
    String pendingRecord = backing.get("approval-req:" + id).orElseThrow();

    // A requester-side write that was already past its own check lands right after the decision.
    store.after(
        HookedStateStore.Op.PUT,
        "approval-req:",
        () ->
            backing.put(
                "approval-req:" + id, pendingRecord, clock.instant().plus(Duration.ofMinutes(30))));
    approvals.decide(id, APPROVER, true);

    assertEquals("APPROVED", approvals.get(id, OPERATOR).get("status"));
    assertEquals(409, status(() -> approvals.decide(id, SECOND_APPROVER, true)));
  }
}
