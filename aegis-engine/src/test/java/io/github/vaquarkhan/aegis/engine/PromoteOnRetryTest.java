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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Promote on retry: the requester's repeat of an approved call uses the stored approval token, with
 * every binding of a presented token intact.
 */
class PromoteOnRetryTest {

  private static final CallerIdentity OTHER_OPERATOR =
      CallerIdentity.of("oleg", Set.of("analysts", "operators"), "test-idp", "jwt");

  private static ToolCall create(String topic) {
    return new ToolCall("1", "create_topic", Map.of("topic", topic), Map.of(), "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  @Test
  void theSameCallerRepeatingTheSameCallIsPromotedOnce() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true);
    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    assertEquals(id, requestId(f.engine.call(OPERATOR, create("orders"))), "still pending");
    f.approvals.decide(id, APPROVER, true);

    // Another caller and another action are not covered by this approval.
    assertNotEquals(id, requestId(f.engine.call(OTHER_OPERATOR, create("orders"))));
    assertNotEquals(id, requestId(f.engine.call(OPERATOR, create("payments"))));
    assertEquals(0, f.executor.calls.size());

    CallOutcome promoted = f.engine.call(OPERATOR, create("orders"));
    assertTrue(promoted.allowed(), promoted.decision().toString());
    assertEquals(1, f.executor.calls.size());
    Map<String, Object> intent =
        f.audit.records().stream()
            .filter(r -> "ALLOW_INTENT".equals(r.get("event")))
            .findFirst()
            .orElseThrow();
    assertEquals("bob", intent.get("approvedBy"));
    assertEquals(true, intent.get("approvalPromoted"), "the journal says no token was presented");

    // Single use: the next identical call needs a new approval.
    assertNotEquals(id, requestId(f.engine.call(OPERATOR, create("orders"))));
    assertEquals(1, f.executor.calls.size());
  }

  @Test
  void itIsOffByDefaultAndAPresentedTokenStillWorks() throws Exception {
    EngineFixture f = new EngineFixture();
    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    f.approvals.decide(id, APPROVER, true);
    assertEquals(
        id, requestId(f.engine.call(OPERATOR, create("orders"))), "no token, no promotion");
    String token = (String) f.approvals.get(id, OPERATOR).get("token");
    CallOutcome o =
        f.engine.call(
            OPERATOR,
            new ToolCall(
                "1",
                "create_topic",
                Map.of("topic", "orders"),
                Map.of(ControlTokens.META_APPROVAL, token),
                "2026-07-28"));
    assertTrue(o.allowed(), o.decision().toString());
    assertFalse(f.audit.records().stream().anyMatch(r -> r.containsKey("approvalPromoted")));
  }

  @Test
  void anExpiredApprovalIsNotPromotedAndTheCallCanBeRequestedAgain() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true);
    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    f.approvals.decide(id, APPROVER, true);
    f.clock.advance(Duration.ofMinutes(11)); // token lifetime is 10 minutes, the request 30
    String again = requestId(f.engine.call(OPERATOR, create("orders")));
    assertNotEquals(id, again, "a new request, not the approval that can no longer promote");
    assertEquals(0, f.executor.calls.size());
    f.approvals.decide(again, APPROVER, true);
    assertTrue(f.engine.call(OPERATOR, create("orders")).allowed());
  }

  @Test
  void aDeclinedRequestIsNeverPromoted() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true);
    String id = requestId(f.engine.call(OPERATOR, create("orders")));
    f.approvals.decide(id, APPROVER, false);
    assertNotEquals(id, requestId(f.engine.call(OPERATOR, create("orders"))));
    assertEquals(0, f.executor.calls.size());
  }

  @Test
  void aDestructiveCallStillNeedsItsDryRunReceiptAndTheApprovalIsNotSpentWithoutIt()
      throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true);
    Map<String, Object> args = Map.of("topic", "staging.tmp");
    CallOutcome dry =
        f.engine.call(
            OPERATOR,
            new ToolCall(
                "1", "delete_topic", args, Map.of(ControlTokens.META_DRY_RUN, true), "2026-07-28"));
    assertTrue(dry.allowed(), dry.decision().toString());
    String receipt = (String) dry.governance().get("dryRunReceipt");
    String id = String.valueOf(dry.governance().get("approvalRequestId"));
    f.approvals.decide(id, APPROVER, true);

    CallOutcome noReceipt =
        f.engine.call(OPERATOR, new ToolCall("1", "delete_topic", args, Map.of(), "2026-07-28"));
    assertEquals(
        DenyCodes.VRP_FAILED, noReceipt.decision().code(), noReceipt.decision().toString());
    assertEquals(0, f.executor.calls.size());

    CallOutcome withReceipt =
        f.engine.call(
            OPERATOR,
            new ToolCall(
                "1",
                "delete_topic",
                args,
                Map.of(ControlTokens.META_RECEIPT, receipt),
                "2026-07-28"));
    assertTrue(withReceipt.allowed(), withReceipt.decision().toString());
    assertEquals(1, f.executor.calls.size(), "the approval was still there to promote");
  }
}
