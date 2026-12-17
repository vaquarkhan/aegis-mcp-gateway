<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
  Licensed under the Apache License, Version 2.0
  https://www.apache.org/licenses/LICENSE-2.0
-->
# CI/CD review adopter (GitHub Actions API)

`ci-cd-review.yaml` governs ten GitHub Actions operations for an agent that reviews CI/CD: five reads, four writes a person can undo or redo (re-run a workflow, re-run failed jobs, cancel a run, approve or reject pending deployments) and one destructive delete of a workflow run.

This is a Responsible AI workload profile. Its backend is not an Apache engine. It is the GitHub REST API, which many projects use for their workflow runs. It is the third profile of that kind, after [issue triage](../issue-triage/README.md) and [security scans](../security-scans/README.md).

## Why this source

The GitHub REST API is HTTP with JSON bodies, so every tool is a declarative `http` tool with a fixed method and path. There is no generic passthrough and no automatic API to MCP bridge. An endpoint that the file does not list cannot be called.

## Tools and roles

Every tool takes `owner` and `repo` and derives the typed resource `github:repo:<owner>/<repo>` from them. Policy decides on that resource.

| Tool | Class | GitHub request | Role that may call it |
| --- | --- | --- | --- |
| `ci_cd_list_workflow_runs` | READ | `GET /repos/{owner}/{repo}/actions/runs` | reader, operator, maintainer |
| `ci_cd_get_workflow_run` | READ | `GET /repos/{owner}/{repo}/actions/runs/{run_id}` | reader, operator, maintainer |
| `ci_cd_list_run_jobs` | READ | `GET /repos/{owner}/{repo}/actions/runs/{run_id}/jobs` | reader, operator, maintainer |
| `ci_cd_list_workflows` | READ | `GET /repos/{owner}/{repo}/actions/workflows` | reader, operator, maintainer |
| `ci_cd_get_workflow_run_attempt` | READ | `GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}` | reader, operator, maintainer |
| `ci_cd_rerun_workflow` | MUTATE | `POST /repos/{owner}/{repo}/actions/runs/{run_id}/rerun` | operator, maintainer, with an approval |
| `ci_cd_rerun_failed_jobs` | MUTATE | `POST /repos/{owner}/{repo}/actions/runs/{run_id}/rerun-failed-jobs` | operator, maintainer, with an approval |
| `ci_cd_cancel_workflow_run` | MUTATE | `POST /repos/{owner}/{repo}/actions/runs/{run_id}/cancel` | operator, maintainer, with an approval |
| `ci_cd_review_pending_deployments` | MUTATE | `POST /repos/{owner}/{repo}/actions/runs/{run_id}/pending_deployments` | operator, maintainer, with an approval |
| `ci_cd_delete_workflow_run` | DESTRUCTIVE | `DELETE /repos/{owner}/{repo}/actions/runs/{run_id}` | maintainer, with an approval and a dry-run receipt |

The dry run of `ci_cd_delete_workflow_run` reads the exact run through `ci_cd_get_workflow_run`, so the approver sees the run that would be deleted.

### Pending deployment review

The enums are GitHub's documented values and the gateway refuses any other. The tool argument `environmentIds` is mapped to GitHub's JSON field `environment_ids`.

| Tool | Argument | Values |
| --- | --- | --- |
| `ci_cd_review_pending_deployments` | `state` | `approved`, `rejected` |
| `ci_cd_review_pending_deployments` | `environmentIds` | one or more positive integers (required) |
| `ci_cd_review_pending_deployments` | `comment` | optional string |

## The sample policy

The groups in the file are examples. `project:<name>` and `pmc:<name>` are group shapes that an ASF sign-in mapping can issue for the committers and the PMC members of one project. They are not ASF policy. Replace all four groups with the ones your identity provider issues.

| Role | Example group | What it may do |
| --- | --- | --- |
| CI/CD reader | `ci-cd-review-readers` | READ |
| Operator | `project:example` | READ and MUTATE |
| Maintainer | `ci-cd-review-maintainers` | READ, MUTATE and DESTRUCTIVE |
| Approver | `pmc:example` | decide approval requests; calls no tool, and never decides a request of their own |

All three rules are limited to `github:repo:apache/example` and `github:repo:apache/example-*`. A call for any other repository is denied, whatever the GitHub token could reach. Replace those two patterns with your own repositories.

## What to know before you deploy it

- The gateway holds one GitHub token and every change is made as that identity. The Aegis audit journal records which caller asked and who approved. Use a fine-grained personal access token or a GitHub App installation token that is limited to the allow-listed repositories, with Actions permissions set to read and write and no other permission.
- The token is read from `CI_CD_REVIEW_GITHUB_TOKEN`. The file holds the variable name and never the token.
- There is no tool that downloads workflow or job logs, on purpose. GitHub answers those with a redirect to a short-lived binary archive, and a model that can fetch a log can also exfiltrate secrets that leaked into it.
- Egress is limited to `api.github.com` over `https`. Argument URL checking stays on, so an argument that carries a link to any other host is refused.
- The gateway enforces type, required arguments, unknown arguments, enum values, string length and numeric range. It does not evaluate the `pattern` keyword. A hostile `owner` or `repo` is stopped by the HTTP source and by the resource rule, as the comments in the file explain.
- GitHub compares owner and repository names without regard to case. Aegis patterns are case sensitive, so the allow rules fail closed for another spelling. Do not add a DENY rule that names a repository.
- Creating or updating workflows, workflow dispatch, artifacts, secrets, variables, environments, runners and caches are not exposed.

## Run it

There is no kept run for this profile. There is no `adopters/tutorials/ci-cd-review/ide/` folder to copy and no retained results.

[`ci-cd-review.yaml`](ci-cd-review.yaml) is the profile the contract test loads. It has no `host:` listener. To try it by hand against a test repository of your own, follow [`examples/adopters/ci-cd-review/HOW-TO-RUN.md`](../../../../examples/adopters/ci-cd-review/HOW-TO-RUN.md), which uses the hand-written [`own-host.yaml`](../../../../examples/adopters/ci-cd-review/aegis/own-host.yaml). Change the repository patterns and the groups first.

A real two-door run needs a GitHub token with Actions read and write on a test repository that has workflows, and a front-door test for this profile. Neither exists in this tree yet.

## Evidence

[`CiCdReviewProfileTest`](../../../../examples/aegis-examples/src/test/java/io/github/vaquarkhan/aegis/examples/CiCdReviewProfileTest.java) loads this profile against a local contract harness. It checks the method, path, query and JSON body of every tool, the documented pending-deployment values, the three roles, the repository allow-list, the approval sequence with a refused replay, and the dry-run receipt for the delete. `AdapterConfigsTest` counts the profile and its tools. That is not a run against GitHub.
