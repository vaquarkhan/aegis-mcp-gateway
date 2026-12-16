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
 * Reads the answers a real gateway gave during e2e_console.py and puts them through console.js.
 * This closes the gap between the two tests: the end-to-end test knows what the gateway answers,
 * the unit tests know what the console does with an answer, and this file checks that the console
 * reads the real answers the way the screen needs.
 *
 *     node check_recorded.js <work folder>/recorded.json
 *
 * It prints one PASS or FAIL line per check and exits with 1 when a check failed.
 */
'use strict';

const fs = require('node:fs');
const c = require('../console.js');

const recorded = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
let failed = 0;

function check(name, ok, detail) {
  if (!ok) {
    failed++;
  }
  process.stdout.write((ok ? 'PASS ' : 'FAIL ') + name + (ok || detail === undefined ? '' : ' :: ' + JSON.stringify(detail)) + '\n');
}

function body(name) {
  return recorded[name] ? recorded[name].body : null;
}

/** What the screen says for a recorded answer, with the Retry-After the page could read. */
function message(name, context) {
  const r = recorded[name] || {status: -1, body: null};
  const wait = typeof r.retryAfter === 'string' && /^[0-9]{1,5}$/.test(r.retryAfter) ? Number(r.retryAfter) : null;
  return c.messageFor(r.status, r.body && r.body.error, context, wait);
}

/* ---- the queue of the demo configuration ---- */

const queue = c.queueViewModel(body('list'));
check('the queue has four readable requests, none left out', queue.count === 4 && queue.skipped === 0 && !queue.truncated, queue.count);
check('the queue is oldest first', queue.items.every(function (vm, i) {
  return i === 0 || queue.items[i - 1].createdAtMs <= vm.createdAtMs;
}));
check('every time the gateway sends can be read', queue.items.every(function (vm) {
  return vm.createdAtMs !== null && vm.expiresAtMs !== null && vm.expiresAtMs > vm.createdAtMs;
}));
const listTime = c.parseTime(body('list').serverTime);
check('serverTime of the list can be read, and every request ends after it', listTime !== null
  && queue.items.every(function (vm) { return vm.expiresAtMs > listTime && vm.createdAtMs <= listTime; }), body('list').serverTime);
check('a countdown from serverTime starts just under 30 minutes', /^29 min [0-5][0-9] s$/
  .test(c.formatCountdown(queue.items[3].expiresAtMs - listTime).text), c.formatCountdown(queue.items[3].expiresAtMs - listTime).text);
check('the source list for the filter', JSON.stringify(queue.sources) === '["demo"]', queue.sources);
const first = queue.items[0];
check('who asked and for whom', first.requesterWords === 'asked by alice through litellm' && first.requester.delegated, first.requesterWords);
check('the arguments as returned', first.arguments.present && first.arguments.text === '{\n  "jobId": "job-1"\n}', first.arguments.text);
check('a request without a preview says so', !first.preview.present);
check('the request id of the call', first.correlationId.length === 36, first.correlationId);
check('the resources, with the looked-up name', first.resources.join() === 'demo:job:job-1,demo:job-name:orders-enrichment', first.resources);
check('the name the gateway looked up is the one that gets the label', queue.items.every(function (vm) {
  return vm.resolved.length === 1 && vm.resolved[0] === vm.resources[1] && vm.resolved[0].indexOf('demo:job-name:') === 0;
}), queue.items.map(function (vm) { return vm.resolved; }));
check('the grant form of a MUTATE request starts inside the limits the gateway gave', first.grantable !== null && first.grantable.allowed
  && JSON.stringify(c.grantLimits(first.grantable)) === '{"maxTtlSeconds":3600,"maxUses":5}'
  && c.grantFormDefaults(c.grantLimits(first.grantable)).words === 'at most 1 hour and 5 uses', first.grantable);
const destructive = queue.items.filter(function (vm) { return vm.destructive; })[0];
check('one DESTRUCTIVE request with the preview of the gateway and a quorum of two', Boolean(destructive)
  && queue.items.filter(function (vm) { return vm.destructive; }).length === 1 && destructive.preview.present
  && destructive.previewByGateway && !destructive.previewReportsError && destructive.quorum.needed === 2
  && destructive.quorum.count === 0 && destructive.preview.text.indexOf('nightly-report') > 0, destructive && destructive.quorum);
check('a direct requester', destructive.requesterWords === 'asked by dana' && !destructive.requester.delegated, destructive.requesterWords);
check('a confirmation can be written from the real request, and says which name was looked up', c.confirmationText('approve', destructive, null).sentence
  === 'You are about to approve demo_delete_job (DESTRUCTIVE) on demo:job:job-3 and demo:job-name:nightly-report (looked up by the gateway), asked by dana.',
  c.confirmationText('approve', destructive, null).sentence);
check('the reason the DESTRUCTIVE request cannot be granted is shown in the words of section 3',
  destructive.grantable !== null && !destructive.grantable.allowed
  && c.grantRefusalWords(destructive.grantable).message === 'This kind of action cannot be answered with a grant. Approve or decline the request instead.'
  && c.grantRefusalWords(destructive.grantable).detail === 'grants are not allowed for DESTRUCTIVE calls', destructive.grantable);

const read = c.requestViewModel(body('read'));
check('reading a request gives the same thing the list showed, so nothing looks changed', read.idValid
  && read.fingerprint === destructive.fingerprint && JSON.stringify(read.grantable) === JSON.stringify(destructive.grantable));
check('serverTime beside a request that was read', c.parseTime(body('read').serverTime) !== null, body('read').serverTime);

/* ---- who is signed in ---- */

const fiona = c.whoViewModel(body('whoami'));
check('whoami of an approver: her name, one source, decisions offered', fiona !== null && fiona.words === 'fiona' && !fiona.delegated
  && fiona.canDecide && fiona.limited && fiona.sources.join() === 'demo', fiona);
const dana = c.whoViewModel(body('whoami-requester'));
check('the requester is offered no decision on her own three requests, and is offered one on the fourth', dana !== null
  && queue.items.map(function (vm) { return c.isOwnRequest(dana, vm); }).join() === 'false,true,true,true'
  && queue.items.every(function (vm) { return !c.isOwnRequest(fiona, vm); }),
  queue.items.map(function (vm) { return c.isOwnRequest(dana, vm); }));
const hers = c.queueViewModel(body('list-requester'));
check('the requests the requester gets no grantable for are the ones the console calls her own', hers.count === 4
  && hers.items.every(function (vm) { return (vm.grantable === null) === c.isOwnRequest(dana, vm); }),
  hers.items.map(function (vm) { return vm.grantable; }));
const acting = c.whoViewModel(body('whoami-delegated'));
check('whoami of a client acting for a user: delegated, named with the client, no decision', acting !== null && acting.delegated
  && acting.words === 'alice through litellm' && !acting.canDecide, acting);
const nobody = c.whoViewModel(body('whoami-nobody'));
check('whoami of a caller who approves nothing', nobody !== null && !nobody.canDecide && !nobody.limited && nobody.sources.length === 0, nobody);
check('after the first of two approvals the console knows the approver has approved', c.hasApproved(fiona, c.requestViewModel(body('quorum-first')))
  && !c.hasApproved(dana, c.requestViewModel(body('quorum-first'))));

/* ---- decisions ---- */

check('approve: the outcome', c.outcomeMessage(body('approve'), 'UTC').text
  .indexOf('Approved by fiona. Nothing has run yet. The requester can repeat the same call once, until ') === 0,
  c.outcomeMessage(body('approve'), 'UTC').text);
check('quorum: still pending, 1 of 2', c.outcomeMessage(body('quorum-first'), 'UTC').text
  === 'Your approval is recorded. Still pending: 1 of 2 approvals (fiona).', c.outcomeMessage(body('quorum-first'), 'UTC').text);
check('quorum: complete', c.outcomeMessage(body('quorum-last'), 'UTC').text
  .indexOf('Approved by fiona, gary (2 of 2 approvals). Nothing has run yet.') === 0, c.outcomeMessage(body('quorum-last'), 'UTC').text);
check('decline: the outcome', c.outcomeMessage(body('deny'), 'UTC').text
  === 'Declined by fiona. The requester has to ask again to try once more.');
check('grant: the outcome', c.outcomeMessage(body('grant'), 'UTC').text
  .indexOf('Granted by fiona. dana can repeat demo_stop_job (MUTATE) on demo:job:job-2 and demo:job-name:clickstream-sessions up to 3 times until ') === 0,
  c.outcomeMessage(body('grant'), 'UTC').text);
check('no answer to an approver carries a token', JSON.stringify(recorded).indexOf('"token"') < 0);

const grants = c.grantsViewModel(body('grants'));
check('grants in force: one, readable', grants.count === 1 && grants.skipped === 0 && grants.items[0].usesWords === '0 of 3 used'
  && grants.items[0].forWords === 'dana' && grants.items[0].approver === 'fiona' && grants.items[0].expiresAtMs !== null, grants.items[0]);
check('grants in force: the list carries serverTime, and the grant ends 10 minutes after it',
  /^9 min [0-5][0-9] s$/.test(c.formatCountdown(grants.items[0].expiresAtMs - c.parseTime(body('grants').serverTime)).text),
  body('grants').serverTime);
check('grants in force: the use is counted', c.grantsViewModel(body('grants-used')).items[0].usesWords === '1 of 3 used');
const revoked = c.grantViewModel(body('revoke'));
check('revoke: the answer is a grant with who revoked it', revoked.idValid && revoked.status === 'REVOKED' && revoked.revokedBy === 'gary');
check('grants in force: none', c.grantsViewModel(body('grants-empty')).count === 0);
check('the queue afterwards', c.queueViewModel(body('list-after')).count === 3);

/* ---- the second gateway: what the demo configuration cannot answer ---- */

const second = c.queueViewModel(body('second-list'));
const byTool = {};
second.items.forEach(function (vm) { byTool[vm.tool] = vm; });
const quorumRequest = byTool.demo_stop_job;
const untyped = byTool.plain_stop_job_untyped;
const typed = byTool.plain_stop_job;
check('second gateway: three requests from two sources', second.count === 3 && second.sources.join() === 'demo,plain'
  && Boolean(quorumRequest && untyped && typed), second.sources);
check('second gateway: the quorum is the reason shown, in the words of section 3', quorumRequest.grantable !== null
  && c.grantRefusalWords(quorumRequest.grantable).message === 'This request needs several approvers, so it cannot be answered with a grant.'
  && c.grantRefusalWords(quorumRequest.grantable).detail === 'a request that needs a quorum cannot be answered with a grant',
  quorumRequest.grantable);
check('second gateway: the missing resource is the reason shown, in the words of section 3', untyped.grantable !== null
  && untyped.resources.length === 0
  && c.grantRefusalWords(untyped.grantable).message === 'This call names no resource, so it cannot be answered with a grant.',
  untyped.grantable);
const start = c.grantFormDefaults(c.grantLimits(typed.grantable));
check('second gateway: the grant form is bounded by ten minutes and two uses', typed.grantable !== null && typed.grantable.allowed
  && start.units.join() === 'minutes,seconds' && start.maxAmount('minutes') === 10 && start.uses === 2
  && !c.validateGrantInput('11', 'minutes', '1', c.grantLimits(typed.grantable)).ok
  && !c.validateGrantInput('10', 'minutes', '3', c.grantLimits(typed.grantable)).ok
  && c.validateGrantInput('10', 'minutes', '2', c.grantLimits(typed.grantable)).ok, typed.grantable);
check('second gateway: a name the caller typed carries no label', typed.resolved.length === 0 && typed.resources.join() === 'plain:job:job-4'
  && quorumRequest.resolved.join() === 'demo:job-name:orders-enrichment');
const two = c.whoViewModel(body('second-whoami'));
check('second gateway: the source filter of an approver on two committees offers those two', two !== null && two.limited
  && two.sources.join() === 'demo,plain', two);
const through = c.whoViewModel(body('second-whoami-delegated'));
const lookedAt = c.queueViewModel(body('second-list-delegated'));
check('second gateway: a delegated identity on a committee reads the queue and gets no grant form', through !== null && through.delegated
  && !through.canDecide && through.sources.join() === 'demo' && lookedAt.count === 1 && lookedAt.items[0].grantable === null, through);

const short = c.grantsViewModel(body('grant-short'));
const left = short.count === 1 ? short.items[0].expiresAtMs - c.parseTime(body('grant-short').serverTime) : NaN;
check('second gateway: a grant for two seconds counts down from serverTime', left > 0 && left <= 2000
  && /^[012] s$/.test(c.formatCountdown(left).text) && c.formatCountdown(left).urgent, left);
check('second gateway: after its end the list is empty', c.grantsViewModel(body('grant-expired')).count === 0);

/* ---- messages ---- */

const expected = [
  ['bad-token', 'list', 'Your sign-in has expired. Sign in again.'],
  ['list-not-approver', 'list', 'You are not an approver on this gateway.'],
  ['read-unknown', 'read', 'This request no longer exists, or it belongs to another project.'],
  ['approve-own', 'decide', 'You asked for this action, so someone else has to approve it.'],
  ['approve-again', 'decide', 'Someone else already decided this request.'],
  ['quorum-repeat', 'decide', 'You have already approved this request. It needs another approver.'],
  ['grant-destructive', 'grant', 'This kind of action cannot be answered with a grant. Approve or decline the request instead.'],
  ['grant-bad-body', 'grant', 'The lifetime or the number of uses of the grant is missing or outside what this gateway allows.'],
  ['grant-too-long', 'grant', 'The lifetime or the number of uses of the grant is missing or outside what this gateway allows.'],
  ['grant-too-many', 'grant', 'The lifetime or the number of uses of the grant is missing or outside what this gateway allows.'],
  ['revoke-again', 'revoke', 'This grant has ended, was already ended by someone, or belongs to another project.'],
  ['no-route', 'list', 'The gateway has no such page. Check the gateway address this portal uses.'],
  ['grant-quorum', 'grant', 'This request needs several approvers, so it cannot be answered with a grant.'],
  ['grant-no-resource', 'grant', 'This call names no resource, so it cannot be answered with a grant.'],
  ['revoke-expired', 'revoke', 'This grant has ended, was already ended by someone, or belongs to another project.'],
  ['second-other-source', 'list', 'You are not an approver for this project.'],
  ['second-approve-delegated', 'decide', 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.'],
  ['second-deny-delegated', 'decide', 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.']
];
expected.forEach(function (row) {
  const got = message(row[0], row[1]);
  check('message for ' + row[0], got.message === row[2] && got.listed === true, got);
});
check('a 401 ends the session', message('bad-token', 'list').signOut === true);
const wait = recorded['too-many'] ? Number(recorded['too-many'].retryAfter) : NaN;
const tooMany = message('too-many', 'list');
check('the 429 of the gateway says how long to wait, from its Retry-After', wait >= 1 && wait <= 3
  && tooMany.message === 'Too many requests. Try again shortly. Wait ' + wait + (wait === 1 ? ' second.' : ' seconds.')
  && tooMany.retry === 'after-wait' && tooMany.listed === true
  && tooMany.detail === 'too many failed authentication attempts from this address', tooMany);
const stopJob = queue.items.filter(function (vm) { return vm.resources[0] === 'demo:job:job-2'; })[0];
check('the limits the gateway names in a 400 are the limits grantable gave', Boolean(stopJob) && stopJob.grantable !== null
  && body('grant-too-long').error === 'ttlSeconds must be between 1 and ' + stopJob.grantable.maxTtlSeconds
  && body('grant-too-many').error === 'maxUses must be between 1 and ' + stopJob.grantable.maxUses,
  [body('grant-too-long'), body('grant-too-many')]);

process.exit(failed ? 1 : 0);
