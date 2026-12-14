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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.config.ConfigException;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.security.perimeter.OwnServerPerimeter;
import io.github.vaquarkhan.aegis.security.perimeter.OwnServerSecuritySettings;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Trusted-proxy identity assertion: who may assert, what an asserted identity looks like, and every
 * way an assertion is refused.
 */
class IdentityAssertionTest {

  @TempDir Path dir;

  private static final CallerIdentity GOVERNOR =
      CallerIdentity.of("rai-governor", Set.of("agent-runtimes"), "aegis-static", "static-token");
  private static final CallerIdentity DEV =
      CallerIdentity.of("dev", Set.of("project:flink"), "aegis-static", "static-token");

  private static IdentityAssertion assertion(boolean required) {
    return new IdentityAssertion(
        new IdentityAssertion.Settings(
            Set.of("rai-governor"),
            "X-Aegis-User",
            "X-Aegis-Groups",
            List.of("project:*", "pmc:*", "rai-pilot"),
            Set.of("rai-users"),
            required));
  }

  private static McpHttpRequest request(String user, String... groupHeaderValues) {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    headers.put("Authorization", List.of("Bearer irrelevant-here"));
    if (user != null) {
      headers.put("x-aegis-user", List.of(user));
    }
    if (groupHeaderValues.length > 0) {
      headers.put("X-Aegis-Groups", List.of(groupHeaderValues));
    }
    return new McpHttpRequest("POST", "", headers, new byte[0]);
  }

  @Test
  void aTrustedClientAssertsADelegatedIdentityWithOnlyAllowedGroups() {
    IdentityAssertion.Result r =
        assertion(true).apply(GOVERNOR, request("alice", "project:flink, pmc:flink ,rai-pilot"));
    assertFalse(r.refused(), r.refusal());
    CallerIdentity alice = r.caller();
    assertEquals("alice", alice.effectiveSubject(), "the asserted user is who the call acts for");
    assertEquals("rai-governor", alice.actor(), "the authenticated client stays the actor");
    assertEquals(List.of("rai-governor"), alice.actorChain(), "always a delegated identity");
    assertEquals(Set.of("rai-users", "project:flink", "pmc:flink", "rai-pilot"), alice.groups());
    assertFalse(alice.groups().contains("agent-runtimes"), "the client's own groups do not carry");
    assertEquals("aegis-static", alice.issuer());
    assertEquals("asserted:static-token", alice.authMethod());
    assertFalse(
        alice.authMethod().startsWith("jwt:"),
        "the client's token must never be offered for exchange as the user's token");

    // Two users through one client are two principals for rate limits, sessions and approvals.
    CallerIdentity bob = assertion(true).apply(GOVERNOR, request("bob")).caller();
    assertEquals(Set.of("rai-users"), bob.groups(), "no groups header: default groups only");
    assertNotEquals(alice.principalKey(), bob.principalKey());
    assertNotEquals(alice.principalKey(), GOVERNOR.principalKey());
  }

  @Test
  void anAssertionFromAnyoneElseIsRefusedNotIgnored() {
    IdentityAssertion a = assertion(true);
    assertTrue(a.apply(DEV, request("alice")).refused(), "not a trusted client");
    assertTrue(a.apply(DEV, request(null, "pmc:flink")).refused(), "groups alone count too");
    // Without assertion headers an ordinary caller is simply itself.
    assertEquals(DEV, a.apply(DEV, request(null)).caller());

    // A delegated token cannot add a second hop, even when its actor name is trusted.
    CallerIdentity delegated =
        new CallerIdentity(
            "rai-governor", "mallory", Set.of(), "idp", "jwt:RS256", List.of("rai-governor"));
    assertTrue(a.apply(delegated, request("alice")).refused());
    // The trusted name must match exactly: no case folding, no trimming.
    CallerIdentity lookalike =
        CallerIdentity.of("RAI-Governor", Set.of(), "aegis-static", "static-token");
    assertTrue(a.apply(lookalike, request("alice")).refused());
  }

  @Test
  void malformedOrOverreachingAssertionsAreRefused() {
    IdentityAssertion a = assertion(true);
    for (String user :
        List.of(
            "",
            " ",
            "alice smith",
            "alice,bob",
            "alice\tbob",
            "-alice",
            "al/ice",
            "alice;admin",
            "a".repeat(129),
            "rai-governor",
            "RAI-GOVERNOR")) {
      assertTrue(a.apply(GOVERNOR, request(user)).refused(), "refused user: [" + user + "]");
    }
    for (String groups :
        List.of(
            "approvers",
            "project:flink,approvers",
            "pmc",
            "project:",
            "project:fl ink",
            "project:*",
            "rai-pilot-admins",
            "project:flink;x")) {
      assertTrue(a.apply(GOVERNOR, request("alice", groups)).refused(), "refused: " + groups);
    }
    // A repeated header is ambiguous: an intermediary and the client may disagree.
    Map<String, List<String>> twoUsers = new LinkedHashMap<>();
    twoUsers.put("X-Aegis-User", List.of("alice", "bob"));
    assertTrue(a.apply(GOVERNOR, new McpHttpRequest("POST", "", twoUsers, new byte[0])).refused());
    assertTrue(a.apply(GOVERNOR, request("alice", "project:a", "project:b")).refused());
    assertTrue(a.apply(GOVERNOR, request(null, "project:flink")).refused(), "groups without user");

    StringBuilder many = new StringBuilder();
    for (int i = 0; i <= IdentityAssertion.MAX_GROUPS; i++) {
      many.append(i == 0 ? "" : ",").append("project:p").append(i);
    }
    assertTrue(a.apply(GOVERNOR, request("alice", many.toString())).refused());
    // Empty items are skipped; a trailing comma is not an error.
    assertEquals(
        Set.of("rai-users", "project:flink"),
        a.apply(GOVERNOR, request("alice", "project:flink,,")).caller().groups());
  }

  @Test
  void aTrustedClientWithoutAnAssertedUserIsRefusedUnlessTheOperatorAllowsIt() {
    assertTrue(assertion(true).apply(GOVERNOR, request(null)).refused());
    IdentityAssertion.Result lenient = assertion(false).apply(GOVERNOR, request(null));
    assertFalse(lenient.refused());
    assertEquals(GOVERNOR, lenient.caller(), "served as the client itself, with its own groups");
    assertNull(lenient.refusal());
  }

  @Test
  void settingsRefuseUnsafeConfiguration() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new IdentityAssertion.Settings(Set.of(), "X-User", null, List.of(), Set.of(), true));
    assertThrows(
        IllegalArgumentException.class,
        () -> new IdentityAssertion.Settings(Set.of("c"), null, null, List.of(), Set.of(), true));
    for (String header : List.of("Authorization", "Cookie", "X-Forwarded-For", "bad header")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new IdentityAssertion.Settings(Set.of("c"), header, null, List.of(), Set.of(), true),
          header);
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new IdentityAssertion.Settings(
                Set.of("c"), "X-User", "x-user", List.of("project:*"), Set.of(), true),
        "the two headers must differ");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new IdentityAssertion.Settings(
                Set.of("c"), "X-User", "X-Groups", List.of(), Set.of(), true),
        "a groups header without an allow list would accept any group");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new IdentityAssertion.Settings(
                Set.of("c"), "X-User", null, List.of("project:*"), Set.of(), true),
        "an allow list without a groups header is inert");
    for (String pattern : List.of("*", "", "pro*ject", "*:flink", "project: *")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new IdentityAssertion.Settings(
                  Set.of("c"), "X-User", "X-Groups", List.of(pattern), Set.of(), true),
          "pattern: [" + pattern + "]");
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new IdentityAssertion.Settings(
                Set.of("c"), "X-User", null, List.of(), Set.of("two words"), true));
  }

  @Test
  void thePerimeterAppliesItAfterAuthenticationOnEveryRoute() {
    Map<String, String> env =
        Map.of(
            "GOVERNOR_TOKEN", "governor-token-0123456789",
            "DEV_TOKEN", "developer-token-0123456789");
    String config =
        """
        {"listen":{"host":"127.0.0.1","port":0},
         "identity":{"type":"static",
           "static":{"tokens":[
             {"tokenEnv":"GOVERNOR_TOKEN","actor":"rai-governor","groups":["agent-runtimes"]},
             {"tokenEnv":"DEV_TOKEN","actor":"dev","groups":["project:flink"]}]},
           "assertion":{"trustedActors":["rai-governor"],
             "userHeader":"X-Aegis-User","groupsHeader":"X-Aegis-Groups",
             "allowedGroups":["project:*","pmc:*"]}},
         "routes":{"mcpGroups":["project:flink"],"adminGroups":["pmc:flink"]}}""";
    OwnServerSecuritySettings settings =
        OwnServerSecuritySettings.parse(Json.parseObject(config), dir, env::get, Clock.systemUTC());
    assertTrue(settings.assertion().settings().required(), "required is the default");
    OwnServerPerimeter p = new OwnServerPerimeter(settings);

    OwnServerPerimeter.Admission alice =
        p.admit(
            OwnServerPerimeter.RouteGroup.MCP,
            bearer(env.get("GOVERNOR_TOKEN"), "alice", "project:flink"));
    assertTrue(alice.allowed());
    assertEquals("alice", alice.caller().effectiveSubject());
    assertEquals("rai-governor", alice.caller().actor());

    // Route groups are the asserted user's groups: a user outside the project is not admitted,
    // and the proxy's own group does not admit anyone.
    OwnServerPerimeter.Admission outsider =
        p.admit(
            OwnServerPerimeter.RouteGroup.MCP,
            bearer(env.get("GOVERNOR_TOKEN"), "carol", "project:kafka"));
    assertFalse(outsider.allowed());
    assertEquals(403, outsider.status());

    // The admin route sees the asserted identity too.
    assertTrue(
        p.admit(
                OwnServerPerimeter.RouteGroup.ADMIN,
                bearer(env.get("GOVERNOR_TOKEN"), "fiona", "pmc:flink"))
            .allowed());
    assertFalse(
        p.admit(
                OwnServerPerimeter.RouteGroup.ADMIN,
                bearer(env.get("GOVERNOR_TOKEN"), "alice", "project:flink"))
            .allowed());

    // Refusals are 403 with a fixed message; the reason is logged, never returned.
    OwnServerPerimeter.Admission spoof =
        p.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(env.get("DEV_TOKEN"), "alice", null));
    assertFalse(spoof.allowed());
    assertEquals(403, spoof.status());
    assertEquals("identity assertion refused", spoof.publicMessage());
    OwnServerPerimeter.Admission noUser =
        p.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(env.get("GOVERNOR_TOKEN"), null, null));
    assertEquals(403, noUser.status());
    assertEquals("identity assertion refused", noUser.publicMessage());

    // An ordinary caller without assertion headers is unaffected, and a bad token is still 401.
    assertTrue(
        p.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(env.get("DEV_TOKEN"), null, null))
            .allowed());
    assertEquals(
        401,
        p.admit(OwnServerPerimeter.RouteGroup.MCP, bearer("wrong-token-0123456789", "alice", null))
            .status(),
        "assertion never replaces authentication");
  }

  @Test
  void configurationErrorsNameTheKey() {
    Map<String, String> env = Map.of("T", "token-0123456789abcdef");
    String base =
        """
        {"identity":{"type":"static","static":{"tokens":[{"tokenEnv":"T","actor":"c"}]},
          "assertion":%s}}""";
    for (String assertion :
        List.of(
            "{\"trustedActors\":[\"c\"]}",
            "{\"userHeader\":\"X-User\"}",
            "{\"trustedActors\":[\"c\"],\"userHeader\":\"Authorization\"}",
            "{\"trustedActors\":[\"c\"],\"userHeader\":\"X-User\",\"groupsHeader\":\"X-Groups\"}",
            "{\"trustedActors\":[\"c\"],\"userHeader\":\"X-User\",\"groupsHeader\":\"X-Groups\","
                + "\"allowedGroups\":[\"*\"]}",
            "{\"required\":false}",
            "{\"allowedGroups\":[\"project:*\"]}",
            "{\"trustedActors\":[\"c\"],\"userHeader\":\"X-User\",\"trustedActor\":[\"d\"]}")) {
      ConfigException e =
          assertThrows(
              ConfigException.class,
              () ->
                  OwnServerSecuritySettings.parse(
                      Json.parseObject(base.formatted(assertion)),
                      dir,
                      env::get,
                      Clock.systemUTC()),
              assertion);
      assertTrue(e.getMessage().contains("assertion"), e.getMessage());
    }
    // No assertion section: the feature is off.
    assertNull(
        OwnServerSecuritySettings.parse(
                Json.parseObject(
                    "{\"identity\":{\"type\":\"static\",\"static\":{\"tokens\":"
                        + "[{\"tokenEnv\":\"T\",\"actor\":\"c\"}]}}}"),
                dir,
                env::get,
                Clock.systemUTC())
            .assertion());
  }

  private static McpHttpRequest bearer(String token, String user, String groups) {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    headers.put("Authorization", List.of("Bearer " + token));
    if (user != null) {
      headers.put("X-Aegis-User", List.of(user));
    }
    if (groups != null) {
      headers.put("X-Aegis-Groups", List.of(groups));
    }
    return new McpHttpRequest("POST", "", headers, new byte[0]);
  }
}
