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

/** Contract test for the shipped ci-cd-review profile: GitHub Actions REST API, three roles. */
class CiCdReviewProfileTest {

  private static final String ENGINE = "ci-cd-review";
  private static final String TOKEN = "not-a-real-credential";
  private static final String AUTH = " auth=Bearer " + TOKEN;
  private static final String REPO = "/repos/apache/example";
  private static final String RUN = REPO + "/actions/runs/9001";
  private static final String WORKFLOWS = REPO + "/actions/workflows";

  // The example groups of the shipped policy: a reader, an operator, a maintainer and an approver.
  private static final CallerIdentity READER = who("rita", "ci-cd-review-readers");
  private static final CallerIdentity OPERATOR = who("tariq", "project:example");
  private static final CallerIdentity MAINTAINER = who("mona", "ci-cd-review-maintainers");
  private static final CallerIdentity APPROVER = who("petra", "pmc:example");
  private static final CallerIdentity OUTSIDER = who("otto");

  @TempDir Path dir;

  /** The two variables the profile names: the approval signing key and the GitHub token. */
  private static String env(String name) {
    return switch (name) {
      case "AEGIS_SIGNING_KEY" -> "example-signing-key-0123456789-abcdefghij";
      case "CI_CD_REVIEW_GITHUB_TOKEN" -> TOKEN;
      default -> null;
    };
  }

  /** GitHub Actions REST API shapes, written from the API reference and not from the profile. */
  private static RestRouteContractHarness githubActionsApi() throws Exception {
    String run =
        "{\"id\":9001,\"status\":\"completed\",\"conclusion\":\"failure\",\"run_attempt\":1}";
    String job =
        "{\"id\":1,\"name\":\"build\",\"status\":\"completed\",\"conclusion\":\"failure\"}";
    String workflow = "{\"id\":10,\"name\":\"CI\",\"path\":\".github/workflows/ci.yml\"}";
    String repo = "/repos/[^/]+/[^/]+";
    return new RestRouteContractHarness()
        .route(
            "GET",
            repo + "/actions/runs",
            200,
            "{\"total_count\":1,\"workflow_runs\":[" + run + "]}")
        .route("GET", repo + "/actions/runs/[0-9]+", 200, run)
        .route(
            "GET",
            repo + "/actions/runs/[0-9]+/jobs",
            200,
            "{\"total_count\":1,\"jobs\":[" + job + "]}")
        .route(
            "GET",
            repo + "/actions/workflows",
            200,
            "{\"total_count\":1,\"workflows\":[" + workflow + "]}")
        .route("GET", repo + "/actions/runs/[0-9]+/attempts/[0-9]+", 200, run)
        .route("POST", repo + "/actions/runs/[0-9]+/rerun", 201, "")
        .route("POST", repo + "/actions/runs/[0-9]+/rerun-failed-jobs", 201, "")
        .route("POST", repo + "/actions/runs/[0-9]+/cancel", 202, "")
        .route("POST", repo + "/actions/runs/[0-9]+/pending_deployments", 200, "[]")
        .route("DELETE", repo + "/actions/runs/[0-9]+", 204, "");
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
    BuildContext context = BuildContext.defaults(dir).withEnv(CiCdReviewProfileTest::env);
    return GatewayFactory.build(copy, context);
  }

  private Run start() throws Exception {
    RestRouteContractHarness m = githubActionsApi();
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
      boolean destructive = tool.endsWith("_delete_workflow_run");
      CallOutcome o = validateApprovePromote(g, caller, APPROVER, tool, args, destructive);
      assertTrue(o.allowed(), tool + " -> " + o.decision());
      assertFalse(o.result().isError(), tool + " -> " + m.last());
      called.add(tool);
      return m.last();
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
    assertEquals("CI_CD_REVIEW_GITHUB_TOKEN", credentials.get("tokenEnv"));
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
      assertEquals("aegis-ci-cd-review", headers.get("User-Agent"), name);
      Map<String, Object> schema = JsonValues.object(tool, "inputSchema");
      assertEquals(Boolean.FALSE, schema.get("additionalProperties"), name + ": strict schema");
      assertRepositoryResource(name, tool);
      if ("DESTRUCTIVE".equals(toolClass)) {
        assertEquals("ci_cd_delete_workflow_run", name, "the one destructive tool");
        Map<String, Object> dryRun = JsonValues.object(tool, "dryRun");
        assertEquals("TOOL", dryRun.get("mode"), name + ": the dry run reads the target");
        assertEquals("ci_cd_get_workflow_run", dryRun.get("previewTool"), name);
      }
    }
    assertEquals(Map.of("READ", 5, "MUTATE", 4, "DESTRUCTIVE", 1), perClass);
  }

  @Test
  void pendingDeploymentStatesAreExactlyGitHubsDocumentedValues() throws Exception {
    Map<String, Object> cfg = ConfigLoader.load(AdopterConfigurations.adapter(ENGINE));
    Map<String, Object> source = JsonValues.asObject(JsonValues.asList(cfg.get("sources")).get(0));
    Map<String, List<Object>> enums = new TreeMap<>();
    for (Object node : JsonValues.asList(source.get("tools"))) {
      Map<String, Object> tool = JsonValues.asObject(node);
      if (!"ci_cd_review_pending_deployments".equals(JsonValues.string(tool, "name"))) {
        continue;
      }
      Map<String, Object> properties =
          JsonValues.object(JsonValues.object(tool, "inputSchema"), "properties");
      Map<String, Object> state = JsonValues.asObject(properties.get("state"));
      enums.put("ci_cd_review_pending_deployments.state", JsonValues.asList(state.get("enum")));
    }
    assertEquals(
        Map.of("ci_cd_review_pending_deployments.state", List.of("approved", "rejected")), enums);
  }

  @Test
  void everyToolSendsTheDocumentedGitHubRequest() throws Exception {
    try (Run r = start()) {
      // READ, as a CI/CD reader. An optional filter is sent only when the caller gives it.
      String sent = r.send(READER, "ci_cd_list_workflow_runs", args());
      assertEquals("GET " + REPO + "/actions/runs" + AUTH, sent);
      Map<String, Object> filter =
          args("branch", "main", "status", "failure", "event", "push", "perPage", 20L);
      sent = r.send(READER, "ci_cd_list_workflow_runs", filter);
      String query = "?branch=main&status=failure&event=push&per_page=20";
      assertEquals("GET " + REPO + "/actions/runs" + query + AUTH, sent);
      sent = r.send(READER, "ci_cd_get_workflow_run", args("runId", 9001L));
      assertEquals("GET " + RUN + AUTH, sent);
      Map<String, Object> jobs = args("runId", 9001L, "filter", "latest", "page", 2L);
      sent = r.send(READER, "ci_cd_list_run_jobs", jobs);
      assertEquals("GET " + RUN + "/jobs?filter=latest&page=2" + AUTH, sent);
      sent = r.send(READER, "ci_cd_list_workflows", args("perPage", 50L));
      assertEquals("GET " + WORKFLOWS + "?per_page=50" + AUTH, sent);
      sent =
          r.send(
              READER, "ci_cd_get_workflow_run_attempt", args("runId", 9001L, "attemptNumber", 1L));
      assertEquals("GET " + RUN + "/attempts/1" + AUTH, sent);

      // MUTATE, as an operator: a dry run, an approval by someone else, then the approved call.
      sent = r.approved(OPERATOR, "ci_cd_rerun_workflow", args("runId", 9001L));
      assertEquals("POST " + RUN + "/rerun body={}" + AUTH, sent);
      sent = r.approved(OPERATOR, "ci_cd_rerun_failed_jobs", args("runId", 9001L));
      assertEquals("POST " + RUN + "/rerun-failed-jobs body={}" + AUTH, sent);
      sent = r.approved(OPERATOR, "ci_cd_cancel_workflow_run", args("runId", 9001L));
      assertEquals("POST " + RUN + "/cancel body={}" + AUTH, sent);
      Map<String, Object> review =
          args(
              "runId",
              9001L,
              "environmentIds",
              List.of(11L, 22L),
              "state",
              "approved",
              "comment",
              "ship it");
      sent = r.approved(OPERATOR, "ci_cd_review_pending_deployments", review);
      String body = "{\"environment_ids\":[11,22],\"state\":\"approved\",\"comment\":\"ship it\"}";
      assertEquals("POST " + RUN + "/pending_deployments body=" + body + AUTH, sent);

      // DESTRUCTIVE, as a maintainer: the dry run reads the exact run, the promote deletes it.
      int before = r.m.requests.size();
      sent = r.approved(MAINTAINER, "ci_cd_delete_workflow_run", args("runId", 9001L));
      assertEquals(before + 2, r.m.requests.size(), "one preview read, then one delete");
      assertEquals("GET " + RUN + AUTH, r.m.requests.get(before));
      assertEquals("DELETE " + RUN + AUTH, sent);

      // A tool added to the profile without a call above fails here.
      assertEquals(declaredTools(), r.called, "every declared tool is called by this test");
    }
    Path journal = dir.resolve("audit/aegis-ci-cd-review.jsonl");
    assertTrue(AuditChainVerifier.verify(journal).ok(), "audit chain verifies");
  }

  @Test
  void rolesAreSeparatedAndOnlyAllowListedRepositoriesAreReachable() throws Exception {
    try (Run r = start()) {
      Map<String, Object> run = args("runId", 9001L);
      assertEquals(5, r.visibleTo(READER), "a reader is offered the READ tools only");
      assertEquals(9, r.visibleTo(OPERATOR), "an operator is also offered the MUTATE tools");
      assertEquals(10, r.visibleTo(MAINTAINER), "a maintainer is also offered the delete");

      // A reader reads, and is refused every write at step 1.
      r.send(READER, "ci_cd_get_workflow_run", run);
      String code = r.refused(READER, "ci_cd_rerun_workflow", run);
      assertEquals(DenyCodes.READONLY_CALLER, code);
      code = r.refused(READER, "ci_cd_delete_workflow_run", run);
      assertEquals(DenyCodes.READONLY_CALLER, code);

      // An operator's write stops at the approval step. An operator may not delete a run.
      code = r.refused(OPERATOR, "ci_cd_rerun_workflow", run);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, code);
      code = r.refused(OPERATOR, "ci_cd_delete_workflow_run", run);
      assertEquals(DenyCodes.READONLY_CALLER, code);

      // A caller in none of the three roles is denied by policy. So is an approver: approving
      // is a separate duty and brings no tool with it.
      code = r.refused(OUTSIDER, "ci_cd_list_workflow_runs", args());
      assertEquals(DenyCodes.POLICY_DENIED, code);
      code = r.refused(APPROVER, "ci_cd_list_workflow_runs", args());
      assertEquals(DenyCodes.POLICY_DENIED, code);

      // The allow-list is apache/example and its example-* family. Everything else is denied
      // for every role, including a repository that only shares the prefix and another spelling.
      r.send(READER, "ci_cd_list_workflows", repoArgs("apache", "example-site"));
      assertEquals("GET /repos/apache/example-site/actions/workflows" + AUTH, r.m.last());
      Map<String, Object> elsewhere = repoArgs("apache", "another", "runId", 9001L);
      code = r.refused(READER, "ci_cd_get_workflow_run", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("apache", "examples", "runId", 9001L);
      code = r.refused(READER, "ci_cd_get_workflow_run", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("Apache", "example", "runId", 9001L);
      code = r.refused(READER, "ci_cd_get_workflow_run", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("other-org", "example", "runId", 9001L);
      code = r.refused(OPERATOR, "ci_cd_rerun_workflow", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      elsewhere = repoArgs("other-org", "example", "runId", 9001L);
      code = r.refused(MAINTAINER, "ci_cd_delete_workflow_run", elsewhere);
      assertEquals(DenyCodes.POLICY_DENIED, code);
      // An owner that smuggles a second path segment never becomes a governed resource.
      elsewhere = repoArgs("apache/example", "runs", "runId", 9001L);
      code = r.refused(READER, "ci_cd_get_workflow_run", elsewhere);
      assertEquals(DenyCodes.SCOPE_DENIED, code);
    }
  }

  @Test
  void argumentsOutsideTheSchemaAndLinksToOtherHostsAreRefused() throws Exception {
    try (Run r = start()) {
      String code = r.refused(READER, "ci_cd_get_workflow_run", args("runId", 0L));
      assertEquals(DenyCodes.INVALID_INPUT, code, "a run id starts at 1");
      code = r.refused(READER, "ci_cd_list_workflow_runs", args("status", "all"));
      assertEquals(DenyCodes.INVALID_INPUT, code, "status is one of GitHub's documented values");
      code = r.refused(READER, "ci_cd_list_run_jobs", args("runId", 9001L, "filter", "failed"));
      assertEquals(DenyCodes.INVALID_INPUT, code, "job filter is latest or all");
      Map<String, Object> extra = args("runId", 9001L, "logs", true);
      code = r.refused(READER, "ci_cd_get_workflow_run", extra);
      assertEquals(DenyCodes.INVALID_INPUT, code, "an undeclared argument is refused");

      // The write tools take only GitHub's documented values.
      Map<String, Object> review =
          args("runId", 9001L, "environmentIds", List.of(11L), "state", "approve");
      code = r.refused(OPERATOR, "ci_cd_review_pending_deployments", review);
      assertEquals(DenyCodes.INVALID_INPUT, code, "state is approved or rejected");
      review = args("runId", 9001L, "state", "approved");
      code = r.refused(OPERATOR, "ci_cd_review_pending_deployments", review);
      assertEquals(DenyCodes.INVALID_INPUT, code, "environment ids are required");
      review = args("runId", 9001L, "environmentIds", List.of(), "state", "approved");
      code = r.refused(OPERATOR, "ci_cd_review_pending_deployments", review);
      assertEquals(DenyCodes.INVALID_INPUT, code, "at least one environment id");

      // Argument URL checking is on: no argument can carry a link to a host off the allow-list.
      Map<String, Object> link = args("branch", "https://example.org/main");
      code = r.refused(READER, "ci_cd_list_workflow_runs", link);
      assertEquals(DenyCodes.EGRESS_DENIED, code);
    }
  }

  @Test
  void anApprovalCoversOneExactCallAndCannotBeReplayed() throws Exception {
    try (Run r = start()) {
      String tool = "ci_cd_rerun_failed_jobs";
      Map<String, Object> run = args("runId", 9001L);
      Map<String, Object> other = args("runId", 9002L);

      // The first call opens an approval request and sends nothing.
      CallOutcome first = call(r.g, OPERATOR, tool, run);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, first.decision().code());
      String id = (String) first.decision().data().get("approvalRequestId");
      assertNotNull(id, "the denial names the approval request");

      // Approvers are a separate group: neither the requester nor a maintainer can decide.
      assertEquals(403, r.cannotApprove(id, OPERATOR));
      assertEquals(403, r.cannotApprove(id, MAINTAINER));
      ApprovalService approvals = r.g.engine().approvals();
      approvals.decide(id, APPROVER, true);
      String token = (String) approvals.get(id, OPERATOR).get("token");
      assertNotNull(token, "the requester collects the single-use token");
      Map<String, Object> approval = Map.of(ControlTokens.META_APPROVAL, token);

      // The approval is bound to the arguments: it does not re-run a different run.
      CallOutcome wrong = call(r.g, OPERATOR, tool, other, approval);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, wrong.decision().code());
      assertTrue(r.m.requests.isEmpty(), "nothing has been sent to GitHub yet");

      // The approved call runs once. A second use of the same token is refused.
      CallOutcome approved = call(r.g, OPERATOR, tool, run, approval);
      assertTrue(approved.allowed(), approved.decision().toString());
      assertEquals("POST " + RUN + "/rerun-failed-jobs body={}" + AUTH, r.m.last());
      CallOutcome replay = call(r.g, OPERATOR, tool, run, approval);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, replay.decision().code());
      assertEquals(1, r.m.requests.size(), "the replay sent nothing");
    }
    Path journal = dir.resolve("audit/aegis-ci-cd-review.jsonl");
    assertTrue(AuditChainVerifier.verify(journal).ok(), "audit chain verifies");
  }

  @Test
  void deletingARunNeedsAMaintainerAnApprovalAndADryRunReceipt() throws Exception {
    try (Run r = start()) {
      String tool = "ci_cd_delete_workflow_run";
      Map<String, Object> run = args("runId", 9001L);

      // The dry run reads the exact run through the preview tool and deletes nothing.
      Map<String, Object> dryRun = Map.of(ControlTokens.META_DRY_RUN, true);
      CallOutcome dry = call(r.g, MAINTAINER, tool, run, dryRun);
      assertTrue(dry.allowed(), dry.decision().toString());
      assertEquals("GET " + RUN + AUTH, r.m.last());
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
      CallOutcome noReceipt = call(r.g, MAINTAINER, tool, run, approvalOnly);
      assertEquals(DenyCodes.VRP_FAILED, noReceipt.decision().code());
      Map<String, Object> receiptOnly = Map.of(ControlTokens.META_RECEIPT, receipt);
      CallOutcome noApproval = call(r.g, MAINTAINER, tool, run, receiptOnly);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, noApproval.decision().code());
      assertEquals(1, r.m.requests.size(), "only the preview read has been sent");

      // Both together delete the run once. Used a second time, they delete nothing.
      Map<String, Object> both = new LinkedHashMap<>(approvalOnly);
      both.put(ControlTokens.META_RECEIPT, receipt);
      CallOutcome deleted = call(r.g, MAINTAINER, tool, run, both);
      assertTrue(deleted.allowed(), deleted.decision().toString());
      assertEquals("DELETE " + RUN + AUTH, r.m.last());
      CallOutcome replay = call(r.g, MAINTAINER, tool, run, both);
      assertEquals(DenyCodes.APPROVAL_REQUIRED, replay.decision().code());
      assertEquals(2, r.m.requests.size(), "one preview read and one delete, nothing more");
    }
  }
}
