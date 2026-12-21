/* Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0.
 * Explicitly selected by FirefoxBrowserQualificationTest; Node built-ins only.
 * Never connect to an existing browser. Never log capabilities or protocol bodies.
 */
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { createInterface } from 'node:readline';
import { join } from 'node:path';
import { cleanupBrowserResources } from './browser-resource-cleanup.mjs';
import { browserQualificationFinalizer } from './browser-qualification-result.mjs';
import { observeSession } from './session-observer.mjs';

const lines = createInterface({ input: process.stdin });
const iterator = lines[Symbol.asyncIterator]();
const receive = async () => (await iterator.next()).value;
const config = JSON.parse(await receive());
const root = process.argv[2];
let profile;
let firefox, socket, foreign;
let browserVersion;
let functionalPassed = false;
let timedOut = false;
let sequence = 0;
const pending = new Map();
const requests = [];
const checks = [];
let onAuthRequired;
const pass = name => { checks.push(name); console.log('PASS ' + name); };
const control = async command => { console.log(command); return receive(); };
const bounded = (promise, label, ms = 10000) => {
  let timer;
  return Promise.race([promise, new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(label + ' deadline exceeded')), ms);
  })]).finally(() => clearTimeout(timer));
};
const command = (method, params = {}) => bounded(new Promise((resolve, reject) => {
  const id = ++sequence;
  pending.set(id, { resolve, reject });
  socket.send(JSON.stringify({ id, method, params }));
}), method);
const evaluate = async (context, expression) => {
  const value = await command('script.evaluate', {
    target: { context }, expression: `(async () => JSON.stringify(await (${expression})))()`, awaitPromise: true,
  });
  if (value.type !== 'success') { throw new Error('Browser evaluation failed'); }
  return value.result.type === 'undefined' ? undefined : JSON.parse(value.result.value);
};
const waitFor = async (context, expression, label) => {
  const deadline = performance.now() + 8000;
  while (performance.now() < deadline) {
    if (await evaluate(context, expression)) { return; }
    await new Promise(resolve => setImmediate(resolve));
  }
  throw new Error('Browser condition not reached: ' + label);
};
const navigate = (context, url) => command('browsingContext.navigate', { context, url, wait: 'complete' });
// Equivalent to same-tab F5, not a client-side route transition.
const reload = async context => {
  await command('browsingContext.reload', { context, wait: 'complete' });
  assert.equal(await evaluate(context, `performance.getEntriesByType('navigation')[0]?.type === 'reload'`), true);
};
const raw = (base, path, headers, body = '') => new Promise((resolve, reject) => {
  const req = request(new URL(path, base), { method: body ? 'POST' : 'GET', headers }, res => {
    res.resume(); res.on('end', () => resolve(res.statusCode));
  });
  req.on('error', reject); req.end(body);
});
const storageClean = (context, signedIn = false) => evaluate(context, `(async () =>
  sessionStorage.length === 0 && document.cookie === '' && (await indexedDB.databases()).length === 0 &&
  (await caches.keys()).length === 0 && (await navigator.serviceWorker.getRegistrations()).length === 0 &&
  (${signedIn ? 'window.__bestieSession.refreshOnly()' : 'localStorage.length === 0'}))()`);
const emptyStorage = async context => assert.equal(await storageClean(context), true, 'Expected empty browser storage');
const localStorageOnly = async context => {
  await waitFor(context, 'window.__bestieSession.refreshOnly()', 'sole localStorage entry matches the signed refresh response');
  assert.equal(await storageClean(context, true), true, 'Only the refresh JWT may use browser storage');
};
const pairForm = `!!document.querySelector('input[aria-label="Pairing credential"]')`;
const signInForm = `!!document.querySelector('input[name="username"]')`;
const managementReady = `!!document.querySelector('nav[aria-label="Bestie navigation"]')`;
const activity = '/api/bestie/activity';
const refreshPath = '/api/bestie-session/refresh';
const probe = (context, ...args) => evaluate(context, `window.__bestieSession.probe(...${JSON.stringify(args)})`);
const accessAuthorization = context => evaluate(context, 'window.__bestieSession.accessAuthorization()');
const reloadSession = async (context, ready) => {
  await reload(context);
  await waitFor(context, ready, 'same-tab reload restores signed-in UI');
  await localStorageOnly(context);
  assert.deepEqual(await evaluate(context, 'window.__bestieSession.refresh()'),
    { fromStorage: true, status: 200, rotated: true, changedJti: true },
    'Reload POSTs the stored refresh JWT and stores the replacement with a different jti');
  assert.equal(await evaluate(context, 'window.__bestieSession.bootstrapStatus()'), undefined, 'Reload must not re-pair or re-sign in');
};
const assertActivity = async context => {
  await waitFor(context, 'window.__bestieSession.activityUsesAccess()', 'activity uses issued access JWT');
  assert.equal(await probe(context, activity, 'refresh'), 401, 'Refresh JWT is not a resource access token');
  assert.equal(await probe(context, refreshPath, 'access', { method: 'POST' }), 401, 'Access JWT is not a refresh token');
};
const assertNoRefresh = async context => {
  assert.equal(await evaluate(context, 'window.__bestieSession.refresh()'), undefined, 'Unexpected automatic refresh');
  await emptyStorage(context);
};
const freshTabIsSignedOut = async (url, form) => {
  const { context } = await command('browsingContext.create', { type: 'tab' });
  try {
    await navigate(context, url);
    await waitFor(context, form, 'independent same-origin tab requires credentials');
    await assertNoRefresh(context);
  } finally {
    await command('browsingContext.close', { context });
  }
};
const signOutSession = async (context, form, resource = activity) => {
  await evaluate(context, `document.querySelector('.bestie-logout').click()`);
  await waitFor(context, form, 'logged out');
  await emptyStorage(context);
  assert.equal(await evaluate(context, 'window.__bestieSession.logoutRequested()'), false, 'Stateless logout sends no revocation request');
  assert.equal(await probe(context, resource, 'access'), 200, 'Previously issued access JWT still works after local logout');
  assert.equal(await probe(context, refreshPath, 'refresh', { method: 'POST' }), 200, 'Latest refresh JWT still works after local logout');
  assert.equal(await probe(context, refreshPath, 'previousRefresh', { method: 'POST' }), 200, 'Replaced refresh JWT still works after local logout');
  await reload(context);
  await waitFor(context, form, 'logout survives reload');
  await assertNoRefresh(context);
};
const qualifyDaemon = async ownerContext => {
  const { context } = await command('browsingContext.create', { type: 'tab' });
  await command('browsingContext.activate', { context });
  const report = new URL(config.daemon);
  const signIn = async (username, password) => {
    await waitFor(context, signInForm, 'daemon sign-in form');
    await evaluate(context, `(() => {
      const form = document.querySelector('input[name="username"]').form;
      form.elements.username.value = ${JSON.stringify(username)};
      form.elements.password.value = ${JSON.stringify(password)};
      form.requestSubmit();
    })()`);
    await waitFor(context, 'window.__bestieSession.bootstrapStatus() !== undefined', 'daemon sign-in HTTP response');
    assert.equal(await evaluate(context, 'window.__bestieSession.bootstrapStatus()'), 200, 'Daemon sign-in HTTP status');
  };
  try {
    await navigate(context, report.origin + '/');
    assert.equal(await probe(context, activity), 401);
    assert.equal(await raw(report.origin, activity, { Authorization: await accessAuthorization(ownerContext) }), 401);
    await signIn('browser-reader', 'reader-fixture-only');
    const readerReady = `location.pathname === '/reports' && !!document.querySelector('.bestie-logout')`;
    await waitFor(context, readerReady, 'Viewer lands in Reports');
    await localStorageOnly(context);
    await reloadSession(context, readerReady);
    assert.equal(await evaluate(context, `!!document.querySelector('a[href="/manage/activity"]')`), false);
    assert.equal(await probe(context, activity, 'access'), 401);
    assert.equal(await probe(context, '/api/reports', 'access'), 200);
    await signOutSession(context, signInForm, '/api/reports');

    // Both listeners are already running. Bootstrap through the paired listener's real account API;
    // the daemon uses an independently unlocked vault handle, so no in-memory account is shared.
    assert.equal(await probe(ownerContext, '/api/bestie/report-users/actions/SAVE', 'access', {
      method: 'POST', headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ target: 'browser-admin', expectedRevision: 'accounts', targetRevision: 'account',
        requestId: 'firefox-admin-bootstrap', consent: true, input: { role: 'ADMIN', password: 'admin-fixture-only' } }),
    }), 200);
    await navigate(context, report.origin + '/');
    await signIn('browser-admin', 'admin-fixture-only');
    const adminReady = `location.pathname === '/manage/activity' && !!document.querySelector('[aria-label="Activity overview"] table')`;
    await waitFor(context, adminReady, 'new Admin lands in Management without daemon restart');
    await localStorageOnly(context);
    await freshTabIsSignedOut(report.origin + '/manage/activity', signInForm);
    await reloadSession(context, adminReady);
    await assertActivity(context);
    assert.equal(await probe(context, activity, 'access'), 200);
    assert.equal(await raw(config.management, activity, { Authorization: await accessAuthorization(context) }), 401);

    await evaluate(context, `document.querySelector('header a[href="/reports"]').click()`);
    const reportLink = `document.querySelector(${JSON.stringify(`a[href="${report.pathname}"]`)})`;
    await waitFor(context, `!!${reportLink}`, 'Admin report link');
    await evaluate(context, `${reportLink}.click()`);
    await waitFor(context, `document.querySelector('iframe[title="Report"]')?.srcdoc.includes('QUALIFIED_STATIC_REPORT')`, 'daemon report renders');
    const frame = await evaluate(context, `(() => { const frame = document.querySelector('iframe[title="Report"]');
      return { sandbox: frame.getAttribute('sandbox'), opaque: frame.contentDocument === null,
        parentContainsReport: document.body.innerText.includes('QUALIFIED_STATIC_REPORT') };
    })()`);
    assert.deepEqual(frame, { sandbox: '', opaque: true, parentContainsReport: false });
    let child;
    const deadline = performance.now() + 8000;
    while (!child && performance.now() < deadline) {
      const tree = await command('browsingContext.getTree', { root: context });
      child = tree.contexts[0].children?.find(item => item.url === 'about:srcdoc')?.context;
    }
    assert.ok(child, 'Expected the daemon report browsing context');
    await waitFor(child, `document.body?.innerText.includes('QUALIFIED_STATIC_REPORT')`, 'daemon report visible in child');
    assert.equal(await evaluate(child, `(() => { try { return parent.localStorage.length; } catch (error) { return error.name; } })()`), 'SecurityError');
    assert.equal(await probe(context, '/api' + report.pathname + '/content', 'access', {}, true), 'text/plain');
    await signOutSession(context, signInForm);
    assert.equal(await evaluate(context, `!!document.querySelector('iframe')`), false);
    pass('vault daemon Viewer/Admin: persistent refresh on reload, role and listener isolation, logout and opaque reports');
  } finally {
    await command('browsingContext.close', { context });
  }
};
const browserTiming = async (context, resourcePath) => {
  const timing = await evaluate(context, `(() => {
    const shell = performance.getEntriesByType('navigation')[0];
    const resource = performance.getEntriesByName(location.origin + ${JSON.stringify(resourcePath)}, 'resource').at(-1);
    const read = entry => entry && ({ firstByteMs: entry.responseStart - entry.startTime,
      downloadCompleteMs: entry.responseEnd - entry.startTime,
      stages: Array.from(entry.serverTiming, ({ name, duration }) => ({ name, duration })) });
    return { shell: read(shell), resource: read(resource), visibleObservedMs: performance.now() };
  })()`);
  for (const entry of [timing.shell, timing.resource]) {
    assert.ok(entry, 'Expected a completed same-origin HTTP load');
    assert.deepEqual(entry.stages.map(stage => stage.name), ['auth', 'report']);
    assert.ok(entry.stages.every(({ duration }) => Number.isFinite(duration) && duration >= 0));
    assert.ok(entry.firstByteMs >= 0 && entry.downloadCompleteMs >= entry.firstByteMs);
  }
  assert.ok(timing.visibleObservedMs >= 0);
  return timing;
};

const qualifyBasicTiming = async () => {
  const { context } = await command('browsingContext.create', { type: 'tab' });
  await command('browsingContext.activate', { context });
  const deepLink = new URL(config.basicViewer);
  assert.equal(deepLink.hostname, 'localhost');
  const { intercept } = await command('network.addIntercept', {
    phases: ['authRequired'], contexts: [context],
    urlPatterns: [{ type: 'pattern', protocol: 'http', hostname: 'localhost', port: deepLink.port }],
  });
  let challenges = 0;
  let authCommand;
  onAuthRequired = params => {
    if (!params.intercepts?.includes(intercept)) { return; }
    const request = params.request.request;
    if (++challenges === 1 && params.request.url === deepLink.origin + '/') {
      authCommand = command('network.continueWithAuth', { request, action: 'provideCredentials',
        credentials: { type: 'password', username: 'timing-reader', password: 'timing-fixture-only' } });
    } else {
      authCommand = command('network.continueWithAuth', { request, action: 'cancel' });
    }
    // Surface protocol failure below, without logging any protocol body.
    void authCommand.catch(() => {});
  };
  try {
    await navigate(context, deepLink.origin + '/');
    await authCommand;
    const reportLink = `document.querySelector(${JSON.stringify(`a[href="${deepLink.pathname}"]`)})`;
    await waitFor(context, `!!${reportLink}`, 'Basic report index renders published link');
    const index = await browserTiming(context, '/api/reports');

    await evaluate(context, `${reportLink}.click()`);
    await waitFor(context, `location.pathname === ${JSON.stringify(deepLink.pathname)} &&
      !!document.querySelector('iframe[title="Report"]')?.srcdoc.includes('QUALIFIED_STATIC_REPORT')`, 'Basic report iframe');
    let child;
    const deadline = performance.now() + 8000;
    while (!child && performance.now() < deadline) {
      const tree = await command('browsingContext.getTree', { root: context });
      child = tree.contexts[0].children?.find(item => item.url === 'about:srcdoc')?.context;
    }
    assert.ok(child, 'Expected the real report browsing context');
    await waitFor(child, `document.body?.innerText.includes('QUALIFIED_STATIC_REPORT')`, 'Basic report visible in child');
    const content = await browserTiming(context, `/api${deepLink.pathname}/content`);
    const reportReads = requests.filter(req => req.context === context && req.url.startsWith(`${deepLink.origin}/api/reports`));
    assert.deepEqual(reportReads.map(req => new URL(req.url).pathname), ['/api/reports', `/api${deepLink.pathname}/content`],
      'Initial Basic view should not need a separate status read before the report renders');
    assert.equal(challenges, 1, 'Same-origin navigation and fetches reuse the native Basic login');
    await emptyStorage(context);
    console.log('BASIC_VIEWER_TIMING_MS ' + JSON.stringify({ index, content }));
    pass('Basic viewer root to report: staged HTTP timing and real Firefox rendering');
  } finally {
    onAuthRequired = undefined;
    await command('network.removeIntercept', { intercept });
    await command('browsingContext.close', { context });
  }
};
// Use real DOM input events and the production React form, not a replacement pairing client.
const pairUI = async (context, credential) => {
  await waitFor(context, pairForm, 'pairing form');
  await evaluate(context, `(() => {
    const input = document.querySelector('input');
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, ${JSON.stringify(credential)});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  await waitFor(context, `!document.querySelector('form button').disabled`, 'enabled pairing button');
  await evaluate(context, `(() => { document.querySelector('form button').click(); return true; })()`);
};

const finish = browserQualificationFinalizer({
  snapshot: () => ({ functionalPassed, timedOut, browser: browserVersion, checks }),
  cleanup: () => cleanupBrowserResources({ socket, firefox, foreign, profile, lines }),
  writeResult: result => writeFile(config.result, JSON.stringify(result, null, 2), { mode: 0o600, flag: 'wx' }),
});
const watchdog = setTimeout(() => {
  timedOut = true;
  functionalPassed = false;
  console.error('FAIL global browser deadline');
  void finish().finally(() => process.exit(1));
}, 80000);

try {
  // Snap Firefox cannot see host /tmp. An explicit accessible temporary-profile root is supported.
  profile = await mkdtemp(join(process.env.BESTIE_FIREFOX_PROFILE_ROOT || root, 'bestie-firefox-private-'));
  // Startup/background traffic only. No web security, sandbox, CSP, CORS or origin preference is weakened.
  const prefs = {
    'browser.startup.page': 0, 'browser.startup.homepage': 'about:blank',
    'browser.startup.homepage_override.mstone': 'ignore', 'browser.aboutwelcome.enabled': false,
    'browser.shell.checkDefaultBrowser': false, 'browser.newtabpage.enabled': false,
    'browser.newtabpage.activity-stream.feeds.telemetry': false,
    'browser.newtabpage.activity-stream.feeds.system.topstories': false,
    'browser.newtabpage.activity-stream.feeds.section.topstories': false,
    'browser.newtabpage.activity-stream.telemetry': false,
    'datareporting.policy.dataSubmissionEnabled': false, 'datareporting.healthreport.uploadEnabled': false,
    'toolkit.telemetry.enabled': false, 'toolkit.telemetry.unified': false,
    'toolkit.telemetry.server': '', 'app.update.auto': false, 'app.update.enabled': false,
    'app.normandy.enabled': false, 'app.shield.optoutstudies.enabled': false,
    'extensions.update.enabled': false, 'extensions.getAddons.cache.enabled': false,
    'extensions.systemAddon.update.enabled': false, 'extensions.systemAddon.update.url': '',
    'browser.discovery.enabled': false, 'browser.search.update': false,
    'browser.safebrowsing.downloads.remote.enabled': false,
    'browser.safebrowsing.provider.google.updateURL': '', 'browser.safebrowsing.provider.google4.updateURL': '',
    'browser.safebrowsing.provider.mozilla.updateURL': '',
    'network.captive-portal-service.enabled': false, 'network.connectivity-service.enabled': false,
    'network.prefetch-next': false, 'network.dns.disablePrefetch': true,
    'network.predictor.enabled': false, 'network.trr.mode': 5,
    'services.settings.server': '', 'signon.rememberSignons': false,
    'browser.formfill.enable': false, 'browser.contentblocking.report.lockwise.enabled': false,
  };
  await writeFile(join(profile, 'user.js'), Object.entries(prefs).map(([key, value]) =>
    `user_pref(${JSON.stringify(key)}, ${JSON.stringify(value)});`).join('\n'), { mode: 0o600 });
  firefox = spawn(process.env.BESTIE_FIREFOX || '/usr/bin/firefox', [
    '--headless', '--no-remote', '--profile', profile, '--remote-debugging-port', '0', 'about:blank',
  ], { env: { ...process.env, MOZ_CRASHREPORTER_DISABLE: '1', MOZ_CRASHREPORTER_NO_REPORT: '1' }, stdio: ['ignore', 'pipe', 'pipe'] });
  let startup = '';
  const endpoint = await bounded(new Promise((resolve, reject) => {
    const inspect = data => {
      startup += data.toString();
      const found = /WebDriver BiDi listening on (ws:\/\/[^\s]+)/.exec(startup);
      if (found) { resolve(found[1]); }
    };
    firefox.stdout.on('data', inspect); firefox.stderr.on('data', inspect);
    firefox.once('error', reject);
    firefox.once('exit', code => reject(new Error('Firefox exited during startup: ' + code)));
  }), 'Firefox BiDi startup', 15000);
  socket = new WebSocket(endpoint.replace(/\/$/, '') + '/session');
  await bounded(once(socket, 'open'), 'BiDi connection');
  socket.addEventListener('message', event => {
    const message = JSON.parse(event.data);
    if (message.id) {
      const waiter = pending.get(message.id); pending.delete(message.id);
      if (message.type === 'error') { waiter?.reject(new Error('WebDriver BiDi command rejected')); }
      else { waiter?.resolve(message.result); }
    } else if (message.method === 'network.beforeRequestSent') {
      requests.push({ url: message.params.request.url, context: message.params.context });
    } else if (message.method === 'network.authRequired') {
      onAuthRequired?.(message.params);
    }
  });
  const session = await command('session.new', { capabilities: { alwaysMatch: { acceptInsecureCerts: false } } });
  browserVersion = session.capabilities.browserVersion;
  console.log('REAL Firefox ' + session.capabilities.browserVersion + ' / WebDriver BiDi');
  await command('session.subscribe', { events: ['network.beforeRequestSent', 'network.authRequired'] });
  await command('script.addPreloadScript', { functionDeclaration: `() => (${observeSession.toString()})(${JSON.stringify({
    [new URL(config.management).origin]: '/api/pair', [new URL(config.daemon).origin]: '/api/bestie-session',
  })})` });
  // Controlled wall clock and app timers. Networking, rendering, promises and Firefox security remain real.
  await command('script.addPreloadScript', { functionDeclaration: `() => {
    const RealDate = Date; const realTimeout = window.setTimeout.bind(window); const realClear = window.clearTimeout.bind(window);
    let now = ${config.now}; let id = 1000000; const timers = new Map();
    class TestDate extends RealDate { constructor(...args) { super(...(args.length ? args : [now])); } static now() { return now; } }
    window.Date = TestDate;
    window.setTimeout = (callback, delay = 0, ...args) => { if (Number(delay) < 1000) { return realTimeout(callback, delay, ...args); }
      const key = ++id; timers.set(key, { at: now + Number(delay), callback, args }); return key; };
    window.clearTimeout = key => { if (!timers.delete(key)) { realClear(key); } };
    window.__advance = value => { now = value; const due = [...timers].filter(([, timer]) => timer.at <= now);
      for (const [key, timer] of due) { if (timers.delete(key)) { timer.callback(...timer.args); } } };
  }` });
  await qualifyBasicTiming();
  let { context } = await command('browsingContext.create', { type: 'tab' });
  let leaks = 0;
  foreign = createServer((req, res) => {
    if (req.url !== '/') { leaks++; }
    res.writeHead(200, { 'Content-Type': 'text/html', 'Cache-Control': 'no-store' });
    res.end('<!doctype html><link rel="icon" href="data:,"><title>Foreign origin attacker (not Bestie UI)</title>');
  });
  await new Promise(resolve => foreign.listen(0, '127.0.0.1', resolve));
  const attacker = 'http://127.0.0.1:' + foreign.address().port;
  const body = JSON.stringify({ credential: config.managementPairing });
  assert.equal(await raw(config.management, '/api/pair', { Host: 'forged.invalid', 'Content-Type': 'application/json' }, body), 403);
  assert.equal(await raw(config.management, '/api/pair', { Origin: attacker, 'Content-Type': 'application/json' }, body), 403);
  await navigate(context, attacker);
  assert.equal(await evaluate(context, `(async () => {
    try { await fetch(${JSON.stringify(config.management + '/api/pair')}, { method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: ${JSON.stringify(body)} }); return 'readable'; }
    catch { return 'blocked'; }
  })()`), 'blocked');
  assert.equal(await evaluate(context, `(async () => {
    try { await fetch(${JSON.stringify(config.management + '/api/bestie/tasks/actions/RUN')}, { method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: '{}' }); return 'readable'; }
    catch { return 'blocked'; }
  })()`), 'blocked');
  assert.equal(await control('STATE'), '0');
  pass('forged Host/Origin HTTP probes and REAL foreign-origin page cannot pair or mutate');

  await navigate(context, config.management);
  await pairUI(context, config.managementPairing);
  await waitFor(context, managementReady, 'real management UI paired');
  const readTheme = `(() => {
    const body = getComputedStyle(document.body);
    const header = getComputedStyle(document.querySelector('.bestie-shell-header'));
    return { background: body.backgroundColor, text: body.color, font: body.fontFamily,
      colorScheme: body.colorScheme, panel: header.backgroundColor, border: header.borderBottomColor };
  })()`;
  const managementTheme = await evaluate(context, readTheme);
  await localStorageOnly(context);
  await evaluate(context, `(() => { document.querySelector('a[href="/manage/tasks"]').click(); return true; })()`);
  await waitFor(context, `location.pathname === '/manage/tasks'`, 'management tasks navigation committed');
  for (const path of ['/api/rpc', '/api/sessions', '/api/sessions/ordinary/events']) {
    assert.equal(await probe(context, path, 'access', path === '/api/rpc' ? {
      method: 'POST', headers: { 'content-type': 'application/json' }, body: '{}',
    } : {}), 404);
  }
  pass('production management pairing UI succeeds same-origin; ordinary RPC/session/SSE routes absent');

  await evaluate(context, `(() => { document.querySelector('a[href="/manage/activity"]').click(); return true; })()`);
  await waitFor(context, `!!document.querySelector('[aria-label="Activity overview"] table')`, 'Activity storage overview');
  assert.match(await evaluate(context, `document.querySelector('[aria-label="Activity overview"]').textContent`), /unknown/);
  await evaluate(context, `(() => { window.__advance(${config.now + 1000}); return true; })()`);
  await waitFor(context, `document.querySelector('[aria-label="Activity overview"]').textContent.includes('committed revision: 2')`, 'configured Activity refresh');
  await evaluate(context, `(() => { document.querySelector('a[href="/manage/tasks"]').click(); return true; })()`);
  await waitFor(context, `location.pathname === '/manage/tasks' && !document.querySelector('[aria-label="Activity overview"]')`, 'Activity refresh lifecycle closed');
  const activityRequests = requests.filter(item => item.url.endsWith('/api/bestie/activity')).length;
  await evaluate(context, `(() => { window.__advance(${config.now + 10000}); return true; })()`);
  assert.equal(requests.filter(item => item.url.endsWith('/api/bestie/activity')).length, activityRequests);
  assert.equal(await control('STATE'), '0');
  pass('real Activity storage overview refreshes configured observation only, preserves unknown and stops on navigation without mutations');
  await freshTabIsSignedOut(new URL('/manage/tasks', config.management).href, pairForm);
  await evaluate(context, `document.querySelector('a[href="/manage/activity"]').click()`);
  const managementActivityReady = `location.pathname === '/manage/activity' && !!document.querySelector('[aria-label="Activity overview"] table')`;
  await waitFor(context, managementActivityReady, 'paired management Activity before reload');
  await reloadSession(context, managementActivityReady);
  await assertActivity(context);
  await qualifyDaemon(context);
  const viewerOrigin = new URL(config.viewer).origin;
  assert.equal(await raw(viewerOrigin, '/api/reports', { Authorization: await accessAuthorization(context) }), 401);
  await command('browsingContext.activate', { context });
  await signOutSession(context, pairForm);
  pass('paired management: persistent signed refresh on reload, memory-only access JWT and local logout');

  ({ context } = await command('browsingContext.create', { type: 'tab' }));
  await command('browsingContext.activate', { context });
  await navigate(context, config.viewer);
  await waitFor(context, `location.href === ${JSON.stringify(config.viewer)}`, 'viewer navigation committed');
  await pairUI(context, config.viewerPairing);
  await waitFor(context, `!!document.querySelector('iframe[title="Report"]')`, 'production report iframe');
  assert.deepEqual(await evaluate(context, readTheme), managementTheme);
  pass('packaged report viewer uses the same computed theme as the management UI');
  const frame = await evaluate(context, `(() => {
    const frame = document.querySelector('iframe');
    return { sandbox: frame.getAttribute('sandbox'), policy: frame.referrerPolicy,
      hasReport: frame.srcdoc.includes('QUALIFIED_STATIC_REPORT'),
      unsafeMarkup: ['<script', '<form', 'onerror', 'http://127.0.0.1:1'].some(part => frame.srcdoc.includes(part)),
      parentContainsReport: document.body.innerText.includes('QUALIFIED_STATIC_REPORT'),
      childDocument: frame.contentDocument === null, compromised: !!document.body.dataset.compromised };
  })()`);
  assert.equal(frame.sandbox, ''); assert.equal(frame.policy, 'no-referrer');
  assert.equal(frame.parentContainsReport, false); assert.equal(frame.childDocument, true); assert.equal(frame.compromised, false);
  assert.equal(frame.hasReport, true); assert.equal(frame.unsafeMarkup, false);
  await emptyStorage(context);
  pass('separate viewer pairing; management capability rejected; real sanitized report renders only in opaque srcdoc');

  const childContext = async () => {
    const tree = await command('browsingContext.getTree', { root: context });
    return tree.contexts[0].children?.find(child => child.url === 'about:srcdoc')?.context;
  };
  let child;
  await waitFor(context, `document.querySelector('iframe').contentWindow !== null`, 'iframe window');
  child = await childContext(); assert.ok(child, 'real child browsing context');
  assert.equal(await evaluate(child, `document.body.innerText.includes('QUALIFIED_STATIC_REPORT')`), true);
  assert.equal(await evaluate(child, `getComputedStyle(document.querySelector('p')).backgroundColor`), 'rgb(22, 92, 53)');
  assert.deepEqual(await evaluate(child, `Array.from(document.querySelectorAll('a[href]'), a => ({
    href: a.getAttribute('href'), target: a.target, rel: a.rel
  }))`), [{ href: 'https://github.com/acme/demo/pull/42', target: '_blank', rel: 'noopener noreferrer' }]);
  pass('sanitizer preserves the canonical GitHub PR link with safe attributes without following it');
  assert.equal(await evaluate(child, `(() => { try { return parent.document.body.innerText; } catch (error) { return error.name; } })()`), 'SecurityError');
  pass('Firefox opaque child cannot read parent DOM (SecurityError)');

  // Defense-in-depth challenge only: inject unsanitized attack markup into the EXISTING production iframe.
  // This is deliberately not claimed as server-published markup; no sandbox/CSP setting is relaxed.
  const challenge = `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'none'; img-src data:; connect-src 'none'; form-action 'none'">
    <p>RAW_BOUNDARY_CHALLENGE</p><script>document.body.dataset.executed='yes';parent.document.body.dataset.compromised='yes';fetch('${attacker}/script')</script>
    <img src="${attacker}/image" onerror="document.body.dataset.executed='yes'">
    <form action="${attacker}/form"><input name="data" value="probe"><button>submit</button></form>
    <a href="${attacker}/top" target="_top">escape</a>`;
  await evaluate(context, `(() => { document.querySelector('iframe').srcdoc = ${JSON.stringify(challenge)}; return true; })()`);
  await waitFor(context, `document.querySelector('iframe').srcdoc.includes('RAW_BOUNDARY_CHALLENGE')`, 'raw boundary challenge');
  // Wait for actual frame navigation/load, not a fixed sleep.
  for (let attempt = 0; attempt < 100; attempt++) {
    child = await childContext();
    if (child && await evaluate(child, `document.body?.innerText.includes('RAW_BOUNDARY_CHALLENGE')`)) { break; }
  }
  assert.equal(await evaluate(child, `document.body.innerText.includes('RAW_BOUNDARY_CHALLENGE')`), true);
  assert.equal(await evaluate(child, `document.body.dataset.executed || null`), null);
  assert.equal(await evaluate(child, `(() => { try { parent.document.body.dataset.compromised = 'yes'; return 'allowed'; } catch (error) { return error.name; } })()`), 'SecurityError');
  assert.equal(await evaluate(child, `(() => { try { top.location.href = ${JSON.stringify(attacker + '/top')}; return 'allowed'; } catch (error) { return error.name; } })()`), 'SecurityError');
  await evaluate(child, `(() => { document.querySelector('form').submit(); document.querySelector('a').click(); return true; })()`);
  assert.equal(await evaluate(child, `(async () => { try { await fetch(${JSON.stringify(attacker + '/fetch')}); return 'allowed'; } catch { return 'blocked'; } })()`), 'blocked');
  assert.equal(await evaluate(context, 'location.href'), config.viewer);
  assert.equal(await evaluate(context, '!!document.body.dataset.compromised'), false);
  assert.equal(leaks, 0);
  assert.equal(requests.filter(req => req.url.startsWith(attacker + '/') && req.url !== attacker + '/').length, 0);
  pass('raw defense challenge: inline scripts, parent DOM, top navigation, forms, images and fetch blocked; zero sentinel requests');

  // Restore the actual server copy through production revalidation, not handcrafted viewer HTML.
  await evaluate(context, `(() => { window.dispatchEvent(new Event('focus')); return true; })()`);
  await waitFor(context, `!!document.querySelector('iframe')?.srcdoc.includes('QUALIFIED_STATIC_REPORT')`, 'restored production report');
  await evaluate(context, `(() => { window.__advance(${config.now + 59999}); return true; })()`);
  assert.equal(await evaluate(context, `!!document.querySelector('iframe')`), true);
  assert.equal(await control('EXPIRE'), 'OK');
  await evaluate(context, `(() => { window.__advance(${config.now + 60000}); return true; })()`);
  await waitFor(context, `!document.querySelector('iframe')`, 'controlled content removed at exact advertised expiry');
  assert.equal(await evaluate(context, `document.body.innerText.includes('This report has expired')`), true);
  await emptyStorage(context);
  pass('controlled content present at expiry-1ms and removed at expiry under controlled browser/server clocks');

  await navigate(context, viewerOrigin + '/reports/' + config.revokedId);
  const reportApi = `${viewerOrigin}/api/reports/${config.revokedId}`;
  const reportReads = () => requests.filter(req => req.context === context && req.url.startsWith(reportApi + '/'))
    .map(req => req.url.slice(reportApi.length));
  await pairUI(context, config.secondPairing);
  await waitFor(context, `!!document.querySelector('iframe')`, 'second real report');
  assert.deepEqual(reportReads(), ['/status', '/content'], 'One initial status and content read for paired access');
  assert.equal(await control('REMOVE'), 'OK');
  await evaluate(context, `(() => { window.__advance(${config.now + 1999}); return true; })()`);
  assert.equal(await evaluate(context, `!!document.querySelector('iframe')`), true);
  assert.deepEqual(reportReads(), ['/status', '/content']);
  // Advance to the first metadata monitor boundary; no sleeps or focus workaround.
  await evaluate(context, `(() => { window.__advance(${config.now + 2000}); return true; })()`);
  await waitFor(context, `!document.querySelector('iframe')`, 'revoked report removed by visible monitor');
  assert.deepEqual(reportReads(), ['/status', '/content', '/status'], 'Revocation monitor must not reread HTML');
  assert.equal(await evaluate(context, `document.body.innerText.includes('This report is no longer available')`), true);
  await emptyStorage(context);
  pass('owner purge/revocation removes visible controlled content on metadata monitor');

  assert.equal(await evaluate(context, `!!document.querySelector('.bestie-logout')`), true, 'Viewer still has in-memory pairing before F5');
  await reload(context);
  await waitFor(context, pairForm, 'standalone viewer reload requires pairing');
  assert.equal(await evaluate(context, `(async () => (await fetch('/api/reports')).status)()`), 401);
  assert.equal(await evaluate(context, `!!document.querySelector('iframe')`), false);
  await emptyStorage(context);
  assert.equal(await control('STATE'), '0');
  assert.equal(requests.some(req => req.context === context && req.url === viewerOrigin + refreshPath), false);
  pass('standalone viewer loses pairing on F5 and never uses refresh or browser storage');
  const unexpected = requests.filter(req => ![config.management, viewerOrigin, new URL(config.basicViewer).origin, new URL(config.daemon).origin, attacker]
    .some(origin => req.url.startsWith(origin + '/'))
    && !req.url.startsWith('about:') && !req.url.startsWith('data:'));
  assert.equal(unexpected.length, 0, 'No external page network requests');
  functionalPassed = true;
  console.log('REAL_FIREFOX_QUALIFICATION_PASSED ' + checks.length + ' checks');
} catch (error) {
  console.error('FAIL real Firefox qualification:', error.stack);
  process.exitCode = 1;
} finally {
  clearTimeout(watchdog);
  const result = await finish();
  if (result.status !== 'passed') { process.exitCode = 1; }
}
