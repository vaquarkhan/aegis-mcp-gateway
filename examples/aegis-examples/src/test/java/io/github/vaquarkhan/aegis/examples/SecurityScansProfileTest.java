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
package io.github.vaquarkhan.aegis.examples;

import static io.github.vaquarkhan.aegis.examples.ExampleConfigsTest.call;
import static io.github.vaquarkhan.aegis.examples.ExampleConfigsTest.validateApprovePromote;
import static io.github.vaquarkhan.aegis.examples.ExampleConfigsTest.who;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.vaquarkhan.aegis.config.BuildContext;
import io.github.vaquarkhan.aegis.config.ConfigLoader;
import io.github.vaquarkhan.aegis.config.Gateway;
import io.github.vaquarkhan.aegis.config.GatewayFactory;
import io.github.vaquarkhan.aegis.engine.CallOutcome;
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.audit.AuditChainVerifier;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.CallerIdentity;
import io.github.vaquarkhan.aegis.engine.model.ControlTokens;
import io.github.vaquarkhan.aegis.engine.model.DenyCodes;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract test for the shipped security-scans profile: GitHub Code Scanning, Dependabot and Secret
 * Scanning REST APIs, three roles.
 */
class SecurityScansProfileTest {

  private static final String ENGINE = "security-scans";
  private static final String TOKEN = "not-a-real-credential";
  private static final String AUTH = " auth=Bearer " + TOKEN;
  private static final String REPO = "/repos/apache/example";
  private static final String ALERT = REPO + "/code-scanning/alerts/7";
  private static final String ANALYSIS = REPO + "/code-scanning/analyses/9001";
  private static final String DEPENDABOT = REPO + "/dependabot/alerts/12";
  private static final String SECRET = REPO + "/secret-scanning/alerts/3";
  private static final String LEAKED = "not-a-real-leaked-secret-value";

  // The example groups of the shipped policy: a reader, a triager, a maintainer and an approver.
  private static final CallerIdentity READER = who("rita", "security-scans-readers");
  private static final CallerIdentity TRIAGER = who("tariq", "project:example");
  private static final CallerIdentity MAINTAINER = who("mona", "security-scans-maintainers");
  private static final CallerIdentity APPROVER = who("petra", "pmc:example");
  private static final CallerIdentity OUTSIDER = who("otto");

  @TempDir Path dir;

  /** The two variables the profile names: the approval signing key and the GitHub token. */
  private static String env(String name) {
    return switch (name) {
      case "AEGIS_SIGNING_KEY" -> "example-signing-key-0123456789-abcdefghij";
      case "SECURITY_SCANS_GITHUB_TOKEN" -> TOKEN;
      default -> null;
    };
  }

  /** GitHub security REST API shapes, written from the API reference and not from the profile. */
  private static RestRouteContractHarness githubSecurityApi() throws Exception {
    String alert = "{\"number\":7,\"state\":\"open\",\"rule\":{\"id\":\"java/sql-injection\"}}";
    String instance = "{\"ref\":\"refs/heads/main\",\"state\":\"open\"}";
    String dependabot = "{\"number\":12,\"state\":\"open\",\"dependency\":{\"package\":{}}}";
    // GitHub answers a secret scanning update with the whole alert, secret included.
    String secret = "{\"number\":3,\"state\":\"resolved\",\"secret\":\"" + LEAKED + "\"}";
    String analysis = "{\"id\":9001,\"ref\":\"refs/heads/main\",\"tool\":{\"name\":\"CodeQL\"}}";
    String repo = "/repos/[^/]+/[^/]+";
    return new RestRouteContractHarness()
        .route("GET", repo + "/code-scanning/alerts", 200, "[" + alert + "]")
        .route("GET", repo + "/code-scanning/alerts/[0-9]+", 200, alert)
        .route("PATCH", repo + "/code-scanning/alerts/[0-9]+", 200, alert)
        .route("GET", repo + "/code-scanning/alerts/[0-9]+/instances", 200, "[" + instance + "]")
        .route("GET", repo + "/dependabot/alerts", 200, "[" + dependabot + "]")
        .route("PATCH", repo + "/dependabot/alerts/[0-9]+", 200, dependabot)
        .route("PATCH", repo + "/secret-scanning/alerts/[0-9]+", 200, secret)
        .route("GET", repo + "/code-scanning/analyses/[0-9]+", 200, analysis)
        .route(
            "DELETE",
            repo + "/code-scanning/analyses/[0-9]+",
            200,
            "{\"next_analysis_url\":null,\"confirm_delete_url\":null}");
  }

  /** The shipped file with two address rewrites: the API host and a loopback allowance. */
  private Gateway open(String url) throws Exception {
    String yaml = Files.readString(AdopterConfigurations.adapter(ENGINE));
    Map<String, String> swaps = new LinkedHashMap<>();
    swaps.put("baseUrl: https://api.github.com", "baseUrl: " + url);
    // The profile allows no private network at all. The harness listens on loopback, so only the
    // copy under test gets a loopback range. The gateway adds http from the rewritten baseUrl.
    swaps.put("schemes: [https]", "schemes: [https]\n  allowCidrs: [127.0.0.0/8]");
    for (Map.Entry<String, String> swap : swaps.entrySet()) {
      assertTrue(yaml.contains(swap.getKey()), ENGINE + " should contain " + swap.getKey());
      yaml = yaml.replace(swap.getKey(), swap.getValue());
    }
    Path copy = dir.resolve(ENGINE + ".yaml");
    Files.writeString(copy, yaml);
    BuildContext context = BuildContext.defaults(dir).withEnv(SecurityScansProfileTest::env);
    return GatewayFactory.build(copy, context);
  }

  private Run start() throws Exception {
    RestRouteContractHarness m = githubSecurityApi();
    try {
      return new Run(m, open(m.url()));
    } catch (Exception | Error e) {
      m.close();
      throw e;
    }
  }

  /** Arguments for the allow-listed repository apache/example, plus name and value pairs. */
  private static Map<String, Object> args(Object... pairs) {
    return repoArgs("apache", "example", pairs);
  }

  /** Arguments for any repository, plus name and value pairs. */
  private static Map<String, Object> repoArgs(String owner, String repo, Object... pairs) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("owner", owner);
    m.put("repo", repo);
    for (int i = 0; i < pairs.length; i += 2) {
      m.put((String) pairs[i], pairs[i + 1]);
    }
    return m;
  }

  /** The tool names the shipped file declares, read by the loader the catalog test uses. */
  private static Set<String> declaredTools() throws Exception {
    Set<String> names = new TreeSet<>();
    for (AdapterConfigsTest.Adapter a : AdapterConfigsTest.adapters()) {
      if (ENGINE.equals(a.engine())) {
        for (AdapterConfigsTest.Tool t : a.tools()) {
          names.add(t.name());
        }
      }
    }
    return names;
  }

  /** Every tool carries the repository resource built from its owner and repo arguments. */
  private static void assertRepositoryResource(String name, Map<String, Object> tool) {
    List<Object> rules = JsonValues.asList(tool.get("resources"));
    assertNotNull(rules, name + ": resources");
    assertEquals(1, rules.size(), name + ": one resource rule");
    Map<String, Object> rule = JsonValues.asObject(rules.get(0));
    assertEquals("github:repo", rule.get("type"), name);
    assertEquals(List.of("/owner", "/repo"), rule.get("pointers"), name);
    assertEquals("/", rule.get("join"), name);
  }

  /** One gateway over one contract harness, and the tools called through it. */
  private static final class Run implements AutoCloseable {
    private final RestRouteContractHarness m;
    private final Gateway g;
    private final Set<String> called = new TreeSet<>();

    Run(RestRouteContractHarness m, Gateway g) {
      this.m = m;
      this.g = g;
    }

    /** A call that must be allowed and must reach a documented route: what was sent. */
    String send(CallerIdentity caller, String tool, Map<String, Object> args) {
      CallOutcome o = call(g, caller, tool, args);
      assertTrue(o.allowed(), tool + " -> " + o.decision());
      assertFalse(o.result().isError(), tool + " -> " + m.last());
      called.add(tool);
      return m.last();
    }

    /** Dry run, an approval by someone else, then the approved call: what was sent. */
    String approved(CallerIdentity caller, String tool, Map<String, Object> args) {
      return approvedOutcome(caller, tool, args).sent();
    }

    /** As {@link #approved}, and also what the caller received back. */
    Approved approvedOutcome(CallerIdentity caller, String tool, Map<String, Object> args) {
      boolean destructive = tool.endsWith("_delete_analysis");
      CallOutcome o = validateApprovePromote(g, caller, APPROVER, tool, args, destructive);
      assertTrue(o.allowed(), tool + " -> " + o.decision());
      assertFalse(o.result().isError(), tool + " -> " + m.last());
      called.add(tool);
      return new Approved(m.last(), Json.write(o.result().body()));
    }

    /** The deny code of a call that must be refused before anything is sent. */
    String refused(CallerIdentity caller, String tool, Map<String, Object> args) {
      int before = m.requests.size();
      CallOutcome o = call(g, caller, tool, args);
      assertFalse(o.allowed(), tool + " must be refused for " + caller.actor());
      assertEquals(before, m.requests.size(), tool + ": nothing may be sent");
      return o.decision().code();
    }

    /** The HTTP-style status of an approval decision that must be refused. */
    int cannotApprove(String id, CallerIdentity caller) {
      ApprovalService approvals = g.engine().approvals();
      Class<ApprovalService.ApprovalException> refusal = ApprovalService.ApprovalException.class;
      return assertThrows(refusal, () -> approvals.decide(id, caller, true)).status();
    }

    int visibleTo(CallerIdentity caller) {
      return g.engine().listTools(caller).size();
    }

    @Override
    public void close() {
      g.close();
      m.close();
    }
  }

  /** The request an approved call sent, and the body the caller got back. */
  private record Approved(String sent, String received) {}

  @Test
  void shippedProfileKeepsEveryControlOnAndHoldsNoSecret() throws Exception {
    Path file = AdopterConfigurations.adapter(ENGINE);
    Map<String, Object> cfg = ConfigLoader.load(file);
    // Nothing is switched off or loosened: these sections are absent, so the defaults apply.
    for (String key : List.of("screening", "vrp", "output", "catalog", "breaker", "server")) {
      assertFalse(cfg.containsKey(key), key + " must stay at the gateway default");
    }
    assertEquals(Set.of("keyEnv"), JsonValues.object(cfg, "approval").keySet());
    Map<String, Object> egress = JsonValues.object(cfg, "egress");
    assertEquals(Set.of("allowHosts", "schemes"), egress.keySet(), "egress keys");
    assertEquals(List.of("api.github.com"), egress.get("allowHosts"));
    assertEquals(List.of("https"), egress.get("schemes"));
    Map<String, Object> limits = JsonValues.object(cfg, "rateLimits");
    assertTrue(JsonValues.integral(limits.get("perCallerPerMinute")) > 0, "a call rate is set");
    assertTrue(JsonValues.integral(limits.get("budgetPerHour")) > 0, "an hourly budget is set");

    List<Object> sources = JsonValues.asList(cfg.get("sources"));
    assertEquals(1, sources.size(), "one source: the GitHub REST API");
    Map<String, Object> source = JsonValues.asObject(sources.get(0));
    assertEquals("https://api.github.com", source.get("baseUrl"));
    // The token is a variable name. The file itself never holds a credential.
    Map<String, Object> credentials = JsonValues.object(source, "credentials");
    assertEquals(Set.of("type", "tokenEnv"), credentials.keySet());
    assertEquals("bearer", credentials.get("type"));
    assertEquals("SECURITY_SCANS_GITHUB_TOKEN", credentials.get("tokenEnv"));
    String text = Files.readString(file);
    for (String prefix : List.of("ghp_", "ghs_", "github_pat_")) {
      assertFalse(text.contains(prefix), "the profile must not contain a GitHub token");
    }

    Map<String, Integer> perClass = new TreeMap<>();
    for (Object node : JsonValues.asList(source.get("tools"))) {
      Map<String, Object> tool = JsonValues.asObject(node);
      String name = JsonValues.string(tool, "name");
      String toolClass = JsonValues.string(tool, "class");
      perClass.merge(toolClass, 1, Integer::sum);
      Map<String, Object> request = JsonValues.object(tool, "request");
      // Only a GET is READ. Nothing that writes to GitHub is classified below MUTATE.
      boolean get = "GET".equals(request.get("method"));
      assertEquals(get, "READ".equals(toolClass), name + ": GET is READ, and only GET is");
      Map<String, Object> headers = JsonValues.object(request, "headers");
      assertEquals("application/vnd.github+json", headers.get("Accept"), name);
      assertEquals("2022-11-28", headers.get("X-GitHub-Api-Version"), name);
      assertEquals("aegis-security-scans", headers.get("User-Agent"), name);
      Map<String, Object> schema = JsonValues.object(tool, "inputSchema");
      assertEquals(Boolean.FALSE, schema.get("additionalProperties"), name + ": strict schema");
      assertRepositoryResource(name, tool);
      if ("DESTRUCTIVE".equals(toolClass)) {
        assertEquals("security_scans_delete_analysis", name, "the one destructive tool");
        Map<String, Object> dryRun = JsonValues.object(tool, "dryRun");
        assertEquals("TOOL", dryRun.get("mode"), name + ": the dry run reads the target");
        assertEquals("security_scans_get_analysis", dryRun.get("previewTool"), name);
      }
      // The state a tool sets is a literal wherever the tool names the state it sets.
      Map<String, Object> body = JsonValues.asObject(request.get("body"));
      if (name.endsWith("_reopen_dependabot_alert")) {
        assertEquals(Map.of("state", "open"), body, name + ": a literal state");
      }
      if (name.endsWith("_dismiss_dependabot_alert")) {
        assertEquals("dismissed", body.get("state"), name + ": a literal state");
      }
      if (name.endsWith("_dismiss_secret_scanning_alert")) {
        assertEquals("resolved", body.get("state"), name + ": a literal state");
      }
    }
    assertEquals(Map.of("READ", 5, "MUTATE", 4, "DESTRUCTIVE", 1), perClass);
  }

  @Test
  void dismissReasonsAreExactlyGitHubsDocumentedValues() throws Exception {
    Map<String, Object> cfg = ConfigLoader.load(AdopterConfigurations.adapter(ENGINE));
    Map<String, Object> source = JsonValues.asObject(JsonValues.asList(cfg.get("sources")).get(0));
    Map<String, List<Object>> enums = new TreeMap<>();
    for (Object node : JsonValues.asList(source.get("tools"))) {
      Map<String, Object> tool = JsonValues.asObject(node);
      Map<String, Object> properties =
          JsonValues.object(JsonValues.object(tool, "inputSchema"), "properties");
      for (String key : List.of("dismissedReason", "resolution")) {
        if (properties.containsKey(key)) {
          Map<String, Object> property = JsonValues.asObject(properties.get(key));
          enums.put(
              JsonValues.string(tool, "name") + "." + key, JsonValues.asList(property.get("enum")));
        }
      }
    }
    assertEquals(
        Map.of(
            "security_scans_update_code_scanning_alert.dismissedReason",
            List.of("false positive", "won't fix", "used in tests"),
            "security_scans_dismiss_dependabot_alert.dismissedReason",
            List.of("fix_started", "inaccurate", "no_bandwidth", "not_used", "tolerable_risk"),
            "security_scans_dismiss_secret_scanning_alert.resolution",
            List.of("false_positive", "wont_fix", "revoked", "used_in_tests")),
        enums);
  }

  @Test
  void everyToolSendsTheDocumentedGitHubRequest() throws Exception {
    try (Run r = start()) {
      // READ, as a security reader. An optional filter is sent only when the caller gives it.
      String sent = r.send(READER, "security_scans_list_code_scanning_alerts", args());
      assertEquals("GET " + REPO + "/code-scanning/alerts" + AUTH, sent);
      Map<String, Object> filter =
          args(
              "state", "open",
              "severity", "high",
              "ref", "refs/heads/main",
              "toolName", "CodeQL",
              "perPage", 20L);
      sent = r.send(READER, "security_scans_list_code_scanning_alerts", filter);
      String query =
          "?state=open&severity=high&ref=refs%2Fheads%2Fmain&tool_name=CodeQL&per_page=20";
      assertEquals("GET " + REPO + "/code-scanning/alerts" + query + AUTH, sent);
      sent = r.send(READER, "security_scans_get_code_scanning_alert", args("alertNumber", 7L));
      assertEquals("GET " + ALERT + AUTH, sent);
      Map<String, Object> instances = args("alertNumber", 7L, "ref", "refs/heads/main", "page", 2L);
      sent = r.send(READER, "security_scans_list_alert_instances", instances);
      assertEquals("GET " + ALERT + "/instances?ref=refs%2Fheads%2Fmain&page=2" + AUTH, sent);
      sent = r.send(READER, "security_scans_list_dependabot_alerts", args("perPage", 50L));
      assertEquals("GET " + REPO + "/dependabot/alerts?per_page=50" + AUTH, sent);
      Map<String, Object> dependabot =
          args(
              "state",
              "open",
              "severity",
              "critical",
              "ecosystem",
              "maven",
              "package",
              "log4j-core");
      sent = r.send(READER, "security_scans_list_dependabot_alerts", dependabot);
      query = "?state=open&severity=critical&ecosystem=maven&package=log4j-core";
      assertEquals("GET " + REPO + "/dependabot/alerts" + query + AUTH, sent);
      sent = r.send(READER, "security_scans_get_analysis", args("analysisId", 9001L));
      assertEquals("GET " + ANALYSIS + AUTH, sent);

      // MUTATE, as a triager: a dry run, an approval by someone else, then the approved call.
      Map<String, Object> dismiss =
          args("alertNumber", 7L, "state", "dismissed", "dismissedReason", "won't fix");
      sent = r.approved(TRIAGER, "security_scans_update_code_scanning_alert", dismiss);
      String body = "{\"state\":\"dismissed\",\"dismissed_reason\":\"won't fix\"}";
      assertEquals("PATCH " + ALERT + " body=" + body + AUTH, sent);
      // A reopen carries no reason, and none is sent.
      Map<String, Object> reopen = args("alertNumber", 7L, "state", "open");
      sent = r.approved(TRIAGER, "security_scans_update_code_scanning_alert", reopen);
      assertEquals("PATCH " + ALERT + " body={\"state\":\"open\"}" + AUTH, sent);
      Map<String, Object> dismissDependabot =
          args("alertNumber", 12L, "dismissedReason", "tolerable_risk");
      sent = r.approved(TRIAGER, "security_scans_dismiss_dependabot_alert", dismissDependabot);
      body = "{\"state\":\"dismissed\",\"dismissed_reason\":\"tolerable_risk\"}";
      assertEquals("PATCH " + DEPENDABOT + " body=" + body + AUTH, sent);
      // The state is a literal in the profile: this tool can reopen and nothing else.
      sent =
          r.approved(TRIAGER, "security_scans_reopen_dependabot_alert", args("alertNumber", 12L));
      assertEquals("PATCH " + DEPENDABOT + " body={\"state\":\"open\"}" + AUTH, sent);
      Map<String, Object> resolve = args("alertNumber", 3L, "resolution", "revoked");
      Approved resolved =
          r.approvedOutcome(TRIAGER, "security_scans_dismiss_secret_scanning_alert", resolve);
      body = "{\"state\":\"resolved\",\"resolution\":\"revoked\"}";
      assertEquals("PATCH " + SECRET + " body=" + body + AUTH, resolved.sent());
      // GitHub sent the secret back. The profile cuts the answer down to the state.
      assertTrue(resolved.received().contains("resolved"), resolved.received());
      assertFalse(resolved.received().contains(LEAKED), "the secret must not reach the caller");

      // DESTRUCTIVE, as a maintainer: the dry run reads the exact analysis, the promote deletes it.
      int before = r.m.requests.size();
      sent = r.approved(MAINTAINER, "security_scans_delete_analysis", args("analysisId", 9001L));
      assertEquals(before + 2, r.m.requests.size(), "one preview read, then one delete");
      assertEquals("GET " + ANALYSIS + AUTH, r.m.requests.get(before));
      assertEquals("DELETE " + ANALYSIS + AUTH, sent);

      // A tool added to the profile without a call above fails here.
      assertEquals(declaredTools(), r.called, "every declared tool is called by this test");
    }
    Path journal = dir.resolve("audit/aegis-security-scans.jsonl");
    assertTrue(AuditChainVerifier.verify(journal).ok(), "audit chain verifies");
  }

  @Test
  void rolesAreSeparatedAndOnlyAllowListedRepositoriesAreReachable() throws Exception {
    try (Run r = start()) {
      Map<String, Object> alert = args("alertNumber", 7L);
      Map<String, Object> dismiss = args("alertNumber", 12L, "dismissedReason", "not_used");
      Map<String, Object> analysis = args("analysisId", 9001L);
      assertEquals(5, r.visibleTo(READER), "a reader is offered the READ tools only");
      assertEquals(9, r.visibleTo(TRIAGER), "a triager is also offered the MUTATE tools");
      assertEquals(10, r.visibleTo(MAINTAINER), "a maintainer is also offered the delete");

      // A reader reads, and is refused every write at step 1.
      r.send(READER, "security_scans_get_code_scanning_alert", alert);
      String code = r.refused(READER, "security_scans_dismiss_dependabot_alert", dismiss);
      assertEquals(DenyCodes.READONLY_CALLER, code);
      code = r.refused(READER, "security_scans_delete_analysis", analysis);
      assertEquals(DenyCodes.READONLY_CALLER, code);

      // A triager's write stops at the approval step. A triager may not delete an analysis.
      code = r.refused(TRIAGER, "security_scans_dismiss_dependabot_alert", dismiss);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, code);
      code = r.refused(TRIAGER, "security_scans_delete_analysis", analysis);
      assertEquals(DenyCodes.READONLY_CALLER, code);

      // A caller in none of the three roles is denied by policy. So is an approver: approving
      // is a separate duty and brings no tool with it.
      code = r.refused(OUTSIDER, "security_scans_list_code_scanning_alerts", args());
      assertEquals(DenyCodes.POLICY_DENIED, code);
      code = r.refused(APPROVER, "security_scans_list_code_scanning_alerts", args());
      assertEquals(DenyCodes.POLICY_DENIED, code);

      // The allow-list is apache/example and its example-* family. Everything else is denied
      // for every role, including a repository that only shares the prefix and another spelling.
      r.send(READER, "security_scans_list_dependabot_alerts", repoArgs("apache", "example-site"));
      assertEquals("GET /repos/apache/example-site/dependabot/alerts" + AUTH, r.m.last());
      Map<String, Object> elsewhere = repoArgs("apache", "another", "alertNumber", 7L);
      code = r.refused(READER, "security_scans_get_code_scanning_alert", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("apache", "examples", "alertNumber", 7L);
      code = r.refused(READER, "security_scans_get_code_scanning_alert", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("Apache", "example", "alertNumber", 7L);
      code = r.refused(READER, "security_scans_get_code_scanning_alert", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("other-org", "example", "alertNumber", 3L, "resolution", "revoked");
      code = r.refused(TRIAGER, "security_scans_dismiss_secret_scanning_alert", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("other-org", "example", "analysisId", 9001L);
      code = r.refused(MAINTAINER, "security_scans_delete_analysis", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      // An owner that smuggles a second path segment never becomes a governed resource.
      elsewhere = repoArgs("apache/example", "alerts", "alertNumber", 7L);
      code = r.refused(READER, "security_scans_get_code_scanning_alert", elsewhere);
      assertEquals(DenyCodes.SCOPE_DENIED, code);
    }
  }

  @Test
  void argumentsOutsideTheSchemaAndLinksToOtherHostsAreRefused() throws Exception {
    try (Run r = start()) {
      String code =
          r.refused(READER, "security_scans_get_code_scanning_alert", args("alertNumber", 0L));
      assertEquals(DenyCodes.INVALID_INPUT, code, "an alert number starts at 1");
      code = r.refused(READER, "security_scans_list_code_scanning_alerts", args("state", "all"));
      assertEquals(DenyCodes.INVALID_INPUT, code, "state is open, closed, dismissed or fixed");
      code =
          r.refused(READER, "security_scans_list_dependabot_alerts", args("severity", "warning"));
      assertEquals(DenyCodes.INVALID_INPUT, code, "Dependabot severity is critical to low");
      Map<String, Object> extra = args("alertNumber", 7L, "dismissed_comment", "fine");
      code = r.refused(READER, "security_scans_get_code_scanning_alert", extra);
      assertEquals(DenyCodes.INVALID_INPUT, code, "an undeclared argument is refused");

      // The write tools take only GitHub's documented values.
      Map<String, Object> state = args("alertNumber", 7L, "state", "fixed");
      code = r.refused(TRIAGER, "security_scans_update_code_scanning_alert", state);
      assertEquals(DenyCodes.INVALID_INPUT, code, "an alert is dismissed or opened, not fixed");
      Map<String, Object> reason =
          args("alertNumber", 7L, "state", "dismissed", "dismissedReason", "false_positive");
      code = r.refused(TRIAGER, "security_scans_update_code_scanning_alert", reason);
      assertEquals(DenyCodes.INVALID_INPUT, code, "code scanning reasons are words, not codes");
      reason = args("alertNumber", 12L, "dismissedReason", "other");
      code = r.refused(TRIAGER, "security_scans_dismiss_dependabot_alert", reason);
      assertEquals(DenyCodes.INVALID_INPUT, code, "an undocumented Dependabot reason");
      code =
          r.refused(TRIAGER, "security_scans_dismiss_dependabot_alert", args("alertNumber", 12L));
      assertEquals(DenyCodes.INVALID_INPUT, code, "a Dependabot dismissal needs a reason");
      Map<String, Object> resolution = args("alertNumber", 3L, "resolution", "false positive");
      code = r.refused(TRIAGER, "security_scans_dismiss_secret_scanning_alert", resolution);
      assertEquals(DenyCodes.INVALID_INPUT, code, "an undocumented secret scanning resolution");
      Map<String, Object> state2 = args("alertNumber", 12L, "state", "dismissed");
      code = r.refused(TRIAGER, "security_scans_reopen_dependabot_alert", state2);
      assertEquals(DenyCodes.INVALID_INPUT, code, "the reopen tool takes no state");

      // Argument URL checking is on: no argument can carry a link to a host off the allow-list.
      Map<String, Object> link = args("ref", "https://example.org/refs/heads/main");
      code = r.refused(READER, "security_scans_list_code_scanning_alerts", link);
      assertEquals(DenyCodes.EGRESS_DENIED, code);
    }
  }

  @Test
  void anApprovalCoversOneExactCallAndCannotBeReplayed() throws Exception {
    try (Run r = start()) {
      String tool = "security_scans_reopen_dependabot_alert";
      Map<String, Object> alert = args("alertNumber", 12L);
      Map<String, Object> other = args("alertNumber", 13L);

      // The first call opens an approval request and sends nothing.
      CallOutcome first = call(r.g, TRIAGER, tool, alert);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, first.decision().code());
      String id = (String) first.decision().data().get("approvalRequestId");
      assertNotNull(id, "the denial names the approval request");

      // Approvers are a separate group: neither the requester nor a maintainer can decide.
      assertEquals(403, r.cannotApprove(id, TRIAGER));
      assertEquals(403, r.cannotApprove(id, MAINTAINER));
      ApprovalService approvals = r.g.engine().approvals();
      approvals.decide(id, APPROVER, true);
      String token = (String) approvals.get(id, TRIAGER).get("token");
      assertNotNull(token, "the requester collects the single-use token");
      Map<String, Object> approval = Map.of(ControlTokens.META_APPROVAL, token);

      // The approval is bound to the arguments: it does not reopen a different alert.
      CallOutcome wrong = call(r.g, TRIAGER, tool, other, approval);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, wrong.decision().code());
      assertTrue(r.m.requests.isEmpty(), "nothing has been sent to GitHub yet");

      // The approved call runs once. A second use of the same token is refused.
      CallOutcome approved = call(r.g, TRIAGER, tool, alert, approval);
      assertTrue(approved.allowed(), approved.decision().toString());
      assertEquals("PATCH " + DEPENDABOT + " body={\"state\":\"open\"}" + AUTH, r.m.last());
      CallOutcome replay = call(r.g, TRIAGER, tool, alert, approval);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, replay.decision().code());
      assertEquals(1, r.m.requests.size(), "the replay sent nothing");
    }
    Path journal = dir.resolve("audit/aegis-security-scans.jsonl");
    assertTrue(AuditChainVerifier.verify(journal).ok(), "audit chain verifies");
  }

  @Test
  void deletingAnAnalysisNeedsAMaintainerAnApprovalAndADryRunReceipt() throws Exception {
    try (Run r = start()) {
      String tool = "security_scans_delete_analysis";
      Map<String, Object> analysis = args("analysisId", 9001L);

      // The dry run reads the exact analysis through the preview tool and deletes nothing.
      Map<String, Object> dryRun = Map.of(ControlTokens.META_DRY_RUN, true);
      CallOutcome dry = call(r.g, MAINTAINER, tool, analysis, dryRun);
      assertTrue(dry.allowed(), dry.decision().toString());
      assertEquals("GET " + ANALYSIS + AUTH, r.m.last());
      String receipt = (String) dry.governance().get("dryRunReceipt");
      assertNotNull(receipt, "a destructive dry run issues a receipt");
      String id = (String) dry.governance().get("approvalRequestId");
      assertNotNull(id, "the dry run opens the approval request");
      ApprovalService approvals = r.g.engine().approvals();
      approvals.decide(id, APPROVER, true);
      String token = (String) approvals.get(id, MAINTAINER).get("token");

      // An approval without the receipt is refused at step 9, and a receipt without the approval
      // at step 4. Neither attempt spends the approval or the receipt.
      Map<String, Object> approvalOnly = Map.of(ControlTokens.META_APPROVAL, token);
      CallOutcome noReceipt = call(r.g, MAINTAINER, tool, analysis, approvalOnly);
      assertEquals(DenyCodes.VRP_FAILED, noReceipt.decision().code());
      Map<String, Object> receiptOnly = Map.of(ControlTokens.META_RECEIPT, receipt);
      CallOutcome noApproval = call(r.g, MAINTAINER, tool, analysis, receiptOnly);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, noApproval.decision().code());
      assertEquals(1, r.m.requests.size(), "only the preview read has been sent");

      // Both together delete the analysis once. Used a second time, they delete nothing.
      Map<String, Object> both = new LinkedHashMap<>(approvalOnly);
      both.put(ControlTokens.META_RECEIPT, receipt);
      CallOutcome deleted = call(r.g, MAINTAINER, tool, analysis, both);
      assertTrue(deleted.allowed(), deleted.decision().toString());
      assertEquals("DELETE " + ANALYSIS + AUTH, r.m.last());
      CallOutcome replay = call(r.g, MAINTAINER, tool, analysis, both);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, replay.decision().code());
      assertEquals(2, r.m.requests.size(), "one preview read and one delete, nothing more");
    }
  }
}
