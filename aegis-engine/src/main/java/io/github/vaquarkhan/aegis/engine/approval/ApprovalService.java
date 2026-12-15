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
package io.github.vaquarkhan.aegis.engine.approval;

import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.Action;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.Digests;
import io.github.vaquarkhan.aegis.engine.spi.ApprovalNotifier;
import io.github.vaquarkhan.aegis.engine.spi.AuditSink;
import io.github.vaquarkhan.aegis.engine.spi.StateStore;
import io.github.vaquarkhan.aegis.engine.util.LogSafe;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Step 4. Per-call human approval for write tools.
 *
 * <p>Flow: a write call without a token is denied with {@code APPROVAL_REQUIRED} and an approval
 * request id. An approver (a member of an approver group, and never the requester) approves the
 * request; the requester fetches the token and retries the SAME call.
 *
 * <p>What is bound. The token is bound to the caller and to the action binding: a digest over the
 * gateway name, tool, effective class, source, typed resources, canonical argument digest and the
 * pinned tool definition. An approval therefore cannot be replayed on another gateway that shares
 * the signing key, against another source, or after the tool definition it was granted for changed.
 * It expires and is single-use.
 *
 * <p>Informed approval. The request carries evidence for the human: the redacted, size-bounded
 * arguments and, when the call was dry run first, the redacted preview result. An approver decides
 * on what the call would do, not on a digest.
 *
 * <p>Who may approve. Members of a gateway-wide approver group may decide any request. A source can
 * also name its own approver groups; their members may see and decide requests for that source
 * only. A request for a source that nobody can approve for is never opened.
 *
 * <p>Separation of duties. An approver must be in an approver group, must not be a delegated
 * identity, and must not match the actor, the subject acted for, or any party in the delegation
 * chain. Names are compared after Unicode NFKC normalisation and case folding, so {@code Alice} and
 * {@code ALICE} (the same LDAP account) are treated as one person. The comparison errs towards
 * refusing: two different people whose names differ only in case cannot approve each other.
 *
 * <p>Accountability. With a journal configured, every decision is written to the audit journal
 * before it takes effect; if the journal cannot record it, the decision is refused. Refused
 * attempts (self-approval, a delegated approver, a non-approver) are journaled best-effort.
 *
 * <p>Verification ({@link #verify}) does not consume; the engine consumes the nonce only when every
 * control has passed ({@link #consume}), so a call that is later rate-limited does not burn the
 * approval. Consumption is an atomic put-if-absent, fixing the 0.1 get-then-remove race.
 */
public final class ApprovalService {

  public enum Status {
    PENDING,
    APPROVED,
    DENIED
  }

  private static final String REQ = "approval-req:";
  private static final String OPEN = "approval-open:";
  private static final String DECIDED = "approval-decided:";
  private static final String USED = "approval-used:";

  /** New approval requests one caller may open per hour. */
  public static final long MAX_NEW_REQUESTS_PER_HOUR = 100;

  private static final System.Logger LOG = System.getLogger(ApprovalService.class.getName());

  /** Longest an approval token may stay valid after the decision. */
  public static final Duration MAX_TOKEN_TTL = Duration.ofMinutes(15);

  /** Most pending requests one listing returns; a longer queue is reported as truncated. */
  public static final int MAX_LISTED = 500;

  /** Most request records one listing reads from the state store. */
  static final int SCAN_LIMIT = 5000;

  /**
   * How much longer a decided marker lives than the request. A decision that passed the expiry
   * check just before the request expired must still find the earlier decision's marker.
   */
  static final Duration MARKER_MARGIN = Duration.ofMinutes(5);

  private final SignedTokens tokens;
  private final StateStore store;
  private final Set<String> approverGroups;
  private final Map<String, Set<String>> approverGroupsBySource;
  private final Duration requestTtl;
  private final Duration tokenTtl;
  private final Clock clock;
  private final AuditSink journal;
  private final String gatewayName;
  private volatile boolean promoteOnRetry;
  private volatile ApprovalNotifier notifier;
  private final SecureRandom random = new SecureRandom();

  /**
   * Approval without a decision journal (unit tests and embedding hosts that journal elsewhere).
   */
  public ApprovalService(
      byte[] signingKey,
      StateStore store,
      Set<String> approverGroups,
      Duration requestTtl,
      Duration tokenTtl,
      Clock clock) {
    this(signingKey, store, approverGroups, requestTtl, tokenTtl, clock, null, "");
  }

  /**
   * @param signingKey null means approval is not configured: every write call is then denied
   *     (fail-closed) with a reason telling the operator what is missing
   * @param journal audit journal for decisions; null disables decision journaling
   * @param gatewayName recorded on journal entries
   */
  public ApprovalService(
      byte[] signingKey,
      StateStore store,
      Set<String> approverGroups,
      Duration requestTtl,
      Duration tokenTtl,
      Clock clock,
      AuditSink journal,
      String gatewayName) {
    this(
        signingKey,
        store,
        approverGroups,
        Map.of(),
        requestTtl,
        tokenTtl,
        clock,
        journal,
        gatewayName);
  }

  /**
   * @param approverGroups groups whose members may decide a request for any source
   * @param approverGroupsBySource source id to the groups whose members may decide requests for
   *     that source only, in addition to {@code approverGroups}. This is how one project's
   *     committee approves that project's actions and nobody else's: a caller who is only in a
   *     source's groups cannot see or decide a request for another source.
   */
  public ApprovalService(
      byte[] signingKey,
      StateStore store,
      Set<String> approverGroups,
      Map<String, Set<String>> approverGroupsBySource,
      Duration requestTtl,
      Duration tokenTtl,
      Clock clock,
      AuditSink journal,
      String gatewayName) {
    this.tokens = signingKey == null ? null : new SignedTokens("aat1", signingKey);
    this.store = store;
    this.approverGroups = approverGroups == null ? Set.of() : Set.copyOf(approverGroups);
    Map<String, Set<String>> bySource = new LinkedHashMap<>();
    if (approverGroupsBySource != null) {
      for (Map.Entry<String, Set<String>> e : approverGroupsBySource.entrySet()) {
        if (e.getKey() == null || e.getKey().isBlank()) {
          throw new IllegalArgumentException("approver groups need a source id");
        }
        if (e.getValue() == null || e.getValue().isEmpty()) {
          // An empty list would read as "this source has approvers" while naming none.
          throw new IllegalArgumentException(
              "approver groups for source '" + e.getKey() + "' must not be empty");
        }
        bySource.put(e.getKey(), Set.copyOf(e.getValue()));
      }
    }
    this.approverGroupsBySource = Map.copyOf(bySource);
    this.requestTtl = requestTtl;
    if (tokenTtl == null
        || tokenTtl.isZero()
        || tokenTtl.isNegative()
        || tokenTtl.compareTo(MAX_TOKEN_TTL) > 0) {
      // The approver's group membership is checked when they decide, not when the token is spent.
      // The
      // token's lifetime is therefore the window in which a since-removed approver's decision still
      // counts, so it is capped.
      throw new IllegalArgumentException(
          "approval token TTL must be between 1 second and "
              + MAX_TOKEN_TTL.toMinutes()
              + " minutes (an approval is spent promptly or re-requested)");
    }
    this.tokenTtl = tokenTtl;
    this.clock = clock;
    this.journal = journal;
    this.gatewayName = gatewayName == null ? "" : gatewayName;
  }

  public boolean configured() {
    return tokens != null && (!approverGroups.isEmpty() || !approverGroupsBySource.isEmpty());
  }

  /**
   * True when somebody could approve a request for {@code sourceId}: the signing key is present and
   * either a gateway-wide approver group or a group for that source is configured. A source nobody
   * can approve for is treated as "approval not configured", so its write calls are denied with
   * that reason instead of opening a request that could never be decided.
   */
  public boolean configuredFor(String sourceId) {
    return tokens != null
        && (!approverGroups.isEmpty()
            || (sourceId != null && approverGroupsBySource.containsKey(sourceId)));
  }

  /** True when the caller is in a gateway-wide approver group or in any source's approver group. */
  public boolean isApprover(CallerIdentity caller) {
    if (caller.inAnyGroup(approverGroups)) {
      return true;
    }
    for (Set<String> groups : approverGroupsBySource.values()) {
      if (caller.inAnyGroup(groups)) {
        return true;
      }
    }
    return false;
  }

  /**
   * True when the caller's groups allow deciding a request for {@code sourceId}: a gateway-wide
   * approver group, or a group configured for exactly that source. Group membership only;
   * separation of duties and the non-delegation rule are checked by {@link #decide}.
   */
  public boolean mayDecide(CallerIdentity caller, String sourceId) {
    if (caller.inAnyGroup(approverGroups)) {
      return true;
    }
    Set<String> scoped = sourceId == null ? null : approverGroupsBySource.get(sourceId);
    return scoped != null && caller.inAnyGroup(scoped);
  }

  /**
   * Identity key used for separation-of-duties comparisons: NFKC-normalised, trimmed, case-folded.
   * Deliberately coarser than {@link CallerIdentity#principalKey()}, so that visually or
   * case-different spellings of one account cannot pass as two people.
   */
  public static String identityKey(String name) {
    if (name == null) {
      return "";
    }
    return Normalizer.normalize(name, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
  }

  /** Result of verifying a presented token. */
  public record Check(boolean ok, String reason, String nonce, Instant expiresAt, String approver) {
    static Check fail(String reason) {
      return new Check(false, reason, null, null, null);
    }
  }

  /**
   * @param binding the action binding digest the engine computed for this exact call (see {@link
   *     Action#binding(String, String)})
   */
  public Check verify(CallerIdentity caller, Action action, String binding, String token) {
    if (!configured()) {
      return Check.fail(
          "approval is not configured (approval signing key and approver groups are required)");
    }
    Map<String, Object> p = tokens.verify(token);
    if (p == null) {
      return Check.fail("approval token is invalid");
    }
    Long exp = JsonValues.integral(p.get("exp"));
    Instant now = clock.instant();
    if (exp == null || now.getEpochSecond() > exp) {
      return Check.fail("approval token has expired");
    }
    if (!caller.principalKey().equals(p.get("caller"))) {
      return Check.fail("approval token was issued to a different caller");
    }
    if (!action.tool().equals(p.get("tool")) || !action.argsDigest().equals(p.get("digest"))) {
      return Check.fail("approval token was issued for a different action");
    }
    if (binding == null || !binding.equals(p.get("binding"))) {
      return Check.fail(
          "approval token was issued for a different gateway, source, resource set or tool definition");
    }
    String nonce = JsonValues.string(p, "nonce");
    if (nonce == null || store.get(USED + nonce).isPresent()) {
      return Check.fail("approval token has already been used");
    }
    return new Check(
        true, "approved", nonce, Instant.ofEpochSecond(exp), JsonValues.string(p, "approver"));
  }

  /** Atomically marks the token used. False when another request consumed it first. */
  public boolean consume(Check check, CallerIdentity caller, String binding) {
    boolean first =
        store.putIfAbsent(USED + check.nonce(), "1", check.expiresAt().plus(Duration.ofMinutes(5)));
    if (first) {
      // The next identical call needs a fresh approval, so close the dedupe index.
      store.take(OPEN + openId(caller, binding));
    } else if (store.get(USED + check.nonce()).isEmpty()) {
      // Not a replay: the store refused the write (full). Deny, but say what happened.
      throw new IllegalStateException("governance state store is full");
    }
    return first;
  }

  /**
   * What the engine knows about the call that opens a request, beyond the action itself.
   *
   * @param correlationId request id of the calling system for that call, or null
   * @param traceId trace id of that call, or null
   * @param resolvedResources the resources of the call that a resource lookup added, as the journal
   *     field of that name holds them. Each is also one of the action's resources.
   */
  public record RequestContext(
      String correlationId, String traceId, List<String> resolvedResources) {
    public static final RequestContext NONE = new RequestContext(null, null);

    public RequestContext {
      resolvedResources = resolvedResources == null ? List.of() : List.copyOf(resolvedResources);
    }

    /** A call none of whose resources came from a lookup. */
    public RequestContext(String correlationId, String traceId) {
      this(correlationId, traceId, List.of());
    }
  }

  /**
   * Opens (or returns the already-open) approval request for this caller and action. Deduplicated
   * while pending or approved-but-unused, so a retrying agent does not flood approvers.
   *
   * @param evidence what the approver is shown: {@code arguments} (redacted and bounded by the
   *     caller of this method) and optionally {@code preview} (the redacted dry-run result). A
   *     preview arriving for an already-pending request is added to it.
   */
  public Map<String, Object> request(
      CallerIdentity caller, Action action, String binding, Map<String, Object> evidence) {
    return request(caller, action, binding, evidence, RequestContext.NONE);
  }

  /**
   * As {@link #request(CallerIdentity, Action, String, Map)}, and records where the request came
   * from: the request id and trace id of the call that opened it are kept with the request and
   * written on every decision record, so one search of the journal for a request id finds the call
   * and its approval. A request that is reused by a later call keeps the ids of the call that
   * opened it.
   */
  public Map<String, Object> request(
      CallerIdentity caller,
      Action action,
      String binding,
      Map<String, Object> evidence,
      RequestContext context) {
    RequestContext origin = context == null ? RequestContext.NONE : context;
    String openKey = OPEN + openId(caller, binding);
    Optional<String> existing = store.get(openKey);
    if (existing.isPresent()) {
      Optional<Map<String, Object>> rec = load(existing.get());
      // A declined request, or an approval whose token expired unused, no longer stands for this
      // call: asking again opens a new request instead of returning one that can never promote.
      if (rec.isPresent()
          && !Status.DENIED.name().equals(rec.get().get("status"))
          && !tokenExpired(rec.get())) {
        Map<String, Object> r = rec.get();
        if (Status.PENDING.name().equals(r.get("status"))
            && evidence != null
            && evidence.containsKey("preview")
            && !(r.get("evidence") instanceof Map<?, ?> ev && ev.containsKey("preview"))
            // Not while a decision is being made: writing the record read above would undo it.
            && store.get(DECIDED + r.get("id")).isEmpty()) {
          Map<String, Object> merged = new LinkedHashMap<>(r);
          Map<String, Object> ev = new LinkedHashMap<>();
          if (r.get("evidence") instanceof Map<?, ?> old) {
            old.forEach((k, v) -> ev.put(String.valueOf(k), v));
          }
          ev.put("preview", evidence.get("preview"));
          merged.put("evidence", ev);
          Instant exp = Instant.parse((String) r.get("expiresAt"));
          store.put(REQ + r.get("id"), Json.write(merged), exp);
          return publicView(merged, false);
        }
        return publicView(r, false);
      }
    }
    Instant now = clock.instant();
    // Bound new requests per caller, so one caller cannot fill shared state with distinct
    // argument sets and starve everyone else's approvals.
    if (!store.tryAcquire(
        "approval-rate:" + caller.principalKey(),
        1,
        MAX_NEW_REQUESTS_PER_HOUR,
        Duration.ofHours(1),
        now)) {
      throw new ApprovalException(
          429, "too many new approval requests from this caller; retry later");
    }
    Instant exp = now.plus(requestTtl);
    String id = "apr_" + randomHex(16);
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("id", id);
    r.put("status", Status.PENDING.name());
    r.put("caller", caller.principalKey());
    r.put("actor", caller.actor());
    r.put("effectiveSubject", caller.effectiveSubject());
    r.put("issuer", caller.issuer());
    r.put("actorChain", caller.actorChain());
    r.put("tool", action.tool());
    r.put("toolClass", action.toolClass().name());
    r.put("source", action.sourceId());
    r.put("resources", action.resources());
    // Which of those resources a lookup read from the backend, so a reader can tell them from the
    // ones the call named. Only values that are already in resources are kept.
    List<String> lookedUp =
        origin.resolvedResources().stream().filter(action.resources()::contains).toList();
    if (!lookedUp.isEmpty()) {
      r.put("resolvedResources", lookedUp);
    }
    r.put("argsDigest", action.argsDigest());
    r.put("binding", binding);
    if (origin.correlationId() != null) {
      r.put("correlationId", origin.correlationId());
    }
    if (origin.traceId() != null) {
      r.put("traceId", origin.traceId());
    }
    if (evidence != null && !evidence.isEmpty()) {
      r.put("evidence", new LinkedHashMap<>(evidence));
    }
    r.put("createdAt", now.toString());
    r.put("expiresAt", exp.toString());
    store.put(REQ + id, Json.write(r), exp);
    store.put(openKey, id, exp);
    tell(ApprovalNotifier.REQUESTED, r);
    return publicView(r, false);
  }

  /** Approver decision. Returns the updated request (never the token). */
  public Map<String, Object> decide(String id, CallerIdentity approver, boolean approve) {
    if (!configured()) {
      throw new ApprovalException(503, "approval is not configured");
    }
    if (!isApprover(approver)) {
      throw refused(id, approver, approve, 403, "caller is not in an approver group");
    }
    // Approvals are a human decision: a delegated caller (an agent acting for someone, or an
    // identity-asserted subject) may not approve at all.
    if (!approver.actorChain().isEmpty()
        || !identityKey(approver.actor()).equals(identityKey(approver.effectiveSubject()))) {
      throw refused(
          id, approver, approve, 403, "approvals must be made by a non-delegated identity");
    }
    Map<String, Object> r =
        load(id)
            .orElseThrow(() -> new ApprovalException(404, "approval request not found or expired"));
    // An approver for one source has no say over another source's requests. The answer is the
    // same 404 an unknown id gets, so such a caller cannot probe which request ids exist.
    if (!mayDecide(approver, sourceOf(r))) {
      // The journal records the real reason; the caller is told nothing about the request.
      refused(id, approver, approve, 403, "caller is not an approver for this source");
      throw new ApprovalException(404, "approval request not found or expired");
    }
    // Separation of duties across every identity involved in the request: the actor, the subject
    // acted for, and each party in the delegation chain.
    Set<String> requesterIds = new HashSet<>();
    requesterIds.add(identityKey(String.valueOf(r.get("actor"))));
    requesterIds.add(identityKey(String.valueOf(r.get("effectiveSubject"))));
    if (r.get("actorChain") instanceof List<?> chain) {
      for (Object o : chain) {
        requesterIds.add(identityKey(String.valueOf(o)));
      }
    }
    if (requesterIds.contains(identityKey(approver.actor()))
        || approver.principalKey().equals(r.get("caller"))) {
      throw refused(
          id,
          approver,
          approve,
          403,
          "separation of duties: a requester cannot approve their own request");
    }
    Instant now = clock.instant();
    Instant reqExp = Instant.parse((String) r.get("expiresAt"));
    if (now.isAfter(reqExp)) {
      throw new ApprovalException(410, "approval request has expired");
    }
    String verdict = approve ? Status.APPROVED.name() : Status.DENIED.name();
    // Markers outlive the request, so a decision that passed the expiry check above cannot
    // replace an earlier one as the request expires.
    if (!store.putIfAbsent(DECIDED + id, verdict, reqExp.plus(MARKER_MARGIN))) {
      throw new ApprovalException(409, "approval request was already decided");
    }
    // The decision is journaled before it takes effect: no token exists yet, so undoing the
    // decided-marker on a journal failure leaves nothing usable behind.
    if (journal != null) {
      try {
        journal.append(decisionRecord("APPROVAL_DECISION", id, r, approver, verdict, null));
      } catch (Exception e) {
        store.take(DECIDED + id);
        LOG.log(
            System.Logger.Level.ERROR,
            "audit journal unavailable; approval decision " + LogSafe.token(id) + " refused",
            e);
        throw new ApprovalException(
            503, "the audit journal could not record this decision, so it was not made");
      }
    }
    // The request may have gained a preview or a receipt since it was read above.
    Map<String, Object> updated = new LinkedHashMap<>(load(id).orElse(r));
    updated.put("decidedBy", approver.actor());
    updated.put("decidedAt", now.toString());
    if (approve) {
      Instant tokenExp = now.plus(tokenTtl);
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("rid", id);
      payload.put("caller", r.get("caller"));
      payload.put("tool", r.get("tool"));
      payload.put("digest", r.get("argsDigest"));
      payload.put("binding", r.get("binding"));
      payload.put("exp", tokenExp.getEpochSecond());
      payload.put("nonce", randomHex(16));
      payload.put("approver", approver.actor());
      updated.put("status", Status.APPROVED.name());
      updated.put("token", tokens.sign(payload));
      updated.put("tokenExpiresAt", tokenExp.toString());
    } else {
      updated.put("status", Status.DENIED.name());
    }
    putDecided(id, updated, reqExp.isAfter(now.plus(tokenTtl)) ? reqExp : now.plus(tokenTtl));
    tell(ApprovalNotifier.DECIDED, updated);
    return publicView(
        updated, false); // the token is fetched by the requester, never handed to the approver
  }

  /**
   * Stores a decided request and makes sure the decision stays stored. A preview or a kept receipt
   * that the requester's call was writing at the same moment replaces the whole record, and would
   * leave a decided request looking pending with nobody able to decide it again. The record is read
   * back and written once more when that happened. Without a compare-and-set in the state store
   * this narrows the interleaving; it cannot exclude it.
   */
  private void putDecided(String id, Map<String, Object> decided, Instant expiresAt) {
    String json = Json.write(decided);
    store.put(REQ + id, json, expiresAt);
    Optional<Map<String, Object>> stored = load(id);
    if (stored.isPresent() && !decided.get("status").equals(stored.get().get("status"))) {
      store.put(REQ + id, json, expiresAt);
    }
  }

  /** Requester or approver view of one request; the token is shown only to the requester. */
  public Map<String, Object> get(String id, CallerIdentity viewer) {
    Map<String, Object> r =
        load(id)
            .orElseThrow(() -> new ApprovalException(404, "approval request not found or expired"));
    boolean requester = viewer.principalKey().equals(r.get("caller"));
    if (!requester && !mayDecide(viewer, sourceOf(r))) {
      throw new ApprovalException(404, "approval request not found or expired");
    }
    return publicView(r, requester);
  }

  /** Every pending request the caller's groups allow them to decide. */
  public List<Map<String, Object>> pending(CallerIdentity approver) {
    return pending(approver, null).requests();
  }

  /**
   * One listing of pending requests.
   *
   * @param requests oldest first, at most {@link #MAX_LISTED}
   * @param truncated true when more pending requests exist than were returned
   */
  public record Pending(List<Map<String, Object>> requests, boolean truncated) {
    public Pending {
      requests = List.copyOf(requests);
    }
  }

  /**
   * The pending requests the caller may decide, optionally for one source. This is the read a
   * portal makes for one project's queue.
   *
   * <p>Only requests the caller's groups cover are returned: a member of a gateway-wide approver
   * group sees every source, a member of only a source's groups sees that source. Asking for a
   * source the caller cannot approve for is refused, not answered with an empty list, so a missing
   * group is visible to whoever configures the portal.
   *
   * @param sourceId restrict the listing to this source; null lists every source the caller covers
   */
  public Pending pending(CallerIdentity approver, String sourceId) {
    if (!isApprover(approver)) {
      throw new ApprovalException(403, "caller is not in an approver group");
    }
    if (sourceId != null && !mayDecide(approver, sourceId)) {
      throw new ApprovalException(403, "caller is not an approver for this source");
    }
    Map<String, String> scanned = store.scan(REQ, SCAN_LIMIT);
    List<Map<String, Object>> matched = new ArrayList<>();
    for (String v : scanned.values()) {
      Map<String, Object> r = Json.parseObject(v);
      if (!Status.PENDING.name().equals(r.get("status"))) {
        continue;
      }
      String source = sourceOf(r);
      if (sourceId != null && !sourceId.equals(source)) {
        continue;
      }
      if (mayDecide(approver, source)) {
        matched.add(publicView(r, false));
      }
    }
    // Oldest first, so the request that has waited longest is at the top of a queue. The id breaks
    // ties, which keeps two listings of the same state identical.
    matched.sort(
        Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("createdAt")))
            .thenComparing(r -> String.valueOf(r.get("id"))));
    boolean truncated = scanned.size() >= SCAN_LIMIT || matched.size() > MAX_LISTED;
    return new Pending(
        matched.size() > MAX_LISTED ? matched.subList(0, MAX_LISTED) : matched, truncated);
  }

  private static String sourceOf(Map<String, Object> request) {
    return request.get("source") instanceof String s ? s : null;
  }

  /** Journals a refused decision attempt (best effort) and returns the exception to throw. */
  private ApprovalException refused(
      String id, CallerIdentity approver, boolean approve, int status, String reason) {
    if (journal != null) {
      Map<String, Object> r = load(id).orElse(Map.of());
      try {
        journal.append(
            decisionRecord(
                "APPROVAL_REFUSED",
                id,
                r,
                approver,
                approve ? Status.APPROVED.name() : Status.DENIED.name(),
                reason));
      } catch (Exception e) {
        LOG.log(
            System.Logger.Level.ERROR,
            "audit journal unavailable for refused approval attempt on " + LogSafe.token(id),
            e);
      }
    }
    return new ApprovalException(status, reason);
  }

  private Map<String, Object> decisionRecord(
      String event,
      String id,
      Map<String, Object> r,
      CallerIdentity approver,
      String verdict,
      String reason) {
    Map<String, Object> rec = new LinkedHashMap<>();
    rec.put("ts", clock.instant().toString());
    rec.put("gateway", gatewayName);
    rec.put("event", event);
    rec.put("approvalRequestId", id == null ? "" : id);
    rec.put("approver", approver.actor());
    if (!approver.actor().equals(approver.effectiveSubject())) {
      // A delegated attempt (always refused): name who the client claimed to act for as well.
      rec.put("approverSubject", approver.effectiveSubject());
    }
    rec.put("approverIssuer", approver.issuer());
    rec.put("approverAuthMethod", approver.authMethod());
    rec.put("decision", verdict);
    for (String k :
        List.of(
            "actor",
            "effectiveSubject",
            "issuer",
            "actorChain",
            "tool",
            "toolClass",
            "source",
            "resources",
            "argsDigest",
            "binding",
            "correlationId",
            "traceId")) {
      if (r.containsKey(k)) {
        rec.put(
            k.equals("actor") ? "requester" : k.equals("issuer") ? "requesterIssuer" : k, r.get(k));
      }
    }
    if (reason != null) {
      rec.put("reason", reason);
    }
    return rec;
  }

  private Optional<Map<String, Object>> load(String id) {
    if (id == null || !id.matches("apr_[0-9a-f]{32}")) {
      return Optional.empty();
    }
    return store.get(REQ + id).map(Json::parseObject);
  }

  private static Map<String, Object> publicView(Map<String, Object> r, boolean includeToken) {
    Map<String, Object> v = new LinkedHashMap<>(r);
    v.remove("caller");
    // Kept by the gateway for the repeated call; never shown, not even to the requester.
    v.remove("receipt");
    if (!includeToken) {
      v.remove("token");
    }
    return v;
  }

  /**
   * The dry-run receipt the gateway kept with this caller's open request for exactly this action
   * (see {@link #attachReceipt}), if any. The caller of this method must still verify it.
   */
  public Optional<String> storedReceipt(CallerIdentity caller, String binding) {
    Optional<String> id = store.get(OPEN + openId(caller, binding));
    if (id.isEmpty()) {
      return Optional.empty();
    }
    Optional<Map<String, Object>> rec = load(id.get());
    if (rec.isEmpty()
        || !caller.principalKey().equals(rec.get().get("caller"))
        || !(rec.get().get("receipt") instanceof String receipt)) {
      return Optional.empty();
    }
    // A declined request no longer stands for the call, so its preview does not either: the next
    // request gets a preview of its own.
    Object status = rec.get().get("status");
    if (!Status.PENDING.name().equals(status) && !Status.APPROVED.name().equals(status)) {
      return Optional.empty();
    }
    return Optional.of(receipt);
  }

  /**
   * The kept receipt for running a call with {@code token}: present only when this caller's open
   * request for exactly this action is approved and {@code token} is the token that approval
   * issued. A token from an earlier request therefore never runs the call on the preview of a later
   * request, which no approver has decided on. The caller of this method must still verify the
   * receipt.
   */
  public Optional<String> approvedReceipt(CallerIdentity caller, String binding, String token) {
    if (token == null) {
      return Optional.empty();
    }
    Optional<String> id = store.get(OPEN + openId(caller, binding));
    if (id.isEmpty()) {
      return Optional.empty();
    }
    Optional<Map<String, Object>> rec = load(id.get());
    if (rec.isEmpty()
        || !Status.APPROVED.name().equals(rec.get().get("status"))
        || !caller.principalKey().equals(rec.get().get("caller"))
        || !(rec.get().get("token") instanceof String issued)
        || !Digests.constantTimeEquals(issued, token)
        || !(rec.get().get("receipt") instanceof String receipt)) {
      return Optional.empty();
    }
    return Optional.of(receipt);
  }

  /**
   * Keeps a dry-run receipt the gateway produced itself with this caller's pending request for
   * exactly this action, so that the repeated call does not have to present it. A request that is
   * no longer pending is left alone: a preview made after the decision is one no approver saw.
   *
   * @return true when the receipt was stored
   */
  public boolean attachReceipt(CallerIdentity caller, String binding, String receipt) {
    Optional<String> id = store.get(OPEN + openId(caller, binding));
    if (id.isEmpty() || receipt == null) {
      return false;
    }
    Optional<Map<String, Object>> rec = load(id.get());
    if (rec.isEmpty()
        || !Status.PENDING.name().equals(rec.get().get("status"))
        || !caller.principalKey().equals(rec.get().get("caller"))) {
      return false;
    }
    if (store.get(DECIDED + id.get()).isPresent()) {
      // A decision is being made: writing the record read above would put it back to pending.
      return false;
    }
    Map<String, Object> updated = new LinkedHashMap<>(rec.get());
    updated.put("receipt", receipt);
    updated.put("receiptOrigin", "gateway");
    store.put(
        REQ + id.get(), Json.write(updated), Instant.parse((String) updated.get("expiresAt")));
    return true;
  }

  /**
   * Stops this caller's open request from standing for the action any longer, so that the next
   * identical call opens a new request. The request itself is not changed.
   */
  public void abandon(CallerIdentity caller, String binding) {
    store.take(OPEN + openId(caller, binding));
  }

  /**
   * Turns promote-on-retry on or off (off by default). Set once by the host, before any call.
   *
   * <p>With it on, the requester does not have to fetch the approval token and present it: when the
   * same caller repeats the same call and its request has been approved, the engine uses the stored
   * token itself. Nothing about the approval changes. The token is still bound to that caller and
   * that exact action, still expires, is still single use and is still consumed only when every
   * other control has passed. It is for callers that cannot reach the admin API to collect a token,
   * such as an agent behind a model gateway.
   */
  public ApprovalService promoteOnRetry(boolean on) {
    this.promoteOnRetry = on;
    return this;
  }

  /**
   * Sets who is told when a request opens and when it is decided (nobody by default). Set once by
   * the host, before any call. A notifier that throws is logged and ignored.
   */
  public ApprovalService notifier(ApprovalNotifier n) {
    this.notifier = n;
    return this;
  }

  /** Tells the notifier, if there is one. Never throws, and never carries evidence or a token. */
  private void tell(String event, Map<String, Object> request) {
    ApprovalNotifier n = notifier;
    if (n == null) {
      return;
    }
    try {
      Map<String, Object> e = new LinkedHashMap<>();
      e.put("event", event);
      e.put("gateway", gatewayName);
      e.put("ts", clock.instant().toString());
      // Unique per event, so a receiver can refuse a replay and recognise a repeated delivery.
      e.put("deliveryId", "ntf_" + randomHex(16));
      e.put("approvalRequestId", request.get("id"));
      for (String k :
          List.of(
              "status",
              "source",
              "tool",
              "toolClass",
              "resources",
              "effectiveSubject",
              "createdAt",
              "expiresAt",
              "correlationId",
              "decidedBy",
              "decidedAt")) {
        if (request.get(k) != null) {
          e.put(k, request.get(k));
        }
      }
      e.put("requester", request.get("actor"));
      n.notify(e);
    } catch (RuntimeException ex) {
      LOG.log(System.Logger.Level.WARNING, "approval notifier failed for " + event, ex);
    }
  }

  /** True when the requester's repeat of an approved call uses the stored token. */
  public boolean promotesOnRetry() {
    return promoteOnRetry;
  }

  /**
   * The stored token of this caller's approved, still open request for exactly this action, when
   * promote-on-retry is on. Empty in every other case. The caller must still pass {@link #verify}.
   */
  public Optional<String> approvedToken(CallerIdentity caller, String binding) {
    if (!promoteOnRetry || tokens == null) {
      return Optional.empty();
    }
    Optional<String> id = store.get(OPEN + openId(caller, binding));
    if (id.isEmpty()) {
      return Optional.empty();
    }
    Optional<Map<String, Object>> rec = load(id.get());
    if (rec.isEmpty()
        || !Status.APPROVED.name().equals(rec.get().get("status"))
        || !caller.principalKey().equals(rec.get().get("caller"))
        || !(rec.get().get("token") instanceof String token)) {
      return Optional.empty();
    }
    return Optional.of(token);
  }

  /** True for an approved request whose token lifetime has passed. */
  private boolean tokenExpired(Map<String, Object> request) {
    return Status.APPROVED.name().equals(request.get("status"))
        && request.get("tokenExpiresAt") instanceof String exp
        && clock.instant().isAfter(Instant.parse(exp));
  }

  private static String openId(CallerIdentity caller, String binding) {
    return Digests.sha256Hex(
        Json.canonical(List.of(caller.principalKey(), binding == null ? "" : binding)));
  }

  private String randomHex(int bytes) {
    byte[] b = new byte[bytes];
    random.nextBytes(b);
    return HexFormat.of().formatHex(b);
  }

  /** Approval API error with an HTTP-style status for hosts to map. */
  public static final class ApprovalException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int status;

    public ApprovalException(int status, String message) {
      super(message);
      this.status = status;
    }

    public int status() {
      return status;
    }
  }
}
