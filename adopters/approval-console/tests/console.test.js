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
 * Unit tests for the pure logic of console.js, the gateway client and the demo stand-in.
 * No browser and no package: run with  node --test  from this folder or its parent.
 */
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const c = require('../console.js');
const demo = require('../demo.js');

const HERE = __dirname;
const ROOT = path.join(HERE, '..');
const NOW = Date.parse('2026-12-12T02:40:00Z');

/* A request as the gateway returned it in a live run (ids and digests shortened by hand). */
function liveRequest(more) {
  return Object.assign({
    id: 'apr_8a56e7babab7d7de1a53193f645fd08b',
    status: 'PENDING',
    actor: 'litellm',
    effectiveSubject: 'alice',
    issuer: 'aegis-static',
    actorChain: ['litellm'],
    tool: 'demo_stop_job',
    toolClass: 'MUTATE',
    source: 'demo',
    resources: ['demo:job:job-1', 'demo:job-name:orders-enrichment'],
    resolvedResources: ['demo:job-name:orders-enrichment'],
    argsDigest: 'sha256:0b4b0e03bcb05d9658b362eda546b18b7f163746c31520229b22ad0256cc8e15',
    binding: 'sha256:a2f475ef90f9ed7cbac9c4940ee8a31acf42d9f5a53889baf0e911ed8934729e',
    correlationId: 'probe-req-0001',
    traceId: 'f80d0bd69f9db30d15767280d158873e',
    evidence: {arguments: {jobId: 'job-1'}},
    createdAt: '2026-12-12T02:38:55.142682400Z',
    expiresAt: '2026-12-12T03:08:55.142682400Z',
    grantable: {allowed: true, maxTtlSeconds: 3600, maxUses: 5}
  }, more || {});
}

function destructiveRequest(more) {
  return liveRequest(Object.assign({
    id: 'apr_2a87e136a114ad51bfd9b85eb6996019',
    actor: 'dana',
    effectiveSubject: 'dana',
    actorChain: [],
    tool: 'demo_delete_job',
    toolClass: 'DESTRUCTIVE',
    resources: ['demo:job:job-3', 'demo:job-name:nightly-report'],
    resolvedResources: ['demo:job-name:nightly-report'],
    grantable: {allowed: false, reason: 'grants are not allowed for DESTRUCTIVE calls'},
    correlationId: undefined,
    evidence: {
      arguments: {jobId: 'job-3'},
      preview: {content: [{type: 'text', text: '{"id":"job-3"}'}], structuredContent: {id: 'job-3'}, isError: false}
    },
    receiptOrigin: 'gateway',
    approvalsNeeded: 2,
    approvers: []
  }, more || {}));
}

/* ---------- section 3 of APPROVALS-API.md ---------- */

/** The rows of the "Error to screen message" table, read from the document itself. */
function documentedMessages() {
  const doc = fs.readFileSync(path.join(ROOT, '..', '..', 'docs', 'APPROVALS-API.md'), 'utf8');
  const section = doc.split('## 3. Error to screen message')[1].split('\n## ')[0];
  const rows = [];
  section.split('\n').forEach(function (line) {
    const cells = line.split('|').map(function (s) { return s.trim(); });
    if (cells.length >= 6 && /^[0-9]{3}$/.test(cells[1])) {
      rows.push({status: Number(cells[1]), error: cells[2].replace(/`/g, ''), message: cells[3], retry: cells[4]});
    }
  });
  return rows;
}

test('every row of section 3 gives the documented message', function () {
  const rows = documentedMessages();
  assert.equal(rows.length, 27, 'the table has 27 rows; if it changed, update console.js');
  rows.forEach(function (row) {
    let error = row.error;
    let context = 'decide';
    if (error === 'any, from the grant route') {
      error = 'ttlSeconds must be between 1 and 3600';
      context = 'grant';
    } else if (error === 'any') {
      error = 'slow down';
    } else if (error === 'grants are not allowed for <class> calls') {
      error = 'grants are not allowed for DESTRUCTIVE calls';
    } else if (error === 'admin operation failed (...)') {
      error = 'admin operation failed (IllegalStateException)';
    }
    const got = c.messageFor(row.status, error, context, null);
    assert.equal(got.message, row.message, row.status + ' ' + row.error);
    assert.equal(got.listed, true, row.status + ' ' + row.error);
    assert.equal(got.signOut, row.status === 401);
  });
});

test('the retry advice follows the table', function () {
  assert.equal(c.messageFor(401, 'authentication required', 'list', null).retry, 'after-sign-in');
  assert.equal(c.messageFor(404, 'approval request not found or expired', 'decide', null).retry, 'refresh');
  assert.equal(c.messageFor(409, 'approval request was already decided', 'decide', null).refresh, true);
  assert.equal(c.messageFor(503, 'the audit journal could not record this decision, so it was not made', 'decide', null).retry, 'again');
  assert.equal(c.messageFor(503, 'approval is not configured', 'decide', null).retry, 'none');
  assert.equal(c.messageFor(500, 'admin operation failed (X)', 'decide', null).retry, 'once');
  assert.equal(c.messageFor(400, 'maxUses must be between 1 and 5', 'grant', null).retry, 'after-correction');
  assert.equal(c.messageFor(403, 'a grant must be revoked by a non-delegated identity', 'revoke', null).retry, 'after-sign-in');
  assert.equal(c.messageFor(404, 'grant not found or no longer in force', 'revoke', null).retry, 'refresh');
  assert.equal(c.messageFor(404, 'not found', 'list', null).retry, 'none');
  assert.equal(c.messageFor(409, 'this request cannot be answered with a grant', 'grant', null).retry, 'none');
  assert.equal(c.messageFor(500, 'internal error', 'list', null).retry, 'once');
});

test('the console keeps no table of its own beside section 3', function () {
  assert.equal(c.UNLISTED_MESSAGES, undefined);
  const rows = documentedMessages().filter(function (row) { return !/^any|<class>|\(\.\.\.\)/.test(row.error); });
  assert.deepEqual(c.LISTED_MESSAGES.map(function (m) { return m[0] + ' ' + m[1]; }).sort(),
    rows.map(function (row) { return row.status + ' ' + row.error; }).sort());
});

test('a 429 says how long to wait when the gateway says so', function () {
  assert.equal(c.messageFor(429, 'rate limited', 'list', 30).message, 'Too many requests. Try again shortly. Wait 30 seconds.');
  assert.equal(c.messageFor(429, '', 'list', null).message, 'Too many requests. Try again shortly.');
  assert.equal(c.messageFor(429, '', 'list', 1).message, 'Too many requests. Try again shortly. Wait 1 second.');
});

test('answers that section 3 does not list still get words, never a status number', function () {
  const cases = [
    [0, '', 'connect'],
    [404, 'something the table does not have', 'list'],
    [403, 'something the table does not have', 'decide'],
    [500, 'something the table does not have', 'list'],
    [502, '', 'list'],
    [503, '', 'list'],
    [418, 'teapot', 'list'],
    [400, 'odd', 'list']
  ];
  cases.forEach(function (k) {
    const got = c.messageFor(k[0], k[1], k[2], null);
    assert.equal(got.listed, false, String(k));
    assert.ok(got.message.length > 20, String(k));
    assert.ok(!/[0-9]{3}/.test(got.message), 'no status number in: ' + got.message);
    assert.equal(got.signOut, false);
  });
  assert.equal(c.messageFor(401, 'something else', 'list', null).message, 'Your sign-in has expired. Sign in again.');
  assert.equal(c.messageFor(401, 'something else', 'list', null).signOut, true);
});

test('listed and unlisted 5xx answers keep the documented words and retry advice', function () {
  const gatewayFailed = 'Something went wrong on the gateway.';
  assert.equal(c.messageFor(500, 'internal error', 'list', null).message, gatewayFailed);
  assert.equal(c.messageFor(500, 'internal error', 'list', null).retry, 'once');
  assert.equal(c.messageFor(500, 'internal error', 'list', null).listed, true);
  assert.equal(
    c.messageFor(503, 'the audit journal could not record this decision, so it was not made', 'decide', null)
      .message,
    'The decision could not be recorded, so it was not made. Try again.');
  assert.equal(c.messageFor(503, 'approval is not configured', 'list', null).message,
    'Approvals are not set up on this gateway.');
  assert.equal(c.messageFor(503, 'approval is not configured', 'list', null).retry, 'none');
  // Unlisted 5xx: same words, no status number; 503 retries, other 5xx try once.
  const unlisted503 = c.messageFor(503, '', 'list', null);
  assert.equal(unlisted503.message, gatewayFailed);
  assert.equal(unlisted503.retry, 'again');
  assert.equal(unlisted503.listed, false);
  assert.ok(!/[0-9]{3}/.test(unlisted503.message));
  const unlisted502 = c.messageFor(502, '', 'list', null);
  assert.equal(unlisted502.message, gatewayFailed);
  assert.equal(unlisted502.retry, 'once');
  assert.equal(unlisted502.listed, false);
});

test('the gateway text is passed on as detail, made visible and cut, and never for a 401', function () {
  const hostile = '<img src=x onerror=alert(1)>\u202Egnp.exe';
  const got = c.messageFor(403, hostile, 'decide', null);
  assert.equal(got.detail, '<img src=x onerror=alert(1)>\\u202Egnp.exe');
  assert.equal(c.messageFor(401, 'authentication required', 'list', null).detail, '');
  assert.ok(c.messageFor(418, 'x'.repeat(5000), 'list', null).detail.length < 400);
});

/* ---------- text safety ---------- */

test('visible() shows control, zero-width and bidirectional characters', function () {
  assert.equal(c.visible('a\u0000b\u200Bc\u202Ed\uFEFFe\u2066f'), 'a\\u0000b\\u200Bc\\u202Ed\\uFEFFe\\u2066f');
  assert.equal(c.visible('line1\nline2\ttab'), 'line1\\u000Aline2\\u0009tab');
  assert.equal(c.visible('line1\nline2\ttab', true), 'line1\nline2\ttab');
  assert.equal(c.visible('<b>plain & simple</b>'), '<b>plain & simple</b>');
  assert.equal(c.visible(42), '42');
  assert.equal(c.visible(null), '');
  assert.equal(c.visible({a: 1}), '');
});

test('prettyJson() indents, keeps markup as text and escapes what cannot be seen', function () {
  assert.equal(c.prettyJson({jobId: 'job-1'}), '{\n  "jobId": "job-1"\n}');
  assert.equal(c.prettyJson('<script>x</script>'), '"<script>x</script>"');
  assert.equal(c.prettyJson({k: 'a\u202Eb'}), '{\n  "k": "a\\u202Eb"\n}');
  assert.ok(c.prettyJson('y'.repeat(50000)).length < 20100);
});

/* ---------- time ---------- */

test('formatCountdown()', function () {
  assert.deepEqual(c.formatCountdown(0), {text: 'Expired', expired: true, urgent: true});
  assert.deepEqual(c.formatCountdown(-5), {text: 'Expired', expired: true, urgent: true});
  assert.deepEqual(c.formatCountdown(999), {text: '0 s', expired: false, urgent: true});
  assert.deepEqual(c.formatCountdown(59000), {text: '59 s', expired: false, urgent: true});
  assert.deepEqual(c.formatCountdown(119999), {text: '1 min 59 s', expired: false, urgent: true});
  assert.deepEqual(c.formatCountdown(120000), {text: '2 min 00 s', expired: false, urgent: false});
  assert.deepEqual(c.formatCountdown(725000), {text: '12 min 05 s', expired: false, urgent: false});
  assert.deepEqual(c.formatCountdown(3600000), {text: '1 h 00 min', expired: false, urgent: false});
  assert.deepEqual(c.formatCountdown(86399000), {text: '23 h 59 min', expired: false, urgent: false});
  assert.deepEqual(c.formatCountdown(3 * 86400000 + 2 * 3600000), {text: '3 d 2 h', expired: false, urgent: false});
  assert.equal(c.formatCountdown(NaN).text, 'unknown');
});

test('parseTime() accepts the nine fraction digits the gateway sends', function () {
  assert.equal(c.parseTime('2026-12-12T03:08:55.142682400Z'), Date.parse('2026-12-12T03:08:55.142Z'));
  assert.equal(c.parseTime('2026-12-12T03:08:55Z'), Date.parse('2026-12-12T03:08:55Z'));
  assert.equal(c.parseTime('not a time'), null);
  assert.equal(c.parseTime(''), null);
  assert.equal(c.parseTime(12), null);
});

test('formatClock() and durationWords()', function () {
  assert.equal(c.formatClock('2026-12-12T03:08:55.142682400Z', 'UTC'), '12 Dec 2026, 03:08:55 UTC');
  assert.equal(c.formatClock('<b>soon</b>', 'UTC'), '<b>soon</b>');
  assert.equal(c.durationWords(600), '10 minutes');
  assert.equal(c.durationWords(3600), '1 hour');
  assert.equal(c.durationWords(5400), '1 hour 30 minutes');
  assert.equal(c.durationWords(61), '1 minute 1 second');
  assert.equal(c.durationWords(0), '0 seconds');
});

/* ---------- connect form ---------- */

test('parseAdminBase() accepts an https base and trims the trailing slash', function () {
  const got = c.parseAdminBase('  https://gateway.example.org/aegis/v1/  ');
  assert.deepEqual(got, {
    ok: true, base: 'https://gateway.example.org/aegis/v1', origin: 'https://gateway.example.org',
    loopback: false, plainHttp: false, warnPlainHttp: false
  });
});

test('parseAdminBase() warns for plain http unless the host is this computer', function () {
  assert.equal(c.parseAdminBase('http://gateway.example.org/aegis/v1').warnPlainHttp, true);
  assert.equal(c.parseAdminBase('http://10.0.0.5:8080/aegis/v1').warnPlainHttp, true);
  assert.equal(c.parseAdminBase('http://127.0.0.1:19201/aegis/v1').warnPlainHttp, false);
  assert.equal(c.parseAdminBase('http://127.8.9.10/aegis/v1').warnPlainHttp, false);
  assert.equal(c.parseAdminBase('http://localhost:8080/aegis/v1').warnPlainHttp, false);
  assert.equal(c.parseAdminBase('http://app.localhost/aegis/v1').warnPlainHttp, false);
  assert.equal(c.parseAdminBase('http://[::1]:8080/aegis/v1').warnPlainHttp, false);
  assert.equal(c.parseAdminBase('http://127.0.0.1.example.org/aegis/v1').warnPlainHttp, true);
  assert.equal(c.parseAdminBase('http://localhost.example.org/aegis/v1').warnPlainHttp, true);
  assert.equal(c.parseAdminBase('https://gateway.example.org/x').warnPlainHttp, false);
});

test('parseAdminBase() refuses what could carry or leak a credential', function () {
  ['', '   ', 'gateway.example.org/aegis/v1', 'ftp://gateway.example.org/', 'javascript:alert(1)',
    'https://user:secret@gateway.example.org/aegis/v1', 'https://user@gateway.example.org/aegis/v1',
    'https://gateway.example.org/aegis/v1?token=abc', 'https://gateway.example.org/aegis/v1#token=abc',
    'https://gateway.example.org/aegis/v1?'].forEach(function (input) {
    const got = c.parseAdminBase(input);
    assert.equal(got.ok, false, input);
    assert.ok(got.error.length > 10, input);
    assert.ok(got.error.indexOf('secret') < 0 && got.error.indexOf('abc') < 0, 'the message repeats no input');
  });
});

test('checkToken() trims, drops a pasted Bearer prefix and never repeats the token', function () {
  assert.deepEqual(c.checkToken('  abc.DEF-123_456  '), {ok: true, token: 'abc.DEF-123_456'});
  assert.deepEqual(c.checkToken('Bearer abcdefghijklmnop'), {ok: true, token: 'abcdefghijklmnop'});
  ['', '   ', 'ZQXJ words', 'ZQXJ\nbreak', 'ZQXJ\u00e9-token', 'Z'.repeat(9000)].forEach(function (input) {
    const got = c.checkToken(input);
    assert.equal(got.ok, false);
    assert.equal(got.token, undefined);
    if (input.trim() !== '') {
      assert.ok(got.error.indexOf(input.trim().slice(0, 4)) < 0, 'the message repeats no part of the token');
    }
  });
});

test('checkSource() takes one path segment', function () {
  assert.deepEqual(c.checkSource(' demo '), {ok: true, source: 'demo'});
  assert.deepEqual(c.checkSource(''), {ok: true, source: ''});
  ['a/b', 'a b', '..', '.', 'a?b', 'a#b', 'a\\b', 'x'.repeat(200)].forEach(function (input) {
    assert.equal(c.checkSource(input).ok, false, input);
  });
});

/* ---------- deep link ---------- */

test('parseFragment() reads a request id, a source and an intent, and nothing else', function () {
  const id = 'apr_8a56e7babab7d7de1a53193f645fd08b';
  assert.deepEqual(c.parseFragment('#request=' + id),
    {requestId: id, source: '', intent: '', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment('#' + id),
    {requestId: id, source: '', intent: '', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment('#source=demo&request=' + id),
    {requestId: id, source: 'demo', intent: '', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment('#request=' + id + '&intent=approve'),
    {requestId: id, source: '', intent: 'approve', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment('#request=' + id + '&intent=decline'),
    {requestId: id, source: '', intent: 'decline', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment(''),
    {requestId: '', source: '', intent: '', demo: null, ignored: false});
  assert.deepEqual(c.parseFragment('#demo'),
    {requestId: '', source: '', intent: '', demo: 'queue', ignored: false});
  assert.deepEqual(c.parseFragment('#demo=grants'),
    {requestId: '', source: '', intent: '', demo: 'grants', ignored: false});
});

test('parseFragment() ignores a token and anything malformed, and says so', function () {
  const id = 'apr_8a56e7babab7d7de1a53193f645fd08b';
  const got = c.parseFragment('#request=' + id + '&access_token=SECRETSECRET');
  assert.deepEqual(got, {requestId: id, source: '', intent: '', demo: null, ignored: true});
  assert.ok(JSON.stringify(got).indexOf('SECRET') < 0);
  assert.equal(c.parseFragment('#token=SECRETSECRET').ignored, true);
  assert.equal(c.parseFragment('#request=apr_XYZ').requestId, '');
  assert.equal(c.parseFragment('#request=../../etc').requestId, '');
  assert.equal(c.parseFragment('#request=' + id + 'ff').requestId, '');
  assert.equal(c.parseFragment('#source=a%2Fb').source, '');
  assert.equal(c.parseFragment('#source=%E0%A4%A').source, '');
  assert.equal(c.parseFragment('#demo=<script>').demo, null);
  assert.equal(c.parseFragment('#request=' + id + '&intent=approve&token=x').ignored, true);
  assert.equal(c.parseFragment('#request=' + id + '&intent=approve&token=x').intent, 'approve');
  assert.equal(c.parseFragment('#intent=approve').intent, 'approve');
  assert.equal(c.parseFragment('#intent=other').intent, '');
  assert.equal(c.parseFragment('#intent=other').ignored, true);
});

test('buildFragment() writes only ids and an intent hint', function () {
  const id = 'apr_8a56e7babab7d7de1a53193f645fd08b';
  assert.equal(c.buildFragment({requestId: id, source: 'demo'}), '#request=' + id + '&source=demo');
  assert.equal(c.buildFragment({requestId: id, intent: 'approve'}),
    '#request=' + id + '&intent=approve');
  assert.equal(c.buildFragment({requestId: 'bad', source: 'a/b'}), '');
  assert.equal(c.buildFragment({demo: 'queue'}), '#demo');
  assert.equal(c.buildFragment({demo: 'grants', requestId: id}), '#demo=grants&request=' + id);
  assert.equal(c.buildFragment(null), '');
});

test('paths refuse an id that is not an id', function () {
  const id = 'apr_8a56e7babab7d7de1a53193f645fd08b';
  const grant = 'grt_ae810a0b40625ab98a4f97d9f95a184d';
  assert.equal(c.paths.queue(''), '/approvals');
  assert.equal(c.paths.queue('demo'), '/approvals/source/demo');
  assert.equal(c.paths.queue('a b/c'), '/approvals/source/a%20b%2Fc');
  assert.equal(c.paths.request(id), '/approvals/' + id);
  assert.equal(c.paths.approve(id), '/approvals/' + id + '/approve');
  assert.equal(c.paths.deny(id), '/approvals/' + id + '/deny');
  assert.equal(c.paths.grant(id), '/approvals/' + id + '/grant');
  assert.equal(c.paths.grants(''), '/approvals/grants');
  assert.equal(c.paths.grants('demo'), '/approvals/grants/source/demo');
  assert.equal(c.paths.revoke(grant), '/approvals/grants/' + grant + '/revoke');
  assert.equal(c.paths.whoami(), '/whoami');
  assert.throws(function () { c.paths.approve('../grants/' + grant + '/revoke'); });
  assert.throws(function () { c.paths.request(grant); });
  assert.throws(function () { c.paths.revoke(id); });
  assert.throws(function () { c.paths.request(undefined); });
});

/* ---------- view models ---------- */

test('requestViewModel() of a delegated MUTATE request', function () {
  const vm = c.requestViewModel(liveRequest());
  assert.equal(vm.idValid, true);
  assert.equal(vm.tool, 'demo_stop_job');
  assert.equal(vm.toolClass, 'MUTATE');
  assert.equal(vm.destructive, false);
  assert.equal(vm.classKnown, true);
  assert.deepEqual(vm.resources, ['demo:job:job-1', 'demo:job-name:orders-enrichment']);
  assert.deepEqual(vm.resolved, ['demo:job-name:orders-enrichment']);
  assert.deepEqual(vm.grantable, {allowed: true, reason: '', maxTtlSeconds: 3600, maxUses: 5});
  assert.equal(vm.requester.delegated, true);
  assert.equal(vm.requesterWords, 'asked by alice through litellm');
  assert.equal(vm.arguments.present, true);
  assert.equal(vm.arguments.text, '{\n  "jobId": "job-1"\n}');
  assert.equal(vm.preview.present, false);
  assert.equal(vm.correlationId, 'probe-req-0001');
  assert.equal(vm.quorum, null);
  assert.equal(vm.expiresAtMs, Date.parse('2026-12-12T03:08:55.142Z'));
});

test('requestViewModel() of a DESTRUCTIVE request with a gateway preview and a quorum', function () {
  const vm = c.requestViewModel(destructiveRequest({approvers: ['fiona']}));
  assert.equal(vm.destructive, true);
  assert.equal(vm.requester.delegated, false);
  assert.equal(vm.requesterWords, 'asked by dana');
  assert.equal(vm.preview.present, true);
  assert.equal(vm.previewByGateway, true);
  assert.equal(vm.previewReportsError, false);
  assert.ok(vm.preview.text.indexOf('"structuredContent"') > 0);
  assert.deepEqual(vm.quorum, {needed: 2, approvers: ['fiona'], count: 1, remaining: 1});
  assert.equal(vm.correlationId, '');
  assert.equal(c.requestViewModel(destructiveRequest({evidence: {preview: {isError: true}}})).previewReportsError, true);
});

test('requestViewModel() never copies the approval token', function () {
  const vm = c.requestViewModel(liveRequest({status: 'APPROVED', token: 'aat1.SECRET-APPROVAL-TOKEN', tokenExpiresAt: '2026-12-12T02:50:00Z'}));
  assert.ok(JSON.stringify(vm).indexOf('SECRET-APPROVAL-TOKEN') < 0);
  assert.equal(vm.token, undefined);
  assert.equal(vm.tokenExpiresAt, '2026-12-12T02:50:00Z');
});

test('requestViewModel() shows the truncation marker of the gateway', function () {
  const vm = c.requestViewModel(liveRequest({evidence: {arguments: {truncated: true, bytes: 20000, head: '{"big":"<img src=x>'}}}));
  assert.deepEqual(vm.arguments, {present: true, truncated: true, bytes: 20000, text: '{"big":"<img src=x>'});
});

test('requestViewModel() survives a malformed answer and invents nothing', function () {
  [null, undefined, 'text', 7, [], {}, {id: 5, resources: 'x', actorChain: {}, evidence: 'no', approvalsNeeded: 'two', grant: 3}]
    .forEach(function (raw) {
      const vm = c.requestViewModel(raw);
      assert.equal(vm.idValid, false);
      assert.deepEqual(vm.resources, []);
      assert.deepEqual(vm.resolved, []);
      assert.equal(vm.grantable, null);
      assert.equal(vm.quorum, null);
      assert.equal(vm.grant, null);
      assert.equal(vm.arguments.present, false);
      assert.equal(vm.preview.present, false);
      assert.equal(vm.classKnown, false);
      assert.equal(vm.requesterWords, 'asked by an unnamed caller');
    });
});

test('requestViewModel() keeps hostile names as plain text and shows hidden characters', function () {
  const vm = c.requestViewModel(liveRequest({
    tool: '<img src=x onerror=alert(1)>',
    effectiveSubject: 'ali\u202Ece',
    actor: '<b>proxy</b>',
    actorChain: ['<b>proxy</b>', 'inner']
  }));
  assert.equal(vm.tool, '<img src=x onerror=alert(1)>');
  assert.equal(vm.requesterWords, 'asked by ali\\u202Ece through <b>proxy</b> (delegation chain: <b>proxy</b>, inner)');
});

test('the fingerprint changes when what the approver decides on changes, and not with votes', function () {
  const base = c.requestViewModel(destructiveRequest()).fingerprint;
  assert.equal(c.requestViewModel(destructiveRequest({approvers: ['fiona']})).fingerprint, base);
  assert.equal(c.requestViewModel(destructiveRequest({status: 'APPROVED'})).fingerprint, base);
  assert.notEqual(c.requestViewModel(destructiveRequest({evidence: {arguments: {jobId: 'job-3'}}})).fingerprint, base);
  assert.notEqual(c.requestViewModel(destructiveRequest({resources: ['demo:job:job-9']})).fingerprint, base);
  assert.notEqual(c.requestViewModel(destructiveRequest({binding: 'sha256:other'})).fingerprint, base);
  assert.notEqual(c.requestViewModel(destructiveRequest({effectiveSubject: 'erin'})).fingerprint, base);
  assert.notEqual(c.requestViewModel(destructiveRequest({resolvedResources: undefined})).fingerprint, base,
    'which name was looked up is part of what the approver reads');
  assert.equal(c.requestViewModel(destructiveRequest({grantable: undefined})).fingerprint, base,
    'the grant limits are not part of the request');
  assert.equal(c.requestViewModel(destructiveRequest({serverTime: '2026-12-12T02:40:00Z'})).fingerprint, base);
});

test('requestViewModel() labels only names that are in resources as looked up', function () {
  const vm = c.requestViewModel(liveRequest({
    resources: ['demo:job:job-1', 'demo:job-name:a'],
    resolvedResources: ['demo:job-name:a', 'demo:job-name:a', 'demo:job-name:not-in-resources', 7, null]
  }));
  assert.deepEqual(vm.resolved, ['demo:job-name:a']);
  assert.deepEqual(vm.resources, ['demo:job:job-1', 'demo:job-name:a'], 'the label adds no resource');
  assert.deepEqual(c.requestViewModel(liveRequest({resolvedResources: 'demo:job:job-1'})).resolved, []);
  assert.deepEqual(c.requestViewModel(liveRequest({resolvedResources: undefined})).resolved, []);
});

test('requestViewModel() reads grantable defensively: no readable field, no grant form', function () {
  const g = function (value, more) {
    return c.requestViewModel(liveRequest(Object.assign({grantable: value}, more || {}))).grantable;
  };
  assert.deepEqual(g({allowed: true, maxTtlSeconds: 600, maxUses: 3}), {allowed: true, reason: '', maxTtlSeconds: 600, maxUses: 3});
  assert.deepEqual(g({allowed: false, reason: 'a request that needs a quorum cannot be answered with a grant'}),
    {allowed: false, reason: 'a request that needs a quorum cannot be answered with a grant', maxTtlSeconds: 0, maxUses: 0});
  assert.deepEqual(g({allowed: false}), {allowed: false, reason: '', maxTtlSeconds: 0, maxUses: 0});
  [undefined, null, true, 'yes', [], {}, {allowed: 'true', maxTtlSeconds: 600, maxUses: 3}, {allowed: true},
    {allowed: true, maxTtlSeconds: 0, maxUses: 3}, {allowed: true, maxTtlSeconds: 600, maxUses: 0},
    {allowed: true, maxTtlSeconds: '600', maxUses: '3'}, {allowed: true, maxTtlSeconds: -5, maxUses: 3}].forEach(function (value) {
    assert.equal(g(value), null, JSON.stringify(value));
  });
  assert.deepEqual(g({allowed: true, maxTtlSeconds: 999999, maxUses: 5000}),
    {allowed: true, reason: '', maxTtlSeconds: c.GRANT_HARD_MAX_SECONDS, maxUses: c.GRANT_HARD_MAX_USES},
    'never above the hard limits of the configuration reference');
  assert.equal(g({allowed: true, maxTtlSeconds: 600, maxUses: 3}, {status: 'APPROVED'}), null, 'only while the request is pending');
});

test('grantRefusalWords() gives the message of section 3 for each reason the gateway sends, and its own text', function () {
  const words = function (reason) { return c.grantRefusalWords({allowed: false, reason: reason}); };
  assert.deepEqual(words('approval grants are not enabled on this gateway'), {
    message: 'Grants are not set up on this gateway. Approve or decline the request instead.',
    detail: 'approval grants are not enabled on this gateway'});
  assert.equal(words('this request cannot be answered with a grant').message,
    'This request cannot be answered with a grant. Approve or decline the request instead.');
  assert.equal(words('grants are not allowed for DESTRUCTIVE calls').message,
    'This kind of action cannot be answered with a grant. Approve or decline the request instead.');
  assert.equal(words('a request that needs a quorum cannot be answered with a grant').message,
    'This request needs several approvers, so it cannot be answered with a grant.');
  assert.equal(words('a grant needs a call that names a resource; this one does not').message,
    'This call names no resource, so it cannot be answered with a grant.');
  assert.deepEqual(words('<img src=x onerror=alert(1)>\u202E'), {
    message: 'This request cannot be answered with a grant. Approve or decline the request instead.',
    detail: '<img src=x onerror=alert(1)>\\u202E'});
  assert.deepEqual(words(''), {message: 'This request cannot be answered with a grant. Approve or decline the request instead.', detail: ''});
  assert.ok(words('x'.repeat(5000)).detail.length < 400);
});

/* ---- who is signed in ---- */

test('whoViewModel() reads the WhoAmI answer of the API', function () {
  const fiona = c.whoViewModel({actor: 'fiona', effectiveSubject: 'fiona', delegated: false, approvesAllSources: false, approvesSources: ['flink']});
  assert.deepEqual(fiona, {actor: 'fiona', subject: 'fiona', delegated: false, approvesAll: false, sources: ['flink'], limited: true,
    canDecide: true, keys: ['fiona'], words: 'fiona'});
  const wide = c.whoViewModel({actor: 'gary', effectiveSubject: 'gary', delegated: false, approvesAllSources: true, approvesSources: []});
  assert.equal(wide.limited, false, 'a gateway-wide approver keeps the free filter');
  assert.equal(wide.canDecide, true);
  const acting = c.whoViewModel({actor: 'litellm', effectiveSubject: 'alice', delegated: true, approvesAllSources: false, approvesSources: ['demo']});
  assert.equal(acting.words, 'alice through litellm');
  assert.equal(acting.delegated, true);
  assert.equal(acting.canDecide, false, 'a delegated identity can look and cannot decide');
  assert.equal(acting.limited, true);
  assert.deepEqual(acting.keys, ['litellm', 'alice']);
  const nobody = c.whoViewModel({actor: 'litellm', effectiveSubject: 'litellm', delegated: false, approvesAllSources: false, approvesSources: []});
  assert.equal(nobody.canDecide, false);
  assert.equal(nobody.limited, false);
  assert.equal(c.whoViewModel({actor: 'a', effectiveSubject: 'a', delegated: true, approvesAllSources: true, approvesSources: []}).words, 'a',
    'a token with an act claim for the same name');
});

test('whoViewModel() gives null for anything that is not a WhoAmI answer, so the console works as before', function () {
  [null, undefined, 'fiona', 7, [], {}, {error: 'not found'}, {actor: 'fiona'}, {actor: '', delegated: false},
    {actor: 'fiona', delegated: 'false'}, {actor: 5, delegated: false}].forEach(function (raw) {
    assert.equal(c.whoViewModel(raw), null, JSON.stringify(raw));
  });
  const sparse = c.whoViewModel({actor: 'fiona', delegated: false});
  assert.equal(sparse.subject, 'fiona');
  assert.deepEqual(sparse.sources, []);
  assert.equal(sparse.approvesAll, false, 'a missing flag is not read as true');
});

test('whoViewModel() keeps hostile names as text and offers only source ids that are one path segment', function () {
  const who = c.whoViewModel({
    actor: '<img src=x onerror=alert(1)>', effectiveSubject: 'fi\u202Eona', delegated: true, approvesAllSources: false,
    approvesSources: ['zeta', 'demo"><svg', 'a/b', '..', '.', 'has space', 'alpha', 'alpha', 7, null, '']
  });
  assert.equal(who.words, 'fi\\u202Eona through <img src=x onerror=alert(1)>');
  assert.deepEqual(who.sources, ['alpha', 'demo"><svg', 'zeta'], 'sorted, once each, nothing that could leave its path segment');
  assert.ok(c.whoViewModel({actor: 'x'.repeat(900), delegated: false}).words.length < 210);
});

test('identityKey() folds names the way the gateway compares them', function () {
  assert.equal(c.identityKey('Fiona'), 'fiona');
  assert.equal(c.identityKey('  FIONA\t'), 'fiona');
  assert.equal(c.identityKey('\uFF26iona'), 'fiona', 'a full-width letter (NFKC)');
  assert.equal(c.identityKey('Stra\u00DFe'), c.identityKey('STRASSE'), 'upper case then lower case');
  assert.equal(c.identityKey('\u03A3\u03AF\u03C3\u03C5\u03C6\u03BF\u03C2'), c.identityKey('\u03C3\u03AF\u03C3\u03C5\u03C6\u03BF\u03C3'), 'a final sigma');
  assert.notEqual(c.identityKey('fiona'), c.identityKey('fi ona'));
  assert.notEqual(c.identityKey('fiona'), c.identityKey('f\u0456ona'), 'a look-alike from another script stays another name');
  assert.equal(c.identityKey(null), '');
  assert.equal(c.identityKey({}), '');
});

test('isOwnRequest() and hasApproved() tell what the gateway would refuse', function () {
  const who = function (actor, subject, delegated) {
    return c.whoViewModel({actor: actor, effectiveSubject: subject || actor, delegated: Boolean(delegated), approvesAllSources: true, approvesSources: []});
  };
  const viaClient = c.requestViewModel(liveRequest());
  assert.equal(c.isOwnRequest(who('alice'), viaClient), true, 'the user the client acted for');
  assert.equal(c.isOwnRequest(who('LiteLLM'), viaClient), true, 'the client, whatever the case');
  assert.equal(c.isOwnRequest(who('fiona'), viaClient), false);
  assert.equal(c.isOwnRequest(who('portal', 'alice', true), viaClient), true, 'either name of a delegated caller');
  assert.equal(c.isOwnRequest(null, viaClient), false, 'without whoami nothing is left out');
  const chained = c.requestViewModel(liveRequest({actor: 'outer', effectiveSubject: 'alice', actorChain: ['outer', 'Inner']}));
  assert.equal(c.isOwnRequest(who('inner'), chained), true, 'a party of the delegation chain');
  assert.equal(c.isOwnRequest(who('fiona'), c.requestViewModel({})), false);

  const quorum = c.requestViewModel(destructiveRequest({approvers: ['Fiona', 'gary']}));
  assert.equal(c.hasApproved(who('fiona'), quorum), true);
  assert.equal(c.hasApproved(who('heidi'), quorum), false);
  assert.equal(c.hasApproved(null, quorum), false);
  assert.equal(c.hasApproved(who('fiona'), viaClient), false, 'no quorum, nothing to have approved');
});

test('queueViewModel() keeps the oldest first, counts, and leaves out what it cannot read', function () {
  const newer = liveRequest({id: 'apr_00000000000000000000000000000002', createdAt: '2026-12-12T02:39:10Z', source: 'beta'});
  const older = liveRequest({id: 'apr_00000000000000000000000000000001', createdAt: '2026-12-12T02:38:10Z'});
  const sameTime = liveRequest({id: 'apr_00000000000000000000000000000000', createdAt: '2026-12-12T02:39:10Z'});
  const q = c.queueViewModel({pending: [newer, {id: 'nonsense'}, older, sameTime], truncated: true});
  assert.deepEqual(q.items.map(function (vm) { return vm.id.slice(-1); }), ['1', '0', '2']);
  assert.equal(q.count, 3);
  assert.equal(q.skipped, 1);
  assert.equal(q.truncated, true);
  assert.deepEqual(q.sources, ['beta', 'demo']);
  assert.deepEqual(c.queueViewModel({pending: []}), {items: [], count: 0, skipped: 0, truncated: false, sources: []});
  assert.equal(c.queueViewModel(null).count, 0);
  assert.equal(c.queueViewModel({pending: 'x'}).count, 0);
});

test('queueSummary() is honest about an empty queue', function () {
  assert.equal(c.queueSummary(c.queueViewModel({pending: []}), ''), 'No requests are waiting for you.');
  assert.equal(c.queueSummary(c.queueViewModel({pending: []}), 'demo'), 'No requests are waiting for you for source demo.');
  assert.equal(c.queueSummary(c.queueViewModel({pending: [liveRequest()]}), ''), '1 request is waiting for you.');
  assert.equal(c.queueSummary({count: 3}, 'demo'), '3 requests are waiting for you for source demo.');
});

test('grantViewModel() and grantsViewModel()', function () {
  const raw = {
    id: 'grt_ae810a0b40625ab98a4f97d9f95a184d', actor: 'litellm', effectiveSubject: 'alice', tool: 'demo_stop_job',
    toolClass: 'MUTATE', source: 'demo', resources: ['demo:job:job-2'], approver: 'fiona',
    approvalRequestId: 'apr_a0de982d376d5f56a9d2aa9fc6456c8b', createdAt: '2026-12-12T02:38:55.282407Z',
    expiresAt: '2026-12-12T02:48:55.282407Z', maxUses: 2, uses: 1
  };
  const vm = c.grantViewModel(raw);
  assert.equal(vm.idValid, true);
  assert.equal(vm.forWords, 'alice through litellm');
  assert.equal(vm.usesWords, '1 of 2 used');
  assert.equal(vm.approver, 'fiona');
  assert.equal(c.grantViewModel(Object.assign({}, raw, {status: 'REVOKED', revokedBy: 'gary'})).revokedBy, 'gary');
  const list = c.grantsViewModel({grants: [raw, {id: 'apr_a0de982d376d5f56a9d2aa9fc6456c8b'}, null]});
  assert.equal(list.count, 1);
  assert.equal(list.skipped, 2);
  assert.equal(c.grantsViewModel(undefined).count, 0);
});

/* ---------- confirmation and outcome ---------- */

test('a confirmation restates the tool, the class, every resource and the requester', function () {
  const vm = c.requestViewModel(liveRequest());
  const approve = c.confirmationText('approve', vm, null);
  assert.equal(approve.title, 'Approve this request?');
  assert.equal(approve.sentence,
    'You are about to approve demo_stop_job (MUTATE) on demo:job:job-1 and demo:job-name:orders-enrichment (looked up by the gateway), '
    + 'asked by alice through litellm.');
  assert.equal(approve.confirmLabel, 'Approve demo_stop_job');
  assert.equal(approve.danger, false);
  const decline = c.confirmationText('deny', vm, null);
  assert.equal(decline.sentence,
    'You are about to decline demo_stop_job (MUTATE) on demo:job:job-1 and demo:job-name:orders-enrichment (looked up by the gateway), '
    + 'asked by alice through litellm.');
  assert.equal(decline.confirmLabel, 'Decline demo_stop_job');
  const grant = c.confirmationText('grant', vm, {ttlSeconds: 600, maxUses: 3});
  assert.equal(grant.sentence,
    'You are about to grant demo_stop_job (MUTATE) on demo:job:job-1 and demo:job-name:orders-enrichment (looked up by the gateway), '
    + 'asked by alice through litellm: up to 3 uses during the next 10 minutes.');
  const typed = c.confirmationText('approve', c.requestViewModel(liveRequest({resolvedResources: undefined})), null);
  assert.equal(typed.sentence,
    'You are about to approve demo_stop_job (MUTATE) on demo:job:job-1 and demo:job-name:orders-enrichment, asked by alice through litellm.',
    'a name the caller typed carries no label');
  assert.ok(c.confirmationText('grant', vm, {ttlSeconds: 3600, maxUses: 1}).sentence.endsWith(': up to 1 use during the next 1 hour.'));
});

test('a confirmation for a DESTRUCTIVE request says so first, and states the quorum', function () {
  const words = c.confirmationText('approve', c.requestViewModel(destructiveRequest({approvers: ['gary']})), null);
  assert.equal(words.danger, true);
  assert.equal(words.lines[0], 'This is a DESTRUCTIVE action.');
  assert.equal(words.lines[1], 'It needs 2 approvals from different people and has 1 so far.');
  assert.equal(words.sentence, 'You are about to approve demo_delete_job (DESTRUCTIVE) on demo:job:job-3 and demo:job-name:nightly-report '
    + '(looked up by the gateway), asked by dana.');
  const none = c.confirmationText('approve', c.requestViewModel(liveRequest({resources: [], toolClass: ''})), null);
  assert.equal(none.sentence, 'You are about to approve demo_stop_job (class not stated) which names no resource, asked by alice through litellm.');
});

test('revokeConfirmationText() names the caller, the tool and the resources', function () {
  const vm = c.grantViewModel({id: 'grt_ae810a0b40625ab98a4f97d9f95a184d', actor: 'dana', effectiveSubject: 'dana',
    tool: 'demo_stop_job', toolClass: 'MUTATE', resources: ['demo:job:job-2']});
  assert.equal(c.revokeConfirmationText(vm).sentence,
    'You are about to revoke the grant that lets dana repeat demo_stop_job (MUTATE) on demo:job:job-2.');
});

test('outcomeMessage() reports what the API answered', function () {
  assert.deepEqual(c.outcomeMessage(destructiveRequest({approvers: ['fiona']}), 'UTC'),
    {tone: 'pending', text: 'Your approval is recorded. Still pending: 1 of 2 approvals (fiona).'});
  assert.deepEqual(
    c.outcomeMessage(destructiveRequest({status: 'APPROVED', approvers: ['fiona', 'gary'], decidedBy: 'fiona,gary',
      decidedAt: '2026-12-12T02:41:00Z', tokenExpiresAt: '2026-12-12T02:51:00Z'}), 'UTC'),
    {tone: 'ok', text: 'Approved by fiona, gary (2 of 2 approvals). Nothing has run yet. The requester can repeat the same call once, '
      + 'until 12 Dec 2026, 02:51:00 UTC.'});
  assert.deepEqual(c.outcomeMessage(liveRequest({status: 'APPROVED', decidedBy: 'fiona'}), 'UTC'),
    {tone: 'ok', text: 'Approved by fiona. Nothing has run yet. The requester can repeat the same call once.'});
  assert.deepEqual(c.outcomeMessage(liveRequest({status: 'DENIED', decidedBy: 'fiona'}), 'UTC'),
    {tone: 'declined', text: 'Declined by fiona. The requester has to ask again to try once more.'});
  assert.deepEqual(
    c.outcomeMessage(liveRequest({status: 'GRANTED', decidedBy: 'fiona',
      grant: {id: 'grt_ae810a0b40625ab98a4f97d9f95a184d', expiresAt: '2026-12-12T02:50:00Z', maxUses: 3}}), 'UTC'),
    {tone: 'ok', text: 'Granted by fiona. alice can repeat demo_stop_job (MUTATE) on demo:job:job-1 and '
      + 'demo:job-name:orders-enrichment up to 3 times until 12 Dec 2026, 02:50:00 UTC.'});
  assert.equal(c.outcomeMessage({status: 'ODD<b>'}, 'UTC').text, 'The gateway answered with the status ODD<b>.');
  assert.equal(c.outcomeMessage(null, 'UTC').text, 'The gateway answered with the status unknown.');
});

/* ---------- grant input ---------- */

test('validateGrantInput() keeps a grant inside the hard limits', function () {
  assert.deepEqual(c.validateGrantInput('10', 'minutes', '3'), {ok: true, ttlSeconds: 600, maxUses: 3, errors: {}});
  assert.deepEqual(c.validateGrantInput('24', 'hours', '100'), {ok: true, ttlSeconds: 86400, maxUses: 100, errors: {}});
  assert.equal(c.validateGrantInput('25', 'hours', '3').errors.ttl, 'A grant lasts at most 24 hours.');
  assert.equal(c.validateGrantInput('86401', 'seconds', '3').ok, false);
  ['0', '-1', '1.5', 'ten', '', '1e3', ' '].forEach(function (bad) {
    assert.equal(c.validateGrantInput(bad, 'minutes', '3').ok, false, 'amount ' + bad);
    assert.equal(c.validateGrantInput('10', 'minutes', bad).ok, false, 'uses ' + bad);
  });
  assert.equal(c.validateGrantInput('10', 'minutes', '101').ok, false);
  assert.equal(c.validateGrantInput('10', 'weeks', '3').ok, false);
  const both = c.validateGrantInput('0', 'minutes', '0');
  assert.ok(both.errors.ttl && both.errors.uses);
  assert.equal(both.ttlSeconds, 0);
});

test('validateGrantInput() keeps a grant inside the limits the request carries', function () {
  const limits = c.grantLimits(c.requestViewModel(liveRequest()).grantable);
  assert.deepEqual(limits, {maxTtlSeconds: 3600, maxUses: 5});
  assert.deepEqual(c.validateGrantInput('60', 'minutes', '5', limits), {ok: true, ttlSeconds: 3600, maxUses: 5, errors: {}});
  assert.deepEqual(c.validateGrantInput('1', 'hours', '1', limits), {ok: true, ttlSeconds: 3600, maxUses: 1, errors: {}});
  assert.equal(c.validateGrantInput('61', 'minutes', '3', limits).errors.ttl, 'This gateway lets a grant last at most 1 hour.');
  assert.equal(c.validateGrantInput('2', 'hours', '3', limits).ok, false);
  assert.equal(c.validateGrantInput('3601', 'seconds', '3', limits).ok, false);
  assert.equal(c.validateGrantInput('10', 'minutes', '6', limits).errors.uses, 'Enter the number of uses as a whole number from 1 to 5.');
  assert.equal(c.validateGrantInput('10', 'minutes', '2', {maxTtlSeconds: 600, maxUses: 1}).errors.uses,
    'This gateway allows 1 use for a grant. Enter 1.');
  assert.deepEqual(c.grantLimits(null), {maxTtlSeconds: c.GRANT_HARD_MAX_SECONDS, maxUses: c.GRANT_HARD_MAX_USES});
  assert.deepEqual(c.grantLimits({allowed: false, reason: 'x', maxTtlSeconds: 0, maxUses: 0}),
    {maxTtlSeconds: c.GRANT_HARD_MAX_SECONDS, maxUses: c.GRANT_HARD_MAX_USES});
  assert.equal(c.grantLimitFromError, undefined, 'the limit is no longer read out of the text of a 400');
});

test('grantFormDefaults() starts a form inside the limits', function () {
  const hour = c.grantFormDefaults({maxTtlSeconds: 3600, maxUses: 5});
  assert.deepEqual([hour.units, hour.unit, hour.amount, hour.uses], [['minutes', 'hours', 'seconds'], 'minutes', 10, 3]);
  assert.deepEqual([hour.maxAmount('minutes'), hour.maxAmount('hours'), hour.maxAmount('seconds')], [60, 1, 3600]);
  assert.equal(hour.words, 'at most 1 hour and 5 uses');
  const short = c.grantFormDefaults({maxTtlSeconds: 300, maxUses: 2});
  assert.deepEqual([short.units, short.unit, short.amount, short.uses], [['minutes', 'seconds'], 'minutes', 5, 2]);
  const tiny = c.grantFormDefaults({maxTtlSeconds: 45, maxUses: 1});
  assert.deepEqual([tiny.units, tiny.unit, tiny.amount, tiny.uses], [['seconds'], 'seconds', 45, 1]);
  assert.equal(tiny.words, 'at most 45 seconds and 1 use');
  [hour, short, tiny].forEach(function (start, i) {
    const limits = [{maxTtlSeconds: 3600, maxUses: 5}, {maxTtlSeconds: 300, maxUses: 2}, {maxTtlSeconds: 45, maxUses: 1}][i];
    assert.equal(c.validateGrantInput(String(start.amount), start.unit, String(start.uses), limits).ok, true, 'the form starts valid');
    start.units.forEach(function (unit) {
      assert.equal(c.validateGrantInput(String(start.maxAmount(unit)), unit, '1', limits).ok, true, 'the largest amount is accepted');
      assert.equal(c.validateGrantInput(String(start.maxAmount(unit) + 1), unit, '1', limits).ok, false, 'one more is refused');
    });
  });
});

/* ---------- the client ---------- */

function recordingFetch(answer) {
  const calls = [];
  const fn = function (url, init) {
    calls.push({url: url, init: init});
    return typeof answer === 'function' ? answer(url, init) : Promise.resolve(answer);
  };
  fn.calls = calls;
  return fn;
}

function response(status, body, headers) {
  return {
    status: status,
    headers: {get: function (name) { return (headers || {})[name.toLowerCase()] || null; }},
    json: function () { return body === undefined ? Promise.reject(new Error('no json')) : Promise.resolve(body); }
  };
}

test('the client sends the token in the Authorization header only, and asks for no cookies and no redirects', async function () {
  const fetchFn = recordingFetch(response(200, {pending: []}));
  const client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: fetchFn, getToken: function () { return 'TOKEN-abc'; }});
  const res = await client.call('GET', '/approvals');
  assert.equal(res.ok, true);
  assert.deepEqual(res.body, {pending: []});
  const call = fetchFn.calls[0];
  assert.equal(call.url, 'https://gw.example.org/aegis/v1/approvals');
  assert.ok(call.url.indexOf('TOKEN') < 0);
  assert.equal(call.init.headers.Authorization, 'Bearer TOKEN-abc');
  assert.equal(call.init.headers['Content-Type'], undefined, 'a call without a body needs no Content-Type');
  assert.equal(call.init.body, undefined);
  assert.equal(call.init.credentials, 'omit');
  assert.equal(call.init.redirect, 'error');
  assert.equal(call.init.cache, 'no-store');
  assert.equal(call.init.referrerPolicy, 'no-referrer');
  assert.equal(call.init.mode, 'cors');
  assert.ok(JSON.stringify(res).indexOf('TOKEN') < 0);
});

test('the client sends a JSON body for a grant', async function () {
  const fetchFn = recordingFetch(response(200, {status: 'GRANTED'}));
  const client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: fetchFn, getToken: function () { return 't'; }});
  await client.call('POST', '/approvals/x/grant', {ttlSeconds: 600, maxUses: 3});
  assert.equal(fetchFn.calls[0].init.method, 'POST');
  assert.equal(fetchFn.calls[0].init.headers['Content-Type'], 'application/json');
  assert.equal(fetchFn.calls[0].init.body, '{"ttlSeconds":600,"maxUses":3}');
});

test('the client reports an error answer with its text, Retry-After and the gateway time', async function () {
  const fetchFn = recordingFetch(response(429, {error: 'slow down'}, {'retry-after': '30', date: 'Sat, 12 Dec 2026 02:38:54 GMT'}));
  const client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: fetchFn, getToken: function () { return 't'; }});
  const res = await client.call('GET', '/approvals');
  assert.deepEqual(res, {ok: false, status: 429, error: 'slow down', body: {error: 'slow down'}, retryAfter: 30,
    serverTimeMs: Date.parse('2026-12-12T02:38:54Z'), clockSource: 'date'});
});

test('the client takes the gateway clock from serverTime, then from the Date header, then from nothing', async function () {
  const call = async function (body, headers) {
    const client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: recordingFetch(response(200, body, headers)),
      getToken: function () { return 't'; }});
    const res = await client.call('GET', '/approvals');
    return [res.serverTimeMs, res.clockSource];
  };
  const date = {date: 'Sat, 12 Dec 2026 02:38:54 GMT'};
  assert.deepEqual(await call({pending: [], serverTime: '2026-12-12T02:40:07.682165100Z'}, date),
    [Date.parse('2026-12-12T02:40:07.682Z'), 'serverTime'], 'serverTime wins over the header');
  assert.deepEqual(await call({grants: [], serverTime: '2026-12-12T02:40:07Z'}, null), [Date.parse('2026-12-12T02:40:07Z'), 'serverTime']);
  assert.deepEqual(await call({pending: []}, date), [Date.parse('2026-12-12T02:38:54Z'), 'date'], 'an older gateway that exposes Date');
  assert.deepEqual(await call({pending: [], serverTime: 'soon'}, date), [Date.parse('2026-12-12T02:38:54Z'), 'date']);
  assert.deepEqual(await call({pending: [], serverTime: 1765507207}, null), [null, null], 'a number is not the documented format');
  assert.deepEqual(await call({pending: []}, null), [null, null], 'the local clock is all there is');
});

test('the client never throws: no network, no JSON, no token', async function () {
  const secret = 'TOKEN-in-an-exception';
  const failing = recordingFetch(function () { return Promise.reject(new TypeError('failed with ' + secret)); });
  let client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: failing, getToken: function () { return secret; }});
  let res = await client.call('GET', '/approvals');
  assert.deepEqual(res, {ok: false, status: 0, error: '', body: null, retryAfter: null, serverTimeMs: null, clockSource: null});
  assert.ok(JSON.stringify(res).indexOf('TOKEN') < 0, 'the exception text is not passed on');

  client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: recordingFetch(response(502, undefined)), getToken: function () { return 't'; }});
  res = await client.call('GET', '/approvals');
  assert.equal(res.ok, false);
  assert.equal(res.status, 502);
  assert.equal(res.error, '');

  client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: recordingFetch(response(200, ['not', 'an', 'object'])), getToken: function () { return 't'; }});
  assert.equal((await client.call('GET', '/approvals')).ok, false);

  const unused = recordingFetch(response(200, {}));
  client = c.createClient({base: 'https://gw.example.org/aegis/v1', fetch: unused, getToken: function () { return ''; }});
  res = await client.call('GET', '/approvals');
  assert.equal(res.status, 401);
  assert.equal(unused.calls.length, 0, 'nothing is sent without a token');
});

/* ---------- the demo stand-in, through the client ---------- */

function demoClient(data) {
  return c.createClient({
    base: demo.base,
    fetch: demo.createTransport(data, {now: function () { return NOW; }}),
    getToken: function () { return 'demo'; }
  });
}

test('the demo data reads as a queue: oldest first, four requests, one DESTRUCTIVE with a preview', async function () {
  const client = demoClient(demo.sampleData(NOW));
  const res = await client.call('GET', c.paths.queue(''));
  const q = c.queueViewModel(res.body);
  assert.equal(q.count, 4);
  assert.equal(q.skipped, 0);
  const times = q.items.map(function (vm) { return vm.createdAtMs; });
  assert.deepEqual(times, times.slice().sort(function (a, b) { return a - b; }));
  const destructive = q.items.filter(function (vm) { return vm.destructive; });
  assert.equal(destructive.length, 1);
  assert.equal(destructive[0].preview.present, true);
  assert.equal(destructive[0].quorum.needed, 2);
  assert.equal(c.parseTime(res.body.serverTime), NOW, 'the list carries the clock of the stand-in');
  assert.ok(q.items.every(function (vm) { return vm.resolved.length === 1 && vm.resolved[0].indexOf('demo:job-name:') === 0; }));
  assert.deepEqual(q.items.map(function (vm) { return vm.grantable.allowed; }), [true, true, false, true]);
  assert.equal(destructive[0].grantable.reason, 'grants are not allowed for DESTRUCTIVE calls');
  assert.deepEqual(q.items[0].grantable, {allowed: true, reason: '', maxTtlSeconds: 3600, maxUses: 5});
  const other = await client.call('GET', c.paths.queue('other'));
  assert.equal(other.status, 403);
  assert.equal(other.error, 'caller is not an approver for this source');
  assert.equal((await client.call('GET', c.paths.queue('demo'))).body.pending.length, 4);
});

test('the demo stand-in answers whoami and tells a reader only what the API tells', async function () {
  let data = demo.sampleData(NOW);
  let client = demoClient(data);
  let res = await client.call('GET', c.paths.whoami());
  assert.deepEqual(res.body, {actor: 'fiona', effectiveSubject: 'fiona', delegated: false, approvesAllSources: false, approvesSources: ['demo']});
  assert.equal(res.serverTimeMs, null, 'whoami carries no serverTime');
  assert.equal((await client.call('POST', c.paths.whoami())).error, 'not found');
  const one = await client.call('GET', c.paths.request(data.requests[1].id));
  assert.equal(c.parseTime(one.body.serverTime), NOW);
  assert.equal(c.requestViewModel(one.body).fingerprint, c.requestViewModel(data.requests[1]).fingerprint,
    'serverTime and grantable beside the request do not make it look changed');
  res = await client.call('POST', c.paths.approve(data.requests[2].id));
  assert.equal(res.body.grantable, undefined, 'a decision answer carries no grantable');
  assert.equal(res.body.serverTime, undefined, 'and no serverTime');
  assert.deepEqual(res.body.resolvedResources, ['demo:job-name:nightly-report']);

  data = demo.sampleData(NOW);
  data.approver = 'dana';
  client = demoClient(data);
  const mine = c.queueViewModel((await client.call('GET', '/approvals')).body).items;
  assert.deepEqual(mine.map(function (vm) { return vm.grantable === null; }), [false, false, true, true],
    'the requester is not told whether her own requests can be granted');

  data = demo.sampleData(NOW, 'delegated');
  client = demoClient(data);
  res = await client.call('GET', c.paths.whoami());
  assert.deepEqual(res.body, {actor: 'portal', effectiveSubject: 'fiona', delegated: true, approvesAllSources: false, approvesSources: ['demo']});
  const seen = c.queueViewModel((await client.call('GET', '/approvals')).body).items;
  assert.equal(seen.length, 4, 'a delegated identity can look');
  assert.ok(seen.every(function (vm) { return vm.grantable === null; }), 'and is told nothing about grants');
  res = await client.call('POST', c.paths.approve(seen[0].id));
  assert.deepEqual([res.status, res.error], [403, 'approvals must be made by a non-delegated identity']);
  res = await client.call('POST', c.paths.grant(seen[0].id), {ttlSeconds: 600, maxUses: 2});
  assert.deepEqual([res.status, res.error], [403, 'approvals must be made by a non-delegated identity']);
  res = await client.call('POST', c.paths.revoke(data.grants[0].id));
  assert.deepEqual([res.status, res.error], [403, 'a grant must be revoked by a non-delegated identity']);

  data = demo.sampleData(NOW);
  data.approvesSources = [];
  client = demoClient(data);
  assert.equal((await client.call('GET', c.paths.whoami())).body.approvesSources.length, 0);
  assert.equal((await client.call('GET', '/approvals')).error, 'caller is not in an approver group');
  assert.equal((await client.call('GET', '/approvals/grants')).error, 'caller is not in an approver group');
});

test('the demo stand-in can answer like a gateway from before the additions', async function () {
  const data = demo.sampleData(NOW);
  data.legacy = true;
  const client = demoClient(data);
  let res = await client.call('GET', c.paths.whoami());
  assert.deepEqual([res.status, res.error], [404, 'not found']);
  res = await client.call('GET', '/approvals');
  assert.equal(res.body.serverTime, undefined);
  assert.equal(res.serverTimeMs, null);
  const q = c.queueViewModel(res.body);
  assert.ok(q.items.every(function (vm) { return vm.grantable === null && vm.resolved.length === 0; }));
  assert.equal((await client.call('GET', c.paths.request(q.items[0].id))).body.serverTime, undefined);
  assert.equal((await client.call('GET', '/approvals/grants')).body.serverTime, undefined);
  assert.equal((await client.call('POST', c.paths.approve(q.items[2].id))).body.resolvedResources, undefined);
});

test('the demo stand-in answers decisions like the API: quorum, repeat, decline, grant, revoke', async function () {
  const data = demo.sampleData(NOW);
  const client = demoClient(data);
  const ids = {};
  c.queueViewModel((await client.call('GET', '/approvals')).body).items.forEach(function (vm) {
    ids[vm.destructive ? 'destructive' : vm.requester.delegated ? 'delegated' : vm.requester.subject] = vm.id;
  });

  let res = await client.call('POST', c.paths.approve(ids.destructive));
  assert.equal(res.body.status, 'PENDING');
  assert.deepEqual(res.body.approvers, ['fiona']);
  assert.equal(c.outcomeMessage(res.body, 'UTC').text, 'Your approval is recorded. Still pending: 1 of 2 approvals (fiona).');
  res = await client.call('POST', c.paths.approve(ids.destructive));
  assert.equal(res.status, 409);
  assert.equal(c.messageFor(res.status, res.error, 'decide', null).message, 'You have already approved this request. It needs another approver.');
  res = await client.call('POST', c.paths.grant(ids.destructive), {ttlSeconds: 600, maxUses: 2});
  assert.equal(res.error, 'grants are not allowed for DESTRUCTIVE calls');

  res = await client.call('POST', c.paths.deny(ids.delegated));
  assert.equal(res.body.status, 'DENIED');
  assert.equal(res.body.token, undefined);
  res = await client.call('POST', c.paths.approve(ids.delegated));
  assert.equal(res.error, 'approval request was already decided');

  res = await client.call('POST', c.paths.grant(ids.dana), {ttlSeconds: 99999, maxUses: 2});
  assert.equal(res.status, 400);
  assert.equal(res.error, 'ttlSeconds must be between 1 and 3600');
  res = await client.call('POST', c.paths.grant(ids.dana), {ttlSeconds: 600, maxUses: 2});
  assert.equal(res.body.status, 'GRANTED');
  assert.match(res.body.grant.id, c.GRANT_ID);

  res = await client.call('GET', c.paths.grants(''));
  assert.equal(c.grantsViewModel(res.body).count, 2);
  const made = res.body.grants.filter(function (g) { return g.approver === 'fiona'; })[0];
  res = await client.call('POST', c.paths.revoke(made.id));
  assert.equal(res.body.status, 'REVOKED');
  assert.equal(res.body.revokedBy, 'fiona');
  res = await client.call('POST', c.paths.revoke(made.id));
  assert.equal(res.error, 'grant not found or no longer in force');

  assert.equal(c.queueViewModel((await client.call('GET', '/approvals')).body).count, 2);
  assert.equal((await client.call('GET', '/approvals/' + 'apr_' + 'f'.repeat(32))).status, 404);
  assert.equal((await client.call('GET', '/catalog')).error, 'not found');
});

test('the demo stand-in refuses the requester and a gateway without grants', async function () {
  const data = demo.sampleData(NOW);
  data.approver = 'dana';
  data.grantLimits = null;
  const client = demoClient(data);
  const own = data.requests.filter(function (r) { return r.actor === 'dana'; })[0];
  let res = await client.call('POST', c.paths.approve(own.id));
  assert.equal(res.status, 403);
  assert.equal(c.messageFor(res.status, res.error, 'decide', null).message, 'You asked for this action, so someone else has to approve it.');
  res = await client.call('POST', c.paths.grant(data.requests[0].id), {ttlSeconds: 600, maxUses: 2});
  assert.equal(res.error, 'approval grants are not enabled on this gateway');
});

/* ---------- the sources ---------- */

test('the shipped JavaScript and HTML use no markup sink, no storage and no inline handler', function () {
  /* The names are assembled here so that a search of the sources for them finds only real uses. */
  const banned = [
    'inner' + 'HTML', 'outer' + 'HTML', 'insertAdjacent' + 'HTML', 'document' + '.write', 'local' + 'Storage',
    'session' + 'Storage', 'document' + '.cookie', 'indexed' + 'DB', 'new ' + 'Function', 'DOM' + 'Parser',
    'console' + '.log', 'console' + '.error', 'console' + '.warn', 'console' + '.debug', 'console' + '.info'
  ];
  const patterns = [new RegExp('\\b' + 'ev' + 'al\\s*\\('), new RegExp('\\bset(Timeout|Interval)\\s*\\(\\s*[\'"`]')];
  const files = ['console.js', 'demo.js', 'index.html', path.join('tests', 'selftest.js'), path.join('tests', 'selftest.html'),
    path.join('tests', 'corscheck.js'), path.join('tests', 'corscheck.html'), path.join('tests', 'console.test.js'),
    path.join('tests', 'check_recorded.js')];
  files.forEach(function (name) {
    const source = fs.readFileSync(path.join(ROOT, name), 'utf8');
    banned.forEach(function (word) {
      assert.ok(source.indexOf(word) < 0, name + ' contains ' + word);
    });
    patterns.forEach(function (pattern) {
      assert.ok(!pattern.test(source), name + ' matches ' + pattern);
    });
    if (name.endsWith('.html')) {
      assert.ok(!/\son[a-z]+\s*=/i.test(source), name + ' has an inline event handler');
      assert.ok(!/<script(?![^>]*\ssrc=)[^>]*>/i.test(source), name + ' has an inline script');
      assert.ok(!/<style|\sstyle\s*=/i.test(source), name + ' has inline style');
      assert.ok(!/https?:\/\/(?!127\.0\.0\.1|www\.apache\.org\/licenses)/.test(source.replace(/gateway\.example\.org/g, '')),
        name + ' refers to another site');
    }
  });
});

test('the example configuration allows the console origin on the admin route only', function () {
  const yaml = fs.readFileSync(path.join(ROOT, 'demo', 'aegis-console-demo.yaml'), 'utf8');
  const page = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
  // Split on CRLF or LF so Windows checkouts still match exact keys like "host:".
  const lines = yaml.split(/\r?\n/).filter(function (line) { return !/^\s*#/.test(line); });
  const host = lines.slice(lines.indexOf('host:'));
  const cors = host.slice(host.indexOf('  cors:') + 1);
  const block = cors.slice(0, cors.findIndex(function (line) { return !/^ {4}/.test(line); })).map(function (line) { return line.trim(); });
  const origins = /allowedOrigins: \["([^"]+)"\]/.exec(block.join('\n'))[1];
  assert.ok(block.indexOf('routes: [admin]') >= 0, 'host.cors.routes names the admin route and nothing else');
  assert.ok(block.indexOf('allowedMethods: [GET, POST]') >= 0);
  assert.ok(block.indexOf('allowedHeaders: [Authorization, Content-Type]') >= 0);
  assert.ok(block.indexOf('exposedHeaders: [Retry-After]') >= 0, 'the Date header is no longer needed for the countdown');
  assert.ok(block.every(function (line) { return line.indexOf('allowCredentials') < 0; }));
  const server = lines.slice(lines.indexOf('server:'), lines.indexOf('sources:')).join('\n');
  assert.equal(/allowedOrigins: \["([^"]+)"\]/.exec(server)[1], origins, 'the console origin is in both lists');
  const gateway = /listen: \{host: 127\.0\.0\.1, port: (\d+)\}/.exec(yaml)[1];
  assert.ok(page.indexOf('connect-src http://127.0.0.1:' + gateway + ';') > 0, 'index.html names the gateway of the example');
  const readme = fs.readFileSync(path.join(ROOT, 'README.md'), 'utf8');
  assert.ok(readme.indexOf('    routes: [admin]') > 0, 'the README shows the same line');
});

test('index.html ships the policy and names one gateway in both places', function () {
  const page = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
  const policy = /<meta http-equiv="Content-Security-Policy" content="([^"]*)">/.exec(page)[1];
  const base = /<meta name="aegis-admin-base" content="([^"]*)">/.exec(page)[1];
  const directives = {};
  policy.split(';').forEach(function (d) {
    const parts = d.trim().split(/\s+/);
    directives[parts[0]] = parts.slice(1).join(' ');
  });
  assert.deepEqual(directives, {
    'default-src': "'none'",
    'script-src': "'self'",
    'style-src': "'self'",
    'connect-src': c.parseAdminBase(base).origin,
    'base-uri': "'none'",
    'form-action': "'none'"
  });
  assert.ok(page.indexOf('<meta http-equiv="Content-Security-Policy"') < page.indexOf('<script'), 'the policy comes before any script');
});
