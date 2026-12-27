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
package io.github.vaquarkhan.aegis.engine.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HashChainFileAuditSinkTest {

  @TempDir Path dir;

  @Test
  void chainSurvivesRestartAndVerifies() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "a"));
      s.append(Map.of("event", "EXECUTION_RESULT", "tool", "a"));
    }
    String headBefore;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      headBefore = s.head();
      AuditChainVerifier.Report r = s.verify();
      assertTrue(r.ok(), r.error());
      assertEquals(2, r.records());
      s.append(Map.of("event", "DECISION", "tool", "c"));
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(3, r.records());
    assertFalse(headBefore.equals(r.head()));
  }

  @Test
  void aSecondWriterInTheSameProcessIsRefusedAndTheChainStaysIntact() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink first = new HashChainFileAuditSink(f, false)) {
      first.append(Map.of("event", "ALLOW_INTENT", "tool", "a"));
      IOException e = assertThrows(IOException.class, () -> new HashChainFileAuditSink(f, false));
      assertTrue(e.getMessage().contains("already open for writing"), e.getMessage());
      first.append(Map.of("event", "EXECUTION_RESULT", "tool", "a"));
    }
    // Once the first writer closed, a new one continues the same chain.
    try (HashChainFileAuditSink second = new HashChainFileAuditSink(f, false)) {
      second.append(Map.of("event", "DECISION", "tool", "b"));
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(3, r.records());
  }

  @Test
  void editingOrDeletingARecordIsDetected() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, false)) {
      for (int i = 0; i < 4; i++) {
        s.append(
            Map.of("event", "DECISION", "n", (long) i, "outcome", "DENIED:POLICY_DENIED:step3"));
      }
    }
    List<String> lines = Files.readAllLines(f);
    List<String> edited = new ArrayList<>(lines);
    edited.set(1, lines.get(1).replace("DENIED:POLICY_DENIED:step3", "ALLOWED"));
    Path g = dir.resolve("edited.jsonl");
    Files.write(g, edited);
    assertFalse(AuditChainVerifier.verify(g).ok());

    List<String> deleted = new ArrayList<>(lines);
    deleted.remove(2);
    Path h = dir.resolve("deleted.jsonl");
    Files.write(h, deleted);
    assertFalse(AuditChainVerifier.verify(h).ok());
  }

  @Test
  void tornLastRecordRefusesToContinueTheChain() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, false)) {
      s.append(Map.of("event", "DECISION"));
    }
    Files.write(
        f, "{\"event\":\"ALLOW_IN".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
    assertThrows(IOException.class, () -> new HashChainFileAuditSink(f, false));
  }

  @Test
  void recordLargerThanTheLegacyTailScanSurvivesRestartAndVerification() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    String payload = "x".repeat((1 << 20) + 4096);
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      s.append(Map.of("event", "ALLOW_INTENT", "payload", payload));
    }
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      assertTrue(s.verify().ok(), "a complete bounded record must not deny restart");
      assertEquals(1, s.verify().records());
    }
  }

  @Test
  void oversizedRecordIsRefusedBeforeItCanPoisonRestartRecovery() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, false)) {
      s.append(Map.of("event", "ALLOW_INTENT"));
      String head = s.head();
      assertThrows(
          IOException.class,
          () -> s.append(Map.of("event", "EXECUTION_RESULT", "payload", "x".repeat(8 << 20))));
      assertEquals(head, s.head(), "a refused record must not advance the chain head");
    }
    AuditChainVerifier.Report report = AuditChainVerifier.verify(f);
    assertTrue(report.ok(), report.error());
    assertEquals(1, report.records());
  }

  @Test
  void liveVerificationUsesTheCommittedPrefixNotAConcurrentPartialRecord() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, false)) {
      s.append(Map.of("event", "ALLOW_INTENT"));
      Files.write(
          f,
          "{\"event\":\"EXECUTION_RESULT".getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.APPEND);
      AuditChainVerifier.Report report = s.verify();
      assertTrue(report.ok(), report.error());
      assertEquals(1, report.records());
    }
  }

  /**
   * Issue #175 / S7: a failure between the write and fsync means append throws, so the engine never
   * executes. The chain must not advance the committed prefix past an undurable record.
   */
  @Test
  void aCrashBetweenAppendAndFsyncDoesNotReturnAndLeavesTheChainUnadvanced() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "warm"));
      String head = s.head();
      int forces = s.forceCount();
      s.forceHook(
          () -> {
            throw new IOException("simulated crash before fsync");
          });
      IOException denied =
          assertThrows(
              IOException.class, () -> s.append(Map.of("event", "ALLOW_INTENT", "tool", "held")));
      assertTrue(denied.getMessage().contains("simulated crash") || denied.getCause() != null);
      assertEquals(head, s.head(), "failed fsync must not publish a new chain head to callers");
      assertEquals(forces, s.forceCount(), "force must not count as successful");
      // Live verify still sees only the warm record: committedBytes did not advance.
      AuditChainVerifier.Report live = s.verify();
      assertTrue(live.ok(), live.error());
      assertEquals(1, live.records());
      s.forceHook(null);
      // A later append can recover: retry force and continue the chain.
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "retry"));
      assertEquals(2, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
  }

  /**
   * Issue #175: concurrent appends with fsync share forces. Eight writers must not pay eight
   * fsyncs; the chain still verifies.
   *
   * <p>Callers share a force when they queue for the writer lock while another force runs: the next
   * leader gathers them. The first force is held until the other seven writers are queued, so the
   * grouping does not depend on how long a force takes on the disk under the test. On a file system
   * where a force costs nothing (tmpfs) writers released together would otherwise not overlap at
   * all, and each would rightly force alone.
   */
  @Test
  void concurrentAppendsShareOneFsyncGroupAndTheChainStillVerifies() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    int writers = 8;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      CountDownLatch firstForceReached = new CountDownLatch(1);
      holdTheFirstForceUntilQueued(s, writers - 1, firstForceReached, false);
      CountDownLatch done = new CountDownLatch(writers);
      AtomicInteger failures = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(writers);
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < writers; i++) {
        int n = i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    s.append(Map.of("event", "ALLOW_INTENT", "n", (long) n));
                  } catch (Exception e) {
                    failures.incrementAndGet();
                  } finally {
                    done.countDown();
                  }
                }));
        if (i == 0) {
          // The other writers start once the first holds the writer lock inside its force.
          assertTrue(
              firstForceReached.await(10, TimeUnit.SECONDS), "the first writer never forced");
        }
      }
      assertTrue(done.await(30, TimeUnit.SECONDS));
      pool.shutdown();
      s.forceHook(null);
      assertEquals(0, failures.get());
      for (Future<?> fut : futures) {
        fut.get(1, TimeUnit.SECONDS);
      }
      assertTrue(s.gatherCount() >= 1, "overlapping callers must have opened a window");
      assertTrue(
          s.forceCount() < writers,
          "group commit should coalesce forces; got " + s.forceCount() + " for " + writers);
      assertTrue(s.forceCount() >= 1);
      assertEquals(0, s.inFlight());
      assertTrue(s.verify().ok());
      assertEquals(writers, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(writers, r.records());
  }

  /**
   * Issue #175 / S7 fail-closed under concurrency: when a shared force fails while several
   * appenders are in the group, every caller must be denied — none may hang or return on an
   * undurable write — and a later append must recover.
   */
  @Test
  void aForceFailureWithConcurrentWaitersDeniesEveryCallerAndRecovers() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    int writers = 6;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "warm"));
      String durableHead = s.head();
      int forcesBefore = s.forceCount();

      // Every force fails while the hook is installed.
      s.forceHook(
          () -> {
            throw new IOException("simulated fsync failure");
          });

      CyclicBarrier ready = new CyclicBarrier(writers);
      CountDownLatch done = new CountDownLatch(writers);
      AtomicInteger denied = new AtomicInteger();
      AtomicInteger wronglyReturned = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(writers);
      for (int i = 0; i < writers; i++) {
        int n = i;
        pool.submit(
            () -> {
              try {
                ready.await(5, TimeUnit.SECONDS);
                s.append(Map.of("event", "ALLOW_INTENT", "n", (long) n));
                wronglyReturned.incrementAndGet(); // must not reach: the write was not durable
              } catch (IOException expected) {
                denied.incrementAndGet();
              } catch (Exception ignored) {
                // barrier timeout etc. — counted as neither denied nor wrongly returned
              } finally {
                done.countDown();
              }
            });
      }
      // No caller may hang on a failed concurrent fsync: all must finish quickly (fail closed).
      assertTrue(done.await(15, TimeUnit.SECONDS), "a caller hung on a failed concurrent fsync");
      pool.shutdownNow();
      assertEquals(0, wronglyReturned.get(), "no caller may return on an undurable write");
      assertEquals(writers, denied.get(), "every caller in a failed group must be denied");

      // Nothing undurable was published; only the warm record is committed.
      assertEquals(durableHead, s.head(), "failed forces must not advance the chain head");
      AuditChainVerifier.Report live = s.verify();
      assertTrue(live.ok(), live.error());
      assertEquals(1, live.records());

      // Recovery: once fsync works again, a new append succeeds and the chain extends.
      s.forceHook(null);
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "recovered"));
      assertTrue(s.forceCount() > forcesBefore);
      assertEquals(2, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(2, r.records());
  }

  /**
   * A journal with a single caller has nobody to gather: every record is forced at once. Before
   * this was so, every record of a single caller waited out the gather window before its fsync.
   */
  @Test
  void aLoneCallerForcesAtOnceAndOpensNoGatherWindow() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    int records = 20;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      for (int i = 0; i < records; i++) {
        s.append(Map.of("event", "ALLOW_INTENT", "n", (long) i));
      }
      assertEquals(0, s.gatherCount(), "a single caller must not open a gather window");
      assertEquals(records, s.forceCount(), "every record of a lone caller has its own force");
      assertEquals(0, s.inFlight());
      assertEquals(records, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(records, r.records());
  }

  /**
   * The window is tied to overlap, not switched on for good: after callers have overlapped, a
   * caller that is alone again pays the window for at most GATHER_MEMORY_FORCES more forces and
   * then forces at once.
   */
  @Test
  void theGatherWindowClosesAgainOnceCallersStopOverlapping() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    int writers = 4;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      CountDownLatch firstForceReached = new CountDownLatch(1);
      holdTheFirstForceUntilQueued(s, writers - 1, firstForceReached, false);
      CountDownLatch done = new CountDownLatch(writers);
      AtomicInteger failures = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(writers);
      Runnable writer =
          () -> {
            try {
              s.append(Map.of("event", "ALLOW_INTENT"));
            } catch (Exception e) {
              failures.incrementAndGet();
            } finally {
              done.countDown();
            }
          };
      pool.submit(writer);
      assertTrue(firstForceReached.await(10, TimeUnit.SECONDS), "the first writer never forced");
      for (int i = 1; i < writers; i++) {
        pool.submit(writer);
      }
      assertTrue(done.await(30, TimeUnit.SECONDS), "a writer hung");
      pool.shutdown();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
      s.forceHook(null);
      assertEquals(0, failures.get());
      assertEquals(0, s.inFlight());
      assertTrue(s.gatherCount() >= 1, "overlapping callers must have opened a window");

      // Alone again: whatever is still owed is used up by this many forces at the latest.
      int afterOverlap = s.gatherCount();
      for (int i = 0; i < HashChainFileAuditSink.GATHER_MEMORY_FORCES; i++) {
        s.append(Map.of("event", "ALLOW_INTENT", "phase", "drain"));
      }
      int drained = s.gatherCount();
      assertTrue(
          drained - afterOverlap <= HashChainFileAuditSink.GATHER_MEMORY_FORCES,
          "a lone caller pays at most GATHER_MEMORY_FORCES windows after an overlap");
      for (int i = 0; i < 10; i++) {
        s.append(Map.of("event", "ALLOW_INTENT", "phase", "alone"));
      }
      assertEquals(drained, s.gatherCount(), "a caller that stays alone opens no further window");
      assertEquals(
          writers + HashChainFileAuditSink.GATHER_MEMORY_FORCES + 10, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
  }

  /**
   * Fail closed with the shorter path: callers that queued behind a force that succeeded, and then
   * meet forces that fail, are all denied, whether they led a group, joined one or forced alone.
   * None returns on an undurable record and none hangs.
   */
  @Test
  void aFailedForceDeniesEveryCallerThatQueuedBehindASuccessfulOne() throws Exception {
    Path f = dir.resolve("audit.jsonl");
    int writers = 7;
    try (HashChainFileAuditSink s = new HashChainFileAuditSink(f, true)) {
      CountDownLatch firstForceReached = new CountDownLatch(1);
      holdTheFirstForceUntilQueued(s, writers - 1, firstForceReached, true);
      CountDownLatch done = new CountDownLatch(writers);
      AtomicInteger returned = new AtomicInteger();
      AtomicInteger denied = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(writers);
      Runnable writer =
          () -> {
            try {
              s.append(Map.of("event", "ALLOW_INTENT"));
              returned.incrementAndGet();
            } catch (IOException expected) {
              denied.incrementAndGet();
            } finally {
              done.countDown();
            }
          };
      pool.submit(writer);
      assertTrue(firstForceReached.await(10, TimeUnit.SECONDS), "the first writer did not force");
      for (int i = 1; i < writers; i++) {
        pool.submit(writer);
      }
      assertTrue(done.await(15, TimeUnit.SECONDS), "a caller hung on a failed force");
      pool.shutdownNow();
      assertEquals(1, returned.get(), "only the record whose force succeeded may return");
      assertEquals(writers - 1, denied.get(), "every caller behind a failed force is denied");
      AuditChainVerifier.Report live = s.verify();
      assertTrue(live.ok(), live.error());
      assertEquals(1, live.records(), "nothing undurable is published");

      s.forceHook(null);
      s.append(Map.of("event", "ALLOW_INTENT", "tool", "recovered"));
      assertEquals(2, s.verify().records());
    }
    AuditChainVerifier.Report r = AuditChainVerifier.verify(f);
    assertTrue(r.ok(), r.error());
    assertEquals(2, r.records());
  }

  /**
   * Installs a force hook that holds the first force, with the writer lock taken, until {@code
   * queued} other callers are inside {@code append} and waiting for that lock. Later forces pass,
   * or fail when {@code failLater} is set.
   */
  private static void holdTheFirstForceUntilQueued(
      HashChainFileAuditSink s, int queued, CountDownLatch firstForceReached, boolean failLater) {
    AtomicInteger forces = new AtomicInteger();
    s.forceHook(
        () -> {
          if (forces.getAndIncrement() > 0) {
            if (failLater) {
              throw new IOException("simulated fsync failure");
            }
            return;
          }
          firstForceReached.countDown();
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
          // inFlight counts this caller, which holds the writer lock, and those waiting for it.
          while (s.inFlight() < queued + 1) {
            if (System.nanoTime() > deadline) {
              throw new IOException(
                  "only " + (s.inFlight() - 1) + " of " + queued + " callers queued");
            }
            Thread.onSpinWait();
          }
        });
  }
}
