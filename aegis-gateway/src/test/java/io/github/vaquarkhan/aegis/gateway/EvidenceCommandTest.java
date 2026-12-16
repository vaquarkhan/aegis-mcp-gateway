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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.engine.audit.AuditCheckpointPolicy;
import io.github.vaquarkhan.aegis.engine.audit.HashChainFileAuditSink;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonLimits;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What an evidence bundle may claim: it holds only records that were verified, it says which check
 * was made, and a journal or checkpoint failure produces no bundle.
 */
class EvidenceCommandTest {

  private static final String REQUEST = "req-7f3a";

  @TempDir Path dir;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private int run(String... args) throws Exception {
    out.reset();
    err.reset();
    return EvidenceCommand.run(
        args,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private static Map<String, Object> record(String event, String correlationId, String tool) {
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("event", event);
    if (correlationId != null) {
      r.put("correlationId", correlationId);
    }
    r.put("tool", tool);
    return r;
  }

  /** Six records, three of them for {@link #REQUEST}; a checkpoint after every record. */
  private Path journalWithCheckpoints(Path checkpoints) throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink sink =
        new HashChainFileAuditSink(
            journal,
            false,
            new AuditCheckpointPolicy(checkpoints, 1, Duration.ZERO, Clock.systemUTC()))) {
      sink.append(record("DECISION", "another-request", "list_things"));
      sink.append(record("DECISION", REQUEST, "delete_thing"));
      sink.append(record("ALLOW_INTENT", REQUEST, "delete_thing"));
      sink.append(record("DECISION", "another-request", "list_things"));
      sink.append(record("DECISION", null, "list_things"));
      sink.append(record("EXECUTION_RESULT", REQUEST, "delete_thing"));
    }
    return journal;
  }

  private static Map<String, Object> journalOf(Path bundle) throws Exception {
    return JsonValues.object(Json.parseObject(Files.readString(bundle)), "journal");
  }

  @Test
  void theBundleSaysWhichCheckWasMade() throws Exception {
    Path checkpoints = dir.resolve("checkpoints.jsonl");
    Path journal = journalWithCheckpoints(checkpoints);

    Path chainOnly = dir.resolve("chain.json");
    assertEquals(
        Main.OK,
        run(REQUEST, "--audit", journal.toString(), "--out", chainOnly.toString()),
        err.toString(StandardCharsets.UTF_8));
    Map<String, Object> info = journalOf(chainOnly);
    assertEquals("chain", info.get("verified"), "no checkpoints given: the chain, and only that");
    assertTrue(String.valueOf(info.get("verifiedMeans")).contains("no checkpoints were given"));
    assertFalse(info.containsKey("checkpoints"));
    assertEquals(6L, info.get("records"));
    assertTrue(out.toString(StandardCharsets.UTF_8).contains("verified=chain"));

    Path anchored = dir.resolve("anchored.json");
    assertEquals(
        Main.OK,
        run(
            REQUEST,
            "--audit",
            journal.toString(),
            "--checkpoints",
            checkpoints.toString(),
            "--out",
            anchored.toString()),
        err.toString(StandardCharsets.UTF_8));
    info = journalOf(anchored);
    assertEquals("chain+checkpoints", info.get("verified"));
    Map<String, Object> cp = JsonValues.object(info, "checkpoints");
    assertEquals("checkpoints.jsonl", cp.get("file"));
    assertEquals(6L, cp.get("checkpointedRecord"));
    Map<String, Object> doc = Json.parseObject(Files.readString(anchored));
    assertEquals(3, JsonValues.asList(doc.get("records")).size());
    assertEquals(2L, doc.get("bundleVersion"));
  }

  @Test
  void aJournalCutShortIsCaughtOnlyWithCheckpointsAndThenNoBundleIsWritten() throws Exception {
    Path checkpoints = dir.resolve("checkpoints.jsonl");
    Path journal = journalWithCheckpoints(checkpoints);
    // Somebody with write access removes the last record, the result of the destructive call.
    List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
    Files.write(journal, lines.subList(0, lines.size() - 1), StandardCharsets.UTF_8);

    // The chain of what is left is intact, so the chain check alone passes, and the bundle says
    // that the chain is all that was checked.
    Path chainOnly = dir.resolve("chain.json");
    assertEquals(
        Main.OK, run(REQUEST, "--audit", journal.toString(), "--out", chainOnly.toString()));
    assertEquals("chain", journalOf(chainOnly).get("verified"));

    Path anchored = dir.resolve("anchored.json");
    assertEquals(
        Main.BROKEN,
        run(
            REQUEST,
            "--audit",
            journal.toString(),
            "--checkpoints",
            checkpoints.toString(),
            "--out",
            anchored.toString()));
    assertFalse(Files.exists(anchored), "a checkpoint failure writes no bundle");
    String report = err.toString(StandardCharsets.UTF_8);
    assertTrue(report.contains("truncated or replaced"), report);
    assertTrue(report.contains("no evidence bundle was written"), report);

    // A checkpoint file that is not there is a usage error, not a silent chain-only bundle.
    assertEquals(
        Main.USAGE,
        run(
            REQUEST,
            "--audit",
            journal.toString(),
            "--checkpoints",
            dir.resolve("missing.jsonl").toString()));
  }

  @Test
  void aRecordAsLargeAsTheJournalAcceptsDoesNotStopTheCommand() throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    // Larger than a request may be, smaller than the journal's own limit for one record.
    String large = "x".repeat(JsonLimits.DEFAULT.maxBytes() + 4096);
    try (HashChainFileAuditSink sink = new HashChainFileAuditSink(journal, false)) {
      Map<String, Object> big = record("DECISION", "another-request", "list_things");
      big.put("arguments", Map.of("blob", large));
      sink.append(big);
      sink.append(record("DECISION", REQUEST, "delete_thing"));
    }
    Path bundle = dir.resolve("bundle.json");
    assertEquals(
        Main.OK,
        run(REQUEST, "--audit", journal.toString(), "--out", bundle.toString()),
        err.toString(StandardCharsets.UTF_8));
    assertEquals(2L, journalOf(bundle).get("records"));

    // The same holds for a line of another system's log.
    Path external = dir.resolve("prompts.jsonl");
    Files.writeString(
        external,
        Json.write(Map.of("request_id", REQUEST, "prompt", large))
            + "\n"
            + "not json\n"
            + Json.write(Map.of("request_id", "another-request"))
            + "\n");
    assertEquals(
        Main.OK,
        run(
            REQUEST,
            "--audit",
            journal.toString(),
            "--external",
            external.toString(),
            "--external-field",
            "request_id",
            "--out",
            bundle.toString()));
    Map<String, Object> ext =
        JsonValues.object(
            Json.parseObject(Files.readAllBytes(bundle), JsonLimits.AUDIT), "external");
    assertEquals(1, JsonValues.asList(ext.get("records")).size());

    // An external log that cannot be read is a usage error; the earlier bundle is not replaced.
    Path unreadable = dir.resolve("unreadable.json");
    assertEquals(
        Main.USAGE,
        run(
            REQUEST,
            "--audit",
            journal.toString(),
            "--external",
            dir.resolve("no-such-log").toString(),
            "--external-field",
            "request_id",
            "--out",
            unreadable.toString()));
    assertFalse(Files.exists(unreadable));
  }

  @Test
  void recordsAppendedWhileTheCommandRunsNeverReachTheBundleUnverified() throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    AtomicBoolean stop = new AtomicBoolean();
    List<Throwable> writerFailure = new ArrayList<>();
    try (HashChainFileAuditSink sink = new HashChainFileAuditSink(journal, false)) {
      sink.append(record("DECISION", REQUEST, "delete_thing"));
      Thread writer =
          new Thread(
              () -> {
                try {
                  while (!stop.get()) {
                    sink.append(record("EXECUTION_RESULT", REQUEST, "delete_thing"));
                    Thread.sleep(1); // keeps the journal small; the test does not depend on it
                  }
                } catch (Exception e) {
                  writerFailure.add(e);
                }
              },
              "journal-writer");
      writer.start();
      try {
        int bundles = 0;
        for (int attempt = 0; attempt < 400 && bundles < 25; attempt++) {
          Path bundle = dir.resolve("bundle-" + attempt + ".json");
          int code = run(REQUEST, "--audit", journal.toString(), "--out", bundle.toString());
          if (code == Main.BROKEN) {
            // The read ended inside a record that was being written: not verified, no bundle.
            assertFalse(Files.exists(bundle));
            continue;
          }
          assertEquals(Main.OK, code, err.toString(StandardCharsets.UTF_8));
          bundles++;
          Map<String, Object> doc = Json.parseObject(Files.readString(bundle));
          long verified = (Long) JsonValues.object(doc, "journal").get("records");
          List<Object> records = JsonValues.asList(doc.get("records"));
          // Every record of this journal belongs to the request, so the bundle must hold exactly
          // the records that were verified: none that was appended after the verified head.
          assertEquals(verified, records.size(), "records in the bundle and records verified");
          Object last = JsonValues.asObject(records.get(records.size() - 1)).get("hash");
          assertEquals(JsonValues.object(doc, "journal").get("head"), last);
          Files.delete(bundle);
        }
        assertTrue(bundles > 0, "at least one bundle was cut from the live journal");
      } finally {
        stop.set(true);
        writer.join(10_000);
      }
    }
    assertTrue(writerFailure.isEmpty(), writerFailure.toString());
  }

  @Test
  void theBundleHoldsTheCallAndApprovalRecordsAndTheSameHeadAsVerifyAudit() throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink sink = new HashChainFileAuditSink(journal, false)) {
      sink.append(record("DECISION", "another-request", "list_things"));
      Map<String, Object> held = record("DECISION", REQUEST, "delete_thing");
      held.put("approvalRequestId", "ar-7f3a");
      sink.append(held);
      Map<String, Object> approved = record("APPROVAL_DECISION", REQUEST, "delete_thing");
      approved.put("approvalRequestId", "ar-7f3a");
      approved.put("approver", "ops");
      sink.append(approved);
      sink.append(record("ALLOW_INTENT", REQUEST, "delete_thing"));
      sink.append(record("EXECUTION_RESULT", REQUEST, "delete_thing"));
    }
    Path bundle = dir.resolve("bundle.json");
    Run evidence =
        cli("--evidence", REQUEST, "--audit", journal.toString(), "--out", bundle.toString());
    assertEquals(Main.OK, evidence.code(), evidence.out() + evidence.err());
    Map<String, Object> doc = Json.parseObject(Files.readString(bundle));
    assertEquals(REQUEST, doc.get("requestId"));
    List<Object> records = JsonValues.asList(doc.get("records"));
    assertEquals(4, records.size());
    assertEquals("DECISION", JsonValues.asObject(records.get(0)).get("event"));
    assertEquals("APPROVAL_DECISION", JsonValues.asObject(records.get(1)).get("event"));
    assertEquals("ALLOW_INTENT", JsonValues.asObject(records.get(2)).get("event"));
    assertEquals("EXECUTION_RESULT", JsonValues.asObject(records.get(3)).get("event"));
    assertEquals(
        List.of("ar-7f3a"),
        JsonValues.asList(JsonValues.object(doc, "summary").get("approvalRequests")));
    Run verify = cli("--verify-audit", journal.toString());
    assertEquals(Main.OK, verify.code(), verify.out() + verify.err());
    String head = JsonValues.object(doc, "journal").get("head").toString();
    assertTrue(verify.out().contains("head=" + head), verify.out());
    assertEquals(head, JsonValues.asObject(records.get(records.size() - 1)).get("hash"));
    assertTrue(String.valueOf(doc.get("digest")).startsWith("sha256:"));
  }

  @Test
  void anUnknownRequestIdExitsNonZeroWithAClearMessage() throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink sink = new HashChainFileAuditSink(journal, false)) {
      sink.append(record("DECISION", REQUEST, "delete_thing"));
    }
    Run missing = cli("--evidence", "no-such-request", "--audit", journal.toString());
    assertEquals(EvidenceCommand.NOT_FOUND, missing.code(), missing.out() + missing.err());
    assertTrue(missing.err().contains("no record"), missing.err());
    assertTrue(missing.err().contains("no-such-request"), missing.err());
  }

  @Test
  void anEditedJournalReportsTheBreakAndWritesNoBundle() throws Exception {
    Path journal = dir.resolve("audit.jsonl");
    try (HashChainFileAuditSink sink = new HashChainFileAuditSink(journal, false)) {
      sink.append(record("DECISION", REQUEST, "delete_thing"));
      sink.append(record("EXECUTION_RESULT", REQUEST, "delete_thing"));
    }
    List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
    lines.set(0, lines.get(0).replace("delete_thing", "list_things"));
    Files.write(journal, lines, StandardCharsets.UTF_8);
    Path bundle = dir.resolve("none.json");
    Run broken =
        cli("--evidence", REQUEST, "--audit", journal.toString(), "--out", bundle.toString());
    assertEquals(Main.BROKEN, broken.code(), broken.out() + broken.err());
    assertTrue(broken.err().contains("BROKEN"), broken.err());
    assertFalse(Files.exists(bundle), "an edited journal writes no bundle");
  }

  private record Run(int code, String out, String err) {}

  private static Run cli(String... args) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        Main.run(
            args,
            new ByteArrayInputStream(new byte[0]),
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8),
            name -> null,
            false);
    return new Run(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }
}
