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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.control.RateLimiter;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Time-boxed approval grants: what they cover, how they end, and who may hand them out. */
class ApprovalGrantTest {

  private static final CallerIdentity OTHER_OPERATOR =
      CallerIdentity.of("oleg", Set.of("analysts", "operators"), "test-idp", "jwt");

  private static ToolCall create(String topic, long partitions) {
    return new ToolCall(
        "1",
        "create_topic",
        Map.of("topic", topic, "partitions", partitions),
        Map.of(),
        "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  private static EngineFixture withGrants() throws Exception {
    EngineFixture f = new EngineFixture();
    f.approvals.grants(
        new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE)));
    return f;
  }

  private static int status(Runnable r) {
    return assertThrows(ApprovalService.ApprovalException.class, r::run).status();
  }

  @Test
  void aGrantAllowsExactlyItsUsesOnItsResourceAndNothingElse() throws Exception {
    EngineFixture f = withGrants();
    String id = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    Map<String, Object> granted = f.approvals.grant(id, APPROVER, 600, 3);
    assertEquals("GRANTED", granted.get("status"));
    assertFalse(granted.containsKey("token"));
    @SuppressWarnings("unchecked")
    String grantId = String.valueOf(((Map<String, Object>) granted.get("grant")).get("id"));

    // Three matching calls run; the arguments other than the resource may differ.
    for (long partitions = 1; partitions <= 3; partitions++) {
      CallOutcome o = f.engine.call(OPERATOR, create("orders", partitions));
      assertTrue(o.allowed(), o.decision().toString());
    }
    assertEquals(3, f.executor.calls.size());
    // Another resource, and another caller, are held as before.
    requestId(f.engine.call(OPERATOR, create("payments", 1)));
    requestId(f.engine.call(OTHER_OPERATOR, create("orders", 1)));
    // The fourth call is held and opens a new request.
    assertNotEquals(id, requestId(f.engine.call(OPERATOR, create("orders", 1))));
    assertEquals(3, f.executor.calls.size());

    List<Map<String, Object>> intents =
        f.audit.records().stream().filter(r -> "ALLOW_INTENT".equals(r.get("event"))).toList();
    assertEquals(3, intents.size());
    for (int i = 0; i < 3; i++) {
      assertEquals(grantId, intents.get(i).get("grantId"));
      assertEquals((long) (i + 1), intents.get(i).get("grantUse"));
      assertEquals("bob", intents.get(i).get("approvedBy"));
    }
    Map<String, Object> decision =
        f.audit.records().stream()
            .filter(r -> "APPROVAL_DECISION".equals(r.get("event")))
            .findFirst()
            .orElseThrow();
    assertEquals("GRANTED", decision.get("decision"));
    assertEquals(grantId, decision.get("grantId"));
    assertEquals(3L, decision.get("grantMaxUses"));
  }

  @Test
  void aRevokedOrExpiredGrantAllowsNothing() throws Exception {
    EngineFixture f = withGrants();
    String id = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    @SuppressWarnings("unchecked")
    String grantId =
        String.valueOf(
            ((Map<String, Object>) f.approvals.grant(id, APPROVER, 600, 3).get("grant")).get("id"));
    assertTrue(f.engine.call(OPERATOR, create("orders", 1)).allowed());
    List<Map<String, Object>> inForce = f.approvals.grantsInForce(APPROVER, "engine");
    assertEquals(1, inForce.size());
    assertEquals(1L, inForce.get(0).get("uses"));
    assertFalse(inForce.get(0).containsKey("scope"));

    assertEquals("REVOKED", f.approvals.revokeGrant(grantId, APPROVER).get("status"));
    requestId(f.engine.call(OPERATOR, create("orders", 1)));
    assertEquals(1, f.executor.calls.size());
    Map<String, Object> revoked =
        f.audit.records().stream()
            .filter(r -> "GRANT_REVOKED".equals(r.get("event")))
            .findFirst()
            .orElseThrow();
    assertEquals("bob", revoked.get("approver"), "the journal shows who revoked it");
    assertEquals(grantId, revoked.get("grantId"));
    assertEquals(404, status(() -> f.approvals.revokeGrant(grantId, APPROVER)));
    assertEquals(403, status(() -> f.approvals.revokeGrant(grantId, OPERATOR)));

    // A grant that has run out of time allows nothing either.
    String second = requestId(f.engine.call(OPERATOR, create("payments", 1)));
    f.approvals.grant(second, APPROVER, 60, 3);
    assertTrue(f.engine.call(OPERATOR, create("payments", 1)).allowed());
    f.clock.advance(Duration.ofSeconds(61));
    requestId(f.engine.call(OPERATOR, create("payments", 1)));
    assertTrue(f.approvals.grantsInForce(APPROVER, null).isEmpty());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> grantOf(Map<String, Object> granted) {
    return (Map<String, Object>) granted.get("grant");
  }

  @Test
  void aUseThatWouldLandAfterTheEndTimeIsRefusedAndTheCallAsksForApprovalAgain() throws Exception {
    HookedStateStore[] hooked = new HookedStateStore[1];
    EngineFixture f =
        new EngineFixture(
            List.of(),
            RateLimiter.DISABLED,
            3,
            EngineFixture::bind,
            store -> hooked[0] = new HookedStateStore(store));
    f.approvals.grants(
        new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE)));
    String id = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    f.approvals.grant(id, APPROVER, 60, 3);
    assertTrue(f.engine.call(OPERATOR, create("orders", 1)).allowed());

    // The grant is in force when step 4 checks it. Its end time passes just before the use is
    // taken, as it does for a call in flight across the expiry instant.
    hooked[0].before(
        HookedStateStore.Op.PUT_IF_ABSENT,
        "approval-grant-use:",
        () -> f.clock.advance(Duration.ofSeconds(61)));
    CallOutcome late = f.engine.call(OPERATOR, create("orders", 2));

    assertNotEquals(id, requestId(late), "a normal approval request, and a new one");
    assertEquals("this MUTATE call needs a per-call approval", late.decision().reason());
    assertEquals(1, f.executor.calls.size(), "nothing ran after the end time");
    assertEquals(
        List.of(1L),
        f.audit.records().stream()
            .filter(r -> "ALLOW_INTENT".equals(r.get("event")))
            .map(r -> r.get("grantUse"))
            .toList(),
        "and no second use was journaled");
  }

  @Test
  void aUseAtTheEndInstantIsRefusedAndASpentOrRevokedGrantGivesNoUse() throws Exception {
    EngineFixture f = withGrants();
    String id = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    Map<String, Object> grant = grantOf(f.approvals.grant(id, APPROVER, 60, 2));
    String grantId = String.valueOf(grant.get("id"));
    Instant end = Instant.parse(String.valueOf(grant.get("expiresAt")));
    ApprovalService.GrantUse use = new ApprovalService.GrantUse(grantId, "bob", 2, end);

    assertEquals(1, f.approvals.useGrant(use));
    assertEquals(2, f.approvals.useGrant(use));
    assertEquals(0, f.approvals.useGrant(use), "spent");

    // At the end instant, and at any time after it, there is no use: not the next one and not,
    // once the markers of the earlier uses could have lapsed, the first one again.
    f.clock.now = end;
    assertEquals(0, f.approvals.useGrant(use), "the end instant is outside the grant");
    requestId(f.engine.call(OPERATOR, create("orders", 1)));
    f.clock.advance(Duration.ofMinutes(30));
    assertEquals(0, f.approvals.useGrant(use), "long after the end");

    // A use taken after a revocation is refused although the caller still holds the handle.
    EngineFixture g = withGrants();
    String second = requestId(g.engine.call(OPERATOR, create("orders", 1)));
    Map<String, Object> revocable = grantOf(g.approvals.grant(second, APPROVER, 600, 3));
    ApprovalService.GrantUse held =
        new ApprovalService.GrantUse(
            String.valueOf(revocable.get("id")),
            "bob",
            3,
            Instant.parse(String.valueOf(revocable.get("expiresAt"))));
    g.approvals.revokeGrant(held.grantId(), APPROVER);
    assertEquals(0, g.approvals.useGrant(held), "revoked between the check and the use");
  }

  @Test
  void concurrentCallersNeverGetMoreUsesThanTheGrantAllows() throws Exception {
    EngineFixture f = withGrants();
    String id = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    Map<String, Object> grant = grantOf(f.approvals.grant(id, APPROVER, 600, 3));
    ApprovalService.GrantUse use =
        new ApprovalService.GrantUse(
            String.valueOf(grant.get("id")),
            "bob",
            3,
            Instant.parse(String.valueOf(grant.get("expiresAt"))));

    int callers = 24;
    ExecutorService pool = Executors.newFixedThreadPool(callers);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Integer>> taken = new ArrayList<>();
      for (int i = 0; i < callers; i++) {
        taken.add(
            pool.submit(
                () -> {
                  start.await();
                  return f.approvals.useGrant(use);
                }));
      }
      start.countDown();
      List<Integer> uses = new ArrayList<>();
      for (Future<Integer> t : taken) {
        if (t.get() > 0) {
          uses.add(t.get());
        }
      }
      uses.sort(null);
      assertEquals(List.of(1, 2, 3), uses, "exactly the uses the approver allowed, each once");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aGrantIsRefusedWhereTheConfigurationDoesNotAllowOne() throws Exception {
    EngineFixture off = new EngineFixture();
    String id = requestId(off.engine.call(OPERATOR, create("orders", 1)));
    assertEquals(409, status(() -> off.approvals.grant(id, APPROVER, 600, 3)), "grants are off");
    // With grants off the request is still open for a normal decision.
    assertEquals("APPROVED", off.approvals.decide(id, APPROVER, true).get("status"));

    EngineFixture f = withGrants();
    String mutate = requestId(f.engine.call(OPERATOR, create("orders", 1)));
    assertEquals(
        400, status(() -> f.approvals.grant(mutate, APPROVER, 601, 3)), "longer than allowed");
    assertEquals(
        400, status(() -> f.approvals.grant(mutate, APPROVER, 600, 4)), "more uses than allowed");
    assertEquals(403, status(() -> f.approvals.grant(mutate, OPERATOR, 600, 3)), "not an approver");
    CallerIdentity requesterWhoApproves =
        CallerIdentity.of("olga", Set.of("approvers"), "test-idp", "jwt");
    assertEquals(
        403,
        status(() -> f.approvals.grant(mutate, requesterWhoApproves, 600, 3)),
        "separation of duties holds for a grant");

    // DESTRUCTIVE is not a grant class unless the operator names it.
    CallOutcome dry =
        f.engine.call(
            OPERATOR,
            new ToolCall(
                "1",
                "delete_topic",
                Map.of("topic", "staging.tmp"),
                Map.of(ControlTokens.META_DRY_RUN, true),
                "2026-07-28"));
    String destructive = String.valueOf(dry.governance().get("approvalRequestId"));
    assertEquals(409, status(() -> f.approvals.grant(destructive, APPROVER, 600, 3)));

    // A request that needs a quorum cannot be answered by one person with a grant.
    f.approvals.quorum(Map.of(ToolClass.MUTATE, 2), Map.of());
    assertEquals(409, status(() -> f.approvals.grant(mutate, APPROVER, 600, 3)));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ApprovalService.GrantSettings(
                Duration.ofHours(25), 3, EnumSet.of(ToolClass.MUTATE)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ApprovalService.GrantSettings(
                Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.READ)));
  }
}
