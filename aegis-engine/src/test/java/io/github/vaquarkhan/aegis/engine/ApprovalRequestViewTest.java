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

import static io.github.vaquarkhan.aegis.engine.EngineFixture.OPERATOR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.catalog.DryRunSpec;
import io.github.vaquarkhan.aegis.engine.catalog.GovernedTool;
import io.github.vaquarkhan.aegis.engine.catalog.ResourceRule;
import io.github.vaquarkhan.aegis.engine.catalog.ToolBinder;
import io.github.vaquarkhan.aegis.engine.control.RateLimiter;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonPointer;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.engine.model.ToolResult;
import io.github.vaquarkhan.aegis.engine.spi.ExecutionContext;
import io.github.vaquarkhan.aegis.engine.spi.ToolExecutor;
import io.github.vaquarkhan.aegis.engine.state.InMemoryStateStore;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * What a reader of an approval request is told beyond the request itself: whether it can be
 * answered with a grant and within which limits, which of its resources a lookup added, and which
 * sources the reader approves. Each test also pins who is not told.
 */
class ApprovalRequestViewTest {

  private static final CallerIdentity FIONA =
      CallerIdentity.of("fiona", Set.of("pmc:flink"), "test-idp", "jwt");
  private static final CallerIdentity KOFI =
      CallerIdentity.of("kofi", Set.of("pmc:kafka"), "test-idp", "jwt");
  private static final CallerIdentity PAT =
      CallerIdentity.of("pat", Set.of("approvers"), "test-idp", "jwt");
  private static final CallerIdentity READER =
      CallerIdentity.of("rita", Set.of("analysts"), "test-idp", "jwt");

  /** The requester, who also sits on the Flink committee. */
  private static final CallerIdentity OLGA =
      CallerIdentity.of("olga", Set.of("operators", "pmc:flink"), "test-idp", "jwt");

  /** Fiona as a portal asserts her: her groups, and never her own sign-in. */
  private static final CallerIdentity FIONA_VIA_PORTAL =
      new CallerIdentity(
          "portal", "fiona", Set.of("pmc:flink"), "test-idp", "asserted:jwt", List.of("portal"));

  private static final ApprovalService.GrantSettings MUTATE_GRANTS =
      new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE));

  private final EngineFixture.MutableClock clock = new EngineFixture.MutableClock();
  private final InMemoryStateStore store = new InMemoryStateStore(clock, 10_000);

  /** Approvals with one committee per source and a gateway-wide approver group. */
  private ApprovalService service() {
    return new ApprovalService(
        EngineFixture.KEY,
        store,
        Set.of("approvers"),
        Map.of("flink", Set.of("pmc:flink"), "kafka", Set.of("pmc:kafka")),
        Duration.ofMinutes(30),
        Duration.ofMinutes(10),
        clock,
        null,
        "test-gw");
  }

  /** Opens Olga's request for one call and returns its id. */
  private static String open(
      ApprovalService s, String source, ToolClass cls, List<String> resources, String grantScope) {
    Action action = new Action("stop_job", cls, source, resources, "sha256:args");
    Map<String, Object> opened =
        s.request(
            OLGA,
            action,
            "binding:" + source + ":" + cls + ":" + resources,
            Map.of("arguments", Map.of()),
            new ApprovalService.RequestContext(null, null, grantScope));
    return String.valueOf(opened.get("id"));
  }

  private static Map<String, Object> grantable(Map<String, Object> request) {
    @SuppressWarnings("unchecked")
    Map<String, Object> g = (Map<String, Object>) request.get("grantable");
    return g;
  }

  private static String refusal(Runnable r) {
    return assertThrows(ApprovalService.ApprovalException.class, r::run).getMessage();
  }

  @Test
  void aReaderWhoCouldDecideSeesTheGrantLimitsAndNobodyElseDoes() {
    ApprovalService s = service().grants(MUTATE_GRANTS);
    String id = open(s, "flink", ToolClass.MUTATE, List.of("flink:job:a1"), "scope-a1");

    // An approver for the source: the limits the grant route will hold her to.
    Map<String, Object> shown = s.get(id, FIONA);
    assertEquals(
        Map.of("allowed", true, "maxTtlSeconds", 600L, "maxUses", 3L), grantable(shown), "limits");
    assertEquals(grantable(shown), grantable(s.get(id, PAT)), "a gateway-wide approver too");
    assertEquals(grantable(shown), grantable(s.pending(FIONA, "flink").requests().get(0)));
    assertEquals(grantable(shown), grantable(s.pending(PAT, null).requests().get(0)));
    assertFalse(shown.containsKey("grantScope"), "the scope digest stays inside the gateway");

    // The requester reads her own request, and is on the committee: she cannot decide it, so
    // she is told nothing about grants. Neither is the same person through a portal.
    assertFalse(s.get(id, OLGA).containsKey("grantable"), "the requester");
    assertFalse(
        s.pending(OLGA, "flink").requests().get(0).containsKey("grantable"),
        "the requester, in the queue of her own committee");
    assertFalse(s.get(id, FIONA_VIA_PORTAL).containsKey("grantable"), "a delegated identity");
    assertFalse(
        s.pending(FIONA_VIA_PORTAL, null).requests().get(0).containsKey("grantable"),
        "a delegated identity, in the queue");
    // The approver of another source cannot read the request at all, and a non-approver neither.
    assertEquals(
        404, assertThrows(ApprovalService.ApprovalException.class, () -> s.get(id, KOFI)).status());
    assertEquals(
        404,
        assertThrows(ApprovalService.ApprovalException.class, () -> s.get(id, READER)).status());
    assertTrue(s.pending(KOFI, null).requests().isEmpty());

    // What the engine gets back when it opens or reuses a request names no reader.
    Action again =
        new Action("stop_job", ToolClass.MUTATE, "flink", List.of("flink:job:a1"), "sha256:args");
    assertFalse(
        s.request(OLGA, again, "binding:flink:MUTATE:[flink:job:a1]", Map.of())
            .containsKey("grantable"));

    // The limits are those of the grant route: one past either is refused there.
    assertEquals("ttlSeconds must be between 1 and 600", refusal(() -> s.grant(id, FIONA, 601, 3)));
    assertEquals("maxUses must be between 1 and 3", refusal(() -> s.grant(id, FIONA, 600, 4)));
    // Once decided, the request is no longer one to grant.
    Map<String, Object> granted = s.grant(id, FIONA, 600, 3);
    assertFalse(granted.containsKey("grantable"));
    assertFalse(s.get(id, FIONA).containsKey("grantable"), "a decided request");
  }

  @Test
  void aRequestThatCannotBeGrantedGivesTheReasonTheGrantRouteGives() {
    // Grants are off.
    ApprovalService off = service();
    String plain = open(off, "flink", ToolClass.MUTATE, List.of("flink:job:a1"), "scope-a1");
    Map<String, Object> notEnabled = grantable(off.get(plain, FIONA));
    assertEquals(false, notEnabled.get("allowed"));
    assertEquals(refusal(() -> off.grant(plain, FIONA, 60, 1)), notEnabled.get("reason"));
    assertEquals("approval grants are not enabled on this gateway", notEnabled.get("reason"));
    assertFalse(notEnabled.containsKey("maxTtlSeconds"), "no limits without a grant to give");
    assertFalse(notEnabled.containsKey("maxUses"));

    // The class is not one the operator allows grants for.
    ApprovalService s = service().grants(MUTATE_GRANTS);
    String destructive =
        open(s, "flink", ToolClass.DESTRUCTIVE, List.of("flink:job:a1"), "scope-d");
    Map<String, Object> wrongClass = grantable(s.get(destructive, FIONA));
    assertEquals(false, wrongClass.get("allowed"));
    assertEquals(refusal(() -> s.grant(destructive, FIONA, 60, 1)), wrongClass.get("reason"));
    assertEquals("grants are not allowed for DESTRUCTIVE calls", wrongClass.get("reason"));

    // The call names no resource, so a grant would cover every use of the tool.
    String unscoped = open(s, "flink", ToolClass.MUTATE, List.of(), null);
    Map<String, Object> noResource = grantable(s.get(unscoped, FIONA));
    assertEquals(false, noResource.get("allowed"));
    assertEquals(refusal(() -> s.grant(unscoped, FIONA, 60, 1)), noResource.get("reason"));
    assertEquals(
        "a grant needs a call that names a resource; this one does not", noResource.get("reason"));

    // A quorum applies to the request: for the class, or for the class on this source only.
    String mutate = open(s, "flink", ToolClass.MUTATE, List.of("flink:job:b2"), "scope-b2");
    String kafka = open(s, "kafka", ToolClass.MUTATE, List.of("kafka:topic:orders"), "scope-k");
    assertEquals(true, grantable(s.get(mutate, FIONA)).get("allowed"));
    s.quorum(Map.of(), Map.of("flink", Map.of(ToolClass.MUTATE, 2)));
    Map<String, Object> quorum = grantable(s.get(mutate, FIONA));
    assertEquals(false, quorum.get("allowed"));
    assertEquals(refusal(() -> s.grant(mutate, FIONA, 60, 1)), quorum.get("reason"));
    assertEquals(
        "a request that needs a quorum cannot be answered with a grant", quorum.get("reason"));
    assertEquals(
        true,
        grantable(s.get(kafka, KOFI)).get("allowed"),
        "the quorum of one source does not reach another");
    // The quorum request stays readable as before, with its count.
    assertEquals(2L, s.get(mutate, FIONA).get("approvalsNeeded"));

    // A stored request whose class this gateway cannot read is not one to grant either.
    String odd = open(s, "kafka", ToolClass.MUTATE, List.of("kafka:topic:y"), "scope-y");
    Map<String, Object> stored =
        new LinkedHashMap<>(Json.parseObject(store.get("approval-req:" + odd).orElseThrow()));
    stored.put("toolClass", "SOMETHING_ELSE");
    store.put(
        "approval-req:" + odd,
        Json.write(stored),
        Instant.parse(String.valueOf(stored.get("expiresAt"))));
    Map<String, Object> unreadable = grantable(s.get(odd, KOFI));
    assertEquals(false, unreadable.get("allowed"));
    assertEquals(refusal(() -> s.grant(odd, KOFI, 60, 1)), unreadable.get("reason"));
    assertEquals("this request cannot be answered with a grant", unreadable.get("reason"));

    // The answer follows the configuration in force when the request is read.
    s.grants(
        new ApprovalService.GrantSettings(
            Duration.ofMinutes(5), 2, EnumSet.of(ToolClass.DESTRUCTIVE)));
    assertEquals(
        "grants are not allowed for MUTATE calls", grantable(s.get(kafka, KOFI)).get("reason"));
    assertEquals(
        Map.of("allowed", true, "maxTtlSeconds", 300L, "maxUses", 2L),
        grantable(s.get(destructive, FIONA)));
  }

  @Test
  void aCallerLearnsTheSourcesTheirOwnGroupsApproveAndNothingElse() {
    ApprovalService s = service();

    assertFalse(s.approvesEverySource(FIONA));
    assertEquals(List.of("flink"), s.sourcesApprovedBy(FIONA));
    assertEquals(List.of("kafka"), s.sourcesApprovedBy(KOFI));
    // A gateway-wide approver is in no source's own group: the flag says it all.
    assertTrue(s.approvesEverySource(PAT));
    assertEquals(List.of(), s.sourcesApprovedBy(PAT));
    assertFalse(s.approvesEverySource(READER));
    assertEquals(List.of(), s.sourcesApprovedBy(READER), "a non-approver learns of no source");
    // In name order, whatever order the configuration gave.
    CallerIdentity both =
        CallerIdentity.of("bo", Set.of("pmc:kafka", "pmc:flink"), "test-idp", "jwt");
    assertEquals(List.of("flink", "kafka"), s.sourcesApprovedBy(both));
    // Group membership only, as the list routes use it: delegation is reported separately.
    assertEquals(List.of("flink"), s.sourcesApprovedBy(FIONA_VIA_PORTAL));
  }

  @Test
  void resourcesThatALookupAddedAreNamedOnTheRequest() {
    ApprovalService s = service();
    Action action =
        new Action(
            "stop_job",
            ToolClass.MUTATE,
            "flink",
            List.of("flink:job:a1", "flink:job-name:orders"),
            "sha256:args");
    Map<String, Object> opened =
        s.request(
            OLGA,
            action,
            "binding-lookup",
            Map.of(),
            // The engine passes what its lookups resolved; a value that is not a resource of the
            // call is not kept, so the field can never show more than resources already does.
            new ApprovalService.RequestContext(
                null, null, "scope", List.of("flink:job-name:orders", "flink:job-name:other")));
    String id = String.valueOf(opened.get("id"));

    assertEquals(List.of("flink:job-name:orders"), opened.get("resolvedResources"));
    for (CallerIdentity reader : List.of(FIONA, PAT, OLGA)) {
      Map<String, Object> shown = s.get(id, reader);
      assertEquals(List.of("flink:job:a1", "flink:job-name:orders"), shown.get("resources"));
      assertEquals(List.of("flink:job-name:orders"), shown.get("resolvedResources"));
    }
    assertEquals(
        List.of("flink:job-name:orders"),
        s.pending(FIONA, "flink").requests().get(0).get("resolvedResources"));
    // Who could not read the request before cannot read the field now.
    assertEquals(
        404, assertThrows(ApprovalService.ApprovalException.class, () -> s.get(id, KOFI)).status());
    // The decision answer is the same request.
    assertEquals(
        List.of("flink:job-name:orders"), s.decide(id, FIONA, true).get("resolvedResources"));

    // A call without a lookup has no such field, with either constructor of the context.
    String plain = open(s, "flink", ToolClass.MUTATE, List.of("flink:job:b2"), "scope-b2");
    assertFalse(s.get(plain, FIONA).containsKey("resolvedResources"));
    assertEquals(List.of(), ApprovalService.RequestContext.NONE.resolvedResources());
    assertEquals(
        List.of(), new ApprovalService.RequestContext(null, null, null, null).resolvedResources());
  }

  /** The backend of a lookup tool: answers with the owner of the topic. */
  private static final class OwnerLookup implements ToolExecutor {
    @Override
    public List<URI> egressTargets(Map<String, Object> args) {
      return List.of(URI.create("https://engine.example.com/describe"));
    }

    @Override
    public ToolResult execute(ExecutionContext ctx) {
      return ToolResult.text("{\"owner\":\"team-orders\"}", false);
    }
  }

  /** {@code create_topic} with a lookup whose result the fixture's scopes and policy cover. */
  private static ToolBinder withLookup() {
    return (sourceId, st) -> {
      if (!"create_topic".equals(st.descriptor().name())) {
        return EngineFixture.bind(sourceId, st);
      }
      ResourceRule rule =
          new ResourceRule(
              "kafka:topic",
              List.of(JsonPointer.parse("/topic")),
              ".",
              true,
              new ResourceRule.Lookup(
                  "kafka:topic",
                  "describe_topic",
                  JsonPointer.parse("/owner"),
                  null,
                  new OwnerLookup()));
      return Optional.of(
          new GovernedTool(
              "create_topic",
              sourceId,
              st.descriptor(),
              ToolClass.MUTATE,
              List.of(rule),
              DryRunSpec.GATEWAY,
              Set.of(),
              Set.of(),
              st.executor(),
              5_000));
    };
  }

  @Test
  void theEngineHandsItsLookedUpResourcesToTheRequestItOpens() throws Exception {
    EngineFixture f =
        new EngineFixture(List.of(), RateLimiter.DISABLED, 3, withLookup(), store -> store);
    f.approvals.grants(MUTATE_GRANTS);

    CallOutcome held =
        f.engine.call(
            OPERATOR,
            new ToolCall("1", "create_topic", Map.of("topic", "orders"), Map.of(), "2026-07-28"));
    assertEquals(DenyCodes.APPROVAL_REQUIRED, held.decision().code(), held.decision().toString());
    String id = String.valueOf(held.decision().data().get("approvalRequestId"));

    Map<String, Object> shown = f.approvals.get(id, EngineFixture.APPROVER);
    assertEquals(List.of("kafka:topic:orders", "kafka:topic:team-orders"), shown.get("resources"));
    assertEquals(
        List.of("kafka:topic:team-orders"),
        shown.get("resolvedResources"),
        "the one the lookup read, as the journal names it");
    assertEquals(
        shown.get("resolvedResources"),
        f.audit.records().stream()
            .filter(r -> "DECISION".equals(r.get("event")))
            .findFirst()
            .orElseThrow()
            .get("resolvedResources"));
    // A request opened by the engine for a call with a resource can be granted.
    assertEquals(Map.of("allowed", true, "maxTtlSeconds", 600L, "maxUses", 3L), grantable(shown));
    // The requester reads the same resources and is not offered a grant.
    Map<String, Object> own = f.approvals.get(id, OPERATOR);
    assertEquals(shown.get("resolvedResources"), own.get("resolvedResources"));
    assertFalse(own.containsKey("grantable"));
  }
}
