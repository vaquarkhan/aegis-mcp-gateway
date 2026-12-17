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
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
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
  void aVoteTheJournalCouldNotRecordNeverCompletesAQuorum() {
    AtomicReference<ApprovalService> approvals = new AtomicReference<>();
    AtomicReference<String> request = new AtomicReference<>();
    List<Map<String, Object>> duringTheFailedAppend = new ArrayList<>();
    List<Map<String, Object>> journaled = new ArrayList<>();
    boolean[] failNext = {true};
    AuditSink journal =
        record -> {
          if ("APPROVAL_DECISION".equals(record.get("event")) && failNext[0]) {
            failNext[0] = false;
            // While the first approver's vote is being journaled, a second approver votes.
            duringTheFailedAppend.add(approvals.get().decide(request.get(), SECOND_APPROVER, true));
            throw new IOException("disk full");
          }
          journaled.add(Map.copyOf(record));
        };
    approvals.set(service(journal).quorum(Map.of(ToolClass.MUTATE, 2), Map.of()));
    request.set((String) approvals.get().request(OPERATOR, ACTION, BINDING, Map.of()).get("id"));

    assertEquals(503, status(() -> approvals.get().decide(request.get(), APPROVER, true)));

    // The second approver's vote is journaled and stands; the first one's is not and does not
    // count, so the request has one approval, not two.
    assertEquals("PENDING", duringTheFailedAppend.get(0).get("status"));
    assertEquals("PENDING", approvals.get().get(request.get(), OPERATOR).get("status"));
    assertFalse(approvals.get().get(request.get(), OPERATOR).containsKey("token"));
    assertEquals(
        List.of("carol"), approvals.get().get(request.get(), SECOND_APPROVER).get("approvers"));
    assertEquals(1, journaled.size(), "one journaled vote");

    // The first approver was told the vote was not made, and can make it again.
    Map<String, Object> decided = approvals.get().decide(request.get(), APPROVER, true);
    assertEquals("APPROVED", decided.get("status"));
    assertEquals("bob,carol", decided.get("decidedBy"));
    assertEquals(2, journaled.size());
    assertEquals(2L, journaled.get(1).get("approvalCount"));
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
    Instant exp = clock.instant().plus(Duration.ofMinutes(30));

    // A stale compare-and-set with the pending JSON, as a late receipt or preview would send,
    // cannot replace the decided record.
    store.after(
        HookedStateStore.Op.COMPARE_AND_SET,
        "approval-req:",
        () ->
            assertFalse(
                backing.compareAndSet("approval-req:" + id, pendingRecord, pendingRecord, exp)));
    approvals.decide(id, APPROVER, true);

    assertEquals("APPROVED", approvals.get(id, OPERATOR).get("status"));
    assertFalse(approvals.attachReceipt(OPERATOR, BINDING, "receipt-after-decision"));
    assertEquals(409, status(() -> approvals.decide(id, SECOND_APPROVER, true)));
  }
}
