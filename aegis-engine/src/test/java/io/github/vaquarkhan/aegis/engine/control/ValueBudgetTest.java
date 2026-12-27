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
package io.github.vaquarkhan.aegis.engine.control;

import static org.junit.jupiter.api.Assertions.*;

import io.github.vaquarkhan.aegis.engine.CallOutcome;
import io.github.vaquarkhan.aegis.engine.GovernanceEngine;
import io.github.vaquarkhan.aegis.engine.GovernanceSettings;
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.approval.VrpService;
import io.github.vaquarkhan.aegis.engine.catalog.*;
import io.github.vaquarkhan.aegis.engine.json.JsonPointer;
import io.github.vaquarkhan.aegis.engine.model.*;
import io.github.vaquarkhan.aegis.engine.spi.*;
import io.github.vaquarkhan.aegis.engine.state.InMemoryStateStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import org.junit.jupiter.api.Test;

class ValueBudgetTest {

  private static final CallerIdentity ALICE =
      CallerIdentity.of("alice", Set.of("writers"), "https://idp.example", "bearer");
  private static final CallerIdentity BOB =
      CallerIdentity.of("bob", Set.of("writers"), "https://idp.example", "bearer");

  @Test
  void cumulativeChargesEnforcedPerCallerAndResetOnNextHour() {
    MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:15:00Z"));
    InMemoryStateStore store = new InMemoryStateStore(clock, 10_000);
    ValueBudget budget =
        new ValueBudget(
            List.of(
                new ValueBudget.Rule(
                    "drop_partitions", JsonPointer.parse("/partitions"), 10, null)));
    Action action =
        new Action("drop_partitions", ToolClass.MUTATE, "src", List.of(), "sha256:aa", List.of());

    assertTrue(
        budget.charge(store, ALICE, action, Map.of("partitions", 6), clock.instant()).allowed());
    // Refusal must not mutate counter: 6 + 5 > 10 denied, then 6 + 4 <= 10 allowed.
    ValueBudget.Verdict denied =
        budget.charge(store, ALICE, action, Map.of("partitions", 5), clock.instant());
    assertFalse(denied.allowed());
    assertEquals(DenyCodes.BUDGET_EXCEEDED, denied.denyCode());
    assertTrue(
        budget.charge(store, ALICE, action, Map.of("partitions", 4), clock.instant()).allowed());

    // Independent caller budget
    assertTrue(
        budget.charge(store, BOB, action, Map.of("partitions", 10), clock.instant()).allowed());

    // Next hour resets window
    clock.advance(Duration.ofHours(1));
    assertTrue(
        budget.charge(store, ALICE, action, Map.of("partitions", 10), clock.instant()).allowed());
  }

  @Test
  void missingOptionalArgumentUsesMissingCostOrFailsClosed() {
    Instant now = Instant.parse("2026-06-01T10:15:00Z");
    InMemoryStateStore store = new InMemoryStateStore(Clock.fixed(now, ZoneOffset.UTC), 10_000);
    Action action =
        new Action("compact", ToolClass.MUTATE, "src", List.of(), "sha256:aa", List.of());

    ValueBudget defaultCostBudget =
        new ValueBudget(
            List.of(new ValueBudget.Rule("compact", JsonPointer.parse("/count"), 5, 2L)));
    assertTrue(defaultCostBudget.charge(store, ALICE, action, Map.of(), now).allowed());
    assertTrue(defaultCostBudget.charge(store, ALICE, action, Map.of(), now).allowed());
    assertFalse(defaultCostBudget.charge(store, ALICE, action, Map.of(), now).allowed());

    ValueBudget requiredBudget =
        new ValueBudget(
            List.of(new ValueBudget.Rule("compact", JsonPointer.parse("/count"), 5, null)));
    ValueBudget.Verdict missing = requiredBudget.charge(store, ALICE, action, Map.of(), now);
    assertFalse(missing.allowed());
    assertEquals(DenyCodes.INVALID_INPUT, missing.denyCode());
  }

  @Test
  void nonIntegralOrNegativeRuntimeValuesDeniedWithoutCharging() {
    Instant now = Instant.parse("2026-06-01T10:15:00Z");
    InMemoryStateStore store = new InMemoryStateStore(Clock.fixed(now, ZoneOffset.UTC), 10_000);
    ValueBudget budget =
        new ValueBudget(
            List.of(new ValueBudget.Rule("compact", JsonPointer.parse("/count"), 100, null)));
    Action action =
        new Action("compact", ToolClass.MUTATE, "src", List.of(), "sha256:aa", List.of());

    assertEquals(
        DenyCodes.INVALID_INPUT,
        budget.charge(store, ALICE, action, Map.of("count", -1), now).denyCode());
    assertEquals(
        DenyCodes.INVALID_INPUT,
        budget
            .charge(store, ALICE, action, Map.of("count", new BigDecimal("1.5")), now)
            .denyCode());
    assertEquals(
        DenyCodes.INVALID_INPUT,
        budget.charge(store, ALICE, action, Map.of("count", "5"), now).denyCode());
    // Full capacity still untouched
    assertTrue(budget.charge(store, ALICE, action, Map.of("count", 100), now).allowed());
  }

  @Test
  void dryRunDoesNotChargeAndDenialLeavesApprovalUnconsumed() throws Exception {
    MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:15:00Z"));
    InMemoryStateStore store = new InMemoryStateStore(clock, 10_000);
    byte[] key = "0123456789abcdef0123456789abcdef".getBytes();
    List<Map<String, Object>> records = new ArrayList<>();
    AuditSink audit = records::add;

    Map<String, Object> schema =
        Map.of("type", "object", "properties", Map.of("partitions", Map.of("type", "integer")));
    GovernedTool tool =
        new GovernedTool(
            "drop_partitions",
            "src",
            new ToolDescriptor("drop_partitions", null, "drop", schema, null, null),
            ToolClass.MUTATE,
            List.of(),
            DryRunSpec.GATEWAY,
            Set.of("writers"),
            Set.of(),
            noopExecutor(),
            5000);
    ToolCatalog catalog =
        new ToolCatalog(
            List.of(
                new ToolSource() {
                  @Override
                  public String id() {
                    return "src";
                  }

                  @Override
                  public List<SourcedTool> discover() {
                    return List.of(new SourcedTool(tool.descriptor(), tool.executor()));
                  }
                }),
            (src, st) -> Optional.of(tool),
            new CatalogIntegrity(CatalogIntegrity.Mode.TOFU, Map.of(), null, false),
            InjectionScreen.defaults(),
            true,
            false,
            e -> {});
    catalog.load();

    ApprovalService approvals =
        new ApprovalService(
            key,
            store,
            Set.of("approvers"),
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            clock,
            audit,
            "gw");
    VrpService vrp = new VrpService(key, store, Duration.ofMinutes(10), clock);
    ValueBudget budget =
        new ValueBudget(
            List.of(
                new ValueBudget.Rule(
                    "drop_partitions", JsonPointer.parse("/partitions"), 5, null)));
    GovernanceSettings settings =
        new GovernanceSettings(
            "gw",
            Set.of("writers"),
            Set.of("writers"),
            Set.of(ToolClass.MUTATE),
            false,
            List.of(),
            RateLimiter.DISABLED,
            budget,
            InjectionScreen.defaults(),
            OutputGuard.defaults(),
            new EgressGuard(
                List.of(), List.of(), Set.of("https"), null), // defaults to AddressResolver.SYSTEM
            List.of(),
            true,
            false,
            List.of());
    GovernanceEngine engine =
        new GovernanceEngine(
            settings,
            catalog,
            (c, a, args) -> PolicyDecisionPoint.Result.allow("ok"),
            approvals,
            vrp,
            store,
            audit,
            CredentialProvider.NONE,
            new CircuitBreakers(5, 30_000, clock),
            clock,
            false);

    // 1. Dry-run with partitions=5 succeeds and does NOT consume value budget
    CallOutcome dry =
        engine.call(
            ALICE,
            new ToolCall(
                "req-1",
                "drop_partitions",
                Map.of("partitions", 5, ControlTokens.ARG_DRY_RUN, true),
                Map.of(),
                "2026-07-28"));
    assertTrue(dry.decision().allowed());

    // 2. Obtain approval token for partitions=6 (exceeds budget 5)
    CallOutcome initial =
        engine.call(
            ALICE,
            new ToolCall(
                "req-2", "drop_partitions", Map.of("partitions", 6), Map.of(), "2026-07-28"));
    assertEquals(DenyCodes.APPROVAL_REQUIRED, initial.decision().code());
    String reqId = (String) initial.decision().data().get("approvalRequestId");
    CallerIdentity approver =
        CallerIdentity.of("boss", Set.of("approvers"), "https://idp.example", "bearer");
    approvals.decide(reqId, approver, true);
    String token = (String) approvals.get(reqId, ALICE).get("token");

    // 3. Call with valid approval token is denied by ValueBudget; approval token stays UNCONSUMED
    CallOutcome overBudget =
        engine.call(
            ALICE,
            new ToolCall(
                "req-3",
                "drop_partitions",
                Map.of("partitions", 6, ControlTokens.ARG_APPROVAL, token),
                Map.of(),
                "2026-07-28"));
    assertEquals(DenyCodes.APPROVAL_REQUIRED, initial.decision().code());

    assertFalse(overBudget.decision().allowed());
    assertEquals(DenyCodes.BUDGET_EXCEEDED, overBudget.decision().code());
    assertEquals(DenyCodes.STEP_RATE, overBudget.decision().step());

    // Verify token was NOT consumed (re-verifying the same token still succeeds)
    ToolCatalog.Entry entry = catalog.lookup("drop_partitions").orElseThrow();
    Action act =
        new Action(
            "drop_partitions",
            ToolClass.MUTATE,
            "src",
            List.of(),
            Digests.canonicalSha256(Map.of("partitions", 6)),
            List.of());
    assertTrue(
        approvals
            .verify(ALICE, act, act.binding("gw", tool.bindingDigest(entry.digest())), token)
            .ok());
  }

  @Test
  void startupValidationRejectsUnknownToolMissingPointerOrNonIntegerSchema() throws IOException {
    Map<String, Object> schema =
        Map.of(
            "type",
            "object",
            "properties",
            Map.of("table", Map.of("type", "string"), "partitions", Map.of("type", "integer")));
    GovernedTool tool =
        new GovernedTool(
            "hive_drop",
            "src",
            new ToolDescriptor("drop", null, "drop", schema, null, null),
            ToolClass.MUTATE,
            List.of(),
            DryRunSpec.GATEWAY,
            Set.of(),
            Set.of(),
            noopExecutor(),
            5000);
    ToolCatalog catalog =
        new ToolCatalog(
            List.of(
                new ToolSource() {
                  @Override
                  public String id() {
                    return "src";
                  }

                  @Override
                  public List<SourcedTool> discover() {
                    return List.of(new SourcedTool(tool.descriptor(), tool.executor()));
                  }
                }),
            (src, st) -> Optional.of(tool),
            new CatalogIntegrity(CatalogIntegrity.Mode.TOFU, Map.of(), null, false),
            InjectionScreen.defaults(),
            true,
            false,
            e -> {});
    assertDoesNotThrow(catalog::load);

    // Unknown tool (unprefixed name fails when namePrefix is used)
    ValueBudget unknownTool =
        new ValueBudget(
            List.of(new ValueBudget.Rule("drop", JsonPointer.parse("/partitions"), 10, null)));
    assertThrows(IllegalArgumentException.class, () -> unknownTool.validateAgainstCatalog(catalog));

    // Non-existent pointer in schema
    ValueBudget missingPtr =
        new ValueBudget(
            List.of(
                new ValueBudget.Rule("hive_drop", JsonPointer.parse("/doesNotExist"), 10, null)));
    assertThrows(IllegalArgumentException.class, () -> missingPtr.validateAgainstCatalog(catalog));

    // String property is not integer-compatible
    ValueBudget stringPtr =
        new ValueBudget(
            List.of(new ValueBudget.Rule("hive_drop", JsonPointer.parse("/table"), 10, null)));
    assertThrows(IllegalArgumentException.class, () -> stringPtr.validateAgainstCatalog(catalog));

    // Valid prefixed tool + integer pointer succeeds
    ValueBudget valid =
        new ValueBudget(
            List.of(new ValueBudget.Rule("hive_drop", JsonPointer.parse("/partitions"), 10, null)));
    assertDoesNotThrow(() -> valid.validateAgainstCatalog(catalog));
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant initial) {
      this.now = initial;
    }

    void advance(Duration d) {
      this.now = this.now.plus(d);
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private static ToolExecutor noopExecutor() {
    return new ToolExecutor() {
      @Override
      public List<java.net.URI> egressTargets(Map<String, Object> backendArguments) {
        return List.of();
      }

      @Override
      public ToolResult execute(ExecutionContext context) {
        return ToolResult.text("ok", false);
      }
    };
  }

  @Test
  void tryAcquirePreventsLongOverflowAtMaxValueBoundaries() {
    InMemoryStateStore store = new InMemoryStateStore();
    Instant now = Instant.parse("2026-06-01T10:00:00Z");
    Duration hour = Duration.ofHours(1);

    // 1. Exact Long.MAX_VALUE admission, followed by cost=1 denial (capacity - used == 0)
    assertTrue(store.tryAcquire("k1", Long.MAX_VALUE, Long.MAX_VALUE, hour, now));
    assertFalse(store.tryAcquire("k1", 1L, Long.MAX_VALUE, hour, now));
    // Zero-cost probe still succeeds when used == capacity
    assertTrue(store.tryAcquire("k1", 0L, Long.MAX_VALUE, hour, now));

    // 2. Addition-wrap boundary: used = 10, cost = Long.MAX_VALUE (used + cost wraps negative!)
    assertTrue(store.tryAcquire("k2", 10L, Long.MAX_VALUE, hour, now));
    assertFalse(store.tryAcquire("k2", Long.MAX_VALUE, Long.MAX_VALUE, hour, now));
    // Remaining capacity is Long.MAX_VALUE - 10; exact remaining succeeds, +1 fails
    assertTrue(store.tryAcquire("k2", Long.MAX_VALUE - 10L, Long.MAX_VALUE, hour, now));
    assertFalse(store.tryAcquire("k2", 1L, Long.MAX_VALUE, hour, now));
  }
}
