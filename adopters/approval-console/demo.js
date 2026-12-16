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
/*
 * Demo mode of the approver console: sample data and a stand-in for the admin API that lives in
 * the page. It is used when the address ends with #demo, for screenshots and for a first look,
 * and by the tests. It never opens a connection: the console is handed createTransport() in place
 * of fetch, and the answers are built from the data in memory.
 *
 * The stand-in follows docs/APPROVALS-API.md closely enough for the screen: the same routes, the
 * same bodies and the same error texts, including GET /whoami and the fields grantable,
 * resolvedResources and serverTime. It is not the gateway and it enforces nothing.
 */
(function (root, factory) {
  'use strict';
  const api = factory();
  if (typeof module === 'object' && module && module.exports) {
    module.exports = api;
  } else {
    root.AegisConsoleDemo = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  /* A reserved name that resolves nowhere. Nothing is ever sent to it. */
  const BASE = 'https://demo.invalid/aegis/v1';
  const TOKEN_TTL_SECONDS = 600;
  const NOT_APPROVER = 'caller is not in an approver group';
  const NOT_THIS_SOURCE = 'caller is not an approver for this source';

  function iso(ms) {
    return new Date(ms).toISOString();
  }

  function digest(seed) {
    let out = '';
    for (let i = 0; i < 64; i++) {
      out += ((seed * 7 + i * 13 + (i * i) % 11) % 16).toString(16);
    }
    return 'sha256:' + out;
  }

  /**
   * Four waiting requests and one grant, with times relative to nowMs.
   *
   * @param scene the demo view that is being opened; 'delegated' signs in a session that acts
   *              for the approver through a portal, which can look and cannot decide
   */
  function sampleData(nowMs, scene) {
    const minute = 60000;
    const request = function (n, id, tool, toolClass, job, name, actor, subject, chain, createdAgo, more) {
      return Object.assign({
        id: id,
        status: 'PENDING',
        actor: actor,
        effectiveSubject: subject,
        issuer: 'aegis-static',
        actorChain: chain,
        tool: tool,
        toolClass: toolClass,
        source: 'demo',
        /* The call named the job by id. The gateway looked the name up. */
        resources: ['demo:job:' + job, 'demo:job-name:' + name],
        resolvedResources: ['demo:job-name:' + name],
        argsDigest: digest(n),
        binding: digest(n + 40),
        traceId: digest(n + 80).slice(7, 39),
        evidence: {arguments: {jobId: job}},
        createdAt: iso(nowMs - createdAgo),
        expiresAt: iso(nowMs - createdAgo + 30 * minute)
      }, more || {});
    };
    return {
      /* The person the demo decides as. */
      approver: 'fiona',
      /* A client the session goes through. When it is set, the identity is delegated. */
      actingThrough: scene === 'delegated' ? 'portal' : '',
      /* What GET /whoami says the person approves. */
      approvesAllSources: false,
      approvesSources: ['demo'],
      /* true answers like a gateway from before whoami, grantable, resolvedResources and serverTime. */
      legacy: false,
      /* approval.grants of the pretend gateway; null turns grants off. */
      grantLimits: {maxTtlSeconds: 3600, maxUses: 5, classes: ['MUTATE']},
      requests: [
        request(1, 'apr_3f9c2a7d51e84b06a1d2c3e4f5a6b7c8', 'demo_stop_job', 'MUTATE', 'job-4', 'search-index-rebuild',
          'erin', 'erin', [], 28 * minute + 25000),
        request(2, 'apr_518eacb5a43174bbfe499b2eafb6fe0a', 'demo_stop_job', 'MUTATE', 'job-1', 'orders-enrichment',
          'litellm', 'alice', ['litellm'], 9 * minute, {correlationId: 'a7c83058-3d56-4279-9ab4-e93894b1ba16'}),
        request(3, 'apr_2a87e136a114ad51bfd9b85eb6996019', 'demo_delete_job', 'DESTRUCTIVE', 'job-3', 'nightly-report',
          'dana', 'dana', [], 4 * minute, {
            correlationId: 'req-7741-delete-nightly',
            receiptOrigin: 'gateway',
            approvalsNeeded: 2,
            approvers: [],
            evidence: {
              arguments: {jobId: 'job-3'},
              preview: {
                content: [{type: 'text', text: '{"id":"job-3","name":"nightly-report","state":"RUNNING","records":312}'}],
                structuredContent: {id: 'job-3', name: 'nightly-report', state: 'RUNNING', records: 312},
                isError: false
              }
            }
          }),
        request(4, 'apr_a0de982d376d5f56a9d2aa9fc6456c8b', 'demo_stop_job', 'MUTATE', 'job-2', 'clickstream-sessions',
          'dana', 'dana', [], 90000)
      ],
      grants: [{
        id: 'grt_ae810a0b40625ab98a4f97d9f95a184d',
        actor: 'dana',
        effectiveSubject: 'dana',
        tool: 'demo_stop_job',
        toolClass: 'MUTATE',
        source: 'demo',
        resources: ['demo:job:job-5', 'demo:job-name:hourly-rollup'],
        approver: 'gary',
        approvalRequestId: 'apr_77aa10c2f39b4d1e8a6b5c4d3e2f1a0b',
        createdAt: iso(nowMs - 18 * minute),
        expiresAt: iso(nowMs + 42 * minute),
        maxUses: 3,
        uses: 1
      }]
    };
  }

  function clone(value) {
    return JSON.parse(JSON.stringify(value));
  }

  /**
   * A function with the shape of fetch that answers from data. It changes data as the gateway
   * would: an approval, a decline, a grant and a revocation are remembered.
   *
   * @param data    as returned by sampleData()
   * @param options now: a function that returns the time in milliseconds
   */
  function createTransport(data, options) {
    const now = (options && options.now) || function () { return Date.now(); };
    let made = 0;

    function answer(status, body) {
      return {
        status: status,
        ok: status >= 200 && status < 300,
        headers: {get: function () { return null; }},
        json: function () { return Promise.resolve(clone(body)); }
      };
    }

    function refuse(status, error) {
      return answer(status, {error: error});
    }

    /* A list or read answer: the body, and the clock of the pretend gateway beside it. */
    function withTime(body) {
      return answer(200, data.legacy ? body : Object.assign({}, body, {serverTime: iso(now())}));
    }

    function live(record) {
      return Date.parse(record.expiresAt) > now();
    }

    function find(id) {
      return data.requests.filter(function (r) { return r.id === id; })[0];
    }

    function needed(r) {
      return typeof r.approvalsNeeded === 'number' ? r.approvalsNeeded : 1;
    }

    /* ---- who the caller is ---- */

    function delegated() {
      return Boolean(data.actingThrough);
    }

    function approvesAnything() {
      return data.approvesAllSources === true || (data.approvesSources || []).length > 0;
    }

    function approves(source) {
      return data.approvesAllSources === true || (data.approvesSources || []).indexOf(source) >= 0;
    }

    function isParty(r) {
      const parties = [r.actor, r.effectiveSubject].concat(r.actorChain || []);
      return parties.indexOf(data.approver) >= 0 || (delegated() && parties.indexOf(data.actingThrough) >= 0);
    }

    function whoAmI() {
      return answer(200, {
        actor: data.actingThrough || data.approver,
        effectiveSubject: data.approver,
        delegated: delegated(),
        approvesAllSources: data.approvesAllSources === true,
        approvesSources: (data.approvesSources || []).slice().sort()
      });
    }

    /* ---- what a reader is shown ---- */

    /* The text the grant route refuses a request with, or an empty string. Same order as the route. */
    function grantRefusal(r) {
      const limits = data.grantLimits;
      if (!limits) {
        return 'approval grants are not enabled on this gateway';
      }
      if (limits.classes.indexOf(r.toolClass) < 0) {
        return 'grants are not allowed for ' + r.toolClass + ' calls';
      }
      if (needed(r) > 1) {
        return 'a request that needs a quorum cannot be answered with a grant';
      }
      if (!r.resources || r.resources.length === 0) {
        return 'a grant needs a call that names a resource; this one does not';
      }
      return '';
    }

    /* A request as a read route returns it. grantable only for a reader who could decide it. */
    function view(r) {
      const out = clone(r);
      if (data.legacy) {
        delete out.resolvedResources;
        return out;
      }
      if (r.status === 'PENDING' && !delegated() && approves(r.source) && !isParty(r)) {
        const reason = grantRefusal(r);
        out.grantable = reason
          ? {allowed: false, reason: reason}
          : {allowed: true, maxTtlSeconds: data.grantLimits.maxTtlSeconds, maxUses: data.grantLimits.maxUses};
      }
      return out;
    }

    /* The answer of a decision: the request, without grantable and without serverTime. */
    function decided(r) {
      return answer(200, data.legacy ? view(r) : r);
    }

    function pending(source) {
      if (!approvesAnything()) {
        return refuse(403, NOT_APPROVER);
      }
      if (source && !approves(source)) {
        return refuse(403, NOT_THIS_SOURCE);
      }
      const list = data.requests.filter(function (r) {
        return r.status === 'PENDING' && live(r) && approves(r.source) && (!source || r.source === source);
      });
      list.sort(function (a, b) { return a.createdAt < b.createdAt ? -1 : a.createdAt > b.createdAt ? 1 : 0; });
      return withTime({pending: list.map(view)});
    }

    function grantsInForce(source) {
      if (!approvesAnything()) {
        return refuse(403, NOT_APPROVER);
      }
      if (source && !approves(source)) {
        return refuse(403, NOT_THIS_SOURCE);
      }
      return withTime({grants: data.grants.filter(function (g) {
        return live(g) && approves(g.source) && (!source || g.source === source);
      })});
    }

    function read(id) {
      const r = find(id);
      if (!r || !live(r) || !(approves(r.source) || isParty(r))) {
        return refuse(404, 'approval request not found or expired');
      }
      const out = view(r);
      if (!data.legacy) {
        out.serverTime = iso(now());
      }
      return answer(200, out);
    }

    /* The checks every decision passes, in the order of section 1.4 of the API document. */
    function authorised(id) {
      if (!approvesAnything()) {
        return {refusal: refuse(403, NOT_APPROVER)};
      }
      if (delegated()) {
        return {refusal: refuse(403, 'approvals must be made by a non-delegated identity')};
      }
      const r = find(id);
      if (!r || !approves(r.source)) {
        return {refusal: refuse(404, 'approval request not found or expired')};
      }
      if (isParty(r)) {
        return {refusal: refuse(403, 'separation of duties: a requester cannot approve their own request')};
      }
      if (!live(r)) {
        return {refusal: refuse(410, 'approval request has expired')};
      }
      return {request: r};
    }

    function decide(id, approve) {
      const check = authorised(id);
      if (check.refusal) {
        return check.refusal;
      }
      const r = check.request;
      if (r.status !== 'PENDING') {
        return refuse(409, 'approval request was already decided');
      }
      if (approve && needed(r) > 1) {
        if (r.approvers.indexOf(data.approver) >= 0) {
          return refuse(409, 'this approver has already approved this request');
        }
        r.approvers.push(data.approver);
        r.approvers.sort();
        if (r.approvers.length < needed(r)) {
          return decided(r);
        }
      }
      r.decidedBy = needed(r) > 1 && approve ? r.approvers.join(',') : data.approver;
      r.decidedAt = iso(now());
      if (approve) {
        r.status = 'APPROVED';
        r.tokenExpiresAt = iso(now() + TOKEN_TTL_SECONDS * 1000);
      } else {
        r.status = 'DENIED';
        delete r.approvers;
      }
      return decided(r);
    }

    function grant(id, body) {
      const check = authorised(id);
      if (check.refusal) {
        return check.refusal;
      }
      const r = check.request;
      const limits = data.grantLimits;
      const ttl = body && Number.isInteger(body.ttlSeconds) ? body.ttlSeconds : null;
      const uses = body && Number.isInteger(body.maxUses) ? body.maxUses : null;
      if (ttl === null || uses === null) {
        return refuse(400, 'a grant needs a JSON body with integer ttlSeconds and maxUses');
      }
      const reason = grantRefusal(r);
      if (reason) {
        return refuse(409, reason);
      }
      if (ttl < 1 || ttl > limits.maxTtlSeconds) {
        return refuse(400, 'ttlSeconds must be between 1 and ' + limits.maxTtlSeconds);
      }
      if (uses < 1 || uses > limits.maxUses) {
        return refuse(400, 'maxUses must be between 1 and ' + limits.maxUses);
      }
      if (r.status !== 'PENDING') {
        return refuse(409, 'approval request was already decided');
      }
      made++;
      const grantId = 'grt_' + ('de30' + made.toString(16)).padStart(32, '0');
      const expiresAt = iso(now() + ttl * 1000);
      data.grants.push({
        id: grantId,
        actor: r.actor,
        effectiveSubject: r.effectiveSubject,
        tool: r.tool,
        toolClass: r.toolClass,
        source: r.source,
        resources: r.resources,
        approver: data.approver,
        approvalRequestId: r.id,
        createdAt: iso(now()),
        expiresAt: expiresAt,
        maxUses: uses,
        uses: 0
      });
      r.status = 'GRANTED';
      r.decidedBy = data.approver;
      r.decidedAt = iso(now());
      r.grant = {id: grantId, expiresAt: expiresAt, maxUses: uses};
      return decided(r);
    }

    function revoke(grantId) {
      if (!approvesAnything()) {
        return refuse(403, NOT_APPROVER);
      }
      if (delegated()) {
        return refuse(403, 'a grant must be revoked by a non-delegated identity');
      }
      const g = data.grants.filter(function (x) { return x.id === grantId && live(x) && approves(x.source); })[0];
      if (!g) {
        return refuse(404, 'grant not found or no longer in force');
      }
      data.grants.splice(data.grants.indexOf(g), 1);
      return answer(200, Object.assign({}, g, {status: 'REVOKED', revokedBy: data.approver}));
    }

    function route(method, parts, body) {
      if (parts.length === 1 && parts[0] === 'whoami' && method === 'GET' && !data.legacy) {
        return whoAmI();
      }
      if (parts[0] !== 'approvals') {
        return refuse(404, 'not found');
      }
      if (parts.length === 1 && method === 'GET') {
        return pending('');
      }
      if (parts.length === 3 && method === 'GET' && parts[1] === 'source') {
        return pending(parts[2]);
      }
      if (parts[1] === 'grants') {
        if (parts.length === 2 && method === 'GET') {
          return grantsInForce('');
        }
        if (parts.length === 4 && method === 'GET' && parts[2] === 'source') {
          return grantsInForce(parts[3]);
        }
        if (parts.length === 4 && method === 'POST' && parts[3] === 'revoke') {
          return revoke(parts[2]);
        }
        return refuse(404, 'not found');
      }
      if (parts.length === 2 && method === 'GET') {
        return read(parts[1]);
      }
      if (parts.length === 3 && method === 'POST' && parts[2] === 'grant') {
        return grant(parts[1], body);
      }
      if (parts.length === 3 && method === 'POST' && (parts[2] === 'approve' || parts[2] === 'deny')) {
        return decide(parts[1], parts[2] === 'approve');
      }
      return refuse(404, 'not found');
    }

    return function transport(url, init) {
      return Promise.resolve().then(function () {
        const address = String(url);
        if (address.indexOf(BASE + '/') !== 0) {
          return refuse(404, 'not found');
        }
        const parts = address.slice(BASE.length).split('/').filter(function (p) { return p !== ''; }).map(decodeURIComponent);
        let body = null;
        if (init && typeof init.body === 'string') {
          try {
            body = JSON.parse(init.body);
          } catch (e) {
            body = null;
          }
        }
        return route((init && init.method) || 'GET', parts, body);
      });
    };
  }

  return {base: BASE, sampleData: sampleData, createTransport: createTransport};
});
