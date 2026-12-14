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

import io.github.vaquarkhan.aegis.engine.control.RateLimiter;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Preview on hold: a client that sends no control value completes a DESTRUCTIVE call with "call,
 * held, call again", and an approval never runs a call whose preview nobody could have seen.
 */
class PreviewOnHoldTest {

  /** What a stock MCP client sends: the tool and its arguments, nothing else. */
  private static ToolCall delete(String topic) {
    return new ToolCall("1", "delete_topic", Map.of("topic", topic), Map.of(), "2026-07-28");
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
  void aClientThatKnowsNoControlValueCompletesADestructiveCall() throws Exception {
    EngineFixture f = new EngineFixture();
    f.engine.previewOnHold(true);
    f.approvals.promoteOnRetry(true);

    CallOutcome held = f.engine.call(OPERATOR, delete("staging.tmp"));
    String id = requestId(held);
    assertEquals(true, held.decision().data().get("previewOnHold"));
    assertEquals(0, f.executor.calls.size(), "nothing ran");
    // What the client (or the model behind it) reads tells it what to do next.
    String text =
        String.valueOf(
            ((Map<?, ?>) ((java.util.List<?>) held.toMcpResult().get("content")).get(0))
                .get("text"));
    assertTrue(text.endsWith("repeat the same call once it is approved."), text);
    // The approver's queue shows the preview, and the receipt is kept out of every view.
    Map<String, Object> queued = f.approvals.pending(APPROVER).get(0);
    assertEquals(id, queued.get("id"));
    assertTrue(((Map<?, ?>) queued.get("evidence")).containsKey("preview"), queued.toString());
    assertFalse(queued.containsKey("receipt"));
    assertFalse(f.approvals.get(id, OPERATOR).containsKey("receipt"), "not even for the requester");
    Map<String, Object> preview = events(f, "DRY_RUN_RESULT").get(0);
    assertEquals(true, preview.get("previewOnHold"), "journaled as the gateway's own dry run");
    assertEquals(id, preview.get("approvalRequestId"));

    // Held again while pending: the same request, and no second preview.
    assertEquals(id, requestId(f.engine.call(OPERATOR, delete("staging.tmp"))));
    assertEquals(1, events(f, "DRY_RUN_RESULT").size());

    f.approvals.decide(id, APPROVER, true);
    CallOutcome run = f.engine.call(OPERATOR, delete("staging.tmp"));
    assertTrue(run.allowed(), run.decision().toString());
    assertEquals(1, f.executor.calls.size());
    Map<String, Object> intent = events(f, "ALLOW_INTENT").get(1); // the first is the preview's
    assertEquals("gateway", intent.get("receiptOrigin"));
    assertEquals(true, intent.get("approvalPromoted"));
    assertEquals("bob", intent.get("approvedBy"));

    // One approval, one call.
    assertNotEquals(id, requestId(f.engine.call(OPERATOR, delete("staging.tmp"))));
    assertEquals(1, f.executor.calls.size());
  }

  @Test
  void afterADeclineTheNextRequestHasAPreviewOfItsOwnAndItsApprovalRunsTheCall() throws Exception {
    EngineFixture f = new EngineFixture();
    f.engine.previewOnHold(true);
    f.approvals.promoteOnRetry(true);
    String declined = requestId(f.engine.call(OPERATOR, delete("staging.tmp")));
    assertEquals("DENIED", f.approvals.decide(declined, APPROVER, false).get("status"));

    // The caller repeats at once, while the declined request's receipt would still verify.
    CallOutcome again = f.engine.call(OPERATOR, delete("staging.tmp"));
    String second = requestId(again);
    assertNotEquals(declined, second);
    assertEquals(true, again.decision().data().get("previewOnHold"));
    assertTrue(
        ((Map<?, ?>) f.approvals.get(second, APPROVER).get("evidence")).containsKey("preview"),
        "the approvers of the new request see a preview");
    assertEquals(2, events(f, "DRY_RUN_RESULT").size(), "a preview was run for the new request");

    // And the approval of that request is not thrown away: repeating the call runs it.
    f.approvals.decide(second, APPROVER, true);
    CallOutcome run = f.engine.call(OPERATOR, delete("staging.tmp"));
    assertTrue(run.allowed(), run.decision().toString());
    assertEquals(1, f.executor.calls.size());
  }

  @Test
  void aTokenOfAnEarlierRequestCannotRunTheCallOnTheUndecidedPreviewOfALaterOne() throws Exception {
    EngineFixture f = new EngineFixture();
    f.engine.previewOnHold(true);
    f.approvals.promoteOnRetry(true);
    String first = requestId(f.engine.call(OPERATOR, delete("staging.tmp")));

    // Approved after the kept receipt expired (15 minutes): the approval is set aside on the
    // repeat, and a new request with a new preview is opened.
    f.clock.advance(Duration.ofMinutes(20));
    f.approvals.decide(first, APPROVER, true);
    String second = requestId(f.engine.call(OPERATOR, delete("staging.tmp")));
    assertNotEquals(first, second);
    assertEquals("PENDING", f.approvals.get(second, APPROVER).get("status"));

    // The requester still reads the first request's token, and presents it without a receipt.
    String oldToken = String.valueOf(f.approvals.get(first, OPERATOR).get("token"));
    CallOutcome replay =
        f.engine.call(
            OPERATOR,
            new ToolCall(
                "1",
                "delete_topic",
                Map.of("topic", "staging.tmp"),
                Map.of(ControlTokens.META_APPROVAL, oldToken),
                "2026-07-28"));

    assertEquals(DenyCodes.VRP_FAILED, replay.decision().code(), replay.decision().toString());
    assertEquals(0, f.executor.calls.size(), "no approver decided on the second preview");
  }

  @Test
  void withTheSwitchOffTheCallStillNeedsTheClientsOwnReceipt() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.promoteOnRetry(true);
    CallOutcome held = f.engine.call(OPERATOR, delete("staging.tmp"));
    String id = requestId(held);
    assertFalse(held.decision().data().containsKey("previewOnHold"));
    assertTrue(events(f, "DRY_RUN_RESULT").isEmpty());
    f.approvals.decide(id, APPROVER, true);
    CallOutcome noReceipt = f.engine.call(OPERATOR, delete("staging.tmp"));
    assertEquals(
        DenyCodes.VRP_FAILED, noReceipt.decision().code(), noReceipt.decision().toString());
    assertEquals(0, f.executor.calls.size());
  }

  @Test
  void anApprovalGivenWithoutAPreviewCannotRunTheCall() throws Exception {
    // Two calls a minute. A read and the held call take both, so the preview, which is charged to
    // the caller like any call, is refused by the rate limit.
    EngineFixture f = new EngineFixture(List.of(), new RateLimiter(2, 0, 0, 1, 5, 20), 3);
    f.engine.previewOnHold(true);
    f.approvals.promoteOnRetry(true);
    assertTrue(
        f.engine
            .call(OPERATOR, new ToolCall("1", "list_topics", Map.of(), Map.of(), "2026-07-28"))
            .allowed());
    f.executor.calls.clear();

    CallOutcome held = f.engine.call(OPERATOR, delete("staging.tmp"));
    String id = requestId(held);
    assertEquals(false, held.decision().data().get("previewOnHold"));
    assertEquals(DenyCodes.RATE_LIMITED, held.decision().data().get("previewError"));
    assertTrue(
        held.decision().reason().contains("preview could not be produced"),
        held.decision().reason());
    assertFalse(
        ((Map<?, ?>) f.approvals.pending(APPROVER).get(0).get("evidence")).containsKey("preview"));

    // An approver decides anyway. The approval does not run the call: it is set aside, and the
    // next call asks again, this time with a preview.
    f.approvals.decide(id, APPROVER, true);
    f.clock.advance(Duration.ofMinutes(1));
    CallOutcome again = f.engine.call(OPERATOR, delete("staging.tmp"));
    String second = requestId(again);
    assertNotEquals(id, second);
    assertEquals(true, again.decision().data().get("previewOnHold"), "now with its preview");
    assertEquals(0, f.executor.calls.size());
    assertTrue(
        ((Map<?, ?>) f.approvals.get(second, APPROVER).get("evidence")).containsKey("preview"));

    f.clock.advance(Duration.ofMinutes(1));
    assertEquals(second, requestId(f.engine.call(OPERATOR, delete("staging.tmp"))));
    f.approvals.decide(second, APPROVER, true);
    f.clock.advance(Duration.ofMinutes(1));
    assertTrue(f.engine.call(OPERATOR, delete("staging.tmp")).allowed());
    assertEquals(1, f.executor.calls.size());
  }
}
