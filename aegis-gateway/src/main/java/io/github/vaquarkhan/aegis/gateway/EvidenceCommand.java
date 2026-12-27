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

import io.github.vaquarkhan.aegis.engine.audit.AuditChainVerifier;
import io.github.vaquarkhan.aegis.engine.audit.AuditCheckpointVerifier;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonLimits;
import io.github.vaquarkhan.aegis.engine.model.Digests;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * {@code --evidence <requestId> --audit <audit.jsonl> [--checkpoints <checkpoints.jsonl>]
 * [--external <file-or-dir> --external-field <name>] [--out <bundle.json>]}: everything the journal
 * holds about one request, as one JSON document to hand to a reviewer.
 *
 * <p>The request id is the one the calling system sent (journaled as {@code correlationId}). The
 * bundle holds, in journal order, every record of that request, the approval records linked to it,
 * what was verified about the journal with its head hash, and a digest of the bundle. Records are
 * copied as they are; nothing is interpreted or redacted beyond what the journal already holds.
 *
 * <p>The journal is read once. The records in the bundle are the ones the verifier handed over
 * during that read, so the bundle never holds a record that was not verified, and {@code
 * journal.records} and {@code journal.head} cover every record in it. Records appended while the
 * command runs are not part of the bundle.
 *
 * <p>What "verified" means is stated in the bundle. Without {@code --checkpoints} it is {@code
 * chain}: the records agree with each other, which does not show that the journal was not cut short
 * or regenerated. With {@code --checkpoints} it is {@code chain+checkpoints}: the journal also
 * holds every head that was exported to the checkpoint file.
 *
 * <p>{@code --external} adds records of another JSON-lines log (for example a model gateway's
 * prompt log) whose top-level field {@code --external-field} equals the request id. They are copied
 * through unchanged and marked as external: this command does not verify or interpret them.
 *
 * <p>Offline and read-only. Exit 0 with a bundle, 1 when the journal or its checkpoints do not
 * verify or cannot be read (no bundle is written), 2 for usage errors, 3 when no record carries the
 * request id.
 */
final class EvidenceCommand {

  /** Exit code when the journal verifies but holds nothing for the request id. */
  static final int NOT_FOUND = 3;

  private static final int MAX_EXTERNAL_RECORDS = 10_000;

  /** {@code journal.verified} when only the hash chain was checked. */
  static final String CHAIN = "chain";

  /** {@code journal.verified} when the exported checkpoint heads were checked as well. */
  static final String CHAIN_AND_CHECKPOINTS = "chain+checkpoints";

  private EvidenceCommand() {}

  static int run(String[] args, PrintStream out, PrintStream err) throws IOException {
    if (args.length == 0 || args[0].startsWith("--")) {
      return usage(err, "--evidence needs a request id");
    }
    String requestId = args[0];
    if (requestId.length() > 128 || !requestId.matches("[A-Za-z0-9._:-]+")) {
      return usage(err, "the request id must be a plain token of at most 128 characters");
    }
    String audit = null;
    String checkpoints = null;
    String externalSource = null;
    String externalField = null;
    String outFile = null;
    for (int i = 1; i < args.length; i++) {
      if (i + 1 >= args.length) {
        return usage(err, args[i] + " needs a value");
      }
      switch (args[i]) {
        case "--audit" -> audit = args[++i];
        case "--checkpoints" -> checkpoints = args[++i];
        case "--external" -> externalSource = args[++i];
        case "--external-field" -> externalField = args[++i];
        case "--out" -> outFile = args[++i];
        default -> {
          return usage(err, "unknown argument: " + args[i]);
        }
      }
    }
    if (audit == null) {
      return usage(err, "--audit <file> is required");
    }
    if ((externalSource == null) != (externalField == null)) {
      return usage(err, "--external and --external-field are used together");
    }
    Path journal = Path.of(audit);
    if (!Files.isRegularFile(journal)) {
      return usage(err, "not a file: " + audit);
    }

    Path checkpointFile = checkpoints == null ? null : Path.of(checkpoints);
    if (checkpointFile != null && !Files.isRegularFile(checkpointFile)) {
      return usage(err, "not a file: " + checkpoints);
    }

    // One read of the journal. The verifier hands over each record after it has checked it, and
    // only those records can reach the bundle, so the bundle is cut from exactly the bytes that
    // were verified. Records that can belong to the request are kept; the rest are let go, so the
    // whole journal is never held in memory.
    final String wanted = requestId;
    List<Map<String, Object>> all = new ArrayList<>();
    AuditChainVerifier.RecordVisitor keep =
        (seq, r) -> {
          if (wanted.equals(r.get("correlationId"))
              || r.get("approvalRequestId") instanceof String) {
            all.add(r);
          }
        };
    // A bundle cut from a journal that does not verify would look clean and not be.
    long verifiedRecords;
    String head;
    Map<String, Object> checkpointInfo = null;
    try {
      if (checkpointFile != null) {
        AuditCheckpointVerifier.Report report =
            AuditCheckpointVerifier.verify(journal, checkpointFile, null, keep);
        if (!report.ok()) {
          err.println(
              AuditCheckpointVerifier.describe(report) + "; no evidence bundle was written");
          return Main.BROKEN;
        }
        verifiedRecords = report.records();
        head = report.head();
        checkpointInfo = new LinkedHashMap<>();
        checkpointInfo.put("file", name(checkpointFile));
        checkpointInfo.put("lines", report.checkpoints());
        checkpointInfo.put("checkpointedRecord", report.checkpointSeq());
      } else {
        AuditChainVerifier.Report report = AuditChainVerifier.verify(journal, keep);
        if (!report.ok()) {
          err.println(
              "BROKEN records="
                  + report.records()
                  + " head="
                  + report.head()
                  + " error="
                  + report.error()
                  + "; no evidence bundle was written");
          return Main.BROKEN;
        }
        verifiedRecords = report.records();
        head = report.head();
      }
    } catch (IOException e) {
      // A journal or checkpoint file that cannot be read was not verified.
      err.println(
          "BROKEN error=the journal or its checkpoints could not be read ("
              + e.getClass().getSimpleName()
              + "); no evidence bundle was written");
      return Main.BROKEN;
    }
    String verified = checkpointFile == null ? CHAIN : CHAIN_AND_CHECKPOINTS;

    // First the records of the request itself, then whatever they point to: the approval requests
    // they opened or used, whoever acted on those and whenever.
    Set<String> approvalIds = new LinkedHashSet<>();
    for (Map<String, Object> r : all) {
      if (requestId.equals(r.get("correlationId"))) {
        if (r.get("approvalRequestId") instanceof String a && !a.isEmpty()) {
          approvalIds.add(a);
        }
      }
    }
    List<Map<String, Object>> records = new ArrayList<>();
    Map<String, Long> byEvent = new TreeMap<>();
    for (Map<String, Object> r : all) {
      boolean own = requestId.equals(r.get("correlationId"));
      boolean linked = r.get("approvalRequestId") instanceof String a && approvalIds.contains(a);
      if (own || linked) {
        records.add(r);
        byEvent.merge(String.valueOf(r.get("event")), 1L, Long::sum);
      }
    }
    if (records.isEmpty()) {
      err.println("no record in " + audit + " carries the request id " + requestId);
      return NOT_FOUND;
    }

    Map<String, Object> external;
    try {
      external =
          externalSource == null
              ? null
              : external(Path.of(externalSource), externalField, requestId);
    } catch (IOException e) {
      return usage(err, "--external could not be read: " + externalSource);
    }

    Map<String, Object> bundle = new LinkedHashMap<>();
    // Version 2: journal.verified names the check that was made instead of saying true.
    bundle.put("bundleVersion", 2L);
    bundle.put("requestId", requestId);
    Map<String, Object> journalInfo = new LinkedHashMap<>();
    journalInfo.put("file", name(journal));
    journalInfo.put("verified", verified);
    journalInfo.put(
        "verifiedMeans",
        checkpointFile == null
            ? "the hash chain of the journal is intact; no checkpoints were given, so a journal"
                + " that was cut short or regenerated would not have been detected"
            : "the hash chain of the journal is intact and the journal holds every head exported"
                + " to the checkpoint file");
    journalInfo.put("records", verifiedRecords);
    journalInfo.put("head", head);
    if (checkpointInfo != null) {
      journalInfo.put("checkpoints", checkpointInfo);
    }
    bundle.put("journal", journalInfo);
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("records", (long) records.size());
    summary.put("byEvent", byEvent);
    summary.put("approvalRequests", List.copyOf(approvalIds));
    bundle.put("summary", summary);
    bundle.put("records", records);
    if (external != null) {
      bundle.put("external", external);
    }
    bundle.put("digest", "sha256:" + Digests.sha256Hex(Json.canonical(bundle)));

    String json = Json.write(bundle);
    if (outFile != null) {
      Files.writeString(Path.of(outFile), json + "\n", StandardCharsets.UTF_8);
      out.println(
          "OK records="
              + records.size()
              + " journalHead="
              + head
              + " bundle="
              + outFile
              + " digest="
              + bundle.get("digest")
              + " verified="
              + verified);
    } else {
      out.println(json);
    }
    return Main.OK;
  }

  /** Records of another JSON-lines log whose {@code field} equals the request id, unchanged. */
  private static Map<String, Object> external(Path source, String field, String requestId)
      throws IOException {
    List<Path> files = new ArrayList<>();
    if (Files.isDirectory(source)) {
      try (Stream<Path> listed = Files.list(source)) {
        listed.filter(p -> name(p).endsWith(".jsonl")).sorted().forEach(files::add);
      }
    } else if (Files.isRegularFile(source)) {
      files.add(source);
    } else {
      throw new IOException("not a file or directory: " + source);
    }
    List<Object> matched = new ArrayList<>();
    boolean truncated = false;
    for (Path file : files) {
      try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
        String line;
        while (!truncated && (line = reader.readLine()) != null) {
          if (line.isBlank()) {
            continue;
          }
          Object parsed;
          try {
            parsed = Json.parse(line, JsonLimits.AUDIT);
          } catch (RuntimeException e) {
            continue; // not this command's log to judge; a line that is not JSON is skipped
          }
          if (parsed instanceof Map<?, ?> m && requestId.equals(m.get(field))) {
            if (matched.size() >= MAX_EXTERNAL_RECORDS) {
              truncated = true;
            } else {
              matched.add(parsed);
            }
          }
        }
      }
    }
    Map<String, Object> ext = new LinkedHashMap<>();
    ext.put("note", "copied unchanged from another system's log; not verified by Aegis");
    ext.put("source", name(source));
    ext.put("field", field);
    ext.put("records", matched);
    if (truncated) {
      ext.put("truncated", true);
    }
    return ext;
  }

  /** The last element of a path; a root has none, so the path itself stands in. */
  private static String name(Path path) {
    Path last = path.getFileName();
    return last == null ? path.toString() : last.toString();
  }

  private static int usage(PrintStream err, String problem) {
    err.println(problem);
    err.println(
        "usage: --evidence <requestId> --audit <audit.jsonl> [--checkpoints <checkpoints.jsonl>]"
            + " [--external <file-or-dir> --external-field <name>] [--out <bundle.json>]");
    return Main.USAGE;
  }
}
