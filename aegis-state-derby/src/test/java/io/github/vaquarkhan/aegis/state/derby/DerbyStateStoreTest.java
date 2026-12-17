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
package io.github.vaquarkhan.aegis.state.derby;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.config.BuildContext;
import io.github.vaquarkhan.aegis.config.ConfigException;
import io.github.vaquarkhan.aegis.config.ConfigNode;
import io.github.vaquarkhan.aegis.engine.catalog.SignedSerial;
import io.github.vaquarkhan.aegis.engine.catalog.SignedServerCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract tests for the durable single-replica StateStore provider. */
class DerbyStateStoreTest {

  private static final Instant NOW = Instant.parse("2026-09-27T12:00:00Z");

  @TempDir Path dir;

  private DerbyStateStore open() throws Exception {
    return new DerbyStateStore(dir.resolve("aegis-state"), Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void theAcceptedSignedSerialSurvivesARestartSoAnOlderFileIsRefused() throws Exception {
    String kind = SignedServerCatalog.KIND;
    try (DerbyStateStore store = open()) {
      SignedSerial.accept(store, kind, "gw", 4, "catalog");
    }
    try (DerbyStateStore reopened = open()) {
      IOException older =
          assertThrows(
              IOException.class, () -> SignedSerial.accept(reopened, kind, "gw", 3, "catalog"));
      assertTrue(older.getMessage().contains("already accepted serial 4"), older.getMessage());
      assertEquals(4, SignedSerial.accept(reopened, kind, "gw", 4, "catalog"));
    }
  }

  @Test
  void factoryCreatesOnlyLocalPathsUnderTheConfigurationDirectory() throws Exception {
    DerbyStateStoreFactory factory = new DerbyStateStoreFactory();
    assertEquals("derby-local", factory.type());
    try (DerbyStateStore store =
        (DerbyStateStore)
            factory.create(
                new ConfigNode("state.settings", Map.of("path", "factory-state")),
                BuildContext.defaults(dir))) {
      assertTrue(store.putIfAbsent("nonce", "v", NOW.plusSeconds(60)));
    }
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () ->
                factory.create(
                    new ConfigNode("state.settings", Map.of("path", "../outside")),
                    BuildContext.defaults(dir)));
    assertTrue(e.getMessage().contains("stay under"), e.getMessage());
  }

  @Test
  void stateSurvivesRestartAndExpiredStateDoesNot() throws Exception {
    try (DerbyStateStore store = open()) {
      store.put("approval/request-1", "pending", NOW.plusSeconds(60));
      store.put("approval/expired", "old", NOW.minusSeconds(1));
      assertEquals("pending", store.get("approval/request-1").orElseThrow());
      assertTrue(store.get("approval/expired").isEmpty());
    }
    try (DerbyStateStore reopened = open()) {
      assertEquals("pending", reopened.get("approval/request-1").orElseThrow());
      assertTrue(reopened.get("approval/expired").isEmpty());
      assertEquals(Map.of("approval/request-1", "pending"), reopened.scan("approval/", 10));
    }
  }

  @Test
  void nonceHasExactlyOneWinnerUnderConcurrency() throws Exception {
    try (DerbyStateStore store = open()) {
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger winners = new AtomicInteger();
      Thread[] threads = new Thread[16];
      for (int i = 0; i < threads.length; i++) {
        threads[i] =
            new Thread(
                () -> {
                  try {
                    start.await();
                    if (store.putIfAbsent("receipt/r1", "one", NOW.plusSeconds(60))) {
                      winners.incrementAndGet();
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                });
        threads[i].start();
      }
      start.countDown();
      for (Thread thread : threads) {
        thread.join();
      }
      assertEquals(1, winners.get());
      assertEquals("one", store.take("receipt/r1").orElseThrow());
      assertTrue(store.take("receipt/r1").isEmpty(), "take is a single-use operation");
    }
  }

  @Test
  void compareAndSetWinsOnceAndMismatchesFail() throws Exception {
    try (DerbyStateStore store = open()) {
      Instant exp = NOW.plusSeconds(60);
      assertTrue(store.putIfAbsent("cas/k", "v0", exp));
      assertTrue(store.compareAndSet("cas/k", "v0", "v1", exp));
      assertFalse(store.compareAndSet("cas/k", "v0", "nope", exp));
      assertEquals("v1", store.get("cas/k").orElseThrow());
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger winners = new AtomicInteger();
      Thread[] threads = new Thread[16];
      for (int i = 0; i < threads.length; i++) {
        final int n = i;
        threads[i] =
            new Thread(
                () -> {
                  try {
                    start.await();
                    if (store.compareAndSet("cas/k", "v1", "w" + n, exp)) {
                      winners.incrementAndGet();
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                });
        threads[i].start();
      }
      start.countDown();
      for (Thread thread : threads) {
        thread.join();
      }
      assertEquals(1, winners.get());
      assertTrue(store.get("cas/k").orElseThrow().startsWith("w"));
    }
  }

  @Test
  void rejectedRateCostIsNotChargedAndWindowRollsOver() throws Exception {
    try (DerbyStateStore store = open()) {
      store.put("value", "one", null);
      store.put("value", "two", null);
      assertEquals("two", store.get("value").orElseThrow(), "put replaces an existing value");
      assertTrue(store.scan("value", 0).isEmpty(), "zero scan limit returns no state");
      assertFalse(store.tryAcquire("rate/bad", -1, 5, Duration.ofMinutes(1), NOW));
      assertTrue(store.tryAcquire("rate/alice", 3, 5, Duration.ofMinutes(1), NOW));
      assertFalse(store.tryAcquire("rate/alice", 3, 5, Duration.ofMinutes(1), NOW));
      assertTrue(
          store.tryAcquire("rate/alice", 2, 5, Duration.ofMinutes(1), NOW),
          "the refused cost must not consume budget");
      assertTrue(store.tryAcquire("rate/alice", 5, 5, Duration.ofMinutes(1), NOW.plusSeconds(60)));
    }
  }

  /**
   * Runs {@link DerbyLockProbe} in a separate JVM against {@code path}; returns exit code and
   * output.
   */
  private static String[] secondProcess(Path path) throws Exception {
    Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
    List<String> cmd =
        List.of(
            javaBin.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            "-Dderby.stream.error.file=" + path.resolveSibling("probe-derby.log"),
            DerbyLockProbe.class.getName(),
            path.toString());
    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    assertTrue(p.waitFor(120, TimeUnit.SECONDS), "probe JVM did not finish");
    return new String[] {Integer.toString(p.exitValue()), out};
  }

  @Test
  void aSecondProcessCannotOpenTheSameDatabaseWhileTheFirstHoldsIt() throws Exception {
    Path path = dir.resolve("aegis-state");
    try (DerbyStateStore owner = open()) {
      assertTrue(owner.putIfAbsent("nonce/1", "owner", NOW.plusSeconds(300)));
      String[] probe = secondProcess(path);
      assertEquals(
          "2",
          probe[0],
          "a second JVM must be refused while the first holds the lock: " + probe[1]);
      assertTrue(probe[1].contains("REFUSED"), probe[1]);
      // The first process is unaffected and still the only writer.
      assertFalse(owner.putIfAbsent("nonce/1", "other", NOW.plusSeconds(300)));
    }
    // Control: once the owner has shut the database down, another process may open it.
    String[] after = secondProcess(path);
    assertEquals("0", after[0], after[1]);
    assertTrue(after[1].contains("OPENED"), after[1]);
  }

  @Test
  void tryAcquirePreventsLongOverflowAtMaxValueBoundaries() throws Exception {
    Instant now = Instant.parse("2026-06-01T10:00:00Z");
    Duration hour = Duration.ofHours(1);

    try (DerbyStateStore store = open()) {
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
}
