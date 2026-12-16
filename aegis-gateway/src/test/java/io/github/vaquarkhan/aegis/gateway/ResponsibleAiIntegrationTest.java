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
package io.github.vaquarkhan.aegis.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.vaquarkhan.aegis.config.BuildContext;
import io.github.vaquarkhan.aegis.config.Gateway;
import io.github.vaquarkhan.aegis.config.GatewayFactory;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.security.perimeter.OwnServerSecuritySettings;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Responsible AI integration path over real HTTP on the gateway's own listener: one shared
 * agent client asserts which committer each call is for, two committers on that one client get
 * different decisions, a project's committee approves or declines through the admin API, and one
 * request id from the system in front of the gateway is on the audit record and on the exported
 * span.
 */
class ResponsibleAiIntegrationTest {

  @TempDir Path dir;

  private static final Map<String, String> ENV =
      Map.of(
          "AEGIS_SIGNING_KEY", "k".repeat(48),
          "GOVERNOR_TOKEN", "governor-client-token-0123456789",
          "FIONA_TOKEN", "fiona-direct-token-0123456789",
          "KOFI_TOKEN", "kofi-direct-token-0123456789",
          "ALICE_TOKEN", "alice-direct-token-0123456789");

  /** Caller credentials or assertion headers that reached the backend; must stay empty. */
  private static final List<String> LEAKED = Collections.synchronizedList(new ArrayList<>());

  private static final String REQUEST_ID = "3f2504e0-4f89-41d3-9a0c-0305e82c3301";
  private static final String REQUEST_ID_AS_TRACE = "3f2504e04f8941d39a0c0305e82c3301";

  /** Backend for both projects; records the method and path of every call that reached it. */
  private static HttpServer backend(List<String> seen) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          seen.add(ex.getRequestMethod() + " " + ex.getRequestURI());
          // Nothing that identifies or authenticates the caller may reach a backend.
          for (String inbound : List.of("Authorization", "X-Aegis-User", "X-Aegis-Groups")) {
            if (ex.getRequestHeaders().containsKey(inbound)) {
              LEAKED.add(inbound + " on " + ex.getRequestURI());
            }
          }
          byte[] b = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(200, b.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
          }
        });
    s.start();
    return s;
  }

  /** Stands in for an OTLP/HTTP collector: keeps every exported trace document. */
  private static HttpServer collector(List<String> documents) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/v1/traces",
        ex -> {
          documents.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          ex.sendResponseHeaders(200, -1);
          ex.close();
        });
    s.start();
    return s;
  }

  private Path config(int backendPort, int collectorPort) throws Exception {
    String json =
        """
        {
          "gateway": {"name": "rai-pilot"},
          "access": {
            "writeGroups": ["project:flink", "project:kafka"],
            "approverGroupsBySource": {"flink": ["pmc:flink"], "kafka": ["pmc:kafka"]}},
          "approval": {"keyEnv": "AEGIS_SIGNING_KEY"},
          "policy": {"rules": [
            {"id": "flink-read", "groups": ["project:flink"], "classes": ["READ"], "tools": ["flink_*"]},
            {"id": "flink-write", "groups": ["project:flink"], "classes": ["MUTATE"], "resources": ["flink:job:*"]},
            {"id": "kafka-write", "groups": ["project:kafka"], "classes": ["MUTATE"], "resources": ["kafka:topic:*"]}]},
          "egress": {"allowCidrs": ["127.0.0.0/8"]},
          "audit": {"file": "audit.jsonl"},
          "server": {"correlationHeader": "X-Request-Id"},
          "tracing": {"otlp": {"endpoint": "http://127.0.0.1:%2$d/v1/traces", "flushMs": 100}},
          "sources": [
            {"id": "flink", "type": "http", "baseUrl": "http://127.0.0.1:%1$d",
             "tools": [
               {"name": "flink_list_jobs", "description": "List jobs.", "class": "READ",
                "request": {"method": "GET", "path": "/jobs/overview"}},
               {"name": "flink_stop_job", "description": "Stop a job with a savepoint.", "class": "MUTATE",
                "inputSchema": {"type": "object", "properties": {"jobId": {"type": "string"}},
                                "required": ["jobId"], "additionalProperties": false},
                "request": {"method": "POST", "path": "/jobs/{jobId}/stop"},
                "resources": [{"type": "flink:job", "pointer": "/jobId"}]}]},
            {"id": "kafka", "type": "http", "baseUrl": "http://127.0.0.1:%1$d",
             "tools": [
               {"name": "kafka_create_topic", "description": "Create a topic.", "class": "MUTATE",
                "inputSchema": {"type": "object", "properties": {"topic": {"type": "string"}},
                                "required": ["topic"], "additionalProperties": false},
                "request": {"method": "POST", "path": "/topics/{topic}"},
                "resources": [{"type": "kafka:topic", "pointer": "/topic"}]}]}],
          "host": {
            "listen": {"host": "127.0.0.1", "port": 0},
            "identity": {
              "type": "static",
              "static": {"tokens": [
                {"tokenEnv": "GOVERNOR_TOKEN", "actor": "rai-governor", "groups": []},
                {"tokenEnv": "FIONA_TOKEN", "actor": "fiona", "groups": ["pmc:flink"]},
                {"tokenEnv": "KOFI_TOKEN", "actor": "kofi", "groups": ["pmc:kafka"]},
                {"tokenEnv": "ALICE_TOKEN", "actor": "alice", "groups": ["pmc:flink"]}]},
              "assertion": {
                "trustedActors": ["rai-governor"],
                "userHeader": "X-Aegis-User",
                "groupsHeader": "X-Aegis-Groups",
                "allowedGroups": ["project:*", "pmc:*"]}}
          }
        }"""
            .formatted(backendPort, collectorPort);
    Path p = dir.resolve("aegis.json");
    Files.writeString(p, json);
    return p;
  }

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  /** Headers the shared agent client sends when it acts for {@code user}. */
  private static Map<String, String> actingFor(String user, String groups) {
    Map<String, String> h = new LinkedHashMap<>();
    if (user != null) {
      h.put("X-Aegis-User", user);
    }
    if (groups != null) {
      h.put("X-Aegis-Groups", groups);
    }
    return h;
  }

  private static HttpResponse<String> callTool(
      int port,
      String tokenEnv,
      Map<String, String> extraHeaders,
      String tool,
      Map<String, Object> args,
      Map<String, Object> extraMeta)
      throws Exception {
    Map<String, Object> meta = new LinkedHashMap<>(extraMeta);
    meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
    Map<String, Object> body =
        Map.of(
            "jsonrpc",
            "2.0",
            "id",
            1L,
            "method",
            "tools/call",
            "params",
            Map.of("name", tool, "arguments", args, "_meta", meta));
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + ENV.get(tokenEnv))
            .header("MCP-Protocol-Version", "2026-07-28")
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", tool)
            .POST(HttpRequest.BodyPublishers.ofByteArray(Json.writeBytes(body)));
    extraHeaders.forEach(b::header);
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> admin(
      int port, String method, String path, String tokenEnv, Map<String, String> extraHeaders)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/aegis/v1" + path))
            .header("Authorization", "Bearer " + ENV.get(tokenEnv));
    extraHeaders.forEach(b::header);
    b = "GET".equals(method) ? b.GET() : b.POST(HttpRequest.BodyPublishers.noBody());
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static Map<String, Object> decision(String responseBody) {
    Map<String, Object> result = JsonValues.object(Json.parseObject(responseBody), "result");
    return JsonValues.object(
        JsonValues.object(result, "_meta"), "io.github.vaquarkhan.aegis/decision");
  }

  private List<Map<String, Object>> journal() throws Exception {
    List<Map<String, Object>> out = new ArrayList<>();
    for (String line : Files.readAllLines(dir.resolve("audit.jsonl"))) {
      if (!line.isBlank()) {
        out.add(Json.parseObject(line));
      }
    }
    return out;
  }

  private List<Map<String, Object>> journal(String requestId) throws Exception {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> r : journal()) {
      if (requestId.equals(r.get("requestId"))) {
        out.add(r);
      }
    }
    return out;
  }

  /** The exported span whose {@code aegis.request_id} is {@code requestId}; waits for the flush. */
  private static Map<String, Object> span(List<String> documents, String requestId)
      throws Exception {
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      for (String doc : List.copyOf(documents)) {
        for (Object rs : JsonValues.asList(Json.parseObject(doc).get("resourceSpans"))) {
          for (Object ss : JsonValues.asList(JsonValues.asObject(rs).get("scopeSpans"))) {
            for (Object s : JsonValues.asList(JsonValues.asObject(ss).get("spans"))) {
              Map<String, Object> span = JsonValues.asObject(s);
              if (requestId.equals(attribute(span, "aegis.request_id"))) {
                return span;
              }
            }
          }
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no span exported for " + requestId + " in " + documents);
  }

  private static String attribute(Map<String, Object> span, String key) {
    for (Object o : JsonValues.asList(span.get("attributes"))) {
      Map<String, Object> a = JsonValues.asObject(o);
      if (key.equals(a.get("key"))) {
        return String.valueOf(JsonValues.asObject(a.get("value")).values().iterator().next());
      }
    }
    return null;
  }

  @Test
  void oneClientManyCommittersOneTraceAndCommitteeApprovals() throws Exception {
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    List<String> exported = Collections.synchronizedList(new ArrayList<>());
    HttpServer backend = backend(seen);
    HttpServer collector = collector(exported);
    Gateway gw =
        GatewayFactory.build(
            config(backend.getAddress().getPort(), collector.getAddress().getPort()),
            BuildContext.defaults(dir).withEnv(ENV::get));
    OwnServerSecuritySettings st =
        OwnServerSecuritySettings.parse(gw.hostSection("host"), dir, ENV::get, Clock.systemUTC());
    try (AegisServer server = new AegisServer(gw, st)) {
      server.start();
      int port = server.port();
      Map<String, String> alice = actingFor("alice", "project:flink");
      Map<String, String> bob = actingFor("bob", "project:kafka");

      // ---- caller identity from the agent: two committers on one client connection and token.
      Map<String, String> aliceWithRequestId = new LinkedHashMap<>(alice);
      aliceWithRequestId.put("X-Request-Id", REQUEST_ID);
      HttpResponse<String> aliceList =
          callTool(
              port, "GOVERNOR_TOKEN", aliceWithRequestId, "flink_list_jobs", Map.of(), Map.of());
      assertEquals(200, aliceList.statusCode(), aliceList.body());
      Map<String, Object> allowed = decision(aliceList.body());
      assertEquals("ALLOWED", allowed.get("outcome"), aliceList.body());
      assertEquals(List.of("GET /jobs/overview"), seen);

      HttpResponse<String> bobList =
          callTool(port, "GOVERNOR_TOKEN", bob, "flink_list_jobs", Map.of(), Map.of());
      assertEquals(200, bobList.statusCode(), bobList.body());
      assertEquals("POLICY_DENIED", decision(bobList.body()).get("code"), bobList.body());
      assertEquals(1, seen.size(), "bob's call never reached the backend");

      // The client without an asserted user, and anyone else asserting one, are refused.
      HttpResponse<String> unattributed =
          callTool(port, "GOVERNOR_TOKEN", Map.of(), "flink_list_jobs", Map.of(), Map.of());
      assertEquals(403, unattributed.statusCode(), unattributed.body());
      assertTrue(unattributed.body().contains("identity assertion refused"), unattributed.body());
      assertEquals(
          403,
          callTool(port, "FIONA_TOKEN", alice, "flink_list_jobs", Map.of(), Map.of()).statusCode(),
          "a caller that is not the trusted client cannot assert");
      assertEquals(
          403,
          callTool(
                  port,
                  "GOVERNOR_TOKEN",
                  actingFor("alice", "project:flink,platform-admins"),
                  "flink_list_jobs",
                  Map.of(),
                  Map.of())
              .statusCode(),
          "a group outside allowedGroups refuses the whole request");
      assertEquals(1, seen.size());

      // ---- one trace id: the supplied request id is on the audit record and on the span.
      String requestId = String.valueOf(allowed.get("requestId"));
      assertEquals(REQUEST_ID, allowed.get("correlationId"));
      assertEquals(REQUEST_ID_AS_TRACE, allowed.get("traceId"));
      List<Map<String, Object>> records = journal(requestId);
      assertFalse(records.isEmpty());
      for (Map<String, Object> r : records) {
        assertEquals(REQUEST_ID, r.get("correlationId"), String.valueOf(r.get("event")));
        assertEquals(REQUEST_ID_AS_TRACE, r.get("traceId"));
        assertEquals("rai-governor", r.get("actor"), "the client that held the credential");
        assertEquals("alice", r.get("effectiveSubject"), "the committer the call was for");
        assertEquals(List.of("rai-governor"), r.get("actorChain"));
        assertEquals("asserted:static-token", r.get("authMethod"));
      }
      Map<String, Object> exportedSpan = span(exported, requestId);
      assertEquals(REQUEST_ID_AS_TRACE, exportedSpan.get("traceId"));
      assertEquals(REQUEST_ID, attribute(exportedSpan, "aegis.correlation_id"));
      assertEquals(records.get(0).get("spanId"), exportedSpan.get("spanId"));

      // No id supplied: Aegis still generates a trace id, and records no correlation id.
      String bobRequest = String.valueOf(decision(bobList.body()).get("requestId"));
      Map<String, Object> bobRecord = journal(bobRequest).get(0);
      assertNull(bobRecord.get("correlationId"));
      assertEquals(32, String.valueOf(bobRecord.get("traceId")).length());
      assertEquals("bob", bobRecord.get("effectiveSubject"));
      assertNull(attribute(span(exported, bobRequest), "aegis.correlation_id"));

      // ---- per-caller policy on a write: alice may ask, bob may not even ask for a Flink job.
      Map<String, Object> job = Map.of("jobId", "a1b2");
      HttpResponse<String> bobStop =
          callTool(port, "GOVERNOR_TOKEN", bob, "flink_stop_job", job, Map.of());
      assertEquals("POLICY_DENIED", decision(bobStop.body()).get("code"), bobStop.body());
      HttpResponse<String> bobKafkaOnFlink =
          callTool(
              port,
              "GOVERNOR_TOKEN",
              actingFor("bob", "project:kafka,project:flink"),
              "flink_stop_job",
              job,
              Map.of());
      assertEquals(
          "APPROVAL_REQUIRED",
          decision(bobKafkaOnFlink.body()).get("code"),
          "group membership asserted for bob decides, not the shared token");
      HttpResponse<String> aliceStop =
          callTool(port, "GOVERNOR_TOKEN", alice, "flink_stop_job", job, Map.of());
      Map<String, Object> pending = decision(aliceStop.body());
      assertEquals("APPROVAL_REQUIRED", pending.get("code"), aliceStop.body());
      String approvalId = String.valueOf(pending.get("approvalRequestId"));
      assertFalse(
          approvalId.equals(decision(bobKafkaOnFlink.body()).get("approvalRequestId")),
          "two committers on one client have separate approval requests");
      assertEquals(1, seen.size());

      // ---- the portal path: list one project's queue, show the action, approve or decline.
      HttpResponse<String> queue =
          admin(port, "GET", "/approvals/source/flink", "FIONA_TOKEN", Map.of());
      assertEquals(200, queue.statusCode(), queue.body());
      List<Object> listed = JsonValues.asList(Json.parseObject(queue.body()).get("pending"));
      assertEquals(2, listed.size(), queue.body());
      Map<String, Object> shown = null;
      for (Object o : listed) {
        if (approvalId.equals(JsonValues.asObject(o).get("id"))) {
          shown = JsonValues.asObject(o);
        }
      }
      assertNotNull(shown, queue.body());
      assertEquals("flink_stop_job", shown.get("tool"));
      assertEquals("flink", shown.get("source"));
      assertEquals(List.of("flink:job:a1b2"), shown.get("resources"));
      assertEquals("alice", shown.get("effectiveSubject"), "the portal can show who asked");
      assertEquals("rai-governor", shown.get("actor"));
      assertEquals(job, JsonValues.asObject(shown.get("evidence")).get("arguments"));
      assertFalse(shown.containsKey("token"));

      assertEquals(
          403,
          admin(port, "GET", "/approvals/source/flink", "KOFI_TOKEN", Map.of()).statusCode(),
          "another project's committee cannot read this queue");
      assertEquals(
          404,
          admin(port, "POST", "/approvals/" + approvalId + "/approve", "KOFI_TOKEN", Map.of())
              .statusCode(),
          "or decide its requests");

      // Separation of duties, every way the requester could try.
      HttpResponse<String> selfViaClient =
          admin(
              port,
              "POST",
              "/approvals/" + approvalId + "/approve",
              "GOVERNOR_TOKEN",
              actingFor("alice", "project:flink,pmc:flink"));
      assertEquals(403, selfViaClient.statusCode(), selfViaClient.body());
      HttpResponse<String> selfDirect =
          admin(port, "POST", "/approvals/" + approvalId + "/approve", "ALICE_TOKEN", Map.of());
      assertEquals(403, selfDirect.statusCode(), selfDirect.body());
      assertTrue(selfDirect.body().contains("separation of duties"), selfDirect.body());
      // An asserted identity is delegated, so it cannot approve even for a real committee member.
      HttpResponse<String> committeeViaClient =
          admin(
              port,
              "POST",
              "/approvals/" + approvalId + "/approve",
              "GOVERNOR_TOKEN",
              actingFor("fiona", "pmc:flink"));
      assertEquals(403, committeeViaClient.statusCode(), committeeViaClient.body());
      assertTrue(committeeViaClient.body().contains("non-delegated"), committeeViaClient.body());

      // The committee member approves with her own credential; the answer carries no token.
      HttpResponse<String> approve =
          admin(port, "POST", "/approvals/" + approvalId + "/approve", "FIONA_TOKEN", Map.of());
      assertEquals(200, approve.statusCode(), approve.body());
      assertEquals("APPROVED", Json.parseObject(approve.body()).get("status"));
      assertFalse(approve.body().contains("aat1."), "the approver never sees the token");

      // The requester (the client acting for alice) collects the token and repeats the same call.
      HttpResponse<String> view =
          admin(port, "GET", "/approvals/" + approvalId, "GOVERNOR_TOKEN", alice);
      String token = (String) Json.parseObject(view.body()).get("token");
      assertNotNull(token, view.body());
      assertEquals(
          404,
          admin(port, "GET", "/approvals/" + approvalId, "GOVERNOR_TOKEN", bob).statusCode(),
          "the same client acting for bob cannot read alice's approval");
      Map<String, Object> withToken = Map.of("io.github.vaquarkhan.aegis/approvalToken", token);
      HttpResponse<String> bobReplay =
          callTool(
              port,
              "GOVERNOR_TOKEN",
              actingFor("bob", "project:kafka,project:flink"),
              "flink_stop_job",
              job,
              withToken);
      assertFalse(
          "ALLOWED".equals(decision(bobReplay.body()).get("outcome")),
          "alice's token is useless to bob on the same client");
      HttpResponse<String> promote =
          callTool(port, "GOVERNOR_TOKEN", alice, "flink_stop_job", job, withToken);
      assertEquals("ALLOWED", decision(promote.body()).get("outcome"), promote.body());
      List<Map<String, Object>> promoted =
          journal(String.valueOf(decision(promote.body()).get("requestId")));
      assertEquals("fiona", promoted.get(promoted.size() - 1).get("approvedBy"));
      assertEquals("alice", promoted.get(promoted.size() - 1).get("effectiveSubject"));
      assertEquals(List.of("GET /jobs/overview", "POST /jobs/a1b2/stop"), seen);
      HttpResponse<String> replay =
          callTool(port, "GOVERNOR_TOKEN", alice, "flink_stop_job", job, withToken);
      assertFalse("ALLOWED".equals(decision(replay.body()).get("outcome")), "single use");
      assertEquals(2, seen.size());

      // Decline: no token is issued and the call stays blocked.
      HttpResponse<String> second =
          callTool(
              port, "GOVERNOR_TOKEN", alice, "flink_stop_job", Map.of("jobId", "c3d4"), Map.of());
      String declinedId = String.valueOf(decision(second.body()).get("approvalRequestId"));
      HttpResponse<String> decline =
          admin(port, "POST", "/approvals/" + declinedId + "/deny", "FIONA_TOKEN", Map.of());
      assertEquals(200, decline.statusCode(), decline.body());
      assertEquals("DENIED", Json.parseObject(decline.body()).get("status"));
      HttpResponse<String> declinedView =
          admin(port, "GET", "/approvals/" + declinedId, "GOVERNOR_TOKEN", alice);
      assertEquals("DENIED", Json.parseObject(declinedView.body()).get("status"));
      assertFalse(Json.parseObject(declinedView.body()).containsKey("token"));
      assertEquals(2, seen.size());

      // The journal holds the whole story: who asked through which client, who decided, what ran.
      List<Object> events = new ArrayList<>();
      for (Map<String, Object> r : journal()) {
        events.add(r.get("event"));
      }
      assertTrue(events.contains("APPROVAL_DECISION"), events.toString());
      assertTrue(events.contains("APPROVAL_REFUSED"), events.toString());
      assertTrue(events.contains("ALLOW_INTENT"), events.toString());
      assertEquals(
          List.of(),
          LEAKED,
          "the client's token and the assertion headers are never forwarded to a backend");
    } finally {
      backend.stop(0);
      collector.stop(0);
    }
  }
}
