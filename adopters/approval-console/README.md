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
# Approver console

A small web page that shows a person the approval requests waiting for them and lets them decide.
It is a reference client for the [Approvals API](../../docs/APPROVALS-API.md): three static files
and no server of its own.

| | |
| --- | --- |
| What it is | `index.html`, `console.css`, `console.js` and `demo.js`. Plain HTML, CSS and JavaScript. No framework, no build step, no package, no CDN, no external font, no analytics |
| What it does | Says who is signed in, lists the pending requests the approver may decide, shows one request in full, approves, declines, answers with a time-boxed grant, lists the grants in force and revokes one |
| What it is not | It is not part of the gateway. The gateway serves no user interface. An operator hosts these files, or copies the logic into a portal |
| Who decides | The approver, with their own credential, in a call from their own browser to the gateway. The console holds no shared credential and no service account |
| Where the rules live | In the gateway. The console checks nothing that matters. It shows what the API returns and sends what the approver chose |

## Screenshots

The pictures are taken from the real page in [demo mode](#demo-mode), which shows built-in sample
data under a banner and contacts no gateway.

A request that a client made for a user. The call named the job by its id. The gateway looked up
the name, and the screen says so:

![The queue on the left and one MUTATE request on the right, with one resource labelled as looked up by the gateway](screenshots/desktop-request.png)

A DESTRUCTIVE request with the preview the gateway ran, a quorum of two, and the reason it cannot
be answered with a grant:

![A DESTRUCTIVE request with a red class label, a warning, the resources, the preview, the quorum and the reason there is no grant form](screenshots/desktop-destructive.png)

Every decision is confirmed in words. The answer of the API is shown as it is:

![The confirmation restates the tool, the class, the resources and the requester](screenshots/desktop-confirm.png)

![After the first approval of two: still pending, 1 of 2](screenshots/desktop-outcome.png)

A grant form, bounded by the limits the gateway gave for this request:

![The grant form with a lifetime and a number of uses, under the sentence that names the limits](screenshots/desktop-grant.png)

A session that acts for someone else can look and cannot decide:

![A notice that the session can look and cannot decide, and a request without decision buttons](screenshots/desktop-delegated.png)

The connect form and the grants in force:

![The connect form: gateway admin base URL and token](screenshots/desktop-connect.png)

![One grant in force with its uses, its end and a Revoke button](screenshots/desktop-grants.png)

At 390 px wide:

<p>
  <img src="screenshots/phone-queue.png" width="250" alt="The queue on a phone">
  <img src="screenshots/phone-destructive.png" width="250" alt="A DESTRUCTIVE request on a phone">
  <img src="screenshots/phone-confirm.png" width="250" alt="The confirmation on a phone">
</p>

## Try it

Demo mode needs only Python 3.10 or newer:

```bash
python serve.py
```

Open `http://127.0.0.1:19200/#demo`. Nothing is sent anywhere.

The full demo needs the gateway jar and Java 17 or newer. It starts a backend, the gateway and
the console on this computer and opens four requests to decide:

```bash
python demo/run_demo.py --jar ../../aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar
```

It prints the address of the console and one token for each of three people. The tokens are
random, made at start and valid for that run only. Open the address, paste the token of `fiona`,
and decide. Sign out and paste the token of `gary` to complete the quorum. Paste the token of
`dana` to see that she is offered no decision on her own requests. Ctrl+C stops everything.

| Port | Process |
| --- | --- |
| 19200 | `serve.py`, the console |
| 19201 | the gateway, with [`demo/aegis-console-demo.yaml`](demo/aegis-console-demo.yaml) |
| 19202 | [`demo/demo_backend.py`](demo/demo_backend.py), four jobs kept in memory |

## What the screen shows

Everything comes from the fields of the API. Nothing is added.

| On the screen | Field of the API |
| --- | --- |
| Who is signed in, in the header. A client that acts for a user is named with it: "alice through litellm" | `GET /whoami`: `effectiveSubject`, `actor`, `delegated` |
| The source filter. A caller who approves only some sources chooses from those. A caller who approves every source types an id | `GET /whoami`: `approvesAllSources`, `approvesSources` |
| Tool | `tool` |
| Class, as a label. `DESTRUCTIVE` is red, spelled out, repeated in a banner and in the confirmation | `toolClass` |
| Source | `source` |
| Resources. A name the gateway read from the backend carries the label "looked up by the gateway", in the queue, in the request and in the confirmation. A name without the label came with the call | `resources`, `resolvedResources` |
| Asked by, and through which client | `effectiveSubject`, `actor`, `actorChain` |
| Arguments, as JSON | `evidence.arguments` |
| Dry-run preview, and who ran it. Without one: "This request has no dry-run preview." | `evidence.preview`, `receiptOrigin` |
| Request id of the call | `correlationId` |
| Expires, as a countdown by the gateway's clock and a time | `expiresAt`, `serverTime` |
| Approvals needed and who has approved | `approvalsNeeded`, `approvers` |
| The grant form with its limits, or the reason the request cannot be granted | `grantable` |
| Technical details, closed by default | `id`, `createdAt`, `issuer`, `traceId`, `argsDigest`, `binding` |

The queue is the answer of `GET /approvals`, or of `GET /approvals/source/{source}` when a source
is chosen in the filter. It is shown oldest first, with a count. It refreshes when asked and
every 15 seconds. The timer stops while the tab is hidden and while a confirmation is open.

Before a confirmation is shown, the console reads the request once more. If the request was
decided in the meantime, or if its arguments, resources or preview changed, the approver is shown
the current state and no confirmation. The same happens when the limits of a grant changed.

### What is offered, and what is left out

After sign-in the console asks the gateway who the caller is (`GET /whoami`). It uses the answer
to leave out what the gateway would refuse. The words in place of a button are those of
[section 3 of the Approvals API](../../docs/APPROVALS-API.md#3-error-to-screen-message) for the
refusal the gateway would give.

| Case | What the screen does |
| --- | --- |
| The identity is delegated: a token with an `act` claim, or an identity that a client asserts | A notice says that the session can look and cannot decide. No request has Approve, Decline or a grant form, and no grant has Revoke |
| The request is the caller's own: the caller is its `actor`, its `effectiveSubject` or a party of its `actorChain` | No decision buttons. "You asked for this action, so someone else has to approve it." Names are compared as the gateway compares them, without case |
| A quorum request that the caller has already approved | Approve is switched off. Decline stays |
| `grantable.allowed` is true | "Answer with a grant" opens a form. The lifetime and the number of uses are bounded by `maxTtlSeconds` and `maxUses`, and a value outside them is not sent |
| `grantable.allowed` is false | No form. The message for `grantable.reason`, and the gateway's own text behind it |
| The request has no `grantable` | No form and no sentence about grants. The gateway sends none to the requester, to a delegated identity, or for a request that is no longer pending |

Leaving a button out is a convenience and not a control. The gateway checks every decision, and
a button that is offered can still be refused. The refusal is then shown.

A gateway from before these additions answers 404 to `GET /whoami`. The console then works
without them: no name in the header, a typed source filter, Approve and Decline on every request,
no label on a resource, the countdown by the `Date` header when the gateway exposes it and by the
clock of the browser when it does not, and no grant form, because such a gateway sends no
`grantable`.

Two things the API does not give a console:

- **The sources of a gateway-wide approver.** `whoami` says that the caller approves every source
  and does not list them. The filter is then a text field, with the sources seen in the queue as
  suggestions.
- **An origin list for the admin API alone.** `server.allowedOrigins` is one list for the MCP
  handler and the admin API. [Gateway configuration](#gateway-configuration) shows what that
  means and how `host.cors.routes` contains it.

### Messages

An answer that is not a success is shown with the message of
[section 3 of the Approvals API](../../docs/APPROVALS-API.md#3-error-to-screen-message), followed
by the text the gateway sent. A status number is never shown. A unit test reads the table from
the document, checks every row, and checks that the console has no row the document lacks.

Three cases have no row, because no row can describe them. The console words them itself:

| Answer | Message |
| --- | --- |
| No answer, or an answer the browser may not read | The gateway did not answer. Check the address and your network. If both are right, the address of this page may not be registered with the gateway. |
| A 5xx answer with a text the table does not have | Something went wrong on the gateway. |
| Anything else | The gateway refused this request. |

A 401 clears the token, removes everything that was read from the page and shows the connect form.
A 429 is shown with the number of seconds from `Retry-After`, and the timed refresh waits that long.

## Security model

- **The token.** It is typed or pasted into a password field. When Connect is pressed the field
  is emptied and the token is kept in one JavaScript variable. It is sent in the `Authorization`
  header of calls to the gateway and nowhere else. It is never written to `localStorage`,
  `sessionStorage`, a cookie, the URL, the browser console or a message. Sign out, a 401 and
  leaving the page clear it. Reloading the page signs out.
- **No stored session.** Nothing is kept between visits. There is no "remember me".
- **The gateway decides.** A decision is a call that carries the approver's own token. The
  gateway checks the approver group, separation of duties and the quorum, and writes the journal.
  Nothing can be approved from a notification, a link or the console alone. What the console
  learns from `whoami` and `grantable` only removes buttons. It never adds a permission.
- **Text from the gateway is untrusted.** Tool names, arguments, resources, previews, names of
  people and clients, source ids and the reason in `grantable` can hold markup chosen by an
  attacker. The console writes them with `textContent` into elements it creates itself, from a
  fixed list of element names. It never parses markup. Characters that cannot be seen (control
  characters, zero-width characters, direction marks) are shown as `\uXXXX`, so a name cannot hide
  part of itself.
- **Content-Security-Policy.** The page runs under
  `default-src 'none'; script-src 'self'; style-src 'self'; connect-src <the gateway origin>; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`.
  It can load its own scripts and style sheet and call one gateway. It cannot be framed, cannot
  post a form and cannot call any other address, its own server included.
- **The console origin and the MCP endpoint.** The console calls the admin API and never the MCP
  endpoint. Its origin still has to be in `server.allowedOrigins`, and that list is shared by the
  MCP handler. With `host.cors.routes: [admin]` the gateway's own listener refuses the console
  origin on the MCP path before it reads a credential. Without that line the origin is open on
  the MCP endpoint in one of three ways, listed under
  [Gateway configuration](#gateway-configuration).
- **The link in a notification.** A link may carry an approval request id, and a source id, in the
  URL fragment: `#request=apr_...`. An id is not a secret. Anything else in the fragment is ignored
  and removed from the address bar at once. A link never carries a token and the console never
  reads one from a URL.
- **Plain http.** For an address that is plain http and not on this computer, the console warns
  that the token would cross the network unencrypted, and connects only after a tick.
- **What it does not defend against.** Someone who can change the files on the web server, a
  browser extension that reads pages, or malware on the approver's computer can read the token
  while it is in memory. Host the files where only trusted people can change them, and give
  approvers short-lived tokens.

## How to host it

1. Copy `index.html`, `console.css`, `console.js` and `demo.js` to a web server that serves them
   over https. Leave out `demo.js` and its `<script>` line to remove demo mode.
2. In `index.html`, change the two lines that name the gateway: the origin after `connect-src`,
   and the admin base URL in `aegis-admin-base`.
3. Send these response headers with the files:

   ```text
   Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src https://gateway.example.org; base-uri 'none'; form-action 'none'; frame-ancestors 'none'
   X-Content-Type-Options: nosniff
   Referrer-Policy: no-referrer
   Cache-Control: no-store
   ```

   The policy is also in a `<meta>` element of `index.html`, so it applies on a host that cannot
   set headers. A `<meta>` element cannot carry `frame-ancestors`. Only the header stops the page
   from being framed, so send the header where the host allows it.
4. Add the origin of the console to the gateway configuration (next section).

[`serve.py`](serve.py) does steps 2 and 3 for a trial on one computer. It listens on 127.0.0.1
only, refuses any other `Host`, serves only `.html`, `.css`, `.js` and `.png` files of this
folder, and takes `--admin-base` to serve the page for another gateway without editing the file.
It is a development convenience and not a production server.

To fold the console into a portal, load `console.js` and call
`AegisConsole.mount(element, {adminBase, fetch})`. The pure functions (`messageFor`,
`requestViewModel`, `whoViewModel`, `formatCountdown`, `confirmationText` and others) can be used
without the screen.

## Gateway configuration

The browser calls the admin API directly, so no other server sees the token. The gateway has to
accept the origin of the console in two places, and should accept it on the admin route only:

```yaml
server:
  allowedOrigins: ["https://console.example.org"]     # origin admission of the MCP and admin handlers
host:
  cors:
    allowedOrigins: ["https://console.example.org"]   # preflight and CORS response headers
    routes: [admin]                                   # the admin route only: the MCP route refuses this origin
    allowedMethods: [GET, POST]                       # optional: all the console uses
    allowedHeaders: [Authorization, Content-Type]     # optional: all the console sends
    exposedHeaders: [Retry-After]                     # optional: the wait time after a 429
```

An origin is the scheme, the host and the port, with no path and no trailing slash. The complete
file used by the tests is [`demo/aegis-console-demo.yaml`](demo/aegis-console-demo.yaml). It also
shows a quorum, grants, a preview on hold and a resource lookup. The reference for these keys is
[Cross-origin access for the admin API only](../../docs/CONFIGURATION.md#cross-origin-access-for-the-admin-api-only).

What a live gateway answers. `tests/e2e_console.py` asserts the first and the last row on every
run, and `tests/corscheck.html` shows the first row in a real browser. The three rows between
them were observed once with the same jar, by changing the example configuration:

| Configuration | Admin route, from the console origin | MCP route, from the console origin |
| --- | --- | --- |
| Both origin lists and `routes: [admin]` | Preflight 204 with `Access-Control-Allow-Origin`. The call answers and the page can read it, errors and a 429 included | Preflight 403 `CORS preflight not allowed`. A call answers 403 `origin not allowed` before the credential is read, even with a good token. No CORS header. It is the answer a stranger's origin gets |
| Both origin lists, no `routes` | As above | The origin is a browser origin on the MCP route as well |
| `server.allowedOrigins` only | Preflight 403 `CORS preflight not allowed`. The browser never sends the call | Preflight 403. A request without a preflight is accepted by the MCP handler if it carries a valid credential. The page cannot read the answer |
| `host.cors` only | The gateway does not start: `host.cors.allowedOrigins must be a subset of server.allowedOrigins` | |
| A page on any other origin | 403, no CORS header. The page cannot read `origin not allowed` | 403, no CORS header |

`server.allowedOrigins` still opens the MCP handler to the console origin in three cases. In each
of them a request also needs a valid credential, and the console holds one only while an approver
is signed in:

1. **`host.cors` without `routes`.** The console origin is a full browser origin on the MCP
   endpoint: preflights pass and a page on that origin can read the answers. Add `routes: [admin]`.
2. **No `host.cors` at all.** This is the layout of a console served from the same origin as the
   admin path, behind a reverse proxy. A browser still sends `Origin` on a `POST`, so the origin
   has to stay in `server.allowedOrigins`, and the MCP handler then accepts a request that carries
   it. The gateway sends no CORS header and refuses the preflight, so a page on another origin
   gains nothing, and a page on that origin is same-origin with the proxy anyway. Keep the MCP
   path off that proxy if the console does not need it.
3. **Behind Apache Knox, or another embedding host.** `host.cors` does not exist there. The MCP
   handler accepts the origin in the same way, and cross-origin access is whatever that front
   door allows. Serve the console from the same origin as the admin path, set `connect-src` to
   `'self'`, and keep the origin in `server.allowedOrigins`. This layout was not run for this
   README.

More notes:

- Without the three optional lines the gateway uses its defaults (`GET`, `POST`, `DELETE`, and the
  MCP headers besides `Authorization` and `Content-Type`). The console works with them.
- `allowCredentials` stays `false`. The console sends no cookie.
- `exposedHeaders: [Date]` is no longer needed. The countdown takes the gateway's clock from
  `serverTime` in the list and read answers.
- The CORS settings cover both listeners. With `host.adminListen`, the admin base URL is that
  listener's address. A separate listener decides who can reach the admin API on the network. It
  does not change the origin checks, so use it together with `routes: [admin]` and not in its
  place.

## Link to it from a notification

The gateway can post a signed event when a request opens (`approval.notify`, see
[Telling the approvers](../../docs/CONFIGURATION.md#telling-the-approvers)). A receiver, such as
[`approval_notify_receiver.py`](../hooks/approval_notify_receiver.py), can put a link to the
console into the mail or chat message it sends:

```python
link = "https://console.example.org/#request=" + event["approvalRequestId"]
```

The approver opens the link, signs in, and the console opens that request. Add `&source=<id>` to
show that source's queue next to it. A source the approver does not approve is not asked for. The
id goes in the fragment, which a browser does not send to the web server. Never put a token in the
link.

## Demo mode

`index.html#demo` shows four sample requests and one grant under a banner that says "Demo data".
The console is given a stand-in for the gateway that lives in the page ([`demo.js`](demo.js)).
It makes no network call, and approving, declining, granting and revoking change only the sample
data. `#demo=request`, `#demo=destructive`, `#demo=confirm`, `#demo=outcome`, `#demo=grant`,
`#demo=grants` and `#demo=delegated` open one view each; the screenshots use them.

## Tests

Three kinds, none of which installs anything.

**Unit tests** of the pure logic, the client and the demo stand-in. They need the built-in test
runner of Node 20 or newer, and were run with Node 24:

```bash
node --test
```

**End to end** against the real gateway jar, on 127.0.0.1. The script starts the backend, the
gateway and `serve.py`, opens requests through the MCP endpoint as a requester, and then makes
every call the console makes with a real preflight and the console's `Origin`: who am I, list,
list by source, read, approve as the requester (403), approve, quorum progress, decline, grant,
list grants, revoke, a bad token (401). It asserts each status and the fields `console.js` reads,
and that the MCP route refuses the console origin.

It also starts the gateway a second time with
[`tests/aegis-console-refusals.yaml`](tests/aegis-console-refusals.yaml), for the answers the demo
configuration cannot give: a grant refused for a quorum, a grant refused for a call that names no
resource, a grant that runs out of time, a 429 with `Retry-After` after too many rejected
credentials (`host.limits`), an approver for some sources only, and a delegated identity that
reads a queue and cannot decide.

```bash
python tests/e2e_console.py --jar ../../aegis-gateway/target/aegis-gateway-2.0.0-SNAPSHOT-all.jar \
  --node node --edge "/path/to/msedge-or-chrome"
```

`--node` also feeds the answers the gateways gave to `console.js`
([`tests/check_recorded.js`](tests/check_recorded.js)). `--edge` also runs the two browser checks
below. Both are optional.

Two answers are not produced against a live gateway, because a gateway has to be broken to give
them: a 500, and the 503 of a journal that cannot be written. The unit tests and the browser
self-test cover what the console does with them. Closing the Safari / screen-reader / live-5xx
coverage gap without a Mac relies on that unit and self-test coverage, together with the browser
and accessibility limitations stated below.

**In a real browser.** Two pages, served by `serve.py` so that they run under the policy:

- `tests/selftest.html` mounts the console against the stand-in with hostile text in tool names,
  arguments, previews, resources and names, and in the fields of `whoami`, `grantable` and
  `resolvedResources` (`<img src=x onerror=...>`, `<script>`, direction marks). It drives every
  view and checks that the text is shown as text and that no element or attribute came from the
  data. It also checks the token handling, the 401 path, sign out, the deep link, the timer, the
  gateway clock, a delegated session, a gateway without the additions, and demo mode.
- `tests/corscheck.html#base=<admin base URL>` calls a running gateway with no credential. The
  browser sends its own preflight. A readable 401 on the admin route shows that the CORS settings
  and the page policy agree. A call to the MCP route of the same gateway has to fail without the
  page policy stopping it, which shows that the gateway refused it. A call to any other address
  has to be blocked by the page policy.

Each page writes `SELFTEST PASS` or `CORSCHECK PASS` into itself. To read the result without a
window, in a Chromium browser:

```bash
msedge --headless=new --disable-gpu --virtual-time-budget=40000 --dump-dom http://127.0.0.1:19200/tests/selftest.html
```

In any other browser, open the page and read its first line.

## Browsers

The console uses `fetch`, `async` functions, `<dialog>` and `replaceChildren`, with no
transpiling. That means current Chromium browsers, Firefox and Safari 15.4 or newer.

| Browser | What was run |
| --- | --- |
| Microsoft Edge 159 (Chromium), headless | The self-test, the cross-origin check, and signed-in sessions against two live gateways |
| Google Chrome (Chromium), headless | The self-test and the cross-origin check |
| Mozilla Firefox 153, headless | The self-test and the cross-origin check |
| Safari 15.4+ (WebKit) | Not run on the systems that ran these checks (no Mac in the maintainer test matrix). Supported by API surface (`fetch`, `<dialog>`, `replaceChildren`); a maintainer with Safari should run `tests/selftest.html` and `tests/corscheck.html` before treating Safari as verified |

## Accessibility

No real screen reader (VoiceOver, NVDA, or JAWS) was available on the systems that ran these
checks, so the console has not been confirmed with one. Until a maintainer confirms that pass,
treat screen-reader support as scripted-check only. These checks were made by script in a real
browser, with real key presses, on every view at 1400 px and on the queue and a request at
390 px:

| Check | Result |
| --- | --- |
| Tab reaches every control, each once, in the order of the page | Yes, forwards and backwards |
| A visible focus indicator | A 3 px ring on every control, whole, with a contrast of at least 3 to 1 against what is behind it |
| A role and an accessible name on every control | Yes, read from the browser's accessibility tree |
| Changes are announced | One polite live region announces the length of the queue and every outcome. Errors are alerts. Countdowns are not announced every second |
| The confirmation | A modal dialog named by its title and described by the sentence that restates the request. It opens on Cancel. Tab and Shift+Tab stay in it. Escape closes it. The focus returns to the button that opened it |
| Contrast | Every text and background pair on the screen is at least 4.5 to 1 (3 to 1 for large text and for the edges of controls), computed from the colours the browser used |
| Reduced motion | With the preference set, nothing moves |
| Narrow windows | No sideways scrolling at 390 px and at 320 px |

These checks found four defects, which are fixed: a scrolling block had a name and no role, so
the name was not read; the ring of the skip link was cut by the top of the window; a control that
the keyboard brought into view could sit under the demo banner or lose part of its ring at the
window edge; and Tab could leave the confirmation for the browser's own controls. A fifth was
found by reading the code and is fixed and checked as well: a field that a form refused was not
marked as invalid.

## Files

| File | What |
| --- | --- |
| `index.html`, `console.css`, `console.js` | The console |
| `demo.js` | Demo mode: sample data and the stand-in for the admin API |
| `serve.py` | Loopback-only static server with the security headers, for a trial |
| `demo/aegis-console-demo.yaml` | Gateway configuration for the demo and the tests |
| `demo/demo_backend.py` | Stand-in backend: list, read, stop and delete a job |
| `demo/run_demo.py` | Starts the demo and prints the tokens to sign in with |
| `tests/console.test.js` | Unit tests |
| `tests/e2e_console.py`, `tests/check_recorded.js` | End-to-end test |
| `tests/aegis-console-refusals.yaml` | Second gateway configuration of the end-to-end test. Not an example to copy |
| `tests/selftest.html`, `tests/selftest.js` | Browser self-test |
| `tests/corscheck.html`, `tests/corscheck.js` | Browser check of CORS, the MCP route and the page policy |
| `screenshots/` | The pictures above |
