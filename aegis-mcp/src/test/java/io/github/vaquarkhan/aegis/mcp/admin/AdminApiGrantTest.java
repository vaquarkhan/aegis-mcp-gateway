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

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpResponse;
import io.github.vaquarkhan.aegis.mcp.testing.TestEngines;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The grant routes of the approvals API: answer a request with a time-boxed grant, list the grants
 * in force and revoke one, with the same approver rules as a decision.
 */
class AdminApiGrantTest {

  private static final CallerIdentity OLGA = TestEngines.OLGA;
  private static final CallerIdentity BOB = TestEngines.BOB;
  private static final CallerIdentity READER =
      CallerIdentity.of("rita", Set.of("analysts"), "asf", "jwt");
  private static final CallerIdentity DELEGATED =
      new CallerIdentity(
          "agent",
          "bob",
          Set.of("approvers"),
          "https://idp.test",
          "jwt:RS256",
          List.of("agent"),
          Set.of());

  private static final String GRANT_BODY = "{\"ttlSeconds\": 600, \"maxUses\": 3}";

  private static McpHttpRequest get(String path) {
    return new McpHttpRequest("GET", path, Map.of(), null);
  }

  private static McpHttpRequest post(String path, String body) {
    return new McpHttpRequest(
        "POST", path, Map.of(), body == null ? null : body.getBytes(StandardCharsets.UTF_8));
  }

  private static Map<String, Object> body(McpHttpResponse r) {
    return Json.parseObject(r.bodyText());
  }

  private static TestEngines.Built build() throws Exception {
    return TestEngines.build(
        List.of(new PortalApprovalsApiTest.ProjectSource("flink", "flink_stop_job")),
        Map.of("flink_stop_job", ToolClass.MUTATE));
  }

  /** Opens a request for a call that names one resource, as the engine does. */
  private static String open(TestEngines.Built b, String resource) {
    Action action =
        new Action(
            "flink_stop_job",
            ToolClass.MUTATE,
            "flink",
            List.of(resource),
            "sha256:" + "a".repeat(64));
    Map<String, Object> request =
        b.approvals.request(
            OLGA,
            action,
            "sha256:" + "b".repeat(64),
            Map.of(),
            new ApprovalService.RequestContext(null, null, "scope-" + resource));
    return String.valueOf(request.get("id"));
  }

  private static List<Object> grants(McpHttpResponse r) {
    assertEquals(200, r.status(), r.bodyText());
    return JsonValues.asList(body(r).get("grants"));
  }

  @Test
  void grantsAreRefusedWhileTheyAreNotEnabled() throws Exception {
    TestEngines.Built b = build();
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of());
    String id = open(b, "flink:job:a1");
    McpHttpResponse r = api.handle(post("/approvals/" + id + "/grant", GRANT_BODY), BOB);
    assertEquals(409, r.status(), r.bodyText());
    assertEquals("approval grants are not enabled on this gateway", body(r).get("error"));
    assertTrue(grants(api.handle(get("/approvals/grants"), BOB)).isEmpty());
  }

  @Test
  void anApproverGrantsListsAndRevokes() throws Exception {
    TestEngines.Built b = build();
    b.approvals.grants(
        new ApprovalService.GrantSettings(Duration.ofMinutes(10), 3, EnumSet.of(ToolClass.MUTATE)));
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of());
    String id = open(b, "flink:job:a1");
    String path = "/approvals/" + id + "/grant";

    // A body that is missing, not JSON, too large, or short of a field is a 400, and nothing is
    // decided by it.
    assertEquals(400, api.handle(post(path, null), BOB).status());
    assertEquals(400, api.handle(post(path, "not json"), BOB).status());
    assertEquals(400, api.handle(post(path, "{\"ttlSeconds\": 60}"), BOB).status());
    assertEquals(400, api.handle(post(path, "{\"maxUses\": 1}"), BOB).status());
    assertEquals(
        400,
        api.handle(
                post(
                    path,
                    "{\"ttlSeconds\": 60, \"maxUses\": 1, \"x\": \"" + "y".repeat(1100) + "\"}"),
                BOB)
            .status());
    // Outside the limits.
    assertEquals(
        400, api.handle(post(path, "{\"ttlSeconds\": 601, \"maxUses\": 1}"), BOB).status());
    assertEquals(400, api.handle(post(path, "{\"ttlSeconds\": 60, \"maxUses\": 4}"), BOB).status());
    // Not an approver, delegated, or the requester: refused as a decision is.
    assertEquals(403, api.handle(post(path, GRANT_BODY), READER).status());
    assertEquals(403, api.handle(post(path, GRANT_BODY), DELEGATED).status());
    assertEquals(403, api.handle(post(path, GRANT_BODY), OLGA).status());
    assertEquals(401, api.handle(post(path, GRANT_BODY), null).status());

    McpHttpResponse granted = api.handle(post(path, GRANT_BODY), BOB);
    assertEquals(200, granted.status(), granted.bodyText());
    Map<String, Object> request = body(granted);
    assertEquals("GRANTED", request.get("status"));
    assertFalse(request.containsKey("token"));
    assertFalse(request.containsKey("grantScope"));
    Map<String, Object> summary = JsonValues.asObject(request.get("grant"));
    String grantId = String.valueOf(summary.get("id"));
    assertEquals(3L, summary.get("maxUses"));
    assertEquals(409, api.handle(post(path, GRANT_BODY), BOB).status(), "decided once");

    // The grant is listed for approvers, for its source and for no other.
    List<Object> listed = grants(api.handle(get("/approvals/grants"), BOB));
    assertEquals(1, listed.size());
    Map<String, Object> g = JsonValues.asObject(listed.get(0));
    assertEquals(grantId, g.get("id"));
    assertEquals("flink_stop_job", g.get("tool"));
    assertEquals(List.of("flink:job:a1"), g.get("resources"));
    assertEquals(0L, g.get("uses"));
    assertFalse(g.containsKey("caller"));
    assertFalse(g.containsKey("scope"));
    assertEquals(1, grants(api.handle(get("/approvals/grants/source/flink"), BOB)).size());
    assertTrue(grants(api.handle(get("/approvals/grants/source/kafka"), BOB)).isEmpty());
    assertEquals(403, api.handle(get("/approvals/grants"), READER).status());
    assertEquals(403, api.handle(get("/approvals/grants/source/flink"), READER).status());
    assertEquals(404, api.handle(get("/approvals/grants/source/flink/extra"), BOB).status());
    assertEquals(404, api.handle(get("/approvals/grants/" + grantId + "/revoke"), BOB).status());

    // Revoking needs an approver who is not delegated, and works once.
    String revoke = "/approvals/grants/" + grantId + "/revoke";
    assertEquals(403, api.handle(post(revoke, null), READER).status());
    assertEquals(403, api.handle(post(revoke, null), DELEGATED).status());
    assertEquals(404, api.handle(post("/approvals/grants/grt_unknown/revoke", null), BOB).status());
    McpHttpResponse revoked = api.handle(post(revoke, null), BOB);
    assertEquals(200, revoked.status(), revoked.bodyText());
    assertEquals("REVOKED", body(revoked).get("status"));
    assertEquals("bob", body(revoked).get("revokedBy"));
    assertEquals(404, api.handle(post(revoke, null), BOB).status());
    assertTrue(grants(api.handle(get("/approvals/grants"), BOB)).isEmpty());
    assertTrue(
        b.audit.records().stream().anyMatch(r -> "GRANT_REVOKED".equals(r.get("event"))),
        "the revocation is journaled");
  }
}
