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

import static io.github.vaquarkhan.aegis.engine.EngineFixture.KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService.ApprovalException;
import io.github.vaquarkhan.aegis.engine.audit.InMemoryAuditSink;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.engine.state.InMemoryStateStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Approver groups scoped to one source: a project's committee decides that project's requests and
 * cannot see or decide another project's.
 */
class SourceApproversTest {

  private static final CallerIdentity REQUESTER =
      CallerIdentity.of("carol", Set.of("project:flink", "project:kafka"), "asf", "jwt");
  private static final CallerIdentity FLINK_PMC =
      CallerIdentity.of("fiona", Set.of("pmc:flink"), "asf", "jwt");
  private static final CallerIdentity KAFKA_PMC =
      CallerIdentity.of("kofi", Set.of("pmc:kafka"), "asf", "jwt");
  private static final CallerIdentity PLATFORM =
      CallerIdentity.of("pat", Set.of("platform-approvers"), "asf", "jwt");
  private static final CallerIdentity OUTSIDER =
      CallerIdentity.of("oscar", Set.of("project:flink"), "asf", "jwt");

  private final EngineFixture.MutableClock clock = new EngineFixture.MutableClock();
  private final InMemoryStateStore state = new InMemoryStateStore(clock, 20_000);
  private final InMemoryAuditSink audit = new InMemoryAuditSink();

  private ApprovalService service(Set<String> global, Map<String, Set<String>> bySource) {
    return new ApprovalService(
        KEY,
        state,
        global,
        bySource,
        Duration.ofMinutes(30),
        Duration.ofMinutes(10),
        clock,
        audit,
        "test-gw");
  }

  private ApprovalService asfService() {
    return service(
        Set.of("platform-approvers"),
        Map.of("flink", Set.of("pmc:flink"), "kafka", Set.of("pmc:kafka")));
  }

  private static Action action(String source, String tool, String resource) {
    return new Action(
        tool, ToolClass.DESTRUCTIVE, source, List.of(resource), "sha256:" + tool + resource);
  }

  private String open(ApprovalService approvals, Action a) {
    return (String)
        approvals.request(REQUESTER, a, a.binding("test-gw", "sha256:def"), Map.of()).get("id");
  }

  @Test
  void aCommitteeSeesAndDecidesOnlyItsOwnSource() {
    ApprovalService approvals = asfService();
    Action stop = action("flink", "flink_cancel_job", "flink:job:a1");
    Action drop = action("kafka", "kafka_delete_topic", "kafka:topic:orders");
    String flinkId = open(approvals, stop);
    clock.advance(Duration.ofSeconds(1));
    String kafkaId = open(approvals, drop);

    assertEquals(List.of(flinkId), ids(approvals.pending(FLINK_PMC)));
    assertEquals(List.of(kafkaId), ids(approvals.pending(KAFKA_PMC)));
    assertEquals(List.of(flinkId, kafkaId), ids(approvals.pending(PLATFORM)), "oldest first");
    assertEquals(List.of(flinkId), ids(approvals.pending(PLATFORM, "flink").requests()));
    assertEquals(List.of(), ids(approvals.pending(PLATFORM, "no-such-source").requests()));

    // The listing shows the exact action and who asked, and never a token.
    Map<String, Object> shown = approvals.pending(FLINK_PMC, "flink").requests().get(0);
    assertEquals("flink_cancel_job", shown.get("tool"));
    assertEquals("flink", shown.get("source"));
    assertEquals(List.of("flink:job:a1"), shown.get("resources"));
    assertEquals("carol", shown.get("actor"));
    assertEquals("DESTRUCTIVE", shown.get("toolClass"));
    assertFalse(shown.containsKey("token"));
    assertFalse(shown.containsKey("caller"));

    // Another project's queue is refused, not answered with an empty list.
    assertEquals(
        403,
        assertThrows(ApprovalException.class, () -> approvals.pending(FLINK_PMC, "kafka"))
            .status());
    assertEquals(
        403, assertThrows(ApprovalException.class, () -> approvals.pending(OUTSIDER)).status());

    // Another project's request looks exactly like an unknown id, to read and to decide.
    assertEquals(
        404,
        assertThrows(ApprovalException.class, () -> approvals.get(kafkaId, FLINK_PMC)).status());
    assertEquals(
        404,
        assertThrows(ApprovalException.class, () -> approvals.decide(kafkaId, FLINK_PMC, true))
            .status());
    assertEquals(
        404,
        assertThrows(
                ApprovalException.class,
                () -> approvals.decide("apr_" + "0".repeat(32), FLINK_PMC, true))
            .status());
    // The refused attempt is journaled with the real reason; an unknown id journals nothing.
    assertEquals(1, audit.records().size());
    Map<String, Object> refusal = audit.records().get(0);
    assertEquals("APPROVAL_REFUSED", refusal.get("event"));
    assertEquals("caller is not an approver for this source", refusal.get("reason"));
    assertEquals("fiona", refusal.get("approver"));
    assertEquals(kafkaId, refusal.get("approvalRequestId"));

    // The right committee decides; the requester then holds a single-use token.
    assertEquals("APPROVED", approvals.decide(flinkId, FLINK_PMC, true).get("status"));
    assertEquals("DENIED", approvals.decide(kafkaId, KAFKA_PMC, false).get("status"));
    assertEquals(List.of(), ids(approvals.pending(PLATFORM)));
    String token = (String) approvals.get(flinkId, REQUESTER).get("token");
    String binding = stop.binding("test-gw", "sha256:def");
    ApprovalService.Check check = approvals.verify(REQUESTER, stop, binding, token);
    assertTrue(check.ok(), check.reason());
    assertEquals("fiona", check.approver());
    assertTrue(approvals.consume(check, REQUESTER, binding));
    assertFalse(approvals.verify(REQUESTER, stop, binding, token).ok(), "single use");
    assertNull(approvals.get(kafkaId, REQUESTER).get("token"), "a declined request has no token");
  }

  @Test
  void separationOfDutiesHoldsForASourceApprover() {
    ApprovalService approvals =
        service(Set.of(), Map.of("flink", Set.of("pmc:flink", "project:flink")));
    Action stop = action("flink", "flink_cancel_job", "flink:job:a1");
    String id = open(approvals, stop);
    // The requester is in an approver group for this source and still cannot approve their own.
    ApprovalException own =
        assertThrows(ApprovalException.class, () -> approvals.decide(id, REQUESTER, true));
    assertEquals(403, own.status());
    assertTrue(own.getMessage().contains("separation of duties"), own.getMessage());
    // A delegated identity (an agent or a proxy acting for the committee member) cannot either.
    CallerIdentity viaProxy =
        new CallerIdentity(
            "portal", "fiona", Set.of("pmc:flink"), "asf", "asserted:jwt", List.of("portal"));
    ApprovalException delegated =
        assertThrows(ApprovalException.class, () -> approvals.decide(id, viaProxy, true));
    assertEquals(403, delegated.status());
    assertTrue(delegated.getMessage().contains("non-delegated"), delegated.getMessage());
    // The journal names the client and who it claimed to act for.
    Map<String, Object> attempt = audit.records().get(audit.records().size() - 1);
    assertEquals("APPROVAL_REFUSED", attempt.get("event"));
    assertEquals("portal", attempt.get("approver"));
    assertEquals("fiona", attempt.get("approverSubject"));
    assertEquals("asserted:jwt", attempt.get("approverAuthMethod"));
    assertEquals("APPROVED", approvals.decide(id, FLINK_PMC, true).get("status"));
    Map<String, Object> decision = audit.records().get(audit.records().size() - 1);
    assertEquals("APPROVAL_DECISION", decision.get("event"));
    assertFalse(decision.containsKey("approverSubject"), "a direct approver has no second name");
    assertEquals(
        409,
        assertThrows(ApprovalException.class, () -> approvals.decide(id, FLINK_PMC, false))
            .status());
  }

  @Test
  void aSourceNobodyCanApproveForIsNotConfigured() {
    ApprovalService scopedOnly = service(Set.of(), Map.of("flink", Set.of("pmc:flink")));
    assertTrue(scopedOnly.configured());
    assertTrue(scopedOnly.configuredFor("flink"));
    assertFalse(scopedOnly.configuredFor("kafka"), "nobody could ever decide a kafka request");
    assertFalse(scopedOnly.configuredFor(null));

    ApprovalService global = service(Set.of("platform-approvers"), Map.of());
    assertTrue(global.configuredFor("kafka"));
    assertTrue(global.configuredFor(null));

    ApprovalService none = service(Set.of(), Map.of());
    assertFalse(none.configured());
    assertFalse(none.configuredFor("flink"));

    ApprovalService noKey =
        new ApprovalService(
            null,
            state,
            Set.of("platform-approvers"),
            Map.of("flink", Set.of("pmc:flink")),
            Duration.ofMinutes(30),
            Duration.ofMinutes(10),
            clock,
            audit,
            "test-gw");
    assertFalse(noKey.configuredFor("flink"));

    assertThrows(
        IllegalArgumentException.class, () -> service(Set.of(), Map.of("flink", Set.of())));
    assertThrows(
        IllegalArgumentException.class, () -> service(Set.of(), Map.of(" ", Set.of("pmc:x"))));
  }

  @Test
  void aLongQueueIsCappedAndReportedAsTruncated() {
    ApprovalService approvals = asfService();
    // One caller may open 100 requests an hour, so the queue is filled by several requesters.
    List<String> opened = new ArrayList<>();
    for (int i = 0; i < ApprovalService.MAX_LISTED + 5; i++) {
      CallerIdentity requester =
          CallerIdentity.of("dev" + (i / 50), Set.of("project:flink"), "asf", "jwt");
      Action a = action("flink", "flink_cancel_job", "flink:job:j" + i);
      opened.add(
          (String) approvals.request(requester, a, a.binding("test-gw", "d"), Map.of()).get("id"));
      clock.advance(Duration.ofSeconds(1));
    }
    ApprovalService.Pending page = approvals.pending(FLINK_PMC, "flink");
    assertEquals(ApprovalService.MAX_LISTED, page.requests().size());
    assertTrue(page.truncated());
    assertEquals(
        opened.subList(0, ApprovalService.MAX_LISTED),
        ids(page.requests()),
        "the oldest requests are listed first");

    // Decided requests stay in the store until they expire; they must not hide pending ones.
    for (String id : opened.subList(0, 10)) {
      approvals.decide(id, FLINK_PMC, false);
    }
    ApprovalService.Pending after = approvals.pending(FLINK_PMC, "flink");
    assertEquals(opened.size() - 10, after.requests().size());
    assertFalse(after.truncated());
    assertEquals(opened.get(10), after.requests().get(0).get("id"));
  }

  private static List<Object> ids(List<Map<String, Object>> requests) {
    List<Object> out = new ArrayList<>();
    for (Map<String, Object> r : requests) {
      out.add(r.get("id"));
    }
    return out;
  }
}
