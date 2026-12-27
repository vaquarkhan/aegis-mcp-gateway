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
package io.github.vaquarkhan.aegis.mcp.server;

import static io.github.vaquarkhan.aegis.mcp.testing.TestEngines.ALICE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.CorrelationId;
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
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The calling system's request id reaches the audit record from the configured HTTP header or from
 * {@code _meta}, over both protocol eras and stdio, and never changes whether a call is served.
 */
class CorrelationHeaderTest {

  private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String INBOUND = "00-" + TRACE + "-00f067aa0ba902b7-01";
  private static final String UUID = "3f2504e0-4f89-41d3-9a0c-0305e82c3301";
  private static final String UUID_AS_TRACE = "3f2504e04f8941d39a0c0305e82c3301";

  private TestEngines.Built built;
  private McpServerHandler handler;

  @BeforeEach
  void setUp() throws Exception {
    ToolExecutor echo =
        new ToolExecutor() {
          @Override
          public List<URI> egressTargets(Map<String, Object> a) {
            return List.of();
          }

          @Override
          public ToolResult execute(ExecutionContext c) {
            return ToolResult.text("ok", false);
          }
        };
    ToolSource src =
        new ToolSource() {
          @Override
          public String id() {
            return "local";
          }

          @Override
          public List<SourcedTool> discover() {
            return List.of(
                new SourcedTool(
                    new ToolDescriptor(
                        "echo",
                        null,
                        "Echo.",
                        Json.parseObject("{\"type\":\"object\"}"),
                        null,
                        null),
                    echo));
          }
        };
    built = TestEngines.build(List.of(src), Map.of("echo", ToolClass.READ));
    handler = handler("X-Request-Id");
  }

  private McpServerHandler handler(String correlationHeader) {
    return new McpServerHandler(
        built.engine,
        new ServerOptions(null, null, null, true, null, 0, null, null, correlationHeader),
        new SessionRegistry(Clock.systemUTC(), 60_000, 100));
  }

  /** A 2026-07-28 tools/call for {@code echo}. */
  private static McpHttpResponse call(
      McpServerHandler h, Map<String, List<String>> extraHeaders, Map<String, Object> extraMeta) {
    Map<String, Object> meta = new LinkedHashMap<>(extraMeta);
    meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("name", "echo");
    params.put("arguments", Map.of());
    params.put("_meta", meta);
    Map<String, List<String>> headers = new LinkedHashMap<>(extraHeaders);
    headers.put("MCP-Protocol-Version", List.of("2026-07-28"));
    headers.put("Mcp-Method", List.of("tools/call"));
    headers.put("Mcp-Name", List.of("echo"));
    return h.handleHttp(
        new McpHttpRequest(
            "POST",
            "",
            headers,
            Json.writeBytes(
                Map.of("jsonrpc", "2.0", "id", 1L, "method", "tools/call", "params", params))),
        ALICE);
  }

  private Map<String, Object> lastRecord() {
    return built.audit.records().get(built.audit.records().size() - 1);
  }

  private static Map<String, Object> decision(McpHttpResponse r) {
    Map<String, Object> result = JsonValues.object(Json.parseObject(r.bodyText()), "result");
    return JsonValues.object(
        JsonValues.object(result, "_meta"), "io.github.vaquarkhan.aegis/decision");
  }

  @Test
  void theConfiguredHeaderIsJournaledAndReturned() {
    McpHttpResponse r = call(handler, Map.of("x-request-id", List.of("llmao-req-7")), Map.of());
    assertEquals(200, r.status(), r.bodyText());
    assertEquals("llmao-req-7", lastRecord().get("correlationId"));
    assertEquals("llmao-req-7", decision(r).get("correlationId"));
    assertEquals(32, String.valueOf(lastRecord().get("traceId")).length());
    assertFalse(CorrelationId.current().isPresent(), "nothing stays bound after the request");
  }

  @Test
  void aUuidRequestIdAlsoBecomesTheTraceIdUnlessATraceparentWasSent() {
    call(handler, Map.of("X-Request-Id", List.of(UUID)), Map.of());
    assertEquals(UUID, lastRecord().get("correlationId"));
    assertEquals(UUID_AS_TRACE, lastRecord().get("traceId"));

    Map<String, List<String>> both = new LinkedHashMap<>();
    both.put("X-Request-Id", List.of(UUID));
    both.put("traceparent", List.of(INBOUND));
    call(handler, both, Map.of());
    assertEquals(UUID, lastRecord().get("correlationId"));
    assertEquals(TRACE, lastRecord().get("traceId"), "a W3C trace context always wins");
  }

  @Test
  void theConfiguredHeaderWinsOverMetaAndMetaIsUsedWithoutAValidHeaderValue() {
    // The header is set by the system in front of the gateway. _meta is written by the client,
    // which must not be able to replace the operator's id with one of its own.
    Map<String, Object> clientMeta = Map.of(CorrelationId.META_KEY, "from-meta");
    McpHttpResponse both =
        call(handler, Map.of("X-Request-Id", List.of("from-header")), clientMeta);
    assertEquals("from-header", lastRecord().get("correlationId"));
    assertEquals("from-header", decision(both).get("correlationId"));
    assertFalse(both.bodyText().contains("from-meta"), "the client's value is ignored");

    // Without a valid value in the configured header, _meta is used as before: no header, a
    // repeated one, or one that is not a plain token.
    for (Map<String, List<String>> headers :
        List.of(
            Map.<String, List<String>>of(),
            Map.of("X-Request-Id", List.of("a", "b")),
            Map.of("X-Request-Id", List.of("two words")))) {
      call(handler, headers, clientMeta);
      assertEquals("from-meta", lastRecord().get("correlationId"), headers.toString());
    }

    // An invalid _meta value changes nothing about a valid header.
    call(
        handler,
        Map.of("X-Request-Id", List.of("from-header")),
        Map.of(CorrelationId.META_KEY, "not a token"));
    assertEquals("from-header", lastRecord().get("correlationId"));

    // Without a configured header no header is read, and _meta is the carrier.
    McpServerHandler noHeader = handler(null);
    call(noHeader, Map.of("X-Request-Id", List.of("ignored")), Map.of());
    assertNull(lastRecord().get("correlationId"), "no header is read unless one is configured");
    call(noHeader, Map.of("X-Request-Id", List.of("ignored")), clientMeta);
    assertEquals("from-meta", lastRecord().get("correlationId"));
  }

  @Test
  void aBadOrRepeatedHeaderIsIgnoredAndTheCallIsStillServed() {
    for (List<String> values :
        List.of(
            List.of("two words"),
            List.of("a", "b"),
            List.of("x".repeat(129)),
            List.of("bad\"quote"),
            List.of(""))) {
      McpHttpResponse r = call(handler, Map.of("X-Request-Id", values), Map.of());
      assertEquals(200, r.status(), r.bodyText());
      assertFalse(r.bodyText().contains("\"isError\":true"), r.bodyText());
      assertNull(lastRecord().get("correlationId"), "ignored: " + values);
    }
  }

  @Test
  void legacySessionsAndStdioCarryItToo() {
    McpHttpResponse init =
        handler.handleHttp(
            new McpHttpRequest(
                "POST",
                "",
                Map.of(),
                Json.writeBytes(
                    Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        1L,
                        "method",
                        "initialize",
                        "params",
                        Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of())))),
            ALICE);
    assertEquals(200, init.status(), init.bodyText());
    String session = init.headers().get("Mcp-Session-Id");
    Map<String, List<String>> headers = new LinkedHashMap<>();
    headers.put("Mcp-Session-Id", List.of(session));
    headers.put("MCP-Protocol-Version", List.of("2025-11-25"));
    headers.put("X-Request-Id", List.of("legacy-client-9"));
    McpHttpResponse r =
        handler.handleHttp(
            new McpHttpRequest(
                "POST",
                "",
                headers,
                Json.writeBytes(
                    Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        2L,
                        "method",
                        "tools/call",
                        "params",
                        Map.of("name", "echo", "arguments", Map.of())))),
            ALICE);
    assertEquals(200, r.status(), r.bodyText());
    assertEquals("legacy-client-9", lastRecord().get("correlationId"));

    // stdio has no headers: _meta is the carrier.
    McpServerHandler.StdioConnection stdio = handler.stdio(ALICE);
    String line =
        Json.write(
            Map.of(
                "jsonrpc",
                "2.0",
                "id",
                3L,
                "method",
                "tools/call",
                "params",
                Map.of(
                    "name",
                    "echo",
                    "arguments",
                    Map.of(),
                    "_meta",
                    Map.of(
                        "io.modelcontextprotocol/protocolVersion",
                        "2026-07-28",
                        CorrelationId.META_KEY,
                        "stdio-1"))));
    String answer = stdio.handleLine(line);
    assertTrue(answer.contains("\"result\""), answer);
    assertEquals("stdio-1", lastRecord().get("correlationId"));
    assertFalse(CorrelationId.current().isPresent());
  }

  @Test
  void headersThatCarryCredentialsOrProtocolStateAreRefusedAsCorrelationHeaders() {
    for (String bad :
        List.of("Authorization", "cookie", "traceparent", "Mcp-Session-Id", "bad name", "x:y")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new ServerOptions(null, null, null, true, null, 0, null, null, bad),
          bad);
    }
    assertEquals(
        "X-Request-Id",
        new ServerOptions(null, null, null, true, null, 0, null, null, " X-Request-Id ")
            .correlationHeader());
    assertNull(ServerOptions.defaults().correlationHeader());
  }
}
