<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
  Licensed under the Apache License, Version 2.0
  https://www.apache.org/licenses/LICENSE-2.0
-->
# Security scans adopter (GitHub Code Scanning, Dependabot and Secret Scanning APIs)

`security-scans.yaml` governs ten GitHub security operations for an agent that triages security alerts: five reads, four writes a person can undo (update a code scanning alert, dismiss a Dependabot alert, reopen a Dependabot alert, resolve a secret scanning alert) and one destructive delete of a code scanning analysis.

This is a Responsible AI workload profile. Its backend is not an Apache engine. It is the GitHub REST API, which many projects use for their code scanning, dependency and secret alerts. It is the second profile of that kind, after [issue triage](../issue-triage/README.md).

## Why this source

The GitHub REST API is HTTP with JSON bodies, so every tool is a declarative `http` tool with a fixed method and path. There is no generic passthrough and no automatic API to MCP bridge. An endpoint that the file does not list cannot be called.

## Tools and roles

Every tool takes `owner` and `repo` and derives the typed resource `github:repo:<owner>/<repo>` from them. Policy decides on that resource.

| Tool | Class | GitHub request | Role that may call it |
| --- | --- | --- | --- |
| `security_scans_list_code_scanning_alerts` | READ | `GET /repos/{owner}/{repo}/code-scanning/alerts` | reader, triager, maintainer |
| `security_scans_get_code_scanning_alert` | READ | `GET /repos/{owner}/{repo}/code-scanning/alerts/{alert_number}` | reader, triager, maintainer |
| `security_scans_list_alert_instances` | READ | `GET /repos/{owner}/{repo}/code-scanning/alerts/{alert_number}/instances` | reader, triager, maintainer |
| `security_scans_list_dependabot_alerts` | READ | `GET /repos/{owner}/{repo}/dependabot/alerts` | reader, triager, maintainer |
| `security_scans_get_analysis` | READ | `GET /repos/{owner}/{repo}/code-scanning/analyses/{analysis_id}` | reader, triager, maintainer |
| `security_scans_update_code_scanning_alert` | MUTATE | `PATCH /repos/{owner}/{repo}/code-scanning/alerts/{alert_number}` | triager, maintainer, with an approval |
| `security_scans_dismiss_dependabot_alert` | MUTATE | `PATCH /repos/{owner}/{repo}/dependabot/alerts/{alert_number}` | triager, maintainer, with an approval |
| `security_scans_reopen_dependabot_alert` | MUTATE | `PATCH /repos/{owner}/{repo}/dependabot/alerts/{alert_number}` | triager, maintainer, with an approval |
| `security_scans_dismiss_secret_scanning_alert` | MUTATE | `PATCH /repos/{owner}/{repo}/secret-scanning/alerts/{alert_number}` | triager, maintainer, with an approval |
| `security_scans_delete_analysis` | DESTRUCTIVE | `DELETE /repos/{owner}/{repo}/code-scanning/analyses/{analysis_id}` | maintainer, with an approval and a dry-run receipt |

The dry run of `security_scans_delete_analysis` reads the exact analysis through `security_scans_get_analysis`, so the approver sees the analysis that would be deleted.

### Dismissal values

The enums are GitHub's documented values and the gateway refuses any other.

| Tool | Argument | Values |
| --- | --- | --- |
| `security_scans_update_code_scanning_alert` | `state` | `open`, `dismissed` |
| `security_scans_update_code_scanning_alert` | `dismissedReason` | `false positive`, `won't fix`, `used in tests` |
| `security_scans_dismiss_dependabot_alert` | `dismissedReason` (required) | `fix_started`, `inaccurate`, `no_bandwidth`, `not_used`, `tolerable_risk` |
| `security_scans_dismiss_secret_scanning_alert` | `resolution` (required) | `false_positive`, `wont_fix`, `revoked`, `used_in_tests` |

The Dependabot and secret scanning tools send the state as a literal (`dismissed`, `open` and `resolved`), so none of them can set a different state. The code scanning tool takes the state as an argument, because GitHub uses one request to dismiss and to reopen. The gateway has no conditional schema, so it cannot require `dismissedReason` when `state` is `dismissed`. GitHub itself answers `422` for a dismissal without a reason, and the call changes nothing.

## The sample policy

The groups in the file are examples. `project:<name>` and `pmc:<name>` are group shapes that an ASF sign-in mapping can issue for the committers and the PMC members of one project. They are not ASF policy. Replace all four groups with the ones your identity provider issues.

| Role | Example group | What it may do |
| --- | --- | --- |
| Security reader | `security-scans-readers` | READ |
| Triager | `project:example` | READ and MUTATE |
| Maintainer | `security-scans-maintainers` | READ, MUTATE and DESTRUCTIVE |
| Approver | `pmc:example` | decide approval requests; calls no tool, and never decides a request of their own |

All three rules are limited to `github:repo:apache/example` and `github:repo:apache/example-*`. A call for any other repository is denied, whatever the GitHub token could reach. Replace those two patterns with your own repositories.

## What to know before you deploy it

- The gateway holds one GitHub token and every change is made as that identity. The Aegis audit journal records which caller asked and who approved. Use a fine-grained personal access token or a GitHub App installation token that is limited to the allow-listed repositories, with the Code scanning alerts, Dependabot alerts and Secret scanning alerts permissions set to read and write and no other permission.
- The token is read from `SECURITY_SCANS_GITHUB_TOKEN`. The file holds the variable name and never the token.
- There is no tool that lists or reads secret scanning alerts, on purpose. GitHub returns the leaked secret in those responses. The secret scanning tool works from an alert number that a person gives it, and its response is cut down to the new state (`response.pointer: /state`), because GitHub answers the update with the whole alert, secret included.
- Egress is limited to `api.github.com` over `https`. Argument URL checking stays on, so an argument that carries a link to any other host is refused.
- The gateway enforces type, required arguments, unknown arguments, enum values, string length and numeric range. It does not evaluate the `pattern` keyword. A hostile `owner` or `repo` is stopped by the HTTP source and by the resource rule, as the comments in the file explain.
- GitHub compares owner and repository names without regard to case. Aegis patterns are case sensitive, so the allow rules fail closed for another spelling. Do not add a DENY rule that names a repository.
- The delete tool never sends `confirm_delete`, so GitHub refuses to delete the last analysis of a set.
- Dismissal comments (`dismissed_comment`, `resolution_comment`) are not exposed. The approval request and the audit journal carry the reason.

## Run it

There is no kept run for this profile. There is no `adopters/tutorials/security-scans/ide/` folder to copy and no retained results.

[`security-scans.yaml`](security-scans.yaml) is the profile the contract test loads. It has no `host:` listener. To try it by hand against a test repository of your own, follow [`examples/adopters/security-scans/HOW-TO-RUN.md`](../../../../examples/adopters/security-scans/HOW-TO-RUN.md), which uses the hand-written [`own-host.yaml`](../../../../examples/adopters/security-scans/aegis/own-host.yaml). Change the repository patterns and the groups first.

A real two-door run needs a GitHub token with the three alert permissions on a test repository that has code scanning, Dependabot and secret scanning enabled, and a front-door test for this profile. Neither exists in this tree yet.

## Evidence

[`SecurityScansProfileTest`](../../../../examples/aegis-examples/src/test/java/io/github/vaquarkhan/aegis/examples/SecurityScansProfileTest.java) loads this profile against a local contract harness. It checks the method, path, query and JSON body of every tool, the documented dismissal values, the three roles, the repository allow-list, the approval sequence with a refused replay, that the secret never reaches the caller, and the dry-run receipt for the delete. `AdapterConfigsTest` counts the profile and its tools. That is not a run against GitHub.
