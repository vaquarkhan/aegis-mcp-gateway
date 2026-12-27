<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
  Licensed under the Apache License, Version 2.0
  https://www.apache.org/licenses/LICENSE-2.0
-->
# Issue triage adopter (GitHub Issues API)

`issue-triage.yaml` governs ten GitHub Issues operations for an agent that triages issues: five reads, four writes a person can undo (add labels, remove a label, add a comment, close an issue) and one destructive delete of a comment.

This is a Responsible AI workload profile. Its backend is not an Apache engine. It is the GitHub REST API, which many projects use for their issues.

## Why this source

The GitHub REST API is HTTP with JSON bodies, so every tool is a declarative `http` tool with a fixed method and path. There is no generic passthrough and no automatic API to MCP bridge. An endpoint that the file does not list cannot be called.

## Tools and roles

Every tool takes `owner` and `repo` and derives the typed resource `github:repo:<owner>/<repo>` from them. Policy decides on that resource.

| Tool | Class | GitHub request | Role that may call it |
| --- | --- | --- | --- |
| `issue_triage_list_issues` | READ | `GET /repos/{owner}/{repo}/issues` | reader, triager, maintainer |
| `issue_triage_get_issue` | READ | `GET /repos/{owner}/{repo}/issues/{issue_number}` | reader, triager, maintainer |
| `issue_triage_list_comments` | READ | `GET /repos/{owner}/{repo}/issues/{issue_number}/comments` | reader, triager, maintainer |
| `issue_triage_list_labels` | READ | `GET /repos/{owner}/{repo}/labels` | reader, triager, maintainer |
| `issue_triage_get_comment` | READ | `GET /repos/{owner}/{repo}/issues/comments/{comment_id}` | reader, triager, maintainer |
| `issue_triage_add_labels` | MUTATE | `POST /repos/{owner}/{repo}/issues/{issue_number}/labels` | triager, maintainer, with an approval |
| `issue_triage_remove_label` | MUTATE | `DELETE /repos/{owner}/{repo}/issues/{issue_number}/labels/{name}` | triager, maintainer, with an approval |
| `issue_triage_add_comment` | MUTATE | `POST /repos/{owner}/{repo}/issues/{issue_number}/comments` | triager, maintainer, with an approval |
| `issue_triage_close_issue` | MUTATE | `PATCH /repos/{owner}/{repo}/issues/{issue_number}` | triager, maintainer, with an approval |
| `issue_triage_delete_comment` | DESTRUCTIVE | `DELETE /repos/{owner}/{repo}/issues/comments/{comment_id}` | maintainer, with an approval and a dry-run receipt |

The dry run of `issue_triage_delete_comment` reads the exact comment through `issue_triage_get_comment`, so the approver sees the text that would be deleted.

## The sample policy

The groups in the file are examples. `project:<name>` and `pmc:<name>` are group shapes that an ASF sign-in mapping can issue for the committers and the PMC members of one project. They are not ASF policy. Replace all four groups with the ones your identity provider issues.

| Role | Example group | What it may do |
| --- | --- | --- |
| Triage reader | `issue-triage-readers` | READ |
| Triager | `project:example` | READ and MUTATE |
| Maintainer | `issue-triage-maintainers` | READ, MUTATE and DESTRUCTIVE |
| Approver | `pmc:example` | decide approval requests; calls no tool, and never decides a request of their own |

All three rules are limited to `github:repo:apache/example` and `github:repo:apache/example-*`. A call for any other repository is denied, whatever the GitHub token could reach. Replace those two patterns with your own repositories.

## What to know before you deploy it

- The gateway holds one GitHub token and every comment is posted as that identity. The Aegis audit journal records which caller asked and who approved. Use a fine-grained personal access token or a GitHub App installation token that is limited to the allow-listed repositories, with the Issues permission set to read and write.
- The token is read from `ISSUE_TRIAGE_GITHUB_TOKEN`. The file holds the variable name and never the token.
- Egress is limited to `api.github.com` over `https`. Argument URL checking stays on, so a comment that links to any other host is refused. If your triage comments need links to `github.com`, add that host to `egress.allowHosts`.
- The gateway enforces type, required arguments, unknown arguments, enum values, string length, numeric range and array size. It does not evaluate the `pattern` keyword. A hostile `owner`, `repo` or label name is stopped by the HTTP source and by the resource rule, as the comments in the file explain.
- GitHub compares owner and repository names without regard to case. Aegis patterns are case sensitive, so the allow rules fail closed for another spelling. Do not add a DENY rule that names a repository.
- A label whose name contains a slash can be added but cannot be removed through this profile, because the HTTP source refuses a slash in a path argument.
- `issue_triage_list_issues` also returns pull requests, because GitHub lists them as issues.

## Run it

There is no kept run for this profile. There is no `adopters/tutorials/issue-triage/ide/` folder to copy and no retained results.

[`issue-triage.yaml`](issue-triage.yaml) is the profile the contract test loads. It has no `host:` listener. To try it by hand against a test repository of your own, follow [`examples/adopters/issue-triage/HOW-TO-RUN.md`](../../../../examples/adopters/issue-triage/HOW-TO-RUN.md), which uses the hand-written [`own-host.yaml`](../../../../examples/adopters/issue-triage/aegis/own-host.yaml). Change the repository patterns and the groups first.

A real two-door run needs a GitHub token with the Issues permission on a test repository, and a front-door test for this profile. Neither exists in this tree yet.

## Evidence

[`IssueTriageProfileTest`](../../../../examples/aegis-examples/src/test/java/io/github/vaquarkhan/aegis/examples/IssueTriageProfileTest.java) loads this profile against a local contract harness. It checks the method, path, query and JSON body of every tool, the three roles, the repository allow-list, the approval sequence with a refused replay, and the dry-run receipt for the delete. `AdapterConfigsTest` counts the profile and its tools. That is not a run against GitHub.
