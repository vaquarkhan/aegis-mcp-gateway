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

import static io.github.vaquarkhan.aegis.engine.EngineFixture.ANALYST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.model.CorrelationId;
import io.github.vaquarkhan.aegis.engine.model.ToolCall;
import io.github.vaquarkhan.aegis.engine.model.TraceContext;
import io.github.vaquarkhan.aegis.engine.spi.DecisionListener;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A request id supplied by the system in front of the gateway is journaled and exported with the
 * decision, and becomes the trace id only when it can be one and no trace context was sent.
 */
class CorrelationIdTest {

  private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String PARENT = "00f067aa0ba902b7";
  private static final String INBOUND = "00-" + TRACE + "-" + PARENT + "-01";
  private static final String UUID = "3F2504E0-4F89-41D3-9A0C-0305E82C3301";
  private static final String UUID_AS_TRACE = "3f2504e04f8941d39a0c0305e82c3301";

  @Test
  void onlyPlainTokensAreAccepted() {
    assertEquals("req-42", CorrelationId.accept("req-42"));
    assertEquals("chatcmpl:abc_1.2", CorrelationId.accept("  chatcmpl:abc_1.2  "));
    assertEquals(UUID, CorrelationId.accept(UUID));
    assertEquals(128, CorrelationId.accept("a".repeat(128)).length());
    for (Object bad :
        new Object[] {
          null,
          "",
          "   ",
          42,
          "a".repeat(129),
          "two words",
          "line\nbreak",
          "quote\"d",
          "semi;colon",
          "slash/ed",
          "{\"json\":1}",
          "caf\u00e9"
        }) {
      assertNull(CorrelationId.accept(bad), "must be ignored: " + bad);
    }
  }

  @Test
  void onlyUuidsAnd32HexBecomeTraceIds() {
    assertEquals(Optional.of(UUID_AS_TRACE), CorrelationId.traceId(UUID));
    assertEquals(Optional.of(TRACE), CorrelationId.traceId(TRACE));
    assertEquals(Optional.of(TRACE), CorrelationId.traceId(TRACE.toUpperCase()));
    for (String notATrace :
        new String[] {
          null,
          "req-42",
          "0".repeat(32),
          "00000000-0000-0000-0000-000000000000",
          TRACE.substring(1),
          TRACE + "0",
          "3f2504e0_4f89_41d3_9a0c_0305e82c3301",
          "3f2504e04-f89-41d3-9a0c-0305e82c3301",
          "g".repeat(32)
        }) {
      assertEquals(Optional.empty(), CorrelationId.traceId(notATrace), String.valueOf(notATrace));
    }
  }

  @Test
  void aValidTraceparentAlwaysDecidesTheTraceId() {
    TraceContext fromHeader = TraceContext.from(Map.of(), INBOUND, UUID);
    assertEquals(TRACE, fromHeader.traceId());
    assertEquals(PARENT, fromHeader.parentSpanId());
    TraceContext fromMeta = TraceContext.from(Map.of("traceparent", INBOUND), null, UUID);
    assertEquals(TRACE, fromMeta.traceId());

    TraceContext adopted = TraceContext.from(Map.of("traceparent", "garbage"), null, UUID);
    assertEquals(UUID_AS_TRACE, adopted.traceId(), "no valid trace context: the UUID is adopted");
    assertNull(adopted.parentSpanId(), "an adopted id starts a root; it names no parent span");
    assertEquals(16, adopted.spanId().length());

    TraceContext random = TraceContext.from(null, null, "req-42");
    assertEquals(32, random.traceId().length());
    assertNull(random.parentSpanId());
    assertNotEquals(TraceContext.from(null, null, null).traceId(), random.traceId());
  }

  @Test
  void theBoundIdIsJournaledExportedAndReturned() throws Exception {
    EngineFixture f = new EngineFixture();
    CallOutcome o;
    CorrelationId.Scope scope = CorrelationId.bind(UUID);
    try {
      o = f.engine.call(ANALYST, new ToolCall("1", "list_topics", Map.of(), Map.of(), ""));
    } finally {
      scope.close();
    }
    assertTrue(o.allowed(), o.decision().toString());
    assertFalse(CorrelationId.current().isPresent(), "the id does not outlive the request");

    assertFalse(f.audit.records().isEmpty());
    for (Map<String, Object> r : f.audit.records()) {
      assertEquals(UUID, r.get("correlationId"), "every record of the call: " + r.get("event"));
      assertEquals(UUID_AS_TRACE, r.get("traceId"));
      assertFalse(r.containsKey("parentSpanId"));
    }
    DecisionListener.Event e = f.decisions.get(0);
    assertEquals(UUID, e.correlationId());
    assertEquals(UUID_AS_TRACE, e.traceId(), "the span and the journal carry the same trace id");
    assertEquals(f.audit.records().get(0).get("spanId"), e.span().spanId());
    assertEquals(UUID, o.governance().get("correlationId"));
    assertTrue(
        f.executor.calls.get(0).traceparent().startsWith("00-" + UUID_AS_TRACE + "-"),
        "the backend joins the same trace");
  }

  @Test
  void aDenialCarriesTheIdTooAndATraceparentStillWins() throws Exception {
    EngineFixture f = new EngineFixture();
    CallOutcome o;
    CorrelationId.Scope scope = CorrelationId.bind("llmao-req-7");
    try {
      o =
          f.engine.call(
              ANALYST,
              new ToolCall(
                  "1",
                  "create_topic",
                  Map.of("topic", "t"),
                  Map.of("traceparent", INBOUND),
                  "2026-07-28"));
    } finally {
      scope.close();
    }
    assertFalse(o.allowed());
    Map<String, Object> r = f.audit.records().get(0);
    assertEquals("llmao-req-7", r.get("correlationId"));
    assertEquals(TRACE, r.get("traceId"));
    assertEquals(PARENT, r.get("parentSpanId"));
    assertEquals("llmao-req-7", f.decisions.get(0).correlationId());
    assertEquals(TRACE, f.decisions.get(0).traceId());
  }

  @Test
  void withoutAnIdNothingChanges() throws Exception {
    EngineFixture f = new EngineFixture();
    CallOutcome o =
        f.engine.call(ANALYST, new ToolCall("1", "list_topics", Map.of(), Map.of(), ""));
    assertTrue(o.allowed());
    for (Map<String, Object> r : f.audit.records()) {
      assertFalse(r.containsKey("correlationId"));
      assertEquals(32, String.valueOf(r.get("traceId")).length(), "a trace id is still generated");
    }
    assertNull(f.decisions.get(0).correlationId());
    assertFalse(o.governance().containsKey("correlationId"));

    // A value the front door would never bind is ignored here too, not repaired.
    CorrelationId.Scope scope = CorrelationId.bind("not a token");
    try {
      assertFalse(CorrelationId.current().isPresent());
    } finally {
      scope.close();
    }
  }

  @Test
  void scopesNestAndRestore() {
    CorrelationId.Scope outer = CorrelationId.bind("outer");
    try {
      CorrelationId.Scope inner = CorrelationId.bind("inner");
      assertEquals(Optional.of("inner"), CorrelationId.current());
      inner.close();
      inner.close(); // closing twice is harmless
      assertEquals(Optional.of("outer"), CorrelationId.current());
    } finally {
      outer.close();
    }
    assertEquals(Optional.empty(), CorrelationId.current());
  }
}
