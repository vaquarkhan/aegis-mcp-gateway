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
 * Real-browser check of the path between the console and a running gateway (tests/corscheck.html).
 *
 * It holds no credential. It sends the calls the console sends, with an Authorization header
 * whose value is a fixed text that no gateway accepts. A browser sends a preflight before such a
 * call, so an answer that the page can read (401, authentication required) shows three things:
 * the gateway's CORS settings accept this page's origin on the admin route, they accept the
 * methods and headers the console uses, and the page policy allows the gateway.
 *
 * It then calls the MCP route of the same gateway. With host.cors.routes: [admin] the gateway
 * refuses this page's origin there, so the browser reports a failed request and the page reads
 * nothing. The page policy allows the address, so the refusal is the gateway's and not the
 * page's. A call to any other address has to be stopped by the page policy.
 *
 * The fragment names the admin base URL and, when the MCP path is not /mcp, the MCP URL:
 *
 *     corscheck.html#base=http://127.0.0.1:19201/aegis/v1
 *     corscheck.html#base=https://gateway.example.org/aegis/v1&mcp=https://gateway.example.org/tools
 */
(function () {
  'use strict';

  const C = window.AegisConsole;
  const logNode = document.getElementById('corscheck-log');
  const resultNode = document.getElementById('corscheck-result');
  let failed = 0;
  let total = 0;

  function check(name, ok, detail) {
    total++;
    if (!ok) {
      failed++;
    }
    const line = document.createElement('li');
    line.textContent = (ok ? 'PASS ' : 'FAIL ') + name + (detail === undefined ? '' : ' :: ' + String(detail).slice(0, 300));
    logNode.appendChild(line);
  }

  function wait(ms) {
    return new Promise(function (resolve) { window.setTimeout(resolve, ms); });
  }

  function clientFor(base) {
    return C.createClient({
      base: base,
      fetch: function (url, init) { return window.fetch(url, init); },
      getToken: function () { return 'corscheck-is-not-a-credential'; },
      timeoutMs: 8000
    });
  }

  /** The values of the fragment: base=<admin base URL> and, optionally, mcp=<MCP URL>. */
  function readFragment() {
    const out = {base: '', mcp: ''};
    window.location.hash.replace(/^#/, '').split('&').forEach(function (part) {
      const eq = part.indexOf('=');
      const key = eq < 0 ? part : part.slice(0, eq);
      let value = '';
      try {
        value = decodeURIComponent(eq < 0 ? '' : part.slice(eq + 1));
      } catch (e) {
        value = '';
      }
      if (key === 'base' || key === 'mcp') {
        out[key] = value;
      }
    });
    return out;
  }

  /** A request a browser sends without a preflight. True when the page could read no answer. */
  async function unreadable(url) {
    try {
      await window.fetch(url, {
        method: 'POST', mode: 'cors', credentials: 'omit', cache: 'no-store', redirect: 'error', referrerPolicy: 'no-referrer',
        headers: {'Content-Type': 'text/plain'}, body: '{}'
      });
      return false;
    } catch (e) {
      return true;
    }
  }

  async function run() {
    const wanted = readFragment();
    const target = C.parseAdminBase(wanted.base);
    const mcp = C.parseAdminBase(wanted.mcp !== '' ? wanted.mcp : target.ok ? target.origin + '/mcp' : '');
    if (!target.ok) {
      check('the fragment names the admin base URL', false, target.error);
    } else if (!mcp.ok || mcp.origin !== target.origin) {
      check('the MCP URL is on the gateway the admin base URL names', false, mcp.ok ? mcp.origin : mcp.error);
    } else {
      const blockedDirectives = [];
      document.addEventListener('securitypolicyviolation', function (event) {
        blockedDirectives.push(String(event.effectiveDirective || event.violatedDirective) + ' ' + String(event.blockedURI));
      });
      const client = clientFor(target.base);
      const fakeId = 'apr_' + '0'.repeat(32);
      const readable = function (res) { return res.status === 401 && res.error === 'authentication required'; };

      /* ---- the admin route answers this page ---- */
      let res = await client.call('GET', C.paths.queue(''));
      check('admin route, GET with an Authorization header: preflight passed and the answer is readable',
        readable(res), 'status ' + res.status + ' error "' + res.error + '"');
      check('the answer maps to the sign-in message', C.messageFor(res.status, res.error, 'list', null).message === 'Your sign-in has expired. Sign in again.');

      res = await client.call('GET', C.paths.whoami());
      check('admin route, GET whoami: preflight passed and the answer is readable', readable(res), 'status ' + res.status);

      res = await client.call('POST', C.paths.approve(fakeId));
      check('admin route, POST without a body: preflight passed and the answer is readable', readable(res), 'status ' + res.status);

      res = await client.call('POST', C.paths.grant(fakeId), {ttlSeconds: 600, maxUses: 3});
      check('admin route, POST with a JSON body: preflight passed and the answer is readable', readable(res), 'status ' + res.status);

      /* ---- the MCP route refuses this page ---- */
      res = await clientFor(mcp.base).call('POST', '', {jsonrpc: '2.0', id: 1, method: 'tools/list'});
      check('MCP route, POST with an Authorization header and a JSON body: the gateway refuses the preflight and the page reads nothing',
        res.status === 0 && res.error === '' && res.body === null, 'status ' + res.status + ' error "' + res.error + '"');

      res = await clientFor(mcp.base).call('GET', '');
      check('MCP route, GET with an Authorization header: the gateway refuses the preflight and the page reads nothing',
        res.status === 0 && res.body === null, 'status ' + res.status);

      check('MCP route, a request that needs no preflight: the gateway answers without a CORS header and the page reads nothing',
        await unreadable(mcp.base));

      await wait(100);
      const before = blockedDirectives.length;
      check('the page policy stopped none of these calls, so the refusals on the MCP route are the gateway\'s', before === 0,
        blockedDirectives.join(' | '));

      res = await client.call('GET', C.paths.queue(''));
      check('the gateway still answers this page on the admin route', readable(res), 'status ' + res.status);

      /* ---- every other address is stopped by the page ---- */
      const elsewhere = new URL(target.base);
      elsewhere.port = String((Number(elsewhere.port || 443) % 60000) + 7);
      res = await clientFor(elsewhere.origin + elsewhere.pathname).call('GET', C.paths.queue(''));
      await wait(100);
      check('a call to another address is stopped by the page policy', res.status === 0
        && blockedDirectives.slice(before).some(function (d) { return d.indexOf('connect-src') === 0; }),
        'status ' + res.status + ' ' + blockedDirectives.slice(before).join(' | '));

      let sameOrigin = false;
      try {
        await window.fetch(window.location.pathname, {cache: 'no-store'});
      } catch (e) {
        sameOrigin = true;
      }
      check('a call to the console server itself is stopped too', sameOrigin);
    }
    const verdict = failed === 0 ? 'CORSCHECK PASS' : 'CORSCHECK FAIL';
    resultNode.textContent = verdict + ': ' + (total - failed) + ' of ' + total + ' checks passed';
    document.title = 'Approver console browser check: ' + (failed === 0 ? 'pass' : 'fail');
  }

  run();
})();
