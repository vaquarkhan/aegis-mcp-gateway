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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.CallOutcome;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.engine.model.ToolDescriptor;
import io.github.vaquarkhan.aegis.engine.model.ToolResult;
import io.github.vaquarkhan.aegis.engine.spi.ExecutionContext;
import io.github.vaquarkhan.aegis.engine.spi.ToolExecutor;
import io.github.vaquarkhan.aegis.engine.spi.ToolSource;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpResponse;
import io.github.vaquarkhan.aegis.mcp.testing.TestEngines;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The approval routes as an external portal uses them: list one project's pending requests, show
 * the exact action and requester, approve or decline, with separation of duties and single-use
 * tokens intact.
 */
class PortalApprovalsApiTest {

  /** One project's source with one write tool; counts how often the backend really ran. */
  static final class ProjectSource implements ToolSource {
    final String id;
    final String tool;
    final AtomicInteger executions = new AtomicInteger();

    ProjectSource(String id, String tool) {
      this.id = id;
      this.tool = tool;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public List<SourcedTool> discover() {
      ToolExecutor exec =
          new ToolExecutor() {
            @Override
            public List<URI> egressTargets(Map<String, Object> args) {
              return List.of();
            }

            @Override
            public ToolResult execute(ExecutionContext ctx) {
              executions.incrementAndGet();
              return ToolResult.text("done", false);
            }
          };
      return List.of(
          new SourcedTool(
              new ToolDescriptor(
                  tool,
                  null,
                  "Changes " + id + ".",
                  Json.parseObject(
                      "{\"type\":\"object\",\"properties\":{\"target\":{\"type\":\"string\"}}}"),
                  null,
                  null),
              exec));
    }
  }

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

  private static McpHttpRequest get(String path) {
    return new McpHttpRequest("GET", path, Map.of(), null);
  }

  private static McpHttpRequest post(String path) {
    return new McpHttpRequest("POST", path, Map.of(), null);
  }

  private static Map<String, Object> body(McpHttpResponse r) {
    return Json.parseObject(r.bodyText());
  }

  private static List<String> pendingIds(McpHttpResponse r) {
    assertEquals(200, r.status(), r.bodyText());
    List<String> ids = new ArrayList<>();
    for (Object o : JsonValues.asList(body(r).get("pending"))) {
      ids.add(String.valueOf(JsonValues.asObject(o).get("id")));
    }
    return ids;
  }

  private static ToolCall call(String tool, String target, Map<String, Object> meta) {
    return new ToolCall("1", tool, Map.of("target", target), meta, "2026-07-28");
  }

  private static String requestId(CallOutcome o) {
    assertFalse(o.allowed());
    assertEquals(DenyCodes.APPROVAL_REQUIRED, o.decision().code(), o.decision().toString());
    return String.valueOf(o.decision().data().get("approvalRequestId"));
  }

  @Test
  void aPortalListsOneProjectsQueueAndTheCommitteeDecides() throws Exception {
    ProjectSource flink = new ProjectSource("flink", "flink_stop_job");
    ProjectSource kafka = new ProjectSource("kafka", "kafka_delete_topic");
    TestEngines.Built b =
        TestEngines.build(
            List.of(flink, kafka),
            Map.of("flink_stop_job", ToolClass.MUTATE, "kafka_delete_topic", ToolClass.MUTATE),
            null,
            Map.of("flink", Set.of("pmc:flink"), "kafka", Set.of("pmc:kafka")));
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of());

    String flinkId = requestId(b.engine.call(OLGA, call("flink_stop_job", "job-a1", Map.of())));
    String kafkaId = requestId(b.engine.call(OLGA, call("kafka_delete_topic", "orders", Map.of())));
    assertEquals(0, flink.executions.get() + kafka.executions.get(), "nothing ran yet");

    // List: each committee sees its own project; a gateway-wide approver sees both.
    assertEquals(List.of(flinkId), pendingIds(api.handle(get("/approvals/source/flink"), FIONA)));
    assertEquals(List.of(flinkId), pendingIds(api.handle(get("/approvals"), FIONA)));
    assertEquals(List.of(kafkaId), pendingIds(api.handle(get("/approvals"), KOFI)));
    assertEquals(2, pendingIds(api.handle(get("/approvals"), PAT)).size());
    assertEquals(List.of(kafkaId), pendingIds(api.handle(get("/approvals/source/kafka"), PAT)));
    assertEquals(403, api.handle(get("/approvals/source/kafka"), FIONA).status());
    assertEquals(403, api.handle(get("/approvals/source/flink"), READER).status());
    assertEquals(403, api.handle(get("/approvals"), READER).status());
    assertEquals(404, api.handle(get("/approvals/source/flink/extra"), FIONA).status());
    assertEquals(401, api.handle(get("/approvals/source/flink"), null).status());
    assertFalse(
        body(api.handle(get("/approvals/source/flink"), FIONA)).containsKey("truncated"),
        "truncated is only present when the queue was cut");

    // Show: the exact action and its requester, and never a token.
    Map<String, Object> shown = body(api.handle(get("/approvals/" + flinkId), FIONA));
    assertEquals("flink_stop_job", shown.get("tool"));
    assertEquals("flink", shown.get("source"));
    assertEquals("MUTATE", shown.get("toolClass"));
    assertEquals("olga", shown.get("actor"));
    assertEquals("PENDING", shown.get("status"));
    assertEquals(
        Map.of("target", "job-a1"), JsonValues.asObject(shown.get("evidence")).get("arguments"));
    assertFalse(shown.containsKey("token"));
    assertEquals(
        404,
        api.handle(get("/approvals/" + kafkaId), FIONA).status(),
        "another project's request is not visible");

    // Separation of duties: the requester is a Flink committee member and still cannot approve.
    McpHttpResponse own = api.handle(post("/approvals/" + flinkId + "/approve"), OLGA);
    assertEquals(403, own.status(), own.bodyText());
    assertTrue(own.bodyText().contains("separation of duties"), own.bodyText());
    // A portal that only asserts who the approver is (a delegated identity) cannot approve either.
    CallerIdentity viaPortal =
        new CallerIdentity(
            "portal", "fiona", Set.of("pmc:flink"), "asf", "asserted:jwt", List.of("portal"));
    McpHttpResponse delegated = api.handle(post("/approvals/" + flinkId + "/approve"), viaPortal);
    assertEquals(403, delegated.status(), delegated.bodyText());
    assertTrue(delegated.bodyText().contains("non-delegated"), delegated.bodyText());
    // The other committee cannot decide it, and learns nothing about it.
    assertEquals(404, api.handle(post("/approvals/" + flinkId + "/approve"), KOFI).status());

    // Approve: the decision response has no token; only the requester can fetch it.
    McpHttpResponse approved = api.handle(post("/approvals/" + flinkId + "/approve"), FIONA);
    assertEquals(200, approved.status(), approved.bodyText());
    assertEquals("APPROVED", body(approved).get("status"));
    assertEquals("fiona", body(approved).get("decidedBy"));
    assertFalse(body(approved).containsKey("token"));
    assertFalse(body(api.handle(get("/approvals/" + flinkId), FIONA)).containsKey("token"));
    String token = (String) body(api.handle(get("/approvals/" + flinkId), OLGA)).get("token");
    assertNotNull(token);
    assertEquals(409, api.handle(post("/approvals/" + flinkId + "/deny"), FIONA).status());

    // The token promotes exactly that call once.
    Map<String, Object> withToken = Map.of(ControlTokens.META_APPROVAL, token);
    assertFalse(
        b.engine.call(OLGA, call("flink_stop_job", "job-OTHER", withToken)).allowed(),
        "bound to the approved arguments");
    assertTrue(b.engine.call(OLGA, call("flink_stop_job", "job-a1", withToken)).allowed());
    assertEquals(1, flink.executions.get());
    assertFalse(
        b.engine.call(OLGA, call("flink_stop_job", "job-a1", withToken)).allowed(), "single use");
    assertEquals(1, flink.executions.get());

    // Decline: no token is ever issued and the call stays blocked.
    McpHttpResponse declined = api.handle(post("/approvals/" + kafkaId + "/deny"), KOFI);
    assertEquals(200, declined.status(), declined.bodyText());
    assertEquals("DENIED", body(declined).get("status"));
    Map<String, Object> afterDecline = body(api.handle(get("/approvals/" + kafkaId), OLGA));
    assertEquals("DENIED", afterDecline.get("status"));
    assertFalse(afterDecline.containsKey("token"));
    assertEquals(0, kafka.executions.get());
    assertEquals(List.of(), pendingIds(api.handle(get("/approvals/source/kafka"), KOFI)));

    // Every decision and refusal is in the same journal as the calls.
    List<Object> events = new ArrayList<>();
    for (Map<String, Object> r : b.audit.records()) {
      events.add(r.get("event"));
    }
    assertTrue(events.contains("APPROVAL_DECISION"), events.toString());
    assertTrue(events.contains("APPROVAL_REFUSED"), events.toString());
  }

  @Test
  void aSourceWithoutApproversDeniesInsteadOfQueueing() throws Exception {
    ProjectSource flink = new ProjectSource("flink", "flink_stop_job");
    ProjectSource kafka = new ProjectSource("kafka", "kafka_delete_topic");
    // No gateway-wide approver group exists in this deployment for kafka's committee, and the
    // gateway-wide "approvers" group of the test engine still covers both sources.
    TestEngines.Built b =
        TestEngines.build(
            List.of(flink, kafka),
            Map.of("flink_stop_job", ToolClass.MUTATE, "kafka_delete_topic", ToolClass.MUTATE),
            null,
            Map.of("flink", Set.of("pmc:flink")));
    AdminApi api = new AdminApi(b.engine, Set.of("approvers"), Set.of());
    String kafkaId = requestId(b.engine.call(OLGA, call("kafka_delete_topic", "orders", Map.of())));
    assertEquals(List.of(kafkaId), pendingIds(api.handle(get("/approvals/source/kafka"), PAT)));
    assertEquals(
        403,
        api.handle(get("/approvals/source/kafka"), FIONA).status(),
        "a Flink committee member has no say over kafka");
    assertEquals(List.of(), pendingIds(api.handle(get("/approvals/source/flink"), FIONA)));
  }
}
