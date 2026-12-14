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

import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Trusted-proxy identity assertion for the gateway's own front door: a configured, authenticated
 * client (an agent runtime or a model gateway that many people share) states which user a request
 * is for, so that policy, rate limits, approvals and the audit record apply to that user instead of
 * to the one credential the client holds.
 *
 * <p>What is trusted, and why it is bounded:
 *
 * <ul>
 *   <li>Only a client the operator listed in {@code trustedActors} may assert, and only after the
 *       normal identity resolver authenticated it (static token, JWT or mutual TLS). An assertion
 *       header from any other caller refuses the request; it is never silently ignored, because a
 *       caller that believes it is acting as someone else must not be served as itself.
 *   <li>The asserting client must be a plain, non-delegated identity. A token that already acts for
 *       someone cannot add a second hop.
 *   <li>The result is always a <b>delegated</b> identity: the client stays the actor and is the one
 *       entry in the actor chain, and the asserted user is the subject acted for. The audit record
 *       therefore names both, and every control that refuses a delegated identity keeps refusing
 *       it: an asserted identity can never approve a request, accept a quarantined definition,
 *       revoke a token or release a retained result. Human decisions need the human's own
 *       credential.
 *   <li>Asserted groups must match the operator's {@code allowedGroups} patterns (an exact name, or
 *       a prefix ending in {@code *}). A group outside them refuses the request. The client's own
 *       groups are not inherited, so a user never gains what was granted to the proxy.
 *   <li>Values are plain tokens: anything with whitespace, control characters or separators is
 *       refused, so an asserted name cannot forge a second header value or a journal field.
 * </ul>
 *
 * <p>What this does not do: it does not verify the user. The trusted client is believed. Where the
 * client can carry a signed token for the user, prefer that (the JWT identity type): it needs no
 * trust in the client beyond transport.
 */
public final class IdentityAssertion {

  /** Most groups one assertion may carry. */
  public static final int MAX_GROUPS = 64;

  /**
   * @param trustedActors actor names of the authenticated clients allowed to assert; not empty
   * @param userHeader request header that carries the asserted user name
   * @param groupsHeader request header that carries a comma-separated group list; null when the
   *     client does not assert groups
   * @param allowedGroups patterns an asserted group must match: an exact name, or a prefix ending
   *     in {@code *} (for example {@code project:*}); a bare {@code *} is refused
   * @param defaultGroups groups every asserted identity receives, in addition to asserted ones
   * @param required when true, a trusted client that sends no asserted user is refused instead of
   *     being served as itself
   */
  public record Settings(
      Set<String> trustedActors,
      String userHeader,
      String groupsHeader,
      List<String> allowedGroups,
      Set<String> defaultGroups,
      boolean required) {

    public Settings {
      trustedActors = trustedActors == null ? Set.of() : Set.copyOf(trustedActors);
      allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
      defaultGroups = defaultGroups == null ? Set.of() : Set.copyOf(defaultGroups);
      if (trustedActors.isEmpty()) {
        throw new IllegalArgumentException(
            "trustedActors must name at least one authenticated client");
      }
      userHeader = headerName("userHeader", userHeader);
      if (userHeader == null) {
        throw new IllegalArgumentException("userHeader is required");
      }
      groupsHeader = headerName("groupsHeader", groupsHeader);
      if (groupsHeader != null && groupsHeader.equalsIgnoreCase(userHeader)) {
        throw new IllegalArgumentException("groupsHeader must differ from userHeader");
      }
      if (groupsHeader != null && allowedGroups.isEmpty()) {
        throw new IllegalArgumentException(
            "groupsHeader needs allowedGroups, so a client cannot assert an arbitrary group");
      }
      if (groupsHeader == null && !allowedGroups.isEmpty()) {
        throw new IllegalArgumentException("allowedGroups has no effect without groupsHeader");
      }
      for (String pattern : allowedGroups) {
        String body = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
        if (body.isEmpty() || !plainGroup(body, true)) {
          throw new IllegalArgumentException(
              "allowedGroups entry '"
                  + pattern
                  + "' must be a group name, or a non-empty prefix ending in *");
        }
      }
      for (String group : defaultGroups) {
        if (!plainGroup(group, false)) {
          throw new IllegalArgumentException("defaultGroups entry '" + group + "' is not a name");
        }
      }
    }

    private static String headerName(String key, String value) {
      if (value == null || value.isBlank()) {
        return null;
      }
      String h = value.strip();
      String lower = h.toLowerCase(Locale.ROOT);
      if (!h.matches("[A-Za-z0-9-]{1,64}") || RESERVED_HEADERS.contains(lower)) {
        throw new IllegalArgumentException(
            key
                + " must be a plain header name (letters, digits, hyphen) that is not used for"
                + " credentials or protocol state: "
                + value);
      }
      return h;
    }

    boolean groupAllowed(String group) {
      for (String pattern : allowedGroups) {
        if (pattern.endsWith("*")
            ? group.startsWith(pattern.substring(0, pattern.length() - 1))
            : group.equals(pattern)) {
          return true;
        }
      }
      return false;
    }
  }

  /** Headers that carry credentials or protocol state and must never double as an assertion. */
  private static final Set<String> RESERVED_HEADERS =
      Set.of(
          "authorization",
          "proxy-authorization",
          "cookie",
          "host",
          "origin",
          "content-length",
          "content-type",
          "traceparent",
          "tracestate",
          "x-forwarded-for",
          "mcp-session-id",
          "mcp-protocol-version",
          "mcp-method",
          "mcp-name");

  /**
   * Outcome of applying the assertion to an authenticated request.
   *
   * @param caller the identity to govern the request as; null when refused
   * @param refusal why the request is refused (for the log only, never for the client); null when
   *     {@code caller} is set
   */
  public record Result(CallerIdentity caller, String refusal) {
    public boolean refused() {
      return caller == null;
    }

    static Result of(CallerIdentity caller) {
      return new Result(caller, null);
    }

    static Result refuse(String why) {
      return new Result(null, why);
    }
  }

  private final Settings settings;

  public IdentityAssertion(Settings settings) {
    this.settings = settings;
  }

  public Settings settings() {
    return settings;
  }

  /**
   * @param client the identity the resolver authenticated for this request
   * @param request header-only view of the request
   */
  public Result apply(CallerIdentity client, McpHttpRequest request) {
    int users = request.headerCount(settings.userHeader());
    int groupLists =
        settings.groupsHeader() == null ? 0 : request.headerCount(settings.groupsHeader());
    boolean asserts = users > 0 || groupLists > 0;
    boolean trusted =
        settings.trustedActors().contains(client.actor())
            && client.actorChain().isEmpty()
            && client.actor().equals(client.effectiveSubject());
    if (!trusted) {
      return asserts
          ? Result.refuse("identity assertion from a caller that is not a trusted asserting client")
          : Result.of(client);
    }
    if (users == 0) {
      if (groupLists > 0) {
        return Result.refuse("groups were asserted without a user");
      }
      return settings.required()
          ? Result.refuse("the asserting client sent no asserted user")
          : Result.of(client);
    }
    if (users != 1 || groupLists > 1) {
      return Result.refuse("an assertion header was repeated");
    }
    String user = request.header(settings.userHeader()).strip();
    if (!plainUser(user)) {
      return Result.refuse("the asserted user is not a plain name");
    }
    if (ApprovalService.identityKey(user).equals(ApprovalService.identityKey(client.actor()))) {
      return Result.refuse("the asserted user is the asserting client itself");
    }
    Set<String> groups = new LinkedHashSet<>(settings.defaultGroups());
    if (groupLists == 1) {
      List<String> asserted = new ArrayList<>();
      for (String part : request.header(settings.groupsHeader()).split(",", -1)) {
        String g = part.strip();
        if (!g.isEmpty()) {
          asserted.add(g);
        }
      }
      if (asserted.size() > MAX_GROUPS) {
        return Result.refuse("more than " + MAX_GROUPS + " groups were asserted");
      }
      for (String g : asserted) {
        if (!plainGroup(g, false) || !settings.groupAllowed(g)) {
          return Result.refuse("an asserted group is not allowed for assertion");
        }
        groups.add(g);
      }
    }
    return Result.of(
        new CallerIdentity(
            client.actor(),
            user,
            groups,
            client.issuer(),
            "asserted:" + client.authMethod(),
            List.of(client.actor()),
            client.scopes()));
  }

  /** 1 to 128 characters: a letter or digit, then letters, digits and {@code . _ @ -}. */
  static boolean plainUser(String v) {
    if (v == null || v.isEmpty() || v.length() > 128 || !alphanumeric(v.charAt(0))) {
      return false;
    }
    for (int i = 1; i < v.length(); i++) {
      char c = v.charAt(i);
      if (!(alphanumeric(c) || c == '.' || c == '_' || c == '@' || c == '-')) {
        return false;
      }
    }
    return true;
  }

  /**
   * 1 to 128 characters: a letter or digit, then letters, digits and {@code . _ : @ / -}.
   *
   * @param prefix true for the fixed part of a pattern, which may end in a separator
   */
  static boolean plainGroup(String v, boolean prefix) {
    if (v == null || v.isEmpty() || v.length() > 128 || !alphanumeric(v.charAt(0))) {
      return false;
    }
    for (int i = 1; i < v.length(); i++) {
      char c = v.charAt(i);
      if (!(alphanumeric(c)
          || c == '.'
          || c == '_'
          || c == ':'
          || c == '@'
          || c == '/'
          || c == '-')) {
        return false;
      }
    }
    return prefix || alphanumeric(v.charAt(v.length() - 1));
  }

  private static boolean alphanumeric(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
  }
}
