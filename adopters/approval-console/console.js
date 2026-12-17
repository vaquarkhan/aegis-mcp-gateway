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
 * Aegis approver console: a reference screen for the Approvals API (docs/APPROVALS-API.md).
 *
 * The file has three parts.
 *
 *   Part 1  Pure logic. No DOM and no network, so Node can load it for the unit tests.
 *   Part 2  The gateway client. It is given a fetch function and a function that returns the token.
 *   Part 3  The screen. It builds every element with createElement and sets text with textContent.
 *
 * Rules the code keeps:
 *
 *   - The token lives in one variable inside mount(). It is never stored, never logged, never put
 *     in a URL and never copied into a message.
 *   - Everything the gateway returns is untrusted text. It is escaped by visible() and written as
 *     text. No markup is ever parsed from it and no element or attribute name comes from it.
 *   - Nothing is approved without a call that carries the approver's own token.
 */
(function (root, factory) {
  'use strict';
  const api = factory();
  if (typeof module === 'object' && module && module.exports) {
    module.exports = api;
  } else {
    root.AegisConsole = api;
  }
  if (typeof document !== 'undefined' && document.currentScript
      && document.currentScript.hasAttribute('data-autostart')) {
    const page = document;
    page.addEventListener('DOMContentLoaded', function () {
      api.autostart(page);
    });
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  /* ====================================================================================
   * Part 1: pure logic
   * ==================================================================================== */

  const REQUEST_ID = /^apr_[0-9a-f]{32}$/;
  const GRANT_ID = /^grt_[0-9a-f]{32}$/;
  const SOURCE_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
  const TOKEN_CHARS = /^[\x21-\x7E]+$/;
  const KNOWN_CLASSES = ['READ', 'MUTATE', 'DESTRUCTIVE'];
  const DEMO_SCENES = ['queue', 'request', 'destructive', 'confirm', 'grant', 'grants', 'outcome', 'delegated'];
  /* Hard limits of approval.grants in docs/CONFIGURATION.md. A gateway may set lower ones. */
  const GRANT_HARD_MAX_SECONDS = 86400;
  const GRANT_HARD_MAX_USES = 100;
  const MAX_SHOWN_CHARS = 20000;

  /* Control characters, soft hyphen, zero-width and bidirectional controls, line separators. */
  const INVISIBLE = /[\u0000-\u001F\u007F-\u009F\u00AD\u061C\u180E\u200B-\u200F\u2028-\u202E\u2060-\u2069\uFEFF]/g;

  function isObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
  }

  /** A string for a scalar, an empty string for anything else. */
  function text(value) {
    if (typeof value === 'string') {
      return value;
    }
    if (typeof value === 'number' || typeof value === 'boolean') {
      return String(value);
    }
    return '';
  }

  function stringList(value) {
    return Array.isArray(value) ? value.map(text).filter(function (s) { return s !== ''; }) : [];
  }

  function wholeNumber(value) {
    return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? Math.floor(value) : 0;
  }

  /**
   * Makes characters a reader cannot see visible, so a name cannot hide part of itself or change
   * the reading order. With keepLines, line feeds and tabs stay as they are.
   */
  function visible(value, keepLines) {
    return text(value).replace(INVISIBLE, function (ch) {
      if (keepLines && (ch === '\n' || ch === '\t')) {
        return ch;
      }
      return '\\u' + ch.charCodeAt(0).toString(16).toUpperCase().padStart(4, '0');
    });
  }

  function clip(value, max) {
    return value.length > max ? value.slice(0, max) + '\n... (' + (value.length - max) + ' more characters not shown)' : value;
  }

  /** JSON as the API returned it, indented, with invisible characters made visible. */
  function prettyJson(value) {
    let out;
    try {
      out = JSON.stringify(value, null, 2);
    } catch (e) {
      out = undefined;
    }
    return clip(visible(out === undefined ? '' : out, true), MAX_SHOWN_CHARS);
  }

  function listInWords(items) {
    if (items.length === 0) {
      return '';
    }
    if (items.length === 1) {
      return items[0];
    }
    return items.slice(0, -1).join(', ') + ' and ' + items[items.length - 1];
  }

  function plural(count, one, many) {
    return count + ' ' + (count === 1 ? one : many);
  }

  /** Milliseconds since the epoch, or null. Fractions longer than milliseconds are cut. */
  function parseTime(value) {
    if (typeof value !== 'string' || value === '') {
      return null;
    }
    const ms = Date.parse(value.replace(/(\.\d{3})\d+/, '$1'));
    return Number.isNaN(ms) ? null : ms;
  }

  /** A date and time a person can read. Falls back to the text the API sent. */
  function formatClock(value, timeZone) {
    const ms = parseTime(value);
    if (ms === null) {
      return visible(value);
    }
    const options = {
      year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit',
      second: '2-digit', hour12: false, timeZoneName: 'short'
    };
    if (timeZone) {
      options.timeZone = timeZone;
    }
    try {
      return new Intl.DateTimeFormat('en-GB', options).format(new Date(ms));
    } catch (e) {
      return new Date(ms).toISOString();
    }
  }

  /** What is left of a lifetime, in words. */
  function formatCountdown(msLeft) {
    if (typeof msLeft !== 'number' || Number.isNaN(msLeft)) {
      return {text: 'unknown', expired: false, urgent: false};
    }
    if (msLeft <= 0) {
      return {text: 'Expired', expired: true, urgent: true};
    }
    const s = Math.floor(msLeft / 1000);
    const pad = function (n) { return String(n).padStart(2, '0'); };
    let out;
    if (s < 60) {
      out = s + ' s';
    } else if (s < 3600) {
      out = Math.floor(s / 60) + ' min ' + pad(s % 60) + ' s';
    } else if (s < 172800) {
      out = Math.floor(s / 3600) + ' h ' + pad(Math.floor((s % 3600) / 60)) + ' min';
    } else {
      out = Math.floor(s / 86400) + ' d ' + Math.floor((s % 86400) / 3600) + ' h';
    }
    return {text: out, expired: false, urgent: s < 120};
  }

  function durationWords(seconds) {
    const parts = [];
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    const s = seconds % 60;
    if (h) {
      parts.push(plural(h, 'hour', 'hours'));
    }
    if (m) {
      parts.push(plural(m, 'minute', 'minutes'));
    }
    if (s || parts.length === 0) {
      parts.push(plural(s, 'second', 'seconds'));
    }
    return parts.join(' ');
  }

  function isLoopbackHost(hostname) {
    const host = String(hostname || '').toLowerCase();
    return host === 'localhost' || host.endsWith('.localhost') || host === '[::1]'
      || /^127(\.\d{1,3}){3}$/.test(host);
  }

  /** Checks the admin base URL a person typed. The result never contains a credential. */
  function parseAdminBase(input) {
    const raw = String(input === null || input === undefined ? '' : input).trim();
    if (raw === '') {
      return {ok: false, error: 'Enter the admin base URL of the gateway, for example https://gateway.example.org/aegis/v1.'};
    }
    let url;
    try {
      url = new URL(raw);
    } catch (e) {
      return {ok: false, error: 'This is not a complete URL. Start it with https://.'};
    }
    if (url.protocol !== 'https:' && url.protocol !== 'http:') {
      return {ok: false, error: 'The URL has to start with https:// or http://.'};
    }
    if (url.username !== '' || url.password !== '') {
      return {ok: false, error: 'Remove the user name and the password from the URL. A credential goes in the token field only.'};
    }
    if (raw.indexOf('?') >= 0 || raw.indexOf('#') >= 0) {
      return {ok: false, error: 'Remove the query and the fragment. The admin base URL ends with its path.'};
    }
    const loopback = isLoopbackHost(url.hostname);
    const plainHttp = url.protocol === 'http:';
    return {
      ok: true,
      base: url.origin + url.pathname.replace(/\/+$/, ''),
      origin: url.origin,
      loopback: loopback,
      plainHttp: plainHttp,
      warnPlainHttp: plainHttp && !loopback
    };
  }

  /** Checks a pasted token. The messages never repeat any part of it. */
  function checkToken(input) {
    let token = String(input === null || input === undefined ? '' : input).trim();
    if (/^bearer\s+/i.test(token)) {
      token = token.replace(/^bearer\s+/i, '');
    }
    if (token === '') {
      return {ok: false, error: 'Enter your token.'};
    }
    if (token.length > 8192 || !TOKEN_CHARS.test(token)) {
      return {ok: false, error: 'This does not look like a token. A token has no spaces and no line breaks.'};
    }
    return {ok: true, token: token};
  }

  /**
   * Reads the URL fragment. It may name an approval request, a source and an intent hint
   * (approve or decline), which are not secrets. Every other key is ignored and reported, so the
   * caller can remove it from the address bar. An intent never decides: it only focuses a button
   * after the approver has signed in; the gateway still needs their authenticated call.
   */
  function parseFragment(hash) {
    const out = {requestId: '', source: '', intent: '', demo: null, ignored: false};
    const body = String(hash || '').replace(/^#/, '');
    if (body === '') {
      return out;
    }
    if (REQUEST_ID.test(body)) {
      out.requestId = body;
      return out;
    }
    body.split('&').forEach(function (part) {
      const eq = part.indexOf('=');
      const key = eq < 0 ? part : part.slice(0, eq);
      let value = eq < 0 ? '' : part.slice(eq + 1);
      try {
        value = decodeURIComponent(value);
      } catch (e) {
        value = '';
      }
      if (key === 'request' && REQUEST_ID.test(value)) {
        out.requestId = value;
      } else if (key === 'source' && SOURCE_ID.test(value)) {
        out.source = value;
      } else if (key === 'intent' && (value === 'approve' || value === 'decline')) {
        out.intent = value;
      } else if (key === 'demo' && (value === '' || DEMO_SCENES.indexOf(value) >= 0)) {
        out.demo = value === '' ? 'queue' : value;
      } else {
        out.ignored = true;
      }
    });
    return out;
  }

  function buildFragment(parts) {
    const out = [];
    if (parts && parts.demo) {
      out.push(parts.demo === 'queue' ? 'demo' : 'demo=' + parts.demo);
    }
    if (parts && REQUEST_ID.test(parts.requestId || '')) {
      out.push('request=' + parts.requestId);
    }
    if (parts && SOURCE_ID.test(parts.source || '')) {
      out.push('source=' + encodeURIComponent(parts.source));
    }
    if (parts && (parts.intent === 'approve' || parts.intent === 'decline')) {
      out.push('intent=' + parts.intent);
    }
    return out.length ? '#' + out.join('&') : '';
  }

  /** A source id a person typed: one path segment. */
  function checkSource(input) {
    const source = String(input === null || input === undefined ? '' : input).trim();
    if (source === '') {
      return {ok: true, source: ''};
    }
    if (source.length > 128 || /[\s\/?#\\]/.test(source) || source === '.' || source === '..') {
      return {ok: false, error: 'A source id is one word: no spaces and no slashes.'};
    }
    return {ok: true, source: source};
  }

  /** Paths of the Approvals API under the admin base. Ids are checked before they are used. */
  const paths = {
    queue: function (source) {
      return source ? '/approvals/source/' + encodeURIComponent(source) : '/approvals';
    },
    request: function (id) {
      return '/approvals/' + requireId(REQUEST_ID, id);
    },
    approve: function (id) {
      return '/approvals/' + requireId(REQUEST_ID, id) + '/approve';
    },
    deny: function (id) {
      return '/approvals/' + requireId(REQUEST_ID, id) + '/deny';
    },
    grant: function (id) {
      return '/approvals/' + requireId(REQUEST_ID, id) + '/grant';
    },
    grants: function (source) {
      return source ? '/approvals/grants/source/' + encodeURIComponent(source) : '/approvals/grants';
    },
    revoke: function (grantId) {
      return '/approvals/grants/' + requireId(GRANT_ID, grantId) + '/revoke';
    },
    whoami: function () {
      return '/whoami';
    }
  };

  function requireId(pattern, id) {
    if (typeof id !== 'string' || !pattern.test(id)) {
      throw new Error('unrecognised id');
    }
    return id;
  }

  /* Section 3 of docs/APPROVALS-API.md, "Error to screen message": status, error text, message, retry. */
  const LISTED = [
    [401, 'authentication required', 'Your sign-in has expired. Sign in again.', 'after-sign-in'],
    [403, 'caller is not in an approver group', 'You are not an approver on this gateway.', 'none'],
    [403, 'caller is not an approver for this source', 'You are not an approver for this project.', 'none'],
    [403, 'approvals must be made by a non-delegated identity', 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.', 'after-sign-in'],
    [403, 'separation of duties: a requester cannot approve their own request', 'You asked for this action, so someone else has to approve it.', 'none'],
    [403, 'caller is not allowed to reach this route', 'Your account cannot use the approvals page.', 'none'],
    [403, 'token lacks a required scope', 'Your sign-in does not carry the permission the approvals page needs.', 'after-sign-in'],
    [403, 'identity assertion refused', 'The portal could not act for your account. Contact the portal administrator.', 'none'],
    [403, 'origin not allowed', 'This portal address is not registered with the gateway.', 'none'],
    [403, 'a grant must be revoked by a non-delegated identity', 'Ending a grant needs your own sign-in. This session acts on your behalf and cannot end it.', 'after-sign-in'],
    [404, 'approval request not found or expired', 'This request no longer exists, or it belongs to another project.', 'refresh'],
    [404, 'grant not found or no longer in force', 'This grant has ended, was already ended by someone, or belongs to another project.', 'refresh'],
    [404, 'not found', 'The gateway has no such page. Check the gateway address this portal uses.', 'none'],
    [409, 'approval request was already decided', 'Someone else already decided this request.', 'refresh'],
    [409, 'this approver has already approved this request', 'You have already approved this request. It needs another approver.', 'none'],
    [409, 'approval grants are not enabled on this gateway', 'Grants are not set up on this gateway. Approve or decline the request instead.', 'none'],
    [409, 'a request that needs a quorum cannot be answered with a grant', 'This request needs several approvers, so it cannot be answered with a grant.', 'none'],
    [409, 'a grant needs a call that names a resource; this one does not', 'This call names no resource, so it cannot be answered with a grant.', 'none'],
    [409, 'this request cannot be answered with a grant', 'This request cannot be answered with a grant. Approve or decline the request instead.', 'none'],
    [410, 'approval request has expired', 'This request expired before it was decided. The requester has to ask again.', 'none'],
    [503, 'the audit journal could not record this decision, so it was not made', 'The decision could not be recorded, so it was not made. Try again.', 'again'],
    [503, 'approval is not configured', 'Approvals are not set up on this gateway.', 'none'],
    [500, 'internal error', 'Something went wrong on the gateway.', 'once']
  ];
  const GRANT_CLASS_REFUSED = /^grants are not allowed for (.+) calls$/;
  const GRANT_CLASS_MESSAGE = 'This kind of action cannot be answered with a grant. Approve or decline the request instead.';
  const GATEWAY_FAILED = 'Something went wrong on the gateway.';
  const NO_GRANT = 'This request cannot be answered with a grant. Approve or decline the request instead.';
  /* How the screen labels a resource that the call did not name (resolvedResources). */
  const LOOKED_UP = 'looked up by the gateway';

  /**
   * Maps an answer of the API to what the screen says.
   *
   * @param status   HTTP status, or 0 when no answer arrived
   * @param error    the "error" text of the body, or an empty string
   * @param context  'connect', 'list', 'read', 'decide', 'grant', 'grants' or 'revoke'
   * @param retryAfter seconds from Retry-After, or null
   * @returns message (what to show), detail (the gateway's own text), retry ('none', 'again',
   *          'once', 'refresh', 'after-sign-in', 'after-correction', 'after-wait'), listed (true
   *          when the message is from section 3), signOut and refresh
   */
  function messageFor(status, error, context, retryAfter) {
    const said = text(error);
    const detail = clip(visible(said), 300);
    const done = function (message, retry, listed) {
      return {
        message: message,
        detail: status === 401 ? '' : detail,
        retry: retry,
        listed: listed,
        signOut: status === 401,
        refresh: retry === 'refresh'
      };
    };
    if (status === 0) {
      return done('The gateway did not answer. Check the address and your network. If both are right, '
        + 'the address of this page may not be registered with the gateway.', 'again', false);
    }
    if (status === 401) {
      return done(LISTED[0][2], 'after-sign-in', said === LISTED[0][1]);
    }
    if (status === 429) {
      const wait = typeof retryAfter === 'number' && retryAfter > 0
        ? ' Wait ' + plural(retryAfter, 'second', 'seconds') + '.' : '';
      return done('Too many requests. Try again shortly.' + wait, 'after-wait', true);
    }
    for (let i = 0; i < LISTED.length; i++) {
      if (LISTED[i][0] === status && LISTED[i][1] === said) {
        return done(LISTED[i][2], LISTED[i][3], true);
      }
    }
    if (status === 409 && GRANT_CLASS_REFUSED.test(said)) {
      return done(GRANT_CLASS_MESSAGE, 'none', true);
    }
    if (status === 400 && context === 'grant') {
      return done('The lifetime or the number of uses of the grant is missing or outside what this gateway allows.',
        'after-correction', true);
    }
    if (status === 500 && /^admin operation failed \(.*\)$/.test(said)) {
      return done(GATEWAY_FAILED, 'once', true);
    }
    if (status >= 500) {
      return done(GATEWAY_FAILED, status === 503 ? 'again' : 'once', false);
    }
    return done('The gateway refused this request.', 'none', false);
  }

  /* White space as the gateway strips it from the ends of a name (Java String.strip). */
  const EDGE_SPACE = /^[\t\n\u000B\f\r\u001C-\u001F \u1680\u2000-\u2006\u2008-\u200A\u2028\u2029\u205F\u3000]+|[\t\n\u000B\f\r\u001C-\u001F \u1680\u2000-\u2006\u2008-\u200A\u2028\u2029\u205F\u3000]+$/g;

  /**
   * The key the gateway compares names by for separation of duties and for a quorum: NFKC,
   * stripped, upper case then lower case, NFKC again (ApprovalService.identityKey). The console
   * uses it only to leave out a button the gateway would refuse. The gateway decides.
   */
  function identityKey(name) {
    return text(name).normalize('NFKC').replace(EDGE_SPACE, '').toUpperCase().toLowerCase().normalize('NFKC');
  }

  /**
   * The WhoAmI answer of the API (GET /whoami) as the screen uses it, or null when the answer
   * cannot be read. Null means the console works as it did before the route existed.
   */
  function whoViewModel(raw) {
    if (!isObject(raw) || typeof raw.delegated !== 'boolean' || typeof raw.actor !== 'string' || raw.actor === '') {
      return null;
    }
    const actor = raw.actor;
    const subject = typeof raw.effectiveSubject === 'string' && raw.effectiveSubject !== '' ? raw.effectiveSubject : actor;
    /* A source id is offered only when it is a string and one path segment, as checkSource() has it. */
    const sources = [];
    (Array.isArray(raw.approvesSources) ? raw.approvesSources : []).forEach(function (id) {
      const check = typeof id === 'string' && id !== '' ? checkSource(id) : {ok: false};
      if (check.ok && check.source === id && sources.indexOf(id) < 0) {
        sources.push(id);
      }
    });
    sources.sort();
    const keys = [identityKey(actor)];
    if (keys.indexOf(identityKey(subject)) < 0) {
      keys.push(identityKey(subject));
    }
    const all = raw.approvesAllSources === true;
    const name = visible(subject) + (raw.delegated && keys.length > 1 ? ' through ' + visible(actor) : '');
    return {
      actor: actor,
      subject: subject,
      delegated: raw.delegated,
      approvesAll: all,
      sources: sources,
      /* True when the source filter offers these sources and no other. */
      limited: !all && sources.length > 0,
      canDecide: !raw.delegated && (all || sources.length > 0),
      keys: keys.filter(function (k) { return k !== ''; }),
      words: name.length > 200 ? name.slice(0, 200) + '...' : name
    };
  }

  /** True when the signed-in caller is a party of the request, as separation of duties sees it. */
  function isOwnRequest(who, vm) {
    if (!who) {
      return false;
    }
    const parties = [vm.requester.actor, vm.requester.subject].concat(vm.requester.chain).map(identityKey);
    return who.keys.some(function (k) { return parties.indexOf(k) >= 0; });
  }

  /** True when the signed-in caller is one of the approvers a quorum request already has. */
  function hasApproved(who, vm) {
    if (!who || !vm.quorum) {
      return false;
    }
    const names = vm.quorum.approvers.map(identityKey);
    return who.keys.some(function (k) { return names.indexOf(k) >= 0; });
  }

  /**
   * The grantable field of a request, or null when the API sent none the console can read. Null
   * means no grant form: the requester, a delegated identity and an older gateway get none.
   */
  function grantableOf(raw) {
    if (!isObject(raw) || typeof raw.allowed !== 'boolean') {
      return null;
    }
    if (!raw.allowed) {
      return {allowed: false, reason: text(raw.reason), maxTtlSeconds: 0, maxUses: 0};
    }
    const ttl = wholeNumber(raw.maxTtlSeconds);
    const uses = wholeNumber(raw.maxUses);
    if (ttl < 1 || uses < 1) {
      return null;
    }
    return {
      allowed: true,
      reason: '',
      maxTtlSeconds: Math.min(ttl, GRANT_HARD_MAX_SECONDS),
      maxUses: Math.min(uses, GRANT_HARD_MAX_USES)
    };
  }

  /** What the screen says in place of a grant form: the message of section 3 and the gateway's text. */
  function grantRefusalWords(grantable) {
    const mapped = messageFor(409, grantable.reason, 'grant', null);
    return {message: mapped.listed ? mapped.message : NO_GRANT, detail: mapped.detail};
  }

  /** One evidence value of a request: absent, a value, or the gateway's truncation marker. */
  function evidenceBlock(evidence, key) {
    const value = evidence[key];
    if (value === null || value === undefined) {
      return {present: false, truncated: false, bytes: 0, text: ''};
    }
    if (isObject(value) && value.truncated === true && typeof value.head === 'string') {
      return {
        present: true,
        truncated: true,
        bytes: wholeNumber(value.bytes),
        text: clip(visible(value.head, true), MAX_SHOWN_CHARS)
      };
    }
    return {present: true, truncated: false, bytes: 0, text: prettyJson(value)};
  }

  /** "asked by alice through litellm": who asked, and for whom, from the fields of the request. */
  function requesterWords(requester) {
    const who = requester.subject !== '' ? visible(requester.subject) : 'an unnamed caller';
    if (!requester.delegated) {
      return 'asked by ' + who;
    }
    const via = requester.actor !== '' ? visible(requester.actor) : 'another party';
    const others = requester.chain.filter(function (name) { return name !== requester.actor; });
    return 'asked by ' + who + ' through ' + via
      + (others.length ? ' (delegation chain: ' + requester.chain.map(function (n) { return visible(n); }).join(', ') + ')' : '');
  }

  /**
   * Turns one ApprovalRequest of the API into what the screen shows. Every field is read
   * defensively and nothing is added that the API did not send. The approval token is never
   * copied, even when the API includes it for a requester.
   */
  function requestViewModel(raw) {
    const r = isObject(raw) ? raw : {};
    const evidence = isObject(r.evidence) ? r.evidence : {};
    const id = text(r.id);
    const toolClass = text(r.toolClass);
    const actor = text(r.actor);
    const subject = text(r.effectiveSubject);
    const chain = stringList(r.actorChain);
    const resources = stringList(r.resources);
    /* Only names that are also in resources: the label never adds a resource. */
    const resolved = stringList(r.resolvedResources).filter(function (name, index, list) {
      return resources.indexOf(name) >= 0 && list.indexOf(name) === index;
    });
    const needed = wholeNumber(r.approvalsNeeded);
    const approvers = stringList(r.approvers);
    const requester = {
      subject: subject,
      actor: actor,
      chain: chain,
      issuer: text(r.issuer),
      delegated: chain.length > 0 || (actor !== '' && subject !== '' && actor !== subject)
    };
    const grant = isObject(r.grant) ? {
      id: text(r.grant.id),
      expiresAt: text(r.grant.expiresAt),
      expiresAtMs: parseTime(r.grant.expiresAt),
      maxUses: wholeNumber(r.grant.maxUses)
    } : null;
    return {
      id: id,
      idValid: REQUEST_ID.test(id),
      status: text(r.status),
      tool: text(r.tool),
      toolClass: toolClass,
      classKnown: KNOWN_CLASSES.indexOf(toolClass) >= 0,
      destructive: toolClass === 'DESTRUCTIVE',
      source: text(r.source),
      resources: resources,
      resolved: resolved,
      grantable: text(r.status) === 'PENDING' ? grantableOf(r.grantable) : null,
      requester: requester,
      requesterWords: requesterWords(requester),
      arguments: evidenceBlock(evidence, 'arguments'),
      preview: evidenceBlock(evidence, 'preview'),
      previewByGateway: r.receiptOrigin === 'gateway',
      previewReportsError: isObject(evidence.preview) && evidence.preview.isError === true,
      inputResponses: evidenceBlock(evidence, 'inputResponses'),
      requestStateDigest: text(evidence.requestStateDigest),
      correlationId: text(r.correlationId),
      traceId: text(r.traceId),
      argsDigest: text(r.argsDigest),
      binding: text(r.binding),
      createdAt: text(r.createdAt),
      createdAtMs: parseTime(r.createdAt),
      expiresAt: text(r.expiresAt),
      expiresAtMs: parseTime(r.expiresAt),
      quorum: needed > 1 ? {
        needed: needed,
        approvers: approvers,
        count: approvers.length,
        remaining: Math.max(0, needed - approvers.length)
      } : null,
      decidedBy: text(r.decidedBy),
      decidedAt: text(r.decidedAt),
      tokenExpiresAt: text(r.tokenExpiresAt),
      grant: grant,
      /* What an approver decides on. If this changes, the request has to be read again. */
      fingerprint: JSON.stringify([id, text(r.tool), toolClass, text(r.source), resources, resolved, actor, subject,
        chain, text(r.argsDigest), text(r.binding), evidence])
    };
  }

  /** The PendingList of the API as the queue: oldest first, entries the console cannot read left out. */
  function queueViewModel(body) {
    const list = isObject(body) && Array.isArray(body.pending) ? body.pending : [];
    const items = list.map(requestViewModel).filter(function (vm) { return vm.idValid; });
    items.sort(function (a, b) {
      if (a.createdAt !== b.createdAt) {
        return a.createdAt < b.createdAt ? -1 : 1;
      }
      return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
    });
    const sources = [];
    items.forEach(function (vm) {
      if (vm.source !== '' && sources.indexOf(vm.source) < 0) {
        sources.push(vm.source);
      }
    });
    return {
      items: items,
      count: items.length,
      skipped: list.length - items.length,
      truncated: isObject(body) && body.truncated === true,
      sources: sources.sort()
    };
  }

  function queueSummary(queue, source) {
    const where = source ? ' for source ' + visible(source) : '';
    if (queue.count === 0) {
      return 'No requests are waiting for you' + where + '.';
    }
    return plural(queue.count, 'request is', 'requests are') + ' waiting for you' + where + '.';
  }

  /** One grant of the API (list entry or revoke answer) as the screen shows it. */
  function grantViewModel(raw) {
    const g = isObject(raw) ? raw : {};
    const id = text(g.id);
    const actor = text(g.actor);
    const subject = text(g.effectiveSubject);
    const maxUses = wholeNumber(g.maxUses);
    const uses = wholeNumber(g.uses);
    const toolClass = text(g.toolClass);
    return {
      id: id,
      idValid: GRANT_ID.test(id),
      tool: text(g.tool),
      toolClass: toolClass,
      classKnown: KNOWN_CLASSES.indexOf(toolClass) >= 0,
      destructive: toolClass === 'DESTRUCTIVE',
      source: text(g.source),
      resources: stringList(g.resources),
      subject: subject,
      actor: actor,
      forWords: (subject !== '' ? visible(subject) : 'an unnamed caller')
        + (actor !== '' && actor !== subject ? ' through ' + visible(actor) : ''),
      approver: text(g.approver),
      approvalRequestId: text(g.approvalRequestId),
      correlationId: text(g.correlationId),
      createdAt: text(g.createdAt),
      expiresAt: text(g.expiresAt),
      expiresAtMs: parseTime(g.expiresAt),
      maxUses: maxUses,
      uses: uses,
      usesWords: uses + ' of ' + maxUses + ' used',
      status: text(g.status),
      revokedBy: text(g.revokedBy)
    };
  }

  function grantsViewModel(body) {
    const list = isObject(body) && Array.isArray(body.grants) ? body.grants : [];
    const items = list.map(grantViewModel).filter(function (vm) { return vm.idValid; });
    return {items: items, count: items.length, skipped: list.length - items.length};
  }

  /** A resource as text. With labelled, a name the gateway looked up says so. */
  function resourceWords(vm, name, labelled) {
    return visible(name) + (labelled && vm.resolved && vm.resolved.indexOf(name) >= 0 ? ' (' + LOOKED_UP + ')' : '');
  }

  function actionWords(vm, labelled) {
    const what = visible(vm.tool) + ' (' + (vm.toolClass !== '' ? visible(vm.toolClass) : 'class not stated') + ')';
    const where = vm.resources.length
      ? 'on ' + listInWords(vm.resources.map(function (r) { return resourceWords(vm, r, labelled); }))
      : 'which names no resource';
    return what + ' ' + where;
  }

  /**
   * The text of a confirmation: it restates the tool, the resources and the requester in words.
   *
   * @param action 'approve', 'deny' or 'grant'
   * @param grant  {ttlSeconds, maxUses} for a grant
   */
  function confirmationText(action, vm, grant) {
    const subject = actionWords(vm, true) + ', ' + vm.requesterWords;
    const lines = [];
    if (vm.destructive) {
      lines.push('This is a DESTRUCTIVE action.');
    }
    if (vm.quorum && action === 'approve') {
      lines.push('It needs ' + plural(vm.quorum.needed, 'approval', 'approvals') + ' from different people and has '
        + vm.quorum.count + ' so far.');
    }
    if (action === 'approve') {
      lines.push('A decision is final. Nothing runs now: the requester can repeat this exact call once.');
      return {
        title: 'Approve this request?',
        sentence: 'You are about to approve ' + subject + '.',
        lines: lines,
        confirmLabel: 'Approve ' + visible(vm.tool),
        danger: vm.destructive
      };
    }
    if (action === 'deny') {
      lines.push('A decision is final. The requester has to ask again to try once more.');
      return {
        title: 'Decline this request?',
        sentence: 'You are about to decline ' + subject + '.',
        lines: lines,
        confirmLabel: 'Decline ' + visible(vm.tool),
        danger: false
      };
    }
    const g = grant || {ttlSeconds: 0, maxUses: 0};
    lines.push('The grant covers the same caller, the same tool and exactly these resources. Other arguments '
      + 'may differ between uses. It can be revoked under Grants in force.');
    return {
      title: 'Answer with a grant?',
      sentence: 'You are about to grant ' + subject + ': up to ' + plural(g.maxUses, 'use', 'uses')
        + ' during the next ' + durationWords(g.ttlSeconds) + '.',
      lines: lines,
      confirmLabel: 'Grant ' + visible(vm.tool),
      danger: vm.destructive
    };
  }

  function revokeConfirmationText(grant) {
    const vm = {tool: grant.tool, toolClass: grant.toolClass, resources: grant.resources};
    return {
      title: 'Revoke this grant?',
      sentence: 'You are about to revoke the grant that lets ' + grant.forWords + ' repeat ' + actionWords(vm) + '.',
      lines: ['The grant ends at once. The next call opens a new request.'],
      confirmLabel: 'Revoke the grant',
      danger: false
    };
  }

  /** What the screen says after a decision, from the body the API answered with. */
  function outcomeMessage(body, timeZone) {
    const vm = requestViewModel(body);
    const by = vm.decidedBy !== '' ? ' by ' + visible(vm.decidedBy).split(',').join(', ') : '';
    if (vm.status === 'PENDING' && vm.quorum) {
      const names = vm.quorum.approvers.map(function (n) { return visible(n); }).join(', ');
      return {
        tone: 'pending',
        text: 'Your approval is recorded. Still pending: ' + vm.quorum.count + ' of ' + vm.quorum.needed
          + ' approvals' + (names ? ' (' + names + ')' : '') + '.'
      };
    }
    if (vm.status === 'APPROVED') {
      return {
        tone: 'ok',
        text: 'Approved' + by + (vm.quorum ? ' (' + vm.quorum.needed + ' of ' + vm.quorum.needed + ' approvals)' : '')
          + '. Nothing has run yet. The requester can repeat the same call once'
          + (vm.tokenExpiresAt !== '' ? ', until ' + formatClock(vm.tokenExpiresAt, timeZone) : '') + '.'
      };
    }
    if (vm.status === 'DENIED') {
      return {tone: 'declined', text: 'Declined' + by + '. The requester has to ask again to try once more.'};
    }
    if (vm.status === 'GRANTED' && vm.grant) {
      return {
        tone: 'ok',
        text: 'Granted' + by + '. ' + requesterSubject(vm) + ' can repeat ' + actionWords(vm) + ' up to '
          + plural(vm.grant.maxUses, 'time', 'times') + ' until ' + formatClock(vm.grant.expiresAt, timeZone) + '.'
      };
    }
    return {tone: 'info', text: 'The gateway answered with the status ' + (vm.status !== '' ? visible(vm.status) : 'unknown') + '.'};
  }

  function requesterSubject(vm) {
    return vm.requester.subject !== '' ? visible(vm.requester.subject) : 'The requester';
  }

  const UNIT_SECONDS = {seconds: 1, minutes: 60, hours: 3600};

  /** The limits a grant form works within: those the request carries, never above the hard limits. */
  function grantLimits(grantable) {
    const g = grantable && grantable.allowed ? grantable : null;
    return {
      maxTtlSeconds: g ? Math.min(g.maxTtlSeconds, GRANT_HARD_MAX_SECONDS) : GRANT_HARD_MAX_SECONDS,
      maxUses: g ? Math.min(g.maxUses, GRANT_HARD_MAX_USES) : GRANT_HARD_MAX_USES
    };
  }

  /** What a grant form starts with: ten minutes and three uses, or less where the limits are lower. */
  function grantFormDefaults(limits) {
    const units = [];
    if (limits.maxTtlSeconds >= 60) {
      units.push('minutes');
    }
    if (limits.maxTtlSeconds >= 3600) {
      units.push('hours');
    }
    units.push('seconds');
    const unit = units[0];
    return {
      units: units,
      unit: unit,
      amount: unit === 'minutes' ? Math.min(10, Math.floor(limits.maxTtlSeconds / 60)) : limits.maxTtlSeconds,
      uses: Math.min(3, limits.maxUses),
      /* The largest whole amount of each unit that stays inside the lifetime limit. */
      maxAmount: function (name) {
        return Math.max(1, Math.floor(limits.maxTtlSeconds / (UNIT_SECONDS[name] || 1)));
      },
      words: 'at most ' + durationWords(limits.maxTtlSeconds) + ' and ' + plural(limits.maxUses, 'use', 'uses')
    };
  }

  /**
   * Checks the two fields of a grant against the limits of the request (grantLimits), or against
   * the hard limits when none are given. The gateway checks again.
   */
  function validateGrantInput(amountText, unit, usesText, limits) {
    const max = limits || grantLimits(null);
    const factor = UNIT_SECONDS[unit];
    const errors = {};
    const whole = /^[0-9]{1,9}$/;
    const amount = whole.test(String(amountText).trim()) ? Number(String(amountText).trim()) : NaN;
    const uses = whole.test(String(usesText).trim()) ? Number(String(usesText).trim()) : NaN;
    let ttlSeconds = 0;
    if (!factor || Number.isNaN(amount) || amount < 1) {
      errors.ttl = 'Enter how long the grant lasts as a whole number of at least 1.';
    } else {
      ttlSeconds = amount * factor;
      if (ttlSeconds > max.maxTtlSeconds) {
        errors.ttl = max.maxTtlSeconds >= GRANT_HARD_MAX_SECONDS
          ? 'A grant lasts at most 24 hours.'
          : 'This gateway lets a grant last at most ' + durationWords(max.maxTtlSeconds) + '.';
      }
    }
    if (Number.isNaN(uses) || uses < 1 || uses > max.maxUses) {
      errors.uses = max.maxUses === 1
        ? 'This gateway allows 1 use for a grant. Enter 1.'
        : 'Enter the number of uses as a whole number from 1 to ' + max.maxUses + '.';
    }
    const ok = !errors.ttl && !errors.uses;
    return {ok: ok, ttlSeconds: ok ? ttlSeconds : 0, maxUses: ok ? uses : 0, errors: errors};
  }

  /* ====================================================================================
   * Part 2: the gateway client
   * ==================================================================================== */

  /**
   * Calls the admin API. It never throws and never returns or logs the token or an exception text.
   *
   * @param options base (admin base URL), fetch (a fetch function), getToken (returns the token),
   *                timeoutMs
   */
  function createClient(options) {
    const base = options.base;
    const fetchImpl = options.fetch;
    const getToken = options.getToken;
    const timeoutMs = options.timeoutMs || 15000;

    function failed(status, error) {
      return {ok: false, status: status, error: error, body: null, retryAfter: null, serverTimeMs: null, clockSource: null};
    }

    async function call(method, path, body) {
      const token = getToken();
      if (!token) {
        return failed(401, 'authentication required');
      }
      const headers = {Authorization: 'Bearer ' + token, Accept: 'application/json'};
      const init = {
        method: method,
        headers: headers,
        mode: 'cors',
        credentials: 'omit',
        cache: 'no-store',
        redirect: 'error',
        referrerPolicy: 'no-referrer'
      };
      if (body !== undefined) {
        headers['Content-Type'] = 'application/json';
        init.body = JSON.stringify(body);
      }
      let timer = null;
      if (typeof AbortController === 'function') {
        const abort = new AbortController();
        init.signal = abort.signal;
        timer = setTimeout(function () { abort.abort(); }, timeoutMs);
      }
      let response;
      try {
        response = await fetchImpl(base + path, init);
      } catch (e) {
        return failed(0, '');
      } finally {
        if (timer !== null) {
          clearTimeout(timer);
        }
      }
      let parsed = null;
      try {
        parsed = await response.json();
      } catch (e) {
        parsed = null;
      }
      const header = function (name) {
        try {
          return response.headers && typeof response.headers.get === 'function' ? response.headers.get(name) : null;
        } catch (e) {
          return null;
        }
      };
      const retryText = header('Retry-After');
      const retryAfter = retryText !== null && /^[0-9]{1,5}$/.test(retryText.trim())
        ? Math.min(3600, Math.max(1, Number(retryText.trim()))) : null;
      /* The gateway's clock: serverTime of the answer, else the Date header when the page may read it. */
      const bodyMs = isObject(parsed) ? parseTime(parsed.serverTime) : null;
      const dateText = header('Date');
      const headerMs = dateText ? Date.parse(dateText) : NaN;
      const status = typeof response.status === 'number' ? response.status : 0;
      return {
        ok: status >= 200 && status < 300 && isObject(parsed),
        status: status,
        error: isObject(parsed) ? text(parsed.error) : '',
        body: isObject(parsed) ? parsed : null,
        retryAfter: retryAfter,
        serverTimeMs: bodyMs !== null ? bodyMs : Number.isNaN(headerMs) ? null : headerMs,
        clockSource: bodyMs !== null ? 'serverTime' : Number.isNaN(headerMs) ? null : 'date'
      };
    }

    return {call: call, base: base};
  }

  /* ====================================================================================
   * Part 3: the screen
   * ==================================================================================== */

  /* Every element the console creates is one of these. No tag name ever comes from data. */
  const TAGS = ['a', 'article', 'button', 'code', 'datalist', 'dd', 'details', 'dialog', 'div', 'dl', 'dt',
    'fieldset', 'form', 'h1', 'h2', 'h3', 'header', 'input', 'label', 'legend', 'li', 'main', 'nav', 'ol',
    'option', 'p', 'pre', 'section', 'select', 'span', 'strong', 'summary', 'ul'];

  function makeBuilder(doc) {
    return function h(tag, props) {
      if (TAGS.indexOf(tag) < 0) {
        throw new Error('element not used by the console');
      }
      const node = doc.createElement(tag);
      const p = props || {};
      Object.keys(p).forEach(function (key) {
        const value = p[key];
        if (value === null || value === undefined || value === false) {
          return;
        }
        if (/^on/i.test(key) || key === 'style') {
          throw new Error('attribute not used by the console');
        }
        if (key === 'class') {
          node.className = value;
        } else if (key === 'text') {
          node.textContent = value;
        } else {
          node.setAttribute(key, value === true ? '' : String(value));
        }
      });
      for (let i = 2; i < arguments.length; i++) {
        const child = arguments[i];
        if (child === null || child === undefined || child === false) {
          continue;
        }
        node.appendChild(typeof child === 'string' ? doc.createTextNode(child) : child);
      }
      return node;
    };
  }

  let mounts = 0;

  /**
   * Builds the console inside root and returns a small handle.
   *
   * @param options adminBase (the URL the form starts with), fetch, fragment (defaults to the
   *                address bar), demo (the kit from demo.js), pollMs, timeZone, now
   */
  function mount(root, options) {
    const opts = options || {};
    const doc = root.ownerDocument;
    const win = doc.defaultView;
    const h = makeBuilder(doc);
    const uid = 'ac' + (++mounts);
    const clock = opts.now || function () { return Date.now(); };
    const pollMs = opts.pollMs || 15000;
    const timeZone = opts.timeZone;
    const configured = parseAdminBase(opts.adminBase || '');
    const fragment = parseFragment(opts.fragment !== undefined ? opts.fragment : win.location.hash);

    let token = '';            /* the approver's credential: here and nowhere else */
    let client = null;
    let pollTimer = null;
    let tickTimer = null;
    let session = 0;           /* grows at every sign-out: answers of an earlier session are dropped */
    let listing = 0;           /* grows at every list call: only the newest answer is drawn */
    let cspBlocked = false;
    let confirmAction = null;
    let confirmOpener = null;

    const state = {
      demo: false,
      view: 'queue',
      source: '',
      queue: queueViewModel(null),
      grants: grantsViewModel(null),
      loadedAt: 0,
      selected: null,
      outcome: null,
      notice: '',
      busy: false,
      clockOffsetMs: 0,
      clockFromBody: false,     /* true once an answer carried serverTime: the Date header is then ignored */
      pollNotBefore: 0,
      who: null,                /* the caller, from GET /whoami; null when the gateway has no such route */
      approvedHere: [],         /* used only without who: requests approved in this session */
      pendingLink: fragment.requestId,
      pendingIntent: fragment.intent   /* 'approve' | 'decline' | ''; focuses a button, never decides */
    };

    /* ---------- the shell ---------- */

    const live = h('p', {class: 'ac-visually-hidden', role: 'status', 'aria-live': 'polite'});
    const whoText = h('span', {class: 'ac-who', hidden: true});
    const sessionText = h('span', {class: 'ac-session-text'});
    const signOutButton = h('button', {type: 'button', class: 'ac-button ac-button-quiet', text: 'Sign out'});
    const sessionBox = h('div', {class: 'ac-session', hidden: true},
      h('div', {class: 'ac-session-words'}, whoText, sessionText), signOutButton);
    const header = h('header', {class: 'ac-header'},
      h('div', {class: 'ac-brand'},
        h('h1', {text: 'Approver console'}),
        h('p', {text: 'Aegis MCP Gateway. See what is waiting for you and decide it.'})),
      sessionBox);
    const demoBanner = h('p', {class: 'ac-demo-banner', role: 'note', hidden: true},
      h('strong', {text: 'Demo data.'}),
      ' Nothing on this page is real. No gateway is contacted and nothing is approved.');

    /* connect */
    const connectAlert = h('div', {class: 'ac-alert', role: 'alert', hidden: true});
    const urlInput = h('input', {
      id: uid + '-url', type: 'url', inputmode: 'url', autocomplete: 'off', spellcheck: 'false',
      autocapitalize: 'off', 'aria-describedby': uid + '-url-hint'
    });
    urlInput.value = configured.ok ? configured.base : '';
    const httpAck = h('input', {id: uid + '-http-ack', type: 'checkbox'});
    const httpWarning = h('div', {class: 'ac-warning', hidden: true},
      h('p', null, h('strong', {text: 'This address is plain http and is not on this computer.'}),
        ' Your token would cross the network unencrypted. Anyone on the path could read it and approve as you. '
        + 'Use an https address.'),
      h('label', {class: 'ac-check', for: uid + '-http-ack'}, httpAck, h('span', {text: 'Send my token over plain http anyway'})));
    const originNote = h('p', {class: 'ac-note', hidden: true});
    const tokenInput = h('input', {
      id: uid + '-token', type: 'password', autocomplete: 'off', spellcheck: 'false', autocapitalize: 'off',
      'aria-describedby': uid + '-token-hint'
    });
    const connectButton = h('button', {type: 'submit', class: 'ac-button ac-button-primary', text: 'Connect'});
    const connectForm = h('form', {class: 'ac-form', method: 'post', novalidate: true},
      h('div', {class: 'ac-field'},
        h('label', {for: uid + '-url', text: 'Gateway admin base URL'}),
        urlInput,
        h('p', {class: 'ac-hint', id: uid + '-url-hint', text: 'The address of the admin API, for example https://gateway.example.org/aegis/v1.'}),
        httpWarning,
        originNote),
      h('div', {class: 'ac-field'},
        h('label', {for: uid + '-token', text: 'Your token'}),
        tokenInput,
        h('p', {class: 'ac-hint', id: uid + '-token-hint', text: 'Your own credential for this gateway. It is kept in the memory of this page only, '
          + 'is sent to the gateway and nowhere else, and is forgotten when you sign out or leave the page.'})),
      connectButton);
    const connectSection = h('section', {class: 'ac-connect', 'aria-labelledby': uid + '-connect-h'},
      h('h2', {id: uid + '-connect-h', text: 'Connect to a gateway'}),
      h('p', {text: 'Sign in with your own credential. A request is decided by your own call to the gateway, and by nothing else.'}),
      connectAlert,
      connectForm);

    /* workspace: tabs, queue, detail, grants */
    const queueTab = h('button', {type: 'button', class: 'ac-tab', 'aria-current': 'page', text: 'Queue'});
    const grantsTab = h('button', {type: 'button', class: 'ac-tab', text: 'Grants in force'});
    const tabs = h('nav', {class: 'ac-tabs', 'aria-label': 'Views'}, queueTab, grantsTab);

    /* A session that acts for someone else can read and can never decide. It is told so once, here. */
    const delegatedNote = h('p', {class: 'ac-note ac-delegated', role: 'note', hidden: true},
      h('strong', {text: 'This session can look and cannot decide.'}),
      ' It acts for someone else, so the gateway accepts no decision from it. To approve, decline, grant or '
      + 'revoke, sign in with your own credential.');

    const sourceInput = h('input', {id: uid + '-source', type: 'text', autocomplete: 'off', spellcheck: 'false',
      autocapitalize: 'off', list: uid + '-sources', placeholder: 'every source'});
    /* Shown in place of the text field for a caller who approves only some sources. */
    const sourceSelect = h('select', {id: uid + '-source-select', hidden: true});
    const sourceLabel = h('label', {for: uid + '-source', text: 'Source'});
    const sourceList = h('datalist', {id: uid + '-sources'});
    const sourceError = h('p', {class: 'ac-field-error', role: 'alert', hidden: true});
    const sourceForm = h('form', {class: 'ac-filter', method: 'post', novalidate: true},
      sourceLabel,
      sourceInput, sourceSelect, sourceList,
      h('button', {type: 'submit', class: 'ac-button', text: 'Show'}),
      sourceError);
    const refreshButton = h('button', {type: 'button', class: 'ac-button', text: 'Refresh'});
    const autoRefresh = h('input', {id: uid + '-auto', type: 'checkbox', checked: true});
    autoRefresh.checked = true;
    const refreshed = h('p', {class: 'ac-refreshed'});
    const toolbar = h('div', {class: 'ac-toolbar'},
      sourceForm,
      h('div', {class: 'ac-refresh'},
        refreshButton,
        h('label', {class: 'ac-check', for: uid + '-auto'}, autoRefresh,
          h('span', {text: 'Refresh every ' + plural(Math.round(pollMs / 1000), 'second', 'seconds') + ' while this tab is visible'}))),
      refreshed);

    const queueHeading = h('h2', {id: uid + '-queue-h', tabindex: '-1', text: 'Waiting for you'});
    const queueCount = h('p', {class: 'ac-count'});
    const queueAlert = h('div', {class: 'ac-alert', role: 'alert', hidden: true});
    const queueNote = h('p', {class: 'ac-note', hidden: true});
    const queueListNode = h('ol', {class: 'ac-list'});
    const queueSection = h('section', {class: 'ac-queue', 'aria-labelledby': uid + '-queue-h'},
      queueHeading, queueCount, queueAlert, queueNote, queueListNode);

    const detailAlert = h('div', {class: 'ac-alert', role: 'alert', hidden: true});
    const detailSection = h('section', {class: 'ac-detail', 'aria-label': 'Selected request'});
    const layout = h('div', {class: 'ac-layout'}, queueSection, detailSection);

    const grantsHeading = h('h2', {id: uid + '-grants-h', tabindex: '-1', text: 'Grants in force'});
    const grantsCount = h('p', {class: 'ac-count'});
    const grantsAlert = h('div', {class: 'ac-alert', role: 'alert', hidden: true});
    const grantsOutcome = h('p', {class: 'ac-outcome ac-outcome-info', hidden: true});
    const grantsNoRevoke = h('p', {class: 'ac-note ac-no-decision', hidden: true,
      text: messageFor(403, 'a grant must be revoked by a non-delegated identity', 'revoke', null).message});
    const grantsListNode = h('ul', {class: 'ac-grants-list'});
    const grantsSection = h('section', {class: 'ac-grants', 'aria-labelledby': uid + '-grants-h', hidden: true},
      grantsHeading,
      h('p', {class: 'ac-hint', text: 'A grant lets one caller repeat one tool on the same resources until its time or its uses run out. '
        + 'These are the grants for the sources you approve.'}),
      grantsCount, grantsAlert, grantsOutcome, grantsNoRevoke, grantsListNode);

    const work = h('section', {class: 'ac-work', 'aria-label': 'Approvals', hidden: true},
      tabs, delegatedNote, toolbar, layout, grantsSection);

    /* confirmation dialog */
    const dialogTitle = h('h2', {id: uid + '-dialog-h'});
    const dialogSentence = h('p', {class: 'ac-dialog-sentence', id: uid + '-dialog-s'});
    const dialogLines = h('div', {class: 'ac-dialog-lines'});
    const dialogCancel = h('button', {type: 'button', class: 'ac-button', text: 'Cancel'});
    const dialogConfirm = h('button', {type: 'button', class: 'ac-button ac-button-primary'});
    const dialog = h('dialog', {class: 'ac-dialog', tabindex: '-1', 'aria-labelledby': uid + '-dialog-h', 'aria-describedby': uid + '-dialog-s'},
      dialogTitle, dialogSentence, dialogLines,
      h('div', {class: 'ac-dialog-actions'}, dialogCancel, dialogConfirm));

    const main = h('main', {id: uid + '-main', class: 'ac-main', tabindex: '-1'}, connectSection, work);
    const app = h('div', {class: 'ac-app'},
      h('a', {class: 'ac-skip', href: '#' + uid + '-main', text: 'Skip to main content'}),
      header, demoBanner, main, dialog, live);
    root.replaceChildren(app);

    /* ---------- small helpers ---------- */

    function gatewayNow() {
      return clock() + state.clockOffsetMs;
    }

    function announce(message) {
      live.textContent = '';
      live.textContent = message;
    }

    function clearAlert(node) {
      node.replaceChildren();
      node.hidden = true;
    }

    function showAlert(node, message, detail) {
      node.replaceChildren(h('p', {class: 'ac-alert-message', text: message}));
      if (detail) {
        node.appendChild(h('p', {class: 'ac-alert-detail'}, 'The gateway said: ', h('code', {text: detail})));
      }
      node.hidden = false;
    }

    function setBusy(busy) {
      state.busy = busy;
      app.classList.toggle('is-busy', busy);
    }

    /**
     * Keeps the difference between the gateway's clock and this computer's. serverTime of a list
     * or read answer is used when there is one. The Date header counts only until the first
     * serverTime was seen, and without either the countdown runs on the local clock.
     */
    function noteClock(res) {
      const exact = res.clockSource === 'serverTime';
      if (res.serverTimeMs !== null && (exact || !state.clockFromBody)) {
        const offset = res.serverTimeMs - clock();
        /* A small difference is the time the answer took. The Date header has one second of resolution. */
        state.clockOffsetMs = Math.abs(offset) > (exact ? 1000 : 2000) ? offset : 0;
        state.clockFromBody = state.clockFromBody || exact;
      }
      if (res.status === 429 && res.retryAfter !== null) {
        state.pollNotBefore = clock() + res.retryAfter * 1000;
      }
    }

    function writeFragment() {
      if (!win.history || typeof win.history.replaceState !== 'function') {
        return;
      }
      const wanted = buildFragment({
        demo: state.demo ? (fragment.demo || 'queue') : null,
        requestId: state.selected ? state.selected.id : state.pendingLink,
        source: state.source,
        intent: state.selected || state.pendingLink ? state.pendingIntent : ''
      });
      if (win.location.hash !== wanted) {
        try {
          win.history.replaceState(null, '', win.location.pathname + win.location.search + wanted);
        } catch (e) {
          /* A sandboxed page may refuse; the address bar then keeps what it had. */
        }
      }
    }

    function classBadge(vm) {
      const kind = vm.destructive ? 'destructive' : vm.toolClass === 'MUTATE' ? 'mutate' : vm.toolClass === 'READ' ? 'read' : 'unknown';
      return h('span', {class: 'ac-class ac-class-' + kind, text: vm.toolClass !== '' ? visible(vm.toolClass) : 'CLASS NOT STATED'});
    }

    function countdown(expiresAtMs, prefix) {
      const node = h('span', {class: 'ac-countdown', role: 'timer', 'aria-live': 'off',
        'data-expires-at': expiresAtMs === null ? '' : String(expiresAtMs), 'data-prefix': prefix || ''});
      paintCountdown(node);
      return node;
    }

    function paintCountdown(node) {
      const raw = node.getAttribute('data-expires-at');
      const prefix = node.getAttribute('data-prefix') || '';
      if (raw === '') {
        node.textContent = prefix + 'unknown';
        return;
      }
      const left = formatCountdown(Number(raw) - gatewayNow());
      node.textContent = left.expired ? left.text : prefix + left.text;
      node.classList.toggle('is-urgent', left.urgent);
      node.classList.toggle('is-expired', left.expired);
    }

    /** The resources of a request or a grant. A name the gateway looked up carries a label. */
    function resourceList(vm) {
      if (vm.resources.length === 0) {
        return h('p', {class: 'ac-none', text: 'This call names no resource.'});
      }
      const resolved = vm.resolved || [];
      const list = h('ul', {class: 'ac-resources'});
      vm.resources.forEach(function (r) {
        list.appendChild(h('li', null, h('code', {text: visible(r)}),
          resolved.indexOf(r) >= 0 ? h('span', {class: 'ac-looked-up', text: LOOKED_UP}) : null));
      });
      if (resolved.length === 0) {
        return list;
      }
      return h('div', {class: 'ac-resources-box'}, list,
        h('p', {class: 'ac-hint', text: 'The caller did not type a name marked "' + LOOKED_UP
          + '". The gateway read it from the backend for this call.'}));
    }

    /** With a caller who approves only some sources, the filter offers those and no other. */
    function paintSourceFilter() {
      const who = state.who;
      const limited = Boolean(who && who.limited);
      sourceInput.hidden = limited;
      sourceSelect.hidden = !limited;
      sourceLabel.setAttribute('for', limited ? sourceSelect.id : sourceInput.id);
      sourceSelect.replaceChildren();
      if (limited) {
        sourceSelect.appendChild(h('option', {value: '', text: 'every source you approve'}));
        who.sources.forEach(function (id) {
          sourceSelect.appendChild(h('option', {value: id, text: visible(id)}));
        });
        sourceSelect.value = state.source;
      } else {
        sourceInput.value = state.source;
      }
    }

    /* ---------- connect and sign out ---------- */

    function paintUrlAdvice() {
      const target = parseAdminBase(urlInput.value);
      httpWarning.hidden = !(target.ok && target.warnPlainHttp);
      if (httpWarning.hidden) {
        httpAck.checked = false;
      }
      const differs = target.ok && configured.ok && target.origin !== configured.origin;
      originNote.hidden = !differs;
      originNote.textContent = differs
        ? 'This page is set up for ' + configured.origin + '. If its Content-Security-Policy names only that gateway, '
          + 'the browser will block another address.'
        : '';
    }

    async function onConnect(event) {
      event.preventDefault();
      if (state.busy) {
        return;
      }
      clearAlert(connectAlert);
      const target = parseAdminBase(urlInput.value);
      if (!target.ok) {
        showAlert(connectAlert, target.error);
        urlInput.focus();
        return;
      }
      if (target.warnPlainHttp && !httpAck.checked) {
        showAlert(connectAlert, 'Use an https address, or tick the box to send your token over plain http.');
        httpAck.focus();
        return;
      }
      const check = checkToken(tokenInput.value);
      tokenInput.value = '';   /* from here on the token is in one variable only */
      if (!check.ok) {
        showAlert(connectAlert, check.error);
        tokenInput.focus();
        return;
      }
      token = check.token;
      client = createClient({base: target.base, fetch: opts.fetch, getToken: function () { return token; }, timeoutMs: opts.timeoutMs});
      cspBlocked = false;
      setBusy(true);
      connectButton.textContent = 'Connecting...';
      const mine = session;
      /*
       * First, who the caller is. A gateway without the route answers 404 and the console then
       * works without the name. An answer that would stop the list too (no answer, a refused
       * credential, a refused route, too many requests) stops here.
       */
      let who = null;
      let sourceDropped = false;
      let res = await client.call('GET', paths.whoami());
      if (mine === session && (res.ok || [0, 401, 403, 429].indexOf(res.status) < 0)) {
        who = res.ok ? whoViewModel(res.body) : null;
        state.source = fragment.source;
        if (who && who.limited && state.source !== '' && who.sources.indexOf(state.source) < 0) {
          state.source = '';
          sourceDropped = true;
        }
        res = await client.call('GET', paths.queue(state.source));
      }
      connectButton.textContent = 'Connect';
      setBusy(false);
      if (mine !== session) {
        return;
      }
      if (!res.ok) {
        token = '';
        client = null;
        if (res.status === 0) {
          await new Promise(function (resolve) { win.setTimeout(resolve, 50); });
        }
        const mapped = messageFor(res.status, res.error, 'connect', res.retryAfter);
        const message = res.status === 0 && cspBlocked
          ? 'This page is not allowed to contact that address. Its Content-Security-Policy names another gateway. '
            + 'Ask whoever hosts this page to set the gateway address.'
          : res.status === 401 ? mapped.message + ' The gateway did not accept this token.' : mapped.message;
        showAlert(connectAlert, message, mapped.detail);
        tokenInput.focus();
        return;
      }
      state.who = who;
      noteClock(res);
      enterWorkspace(target.origin);
      if (sourceDropped) {
        sourceError.textContent = 'The link named a source you do not approve. The queue shows the sources you approve.';
        sourceError.hidden = false;
        writeFragment();
      }
      applyQueue(res.body, true);
      queueHeading.focus();
      if (state.pendingLink) {
        const id = state.pendingLink;
        state.pendingLink = '';
        openRequest(id, null);
      }
    }

    /** After a deep link with intent=approve|decline, focus that button; never auto-submit. */
    function applyPendingIntent() {
      const intent = state.pendingIntent;
      if (!intent || !state.selected) {
        return;
      }
      const button = detailSection.querySelector(
        intent === 'decline' ? '.ac-button-decline' : '.ac-button-approve');
      if (button && !button.disabled) {
        button.focus();
      }
      state.pendingIntent = '';
      writeFragment();
    }

    function enterWorkspace(origin) {
      connectSection.hidden = true;
      work.hidden = false;
      sessionBox.hidden = false;
      const who = state.who;
      whoText.textContent = who ? (state.demo ? 'Sample approver: ' : 'Signed in as ') + who.words : '';
      whoText.hidden = !who;
      sessionText.textContent = state.demo ? 'Demo mode' : 'Connected to ' + origin;
      signOutButton.textContent = state.demo ? 'Leave the demo' : 'Sign out';
      demoBanner.hidden = !state.demo;
      delegatedNote.hidden = !(who && who.delegated);
      grantsNoRevoke.hidden = !(who && who.delegated);
      paintSourceFilter();
      showView('queue');
      startTimers();
    }

    function stopTimers() {
      if (pollTimer !== null) {
        win.clearInterval(pollTimer);
        pollTimer = null;
      }
      if (tickTimer !== null) {
        win.clearInterval(tickTimer);
        tickTimer = null;
      }
    }

    function startTimers() {
      stopTimers();
      tickTimer = win.setInterval(tick, 1000);
      if (!doc.hidden) {
        pollTimer = win.setInterval(poll, pollMs);
      }
    }

    /** Forgets the token and everything that was read with it, and shows the connect form. */
    function signOut(message) {
      token = '';
      client = null;
      session++;
      stopTimers();
      closeDialog();
      const wasDemo = state.demo;
      state.demo = false;
      state.view = 'queue';
      state.source = '';
      state.queue = queueViewModel(null);
      state.grants = grantsViewModel(null);
      state.selected = null;
      state.outcome = null;
      state.notice = '';
      state.busy = false;
      state.who = null;
      state.approvedHere = [];
      state.pendingLink = '';
      state.clockOffsetMs = 0;
      state.clockFromBody = false;
      state.pollNotBefore = 0;
      queueListNode.replaceChildren();
      grantsListNode.replaceChildren();
      detailSection.replaceChildren();
      sourceList.replaceChildren();
      [queueAlert, grantsAlert, detailAlert, connectAlert].forEach(clearAlert);
      queueCount.textContent = '';
      grantsCount.textContent = '';
      refreshed.textContent = '';
      sessionText.textContent = '';
      whoText.textContent = '';
      whoText.hidden = true;
      delegatedNote.hidden = true;
      grantsNoRevoke.hidden = true;
      queueNote.textContent = '';
      queueNote.hidden = true;
      grantsOutcome.textContent = '';
      grantsOutcome.hidden = true;
      paintSourceFilter();
      sourceError.textContent = '';
      sourceError.hidden = true;
      queueTab.textContent = 'Queue';
      live.textContent = '';
      tokenInput.value = '';
      app.classList.remove('is-busy');
      layout.classList.remove('has-selection');
      work.classList.remove('has-selection');
      work.hidden = true;
      sessionBox.hidden = true;
      demoBanner.hidden = true;
      connectSection.hidden = false;
      if (wasDemo) {
        fragment.demo = null;
      }
      writeFragment();
      if (message) {
        showAlert(connectAlert, message);
        announce(message);
      }
    }

    /** Shows a refused call. A 401 ends the session. */
    function handleError(res, context, alertNode) {
      noteClock(res);
      const mapped = messageFor(res.status, res.error, context, res.retryAfter);
      if (mapped.signOut) {
        signOut(mapped.message);
        (urlInput.value === '' ? urlInput : tokenInput).focus();
        return mapped;
      }
      showAlert(alertNode, mapped.message, mapped.detail);
      return mapped;
    }

    /* ---------- queue ---------- */

    function showView(view) {
      state.view = view;
      const queue = view === 'queue';
      layout.hidden = !queue;
      grantsSection.hidden = queue;
      work.classList.toggle('has-selection', queue && Boolean(state.selected));
      if (queue) {
        queueTab.setAttribute('aria-current', 'page');
        grantsTab.removeAttribute('aria-current');
      } else {
        grantsTab.setAttribute('aria-current', 'page');
        queueTab.removeAttribute('aria-current');
      }
    }

    function paintRefreshed() {
      refreshed.textContent = state.loadedAt ? 'Last refreshed at ' + formatClock(new Date(state.loadedAt).toISOString(), timeZone) + '.' : '';
    }

    function queueItem(vm) {
      const button = h('button', {type: 'button', class: 'ac-item' + (vm.destructive ? ' is-destructive' : ''),
        'data-request': vm.id, 'aria-current': state.selected && state.selected.id === vm.id ? 'true' : null},
        h('span', {class: 'ac-item-top'}, classBadge(vm), h('span', {class: 'ac-tool', text: visible(vm.tool)})),
        h('span', {class: 'ac-item-resources', text: vm.resources.length
          ? vm.resources.map(function (r) { return resourceWords(vm, r, true); }).join(', ') : 'No resource named'}),
        h('span', {class: 'ac-item-meta'},
          h('span', {text: vm.requesterWords.charAt(0).toUpperCase() + vm.requesterWords.slice(1)}),
          vm.quorum ? h('span', {text: vm.quorum.count + ' of ' + vm.quorum.needed + ' approvals'}) : null,
          countdown(vm.expiresAtMs, 'Expires in ')));
      button.addEventListener('click', function () { openRequest(vm.id, button); });
      return h('li', null, button);
    }

    function renderQueue() {
      const q = state.queue;
      const active = doc.activeElement;
      const focused = active && queueListNode.contains(active) ? active.getAttribute('data-request') : '';
      queueListNode.replaceChildren();
      q.items.forEach(function (vm) { queueListNode.appendChild(queueItem(vm)); });
      queueCount.textContent = queueSummary(q, state.source);
      queueCount.classList.toggle('is-empty', q.count === 0);
      queueTab.textContent = 'Queue (' + q.count + ')';
      const notes = [];
      if (q.truncated) {
        notes.push('More requests are waiting than are shown. Decide some and refresh.');
      }
      if (q.skipped > 0) {
        notes.push(plural(q.skipped, 'entry was', 'entries were') + ' left out because the console could not read them.');
      }
      queueNote.textContent = notes.join(' ');
      queueNote.hidden = notes.length === 0;
      paintRefreshed();
      if (focused) {
        const again = queueListNode.querySelector('[data-request="' + focused + '"]');
        if (again) {
          again.focus();
        }
      }
    }

    function applyQueue(body, manual) {
      const before = state.queue.count;
      state.queue = queueViewModel(body);
      state.loadedAt = clock();
      if (!state.source) {
        sourceList.replaceChildren();
        state.queue.sources.forEach(function (s) {
          sourceList.appendChild(h('option', {value: s}));
        });
      }
      clearAlert(queueAlert);
      renderQueue();
      if (manual || before !== state.queue.count) {
        announce(queueSummary(state.queue, state.source));
      }
      followSelection();
    }

    /** Keeps the open request in step with the queue without changing which request is open. */
    function followSelection() {
      const shown = state.selected;
      if (!shown || shown.status !== 'PENDING') {
        return;
      }
      const inList = state.queue.items.filter(function (vm) { return vm.id === shown.id; })[0];
      if (inList) {
        const changed = inList.fingerprint !== shown.fingerprint;
        const votes = JSON.stringify(inList.quorum) !== JSON.stringify(shown.quorum);
        /* The answer of a decision carries no grantable. The next list brings it back. */
        const grantable = JSON.stringify(inList.grantable) !== JSON.stringify(shown.grantable);
        if (changed || votes || grantable) {
          state.selected = inList;
          if (changed) {
            state.notice = 'This request changed while you were reading it. Read it again before you decide.';
            announce(state.notice);
          }
          renderDetail();
        }
        return;
      }
      if (shown.source !== '' && state.source !== '' && shown.source !== state.source) {
        return;
      }
      rereadSelected('This request is no longer waiting.');
    }

    async function rereadSelected(notice) {
      const shown = state.selected;
      if (!shown || !client) {
        return;
      }
      const mine = session;
      const res = await client.call('GET', paths.request(shown.id));
      if (mine !== session || !state.selected || state.selected.id !== shown.id) {
        return;
      }
      if (!res.ok) {
        const mapped = handleError(res, 'read', detailAlert);
        if (!mapped.signOut && (res.status === 404 || res.status === 410)) {
          state.selected = Object.assign({}, shown, {status: 'GONE'});
          renderDetail();
        }
        return;
      }
      noteClock(res);
      const fresh = requestViewModel(res.body);
      if (fresh.status !== 'PENDING' && notice) {
        state.notice = notice;
        announce(notice);
      }
      state.selected = fresh;
      renderDetail();
      renderQueue();
    }

    async function refreshQueue(manual) {
      if (!client) {
        return;
      }
      const mine = session;
      const call = ++listing;
      refreshButton.setAttribute('aria-busy', 'true');
      const res = await client.call('GET', paths.queue(state.source));
      refreshButton.removeAttribute('aria-busy');
      if (mine !== session || call !== listing) {
        return;
      }
      if (!res.ok) {
        handleError(res, 'list', queueAlert);
        return;
      }
      noteClock(res);
      applyQueue(res.body, manual);
    }

    function refreshCurrent(manual) {
      return state.view === 'grants' ? refreshGrants(manual) : refreshQueue(manual);
    }

    function poll() {
      if (!client || doc.hidden || !autoRefresh.checked || dialog.open || state.busy || clock() < state.pollNotBefore) {
        return;
      }
      refreshCurrent(false);
    }

    function onVisibility() {
      if (!client) {
        return;
      }
      if (doc.hidden) {
        if (pollTimer !== null) {
          win.clearInterval(pollTimer);
          pollTimer = null;
        }
        return;
      }
      if (pollTimer === null) {
        pollTimer = win.setInterval(poll, pollMs);
      }
      if (autoRefresh.checked && clock() - state.loadedAt >= pollMs) {
        poll();
      }
    }

    function tick() {
      const nodes = app.querySelectorAll('[data-expires-at]');
      for (let i = 0; i < nodes.length; i++) {
        paintCountdown(nodes[i]);
      }
      const shown = state.selected;
      if (shown && shown.status === 'PENDING' && shown.expiresAtMs !== null && shown.expiresAtMs <= gatewayNow()
          && detailSection.querySelector('.ac-actions')) {
        renderDetail();
      }
    }

    function onSource(event) {
      event.preventDefault();
      const limited = Boolean(state.who && state.who.limited);
      const field = limited ? sourceSelect : sourceInput;
      let check = checkSource(field.value);
      if (check.ok && limited && check.source !== '' && state.who.sources.indexOf(check.source) < 0) {
        check = {ok: false, error: messageFor(403, 'caller is not an approver for this source', 'list', null).message};
      }
      sourceError.hidden = check.ok;
      sourceError.textContent = check.ok ? '' : check.error;
      if (!check.ok) {
        field.focus();
        return;
      }
      state.source = check.source;
      writeFragment();
      refreshCurrent(true);
    }

    /* ---------- one request ---------- */

    function openRequest(id, opener) {
      if (!REQUEST_ID.test(id)) {
        return;
      }
      const inList = state.queue.items.filter(function (vm) { return vm.id === id; })[0];
      state.outcome = null;
      state.notice = '';
      clearAlert(detailAlert);
      if (state.view !== 'queue') {
        showView('queue');
      }
      if (inList) {
        state.selected = inList;
        renderDetail();
        renderQueue();
        writeFragment();
        focusDetail();
        return;
      }
      state.selected = requestViewModel({id: id, status: 'LOADING'});
      renderDetail();
      writeFragment();
      focusDetail();
      rereadSelected('');
    }

    function focusDetail() {
      const heading = detailSection.querySelector('h2');
      if (heading) {
        heading.focus();
      }
    }

    function closeRequest() {
      const id = state.selected ? state.selected.id : '';
      state.selected = null;
      state.outcome = null;
      state.notice = '';
      state.pendingIntent = '';
      clearAlert(detailAlert);
      renderDetail();
      renderQueue();
      writeFragment();
      const item = id ? queueListNode.querySelector('[data-request="' + id + '"]') : null;
      (item || queueHeading).focus();
    }

    function fact(term, definition) {
      return h('div', {class: 'ac-fact'}, h('dt', {text: term}), h('dd', null, definition));
    }

    function evidenceSection(title, block, absentText, note) {
      const section = h('section', {class: 'ac-evidence'}, h('h3', {text: title}));
      if (!block.present) {
        section.appendChild(h('p', {class: 'ac-none', text: absentText}));
        return section;
      }
      if (note) {
        section.appendChild(note);
      }
      if (block.truncated) {
        section.appendChild(h('p', {class: 'ac-note', text: 'The gateway cut this value short. It is ' + block.bytes
          + ' bytes long and only its beginning is shown.'}));
      }
      /* The block scrolls, so it takes the focus. The role lets a screen reader say its name. */
      section.appendChild(h('pre', {class: 'ac-pre', tabindex: '0', role: 'group', 'aria-label': title, text: block.text}));
      return section;
    }

    function technicalDetails(vm) {
      const rows = [
        ['Approval request id', vm.id],
        ['Asked at', vm.createdAt !== '' ? formatClock(vm.createdAt, timeZone) : ''],
        ['Identity source of the requester', vm.requester.issuer],
        ['Delegation chain', vm.requester.chain.join(', ')],
        ['Trace id', vm.traceId],
        ['Arguments digest', vm.argsDigest],
        ['Binding', vm.binding],
        ['Request state digest', vm.requestStateDigest]
      ].filter(function (row) { return row[1] !== ''; });
      const list = h('dl', {class: 'ac-facts ac-facts-small'});
      rows.forEach(function (row) {
        list.appendChild(fact(row[0], h('code', {text: visible(row[1])})));
      });
      return h('details', {class: 'ac-technical'}, h('summary', {text: 'Technical details'}), list);
    }

    /** The form of a grant, bounded by the limits the request carries in grantable. */
    function grantForm(vm, toggle) {
      const limits = grantLimits(vm.grantable);
      const start = grantFormDefaults(limits);
      const amount = h('input', {id: uid + '-grant-amount', type: 'number', min: '1', max: String(start.maxAmount(start.unit)),
        step: '1', inputmode: 'numeric', value: String(start.amount),
        'aria-describedby': uid + '-grant-hint ' + uid + '-grant-ttl-error'});
      const unit = h('select', {id: uid + '-grant-unit', 'aria-label': 'Unit of time'});
      start.units.forEach(function (name) {
        unit.appendChild(h('option', {value: name, text: name}));
      });
      const uses = h('input', {id: uid + '-grant-uses', type: 'number', min: '1', max: String(limits.maxUses), step: '1',
        inputmode: 'numeric', value: String(start.uses), 'aria-describedby': uid + '-grant-hint ' + uid + '-grant-uses-error'});
      const ttlError = h('p', {class: 'ac-field-error', id: uid + '-grant-ttl-error', role: 'alert', hidden: true});
      const usesError = h('p', {class: 'ac-field-error', id: uid + '-grant-uses-error', role: 'alert', hidden: true});
      const cancel = h('button', {type: 'button', class: 'ac-button', text: 'Cancel'});
      const form = h('form', {class: 'ac-grant-form', method: 'post', novalidate: true, hidden: true},
        h('fieldset', null,
          h('legend', {text: 'Answer with a grant'}),
          h('p', {class: 'ac-hint', id: uid + '-grant-hint', text: 'A grant lets the same caller repeat this tool on exactly these resources. '
            + 'This gateway allows ' + start.words + ' for this request.'}),
          h('div', {class: 'ac-grant-fields'},
            h('div', {class: 'ac-field'},
              h('label', {for: uid + '-grant-amount', text: 'Lasts for'}),
              h('div', {class: 'ac-inline'}, amount, unit),
              ttlError),
            h('div', {class: 'ac-field'},
              h('label', {for: uid + '-grant-uses', text: 'Number of uses'}),
              uses,
              usesError)),
          h('div', {class: 'ac-form-actions'},
            h('button', {type: 'submit', class: 'ac-button ac-button-primary', text: 'Review the grant'}),
            cancel)));
      function showError(field, node, message) {
        node.textContent = message || '';
        node.hidden = !message;
        if (message) {
          field.setAttribute('aria-invalid', 'true');
        } else {
          field.removeAttribute('aria-invalid');
        }
      }
      unit.addEventListener('change', function () {
        amount.setAttribute('max', String(start.maxAmount(unit.value)));
      });
      form.addEventListener('submit', function (event) {
        event.preventDefault();
        const input = validateGrantInput(amount.value, unit.value, uses.value, limits);
        showError(amount, ttlError, input.errors.ttl);
        showError(uses, usesError, input.errors.uses);
        if (!input.ok) {
          (input.errors.ttl ? amount : uses).focus();
          return;
        }
        startDecision('grant', {ttlSeconds: input.ttlSeconds, maxUses: input.maxUses}, form.querySelector('[type="submit"]'));
      });
      cancel.addEventListener('click', function () {
        form.hidden = true;
        toggle.setAttribute('aria-expanded', 'false');
        toggle.focus();
      });
      return form;
    }

    /** Draws the open request. The focus stays in the panel when it was there. */
    function renderDetail() {
      const held = detailSection.contains(doc.activeElement);
      drawDetail();
      if (held && !detailSection.contains(doc.activeElement)) {
        focusDetail();
      }
    }

    function drawDetail() {
      const vm = state.selected;
      detailSection.replaceChildren();
      layout.classList.toggle('has-selection', Boolean(vm));
      work.classList.toggle('has-selection', Boolean(vm) && state.view === 'queue');
      if (!vm) {
        detailSection.appendChild(h('p', {class: 'ac-placeholder', text: 'Select a request to see what would run, on what, and who asked.'}));
        return;
      }
      const back = h('button', {type: 'button', class: 'ac-button ac-back', text: 'Back to the queue'});
      back.addEventListener('click', closeRequest);
      detailSection.appendChild(back);
      if (vm.status === 'LOADING') {
        detailSection.appendChild(h('h2', {tabindex: '-1', text: 'Reading the request'}));
        detailSection.appendChild(detailAlert);
        return;
      }
      if (vm.status === 'GONE' && vm.tool === '') {
        detailSection.appendChild(h('h2', {tabindex: '-1', text: 'Request not available'}));
        detailSection.appendChild(detailAlert);
        return;
      }
      const pending = vm.status === 'PENDING';
      const expired = pending && vm.expiresAtMs !== null && vm.expiresAtMs <= gatewayNow();

      detailSection.appendChild(h('h2', {class: 'ac-detail-title', tabindex: '-1'},
        classBadge(vm), h('span', {class: 'ac-tool', text: visible(vm.tool)})));
      if (vm.destructive) {
        detailSection.appendChild(h('p', {class: 'ac-danger'},
          h('strong', {text: 'DESTRUCTIVE action.'}), ' Read the resources and the preview before you decide.'));
      } else if (!vm.classKnown) {
        detailSection.appendChild(h('p', {class: 'ac-warning', text: 'The console does not know this class of action. Read the request with care.'}));
      }
      if (!pending && vm.status !== 'GONE') {
        const decided = vm.decidedBy !== '' ? ' by ' + visible(vm.decidedBy).split(',').join(', ') : '';
        const at = vm.decidedAt !== '' ? ' at ' + formatClock(vm.decidedAt, timeZone) : '';
        detailSection.appendChild(h('p', {class: 'ac-status', text: 'Status: ' + visible(vm.status) + decided + at + '.'}));
      }
      if (state.notice) {
        detailSection.appendChild(h('p', {class: 'ac-note ac-notice', text: state.notice}));
      }
      if (state.outcome) {
        detailSection.appendChild(h('p', {class: 'ac-outcome ac-outcome-' + state.outcome.tone, text: state.outcome.text}));
      }
      detailSection.appendChild(detailAlert);

      const facts = h('dl', {class: 'ac-facts'});
      facts.appendChild(fact('Asked by', h('span', {text: vm.requesterWords.replace(/^asked by /, '')})));
      facts.appendChild(fact('Source', h('code', {text: vm.source !== '' ? visible(vm.source) : 'not stated'})));
      facts.appendChild(fact('Resources', resourceList(vm)));
      if (pending) {
        facts.appendChild(fact('Expires', h('span', null, countdown(vm.expiresAtMs, 'in '),
          vm.expiresAt !== '' ? ' (' + formatClock(vm.expiresAt, timeZone) + ')' : '')));
      }
      if (vm.quorum) {
        const names = vm.quorum.approvers.map(function (n) { return visible(n); }).join(', ');
        facts.appendChild(fact('Approvals', h('span', {text: vm.quorum.needed + ' different approvers are needed. '
          + (vm.quorum.count === 0 ? 'Nobody has approved yet.' : vm.quorum.count + ' so far: ' + names + '.')})));
      }
      facts.appendChild(fact('Request id of the call', vm.correlationId !== ''
        ? h('code', {text: visible(vm.correlationId)})
        : h('span', {class: 'ac-none', text: 'The call carried no request id.'})));
      detailSection.appendChild(facts);

      detailSection.appendChild(evidenceSection('Arguments', vm.arguments, 'The gateway returned no arguments for this request.', null));
      const previewNote = h('p', {class: 'ac-note'});
      previewNote.textContent = (vm.previewByGateway
        ? 'The gateway ran this dry run when it held the call.' : 'The requester ran this dry run.')
        + (vm.previewReportsError ? ' The dry run reported an error.' : '');
      detailSection.appendChild(evidenceSection('Dry-run preview', vm.preview, 'This request has no dry-run preview.', previewNote));
      if (vm.inputResponses.present) {
        detailSection.appendChild(evidenceSection('Answers that would also reach the backend', vm.inputResponses, '', null));
      }
      detailSection.appendChild(technicalDetails(vm));

      if (!pending) {
        return;
      }
      if (expired) {
        detailSection.appendChild(h('p', {class: 'ac-note', text: messageFor(410, 'approval request has expired', 'decide', null).message}));
        return;
      }
      /*
       * What the gateway would refuse is not offered. The words are those of section 3 of the API
       * document for the refusal the gateway would give. The gateway still decides: a button
       * that is offered can be refused.
       */
      const who = state.who;
      const noDecision = who && who.delegated ? 'approvals must be made by a non-delegated identity'
        : isOwnRequest(who, vm) ? 'separation of duties: a requester cannot approve their own request' : '';
      if (noDecision) {
        detailSection.appendChild(h('p', {class: 'ac-note ac-no-decision', text: messageFor(403, noDecision, 'decide', null).message}));
        return;
      }
      const approved = hasApproved(who, vm) || (!who && state.approvedHere.indexOf(vm.id) >= 0);
      const approve = h('button', {type: 'button', class: 'ac-button ac-button-approve' + (vm.destructive ? ' is-destructive' : ''),
        text: 'Approve', disabled: approved});
      const decline = h('button', {type: 'button', class: 'ac-button ac-button-decline', text: 'Decline'});
      const actions = h('div', {class: 'ac-actions'}, approve, decline);
      approve.addEventListener('click', function () { startDecision('approve', null, approve); });
      decline.addEventListener('click', function () { startDecision('deny', null, decline); });
      detailSection.appendChild(actions);
      if (approved) {
        detailSection.appendChild(h('p', {class: 'ac-note ac-approved-note',
          text: messageFor(409, 'this approver has already approved this request', 'decide', null).message}));
      }
      /* A grant form only when the gateway says the request can be granted. No grantable, no form. */
      const grantable = vm.grantable;
      if (grantable && !grantable.allowed) {
        const words = grantRefusalWords(grantable);
        detailSection.appendChild(h('p', {class: 'ac-note ac-grant-refusal'},
          h('span', {class: 'ac-grant-refusal-message', text: words.message}),
          words.detail ? h('span', {class: 'ac-grant-reason'}, 'The gateway said: ', h('code', {text: words.detail})) : null));
      } else if (grantable) {
        const toggle = h('button', {type: 'button', class: 'ac-button', 'aria-expanded': 'false', text: 'Answer with a grant'});
        const form = grantForm(vm, toggle);
        toggle.addEventListener('click', function () {
          form.hidden = !form.hidden;
          toggle.setAttribute('aria-expanded', form.hidden ? 'false' : 'true');
          if (!form.hidden) {
            form.querySelector('input').focus();
          }
        });
        actions.appendChild(toggle);
        detailSection.appendChild(form);
      }
      applyPendingIntent();
    }

    /* ---------- deciding ---------- */

    /**
     * Reads the request once more, then asks for confirmation. If the request changed or is no
     * longer pending, the approver is shown the current state instead of a confirmation.
     */
    async function startDecision(action, grant, opener) {
      const shown = state.selected;
      if (!shown || !client || state.busy) {
        return;
      }
      clearAlert(detailAlert);
      const mine = session;
      setBusy(true);
      const res = await client.call('GET', paths.request(shown.id));
      if (mine !== session) {
        return;
      }
      setBusy(false);
      if (!state.selected || state.selected.id !== shown.id) {
        return;
      }
      if (!res.ok) {
        handleError(res, 'read', detailAlert);
        return;
      }
      noteClock(res);
      const fresh = requestViewModel(res.body);
      if (fresh.status !== 'PENDING' || fresh.fingerprint !== shown.fingerprint) {
        state.selected = fresh;
        state.notice = fresh.status !== 'PENDING'
          ? 'This request is no longer waiting.'
          : 'This request changed while you were reading it. Read it again before you decide.';
        renderDetail();
        announce(state.notice);
        focusDetail();
        return;
      }
      if (action === 'grant') {
        const limits = fresh.grantable && fresh.grantable.allowed ? grantLimits(fresh.grantable) : null;
        if (!limits || grant.ttlSeconds > limits.maxTtlSeconds || grant.maxUses > limits.maxUses) {
          state.selected = fresh;
          state.notice = 'What this gateway allows for a grant changed while you were reading. Read the request again.';
          renderDetail();
          announce(state.notice);
          focusDetail();
          return;
        }
      }
      openConfirm(confirmationText(action, fresh, grant), opener, function () {
        return decide(action, fresh, grant);
      });
    }

    async function decide(action, vm, grant) {
      const path = action === 'approve' ? paths.approve(vm.id) : action === 'deny' ? paths.deny(vm.id) : paths.grant(vm.id);
      const mine = session;
      const res = await client.call('POST', path, action === 'grant' ? grant : undefined);
      if (mine !== session) {
        return;
      }
      closeDialog();
      if (!state.selected || state.selected.id !== vm.id) {
        return;
      }
      if (!res.ok) {
        const mapped = handleError(res, action === 'grant' ? 'grant' : 'decide', detailAlert);
        if (mapped.signOut) {
          return;
        }
        if (res.status === 404 || res.status === 409 || res.status === 410) {
          refreshQueue(false);
        }
        focusDetail();
        return;
      }
      noteClock(res);
      state.selected = requestViewModel(res.body);
      state.outcome = outcomeMessage(res.body, timeZone);
      state.notice = '';
      if (action === 'approve' && state.approvedHere.indexOf(vm.id) < 0) {
        state.approvedHere.push(vm.id);
      }
      renderDetail();
      announce(state.outcome.text);
      focusDetail();
      refreshQueue(false);
    }

    /* ---------- confirmation dialog ---------- */

    function openConfirm(words, opener, action) {
      dialogTitle.textContent = words.title;
      dialogSentence.textContent = words.sentence;
      dialogLines.replaceChildren();
      words.lines.forEach(function (line, index) {
        dialogLines.appendChild(h('p', {class: words.danger && index === 0 ? 'ac-danger' : null, text: line}));
      });
      dialogConfirm.textContent = words.confirmLabel;
      dialogConfirm.className = 'ac-button ac-button-primary' + (words.danger ? ' is-destructive' : '');
      dialogConfirm.disabled = false;
      dialogCancel.disabled = false;
      confirmAction = action;
      confirmOpener = opener;
      if (typeof dialog.showModal === 'function') {
        dialog.showModal();
      } else {
        dialog.setAttribute('open', '');
      }
      dialogCancel.focus();
    }

    function closeDialog() {
      confirmAction = null;
      if (dialog.open) {
        if (typeof dialog.close === 'function') {
          dialog.close();
        } else {
          dialog.removeAttribute('open');
        }
      }
      /* A closed dialog keeps no text of the request it was about. */
      dialogTitle.textContent = '';
      dialogSentence.textContent = '';
      dialogLines.replaceChildren();
      dialogConfirm.textContent = '';
      if (state.busy) {
        setBusy(false);
      }
    }

    function cancelDialog() {
      if (state.busy) {
        return;
      }
      const opener = confirmOpener;
      closeDialog();
      if (opener && doc.contains(opener)) {
        opener.focus();
      }
    }

    async function onConfirm() {
      const action = confirmAction;
      if (!action || state.busy) {
        return;
      }
      setBusy(true);
      dialogConfirm.disabled = true;
      dialogCancel.disabled = true;
      dialogConfirm.textContent = 'Sending...';
      dialog.focus();   /* a button that is switched off loses the focus: keep it in the dialog */
      await action();
      if (state.busy) {
        setBusy(false);
      }
    }

    /* ---------- grants ---------- */

    function grantItem(vm) {
      /* A delegated identity can never revoke, so it is offered no button. */
      const revoke = state.who && state.who.delegated ? null
        : h('button', {type: 'button', class: 'ac-button ac-button-decline', text: 'Revoke'});
      if (revoke) {
        revoke.addEventListener('click', function () {
          openConfirm(revokeConfirmationText(vm), revoke, function () { return revokeGrant(vm); });
        });
      }
      return h('li', null,
        h('article', {class: 'ac-grant', 'data-grant': vm.id},
          h('h3', {class: 'ac-grant-title'}, classBadge(vm), h('span', {class: 'ac-tool', text: visible(vm.tool)})),
          h('dl', {class: 'ac-facts ac-facts-small'},
            fact('For', h('span', {text: vm.forWords})),
            fact('Resources', resourceList(vm)),
            fact('Source', h('code', {text: visible(vm.source)})),
            fact('Approved by', h('span', {text: vm.approver !== '' ? visible(vm.approver) : 'not stated'})),
            fact('Uses', h('span', {text: vm.usesWords})),
            fact('Ends', h('span', null, countdown(vm.expiresAtMs, 'in '),
              vm.expiresAt !== '' ? ' (' + formatClock(vm.expiresAt, timeZone) + ')' : ''))),
          revoke));
    }

    function renderGrants() {
      const g = state.grants;
      grantsListNode.replaceChildren();
      g.items.forEach(function (vm) { grantsListNode.appendChild(grantItem(vm)); });
      const where = state.source ? ' for source ' + visible(state.source) : '';
      grantsCount.textContent = g.count === 0
        ? 'No grant is in force' + where + '.'
        : plural(g.count, 'grant is', 'grants are') + ' in force' + where + '.';
      grantsCount.classList.toggle('is-empty', g.count === 0);
      paintRefreshed();
    }

    /** Reads the grants in force. With keepAlert, a message that is on the screen stays there. */
    async function refreshGrants(manual, keepAlert) {
      if (!client) {
        return;
      }
      const mine = session;
      const call = ++listing;
      refreshButton.setAttribute('aria-busy', 'true');
      const res = await client.call('GET', paths.grants(state.source));
      refreshButton.removeAttribute('aria-busy');
      if (mine !== session || call !== listing) {
        return;
      }
      if (!res.ok) {
        handleError(res, 'grants', grantsAlert);
        return;
      }
      noteClock(res);
      if (!keepAlert) {
        clearAlert(grantsAlert);
      }
      state.grants = grantsViewModel(res.body);
      state.loadedAt = clock();
      renderGrants();
      if (manual) {
        announce(grantsCount.textContent);
      }
    }

    async function revokeGrant(vm) {
      const mine = session;
      const res = await client.call('POST', paths.revoke(vm.id));
      if (mine !== session) {
        return;
      }
      closeDialog();
      if (!res.ok) {
        const mapped = handleError(res, 'revoke', grantsAlert);
        if (!mapped.signOut) {
          refreshGrants(false, true);
          grantsHeading.focus();
        }
        return;
      }
      const answer = grantViewModel(res.body);
      grantsOutcome.textContent = 'Grant revoked' + (answer.revokedBy !== '' ? ' by ' + visible(answer.revokedBy) : '')
        + '. ' + answer.forWords + ' can no longer repeat ' + visible(answer.tool) + ' without a new request.';
      grantsOutcome.hidden = false;
      announce(grantsOutcome.textContent);
      grantsHeading.focus();
      refreshGrants(false);
    }

    function openGrants() {
      showView('grants');
      grantsOutcome.hidden = true;
      clearAlert(grantsAlert);
      renderGrants();
      grantsHeading.focus();
      refreshGrants(true);
    }

    function openQueue() {
      showView('queue');
      queueHeading.focus();
      refreshQueue(true);
    }

    /* ---------- demo mode ---------- */

    async function startDemo(kit, scene) {
      state.demo = true;
      token = 'demo-mode-no-credential';
      client = createClient({
        base: kit.base,
        fetch: kit.createTransport(kit.sampleData(clock(), scene), {now: clock}),
        getToken: function () { return token; }
      });
      const me = await client.call('GET', paths.whoami());
      state.who = me.ok ? whoViewModel(me.body) : null;
      const res = await client.call('GET', paths.queue(''));
      noteClock(res);
      enterWorkspace('');
      applyQueue(res.body, false);
      const first = function (destructive) {
        return state.queue.items.filter(function (vm) { return vm.destructive === destructive; })[0];
      };
      if (!first(false) || !first(true)) {
        return;
      }
      if (scene === 'request' || scene === 'grant' || scene === 'delegated') {
        const delegated = state.queue.items.filter(function (vm) { return !vm.destructive && vm.requester.delegated; })[0];
        openRequest((delegated || first(false)).id, null);
        const toggle = detailSection.querySelector('[aria-expanded]');
        if (scene === 'grant' && toggle) {
          toggle.click();
        }
      } else if (scene === 'destructive' || scene === 'confirm' || scene === 'outcome') {
        const vm = first(true);
        openRequest(vm.id, null);
        if (scene !== 'destructive') {
          await startDecision('approve', null, null);
        }
        if (scene === 'outcome') {
          await onConfirm();
        }
      } else if (scene === 'grants') {
        openGrants();
      }
    }

    /* ---------- wiring ---------- */

    connectForm.addEventListener('submit', onConnect);
    urlInput.addEventListener('input', paintUrlAdvice);
    sourceForm.addEventListener('submit', onSource);
    refreshButton.addEventListener('click', function () { refreshCurrent(true); });
    queueTab.addEventListener('click', openQueue);
    grantsTab.addEventListener('click', openGrants);
    signOutButton.addEventListener('click', function () {
      signOut('');
      urlInput.focus();
    });
    dialogCancel.addEventListener('click', cancelDialog);
    dialogConfirm.addEventListener('click', onConfirm);
    dialog.addEventListener('cancel', function (event) {
      event.preventDefault();
      cancelDialog();
    });
    /* Tab stays in the open confirmation: from the last button it goes to the first, and back. */
    dialog.addEventListener('keydown', function (event) {
      if (event.key !== 'Tab') {
        return;
      }
      const stops = [dialogCancel, dialogConfirm].filter(function (b) { return !b.disabled; });
      const at = stops.indexOf(doc.activeElement);
      if (stops.length === 0) {
        event.preventDefault();
      } else if (at < 0 || (event.shiftKey ? at === 0 : at === stops.length - 1)) {
        event.preventDefault();
        stops[at < 0 || !event.shiftKey ? 0 : stops.length - 1].focus();
      }
    });
    const onPolicy = function (event) {
      if (String(event.effectiveDirective || event.violatedDirective || '').indexOf('connect-src') === 0) {
        cspBlocked = true;
      }
    };
    const onLeave = function () { signOut(''); };
    doc.addEventListener('visibilitychange', onVisibility);
    doc.addEventListener('securitypolicyviolation', onPolicy);
    win.addEventListener('pagehide', onLeave);

    paintUrlAdvice();
    renderDetail();
    let ready = Promise.resolve();
    if (fragment.demo && opts.demo) {
      ready = startDemo(opts.demo, fragment.demo);
    }
    if (fragment.ignored) {
      /* The address had something the console does not use. Remove it: it may be a secret. */
      writeFragment();
    }

    return {
      /** Resolves when the first screen is drawn. */
      ready: ready,
      /** True while a token is held. For tests: the token itself is never returned. */
      hasToken: function () { return token !== ''; },
      isDemo: function () { return state.demo; },
      signOut: function () { signOut(''); },
      destroy: function () {
        signOut('');
        doc.removeEventListener('visibilitychange', onVisibility);
        doc.removeEventListener('securitypolicyviolation', onPolicy);
        win.removeEventListener('pagehide', onLeave);
        root.replaceChildren();
      }
    };
  }

  /** Starts the console on a page that has an element with the id aegis-console. */
  function autostart(doc) {
    const root = doc.getElementById('aegis-console');
    if (!root) {
      return null;
    }
    const win = doc.defaultView;
    const meta = doc.querySelector('meta[name="aegis-admin-base"]');
    return mount(root, {
      adminBase: meta ? meta.getAttribute('content') : '',
      fetch: function (url, init) { return win.fetch(url, init); },
      demo: win.AegisConsoleDemo || null
    });
  }

  return {
    /* Part 1 */
    REQUEST_ID: REQUEST_ID,
    GRANT_ID: GRANT_ID,
    GRANT_HARD_MAX_SECONDS: GRANT_HARD_MAX_SECONDS,
    GRANT_HARD_MAX_USES: GRANT_HARD_MAX_USES,
    LISTED_MESSAGES: LISTED,
    LOOKED_UP: LOOKED_UP,
    visible: visible,
    prettyJson: prettyJson,
    listInWords: listInWords,
    parseTime: parseTime,
    formatClock: formatClock,
    formatCountdown: formatCountdown,
    durationWords: durationWords,
    isLoopbackHost: isLoopbackHost,
    parseAdminBase: parseAdminBase,
    checkToken: checkToken,
    checkSource: checkSource,
    parseFragment: parseFragment,
    buildFragment: buildFragment,
    paths: paths,
    messageFor: messageFor,
    requestViewModel: requestViewModel,
    queueViewModel: queueViewModel,
    queueSummary: queueSummary,
    grantViewModel: grantViewModel,
    grantsViewModel: grantsViewModel,
    confirmationText: confirmationText,
    revokeConfirmationText: revokeConfirmationText,
    outcomeMessage: outcomeMessage,
    identityKey: identityKey,
    whoViewModel: whoViewModel,
    isOwnRequest: isOwnRequest,
    hasApproved: hasApproved,
    grantRefusalWords: grantRefusalWords,
    grantLimits: grantLimits,
    grantFormDefaults: grantFormDefaults,
    validateGrantInput: validateGrantInput,
    /* Part 2 */
    createClient: createClient,
    /* Part 3 */
    mount: mount,
    autostart: autostart
  };
});
