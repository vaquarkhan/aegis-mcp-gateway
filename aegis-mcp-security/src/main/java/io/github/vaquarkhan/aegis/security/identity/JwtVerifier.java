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
package io.github.vaquarkhan.aegis.security.identity;

import io.github.vaquarkhan.aegis.engine.control.EgressGuard;
import io.github.vaquarkhan.aegis.engine.control.TokenRevocations;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonException;
import io.github.vaquarkhan.aegis.engine.json.JsonLimits;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.mcp.http.BoundedHttp;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.mcp.http.OutboundHttp;
import io.github.vaquarkhan.aegis.mcp.http.PinnedHttp;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * JWT bearer validation for the gateway's own front door (JDK crypto only).
 *
 * <ul>
 *   <li>Algorithms are an explicit allow list (RS256, ES256, HS256); {@code none} and any algorithm
 *       not configured are rejected, and HS256 is only accepted when a shared secret is configured
 *       (no RS/HS key-confusion).
 *   <li>{@code iss} must equal the configured issuer, {@code aud} must contain the configured
 *       audience (MCP authorization: tokens must be audience-bound to this server), {@code exp} is
 *       required, {@code nbf}/{@code iat} honoured with bounded skew.
 *   <li>JWKS: fetched with a bounded body; keys are cached; an unknown {@code kid} triggers at most
 *       one refresh per cool-down; when refresh fails the cached set is used only until it expires,
 *       then validation fails closed (0.1 kept a stale key after a failed refresh and read JWKS
 *       unbounded).
 *   <li>Groups come from the groups claim and from optional claim-to-group rules ({@link
 *       ClaimGroupRule}), which map facts such as project and committee membership to groups.
 *   <li>RFC 8693 {@code act} claims become the audit actor chain.
 *   <li>Granted scopes ({@code scope}, else {@code scp}) are retained as immutable verified caller
 *       metadata for route admission and optional operator-configured action scopes. Raw token and
 *       claim material never enter {@link CallerIdentity}.
 * </ul>
 */
public final class JwtVerifier implements IdentityResolver {

  private static final System.Logger LOG = System.getLogger(JwtVerifier.class.getName());
  private static final Base64.Decoder B64 = Base64.getUrlDecoder();
  private static final JsonLimits LIMITS =
      JsonLimits.DEFAULT.withMaxBytes(16 * 1024).withMaxDepth(8);

  /** Configuration. */
  public record Settings(
      String issuer,
      String audience,
      Set<String> algorithms,
      byte[] hmacSecret,
      URI jwksUri,
      String groupsClaim,
      String subjectClaim,
      long clockSkewSeconds,
      long jwksTtlSeconds,
      long jwksRefreshCooldownSeconds,
      List<ClaimGroupRule> claimGroups) {

    /** Without claim-to-group rules: groups come from {@code groupsClaim} only. */
    public Settings(
        String issuer,
        String audience,
        Set<String> algorithms,
        byte[] hmacSecret,
        URI jwksUri,
        String groupsClaim,
        String subjectClaim,
        long clockSkewSeconds,
        long jwksTtlSeconds,
        long jwksRefreshCooldownSeconds) {
      this(
          issuer,
          audience,
          algorithms,
          hmacSecret,
          jwksUri,
          groupsClaim,
          subjectClaim,
          clockSkewSeconds,
          jwksTtlSeconds,
          jwksRefreshCooldownSeconds,
          List.of());
    }

    public Settings {
      if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank()) {
        throw new IllegalArgumentException("jwt issuer and audience are required");
      }
      claimGroups = claimGroups == null ? List.of() : List.copyOf(claimGroups);
      Set<String> mapped = new LinkedHashSet<>();
      for (ClaimGroupRule rule : claimGroups) {
        if (!mapped.add(rule.claim())) {
          throw new IllegalArgumentException(
              "claimGroups names claim '" + rule.claim() + "' more than once");
        }
      }
      algorithms = Set.copyOf(algorithms);
      if (algorithms.contains("HS256") && (hmacSecret == null || hmacSecret.length < 32)) {
        throw new IllegalArgumentException("HS256 requires a shared secret of at least 32 bytes");
      }
      if ((algorithms.contains("RS256") || algorithms.contains("ES256")) && jwksUri == null) {
        throw new IllegalArgumentException("RS256/ES256 require a jwksUri");
      }
      if (jwksUri != null && !jwksTransportTrusted(jwksUri)) {
        // A JWKS fetched over plaintext lets an on-path attacker substitute their own signing key
        // and mint any identity and group. Only TLS, or a loopback address, is acceptable.
        throw new IllegalArgumentException(
            "jwksUri must use https (plain http is accepted only for a loopback address): "
                + jwksUri);
      }
      groupsClaim = groupsClaim == null ? "groups" : groupsClaim;
      subjectClaim = subjectClaim == null ? "sub" : subjectClaim;
    }

    static boolean jwksTransportTrusted(URI u) {
      String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
      if ("https".equals(scheme)) {
        return true;
      }
      if (!"http".equals(scheme) || u.getHost() == null) {
        return false;
      }
      String host = u.getHost().toLowerCase(Locale.ROOT);
      if ("localhost".equals(host) || "[::1]".equals(host) || "::1".equals(host)) {
        return true;
      }
      try {
        return InetAddress.getByName(host).isLoopbackAddress()
            && host.matches("[0-9a-fA-F:.\\[\\]]+");
      } catch (UnknownHostException e) {
        return false;
      }
    }

    @Override
    public String toString() {
      return "Settings[issuer="
          + issuer
          + ", audience="
          + audience
          + ", algorithms="
          + algorithms
          + ", jwks="
          + jwksUri
          + "]";
    }
  }

  /**
   * Turns one verified token claim into groups, for issuers that describe a caller by facts rather
   * than by a ready-made group list. The ASF sign-in result is the motivating shape: {@code
   * projects} and {@code pmcs} are lists of project names and {@code isMember} is a boolean, so
   * {@code {claim: projects, prefix: "project:"}} gives a committer of Flink the group {@code
   * project:flink}, and {@code {claim: isMember, whenTrue: asf-members}} gives a member that group.
   *
   * <p>Exactly one of {@code prefix} and {@code whenTrue} is set.
   *
   * <ul>
   *   <li>{@code prefix}: the claim is a string (one value, never split) or a list of strings; each
   *       value {@code v} yields the group {@code prefix + v}. A value must be a plain name (see
   *       {@link #plainName}); a token whose claim holds anything else is refused, so an odd value
   *       can never become a group.
   *   <li>{@code whenTrue}: the claim is a boolean; JSON {@code true} yields the named group,
   *       {@code false} yields nothing, and any other type refuses the token.
   * </ul>
   *
   * An absent claim yields no group. Groups are only ever added by a rule, never removed.
   *
   * @param claim top-level claim name
   * @param prefix group prefix for a string or list claim, for example {@code project:}
   * @param whenTrue group granted when a boolean claim is true
   * @param map exact claim value to group, for issuers that name a team by an opaque id (for
   *     example a model gateway whose token carries its team id in {@code act.sub}): a value in the
   *     map yields its group, any other value yields nothing
   */
  public record ClaimGroupRule(
      String claim, String prefix, String whenTrue, Map<String, String> map) {

    /** A {@code prefix} or {@code whenTrue} rule. */
    public ClaimGroupRule(String claim, String prefix, String whenTrue) {
      this(claim, prefix, whenTrue, Map.of());
    }

    public ClaimGroupRule {
      if (claim == null || claim.isBlank()) {
        throw new IllegalArgumentException("claimGroups entry needs a claim name");
      }
      if (claim.startsWith("/")) {
        // A nested claim, written as a path of object keys: /act/sub is the sub inside act.
        for (String segment : claim.substring(1).split("/", -1)) {
          if (segment.isEmpty() || segment.indexOf('~') >= 0) {
            throw new IllegalArgumentException(
                "claimGroups claim path '" + claim + "' must be /key/key with plain keys");
          }
        }
      }
      map = map == null ? Map.of() : Map.copyOf(map);
      boolean hasPrefix = prefix != null && !prefix.isEmpty();
      boolean hasWhenTrue = whenTrue != null && !whenTrue.isEmpty();
      int kinds = (hasPrefix ? 1 : 0) + (hasWhenTrue ? 1 : 0) + (map.isEmpty() ? 0 : 1);
      if (kinds != 1) {
        throw new IllegalArgumentException(
            "claimGroups entry for claim '"
                + claim
                + "' needs exactly one of prefix (string or list claim), whenTrue (boolean claim)"
                + " and map (exact value to group)");
      }
      List<String> texts = new ArrayList<>(map.values());
      texts.addAll(map.keySet());
      if (hasPrefix) {
        texts.add(prefix);
      }
      if (hasWhenTrue) {
        texts.add(whenTrue);
      }
      for (String text : texts) {
        if (text == null || text.isEmpty()) {
          throw new IllegalArgumentException(
              "claimGroups entry for claim '" + claim + "' has an empty value or group");
        }
        for (int i = 0; i < text.length(); i++) {
          char c = text.charAt(i);
          if (c <= 0x20 || c == 0x7f) {
            throw new IllegalArgumentException(
                "claimGroups entry for claim '"
                    + claim
                    + "' has whitespace or a control character in its group text");
          }
        }
      }
      prefix = hasPrefix ? prefix : null;
      whenTrue = hasWhenTrue ? whenTrue : null;
    }

    /** The claim value: a top-level claim, or for a {@code /key/key} path the nested value. */
    private Object value(Map<String, Object> claims) {
      if (!claim.startsWith("/")) {
        return claims.get(claim);
      }
      Object at = claims;
      for (String segment : claim.substring(1).split("/", -1)) {
        if (!(at instanceof Map<?, ?> object)) {
          return null;
        }
        at = object.get(segment);
      }
      return at;
    }

    /**
     * True for a value that may follow a prefix: 1 to 128 characters from {@code A-Z a-z 0-9 . _
     * -}. Project and committee names fit; separators, spaces and wildcards do not.
     */
    static boolean plainName(String v) {
      if (v == null || v.isEmpty() || v.length() > 128) {
        return false;
      }
      for (int i = 0; i < v.length(); i++) {
        char c = v.charAt(i);
        boolean ok =
            (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '.'
                || c == '_'
                || c == '-';
        if (!ok) {
          return false;
        }
      }
      return true;
    }

    /** Adds this rule's groups for {@code claims}; throws when the claim has the wrong shape. */
    void apply(Map<String, Object> claims, Set<String> groups) {
      Object value = value(claims);
      if (value == null) {
        return;
      }
      if (!map.isEmpty()) {
        // An opaque id is matched exactly. An id the operator did not list grants nothing.
        if (!(value instanceof String id)) {
          throw new IllegalArgumentException("claim " + claim + " must be a string");
        }
        String group = map.get(id);
        if (group != null) {
          groups.add(group);
        }
        return;
      }
      if (whenTrue != null) {
        if (!(value instanceof Boolean flag)) {
          throw new IllegalArgumentException("claim " + claim + " must be a boolean");
        }
        if (flag) {
          groups.add(whenTrue);
        }
        return;
      }
      List<?> values =
          value instanceof String one ? List.of(one) : value instanceof List<?> l ? l : null;
      if (values == null) {
        throw new IllegalArgumentException(
            "claim " + claim + " must be a string or a list of strings");
      }
      for (Object o : values) {
        if (!(o instanceof String name) || !plainName(name)) {
          throw new IllegalArgumentException(
              "claim " + claim + " holds a value that is not a name");
        }
        groups.add(prefix + name);
      }
    }
  }

  /**
   * Token-id and revocation policy.
   *
   * @param requireJti refuse tokens without a {@code jti} (1 to 256 characters)
   * @param requireRevocation refuse every token while no revocation list is bound (fail closed when
   *     the operator relies on revocation and the gateway state is not wired)
   */
  public record TokenIdPolicy(boolean requireJti, boolean requireRevocation) {
    public static final TokenIdPolicy DEFAULT = new TokenIdPolicy(false, false);
  }

  private final Settings s;
  private final Clock clock;
  private final OutboundHttp http;
  private final TokenIdPolicy idPolicy;
  private volatile TokenRevocations revocations;
  private volatile Map<String, PublicKey> keys = Map.of();
  private volatile long keysFetchedAt = -1;
  private volatile long lastRefreshAttempt = -1;
  private final ConcurrentHashMap<String, Boolean> warned = new ConcurrentHashMap<>();

  public JwtVerifier(Settings settings, Clock clock) {
    this(settings, clock, TokenIdPolicy.DEFAULT);
  }

  public JwtVerifier(Settings settings, Clock clock, TokenIdPolicy idPolicy) {
    this.s = settings;
    this.clock = clock;
    this.idPolicy = idPolicy == null ? TokenIdPolicy.DEFAULT : idPolicy;
    this.http = jwksTransport(settings.jwksUri());
  }

  /**
   * O-9 A: the JWKS fetch goes through the pinned transport too. The allow list is exactly the JWKS
   * host (plus the loopback ranges when the URI is loopback, which Settings permits for local
   * testing), so the identity provider's name is resolved once and the socket dials only those
   * answers.
   */
  private static OutboundHttp jwksTransport(URI jwks) {
    if (jwks == null || jwks.getHost() == null) {
      return (request, maxBytes, deadline) -> {
        throw new IOException("no jwksUri configured");
      };
    }
    // The pin is for the rebinding window only, not for address policy: the operator chose this IdP
    // URL
    // and corporate identity providers commonly live on private addresses, so every address class
    // is
    // accepted for this one host.
    EgressGuard guard =
        new EgressGuard(
            List.of(jwks.getHost()), List.of("0.0.0.0/0", "::/0"), Set.of("https", "http"), null);
    return new PinnedHttp(guard::pin, Duration.ofSeconds(5), null);
  }

  /**
   * Binds the gateway's revocation list (shared state store). Called once by the host after the
   * gateway is built; a second, different list is refused.
   */
  public synchronized void bindRevocations(TokenRevocations list) {
    if (list == null) {
      throw new IllegalArgumentException("revocation list is required");
    }
    if (revocations != null && revocations != list) {
      throw new IllegalStateException("a revocation list is already bound");
    }
    list.registerIssuer(s.issuer());
    revocations = list;
  }

  public TokenIdPolicy idPolicy() {
    return idPolicy;
  }

  /** The configured issuer (revocation entries are scoped by it). */
  public String issuer() {
    return s.issuer();
  }

  @Override
  public CallerIdentity resolve(McpHttpRequest request) {
    Authenticated a = authenticate(request);
    return a == null ? null : a.caller();
  }

  @Override
  public Authenticated authenticate(McpHttpRequest request) {
    String token = IdentityResolver.bearer(request);
    if (token == null) {
      return null;
    }
    try {
      return verifyWithScopes(token);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.DEBUG, "jwt rejected: " + e.getMessage());
      return null;
    }
  }

  @Override
  public boolean carriesScopes() {
    return true;
  }

  /**
   * @throws IllegalArgumentException with a reason when the token is not acceptable
   */
  public CallerIdentity verify(String token) {
    return verifyWithScopes(token).caller();
  }

  /**
   * Verifies the token and returns the caller with its granted scopes. Scopes come from the RFC
   * 9068 {@code scope} claim (space-delimited). Only when {@code scope} is absent is the {@code
   * scp} claim (array or space-delimited string, used by some identity providers) read; the two are
   * never merged, so a token cannot widen its grant by carrying both.
   *
   * @throws IllegalArgumentException with a reason when the token is not acceptable
   */
  public Authenticated verifyWithScopes(String token) {
    if (token.length() > 16 * 1024) {
      throw new IllegalArgumentException("token too large");
    }
    String[] parts = token.split("\\.", -1);
    if (parts.length != 3) {
      throw new IllegalArgumentException("not a compact JWS");
    }
    Map<String, Object> header = decode(parts[0]);
    String alg = JsonValues.string(header, "alg");
    if (alg == null || !s.algorithms().contains(alg)) {
      throw new IllegalArgumentException("algorithm not allowed");
    }
    if (header.containsKey("crit")) {
      throw new IllegalArgumentException("critical header extensions are not supported");
    }
    byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
    byte[] sig;
    try {
      sig = B64.decode(parts[2]);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("bad signature encoding");
    }
    if (!signatureValid(alg, JsonValues.string(header, "kid"), signingInput, sig)) {
      throw new IllegalArgumentException("signature invalid");
    }
    Map<String, Object> claims = decode(parts[1]);
    long now = clock.instant().getEpochSecond();
    if (!s.issuer().equals(claims.get("iss"))) {
      throw new IllegalArgumentException("issuer mismatch");
    }
    Object aud = claims.get("aud");
    boolean audOk =
        s.audience().equals(aud) || (aud instanceof List<?> l && l.contains(s.audience()));
    if (!audOk) {
      throw new IllegalArgumentException("audience mismatch");
    }
    Long exp = JsonValues.integral(claims.get("exp"));
    if (exp == null || now > exp + s.clockSkewSeconds()) {
      throw new IllegalArgumentException("token expired or has no exp");
    }
    Long nbf = JsonValues.integral(claims.get("nbf"));
    if (nbf != null && now + s.clockSkewSeconds() < nbf) {
      throw new IllegalArgumentException("token not yet valid");
    }
    Long iat = JsonValues.integral(claims.get("iat"));
    if (iat != null && iat > now + s.clockSkewSeconds()) {
      throw new IllegalArgumentException("token issued in the future");
    }
    String sub = JsonValues.string(claims, s.subjectClaim());
    if (sub == null || sub.isBlank()) {
      throw new IllegalArgumentException("subject claim missing");
    }
    Object jtiClaim = claims.get("jti");
    if (jtiClaim != null && !(jtiClaim instanceof String)) {
      throw new IllegalArgumentException("jti must be a string");
    }
    String jti = (String) jtiClaim;
    if (jti != null && (jti.isEmpty() || jti.length() > 256)) {
      throw new IllegalArgumentException("jti must be 1 to 256 characters");
    }
    if (idPolicy.requireJti() && jti == null) {
      throw new IllegalArgumentException(
          "token has no jti and host.identity.jwt.requireJti is true");
    }
    TokenRevocations list = revocations;
    if (list == null && idPolicy.requireRevocation()) {
      throw new IllegalArgumentException("revocation is required but no revocation list is bound");
    }
    if (list != null) {
      String revoked = list.check(s.issuer(), jti, sub, iat);
      if (revoked != null) {
        throw new IllegalArgumentException(revoked);
      }
    }
    List<String> chain = new ArrayList<>();
    Map<String, Object> act = JsonValues.object(claims, "act");
    for (int depth = 0; act != null && depth < 8; depth++) {
      String a = JsonValues.string(act, "sub");
      if (a != null) {
        chain.add(a);
        if (list != null) {
          // O-5 A: revoking an agent also refuses every token in which it acts for someone else.
          String actorRevoked = list.check(s.issuer(), null, a, iat);
          if (actorRevoked != null) {
            throw new IllegalArgumentException("actor " + actorRevoked);
          }
        }
      }
      act = JsonValues.object(act, "act");
    }
    Set<String> groups = new LinkedHashSet<>();
    Object g = claims.get(s.groupsClaim());
    if (g instanceof String gs) {
      for (String x : gs.trim().split("\\s+")) {
        if (!x.isEmpty()) {
          groups.add(x);
        }
      }
    } else if (g instanceof List<?> gl) {
      for (Object o : gl) {
        if (o instanceof String x) {
          groups.add(x);
        }
      }
    }
    // Claim-to-group rules (for example ASF projects and committees) add to the groups claim.
    for (ClaimGroupRule rule : s.claimGroups()) {
      rule.apply(claims, groups);
    }
    // With delegation (RFC 8693), sub is the subject acted for and act.sub is the acting party.
    String actor = chain.isEmpty() ? sub : chain.get(0);
    Set<String> verifiedScopes =
        scopes(claims.containsKey("scope") ? claims.get("scope") : claims.get("scp"));
    return new Authenticated(
        new CallerIdentity(actor, sub, groups, s.issuer(), "jwt:" + alg, chain, verifiedScopes),
        verifiedScopes);
  }

  private static Set<String> scopes(Object claim) {
    Set<String> out = new LinkedHashSet<>();
    if (claim instanceof String str) {
      for (String x : str.trim().split(" +")) {
        if (!x.isEmpty()) {
          out.add(x);
        }
      }
    } else if (claim instanceof List<?> list) {
      for (Object o : list) {
        if (o instanceof String x && !x.isEmpty() && x.indexOf(' ') < 0) {
          out.add(x);
        }
      }
    }
    return out;
  }

  private boolean signatureValid(String alg, String kid, byte[] input, byte[] sig) {
    try {
      switch (alg) {
        case "HS256":
          {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(s.hmacSecret(), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(input), sig);
          }
        case "RS256":
        case "ES256":
          {
            PublicKey k = key(kid, alg);
            if (k == null) {
              return false;
            }
            Signature v =
                Signature.getInstance(
                    "RS256".equals(alg) ? "SHA256withRSA" : "SHA256withECDSAinP1363Format");
            v.initVerify(k);
            v.update(input);
            return v.verify(sig);
          }
        default:
          return false;
      }
    } catch (Exception e) {
      return false;
    }
  }

  private boolean keysExpired(long now) {
    return keysFetchedAt < 0 || now - keysFetchedAt > s.jwksTtlSeconds() * 1000;
  }

  private boolean cooldownOver(long now) {
    return lastRefreshAttempt < 0
        || now - lastRefreshAttempt >= s.jwksRefreshCooldownSeconds() * 1000;
  }

  private PublicKey key(String kid, String alg) {
    long now = clock.millis();
    boolean expired = keysExpired(now);
    PublicKey k = kid == null ? null : keys.get(kid + "|" + alg);
    if (k != null && !expired) {
      return k;
    }
    // The cool-down applies even when the set has expired, so an IdP outage cannot turn every
    // token check into a blocking fetch (those checks fail closed quickly instead).
    if (cooldownOver(now)) {
      refresh(now);
      k = kid == null ? null : keys.get(kid + "|" + alg);
    }
    if (keysExpired(now)) {
      if (warned.putIfAbsent("stale", Boolean.TRUE) == null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "JWKS could not be refreshed and the cached set expired: rejecting tokens");
      }
      return null; // fail closed: never validate with an expired key set
    }
    return k;
  }

  private synchronized void refresh(long now) {
    if (!cooldownOver(now)) {
      return; // another thread refreshed while we waited for the lock
    }
    lastRefreshAttempt = now;
    try {
      BoundedHttp.Result r =
          http.send(
              HttpRequest.newBuilder(s.jwksUri()).timeout(Duration.ofSeconds(5)).GET().build(),
              256 * 1024,
              5_000);
      byte[] body = r.body();
      if (r.status() != 200) {
        throw new IllegalStateException("JWKS HTTP " + r.status());
      }
      Map<String, PublicKey> fresh = new ConcurrentHashMap<>();
      for (Object o :
          JsonValues.asList(
              Json.parseObject(body, JsonLimits.DEFAULT.withMaxBytes(256 * 1024)).get("keys"))) {
        Map<String, Object> jwk = JsonValues.asObject(o);
        String kid = JsonValues.string(jwk, "kid");
        String use = JsonValues.string(jwk, "use");
        if (kid == null || (use != null && !"sig".equals(use))) {
          continue;
        }
        String kty = JsonValues.string(jwk, "kty");
        if ("RSA".equals(kty)) {
          BigInteger n = new BigInteger(1, B64.decode(JsonValues.string(jwk, "n")));
          if (n.bitLength() < 2048) {
            continue; // weak RSA keys are ignored (NIST SP 800-57 minimum)
          }
          PublicKey pk =
              KeyFactory.getInstance("RSA")
                  .generatePublic(
                      new RSAPublicKeySpec(
                          n, new BigInteger(1, B64.decode(JsonValues.string(jwk, "e")))));
          fresh.put(kid + "|RS256", pk);
        } else if ("EC".equals(kty) && "P-256".equals(JsonValues.string(jwk, "crv"))) {
          AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
          p.init(new ECGenParameterSpec("secp256r1"));
          ECParameterSpec spec = p.getParameterSpec(ECParameterSpec.class);
          ECPoint point =
              new ECPoint(
                  new BigInteger(1, B64.decode(JsonValues.string(jwk, "x"))),
                  new BigInteger(1, B64.decode(JsonValues.string(jwk, "y"))));
          fresh.put(
              kid + "|ES256",
              KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec)));
        }
      }
      keys = Map.copyOf(fresh);
      keysFetchedAt = now;
      warned.clear();
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "JWKS refresh failed: " + e.getClass().getSimpleName());
    }
  }

  private static Map<String, Object> decode(String part) {
    try {
      return Json.parseObject(B64.decode(part), LIMITS);
    } catch (IllegalArgumentException | JsonException e) {
      throw new IllegalArgumentException("malformed token segment");
    }
  }
}
