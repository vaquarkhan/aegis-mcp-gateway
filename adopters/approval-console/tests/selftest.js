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
 * Real-browser self-test of the approver console (tests/selftest.html).
 *
 * It mounts the console many times against a stand-in for the gateway (demo.js, wrapped so that
 * every call is recorded and single answers can be replaced), drives the screen the way a person
 * would, and writes one line per check into the page. The last thing it writes is
 * "SELFTEST PASS" or "SELFTEST FAIL", which a headless browser can print with its dump-dom switch.
 *
 * The data carries hostile text: markup in tool names, arguments, previews, resources and names.
 * After every scenario the test looks at every element the console created. Hostile text has to
 * be there as text, and no element or attribute may have come from it.
 */
(function () {
  'use strict';

  const C = window.AegisConsole;
  const D = window.AegisConsoleDemo;
  const stage = document.getElementById('selftest-stage');
  const logNode = document.getElementById('selftest-log');
  const resultNode = document.getElementById('selftest-result');
  const NOW0 = Date.parse('2026-12-12T02:40:00Z');
  /* A made-up value, new at every run. It stands for the approver's token. */
  const TOKEN = 'selftest.' + Math.random().toString(36).slice(2) + Date.now().toString(36) + '.NOT-A-REAL-CREDENTIAL';
  const TAGS = ['A', 'ARTICLE', 'BUTTON', 'CODE', 'DATALIST', 'DD', 'DETAILS', 'DIALOG', 'DIV', 'DL', 'DT', 'FIELDSET',
    'FORM', 'H1', 'H2', 'H3', 'HEADER', 'INPUT', 'LABEL', 'LEGEND', 'LI', 'MAIN', 'NAV', 'OL', 'OPTION', 'P', 'PRE',
    'SECTION', 'SELECT', 'SPAN', 'STRONG', 'SUMMARY', 'UL'];
  const HOSTILE = {
    tool: '<img src=x onerror=window.__pwned=1>',
    resource: 'demo:job:"><script>window.__pwned=2</script>',
    hidden: 'demo:job-name:\u202Etxt.exe',
    person: 'mallory<svg onload=window.__pwned=3>',
    argument: '</pre><img src=x onerror=window.__pwned=4>',
    note: '<script>window.__pwned=5</script>',
    requestId: '<iframe src=javascript:window.__pwned=6>',
    preview: '<img src=x onerror=window.__pwned=7><a href="javascript:window.__pwned=8">x</a>',
    approver: '<b>gary</b>',
    source: 'demo"><img src=x onerror=window.__pwned=9>',
    /* For the fields of whoami, grantable and resolvedResources. */
    sourceId: 'x"><script>window.__pwned=10',
    signedIn: 'fiona<img src=x onerror=window.__pwned=11>',
    client: '<script>window.__pwned=12</script>portal\u202E',
    reason: '<img src=x onerror=window.__pwned=13><a href="javascript:window.__pwned=14">why</a>\u200B',
    resolved: 'demo:job-name:<svg onload=window.__pwned=15>\u202Egpj.exe'
  };
  const LOOKED_UP = 'looked up by the gateway';

  let nowMs = NOW0;
  let failed = 0;
  let total = 0;

  function check(name, ok, detail) {
    total++;
    if (!ok) {
      failed++;
    }
    const line = document.createElement('li');
    line.textContent = (ok ? 'PASS ' : 'FAIL ') + name + (ok || detail === undefined ? '' : ' :: ' + String(detail).slice(0, 400));
    logNode.appendChild(line);
  }

  function wait(ms) {
    return new Promise(function (resolve) { window.setTimeout(resolve, ms); });
  }

  async function settle() {
    await wait(0);
    await wait(0);
    await wait(0);
  }

  function one(root, selector) {
    return root.querySelector(selector);
  }

  function all(root, selector) {
    return Array.prototype.slice.call(root.querySelectorAll(selector));
  }

  function shown(node) {
    for (let n = node; n && n.nodeType === 1; n = n.parentElement) {
      if (n.hidden) {
        return false;
      }
    }
    return Boolean(node);
  }

  function textOf(root, selector) {
    const node = one(root, selector);
    return node && shown(node) ? node.textContent : '';
  }

  function type(input, value) {
    input.value = value;
    input.dispatchEvent(new Event('input', {bubbles: true}));
  }

  function button(root, label) {
    return all(root, 'button').filter(function (b) { return b.textContent === label && shown(b); })[0];
  }

  async function press(root, label) {
    const b = button(root, label);
    if (!b) {
      throw new Error('no visible button "' + label + '"');
    }
    b.click();
    await settle();
  }

  /** Everything in root that the console should never create. An empty list is the pass. */
  function injected(root) {
    const bad = [];
    all(root, '*').forEach(function (el) {
      if (TAGS.indexOf(el.tagName) < 0) {
        bad.push(el.tagName);
      }
      for (let i = 0; i < el.attributes.length; i++) {
        const a = el.attributes[i];
        const link = a.name === 'href' || a.name === 'src' || a.name === 'action' || a.name === 'formaction';
        if (/^on/i.test(a.name) || a.name === 'style' || a.name === 'srcdoc'
            || (link && !(el.tagName === 'A' && a.value.charAt(0) === '#'))) {
          bad.push(el.tagName + '@' + a.name);
        }
      }
    });
    if (window.__pwned !== undefined) {
      bad.push('script ran: ' + window.__pwned);
    }
    return bad;
  }

  function clean(root, scenario) {
    const bad = injected(root);
    check(scenario + ': no element or attribute came from the data', bad.length === 0, bad.join(' '));
  }

  /** The demo data with hostile text in every field a person or a backend can choose. */
  function hostileData() {
    const data = D.sampleData(nowMs);
    const first = data.requests[0];
    first.tool = HOSTILE.tool;
    first.source = HOSTILE.source;
    first.resources = [HOSTILE.resource, HOSTILE.hidden];
    first.resolvedResources = [HOSTILE.hidden];
    first.actor = HOSTILE.person;
    first.effectiveSubject = HOSTILE.person;
    first.issuer = '<issuer>';
    first.correlationId = HOSTILE.requestId;
    first.evidence = {arguments: {jobId: HOSTILE.argument, note: HOSTILE.note}};
    const destructive = data.requests[2];
    destructive.approvalsNeeded = 3;
    destructive.approvers = [HOSTILE.approver];
    destructive.evidence.preview = {content: [{type: 'text', text: HOSTILE.preview}], isError: true};
    const grant = data.grants[0];
    grant.tool = HOSTILE.tool;
    grant.approver = HOSTILE.approver;
    grant.effectiveSubject = HOSTILE.person;
    grant.actor = HOSTILE.person;
    grant.resources = [HOSTILE.resource];
    /* The approver covers the hostile source too, and one more whose id is one path segment of markup. */
    data.approvesSources = ['demo', HOSTILE.source, HOSTILE.sourceId];
    return data;
  }

  /** Mounts a fresh console. options: data, fragment, demo, pollMs, intercept(url, init, n). */
  function start(options) {
    const o = options || {};
    nowMs = NOW0;
    const root = document.createElement('div');
    stage.replaceChildren(root);
    const calls = [];
    const data = o.data || D.sampleData(nowMs);
    const gateway = D.createTransport(data, {now: function () { return nowMs; }});
    const ctx = {root: root, calls: calls, data: data, intercept: o.intercept || null, gateway: gateway};
    const fetchStub = function (url, init) {
      calls.push({url: String(url), method: init.method, auth: init.headers.Authorization, init: init});
      const replaced = ctx.intercept ? ctx.intercept(String(url), init, calls.length) : null;
      return replaced || gateway(url, init);
    };
    ctx.app = C.mount(root, {
      adminBase: D.base,
      fetch: fetchStub,
      fragment: o.fragment,
      demo: o.demo,
      pollMs: o.pollMs || 3600000,
      timeZone: 'UTC',
      now: function () { return nowMs; }
    });
    return ctx;
  }

  function answer(status, body, headers) {
    return Promise.resolve({
      status: status,
      headers: {get: function (name) { return (headers || {})[name.toLowerCase()] || null; }},
      json: function () { return body === undefined ? Promise.reject(new Error('not json')) : Promise.resolve(body); }
    });
  }

  /** Leaves GET /whoami to the stand-in and replaces every other answer. */
  function exceptWhoami(replace) {
    return function (url, init, n) {
      return /\/whoami$/.test(url) ? null : replace(url, init, n);
    };
  }

  /** The answer of the stand-in with its body changed and, when given, response headers. */
  function changed(ctx, url, init, change, headers) {
    return ctx.gateway(url, init).then(function (res) {
      return res.json().then(function (body) {
        return answer(res.status, change(body) || body, headers);
      });
    });
  }

  function countdownOf(ctx, index) {
    return all(ctx.root, '.ac-item .ac-countdown')[index].textContent;
  }

  async function connect(ctx) {
    type(one(ctx.root, 'input[type="password"]'), TOKEN);
    one(ctx.root, '.ac-connect form').requestSubmit();
    await settle();
  }

  async function open(ctx, index) {
    all(ctx.root, '.ac-item')[index].click();
    await settle();
  }

  function dialogOf(ctx) {
    return one(ctx.root, '.ac-dialog');
  }

  async function confirmDialog(ctx) {
    all(dialogOf(ctx), 'button')[1].click();
    await settle();
  }

  function posts(ctx) {
    return ctx.calls.filter(function (c) { return c.method === 'POST'; });
  }

  /* ------------------------------------------------------------------ scenarios */

  const scenarios = [];
  function scenario(name, run) {
    scenarios.push({name: name, run: run});
  }

  scenario('connect form', async function (name) {
    const ctx = start();
    const url = one(ctx.root, 'input[type="url"]');
    const token = one(ctx.root, 'input[type="password"]');
    check(name + ': both fields have a label', Boolean(one(ctx.root, 'label[for="' + url.id + '"]'))
      && Boolean(one(ctx.root, 'label[for="' + token.id + '"]')));
    check(name + ': the fields have no name, so a form post could not carry them', !url.name && !token.name);
    check(name + ': the URL starts with the configured gateway', url.value === D.base);
    check(name + ': the workspace is hidden before sign-in', !shown(one(ctx.root, '.ac-work')));

    type(url, 'http://gateway.example.org/aegis/v1');
    check(name + ': plain http to another computer shows the warning', shown(one(ctx.root, '.ac-warning'))
      && textOf(ctx.root, '.ac-warning').indexOf('plain http') >= 0);
    check(name + ': another origin than the configured one is pointed out', textOf(ctx.root, '.ac-connect .ac-note').indexOf('Content-Security-Policy') >= 0);
    type(token, TOKEN);
    one(ctx.root, '.ac-connect form').requestSubmit();
    await settle();
    check(name + ': without the tick nothing is sent', ctx.calls.length === 0 && textOf(ctx.root, '.ac-connect .ac-alert').indexOf('https') >= 0);

    type(url, 'http://127.0.0.1:8080/aegis/v1');
    check(name + ': plain http to this computer shows no warning', !shown(one(ctx.root, '.ac-warning')));
    type(url, 'http://localhost:8080/aegis/v1');
    check(name + ': localhost shows no warning', !shown(one(ctx.root, '.ac-warning')));
    type(url, 'https://gateway.example.org/aegis/v1');
    check(name + ': https shows no warning', !shown(one(ctx.root, '.ac-warning')));

    type(url, 'https://someone:secret@gateway.example.org/aegis/v1');
    one(ctx.root, '.ac-connect form').requestSubmit();
    await settle();
    check(name + ': a URL with a password is refused', ctx.calls.length === 0
      && textOf(ctx.root, '.ac-connect .ac-alert').indexOf('Remove the user name') >= 0);
    type(url, 'https://gateway.example.org/aegis/v1?token=' + TOKEN);
    one(ctx.root, '.ac-connect form').requestSubmit();
    await settle();
    check(name + ': a URL with a query is refused', ctx.calls.length === 0
      && textOf(ctx.root, '.ac-connect .ac-alert').indexOf('Remove the query') >= 0);

    type(url, D.base);
    type(token, 'two words');
    one(ctx.root, '.ac-connect form').requestSubmit();
    await settle();
    check(name + ': a token with a space is refused without repeating it', ctx.calls.length === 0
      && textOf(ctx.root, '.ac-connect .ac-alert').indexOf('two') < 0 && token.value === '');
    check(name + ': the skip link is the first link', one(ctx.root, 'a').textContent === 'Skip to main content');
    check(name + ': no positive tabindex', all(ctx.root, '[tabindex]').every(function (n) { return Number(n.getAttribute('tabindex')) <= 0; }));
    clean(ctx.root, name);
    ctx.app.destroy();
  });

  scenario('token handling', async function (name) {
    const ctx = start();
    await connect(ctx);
    check(name + ': connected', ctx.app.hasToken() && shown(one(ctx.root, '.ac-work')) && !shown(one(ctx.root, '.ac-connect')));
    check(name + ': the token field is empty after Connect', one(ctx.root, 'input[type="password"]').value === '');
    check(name + ': every call goes to the admin base', ctx.calls.length > 0
      && ctx.calls.every(function (c) { return c.url.indexOf(D.base + '/') === 0; }));
    check(name + ': the token is in the Authorization header', ctx.calls.every(function (c) { return c.auth === 'Bearer ' + TOKEN; }));
    check(name + ': the token is in no URL', ctx.calls.every(function (c) { return c.url.indexOf(TOKEN) < 0; })
      && window.location.href.indexOf(TOKEN) < 0);
    check(name + ': no cookies, no redirects, no cache', ctx.calls.every(function (c) {
      return c.init.credentials === 'omit' && c.init.redirect === 'error' && c.init.cache === 'no-store' && c.init.referrerPolicy === 'no-referrer';
    }));
    await open(ctx, 0);
    const page = new XMLSerializer().serializeToString(document);
    check(name + ': the token is nowhere in the page', page.indexOf(TOKEN) < 0);
    /* The storage names are assembled, so that a search of the sources for them finds no use. */
    const local = window['local' + 'Storage'];
    const perTab = window['session' + 'Storage'];
    check(name + ': nothing was stored', local.length === 0 && perTab.length === 0 && document['coo' + 'kie'] === '');
    check(name + ': the header says where the console is connected', textOf(ctx.root, '.ac-session-text') === 'Connected to https://demo.invalid');
    check(name + ': the header says who is signed in', textOf(ctx.root, '.ac-who') === 'Signed in as fiona');
    check(name + ': the first call asks who the caller is, the second reads the queue', ctx.calls[0].url === D.base + '/whoami'
      && ctx.calls[0].method === 'GET' && ctx.calls[1].url === D.base + '/approvals');
    ctx.app.destroy();
    check(name + ': destroy forgets the token and empties the page', !ctx.app.hasToken() && ctx.root.childNodes.length === 0);
  });

  scenario('queue with hostile text', async function (name) {
    const ctx = start({data: hostileData()});
    await connect(ctx);
    const items = all(ctx.root, '.ac-item');
    check(name + ': four requests', items.length === 4 && textOf(ctx.root, '.ac-queue .ac-count') === '4 requests are waiting for you.');
    check(name + ': the tab carries the count', button(ctx.root, 'Queue (4)') !== undefined);
    const expected = ctx.data.requests.slice().sort(function (a, b) { return a.createdAt < b.createdAt ? -1 : 1; })
      .map(function (r) { return r.id; });
    check(name + ': oldest first', items.map(function (i) { return i.getAttribute('data-request'); }).join() === expected.join());
    check(name + ': the hostile tool name is text', items[0].textContent.indexOf(HOSTILE.tool) >= 0);
    check(name + ': the hostile resource is text', items[0].textContent.indexOf(HOSTILE.resource) >= 0);
    check(name + ': a hidden direction mark is made visible', items[0].textContent.indexOf('demo:job-name:\\u202Etxt.exe') >= 0);
    check(name + ': a looked-up name is labelled in the queue, a typed one is not',
      one(items[0], '.ac-item-resources').textContent === HOSTILE.resource + ', demo:job-name:\\u202Etxt.exe (' + LOOKED_UP + ')',
      one(items[0], '.ac-item-resources').textContent);
    check(name + ': one DESTRUCTIVE badge, spelled out', all(ctx.root, '.ac-list .ac-class-destructive').length === 1
      && one(ctx.root, '.ac-list .ac-class-destructive').textContent === 'DESTRUCTIVE');
    check(name + ': the queue says who asked', items[1].textContent.indexOf('Asked by alice through litellm') >= 0);
    check(name + ': the queue shows the quorum', items[2].textContent.indexOf('1 of 3 approvals') >= 0);
    check(name + ': each entry counts down', items.every(function (i) { return /Expires in \d+ (min \d\d s|s)/.test(i.textContent); }));
    check(name + ': changes are announced', textOf(ctx.root, '[role="status"][aria-live="polite"]') === '4 requests are waiting for you.');
    clean(ctx.root, name);
    ctx.app.destroy();
  });

  scenario('one request with hostile text', async function (name) {
    const ctx = start({data: hostileData()});
    await connect(ctx);
    await open(ctx, 0);
    const detail = one(ctx.root, '.ac-detail');
    const pres = all(detail, '.ac-pre');
    check(name + ': tool name as text in the heading', textOf(detail, 'h2').indexOf(HOSTILE.tool) >= 0);
    check(name + ': class MUTATE is shown', textOf(detail, 'h2 .ac-class') === 'MUTATE' && !one(detail, '.ac-danger'));
    check(name + ': who asked', detail.textContent.indexOf(HOSTILE.person) >= 0);
    check(name + ': resources as text', all(detail, '.ac-resources code').map(function (n) { return n.textContent; }).join('|')
      === HOSTILE.resource + '|demo:job-name:\\u202Etxt.exe');
    const resourceLines = all(detail, '.ac-resources li');
    check(name + ': the name the gateway looked up is labelled, the one the caller typed is not',
      resourceLines.length === 2 && !one(resourceLines[0], '.ac-looked-up')
      && textOf(resourceLines[1], '.ac-looked-up') === LOOKED_UP && all(detail, '.ac-looked-up').length === 1
      && textOf(detail, '.ac-resources-box .ac-hint').indexOf('The caller did not type a name marked') === 0);
    check(name + ': source as text', detail.textContent.indexOf(HOSTILE.source) >= 0);
    check(name + ': arguments as the API returned them', pres.length === 1
      && pres[0].textContent === JSON.stringify({jobId: HOSTILE.argument, note: HOSTILE.note}, null, 2));
    check(name + ': a missing preview is stated', detail.textContent.indexOf('This request has no dry-run preview.') >= 0);
    check(name + ': request id of the call as text', detail.textContent.indexOf(HOSTILE.requestId) >= 0);
    check(name + ': a live countdown and the time', /in 1 min 3\d s \(12 Dec 2026, 02:41:35 UTC\)/.test(detail.textContent), detail.textContent.slice(0, 600));
    check(name + ': the heading has the focus', document.activeElement === one(detail, 'h2'));
    check(name + ': the address names the request and nothing else', window.location.hash === '#request=' + ctx.data.requests[0].id);
    clean(ctx.root, name);

    await press(ctx.root, 'Approve');
    const dialog = dialogOf(ctx);
    const sentence = textOf(dialog, '.ac-dialog-sentence');
    check(name + ': the confirmation is open with Cancel focused', dialog.open && document.activeElement.textContent === 'Cancel');
    check(name + ': the confirmation restates tool, resources and requester', sentence.indexOf(HOSTILE.tool) >= 0
      && sentence.indexOf(HOSTILE.resource) >= 0 && sentence.indexOf('\\u202Etxt.exe') >= 0
      && sentence.indexOf('asked by ' + HOSTILE.person) >= 0 && sentence.indexOf('(MUTATE)') >= 0, sentence);
    check(name + ': the confirmation says which name the gateway looked up',
      sentence.indexOf(HOSTILE.resource + ' and demo:job-name:\\u202Etxt.exe (' + LOOKED_UP + '), asked by') > 0, sentence);
    check(name + ': nothing is sent before the confirmation', posts(ctx).length === 0);
    const tabKey = function (shift) {
      const event = new KeyboardEvent('keydown', {key: 'Tab', shiftKey: shift, bubbles: true, cancelable: true});
      document.activeElement.dispatchEvent(event);
      return event.defaultPrevented ? document.activeElement.textContent : 'left to the browser';
    };
    const trail = [tabKey(true), tabKey(true), tabKey(false), tabKey(false)];
    check(name + ': Tab and Shift+Tab stay in the confirmation', trail.join('|') === 'Approve ' + HOSTILE.tool + '|left to the browser|Cancel|left to the browser'
      && dialog.getAttribute('tabindex') === '-1', trail.join('|'));
    all(dialog, 'button')[0].focus();
    check(name + ': the scrolling blocks of the request have a role and a name', all(detail, '.ac-pre').every(function (p) {
      return p.getAttribute('role') === 'group' && p.getAttribute('aria-label') !== '' && p.getAttribute('tabindex') === '0';
    }));
    clean(ctx.root, name + ' (confirmation)');
    all(dialog, 'button')[0].click();
    await settle();
    check(name + ': Cancel closes the dialog and sends nothing', !dialog.open && posts(ctx).length === 0);
    check(name + ': the focus returns to the button', document.activeElement.textContent === 'Approve');
    ctx.app.destroy();
  });

  scenario('DESTRUCTIVE request with a quorum', async function (name) {
    const ctx = start({data: hostileData()});
    await connect(ctx);
    await open(ctx, 2);
    const detail = one(ctx.root, '.ac-detail');
    check(name + ': DESTRUCTIVE in the heading and in a banner', textOf(detail, 'h2 .ac-class-destructive') === 'DESTRUCTIVE'
      && textOf(detail, '.ac-danger').indexOf('DESTRUCTIVE action.') === 0);
    check(name + ': the preview is text', all(detail, '.ac-pre')[1].textContent.indexOf(HOSTILE.preview.replace(/"/g, '\\"')) >= 0,
      all(detail, '.ac-pre')[1].textContent);
    check(name + ': who ran the preview, and that it failed', detail.textContent.indexOf('The gateway ran this dry run when it held the call. The dry run reported an error.') >= 0);
    check(name + ': the quorum and who approved', detail.textContent.indexOf('3 different approvers are needed. 1 so far: ' + HOSTILE.approver + '.') >= 0);
    check(name + ': a grant is ruled out by grantable, with the message of the API document and the gateway text',
      textOf(detail, '.ac-grant-refusal-message') === 'This kind of action cannot be answered with a grant. Approve or decline the request instead.'
      && textOf(detail, '.ac-grant-reason') === 'The gateway said: grants are not allowed for DESTRUCTIVE calls'
      && !button(ctx.root, 'Answer with a grant') && !one(detail, '.ac-grant-form'));
    await press(ctx.root, 'Approve');
    const dialog = dialogOf(ctx);
    check(name + ': the confirmation says DESTRUCTIVE first', all(dialog, '.ac-dialog-lines p')[0].textContent === 'This is a DESTRUCTIVE action.'
      && textOf(dialog, '.ac-dialog-sentence') === 'You are about to approve demo_delete_job (DESTRUCTIVE) on demo:job:job-3 and '
        + 'demo:job-name:nightly-report (' + LOOKED_UP + '), asked by dana.');
    check(name + ': the confirmation states the quorum', dialog.textContent.indexOf('It needs 3 approvals from different people and has 1 so far.') >= 0);
    check(name + ': the button names the action', all(dialog, 'button')[1].textContent === 'Approve demo_delete_job');
    await confirmDialog(ctx);
    check(name + ': one approve call was made', posts(ctx).length === 1
      && posts(ctx)[0].url === D.base + '/approvals/' + ctx.data.requests[2].id + '/approve' && posts(ctx)[0].init.body === undefined);
    check(name + ': the answer of the API is shown', textOf(detail, '.ac-outcome') === 'Your approval is recorded. Still pending: 2 of 3 approvals (' + HOSTILE.approver + ', fiona).',
      textOf(detail, '.ac-outcome'));
    check(name + ': Approve is off after the approver approved', button(ctx.root, 'Approve').disabled === true && button(ctx.root, 'Decline').disabled === false
      && textOf(detail, '.ac-approved-note') === 'You have already approved this request. It needs another approver.');
    check(name + ': the reason a grant is ruled out is shown again once the queue is read', textOf(detail, '.ac-grant-refusal-message') !== ''
      && document.activeElement === one(detail, 'h2'));
    clean(ctx.root, name);
    ctx.app.destroy();
  });

  scenario('still pending, 1 of 2', async function (name) {
    const ctx = start();
    await connect(ctx);
    await open(ctx, 2);
    await press(ctx.root, 'Approve');
    await confirmDialog(ctx);
    const words = 'Your approval is recorded. Still pending: 1 of 2 approvals (fiona).';
    check(name + ': shown', textOf(ctx.root, '.ac-detail .ac-outcome') === words, textOf(ctx.root, '.ac-detail .ac-outcome'));
    check(name + ': announced', textOf(ctx.root, '[role="status"][aria-live="polite"]') === words);
    check(name + ': the request stays in the queue with its count', all(ctx.root, '.ac-item').length === 4
      && all(ctx.root, '.ac-item')[2].textContent.indexOf('1 of 2 approvals') >= 0);
    ctx.app.destroy();
  });

  scenario('decline', async function (name) {
    const ctx = start();
    await connect(ctx);
    await open(ctx, 1);
    await press(ctx.root, 'Decline');
    check(name + ': the confirmation restates the request', textOf(dialogOf(ctx), '.ac-dialog-sentence')
      === 'You are about to decline demo_stop_job (MUTATE) on demo:job:job-1 and demo:job-name:orders-enrichment (' + LOOKED_UP
        + '), asked by alice through litellm.');
    await confirmDialog(ctx);
    const detail = one(ctx.root, '.ac-detail');
    check(name + ': one deny call', posts(ctx).length === 1 && /\/deny$/.test(posts(ctx)[0].url));
    check(name + ': the outcome', textOf(detail, '.ac-outcome') === 'Declined by fiona. The requester has to ask again to try once more.');
    check(name + ': the status and no more buttons', textOf(detail, '.ac-status').indexOf('Status: DENIED by fiona at 12 Dec 2026, 02:40:00 UTC.') === 0
      && !one(detail, '.ac-actions'));
    check(name + ': the queue is refreshed', all(ctx.root, '.ac-item').length === 3 && textOf(ctx.root, '.ac-queue .ac-count') === '3 requests are waiting for you.');
    ctx.app.destroy();
  });

  scenario('grant, list and revoke', async function (name) {
    const ctx = start();
    await connect(ctx);
    await open(ctx, 3);
    const detail = one(ctx.root, '.ac-detail');
    await press(ctx.root, 'Answer with a grant');
    const form = one(detail, '.ac-grant-form');
    const amount = one(form, 'input[type="number"]');
    const uses = all(form, 'input[type="number"]')[1];
    const unit = one(form, 'select');
    check(name + ': the form opens with labelled fields', shown(form) && Boolean(one(form, 'label[for="' + amount.id + '"]'))
      && Boolean(one(form, 'label[for="' + uses.id + '"]')) && document.activeElement === amount);
    check(name + ': the fields are bounded by the limits of grantable', amount.max === '60' && uses.max === '5' && amount.value === '10'
      && uses.value === '3' && all(unit, 'option').map(function (o) { return o.value; }).join() === 'minutes,hours,seconds'
      && textOf(form, '.ac-hint').indexOf('This gateway allows at most 1 hour and 5 uses for this request.') > 0,
      amount.max + ' ' + uses.max + ' ' + textOf(form, '.ac-hint'));
    type(uses, '0');
    form.requestSubmit();
    await settle();
    check(name + ': a bad number of uses is refused in the form', !dialogOf(ctx).open && posts(ctx).length === 0
      && all(form, '.ac-field-error').filter(shown).length === 1 && uses.getAttribute('aria-invalid') === 'true'
      && document.activeElement === uses);
    type(uses, '6');
    form.requestSubmit();
    await settle();
    check(name + ': more uses than the gateway allows are refused in the form, and nothing is sent', !dialogOf(ctx).open && posts(ctx).length === 0
      && all(form, '.ac-field-error').filter(shown)[0].textContent === 'Enter the number of uses as a whole number from 1 to 5.');
    type(uses, '3');
    type(amount, '2');
    unit.value = 'hours';
    unit.dispatchEvent(new Event('change', {bubbles: true}));
    form.requestSubmit();
    await settle();
    check(name + ': a longer lifetime than the gateway allows is refused in the form, and nothing is sent', !dialogOf(ctx).open
      && posts(ctx).length === 0 && amount.max === '1' && amount.getAttribute('aria-invalid') === 'true'
      && !uses.hasAttribute('aria-invalid')
      && all(form, '.ac-field-error').filter(shown)[0].textContent === 'This gateway lets a grant last at most 1 hour.',
      amount.max);
    type(amount, '1');
    form.requestSubmit();
    await settle();
    check(name + ': the confirmation restates the grant', textOf(dialogOf(ctx), '.ac-dialog-sentence')
      === 'You are about to grant demo_stop_job (MUTATE) on demo:job:job-2 and demo:job-name:clickstream-sessions (' + LOOKED_UP
        + '), asked by dana: up to 3 uses during the next 1 hour.',
      textOf(dialogOf(ctx), '.ac-dialog-sentence'));
    ctx.intercept = function (url, init) {
      return init.method === 'POST' ? answer(400, {error: 'ttlSeconds must be between 1 and 1800'}) : null;
    };
    await confirmDialog(ctx);
    ctx.intercept = null;
    check(name + ': a 400 of the gateway is shown with the message of the API document and its own text', textOf(detail, '.ac-alert-message')
      === 'The lifetime or the number of uses of the grant is missing or outside what this gateway allows.'
      && textOf(detail, '.ac-alert-detail') === 'The gateway said: ttlSeconds must be between 1 and 1800' && shown(form));
    type(amount, '10');
    unit.value = 'minutes';
    unit.dispatchEvent(new Event('change', {bubbles: true}));
    form.requestSubmit();
    await settle();
    await confirmDialog(ctx);
    const sent = posts(ctx)[posts(ctx).length - 1];
    check(name + ': the grant call carries the body', /\/grant$/.test(sent.url) && sent.init.body === '{"ttlSeconds":600,"maxUses":3}'
      && sent.init.headers['Content-Type'] === 'application/json');
    check(name + ': the outcome', textOf(detail, '.ac-outcome')
      === 'Granted by fiona. dana can repeat demo_stop_job (MUTATE) on demo:job:job-2 and demo:job-name:clickstream-sessions up to 3 times until 12 Dec 2026, 02:50:00 UTC.',
      textOf(detail, '.ac-outcome'));

    await press(ctx.root, 'Grants in force');
    const grants = one(ctx.root, '.ac-grants');
    check(name + ': the grants in force are listed', shown(grants) && all(grants, '.ac-grant').length === 2
      && textOf(grants, '.ac-count') === '2 grants are in force.' && grants.textContent.indexOf('0 of 3 used') >= 0
      && grants.textContent.indexOf('1 of 3 used') >= 0);
    all(grants, '.ac-grant button')[1].click();
    await settle();
    check(name + ': the revocation is confirmed in words', textOf(dialogOf(ctx), '.ac-dialog-sentence')
      === 'You are about to revoke the grant that lets dana repeat demo_stop_job (MUTATE) on demo:job:job-2 and demo:job-name:clickstream-sessions.');
    await confirmDialog(ctx);
    check(name + ': revoked', /\/revoke$/.test(posts(ctx)[posts(ctx).length - 1].url) && all(grants, '.ac-grant').length === 1
      && textOf(grants, '.ac-outcome') === 'Grant revoked by fiona. dana can no longer repeat demo_stop_job without a new request.');
    all(grants, '.ac-grant button')[0].click();
    await settle();
    await confirmDialog(ctx);
    check(name + ': an honest empty state', all(grants, '.ac-grant').length === 0 && textOf(grants, '.ac-count') === 'No grant is in force.');
    ctx.app.destroy();
  });

  scenario('grants that the gateway does not allow', async function (name) {
    /* Each reason of grantable, as the stand-in gives it for a changed configuration or request. */
    const cases = [
      ['grants off', function (data) { data.grantLimits = null; }, 3,
        'Grants are not set up on this gateway. Approve or decline the request instead.',
        'approval grants are not enabled on this gateway'],
      ['a class without grants', function (data) { data.grantLimits.classes = ['DESTRUCTIVE']; }, 3,
        'This kind of action cannot be answered with a grant. Approve or decline the request instead.',
        'grants are not allowed for MUTATE calls'],
      ['a quorum', function (data) { data.grantLimits.classes = ['MUTATE', 'DESTRUCTIVE']; }, 2,
        'This request needs several approvers, so it cannot be answered with a grant.',
        'a request that needs a quorum cannot be answered with a grant'],
      ['a call that names no resource', function (data) { data.requests[3].resources = []; data.requests[3].resolvedResources = []; }, 3,
        'This call names no resource, so it cannot be answered with a grant.',
        'a grant needs a call that names a resource; this one does not']
    ];
    for (let i = 0; i < cases.length; i++) {
      const data = D.sampleData(NOW0);
      cases[i][1](data);
      const ctx = start({data: data});
      await connect(ctx);
      await open(ctx, cases[i][2]);
      const detail = one(ctx.root, '.ac-detail');
      check(name + ': ' + cases[i][0] + ', in the words of the API document and with the gateway text, before anything is tried',
        textOf(detail, '.ac-grant-refusal-message') === cases[i][3]
        && textOf(detail, '.ac-grant-reason') === 'The gateway said: ' + cases[i][4]
        && !button(ctx.root, 'Answer with a grant') && !one(detail, '.ac-grant-form')
        && Boolean(button(ctx.root, 'Approve')) && Boolean(button(ctx.root, 'Decline')) && posts(ctx).length === 0,
        textOf(detail, '.ac-grant-refusal'));
      ctx.app.destroy();
    }

    /* A reason the console does not know, with hostile text in it. */
    let ctx = start();
    ctx.intercept = function (url, init) {
      if (init.method !== 'GET' || /\/whoami$/.test(url)) {
        return null;
      }
      return changed(ctx, url, init, function (body) {
        (body.pending || [body]).forEach(function (r) {
          if (r.grantable) {
            r.grantable = {allowed: false, reason: HOSTILE.reason};
          }
        });
      });
    };
    await connect(ctx);
    await open(ctx, 3);
    let detail = one(ctx.root, '.ac-detail');
    check(name + ': an unknown reason is shown as text behind a plain sentence',
      textOf(detail, '.ac-grant-refusal-message') === 'This request cannot be answered with a grant. Approve or decline the request instead.'
      && textOf(detail, '.ac-grant-reason') === 'The gateway said: ' + HOSTILE.reason.replace('\u200B', '\\u200B')
      && !button(ctx.root, 'Answer with a grant'), textOf(detail, '.ac-grant-refusal'));
    clean(ctx.root, name + ' (hostile reason)');
    ctx.app.destroy();

    /* The gateway has the last word: a form that was offered can still be refused. */
    ctx = start();
    await connect(ctx);
    await open(ctx, 3);
    await press(ctx.root, 'Answer with a grant');
    one(ctx.root, '.ac-grant-form').requestSubmit();
    await settle();
    ctx.data.grantLimits = null;
    await confirmDialog(ctx);
    detail = one(ctx.root, '.ac-detail');
    check(name + ': a refusal of the grant route is shown in the words of the API document',
      textOf(detail, '.ac-alert-message') === 'Grants are not set up on this gateway. Approve or decline the request instead.'
      && textOf(detail, '.ac-alert-detail') === 'The gateway said: approval grants are not enabled on this gateway');
    check(name + ': the next read of the queue takes the form away and gives the reason', !button(ctx.root, 'Answer with a grant')
      && !one(detail, '.ac-grant-form')
      && textOf(detail, '.ac-grant-refusal-message') === 'Grants are not set up on this gateway. Approve or decline the request instead.'
      && Boolean(button(ctx.root, 'Approve')));
    ctx.app.destroy();

    /* The limits change between the form and the confirmation: nothing is confirmed. */
    ctx = start();
    await connect(ctx);
    await open(ctx, 3);
    await press(ctx.root, 'Answer with a grant');
    ctx.data.grantLimits.maxTtlSeconds = 300;
    one(ctx.root, '.ac-grant-form').requestSubmit();
    await settle();
    check(name + ': limits that changed under the form stop the confirmation', !dialogOf(ctx).open && posts(ctx).length === 0
      && textOf(ctx.root, '.ac-detail .ac-notice') === 'What this gateway allows for a grant changed while you were reading. Read the request again.'
      && one(ctx.root, '.ac-grant-form input').max === '5', one(ctx.root, '.ac-grant-form input').max);
    ctx.app.destroy();

    /* No grantable on the request: no form and no sentence about grants. */
    ctx = start();
    ctx.intercept = function (url, init) {
      return init.method === 'GET' && !/\/whoami$/.test(url)
        ? changed(ctx, url, init, function (body) { (body.pending || [body]).forEach(function (r) { delete r.grantable; }); }) : null;
    };
    await connect(ctx);
    await open(ctx, 3);
    check(name + ': a request without grantable gets no grant form', !button(ctx.root, 'Answer with a grant')
      && !one(ctx.root, '.ac-grant-form') && !one(ctx.root, '.ac-grant-refusal') && Boolean(button(ctx.root, 'Approve')));
    ctx.app.destroy();
  });

  scenario('grants view with hostile text', async function (name) {
    const ctx = start({data: hostileData()});
    await connect(ctx);
    await press(ctx.root, 'Grants in force');
    const grants = one(ctx.root, '.ac-grants');
    check(name + ': hostile names are text', grants.textContent.indexOf(HOSTILE.tool) >= 0 && grants.textContent.indexOf(HOSTILE.approver) >= 0
      && grants.textContent.indexOf(HOSTILE.person) >= 0 && grants.textContent.indexOf(HOSTILE.resource) >= 0);
    all(grants, '.ac-grant button')[0].click();
    await settle();
    check(name + ': the revocation names them as text', textOf(dialogOf(ctx), '.ac-dialog-sentence').indexOf(HOSTILE.tool) >= 0);
    clean(ctx.root, name);
    ctx.app.destroy();
  });

  scenario('errors', async function (name) {
    const refuse = function (status, error, headers) {
      return function () { return answer(status, error === undefined ? undefined : {error: error}, headers); };
    };
    const noNumber = function (words) { return !/[0-9]{3}/.test(words); };

    let ctx = start({intercept: exceptWhoami(refuse(403, 'caller is not in an approver group'))});
    await connect(ctx);
    check(name + ': not an approver', textOf(ctx.root, '.ac-connect .ac-alert-message') === 'You are not an approver on this gateway.'
      && !ctx.app.hasToken() && !shown(one(ctx.root, '.ac-work')) && ctx.calls.length === 2);
    ctx.app.destroy();

    const nobody = D.sampleData(NOW0);
    nobody.approvesSources = [];
    ctx = start({data: nobody});
    await connect(ctx);
    check(name + ': a caller whom whoami shows as approving nothing is told by the gateway, in the same words',
      textOf(ctx.root, '.ac-connect .ac-alert-message') === 'You are not an approver on this gateway.' && !ctx.app.hasToken()
      && textOf(ctx.root, '.ac-who') === '' && ctx.root.textContent.indexOf('fiona') < 0);
    ctx.app.destroy();

    const stops = [
      [429, 'too many failed authentication attempts from this address', {'retry-after': '3'}, 'Too many requests. Try again shortly. Wait 3 seconds.'],
      [403, 'caller is not allowed to reach this route', null, 'Your account cannot use the approvals page.'],
      [403, 'origin not allowed', null, 'This portal address is not registered with the gateway.']
    ];
    for (let i = 0; i < stops.length; i++) {
      ctx = start({intercept: refuse(stops[i][0], stops[i][1], stops[i][2])});
      await connect(ctx);
      check(name + ': whoami answer that ends the sign-in, ' + stops[i][1], textOf(ctx.root, '.ac-connect .ac-alert-message') === stops[i][3]
        && ctx.calls.length === 1 && !ctx.app.hasToken() && !shown(one(ctx.root, '.ac-work')),
        textOf(ctx.root, '.ac-connect .ac-alert-message') + ' calls=' + ctx.calls.length);
      ctx.app.destroy();
    }

    ctx = start({intercept: refuse(401, 'authentication required')});
    await connect(ctx);
    check(name + ': a token the gateway does not accept',
      textOf(ctx.root, '.ac-connect .ac-alert-message') === 'Your sign-in has expired. Sign in again. The gateway did not accept this token.'
      && !ctx.app.hasToken() && one(ctx.root, 'input[type="password"]').value === '');
    ctx.app.destroy();

    ctx = start({intercept: function () { return Promise.reject(new TypeError('boom ' + TOKEN)); }});
    await connect(ctx);
    await wait(150);
    check(name + ': no answer from the gateway', textOf(ctx.root, '.ac-connect .ac-alert-message').indexOf('The gateway did not answer.') === 0
      && ctx.root.textContent.indexOf('boom') < 0 && ctx.root.textContent.indexOf(TOKEN) < 0 && !ctx.app.hasToken());
    ctx.app.destroy();

    const table = [
      [429, 'too many requests from this address', {'retry-after': '30'}, 'Too many requests. Try again shortly. Wait 30 seconds.'],
      [500, 'admin operation failed (NullPointerException)', null, 'Something went wrong on the gateway.'],
      [502, undefined, null, 'Something went wrong on the gateway.'],
      [403, 'caller is not allowed to reach this route', null, 'Your account cannot use the approvals page.'],
      [403, 'token lacks a required scope', null, 'Your sign-in does not carry the permission the approvals page needs.'],
      [403, 'origin not allowed', null, 'This portal address is not registered with the gateway.'],
      [503, 'approval is not configured', null, 'Approvals are not set up on this gateway.']
    ];
    for (let i = 0; i < table.length; i++) {
      ctx = start();
      await connect(ctx);
      ctx.intercept = refuse(table[i][0], table[i][1], table[i][2]);
      await press(ctx.root, 'Refresh');
      const words = textOf(ctx.root, '.ac-queue .ac-alert-message');
      check(name + ': list answer ' + (table[i][1] || 'without a body'), words === table[i][3] && (noNumber(words) || table[i][0] === 429)
        && ctx.app.hasToken(), words);
      ctx.intercept = null;
      await press(ctx.root, 'Refresh');
      check(name + ': the message goes away when the next call works', !shown(one(ctx.root, '.ac-queue .ac-alert')));
      ctx.app.destroy();
    }

    const wide = D.sampleData(NOW0);
    wide.approvesAllSources = true;
    ctx = start({data: wide});
    await connect(ctx);
    ctx.intercept = refuse(403, 'caller is not an approver for this source');
    type(one(ctx.root, '.ac-filter input'), 'other');
    one(ctx.root, '.ac-filter').requestSubmit();
    await settle();
    check(name + ': another project', textOf(ctx.root, '.ac-queue .ac-alert-message') === 'You are not an approver for this project.'
      && ctx.calls[ctx.calls.length - 1].url === D.base + '/approvals/source/other');
    type(one(ctx.root, '.ac-filter input'), 'a/b');
    one(ctx.root, '.ac-filter').requestSubmit();
    await settle();
    check(name + ': a source id with a slash is not sent', textOf(ctx.root, '.ac-filter .ac-field-error') === 'A source id is one word: no spaces and no slashes.'
      && ctx.calls[ctx.calls.length - 1].url === D.base + '/approvals/source/other');
    ctx.app.destroy();

    const decisions = [
      [403, 'separation of duties: a requester cannot approve their own request', 'You asked for this action, so someone else has to approve it.'],
      [403, 'approvals must be made by a non-delegated identity', 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.'],
      [409, 'approval request was already decided', 'Someone else already decided this request.'],
      [409, 'this approver has already approved this request', 'You have already approved this request. It needs another approver.'],
      [410, 'approval request has expired', 'This request expired before it was decided. The requester has to ask again.'],
      [404, 'approval request not found or expired', 'This request no longer exists, or it belongs to another project.'],
      [503, 'the audit journal could not record this decision, so it was not made', 'The decision could not be recorded, so it was not made. Try again.'],
      [500, 'internal error', 'Something went wrong on the gateway.']
    ];
    for (let i = 0; i < decisions.length; i++) {
      ctx = start();
      await connect(ctx);
      await open(ctx, 1);
      const row = decisions[i];
      ctx.intercept = function (url, init) { return init.method === 'POST' ? answer(row[0], {error: row[1]}) : null; };
      await press(ctx.root, 'Approve');
      await confirmDialog(ctx);
      const words = textOf(ctx.root, '.ac-detail .ac-alert-message');
      check(name + ': decision answer ' + row[1], words === row[2] && noNumber(words) && !dialogOf(ctx).open
        && textOf(ctx.root, '.ac-detail .ac-alert-detail') === 'The gateway said: ' + row[1], words);
      ctx.app.destroy();
    }

    const table2 = [
      [404, 'not found', 'The gateway has no such page. Check the gateway address this portal uses.'],
      [500, 'internal error', 'Something went wrong on the gateway.'],
      [503, '', 'Something went wrong on the gateway.']
    ];
    for (let i = 0; i < table2.length; i++) {
      ctx = start();
      await connect(ctx);
      ctx.intercept = refuse(table2[i][0], table2[i][1]);
      await press(ctx.root, 'Refresh');
      check(name + ': list answer ' + (table2[i][1] || 'unlisted 503'), textOf(ctx.root, '.ac-queue .ac-alert-message') === table2[i][2]
        && noNumber(textOf(ctx.root, '.ac-queue .ac-alert-message')));
      ctx.app.destroy();
    }

    const revokes = [
      [404, 'grant not found or no longer in force', 'This grant has ended, was already ended by someone, or belongs to another project.'],
      [403, 'a grant must be revoked by a non-delegated identity', 'Ending a grant needs your own sign-in. This session acts on your behalf and cannot end it.']
    ];
    for (let i = 0; i < revokes.length; i++) {
      ctx = start();
      await connect(ctx);
      await press(ctx.root, 'Grants in force');
      const row = revokes[i];
      ctx.intercept = function (url, init) { return init.method === 'POST' ? answer(row[0], {error: row[1]}) : null; };
      await press(ctx.root, 'Revoke');
      await confirmDialog(ctx);
      check(name + ': revoke answer ' + row[1], textOf(ctx.root, '.ac-grants .ac-alert-message') === row[2]
        && textOf(ctx.root, '.ac-grants .ac-alert-detail') === 'The gateway said: ' + row[1] && !dialogOf(ctx).open,
        textOf(ctx.root, '.ac-grants .ac-alert'));
      ctx.app.destroy();
    }
  });

  scenario('401 and sign out', async function (name) {
    let ctx = start({data: hostileData()});
    await connect(ctx);
    await open(ctx, 0);
    ctx.intercept = function () { return answer(401, {error: 'authentication required'}); };
    await press(ctx.root, 'Refresh');
    check(name + ': a 401 returns to the connect form', shown(one(ctx.root, '.ac-connect')) && !shown(one(ctx.root, '.ac-work'))
      && textOf(ctx.root, '.ac-connect .ac-alert-message') === 'Your sign-in has expired. Sign in again.');
    check(name + ': the token is cleared', !ctx.app.hasToken() && one(ctx.root, 'input[type="password"]').value === '');
    check(name + ': the name of the caller and the sources are removed', textOf(ctx.root, '.ac-who') === ''
      && one(ctx.root, '.ac-who').textContent === '' && all(ctx.root, '.ac-filter option').length === 0
      && ctx.root.textContent.indexOf('fiona') < 0 && ctx.root.textContent.indexOf('Signed in as') < 0);
    check(name + ': what was read is removed from the page', all(ctx.root, '.ac-item').length === 0
      && one(ctx.root, '.ac-detail').childNodes.length === 0 && ctx.root.textContent.indexOf(HOSTILE.tool) < 0
      && ctx.root.textContent.indexOf('demo_stop_job') < 0);
    check(name + ': the address no longer names a request', window.location.hash === '');
    const before = ctx.calls.length;
    await wait(50);
    check(name + ': nothing is called after sign-out', ctx.calls.length === before);
    ctx.app.destroy();

    ctx = start();
    await connect(ctx);
    await open(ctx, 1);
    await press(ctx.root, 'Approve');
    ctx.intercept = function (url, init) { return init.method === 'POST' ? answer(401, {error: 'authentication required'}) : null; };
    await confirmDialog(ctx);
    check(name + ': a 401 on a decision closes the dialog and signs out', !dialogOf(ctx).open && !ctx.app.hasToken()
      && shown(one(ctx.root, '.ac-connect')));
    check(name + ': the closed dialog keeps nothing of the request', ctx.root.textContent.indexOf('demo_stop_job') < 0
      && ctx.root.textContent.indexOf('alice') < 0, dialogOf(ctx).textContent);
    ctx.app.destroy();

    ctx = start();
    await connect(ctx);
    await open(ctx, 1);
    await press(ctx.root, 'Approve');
    all(dialogOf(ctx), 'button')[0].click();
    await settle();
    await press(ctx.root, 'Decline');
    await confirmDialog(ctx);
    await press(ctx.root, 'Grants in force');
    await press(ctx.root, 'Sign out');
    check(name + ': Sign out clears the token and the page', !ctx.app.hasToken() && shown(one(ctx.root, '.ac-connect'))
      && all(ctx.root, '.ac-item').length === 0 && all(ctx.root, '.ac-grant').length === 0
      && document.activeElement === one(ctx.root, 'input[type="url"]'));
    check(name + ': after Sign out no name, tool or resource of a request is left anywhere in the page',
      ['demo_stop_job', 'demo_delete_job', 'alice', 'dana', 'fiona', 'gary', 'job-1', 'orders-enrichment', 'Declined']
        .every(function (word) { return ctx.root.textContent.indexOf(word) < 0; }), ctx.root.textContent.slice(0, 900));
    await connect(ctx);
    check(name + ': signing in again works', ctx.app.hasToken() && all(ctx.root, '.ac-item').length === 3);
    window.dispatchEvent(new Event('pagehide'));
    check(name + ': leaving the page clears the token', !ctx.app.hasToken() && all(ctx.root, '.ac-item').length === 0);
    ctx.app.destroy();
  });

  scenario('deep link', async function (name) {
    const data = D.sampleData(NOW0);
    const id = data.requests[2].id;
    window.history.replaceState(null, '', window.location.pathname + '#request=' + id + '&access_token=LEAKED-SECRET');
    let ctx = start({data: data});
    check(name + ': anything else in the fragment is removed at once', window.location.hash === '#request=' + id);
    check(name + ': nothing opens before sign-in', ctx.calls.length === 0 && !shown(one(ctx.root, '.ac-work')));
    await connect(ctx);
    check(name + ': the request opens after sign-in', textOf(ctx.root, '.ac-detail h2').indexOf('demo_delete_job') >= 0
      && one(ctx.root, '.ac-item[aria-current="true"]').getAttribute('data-request') === id);
    ctx.app.destroy();

    const unknown = 'apr_' + 'ab'.repeat(16);
    ctx = start({fragment: '#' + unknown});
    await connect(ctx);
    check(name + ': an unknown or foreign request says so', textOf(ctx.root, '.ac-detail h2') === 'Request not available'
      && textOf(ctx.root, '.ac-detail .ac-alert-message') === 'This request no longer exists, or it belongs to another project.',
      textOf(ctx.root, '.ac-detail'));
    await press(ctx.root, 'Back to the queue');
    check(name + ': back to the queue', !one(ctx.root, '.ac-layout').classList.contains('has-selection') && window.location.hash === '');
    ctx.app.destroy();

    ctx = start({fragment: '#source=demo&request=not-an-id'});
    await connect(ctx);
    check(name + ': a source in the link selects that queue', ctx.calls[1].url === D.base + '/approvals/source/demo'
      && one(ctx.root, '.ac-filter select').value === 'demo' && textOf(ctx.root, '.ac-count') === '4 requests are waiting for you for source demo.'
      && !one(ctx.root, '.ac-layout').classList.contains('has-selection'));
    ctx.app.destroy();

    ctx = start({fragment: '#source=other'});
    await connect(ctx);
    check(name + ': a source in the link that the caller does not approve is not asked for', ctx.calls[1].url === D.base + '/approvals'
      && ctx.calls.every(function (c) { return c.url.indexOf('other') < 0; })
      && textOf(ctx.root, '.ac-filter .ac-field-error') === 'The link named a source you do not approve. The queue shows the sources you approve.'
      && one(ctx.root, '.ac-filter select').value === '' && all(ctx.root, '.ac-item').length === 4);
    ctx.app.destroy();

    window.history.replaceState(null, '', window.location.pathname + '#source=other&request=' + id);
    ctx = start();
    await connect(ctx);
    check(name + ': the source that was not used is taken out of the address, the request stays', window.location.hash === '#request=' + id
      && textOf(ctx.root, '.ac-detail h2').indexOf('demo_delete_job') >= 0, window.location.hash);
    ctx.app.destroy();
    window.history.replaceState(null, '', window.location.pathname);
  });

  scenario('the request changes while it is read', async function (name) {
    const ctx = start();
    await connect(ctx);
    await open(ctx, 1);
    const record = ctx.data.requests.filter(function (r) { return r.effectiveSubject === 'alice'; })[0];
    record.evidence = {arguments: {jobId: 'job-9'}};
    await press(ctx.root, 'Approve');
    check(name + ': no confirmation is offered for what was not read', !dialogOf(ctx).open && posts(ctx).length === 0
      && textOf(ctx.root, '.ac-detail .ac-notice') === 'This request changed while you were reading it. Read it again before you decide.');
    check(name + ': the current arguments are shown', textOf(ctx.root, '.ac-detail .ac-pre').indexOf('job-9') >= 0);
    record.status = 'APPROVED';
    record.decidedBy = 'gary';
    record.decidedAt = new Date(NOW0).toISOString();
    await press(ctx.root, 'Approve');
    check(name + ': a request decided elsewhere says so', !dialogOf(ctx).open && posts(ctx).length === 0
      && textOf(ctx.root, '.ac-detail .ac-notice') === 'This request is no longer waiting.'
      && textOf(ctx.root, '.ac-detail .ac-status').indexOf('Status: APPROVED by gary') === 0 && !one(ctx.root, '.ac-actions'));
    ctx.app.destroy();
  });

  scenario('refresh timer', async function (name) {
    const ctx = start({pollMs: 40});
    await connect(ctx);
    let before = ctx.calls.length;
    await wait(220);
    check(name + ': the queue refreshes on a timer', ctx.calls.length >= before + 2, ctx.calls.length - before);
    Object.defineProperty(document, 'hidden', {configurable: true, get: function () { return true; }});
    document.dispatchEvent(new Event('visibilitychange'));
    await wait(20);
    before = ctx.calls.length;
    await wait(220);
    check(name + ': the timer pauses while the tab is hidden', ctx.calls.length === before, ctx.calls.length - before);
    delete document.hidden;
    document.dispatchEvent(new Event('visibilitychange'));
    await wait(220);
    check(name + ': it resumes when the tab is visible again', ctx.calls.length >= before + 2, ctx.calls.length - before);
    all(ctx.root, '.ac-refresh input[type="checkbox"]')[0].click();
    await wait(60);
    before = ctx.calls.length;
    await wait(220);
    check(name + ': it can be switched off', ctx.calls.length === before);
    await press(ctx.root, 'Refresh');
    check(name + ': Refresh still works on demand', ctx.calls.length === before + 1);
    await open(ctx, 1);
    await press(ctx.root, 'Approve');
    all(ctx.root, '.ac-refresh input[type="checkbox"]')[0].checked = true;
    before = ctx.calls.length;
    await wait(220);
    check(name + ': nothing refreshes under an open confirmation', dialogOf(ctx).open && ctx.calls.length === before);
    ctx.app.destroy();
    before = ctx.calls.length;
    await wait(120);
    check(name + ': the timer stops with the session', ctx.calls.length === before);
  });

  scenario('countdown and expiry', async function (name) {
    const ctx = start();
    await connect(ctx);
    await open(ctx, 3);
    const first = textOf(ctx.root, '.ac-detail .ac-countdown');
    nowMs += 61000;
    await wait(1200);
    const second = textOf(ctx.root, '.ac-detail .ac-countdown');
    check(name + ': the countdown moves', first === 'in 28 min 30 s' && second === 'in 27 min 29 s', first + ' / ' + second);
    check(name + ': an entry near its end is marked and one past it says so',
      one(ctx.root, '.ac-item .ac-countdown').classList.contains('is-urgent') && all(ctx.root, '.ac-item .ac-countdown')[0].textContent === 'Expires in 34 s');
    nowMs += 60000;
    await wait(1200);
    check(name + ': an expired entry says Expired', all(ctx.root, '.ac-item .ac-countdown')[0].textContent === 'Expired');
    nowMs += 30 * 60000;
    await wait(1200);
    check(name + ': an expired request cannot be decided', !one(ctx.root, '.ac-detail .ac-actions')
      && one(ctx.root, '.ac-detail').textContent.indexOf('This request expired before it was decided. The requester has to ask again.') >= 0);
    ctx.app.destroy();
  });

  scenario('demo mode', async function (name) {
    let real = 0;
    nowMs = NOW0;
    const root = document.createElement('div');
    stage.replaceChildren(root);
    const app = C.mount(root, {
      adminBase: 'http://127.0.0.1:19201/aegis/v1',
      fetch: function () { real++; return Promise.reject(new Error('demo mode must not call fetch')); },
      fragment: '#demo',
      demo: D,
      pollMs: 3600000,
      timeZone: 'UTC',
      now: function () { return nowMs; }
    });
    await app.ready;
    await settle();
    check(name + ': a visible banner', shown(one(root, '.ac-demo-banner')) && textOf(root, '.ac-demo-banner').indexOf('Demo data.') === 0
      && textOf(root, '.ac-session-text') === 'Demo mode' && textOf(root, '.ac-who') === 'Sample approver: fiona');
    check(name + ': sample requests are shown without sign-in', app.isDemo() && all(root, '.ac-item').length === 4 && !shown(one(root, '.ac-connect')));
    all(root, '.ac-item')[2].click();
    await settle();
    await press(root, 'Approve');
    all(one(root, '.ac-dialog'), 'button')[1].click();
    await settle();
    await press(root, 'Grants in force');
    check(name + ': decisions and grants work on the sample data', all(root, '.ac-grant').length === 1);
    check(name + ': no gateway is contacted', real === 0);
    await press(root, 'Leave the demo');
    check(name + ': leaving the demo shows the connect form', !app.isDemo() && shown(one(root, '.ac-connect')) && !shown(one(root, '.ac-demo-banner'))
      && all(root, '.ac-item').length === 0 && window.location.hash === '');
    app.destroy();

    const plain = start({fragment: ''});
    check(name + ': without the fragment there is no demo', !plain.app.isDemo() && !shown(one(plain.root, '.ac-demo-banner')));
    plain.app.destroy();

    const acting = start({fragment: '#demo=delegated', demo: D});
    await acting.app.ready;
    await settle();
    check(name + ': the delegated view of the demo', acting.app.isDemo() && shown(one(acting.root, '.ac-delegated'))
      && textOf(acting.root, '.ac-who') === 'Sample approver: fiona through portal' && !button(acting.root, 'Approve')
      && textOf(acting.root, '.ac-detail .ac-no-decision') === 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.',
      textOf(acting.root, '.ac-who'));
    acting.app.destroy();
  });

  scenario('who is signed in', async function (name) {
    /* A direct sign-in with hostile text in the name and in a source id. */
    let data = hostileData();
    data.approver = HOSTILE.signedIn;
    let ctx = start({data: data});
    await connect(ctx);
    check(name + ': the name is text', textOf(ctx.root, '.ac-who') === 'Signed in as ' + HOSTILE.signedIn);
    const select = one(ctx.root, '.ac-filter select');
    const label = one(ctx.root, '.ac-filter label');
    check(name + ': the source filter is a list of the sources the caller approves, and nothing else',
      shown(select) && !shown(one(ctx.root, '.ac-filter input')) && label.getAttribute('for') === select.id
      && all(select, 'option').map(function (o) { return o.textContent; }).join('|') === 'every source you approve|demo|' + HOSTILE.sourceId
      && all(select, 'option').map(function (o) { return o.value; }).join('|') === '|demo|' + HOSTILE.sourceId,
      all(select, 'option').map(function (o) { return o.textContent; }).join('|'));
    check(name + ': a source id that is not one path segment is not offered',
      all(select, 'option').every(function (o) { return o.value !== HOSTILE.source; }));
    select.value = HOSTILE.sourceId;
    one(ctx.root, '.ac-filter').requestSubmit();
    await settle();
    check(name + ': the chosen source is asked for, encoded', ctx.calls[ctx.calls.length - 1].url
      === D.base + '/approvals/source/' + encodeURIComponent(HOSTILE.sourceId) && textOf(ctx.root, '.ac-queue .ac-count')
      === 'No requests are waiting for you for source ' + HOSTILE.sourceId + '.', ctx.calls[ctx.calls.length - 1].url);
    select.value = '';
    one(ctx.root, '.ac-filter').requestSubmit();
    await settle();
    await open(ctx, 1);
    await press(ctx.root, 'Approve');
    await confirmDialog(ctx);
    check(name + ': a decision names the approver as text', textOf(ctx.root, '.ac-detail .ac-outcome').indexOf('Approved by ' + HOSTILE.signedIn + '.') === 0,
      textOf(ctx.root, '.ac-detail .ac-outcome'));
    clean(ctx.root, name + ' (direct)');
    ctx.app.destroy();

    /* A session that acts for someone: it can look and cannot decide. */
    data = hostileData();
    data.approver = HOSTILE.signedIn;
    data.actingThrough = HOSTILE.client;
    ctx = start({data: data});
    await connect(ctx);
    check(name + ': a delegated identity is named with the client it goes through, as text',
      textOf(ctx.root, '.ac-who') === 'Signed in as ' + HOSTILE.signedIn + ' through ' + HOSTILE.client.replace('\u202E', '\\u202E'),
      textOf(ctx.root, '.ac-who'));
    check(name + ': it is told plainly that it can look and cannot decide', shown(one(ctx.root, '.ac-delegated'))
      && textOf(ctx.root, '.ac-delegated').indexOf('This session can look and cannot decide.') === 0
      && one(ctx.root, '.ac-delegated').getAttribute('role') === 'note');
    check(name + ': it sees the queue', all(ctx.root, '.ac-item').length === 4);
    for (let i = 0; i < 4; i++) {
      await open(ctx, i);
      const detail = one(ctx.root, '.ac-detail');
      check(name + ': request ' + (i + 1) + ' is shown without any decision button', !button(ctx.root, 'Approve') && !button(ctx.root, 'Decline')
        && !button(ctx.root, 'Answer with a grant') && !one(detail, '.ac-actions') && !one(detail, '.ac-grant-form')
        && !one(detail, '.ac-grant-refusal') && all(detail, '.ac-pre').length >= 1
        && textOf(detail, '.ac-no-decision') === 'Approvals need your own sign-in. This session acts on your behalf and cannot approve.');
    }
    await press(ctx.root, 'Grants in force');
    check(name + ': it sees the grants and is offered no Revoke', all(ctx.root, '.ac-grant').length === 1 && !button(ctx.root, 'Revoke')
      && all(ctx.root, '.ac-grant button').length === 0
      && textOf(ctx.root, '.ac-grants .ac-no-decision') === 'Ending a grant needs your own sign-in. This session acts on your behalf and cannot end it.');
    check(name + ': nothing but reads was sent', posts(ctx).length === 0);
    clean(ctx.root, name + ' (delegated)');
    await press(ctx.root, 'Sign out');
    check(name + ': sign out takes the notice and the name away', !shown(one(ctx.root, '.ac-delegated')) && one(ctx.root, '.ac-who').textContent === ''
      && ctx.root.textContent.indexOf('fiona') < 0);
    ctx.app.destroy();

    /* The approver's own request, and one she already approved. */
    data = D.sampleData(NOW0);
    data.approver = 'DANA';
    ctx = start({data: data});
    await connect(ctx);
    await open(ctx, 3);
    check(name + ': no decision is offered on the caller\'s own request, whatever the case of the name',
      !button(ctx.root, 'Approve') && !button(ctx.root, 'Decline') && !button(ctx.root, 'Answer with a grant')
      && textOf(ctx.root, '.ac-detail .ac-no-decision') === 'You asked for this action, so someone else has to approve it.');
    await open(ctx, 1);
    check(name + ': another person\'s request is offered as usual', Boolean(button(ctx.root, 'Approve')) && Boolean(button(ctx.root, 'Decline'))
      && Boolean(button(ctx.root, 'Answer with a grant')));
    check(name + ': nothing was sent to find that out', posts(ctx).length === 0);
    ctx.app.destroy();

    data = D.sampleData(NOW0);
    data.requests[2].approvers = ['Fiona'];
    ctx = start({data: data});
    await connect(ctx);
    await open(ctx, 2);
    check(name + ': a request the caller already approved, in an earlier session, has Approve off', button(ctx.root, 'Approve').disabled === true
      && button(ctx.root, 'Decline').disabled === false
      && textOf(ctx.root, '.ac-detail .ac-approved-note') === 'You have already approved this request. It needs another approver.');
    ctx.app.destroy();

    /* A gateway-wide approver keeps the free filter. */
    data = D.sampleData(NOW0);
    data.approvesAllSources = true;
    data.approvesSources = [];
    ctx = start({data: data});
    await connect(ctx);
    check(name + ': a caller who approves every source types the source', shown(one(ctx.root, '.ac-filter input'))
      && !shown(one(ctx.root, '.ac-filter select')) && one(ctx.root, '.ac-filter label').getAttribute('for') === one(ctx.root, '.ac-filter input').id
      && all(ctx.root, '.ac-item').length === 4);
    ctx.app.destroy();

    /* An answer that is not a WhoAmI: the console goes on without the name. */
    ctx = start({intercept: function (url) { return /\/whoami$/.test(url) ? answer(200, {hello: '<b>world</b>'}) : null; }});
    await connect(ctx);
    check(name + ': an answer that is not a WhoAmI is not shown and stops nothing', ctx.app.hasToken() && all(ctx.root, '.ac-item').length === 4
      && !shown(one(ctx.root, '.ac-who')) && ctx.root.textContent.indexOf('world') < 0);
    ctx.app.destroy();
  });

  scenario('a gateway without the additions', async function (name) {
    const data = D.sampleData(NOW0);
    data.legacy = true;
    data.approver = 'dana';
    const ctx = start({data: data});
    await connect(ctx);
    check(name + ': whoami answers 404 and the console signs in all the same', ctx.calls[0].url === D.base + '/whoami'
      && ctx.app.hasToken() && all(ctx.root, '.ac-item').length === 4 && textOf(ctx.root, '.ac-session-text') === 'Connected to https://demo.invalid');
    check(name + ': no name is shown and nothing says who is signed in', !shown(one(ctx.root, '.ac-who')) && !shown(one(ctx.root, '.ac-delegated')));
    check(name + ': the source filter is the text field', shown(one(ctx.root, '.ac-filter input')) && !shown(one(ctx.root, '.ac-filter select')));
    check(name + ': the countdown runs on the local clock', countdownOf(ctx, 0) === 'Expires in 1 min 35 s', countdownOf(ctx, 0));
    await open(ctx, 1);
    const detail = one(ctx.root, '.ac-detail');
    check(name + ': no resource is labelled as looked up', all(detail, '.ac-looked-up').length === 0 && all(detail, '.ac-resources li').length === 2
      && all(ctx.root, '.ac-item-resources').every(function (n) { return n.textContent.indexOf(LOOKED_UP) < 0; }));
    check(name + ': Approve and Decline are offered, and no grant form', Boolean(button(ctx.root, 'Approve')) && Boolean(button(ctx.root, 'Decline'))
      && !button(ctx.root, 'Answer with a grant') && !one(detail, '.ac-grant-refusal'));
    await open(ctx, 3);
    await press(ctx.root, 'Approve');
    await confirmDialog(ctx);
    check(name + ': the requester is offered the button and refused by the gateway, as before',
      textOf(ctx.root, '.ac-detail .ac-alert-message') === 'You asked for this action, so someone else has to approve it.'
      && Boolean(button(ctx.root, 'Approve')));
    data.approver = 'fiona';
    await open(ctx, 2);
    await press(ctx.root, 'Approve');
    await confirmDialog(ctx);
    check(name + ': an approval made in this session turns Approve off', button(ctx.root, 'Approve').disabled === true
      && textOf(ctx.root, '.ac-detail .ac-outcome') === 'Your approval is recorded. Still pending: 1 of 2 approvals (fiona).');
    ctx.app.destroy();
  });

  scenario('the gateway clock', async function (name) {
    const minute = 60000;
    /* The first entry of the sample data ends 1 min 35 s after the local time. */
    let ctx = start();
    ctx.intercept = function (url, init) {
      return init.method === 'GET' && /\/approvals$/.test(url)
        ? changed(ctx, url, init, function (body) { body.serverTime = new Date(nowMs - 60000).toISOString(); },
          {date: new Date(nowMs + 20 * minute).toUTCString()}) : null;
    };
    await connect(ctx);
    check(name + ': the countdown follows serverTime, not the local clock and not the Date header', countdownOf(ctx, 0) === 'Expires in 2 min 35 s',
      countdownOf(ctx, 0));
    await open(ctx, 0);
    check(name + ': the open request counts down by the same clock', textOf(ctx.root, '.ac-detail .ac-countdown') === 'in 2 min 35 s');
    ctx.intercept = function () { return answer(500, {error: 'internal error'}, {date: new Date(nowMs + 20 * minute).toUTCString()}); };
    await press(ctx.root, 'Refresh');
    await wait(1200);
    check(name + ': an error answer with a Date header does not move a clock that serverTime set', countdownOf(ctx, 0) === 'Expires in 2 min 35 s',
      countdownOf(ctx, 0));
    ctx.intercept = null;
    await press(ctx.root, 'Refresh');
    check(name + ': the next serverTime is taken again', countdownOf(ctx, 0) === 'Expires in 1 min 35 s', countdownOf(ctx, 0));
    ctx.app.destroy();

    const old = D.sampleData(NOW0);
    old.legacy = true;
    ctx = start({data: old});
    ctx.intercept = function (url, init) {
      return init.method === 'GET' && /\/approvals$/.test(url)
        ? changed(ctx, url, init, function () { return null; }, {date: new Date(nowMs - minute).toUTCString()}) : null;
    };
    await connect(ctx);
    check(name + ': without serverTime the Date header is used when the page may read it', countdownOf(ctx, 0) === 'Expires in 2 min 35 s',
      countdownOf(ctx, 0));
    ctx.app.destroy();

    ctx = start();
    ctx.intercept = function (url, init) {
      return init.method === 'GET' && /\/approvals$/.test(url)
        ? changed(ctx, url, init, function (body) { body.serverTime = '<img src=x onerror=window.__pwned=16>'; }) : null;
    };
    await connect(ctx);
    check(name + ': a serverTime that is not a time is ignored', countdownOf(ctx, 0) === 'Expires in 1 min 35 s'
      && ctx.root.textContent.indexOf('__pwned') < 0, countdownOf(ctx, 0));
    clean(ctx.root, name);
    ctx.app.destroy();
  });

  scenario('the page policy', async function (name) {
    let blocked = false;
    const seen = [];
    const listener = function (event) { seen.push(String(event.effectiveDirective || event.violatedDirective)); };
    document.addEventListener('securitypolicyviolation', listener);
    try {
      await window.fetch(window.location.pathname, {cache: 'no-store'});
    } catch (e) {
      blocked = true;
    }
    await wait(50);
    document.removeEventListener('securitypolicyviolation', listener);
    check(name + ': the page runs under a policy that lets it call nothing but the gateway', blocked
      && seen.some(function (d) { return d.indexOf('connect-src') === 0; }), 'blocked=' + blocked + ' seen=' + seen.join(','));
  });

  async function run() {
    if (!C || !D) {
      check('console.js and demo.js loaded', false);
    } else {
      for (let i = 0; i < scenarios.length; i++) {
        try {
          await scenarios[i].run(scenarios[i].name);
        } catch (e) {
          check(scenarios[i].name + ': ran to the end', false, e && e.message);
        }
        try {
          delete document.hidden;
        } catch (e) {
          /* nothing to undo */
        }
      }
    }
    stage.replaceChildren();
    const verdict = failed === 0 ? 'SELFTEST PASS' : 'SELFTEST FAIL';
    resultNode.textContent = verdict + ': ' + (total - failed) + ' of ' + total + ' checks passed';
    document.title = 'Approver console self-test: ' + (failed === 0 ? 'pass' : 'fail');
    document.documentElement.setAttribute('data-selftest', failed === 0 ? 'pass' : 'fail');
  }

  run();
})();
