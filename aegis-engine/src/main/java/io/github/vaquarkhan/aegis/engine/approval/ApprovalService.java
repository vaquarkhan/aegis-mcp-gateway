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
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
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
import java.util.Collections;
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
    DENIED,
    /** Answered with a time-boxed grant instead of a single approval. */
    GRANTED
  }

  private static final String REQ = "approval-req:";
  private static final String OPEN = "approval-open:";
  private static final String DECIDED = "approval-decided:";
  private static final String USED = "approval-used:";
  private static final String VOTE = "approval-vote:";
  private static final String VOTE_CLAIM = "approval-vote-claim:";
  private static final String GRANT = "approval-grant:";
  private static final String GRANT_ID = "approval-grant-id:";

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
   * How much longer a single-use marker (a decision or a vote) lives than what it guards. A
   * decision that passed the expiry check just before the request expired must still find the
   * earlier decision's marker.
   */
  static final Duration MARKER_MARGIN = Duration.ofMinutes(5);

  /** Retries when compare-and-set loses to a concurrent writer of the same key. */
  private static final int CAS_ATTEMPTS = 32;

  /** Largest quorum a class or source may ask for. */
  public static final int MAX_QUORUM = 10;

  /** Longest a grant may last, whatever the configuration says. */
  public static final Duration MAX_GRANT_TTL = Duration.ofHours(24);

  /** Most uses one grant may allow, whatever the configuration says. */
  public static final int MAX_GRANT_USES = 100;

  // Why a request cannot be answered with a grant. The grant route refuses with these texts and
  // the request view reports the same ones, so a client reads one wording in both places.
  private static final String GRANTS_OFF = "approval grants are not enabled on this gateway";
  private static final String NOT_GRANTABLE = "this request cannot be answered with a grant";
  private static final String GRANT_WITH_QUORUM =
      "a request that needs a quorum cannot be answered with a grant";
  private static final String GRANT_WITHOUT_RESOURCE =
      "a grant needs a call that names a resource; this one does not";

  private static String grantClassRefused(ToolClass cls) {
    return "grants are not allowed for " + cls + " calls";
  }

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

  /** Base URL of the reference approver console; null when notifications carry no deep links. */
  private volatile String consoleUrl;

  private volatile Map<ToolClass, Integer> quorum = Map.of();
  private volatile Map<String, Map<ToolClass, Integer>> quorumBySource = Map.of();
  private volatile GrantSettings grants;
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
    // Upper case then lower case is the closest the JDK has to Unicode case folding: it also
    // joins spellings that lower case alone keeps apart (a sharp s and "SS", a final and a
    // medial sigma). The result is normalised again because case mapping can undo NFKC.
    String folded =
        Normalizer.normalize(name, Normalizer.Form.NFKC)
            .strip()
            .toUpperCase(Locale.ROOT)
            .toLowerCase(Locale.ROOT);
    return Normalizer.normalize(folded, Normalizer.Form.NFKC);
  }

  /**
   * The identity keys of everyone an identity stands for: the actor, the subject acted for and each
   * party in the delegation chain, each as {@link #identityKey} gives it. Every separation of
   * duties comparison is made between two such sets, so no comparison can use a weaker
   * normalisation or leave a party out.
   */
  public static Set<String> identityKeys(
      String actor, String effectiveSubject, List<?> actorChain) {
    Set<String> keys = new HashSet<>();
    keys.add(identityKey(actor));
    keys.add(identityKey(effectiveSubject));
    if (actorChain != null) {
      for (Object party : actorChain) {
        keys.add(identityKey(String.valueOf(party)));
      }
    }
    return keys;
  }

  /** As {@link #identityKeys(String, String, List)}, for a caller. */
  public static Set<String> identityKeys(CallerIdentity caller) {
    return identityKeys(caller.actor(), caller.effectiveSubject(), caller.actorChain());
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
      store.take(OPEN + openId(caller.principalKey(), binding));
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
   * @param grantScope digest over the gateway, tool, class, source, resources and tool definition,
   *     without the arguments: what a grant made from this request covers. Null when the call names
   *     no resource, because such a grant would cover every use of the tool.
   * @param resolvedResources the resources of the call that a resource lookup added, as the journal
   *     field of that name holds them. Each is also one of the action's resources.
   */
  public record RequestContext(
      String correlationId, String traceId, String grantScope, List<String> resolvedResources) {
    public static final RequestContext NONE = new RequestContext(null, null, null);

    public RequestContext {
      resolvedResources = resolvedResources == null ? List.of() : List.copyOf(resolvedResources);
    }

    /** A call none of whose resources came from a lookup. */
    public RequestContext(String correlationId, String traceId, String grantScope) {
      this(correlationId, traceId, grantScope, List.of());
    }
  }

  /**
   * A live grant that covers a call.
   *
   * @param grantId id of the grant
   * @param approver who granted it
   * @param maxUses uses the grant allows in total
   * @param expiresAt when it ends
   */
  public record GrantUse(String grantId, String approver, long maxUses, Instant expiresAt) {}

  /**
   * The live grant for this caller and scope that still has a use left, if any. Verification only:
   * the use is taken by {@link #useGrant} when every other control has passed.
   */
  public Optional<GrantUse> grantFor(CallerIdentity caller, Action action, String grantScope) {
    GrantSettings settings = grants;
    if (settings == null || tokens == null || grantScope == null) {
      return Optional.empty();
    }
    Optional<String> stored = store.get(GRANT + grantKey(caller.principalKey(), grantScope));
    if (stored.isEmpty()) {
      return Optional.empty();
    }
    Map<String, Object> g = Json.parseObject(stored.get());
    Long maxUses = JsonValues.integral(g.get("maxUses"));
    if (!caller.principalKey().equals(g.get("caller"))
        || !action.tool().equals(g.get("tool"))
        || !grantScope.equals(g.get("scope"))
        || !settings.classes().contains(action.toolClass())
        || maxUses == null
        || !(g.get("id") instanceof String id)
        || !(g.get("expiresAt") instanceof String exp)) {
      return Optional.empty();
    }
    Instant expiresAt = Instant.parse(exp);
    if (!clock.instant().isBefore(expiresAt)) {
      // A grant ends at its end time: a call at that instant is not covered.
      return Optional.empty();
    }
    long used = grantUses(g);
    if (used >= maxUses) {
      return Optional.empty();
    }
    return Optional.of(new GrantUse(id, String.valueOf(g.get("approver")), maxUses, expiresAt));
  }

  /**
   * Takes one use of the grant and checks the grant in the same operation: a use is given only
   * while the grant is in force (not ended, not revoked, not replaced) and a use is left.
   *
   * <p>One compare-and-set on the grant record decides who gets a use: the stored {@code uses}
   * count advances only when the grant is still present with the value just read. A use that would
   * land at or after the end time, or after a revocation, is refused although {@link #grantFor}
   * passed a moment earlier. A refused use that already advanced the count stays advanced: the
   * error is towards fewer uses, never more.
   *
   * @return the number of this use (1 for the first), or 0 when the grant covers no further call
   */
  public int useGrant(GrantUse grant) {
    if (!clock.instant().isBefore(grant.expiresAt())) {
      return 0;
    }
    Optional<String> key = store.get(GRANT_ID + grant.grantId());
    if (key.isEmpty()) {
      return 0;
    }
    String grantKey = GRANT + key.get();
    for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
      Optional<String> raw = store.get(grantKey);
      if (raw.isEmpty()) {
        return 0;
      }
      Map<String, Object> g = Json.parseObject(raw.get());
      if (!grant.grantId().equals(g.get("id"))
          || !(g.get("expiresAt") instanceof String exp)
          || JsonValues.integral(g.get("maxUses")) == null) {
        return 0;
      }
      Instant expiresAt = Instant.parse(exp);
      if (!clock.instant().isBefore(expiresAt)) {
        return 0;
      }
      long maxUses = JsonValues.integral(g.get("maxUses"));
      long used = grantUses(g);
      if (used >= maxUses || used >= grant.maxUses()) {
        return 0;
      }
      long next = used + 1;
      Map<String, Object> updated = new LinkedHashMap<>(g);
      updated.put("uses", next);
      if (store.compareAndSet(grantKey, raw.get(), Json.write(updated), expiresAt)) {
        // Expiry or revoke between the CAS and this check still refuses the call; the count stays.
        return clock.instant().isBefore(expiresAt) && loadGrant(grant.grantId()) != null
            ? (int) next
            : 0;
      }
    }
    return 0;
  }

  private static long grantUses(Map<String, Object> g) {
    Long used = JsonValues.integral(g.get("uses"));
    return used == null ? 0L : used;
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
    String openKey = OPEN + openId(caller.principalKey(), binding);
    Optional<String> existing = store.get(openKey);
    if (existing.isPresent()) {
      Optional<Map<String, Object>> rec = load(existing.get());
      // A declined request, a request answered with a grant, or an approval whose token expired
      // unused no longer stands for this call: asking again opens a new request instead of
      // returning one that can never promote.
      if (rec.isPresent()
          && !Status.DENIED.name().equals(rec.get().get("status"))
          && !Status.GRANTED.name().equals(rec.get().get("status"))
          && !tokenExpired(rec.get())) {
        Map<String, Object> r = rec.get();
        if (Status.PENDING.name().equals(r.get("status"))
            && evidence != null
            && evidence.containsKey("preview")
            && !(r.get("evidence") instanceof Map<?, ?> ev && ev.containsKey("preview"))) {
          Optional<String> raw = store.get(REQ + r.get("id"));
          if (raw.isPresent()) {
            Map<String, Object> current = Json.parseObject(raw.get());
            if (Status.PENDING.name().equals(current.get("status"))
                && !(current.get("evidence") instanceof Map<?, ?> curEv
                    && curEv.containsKey("preview"))) {
              Map<String, Object> merged = new LinkedHashMap<>(current);
              Map<String, Object> ev = new LinkedHashMap<>();
              if (current.get("evidence") instanceof Map<?, ?> old) {
                old.forEach((k, v) -> ev.put(String.valueOf(k), v));
              }
              ev.put("preview", evidence.get("preview"));
              merged.put("evidence", ev);
              Instant exp = Instant.parse((String) current.get("expiresAt"));
              // Compare-and-set: a decision that landed after the read keeps the decided record.
              if (store.compareAndSet(REQ + r.get("id"), raw.get(), Json.write(merged), exp)) {
                return view(merged, false);
              }
            }
          }
          return view(load(existing.get()).orElse(r), false);
        }
        return view(r, false);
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
    if (origin.grantScope() != null) {
      r.put("grantScope", origin.grantScope());
    }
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
    return view(r, false);
  }

  /**
   * The checks every decision passes, whatever it decides: the caller is an approver, is not a
   * delegated identity, may decide for the request's source, is not the requester, and the request
   * has not expired. Refusals are journaled.
   *
   * @return the stored request
   */
  private Map<String, Object> authorised(String id, CallerIdentity approver, boolean approve) {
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
    Set<String> requesterIds =
        identityKeys(
            String.valueOf(r.get("actor")),
            String.valueOf(r.get("effectiveSubject")),
            r.get("actorChain") instanceof List<?> chain ? chain : List.of());
    if (!Collections.disjoint(requesterIds, identityKeys(approver))
        || approver.principalKey().equals(r.get("caller"))) {
      throw refused(
          id,
          approver,
          approve,
          403,
          "separation of duties: a requester cannot approve their own request");
    }
    if (clock.instant().isAfter(Instant.parse((String) r.get("expiresAt")))) {
      throw new ApprovalException(410, "approval request has expired");
    }
    return r;
  }

  /**
   * Answers a request with a grant: the same caller may repeat calls to the same tool on the same
   * resources until the grant ends or its uses are spent. The arguments other than the resources
   * may differ between uses. Every rule of {@link #decide} applies to the approver, and a grant is
   * refused for a class the configuration does not allow, for a request that needs a quorum, and
   * for a call that names no resource.
   *
   * @return the updated request, with the grant's id, expiry and uses
   */
  public Map<String, Object> grant(
      String id, CallerIdentity approver, long ttlSeconds, long maxUses) {
    GrantSettings settings = grants;
    if (settings == null) {
      throw new ApprovalException(409, GRANTS_OFF);
    }
    Map<String, Object> r = authorised(id, approver, true);
    ToolClass cls;
    try {
      cls = ToolClass.valueOf(String.valueOf(r.get("toolClass")));
    } catch (IllegalArgumentException e) {
      throw new ApprovalException(409, NOT_GRANTABLE);
    }
    if (!settings.classes().contains(cls)) {
      throw refused(id, approver, true, 409, grantClassRefused(cls));
    }
    if (approvalsNeeded(r) > 1) {
      throw refused(id, approver, true, 409, GRANT_WITH_QUORUM);
    }
    if (!(r.get("grantScope") instanceof String scope)
        || !(r.get("resources") instanceof List<?> resources)
        || resources.isEmpty()) {
      throw refused(id, approver, true, 409, GRANT_WITHOUT_RESOURCE);
    }
    if (ttlSeconds < 1 || ttlSeconds > settings.maxTtl().toSeconds()) {
      throw new ApprovalException(
          400, "ttlSeconds must be between 1 and " + settings.maxTtl().toSeconds());
    }
    if (maxUses < 1 || maxUses > settings.maxUses()) {
      throw new ApprovalException(400, "maxUses must be between 1 and " + settings.maxUses());
    }
    Instant now = clock.instant();
    Instant reqExp = Instant.parse((String) r.get("expiresAt"));
    if (!store.putIfAbsent(DECIDED + id, Status.GRANTED.name(), reqExp.plus(MARKER_MARGIN))) {
      throw new ApprovalException(409, "approval request was already decided");
    }
    String grantId = "grt_" + randomHex(16);
    Instant grantExp = now.plusSeconds(ttlSeconds);
    Map<String, Object> record =
        decisionRecord("APPROVAL_DECISION", id, r, approver, Status.GRANTED.name(), null);
    record.put("grantId", grantId);
    record.put("grantExpiresAt", grantExp.toString());
    record.put("grantMaxUses", maxUses);
    journalOrUndo(id, record, () -> store.take(DECIDED + id));

    String callerKey = String.valueOf(r.get("caller"));
    String key = grantKey(callerKey, scope);
    Map<String, Object> g = new LinkedHashMap<>();
    g.put("id", grantId);
    g.put("caller", callerKey);
    for (String k :
        List.of("actor", "effectiveSubject", "tool", "toolClass", "source", "resources")) {
      g.put(k, r.get(k));
    }
    g.put("scope", scope);
    g.put("approver", approver.actor());
    g.put("approvalRequestId", id);
    if (r.get("correlationId") != null) {
      g.put("correlationId", r.get("correlationId"));
    }
    g.put("createdAt", now.toString());
    g.put("expiresAt", grantExp.toString());
    g.put("maxUses", maxUses);
    g.put("uses", 0L);
    store.put(GRANT + key, Json.write(g), grantExp);
    store.put(GRANT_ID + grantId, key, grantExp);

    Map<String, Object> updated = new LinkedHashMap<>(r);
    updated.put("status", Status.GRANTED.name());
    updated.put("decidedBy", approver.actor());
    updated.put("decidedAt", now.toString());
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("id", grantId);
    summary.put("expiresAt", grantExp.toString());
    summary.put("maxUses", maxUses);
    updated.put("grant", summary);
    putDecided(id, updated, reqExp.isAfter(grantExp) ? reqExp : grantExp);
    // The request no longer stands for the call: the grant does, and when it ends the next call
    // opens a new request.
    store.take(OPEN + openId(callerKey, String.valueOf(r.get("binding"))));
    tell(ApprovalNotifier.DECIDED, updated);
    return view(updated, false);
  }

  /**
   * Ends a grant before its time. Any approver for the grant's source may do it, and it is
   * journaled before it takes effect.
   */
  public Map<String, Object> revokeGrant(String grantId, CallerIdentity approver) {
    if (!configured()) {
      throw new ApprovalException(503, "approval is not configured");
    }
    if (!isApprover(approver)) {
      throw new ApprovalException(403, "caller is not in an approver group");
    }
    if (!approver.actorChain().isEmpty()
        || !identityKey(approver.actor()).equals(identityKey(approver.effectiveSubject()))) {
      throw new ApprovalException(403, "a grant must be revoked by a non-delegated identity");
    }
    Map<String, Object> g = loadGrant(grantId);
    if (g == null || !mayDecide(approver, sourceOf(g))) {
      throw new ApprovalException(404, "grant not found or no longer in force");
    }
    Map<String, Object> rec = new LinkedHashMap<>();
    rec.put("ts", clock.instant().toString());
    rec.put("gateway", gatewayName);
    rec.put("event", "GRANT_REVOKED");
    rec.put("grantId", grantId);
    rec.put("approver", approver.actor());
    rec.put("approverIssuer", approver.issuer());
    rec.put("approverAuthMethod", approver.authMethod());
    for (String k :
        List.of("effectiveSubject", "tool", "toolClass", "source", "resources", "correlationId")) {
      if (g.get(k) != null) {
        rec.put(k, g.get(k));
      }
    }
    rec.put("requester", g.get("actor"));
    rec.put("approvalRequestId", g.get("approvalRequestId"));
    journalOrUndo(grantId, rec, () -> {});
    store.take(GRANT + grantKey(String.valueOf(g.get("caller")), String.valueOf(g.get("scope"))));
    store.take(GRANT_ID + grantId);
    Map<String, Object> out = grantView(g);
    out.put("status", "REVOKED");
    out.put("revokedBy", approver.actor());
    return out;
  }

  /** The grants in force that the caller may revoke, optionally for one source, oldest first. */
  public List<Map<String, Object>> grantsInForce(CallerIdentity approver, String sourceId) {
    if (!isApprover(approver)) {
      throw new ApprovalException(403, "caller is not in an approver group");
    }
    if (sourceId != null && !mayDecide(approver, sourceId)) {
      throw new ApprovalException(403, "caller is not an approver for this source");
    }
    List<Map<String, Object>> out = new ArrayList<>();
    Instant now = clock.instant();
    for (String v : store.scan(GRANT, SCAN_LIMIT).values()) {
      Map<String, Object> g = Json.parseObject(v);
      String source = sourceOf(g);
      if (sourceId != null && !sourceId.equals(source)) {
        continue;
      }
      if (!mayDecide(approver, source)
          || !(g.get("expiresAt") instanceof String exp)
          || now.isAfter(Instant.parse(exp))) {
        continue;
      }
      out.add(grantView(g));
    }
    out.sort(
        Comparator.comparing((Map<String, Object> g) -> String.valueOf(g.get("createdAt")))
            .thenComparing(g -> String.valueOf(g.get("id"))));
    return out.size() > MAX_LISTED ? out.subList(0, MAX_LISTED) : out;
  }

  private Map<String, Object> loadGrant(String grantId) {
    if (grantId == null || !grantId.matches("grt_[0-9a-f]{32}")) {
      return null;
    }
    Optional<String> key = store.get(GRANT_ID + grantId);
    if (key.isEmpty()) {
      return null;
    }
    Optional<String> stored = store.get(GRANT + key.get());
    if (stored.isEmpty()) {
      return null;
    }
    Map<String, Object> g = Json.parseObject(stored.get());
    // A newer grant for the same caller and scope replaces an older one under the same key.
    return grantId.equals(g.get("id")) ? g : null;
  }

  private Map<String, Object> grantView(Map<String, Object> g) {
    Map<String, Object> v = new LinkedHashMap<>(g);
    v.remove("caller");
    v.remove("scope");
    v.put("uses", grantUses(g));
    return v;
  }

  private static String grantKey(String callerKey, String scope) {
    return Digests.sha256Hex(Json.canonical(List.of(callerKey, scope)));
  }

  /**
   * Approver decision. Returns the updated request (never the token).
   *
   * <p>With a quorum configured for the request's class, an approval is one of several: the request
   * stays pending until that many different approvers have approved, and each approval is journaled
   * with the count so far. One decline closes the request whatever the quorum.
   */
  public Map<String, Object> decide(String id, CallerIdentity approver, boolean approve) {
    Map<String, Object> r = authorised(id, approver, approve);
    Instant now = clock.instant();
    Instant reqExp = Instant.parse((String) r.get("expiresAt"));
    String verdict = approve ? Status.APPROVED.name() : Status.DENIED.name();
    int needed = approve ? approvalsNeeded(r) : 1;
    List<String> approvers = List.of(approver.actor());
    // Markers outlive the request, so a decision that passed the expiry check above cannot
    // replace an earlier one as the request expires.
    Instant markerExp = reqExp.plus(MARKER_MARGIN);
    if (needed > 1) {
      if (store.get(DECIDED + id).isPresent()) {
        throw new ApprovalException(409, "approval request was already decided");
      }
      // One vote per person, compared the way separation of duties compares names.
      String person = Digests.sha256Hex(identityKey(approver.actor()));
      String voteKey = VOTE + id + ":" + person;
      String claimKey = VOTE_CLAIM + id + ":" + person;
      if (store.get(voteKey).isPresent() || !store.putIfAbsent(claimKey, "1", markerExp)) {
        throw refused(id, approver, true, 409, "this approver has already approved this request");
      }
      // The vote is journaled before it counts. Until then only the claim exists, which keeps
      // the same person from voting twice and which no other approver's count includes, so a
      // quorum is never completed with a vote the journal does not hold.
      Map<String, Object> vote =
          decisionRecord("APPROVAL_DECISION", id, r, approver, verdict, null);
      vote.put("approvalCount", (long) votes(id).size() + 1);
      vote.put("approvalsNeeded", (long) needed);
      journalOrUndo(id, vote, () -> store.take(claimKey));
      store.put(voteKey, approver.actor(), markerExp);
      approvers = votes(id);
      if (approvers.size() < needed) {
        return view(r, false);
      }
      if (!store.putIfAbsent(DECIDED + id, verdict, markerExp)) {
        // Another approver completed the quorum at the same moment; that decision stands.
        return view(load(id).orElse(r), false);
      }
    } else {
      if (!store.putIfAbsent(DECIDED + id, verdict, markerExp)) {
        throw new ApprovalException(409, "approval request was already decided");
      }
      // The decision is journaled before it takes effect: no token exists yet, so undoing the
      // decided-marker on a journal failure leaves nothing usable behind.
      journalOrUndo(
          id,
          decisionRecord("APPROVAL_DECISION", id, r, approver, verdict, null),
          () -> store.take(DECIDED + id));
    }
    // The request may have gained a preview or a receipt since it was read above.
    Map<String, Object> updated = new LinkedHashMap<>(load(id).orElse(r));
    String decidedBy = String.join(",", approvers);
    updated.put("decidedBy", decidedBy);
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
      payload.put("approver", decidedBy);
      updated.put("status", Status.APPROVED.name());
      if (needed > 1) {
        updated.put("approvers", approvers);
      }
      updated.put("token", tokens.sign(payload));
      updated.put("tokenExpiresAt", tokenExp.toString());
    } else {
      updated.put("status", Status.DENIED.name());
    }
    putDecided(id, updated, reqExp.isAfter(now.plus(tokenTtl)) ? reqExp : now.plus(tokenTtl));
    tell(ApprovalNotifier.DECIDED, updated);
    return view(
        updated, false); // the token is fetched by the requester, never handed to the approver
  }

  /** How many different approvers this request needs; 1 unless a quorum is configured. */
  private int approvalsNeeded(Map<String, Object> request) {
    ToolClass cls;
    try {
      cls = ToolClass.valueOf(String.valueOf(request.get("toolClass")));
    } catch (IllegalArgumentException e) {
      return 1;
    }
    String source = sourceOf(request);
    Map<ToolClass, Integer> scoped = source == null ? null : quorumBySource.get(source);
    if (scoped != null && scoped.containsKey(cls)) {
      return scoped.get(cls);
    }
    return quorum.getOrDefault(cls, 1);
  }

  /** The approvers who have approved a request that needs a quorum, in name order. */
  private List<String> votes(String id) {
    List<String> names = new ArrayList<>(store.scan(VOTE + id + ":", MAX_QUORUM * 4).values());
    names.sort(Comparator.naturalOrder());
    return names;
  }

  /** Writes a decision record, or undoes what was just stored and refuses the decision. */
  private void journalOrUndo(String id, Map<String, Object> record, Runnable undo) {
    if (journal == null) {
      return;
    }
    try {
      journal.append(record);
    } catch (Exception e) {
      undo.run();
      LOG.log(
          System.Logger.Level.ERROR,
          "audit journal unavailable; approval decision " + LogSafe.token(id) + " refused",
          e);
      throw new ApprovalException(
          503, "the audit journal could not record this decision, so it was not made");
    }
  }

  /**
   * Stores a decided request with compare-and-set so a concurrent preview or receipt write that
   * still held the pending JSON cannot leave the request looking pending after the decision.
   */
  private void putDecided(String id, Map<String, Object> decided, Instant expiresAt) {
    String key = REQ + id;
    String json = Json.write(decided);
    for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
      Optional<String> current = store.get(key);
      if (current.isEmpty()) {
        store.put(key, json, expiresAt);
        return;
      }
      if (store.compareAndSet(key, current.get(), json, expiresAt)) {
        return;
      }
      Optional<Map<String, Object>> stored = load(id);
      if (stored.isPresent() && decided.get("status").equals(stored.get().get("status"))) {
        return;
      }
    }
    // Last resort: the decision marker already won; keep the decided body stored.
    store.put(key, json, expiresAt);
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
    return view(r, requester, viewer);
  }

  /** True when the caller is in a gateway-wide approver group, and so approves for every source. */
  public boolean approvesEverySource(CallerIdentity caller) {
    return caller.inAnyGroup(approverGroups);
  }

  /**
   * The ids of the sources that name an approver group of their own which the caller is in, in name
   * order. A caller for whom {@link #approvesEverySource} is true may decide for every source,
   * listed here or not. Group membership only, as {@link #mayDecide}.
   */
  public List<String> sourcesApprovedBy(CallerIdentity caller) {
    List<String> sources = new ArrayList<>();
    for (Map.Entry<String, Set<String>> e : approverGroupsBySource.entrySet()) {
      if (caller.inAnyGroup(e.getValue())) {
        sources.add(e.getKey());
      }
    }
    sources.sort(Comparator.naturalOrder());
    return sources;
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
        matched.add(view(r, false, approver));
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
    v.remove("grantScope");
    if (!includeToken) {
      v.remove("token");
    }
    return v;
  }

  /** The public view, with the approvals so far when the request needs more than one. */
  private Map<String, Object> view(Map<String, Object> r, boolean includeToken) {
    Map<String, Object> v = publicView(r, includeToken);
    int needed = approvalsNeeded(r);
    if (needed > 1) {
      v.put("approvalsNeeded", (long) needed);
      if (Status.PENDING.name().equals(r.get("status"))) {
        v.put("approvers", votes(String.valueOf(r.get("id"))));
      }
    }
    return v;
  }

  /**
   * The view for someone reading a request. A reader who could decide the request also learns
   * whether it can be answered with a grant and within which limits ({@code grantable}); nobody
   * else is told, because the grant route gives the limits to nobody else.
   */
  private Map<String, Object> view(Map<String, Object> r, boolean includeToken, CallerIdentity by) {
    Map<String, Object> v = view(r, includeToken);
    if (Status.PENDING.name().equals(r.get("status")) && couldDecide(r, by)) {
      v.put("grantable", grantable(r));
    }
    return v;
  }

  /**
   * True when {@code reader} would pass the checks {@link #authorised} makes on the approver: an
   * approver for the request's source, not a delegated identity and not a party to the request.
   * Nothing is journaled and nothing is thrown; this decides what a read shows, never what a
   * decision may do.
   */
  private boolean couldDecide(Map<String, Object> r, CallerIdentity reader) {
    if (reader == null || !configured() || !mayDecide(reader, sourceOf(r))) {
      return false;
    }
    if (!reader.actorChain().isEmpty()
        || !identityKey(reader.actor()).equals(identityKey(reader.effectiveSubject()))) {
      return false;
    }
    Set<String> requesterIds =
        identityKeys(
            String.valueOf(r.get("actor")),
            String.valueOf(r.get("effectiveSubject")),
            r.get("actorChain") instanceof List<?> chain ? chain : List.of());
    return Collections.disjoint(requesterIds, identityKeys(reader))
        && !reader.principalKey().equals(r.get("caller"));
  }

  /**
   * Whether a pending request can be answered with a grant: {@code allowed}, then either the limits
   * an approver may choose within or the reason the grant route would refuse with. The checks and
   * their order are those of {@link #grant}, which keeps enforcing them.
   */
  private Map<String, Object> grantable(Map<String, Object> r) {
    Map<String, Object> out = new LinkedHashMap<>();
    GrantSettings settings = grants;
    if (settings == null) {
      out.put("allowed", false);
      out.put("reason", GRANTS_OFF);
      return out;
    }
    String refusal = grantRefusal(r, settings);
    out.put("allowed", refusal == null);
    if (refusal != null) {
      out.put("reason", refusal);
      return out;
    }
    out.put("maxTtlSeconds", settings.maxTtl().toSeconds());
    out.put("maxUses", (long) settings.maxUses());
    return out;
  }

  /** The reason {@link #grant} would refuse this request with, or null when it would not. */
  private String grantRefusal(Map<String, Object> r, GrantSettings settings) {
    ToolClass cls;
    try {
      cls = ToolClass.valueOf(String.valueOf(r.get("toolClass")));
    } catch (IllegalArgumentException e) {
      return NOT_GRANTABLE;
    }
    if (!settings.classes().contains(cls)) {
      return grantClassRefused(cls);
    }
    if (approvalsNeeded(r) > 1) {
      return GRANT_WITH_QUORUM;
    }
    if (!(r.get("grantScope") instanceof String)
        || !(r.get("resources") instanceof List<?> resources)
        || resources.isEmpty()) {
      return GRANT_WITHOUT_RESOURCE;
    }
    return null;
  }

  /**
   * The dry-run receipt the gateway kept with this caller's open request for exactly this action
   * (see {@link #attachReceipt}), if any. The caller of this method must still verify it.
   */
  public Optional<String> storedReceipt(CallerIdentity caller, String binding) {
    Optional<String> id = store.get(OPEN + openId(caller.principalKey(), binding));
    if (id.isEmpty()) {
      return Optional.empty();
    }
    Optional<Map<String, Object>> rec = load(id.get());
    if (rec.isEmpty()
        || !caller.principalKey().equals(rec.get().get("caller"))
        || !(rec.get().get("receipt") instanceof String receipt)) {
      return Optional.empty();
    }
    // A declined request (or one answered with a grant) no longer stands for the call, so its
    // preview does not either: the next request gets a preview of its own.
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
    Optional<String> id = store.get(OPEN + openId(caller.principalKey(), binding));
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
    Optional<String> id = store.get(OPEN + openId(caller.principalKey(), binding));
    if (id.isEmpty() || receipt == null) {
      return false;
    }
    String key = REQ + id.get();
    Optional<String> raw = store.get(key);
    if (raw.isEmpty()) {
      return false;
    }
    Map<String, Object> rec = Json.parseObject(raw.get());
    if (!Status.PENDING.name().equals(rec.get("status"))
        || !caller.principalKey().equals(rec.get("caller"))) {
      return false;
    }
    Map<String, Object> updated = new LinkedHashMap<>(rec);
    updated.put("receipt", receipt);
    updated.put("receiptOrigin", "gateway");
    Instant expiresAt = Instant.parse((String) updated.get("expiresAt"));
    // Compare-and-set: a decision that replaced the pending JSON keeps the decided record.
    return store.compareAndSet(key, raw.get(), Json.write(updated), expiresAt);
  }

  /**
   * Stops this caller's open request from standing for the action any longer, so that the next
   * identical call opens a new request. The request itself is not changed.
   */
  public void abandon(CallerIdentity caller, String binding) {
    store.take(OPEN + openId(caller.principalKey(), binding));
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

  /**
   * Sets the base URL of the reference approver console used to build deep links in notification
   * events ({@code openUrl}, and for a new request {@code approveUrl} / {@code declineUrl}). Null
   * or blank turns the links off. The URL must already be validated by the host: absolute http(s),
   * no userinfo, no fragment. Links carry only the request id (and an optional intent hint); never
   * a credential. The decision still needs the approver's own authenticated call.
   */
  public ApprovalService consoleUrl(String url) {
    this.consoleUrl = url == null || url.isBlank() ? null : url.trim();
    return this;
  }

  /**
   * Sets how many different approvers a request needs before it is approved (one by default).
   *
   * @param byClass tool class to the number of approvers, for every source
   * @param bySource source id to tool class to the number of approvers; wins over {@code byClass}
   */
  public ApprovalService quorum(
      Map<ToolClass, Integer> byClass, Map<String, Map<ToolClass, Integer>> bySource) {
    Map<ToolClass, Integer> classes = new LinkedHashMap<>();
    if (byClass != null) {
      byClass.forEach((c, n) -> classes.put(c, checkedQuorum(n)));
    }
    Map<String, Map<ToolClass, Integer>> sources = new LinkedHashMap<>();
    if (bySource != null) {
      for (Map.Entry<String, Map<ToolClass, Integer>> e : bySource.entrySet()) {
        Map<ToolClass, Integer> m = new LinkedHashMap<>();
        e.getValue().forEach((c, n) -> m.put(c, checkedQuorum(n)));
        sources.put(e.getKey(), Map.copyOf(m));
      }
    }
    this.quorum = Map.copyOf(classes);
    this.quorumBySource = Map.copyOf(sources);
    return this;
  }

  private static int checkedQuorum(Integer n) {
    if (n == null || n < 1 || n > MAX_QUORUM) {
      throw new IllegalArgumentException("an approval quorum must be between 1 and " + MAX_QUORUM);
    }
    return n;
  }

  /** The largest quorum configured for {@code sourceId}, across classes; 1 when none is set. */
  public int largestQuorum(String sourceId) {
    int max = 1;
    for (int n : quorum.values()) {
      max = Math.max(max, n);
    }
    Map<ToolClass, Integer> scoped = sourceId == null ? null : quorumBySource.get(sourceId);
    if (scoped != null) {
      for (int n : scoped.values()) {
        max = Math.max(max, n);
      }
    }
    return max;
  }

  /**
   * What an approver may hand out as a grant. A grant lets the same caller repeat calls to the same
   * tool on the same resources for a limited time and a limited number of uses, without a request
   * for each call.
   *
   * @param maxTtl longest lifetime an approver may choose
   * @param maxUses most uses an approver may choose
   * @param classes tool classes a grant may cover
   */
  public record GrantSettings(Duration maxTtl, int maxUses, Set<ToolClass> classes) {
    public GrantSettings {
      if (maxTtl == null
          || maxTtl.isZero()
          || maxTtl.isNegative()
          || maxTtl.compareTo(MAX_GRANT_TTL) > 0) {
        throw new IllegalArgumentException(
            "a grant lifetime must be between 1 second and " + MAX_GRANT_TTL.toHours() + " hours");
      }
      if (maxUses < 1 || maxUses > MAX_GRANT_USES) {
        throw new IllegalArgumentException("grant uses must be between 1 and " + MAX_GRANT_USES);
      }
      if (classes == null || classes.isEmpty() || classes.contains(ToolClass.READ)) {
        throw new IllegalArgumentException("grant classes must name MUTATE and/or DESTRUCTIVE");
      }
      classes = Set.copyOf(classes);
    }
  }

  /** Turns grants on with these limits, or off with null (off by default). Set once by the host. */
  public ApprovalService grants(GrantSettings settings) {
    this.grants = settings;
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
      int needed = approvalsNeeded(request);
      if (needed > 1) {
        e.put("approvalsNeeded", (long) needed);
      }
      e.put("requester", request.get("actor"));
      if (request.get("grant") instanceof Map<?, ?> grant) {
        e.put("grantId", grant.get("id"));
        e.put("grantExpiresAt", grant.get("expiresAt"));
      }
      // Deep links into the reference console: request id only, never a token or credential.
      String base = consoleUrl;
      Object id = request.get("id");
      if (base != null && id instanceof String rid && !rid.isBlank()) {
        e.put("openUrl", consoleLink(base, rid, null));
        if (ApprovalNotifier.REQUESTED.equals(event)) {
          e.put("approveUrl", consoleLink(base, rid, "approve"));
          e.put("declineUrl", consoleLink(base, rid, "decline"));
        }
      }
      n.notify(e);
    } catch (RuntimeException ex) {
      LOG.log(System.Logger.Level.WARNING, "approval notifier failed for " + event, ex);
    }
  }

  /**
   * Builds a console deep link. The fragment names the request and an optional intent; it never
   * carries a credential. {@code intent} is {@code approve}, {@code decline}, or null to open only.
   */
  static String consoleLink(String base, String requestId, String intent) {
    StringBuilder link = new StringBuilder(base);
    link.append("#request=").append(requestId);
    if (intent != null && !intent.isBlank()) {
      link.append("&intent=").append(intent);
    }
    return link.toString();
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
    Optional<String> id = store.get(OPEN + openId(caller.principalKey(), binding));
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

  private static String openId(String principalKey, String binding) {
    return Digests.sha256Hex(Json.canonical(List.of(principalKey, binding == null ? "" : binding)));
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
