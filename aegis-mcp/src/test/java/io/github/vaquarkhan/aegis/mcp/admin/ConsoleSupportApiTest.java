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
package io.github.vaquarkhan.aegis.mcp.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.CallOutcome;
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpResponse;
import io.github.vaquarkhan.aegis.mcp.testing.TestEngines;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * What the admin API tells an approver's screen so that it does not have to guess: who the caller
 * is and what they approve, whether a request can be answered with a grant, and the gateway's time.
 * Every test also checks who is not told.
 */
class ConsoleSupportApiTest {

  private static final CallerIdentity OLGA =
      CallerIdentity.of("olga", Set.of("operators", "pmc:flink"), "asf", "jwt");
  private static final CallerIdentity FIONA =
      CallerIdentity.of("fiona", Set.of("pmc:flink"), "asf", "jwt");
  private static final CallerIdentity KOFI =
      CallerIdentity.of("kofi", Set.of("pmc:kafka"), "asf", "jwt");
  private static final CallerIdentity PAT =
      CallerIdentity.of("pat", Set.of("approvers"), "asf", "jwt");
  private static final CallerIdentity READER =
      CallerIdentity.of("rita", Set.of("analysts"), "asf", "jwt");

  /** Fiona as a portal asserts her: her groups, and never her own sign-in. */
  private static final CallerIdentity FIONA_VIA_PORTAL =
      new CallerIdentity(
          "portal", "fiona", Set.of("pmc:flink"), "asf", "asserted:jwt", List.of("portal"));

  /** An agent holding a token that names Fiona as its subject. */
  private static final CallerIdentity AGENT_FOR_FIONA =
      new CallerIdentity("agent", "fiona", Set.of("pmc:flink"), "asf", "jwt", List.of());

  private static final Instant NOW = Instant.parse("2026-12-12T10:15:30.250Z");

  private static McpHttpRequest get(String path) {
    return new McpHttpRequest("GET", path, Map.of(), null);
  }

  private static McpHttpRequest post(String path, String json) {
    return new McpHttpRequest(
        "POST", path, Map.of(), json == null ? null : json.getBytes(StandardCharsets.UTF_8));
  }

  private static Map<String, Object> body(McpHttpResponse r) {
    return Json.parseObject(r.bodyText());
  }

  private static Map<String, Object> ok(McpHttpResponse r) {
    assertEquals(200, r.status(), r.bodyText());
    return body(r);
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  private static ToolCall call(String tool, String target) {
    return new ToolCall("1", tool, Map.of("target", target), Map.of(), "2026-07-28");
  }

  /** Two projects, each with its own committee, and a gateway-wide approver group. */
  private static TestEngines.Built twoProjects() throws Exception {
    return TestEngines.build(
        List.of(
            new PortalApprovalsApiTest.ProjectSource("flink", "flink_stop_job"),
            new PortalApprovalsApiTest.ProjectSource("kafka", "kafka_delete_topic")),
        Map.of("flink_stop_job", ToolClass.MUTATE, "kafka_delete_topic", ToolClass.MUTATE),
        null,
        Map.of("flink", Set.of("pmc:flink"), "kafka", Set.of("pmc:kafka")));
  }

  private static Map<String, Object> whoAmI(
      String actor, String subject, boolean delegated, boolean all, List<String> sources) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("actor", actor);
    m.put("effectiveSubject", subject);
    m.put("delegated", delegated);
    m.put("approvesAllSources", all);
    m.put("approvesSources", sources);
    return m;
  }

  @Test
  void whoAmIAnswersForTheCallerOnlyAndNamesNoGroupAndNobodyElse() throws Exception {
    TestEngines.Built b = twoProjects();
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of("https://console.example"));
    // A request by somebody else is open, so there is something not to tell.
    requestId(b.engine.call(OLGA, call("flink_stop_job", "job-a1")));

    // Each answer is exactly these five fields.
    assertEquals(
        whoAmI("fiona", "fiona", false, false, List.of("flink")),
        ok(api.handle(get("/whoami"), FIONA)),
        "an approver for one source");
    assertEquals(
        whoAmI("kofi", "kofi", false, false, List.of("kafka")),
        ok(api.handle(get("/whoami"), KOFI)));
    assertEquals(
        whoAmI("pat", "pat", false, true, List.of()),
        ok(api.handle(get("/whoami"), PAT)),
        "a gateway-wide approver");
    assertEquals(
        whoAmI("rita", "rita", false, false, List.of()),
        ok(api.handle(get("/whoami"), READER)),
        "a caller who approves nothing is still answered, with nothing");
    assertEquals(
        whoAmI("olga", "olga", false, false, List.of("flink")),
        ok(api.handle(get("/whoami"), OLGA)),
        "the requester");
    // A delegated identity is told so: its groups let it read, and it can never decide.
    assertEquals(
        whoAmI("portal", "fiona", true, false, List.of("flink")),
        ok(api.handle(get("/whoami"), FIONA_VIA_PORTAL)),
        "asserted by a portal");
    assertEquals(
        whoAmI("agent", "fiona", true, false, List.of("flink")),
        ok(api.handle(get("/whoami"), AGENT_FOR_FIONA)),
        "a client acting for a user");
    McpHttpResponse refused =
        api.handle(
            post("/approvals/" + "apr_" + "0".repeat(32) + "/approve", null), AGENT_FOR_FIONA);
    assertEquals(403, refused.status(), "and the decision route agrees: " + refused.bodyText());

    // No group name, no other person and no source the caller does not approve.
    for (CallerIdentity caller : List.of(FIONA, KOFI, PAT, READER, FIONA_VIA_PORTAL)) {
      String text = api.handle(get("/whoami"), caller).bodyText();
      assertFalse(text.contains("pmc:"), text);
      assertFalse(text.contains("approvers"), text);
      assertFalse(text.contains("olga"), text);
    }
    assertFalse(api.handle(get("/whoami"), FIONA).bodyText().contains("kafka"));
    assertFalse(api.handle(get("/whoami"), READER).bodyText().contains("flink"));

    // The same gate as every admin route: a credential, an allowed origin, GET only.
    assertEquals(401, api.handle(get("/whoami"), null).status());
    McpHttpRequest crossSite =
        new McpHttpRequest(
            "GET", "/whoami", Map.of("Origin", List.of("https://evil.example")), null);
    assertEquals(403, api.handle(crossSite, FIONA).status());
    assertEquals("origin not allowed", body(api.handle(crossSite, FIONA)).get("error"));
    McpHttpRequest console =
        new McpHttpRequest(
            "GET", "/whoami", Map.of("Origin", List.of("https://console.example")), null);
    assertEquals(200, api.handle(console, FIONA).status());
    assertEquals("no-store", api.handle(console, FIONA).headers().get("Cache-Control"));
    assertEquals(404, api.handle(post("/whoami", null), FIONA).status());
    assertEquals(404, api.handle(get("/whoami/fiona"), FIONA).status());
    assertEquals(404, api.handle(get("/whoami/source/kafka"), FIONA).status());
    // Reading it journals nothing.
    int journaled = b.audit.records().size();
    assertTrue(journaled > 0, "the call and the refused decision above are in the journal");
    api.handle(get("/whoami"), FIONA);
    api.handle(get("/whoami"), FIONA_VIA_PORTAL);
    assertEquals(journaled, b.audit.records().size());
  }

  @Test
  void aReadTellsADeciderWhetherARequestCanBeGrantedAndTellsNobodyElse() throws Exception {
    TestEngines.Built b = twoProjects();
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of());
    String id = requestId(b.engine.call(OLGA, call("flink_stop_job", "job-a1")));
    String grantPath = "/approvals/" + id + "/grant";
    String grantBody = "{\"ttlSeconds\": 60, \"maxUses\": 1}";

    // Grants are off: the read says so, in the words of the grant route.
    Map<String, Object> off =
        JsonValues.asObject(ok(api.handle(get("/approvals/" + id), FIONA)).get("grantable"));
    McpHttpResponse refusedOff = api.handle(post(grantPath, grantBody), FIONA);
    assertEquals(409, refusedOff.status(), refusedOff.bodyText());
    assertEquals(Map.of("allowed", false, "reason", body(refusedOff).get("error")), off);
    assertEquals("approval grants are not enabled on this gateway", off.get("reason"));

    // The lists carry the same field for the same reader.
    for (String list : List.of("/approvals", "/approvals/source/flink")) {
      Map<String, Object> listed =
          JsonValues.asObject(
              JsonValues.asList(ok(api.handle(get(list), FIONA)).get("pending")).get(0));
      assertEquals(off, listed.get("grantable"), list);
    }
    assertEquals(
        off,
        JsonValues.asObject(ok(api.handle(get("/approvals/" + id), PAT)).get("grantable")),
        "a gateway-wide approver");

    // Not told: the requester (who is on the committee), a delegated identity, and anyone who
    // cannot read the request.
    assertFalse(ok(api.handle(get("/approvals/" + id), OLGA)).containsKey("grantable"));
    Map<String, Object> ownQueue = ok(api.handle(get("/approvals/source/flink"), OLGA));
    assertFalse(
        JsonValues.asObject(JsonValues.asList(ownQueue.get("pending")).get(0))
            .containsKey("grantable"),
        "the requester's own request in her committee's queue");
    assertFalse(ok(api.handle(get("/approvals/" + id), FIONA_VIA_PORTAL)).containsKey("grantable"));
    assertFalse(ok(api.handle(get("/approvals/" + id), AGENT_FOR_FIONA)).containsKey("grantable"));
    assertEquals(404, api.handle(get("/approvals/" + id), KOFI).status(), "another source");
    assertEquals(404, api.handle(get("/approvals/" + id), READER).status(), "not an approver");
    assertEquals(403, api.handle(get("/approvals"), READER).status());
    assertEquals(403, api.handle(get("/approvals/source/flink"), KOFI).status());

    // Grants on: this call names no typed resource, so it still cannot be granted.
    b.approvals.grants(
        new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE)));
    Map<String, Object> noResource =
        JsonValues.asObject(ok(api.handle(get("/approvals/" + id), FIONA)).get("grantable"));
    McpHttpResponse refusedNoResource = api.handle(post(grantPath, grantBody), FIONA);
    assertEquals(409, refusedNoResource.status(), refusedNoResource.bodyText());
    assertEquals(
        Map.of("allowed", false, "reason", body(refusedNoResource).get("error")), noResource);
    assertEquals(
        "a grant needs a call that names a resource; this one does not", noResource.get("reason"));

    // A quorum in force is the reason that comes first, as on the grant route.
    b.approvals.quorum(Map.of(ToolClass.MUTATE, 2), Map.of());
    Map<String, Object> quorum =
        JsonValues.asObject(ok(api.handle(get("/approvals/" + id), FIONA)).get("grantable"));
    McpHttpResponse refusedQuorum = api.handle(post(grantPath, grantBody), FIONA);
    assertEquals(409, refusedQuorum.status(), refusedQuorum.bodyText());
    assertEquals(Map.of("allowed", false, "reason", body(refusedQuorum).get("error")), quorum);
    assertEquals(
        "a request that needs a quorum cannot be answered with a grant", quorum.get("reason"));

    // The request itself was not changed by any of this, and a decided request has no such field.
    b.approvals.quorum(Map.of(), Map.of());
    Map<String, Object> decided = ok(api.handle(post("/approvals/" + id + "/deny", null), FIONA));
    assertEquals("DENIED", decided.get("status"));
    assertFalse(decided.containsKey("grantable"));
    assertFalse(ok(api.handle(get("/approvals/" + id), FIONA)).containsKey("grantable"));
  }

  @Test
  void readsCarryTheGatewaysTimeAndDecisionsAndErrorsDoNot() throws Exception {
    TestEngines.Built b = twoProjects();
    b.approvals.grants(
        new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE)));
    AdminApi api =
        new AdminApi(
            b.engine,
            null,
            Set.of("approvers"),
            Set.of(),
            null,
            Set.of(),
            Clock.fixed(NOW, ZoneOffset.UTC));
    String id = requestId(b.engine.call(OLGA, call("flink_stop_job", "job-a1")));

    // Every list and the single request: the gateway clock, written as createdAt is.
    for (String read :
        List.of(
            "/approvals",
            "/approvals/source/flink",
            "/approvals/" + id,
            "/approvals/grants",
            "/approvals/grants/source/flink")) {
      Map<String, Object> answer = ok(api.handle(get(read), FIONA));
      assertEquals("2026-12-12T10:15:30.250Z", answer.get("serverTime"), read);
      assertEquals(NOW, Instant.parse(String.valueOf(answer.get("serverTime"))), read);
    }
    Map<String, Object> one = ok(api.handle(get("/approvals/" + id), OLGA));
    assertEquals(NOW.toString(), one.get("serverTime"), "the requester's read too");
    // The same form as the times of the request, so one parser reads all three.
    Instant.parse(String.valueOf(one.get("createdAt")));
    Instant.parse(String.valueOf(one.get("expiresAt")));
    // The requests inside a list do not repeat it.
    Map<String, Object> listed =
        JsonValues.asObject(
            JsonValues.asList(ok(api.handle(get("/approvals"), FIONA)).get("pending")).get(0));
    assertFalse(listed.containsKey("serverTime"));
    assertEquals(id, listed.get("id"));

    // Answers that are not reads are unchanged, and so are refusals.
    assertFalse(body(api.handle(get("/approvals"), READER)).containsKey("serverTime"));
    assertFalse(body(api.handle(get("/approvals/" + id), KOFI)).containsKey("serverTime"));
    assertFalse(ok(api.handle(get("/whoami"), FIONA)).containsKey("serverTime"));
    Map<String, Object> decided =
        ok(api.handle(post("/approvals/" + id + "/approve", null), FIONA));
    assertEquals("APPROVED", decided.get("status"));
    assertFalse(decided.containsKey("serverTime"));
  }
}
