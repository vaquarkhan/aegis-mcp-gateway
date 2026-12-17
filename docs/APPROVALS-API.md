<!--
  Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors

  Licensed under the Apache License, Version 2.0 (the "License");
  you may not use this file except in compliance with the License.
  You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->
# Approvals API

The contract an external portal or script uses to show pending approvals and to approve or decline
them. Aegis has no approval screen of its own. It is the API and the decision point; the portal
renders. The step-by-step guide for a portal team is in
[RESPONSIBLE-AI-INTEGRATION.md](RESPONSIBLE-AI-INTEGRATION.md#6-approvals-in-a-portal).

## 0. Summary

| Question | Answer |
| --- | --- |
| What is it | JSON routes: list pending requests, list one source's pending requests, read one request, approve or decline one request, tell the caller who they are and which sources they approve, and, when grants are enabled, answer a request with a grant, list grants and revoke one |
| Base path, own host | `host.listen.adminPath`, default `/aegis/v1`, on the MCP listener or on `host.adminListen` when that is set |
| Base path, Knox | `/gateway/<topology>/aegis-mcp/v1/admin` |
| Who is the caller | The person, with their own credential. The portal passes that credential through. An identity that a proxy only asserts can read its own requests and can never decide |
| Who may decide | A member of `access.approverGroups` (any source) or of `access.approverGroupsBySource[source]` (that source), who is not the requester |
| Request bodies | None, except the grant route. Other `POST` bodies are ignored |
| Response type | `application/json`, `Cache-Control: no-store` |
| Where the token goes | To the requester only, from `GET /approvals/{id}`. An approver never receives it |
| What a decision changes | Nothing runs. An approval lets the requester repeat the same call once. A grant lets the requester repeat calls to the same tool on the same resources until its time or its uses run out |

## 1. Routes

### 1.1 `GET /approvals`

Every pending request the caller may decide, oldest first.

| Status | Body | When |
| --- | --- | --- |
| 200 | [`PendingList`](#pendinglist) | The caller is in an approver group |
| 403 | [`Error`](#error) `caller is not in an approver group` | The caller is in no gateway-wide and no source approver group |

A member of only one source's approver group gets that source's requests. A member of a gateway-wide
approver group gets every source. The list carries serverTime, the gateway's clock, so a screen
can count down to each expiresAt when its own clock is wrong.

### 1.2 `GET /approvals/source/{source}`

The pending requests of one source, oldest first. `source` is the `sources[].id` from the gateway
configuration. This is the route for one project's queue.

| Status | Body | When |
| --- | --- | --- |
| 200 | [`PendingList`](#pendinglist) | The caller may decide requests for this source. An unknown source id gives an empty list to a gateway-wide approver |
| 403 | `Error` `caller is not in an approver group` | The caller approves nothing on this gateway |
| 403 | `Error` `caller is not an approver for this source` | The caller approves other sources but not this one |

### 1.3 `GET /approvals/{id}`

One request, in any status, until it expires.

| Status | Body | When |
| --- | --- | --- |
| 200 | [`ApprovalRequest`](#approvalrequest) with `token` | The caller is the requester and the request is approved |
| 200 | `ApprovalRequest` without `token` | The caller is the requester and the request is pending or declined, or the caller may decide requests for its source |
| 404 | `Error` `approval request not found or expired` | Unknown or expired id, a malformed id, or a caller who is neither the requester nor an approver for its source |

The answer carries `serverTime` beside the fields of the request. A pending request read by a
caller who could decide it also carries `grantable`; see [ApprovalRequest](#approvalrequest).

### 1.4 `POST /approvals/{id}/approve` and `POST /approvals/{id}/deny`

Approve or decline. The checks run in this order and the first failure answers.

| Status | Body | When |
| --- | --- | --- |
| 200 | `ApprovalRequest` with `status`, `decidedBy`, `decidedAt` and no `token` | The decision was journaled and recorded |
| 503 | `Error` `approval is not configured` | The gateway has no approval signing key or no approver group |
| 403 | `Error` `caller is not in an approver group` | The caller approves nothing on this gateway |
| 403 | `Error` `approvals must be made by a non-delegated identity` | The caller acts for someone else: a token with an `act` claim, or an identity asserted by a trusted client |
| 404 | `Error` `approval request not found or expired` | Unknown or expired id, or the caller is not an approver for the request's source |
| 403 | `Error` `separation of duties: a requester cannot approve their own request` | The caller is the requester, the user the requester acted for, or any party in its delegation chain. Names are compared after Unicode NFKC normalisation and case folding |
| 410 | `Error` `approval request has expired` | The request passed its `expiresAt` |
| 409 | `Error` `approval request was already decided` | Someone decided first. Read the request to see the outcome |
| 409 | `Error` `this approver has already approved this request` | The same person already approved, however the name is spelled |
| 503 | `Error` `the audit journal could not record this decision, so it was not made` | The journal is unavailable. Nothing changed; retry later |

A refused attempt (403, the source 404, or the 409 for an approver who already approved) is written
to the audit journal as `APPROVAL_REFUSED`. A
decision is written as `APPROVAL_DECISION` before it takes effect.

With a quorum (`approval.quorum`), an approval that is not the last one answers 200 with
`status: PENDING`, `approvalsNeeded` and the `approvers` so far. The same person approving again
answers 409 `this approver has already approved this request`. One decline closes the request.

### 1.5 `POST /approvals/{id}/grant`

Answer a request with a time-boxed grant. Needs `approval.grants`. Body:
`{"ttlSeconds": 600, "maxUses": 3}`, at most 1 KiB. The checks of 1.4 apply first, then:

| Status | Body | When |
| --- | --- | --- |
| 200 | `ApprovalRequest` with `status: GRANTED` and `grant: {id, expiresAt, maxUses}` | The grant was journaled and is in force |
| 400 | `Error` | The body is missing or `ttlSeconds` or `maxUses` is outside the configured limits |
| 409 | `Error` `approval grants are not enabled on this gateway` | No `approval.grants` section |
| 409 | `Error` `grants are not allowed for <class> calls` | The class is not in `approval.grants.classes` |
| 409 | `Error` `a request that needs a quorum cannot be answered with a grant` | A quorum applies |
| 409 | `Error` `a grant needs a call that names a resource; this one does not` | The call names no typed resource |
| 409 | `Error` `this request cannot be answered with a grant` | The stored request has a class this gateway cannot read |

A client does not have to try in order to find out. The read routes say whether a pending request
can be granted and within which limits, in `grantable`. The grant route still checks everything.

### 1.6 `GET /approvals/grants`, `GET /approvals/grants/source/{source}`, `POST /approvals/grants/{grantId}/revoke`

List the grants in force that the caller may revoke (`{"grants": [...]}`, each with `id`, `tool`,
`resources`, `approver`, `maxUses`, `uses`, `expiresAt`), or end one. A revocation answers 200 with
`status: REVOKED`, is journaled as `GRANT_REVOKED` before it takes effect, and answers 404 for a
grant that is unknown, over, or not the caller's to revoke. The reply of the revoke route is a grant
object with `revokedBy`, not an `ApprovalRequest`, so `REVOKED` is not a value of
`ApprovalRequest.status`. The two list answers carry `serverTime` beside `grants`.

| Status | Body | When |
| --- | --- | --- |
| 403 | `Error` `caller is not in an approver group` | The caller approves nothing on this gateway |
| 403 | `Error` `caller is not an approver for this source` | The list of a source the caller does not approve |
| 403 | `Error` `a grant must be revoked by a non-delegated identity` | The caller acts for someone else |
| 404 | `Error` `grant not found or no longer in force` | The grant is unknown, over, already revoked, or belongs to a source the caller does not approve |

### 1.7 `GET /whoami`

What the caller's own credential says about the caller. A screen uses it to name the signed-in
person, to leave out the decision buttons for an identity that can never decide, and to know which
queues to offer.

| Status | Body | When |
| --- | --- | --- |
| 200 | [`WhoAmI`](#whoami) | Any authenticated caller who may reach the admin route |

The answer is about the caller only. It holds no group name, no other identity and no setting of
the gateway. `approvesSources` names a source only when the caller is in that source's own approver
group, which the caller can already learn from 1.2. Nothing is journaled.

A caller who approves nothing gets 200 with `approvesAllSources: false` and an empty list. The
checks of a decision are not run here: separation of duties depends on the request, so compare
`actor` with the `actor`, `effectiveSubject` and `actorChain` of a request before offering a
decision, and expect the decision route to have the last word.

### 1.8 Answers every route can give

| Status | Body | When |
| --- | --- | --- |
| 401 | `Error` `authentication required`, with a `WWW-Authenticate` challenge | No credential, or one that does not verify |
| 403 | `Error` `origin not allowed` | The request has an `Origin` header that is not in `server.allowedOrigins` |
| 403 | `Error` `caller is not allowed to reach this route` | `host.routes.adminGroups` is set and the caller is in none of them |
| 403 | `Error` `token lacks a required scope` | `host.routes.adminScopes` is set and the token does not carry them |
| 403 | `Error` `identity assertion refused` | A bad or unauthorised identity assertion (own host with `host.identity.assertion`) |
| 404 | `Error` `not found` | Any other path or method |
| 429 | `Error`, with `Retry-After` | The per-address limiter refused the request (`host.limits`) |
| 500 | `Error` `admin operation failed (<type>)` | An unexpected failure. No exception text is returned |
| 500 | `Error` `internal error` | Own host only: an unexpected failure before the admin API was reached. No exception text is returned |

## 2. Schemas

### PendingList

```yaml
PendingList:
  type: object
  required: [pending]
  properties:
    pending:
      type: array
      maxItems: 500
      description: Pending requests the caller may decide, oldest first.
      items: {$ref: "#/ApprovalRequest"}
    truncated:
      type: boolean
      description: >
        Present and true only when more pending requests exist than were returned. Decide some and
        list again.
    serverTime:
      type: string
      format: date-time
      description: >
        The gateway's clock when it answered, written as createdAt and expiresAt are. Count down
        to expiresAt from this value, not from the clock of the browser.
```

Example:

```json
{
  "pending": [
    {
      "id": "apr_3f9c1d5e7a2b4c6d8e0f1a2b3c4d5e6f",
      "status": "PENDING",
      "actor": "janedoe",
      "effectiveSubject": "janedoe",
      "tool": "flink_stop_job",
      "toolClass": "DESTRUCTIVE",
      "source": "flink",
      "resources": ["flink:job:4134a1b2", "flink:job-name:orders-enrichment"],
      "createdAt": "2026-12-12T10:00:00Z",
      "expiresAt": "2026-12-12T10:30:00Z",
      "grantable": {"allowed": false, "reason": "grants are not allowed for DESTRUCTIVE calls"}
    }
  ],
  "serverTime": "2026-12-12T10:04:10.250Z"
}
```

The example leaves out `issuer`, `actorChain`, `argsDigest`, `binding` and `evidence`.

### ApprovalRequest

```yaml
ApprovalRequest:
  type: object
  required: [id, status, actor, effectiveSubject, issuer, actorChain, tool, toolClass, source,
             resources, argsDigest, binding, createdAt, expiresAt]
  properties:
    id:
      type: string
      pattern: "^apr_[0-9a-f]{32}$"
    status:
      type: string
      enum: [PENDING, APPROVED, DENIED, GRANTED]
    actor:
      type: string
      description: The authenticated party that made the call. For an asserted identity, the client.
    effectiveSubject:
      type: string
      description: The user the call acts for. Equal to actor unless the identity is delegated.
    issuer:
      type: string
      description: Identity source of the requester, for example the JWT issuer.
    actorChain:
      type: array
      items: {type: string}
      description: Delegation chain, outermost first. Empty for a direct caller.
    tool:
      type: string
      description: Exposed tool name.
    toolClass:
      type: string
      enum: [MUTATE, DESTRUCTIVE]
    source:
      type: string
      description: The sources[].id the tool belongs to.
    resources:
      type: array
      items: {type: string}
      description: Typed resources the call touches, for example "flink:job:a1b2".
    resolvedResources:
      type: array
      items: {type: string}
      description: >
        The entries of resources that the call did not name: a resource lookup read them from the
        backend (resources[].lookup). Every entry is also in resources. Absent when the call has
        no looked-up resource. The journal field of the same name holds the same values.
    argsDigest:
      type: string
      description: sha256 digest of the canonical arguments the backend would receive.
    binding:
      type: string
      description: >
        Digest over the gateway name, tool, class, source, resources, argsDigest and the pinned tool
        definition. The approval is valid for this binding only.
    evidence:
      type: object
      description: What the approver decides on. Redacted like tool output, at most 8 KiB each.
      properties:
        arguments:
          description: The arguments the backend would receive.
        preview:
          description: The dry-run result, when the requester ran a dry run first.
        inputResponses:
          description: Multi round-trip answers that would also reach the backend.
        requestStateDigest:
          type: string
    createdAt: {type: string, format: date-time}
    expiresAt:
      type: string
      format: date-time
      description: After this the request is gone. Default 30 minutes after createdAt.
    decidedBy:
      type: string
      description: >
        The approver. Present once decided. With a quorum, the names of all approvers joined by
        commas; approvers lists them one by one.
    decidedAt: {type: string, format: date-time}
    tokenExpiresAt:
      type: string
      format: date-time
      description: Present once approved. At most 15 minutes after decidedAt.
    token:
      type: string
      description: >
        The single-use approval token. Present only for the requester, only when status is APPROVED.
    grantable:
      type: object
      required: [allowed]
      description: >
        Whether this request can be answered with a grant (1.5). Present only on the read routes
        (1.1, 1.2, 1.3), only while status is PENDING, and only for a caller who could decide the
        request: an approver for its source who is not a delegated identity and not the requester.
        Nobody else is told the limits. The grant route still checks everything.
      properties:
        allowed:
          type: boolean
        reason:
          type: string
          description: >
            Present when allowed is false: the error text the grant route would answer with (grants
            not enabled, class not allowed, a quorum applies, the call names no resource).
        maxTtlSeconds:
          type: integer
          description: Present when allowed is true. The longest ttlSeconds the grant route accepts.
        maxUses:
          type: integer
          description: Present when allowed is true. The largest maxUses the grant route accepts.
    serverTime:
      type: string
      format: date-time
      description: >
        Present on the answer of GET /approvals/{id} only. The gateway's clock when it answered,
        as in PendingList. The requests inside a list do not repeat it.
    correlationId:
      type: string
      description: >
        The request id of the call that opened this request, when that call carried one. A later
        call that reuses the request does not replace it.
    traceId:
      type: string
      description: The trace id of the call that opened this request.
```

When an evidence value is larger than 8 KiB it is replaced by
`{"truncated": true, "bytes": <size>, "head": "<first 4 KiB>"}`.

Fields that appear only when the call that opened the request carried them:

| Field | When |
| --- | --- |
| `correlationId` | The call that opened the request carried a request id |
| `traceId` | The call that opened the request had a trace id. Requests stored before this change may have none |
| `approvalsNeeded` | A quorum applies to the request |
| `approvers` | While a quorum request is pending, and once it is approved |
| `grant` | The request was answered with a grant; `status` is then `GRANTED` |
| `receiptOrigin` | `gateway`: the preview in `evidence` was run by the gateway when it held the call |
| `resolvedResources` | The call's resources include a value a resource lookup read from the backend |
| `grantable` | A pending request, read by a caller who could decide it |

`grantable` has one of two shapes:

```text
{"allowed": true, "maxTtlSeconds": 600, "maxUses": 3}
{"allowed": false, "reason": "a request that needs a quorum cannot be answered with a grant"}
```

### WhoAmI

```yaml
WhoAmI:
  type: object
  required: [actor, effectiveSubject, delegated, approvesAllSources, approvesSources]
  properties:
    actor:
      type: string
      description: The authenticated party, as ApprovalRequest.actor names a requester.
    effectiveSubject:
      type: string
      description: The user the caller acts for. Equal to actor unless the identity is delegated.
    delegated:
      type: boolean
      description: >
        True for a token with an act claim and for an identity asserted by a trusted client. A
        delegated identity can read what its groups cover and can never approve, decline, grant
        or revoke.
    approvesAllSources:
      type: boolean
      description: True when the caller is in a gateway-wide approver group (access.approverGroups).
    approvesSources:
      type: array
      items: {type: string}
      description: >
        The sources[].id values whose own approver group the caller is in
        (access.approverGroupsBySource), in name order. With approvesAllSources true the caller
        approves every source, listed here or not.
```

Example, for a member of one project's committee:

```json
{
  "actor": "fiona",
  "effectiveSubject": "fiona",
  "delegated": false,
  "approvesAllSources": false,
  "approvesSources": ["flink"]
}
```

### Error
```yaml
Error:
  type: object
  required: [error]
  properties:
    error: {type: string}
```

## 3. Error to screen message

Messages a portal can show. The `error` text is stable; match on status and text, not on text alone.

| Status | `error` | Suggested message | Offer a retry |
| --- | --- | --- | --- |
| 401 | `authentication required` | Your sign-in has expired. Sign in again. | After sign-in |
| 403 | `caller is not in an approver group` | You are not an approver on this gateway. | No |
| 403 | `caller is not an approver for this source` | You are not an approver for this project. | No |
| 403 | `approvals must be made by a non-delegated identity` | Approvals need your own sign-in. This session acts on your behalf and cannot approve. | After a direct sign-in |
| 403 | `separation of duties: a requester cannot approve their own request` | You asked for this action, so someone else has to approve it. | No |
| 403 | `caller is not allowed to reach this route` | Your account cannot use the approvals page. | No |
| 403 | `token lacks a required scope` | Your sign-in does not carry the permission the approvals page needs. | After a sign-in that carries it |
| 403 | `identity assertion refused` | The portal could not act for your account. Contact the portal administrator. | No |
| 403 | `origin not allowed` | This portal address is not registered with the gateway. | No |
| 403 | `a grant must be revoked by a non-delegated identity` | Ending a grant needs your own sign-in. This session acts on your behalf and cannot end it. | After a direct sign-in |
| 404 | `approval request not found or expired` | This request no longer exists, or it belongs to another project. | No, refresh the list |
| 404 | `grant not found or no longer in force` | This grant has ended, was already ended by someone, or belongs to another project. | No, refresh the list |
| 404 | `not found` | The gateway has no such page. Check the gateway address this portal uses. | No |
| 409 | `approval request was already decided` | Someone else already decided this request. | No, refresh the list |
| 409 | `this approver has already approved this request` | You have already approved this request. It needs another approver. | No |
| 409 | `approval grants are not enabled on this gateway` | Grants are not set up on this gateway. Approve or decline the request instead. | No |
| 409 | `grants are not allowed for <class> calls` | This kind of action cannot be answered with a grant. Approve or decline the request instead. | No |
| 409 | `a request that needs a quorum cannot be answered with a grant` | This request needs several approvers, so it cannot be answered with a grant. | No |
| 409 | `a grant needs a call that names a resource; this one does not` | This call names no resource, so it cannot be answered with a grant. | No |
| 409 | `this request cannot be answered with a grant` | This request cannot be answered with a grant. Approve or decline the request instead. | No |
| 400 | any, from the grant route | The lifetime or the number of uses of the grant is missing or outside what this gateway allows. | After correcting the values |
| 410 | `approval request has expired` | This request expired before it was decided. The requester has to ask again. | No |
| 429 | any | Too many requests. Try again shortly. | After `Retry-After` seconds |
| 503 | `the audit journal could not record this decision, so it was not made` | The decision could not be recorded, so it was not made. Try again. | Yes |
| 503 | `approval is not configured` | Approvals are not set up on this gateway. | No |
| 500 | `admin operation failed (...)` | Something went wrong on the gateway. | Yes, once |
| 500 | `internal error` | Something went wrong on the gateway. | Yes, once |

The 409 grant rows can be shown before the approver tries: `grantable.reason` on a request holds
the same text (see [ApprovalRequest](#approvalrequest)).

## 4. Rules a client can rely on

- **A decision is final.** A request is decided once. There is no undo route; a declined request
  has to be asked for again by repeating the call. With a quorum (`approval.quorum`) the request
  stays `PENDING` until enough different approvers have approved, and each approver counts once.
  A grant (`approval.grants`) is the one answer that can be ended early, by revoking it.
- **An approval is for one exact call.** It is bound to the requester, the tool, its class, the
  source, the resources, the arguments and the tool definition in force. Changing any of them needs a
  new request.
- **The token is single use and short lived.** It expires at `tokenExpiresAt` and is spent by the
  first call that passes every other control.
- **A requester may not need the token.** When the gateway sets `approval.promoteOnRetry: true`,
  the requester repeats the same call after the approval and the gateway applies the stored token
  itself. The token keeps the properties above. A portal's part is the same either way.
- **Listing does not change state.** The list routes for requests and for grants, the read route
  and `GET /whoami` are safe to poll.
- **New fields may appear.** Additions to an answer are new fields; an existing field keeps its
  meaning. A client should ignore a field it does not know.
- **Requests are deduplicated.** Repeating the same call while its request is pending or approved
  returns the same `id`, so an agent that retries does not fill the queue.
- **One caller can open 100 new requests an hour.** Beyond that the tool call is denied with
  `RATE_LIMITED` (step 6) and a message to retry later, with no `approvalRequestId`. That is
  distinct from a normal hold (`APPROVAL_REQUIRED` with an `approvalRequestId`): clients that key on
  the deny code should back off rather than poll for an approval. See
  [DENY-CODES.md](DENY-CODES.md).

## 5. What is not here

No route creates, edits or cancels a request, changes the tool catalog, or contains a server. Tool
and prompt acceptance (`/catalog`, `/prompts`), token revocation, result release and audit
verification are separate admin routes. Acceptance uses `access.approverGroups`. Token revocation
(`access.revokerGroups`), result release (`access.resultReleaseGroups`) and audit verification
(`access.auditVerifierGroups`) each have their own group key; see
[CONFIGURATION.md](CONFIGURATION.md#access-approval-vrp).

No screen is here either, and the gateway serves none. A reference client is in the repository:
the [approver console](https://github.com/vaquarkhan/aegis-mcp-gateway/blob/{{ site.github.source.branch }}/adopters/approval-console/README.md),
a static page that calls these routes from the approver's browser with the approver's own token.
Host it yourself, or copy from it into a portal.
