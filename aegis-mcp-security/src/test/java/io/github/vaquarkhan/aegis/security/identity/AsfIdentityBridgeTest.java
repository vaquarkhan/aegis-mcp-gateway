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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.config.ConfigException;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.mcp.http.McpHttpRequest;
import io.github.vaquarkhan.aegis.security.perimeter.OwnServerPerimeter;
import io.github.vaquarkhan.aegis.security.perimeter.OwnServerSecuritySettings;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ASF identity bridge: a verified token that carries the ASF sign-in facts ({@code uid}, {@code
 * projects}, {@code pmcs}, {@code isMember}, {@code isChair}) resolves to a caller and groups. The
 * claim names and shapes are the ones the ASF OAuth service documents for its sign-in result.
 */
class AsfIdentityBridgeTest {

  @TempDir Path dir;

  private static final String SECRET_TEXT = "asf-bridge-test-secret-0123456789abcdef";
  private static final byte[] SECRET = SECRET_TEXT.getBytes(StandardCharsets.UTF_8);
  private static final long NOW = JwtVerifierTest.NOW;

  private static final List<JwtVerifier.ClaimGroupRule> ASF_RULES =
      List.of(
          new JwtVerifier.ClaimGroupRule("projects", "project:", null),
          new JwtVerifier.ClaimGroupRule("pmcs", "pmc:", null),
          new JwtVerifier.ClaimGroupRule("isMember", null, "asf-members"),
          new JwtVerifier.ClaimGroupRule("isChair", null, "asf-chairs"));

  private static JwtVerifier verifier(List<JwtVerifier.ClaimGroupRule> rules) {
    return new JwtVerifier(
        new JwtVerifier.Settings(
            "https://llmao.apache.example",
            "https://aegis.apache.example/mcp",
            Set.of("HS256"),
            SECRET,
            null,
            null,
            "uid",
            60,
            3600,
            30,
            rules),
        new JwtVerifierTest.MutableClock());
  }

  /** The documented ASF sign-in result for one committer, wrapped in a token's standard claims. */
  private static Map<String, Object> janedoe() {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("iss", "https://llmao.apache.example");
    c.put("aud", "https://aegis.apache.example/mcp");
    c.put("iat", NOW);
    c.put("exp", NOW + 300);
    c.put("uid", "janedoe");
    c.put("fullname", "Jane Maria Doe");
    c.put("email", "janedoe@apache.org");
    c.put("isMember", false);
    c.put("isChair", true);
    c.put("pmcs", List.of("httpd", "openoffice", "zeppelin"));
    c.put("projects", List.of("accumulo", "httpd", "ignite", "openoffice", "zeppelin"));
    return c;
  }

  private static String token(Map<String, Object> claims) throws Exception {
    return JwtVerifierTest.sign(Map.of("alg", "HS256", "typ", "JWT"), claims, SECRET);
  }

  @Test
  void anAsfShapedTokenResolvesToTheCommitterAndTheirProjectAndCommitteeGroups() throws Exception {
    CallerIdentity id = verifier(ASF_RULES).verify(token(janedoe()));
    assertEquals("janedoe", id.actor(), "the uid is the caller");
    assertEquals("janedoe", id.effectiveSubject());
    assertEquals(
        Set.of(
            "project:accumulo",
            "project:httpd",
            "project:ignite",
            "project:openoffice",
            "project:zeppelin",
            "pmc:httpd",
            "pmc:openoffice",
            "pmc:zeppelin",
            "asf-chairs"),
        id.groups());
    assertFalse(id.groups().contains("asf-members"), "isMember is false");
    assertEquals("https://llmao.apache.example", id.issuer());
    assertTrue(id.actorChain().isEmpty(), "a committer's own token is not a delegated identity");
  }

  @Test
  void aUserOutsideAProjectDoesNotGetThatProjectsGroups() throws Exception {
    JwtVerifier v = verifier(ASF_RULES);
    CallerIdentity jane = v.verify(token(janedoe()));
    assertFalse(jane.groups().contains("project:flink"));
    assertFalse(jane.groups().contains("pmc:flink"));
    assertFalse(jane.groups().contains("pmc:accumulo"), "a committer who is not on the committee");
    assertFalse(jane.groups().contains("pmc:ignite"));

    Map<String, Object> newcomer = janedoe();
    newcomer.put("uid", "newbie");
    newcomer.put("projects", List.of());
    newcomer.put("pmcs", List.of());
    newcomer.put("isChair", false);
    assertEquals(Set.of(), v.verify(token(newcomer)).groups(), "no project, no group");

    Map<String, Object> bare = janedoe();
    for (String k : List.of("projects", "pmcs", "isMember", "isChair")) {
      bare.remove(k);
    }
    assertEquals(Set.of(), v.verify(token(bare)).groups(), "absent claims grant nothing");

    Map<String, Object> member = janedoe();
    member.put("isMember", true);
    assertTrue(v.verify(token(member)).groups().contains("asf-members"));
  }

  @Test
  void aClaimOfTheWrongShapeRefusesTheTokenInsteadOfGuessing() throws Exception {
    JwtVerifier v = verifier(ASF_RULES);
    Map<String, Map<String, Object>> bad = new LinkedHashMap<>();
    bad.put("claim projects holds a value that is not a name", with("projects", List.of("a b")));
    bad.put("claim pmcs holds a value that is not a name", with("pmcs", List.of("flink", 7L)));
    bad.put("claim projects must be a string or a list of strings", with("projects", 12L));
    bad.put("claim isMember must be a boolean", with("isMember", "true"));
    bad.put("claim isChair must be a boolean", with("isChair", 1L));
    for (Map.Entry<String, Map<String, Object>> e : bad.entrySet()) {
      String tok = token(e.getValue());
      assertEquals(
          e.getKey(),
          assertThrows(IllegalArgumentException.class, () -> v.verify(tok)).getMessage());
    }
    // Names that could be mistaken for another group, a pattern or a second value are refused.
    for (String name :
        List.of("", "flink,kafka", "flink kafka", "pmc:flink", "*", "flink/*", "x".repeat(129))) {
      String tok = token(with("projects", List.of(name)));
      assertThrows(IllegalArgumentException.class, () -> v.verify(tok), "refused: " + name);
    }
    // A single string is one project, never split on spaces or commas.
    assertEquals(
        Set.of("project:flink", "asf-chairs"),
        v.verify(token(withOnly("projects", "flink"))).groups());
  }

  @Test
  void mappedGroupsAddToTheGroupsClaimAndTheSubjectClaimIsExact() throws Exception {
    Map<String, Object> c = janedoe();
    c.put("groups", List.of("rai-pilot"));
    c.put("sub", "someone-else");
    CallerIdentity id = verifier(ASF_RULES).verify(token(c));
    assertEquals("janedoe", id.actor(), "subjectClaim: uid is used, not sub");
    assertTrue(id.groups().contains("rai-pilot"));
    assertTrue(id.groups().contains("project:httpd"));

    // Without rules nothing is mapped: the same token yields only the groups claim.
    assertEquals(Set.of("rai-pilot"), verifier(List.of()).verify(token(c)).groups());

    Map<String, Object> noUid = janedoe();
    noUid.remove("uid");
    String tok = token(noUid);
    assertEquals(
        "subject claim missing",
        assertThrows(IllegalArgumentException.class, () -> verifier(ASF_RULES).verify(tok))
            .getMessage());
  }

  @Test
  void aNestedOpaqueTeamIdIsMappedExactlyAndAnUnknownIdGrantsNothing() throws Exception {
    // The shape a model gateway signs for a tool call: the person in sub, its team id in act.sub.
    String flinkTeam = "e0664a8f-b969-447d-af13-d092679e8acc";
    JwtVerifier v =
        verifier(
            List.of(
                new JwtVerifier.ClaimGroupRule(
                    "/act/sub", null, null, Map.of(flinkTeam, "project:flink"))));
    Map<String, Object> c = janedoe();
    c.put("act", Map.of("sub", flinkTeam));
    CallerIdentity id = v.verify(token(c));
    assertEquals(Set.of("project:flink"), id.groups());
    assertEquals("janedoe", id.effectiveSubject());
    assertEquals(flinkTeam, id.actor(), "the team is the acting party");
    assertEquals(List.of(flinkTeam), id.actorChain(), "so the identity is delegated");

    c.put("act", Map.of("sub", "d2f7c58a-8378-488e-a762-f730ce74c8ab"));
    assertEquals(Set.of(), v.verify(token(c)).groups(), "a team that is not listed gets no group");
    c.remove("act");
    assertEquals(Set.of(), v.verify(token(c)).groups(), "no act claim, no group");
    c.put("act", "not-an-object");
    assertEquals(Set.of(), v.verify(token(c)).groups());

    for (String path : List.of("/", "/act//sub", "/act/", "/a~1b")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new JwtVerifier.ClaimGroupRule(path, null, null, Map.of("x", "g")),
          path);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new JwtVerifier.ClaimGroupRule("team", "t:", null, Map.of("x", "g")),
        "prefix and map together");
    assertThrows(
        IllegalArgumentException.class,
        () -> new JwtVerifier.ClaimGroupRule("team", null, null, Map.of("x", "two words")));
  }

  @Test
  void aSecondIssuerIsTriedOnlyWhenTheFirstRefusesAndNeitherAcceptsTheOthersTokens()
      throws Exception {
    Map<String, String> env =
        Map.of(
            "ASF_BRIDGE_SECRET",
            SECRET_TEXT,
            "OTHER_SECRET",
            "another-issuer-secret-0123456789abcdef");
    String config =
        """
        {"listen":{"host":"127.0.0.1","port":0},
         "identity":{"type":"jwt",
           "jwt":{"issuer":"https://gateway.example","audience":"aegis",
             "algorithms":["HS256"],"hmacSecretEnv":"OTHER_SECRET"},
           "secondary":{"jwt":{"issuer":"https://llmao.apache.example",
             "audience":"https://aegis.apache.example/mcp",
             "algorithms":["HS256"],"hmacSecretEnv":"ASF_BRIDGE_SECRET","subjectClaim":"uid",
             "claimGroups":[{"claim":"pmcs","prefix":"pmc:"}]}}}}""";
    OwnServerPerimeter perimeter =
        new OwnServerPerimeter(
            OwnServerSecuritySettings.parse(
                Json.parseObject(config), dir, env::get, new JwtVerifierTest.MutableClock()));
    // A portal token (second issuer) is accepted and mapped by the second issuer's rules.
    OwnServerPerimeter.Admission portal =
        perimeter.admit(OwnServerPerimeter.RouteGroup.ADMIN, bearer(token(janedoe())));
    assertTrue(portal.allowed());
    assertEquals("https://llmao.apache.example", portal.caller().issuer());
    assertTrue(portal.caller().groups().contains("pmc:httpd"));
    // The same claims signed with the second issuer's key but naming the first issuer: refused.
    Map<String, Object> forged = janedoe();
    forged.put("iss", "https://gateway.example");
    forged.put("aud", "aegis");
    forged.put("sub", "janedoe");
    assertEquals(
        401, perimeter.admit(OwnServerPerimeter.RouteGroup.ADMIN, bearer(token(forged))).status());
    // A first-issuer token is accepted by the first issuer and carries none of the portal groups.
    String first =
        JwtVerifierTest.sign(
            Map.of("alg", "HS256", "typ", "JWT"),
            forged,
            env.get("OTHER_SECRET").getBytes(StandardCharsets.UTF_8));
    OwnServerPerimeter.Admission gateway =
        perimeter.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(first));
    assertTrue(gateway.allowed());
    assertEquals("https://gateway.example", gateway.caller().issuer());
    assertEquals(Set.of(), gateway.caller().groups());
  }

  @Test
  void aSecondIssuerComesWithAStartupWarningThatAPersonNeedsOneNameOnBothIssuers()
      throws Exception {
    Map<String, String> env =
        Map.of(
            "ASF_BRIDGE_SECRET",
            SECRET_TEXT,
            "OTHER_SECRET",
            "another-issuer-secret-0123456789abcdef");
    String primary =
        """
        "jwt":{"issuer":"https://gateway.example","audience":"aegis",
          "algorithms":["HS256"],"hmacSecretEnv":"OTHER_SECRET"}""";
    String secondary =
        """
        ,"secondary":{"jwt":{"issuer":"https://llmao.apache.example",
          "audience":"https://aegis.apache.example/mcp",
          "algorithms":["HS256"],"hmacSecretEnv":"ASF_BRIDGE_SECRET","subjectClaim":"uid"}}""";
    String head = "{\"listen\":{\"host\":\"127.0.0.1\",\"port\":0},\"identity\":{\"type\":\"jwt\",";
    OwnServerSecuritySettings two =
        OwnServerSecuritySettings.parse(
            Json.parseObject(head + primary + secondary + "}}"),
            dir,
            env::get,
            new JwtVerifierTest.MutableClock());
    assertEquals(
        List.of(OwnServerSecuritySettings.SECOND_ISSUER_WARNING),
        two.startupWarnings(),
        "separation of duties compares names, and nothing links a name across issuers");
    String warning = two.startupWarnings().get(0);
    assertTrue(warning.contains("host.identity.secondary.jwt"), warning);
    assertTrue(warning.contains("same name on both issuers"), warning);
    assertTrue(warning.contains("operator's duty"), warning);

    OwnServerSecuritySettings one =
        OwnServerSecuritySettings.parse(
            Json.parseObject(head + primary + "}}"),
            dir,
            env::get,
            new JwtVerifierTest.MutableClock());
    assertEquals(List.of(), one.startupWarnings(), "one issuer, nothing to warn about");
  }

  @Test
  void rulesAreValidatedWhenConfigured() {
    assertThrows(
        IllegalArgumentException.class, () -> new JwtVerifier.ClaimGroupRule("", "p:", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new JwtVerifier.ClaimGroupRule("projects", null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new JwtVerifier.ClaimGroupRule("projects", "p:", "members"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new JwtVerifier.ClaimGroupRule("projects", "has space:", null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            verifier(
                List.of(
                    new JwtVerifier.ClaimGroupRule("projects", "project:", null),
                    new JwtVerifier.ClaimGroupRule("projects", "p:", null))));
  }

  @Test
  void theDocumentedConfigMapsTheSameTokenAtThePerimeter() throws Exception {
    Map<String, String> env = Map.of("ASF_BRIDGE_SECRET", SECRET_TEXT);
    String config =
        """
        {"listen":{"host":"127.0.0.1","port":0},
         "identity":{"type":"jwt","jwt":{
           "issuer":"https://llmao.apache.example",
           "audience":"https://aegis.apache.example/mcp",
           "algorithms":["HS256"],"hmacSecretEnv":"ASF_BRIDGE_SECRET",
           "subjectClaim":"uid",
           "claimGroups":[
             {"claim":"projects","prefix":"project:"},
             {"claim":"pmcs","prefix":"pmc:"},
             {"claim":"isMember","whenTrue":"asf-members"},
             {"claim":"isChair","whenTrue":"asf-chairs"}]}},
         "routes":{"mcpGroups":["project:httpd","project:flink"]}}""";
    OwnServerSecuritySettings settings =
        OwnServerSecuritySettings.parse(
            Json.parseObject(config), dir, env::get, new JwtVerifierTest.MutableClock());
    OwnServerPerimeter perimeter = new OwnServerPerimeter(settings);

    OwnServerPerimeter.Admission jane =
        perimeter.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(token(janedoe())));
    assertTrue(jane.allowed());
    assertEquals("janedoe", jane.caller().actor());
    assertTrue(jane.caller().groups().contains("pmc:zeppelin"));

    // A committer of neither project is authenticated but not admitted to this route.
    Map<String, Object> other = janedoe();
    other.put("uid", "otheruser");
    other.put("projects", List.of("accumulo"));
    other.put("pmcs", List.of());
    OwnServerPerimeter.Admission refused =
        perimeter.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(token(other)));
    assertFalse(refused.allowed());
    assertEquals(403, refused.status());

    // Misconfiguration stops startup with the path of the bad entry.
    ConfigException bad =
        assertThrows(
            ConfigException.class,
            () ->
                OwnServerSecuritySettings.parse(
                    Json.parseObject(config.replace("\"prefix\":\"pmc:\"", "\"prefx\":\"pmc:\"")),
                    dir,
                    env::get,
                    Clock.systemUTC()));
    assertTrue(bad.getMessage().contains("claimGroups[1]"), bad.getMessage());
  }

  @Test
  void aTeamMapReadFromAFileBehavesLikeAnInlineMap() throws Exception {
    Map<String, String> env = Map.of("ASF_BRIDGE_SECRET", SECRET_TEXT);
    String flinkTeam = "e0664a8f-b969-447d-af13-d092679e8acc";
    Files.writeString(dir.resolve("teams.json"), "{\"" + flinkTeam + "\": \"project:flink\"}");
    String config =
        """
        {"listen":{"host":"127.0.0.1","port":0},
         "identity":{"type":"jwt","jwt":{
           "issuer":"https://llmao.apache.example",
           "audience":"https://aegis.apache.example/mcp",
           "algorithms":["HS256"],"hmacSecretEnv":"ASF_BRIDGE_SECRET",
           "subjectClaim":"uid",
           "claimGroups":[{"claim":"/act/sub","mapFile":"teams.json"}]}}}""";
    OwnServerPerimeter perimeter =
        new OwnServerPerimeter(
            OwnServerSecuritySettings.parse(
                Json.parseObject(config), dir, env::get, new JwtVerifierTest.MutableClock()));
    Map<String, Object> c = janedoe();
    c.remove("projects");
    c.remove("pmcs");
    c.put("act", Map.of("sub", flinkTeam));
    OwnServerPerimeter.Admission listed =
        perimeter.admit(OwnServerPerimeter.RouteGroup.MCP, bearer(token(c)));
    assertTrue(listed.allowed());
    assertTrue(
        listed.caller().groups().contains("project:flink"), listed.caller().groups().toString());
    c.put("act", Map.of("sub", "d2f7c58a-8378-488e-a762-f730ce74c8ab"));
    assertFalse(
        perimeter
            .admit(OwnServerPerimeter.RouteGroup.MCP, bearer(token(c)))
            .caller()
            .groups()
            .contains("project:flink"),
        "a team that is not in the file gets no group");

    // Each of these stops startup, and names what is wrong.
    Map<String, String> broken = new LinkedHashMap<>();
    broken.put(
        config.replace(
            "\"mapFile\":\"teams.json\"", "\"mapFile\":\"teams.json\",\"map\":{\"x\":\"g\"}"),
        "cannot be combined with map");
    broken.put(config.replace("teams.json", "missing.json"), "is not a file");
    Files.writeString(dir.resolve("empty.json"), "{}");
    broken.put(config.replace("teams.json", "empty.json"), "holds no entry");
    Files.writeString(dir.resolve("spaced.json"), "{\"team-9\": \"two words\"}");
    broken.put(config.replace("teams.json", "spaced.json"), "entry 'team-9'");
    Files.writeString(dir.resolve("nested.json"), "{\"team-9\": [\"project:flink\"]}");
    broken.put(config.replace("teams.json", "nested.json"), "entry 'team-9'");
    Files.writeString(dir.resolve("list.json"), "[1, 2]");
    broken.put(config.replace("teams.json", "list.json"), "is not a JSON object");
    for (Map.Entry<String, String> e : broken.entrySet()) {
      ConfigException bad =
          assertThrows(
              ConfigException.class,
              () ->
                  OwnServerSecuritySettings.parse(
                      Json.parseObject(e.getKey()), dir, env::get, Clock.systemUTC()),
              e.getValue());
      assertTrue(bad.getMessage().contains("mapFile"), bad.getMessage());
      assertTrue(bad.getMessage().contains(e.getValue()), bad.getMessage());
    }
  }

  private static Map<String, Object> with(String claim, Object value) {
    Map<String, Object> c = janedoe();
    c.put(claim, value);
    return c;
  }

  private static Map<String, Object> withOnly(String claim, Object value) {
    Map<String, Object> c = janedoe();
    c.remove("pmcs");
    c.put(claim, value);
    return c;
  }

  private static McpHttpRequest bearer(String token) {
    return new McpHttpRequest(
        "POST", "", Map.of("Authorization", List.of("Bearer " + token)), new byte[0]);
  }
}
