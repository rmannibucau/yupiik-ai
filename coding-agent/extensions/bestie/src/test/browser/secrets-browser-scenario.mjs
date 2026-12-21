/* Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0.
 * No main, browser spawn, HTTP client, mock port or fetch interception.
 * The externally admitted runner owns a fresh Firefox/profile/socket and positive cleanup.
 * Call runSecrets(privateLineIterator, openDedicatedBidiSocket, privateControl).
 * No protocol payload, exception, capability or synthetic input may be logged by the observer.
 */
import { pageClean } from './static-page-clean.mjs';

const CHECKS = Object.freeze([
  'lazy-locked', 'unlock-empty', 'dialog-cancel-unchanged', 'cancel-save-unchanged', 'save-long-preview',
  'save-short-mask', 'replace-short-mask', 'lock-hidden', 'unlock-persistence', 'delete-empty', 'dom-storage-clean',
  'navigation-pending-add-unchanged', 'task-environment-reference-completion-unchanged',
]);
const bounded = (promise, ms = 10000) => {
  let timer;
  return Promise.race([promise, new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error('deadline')), ms);
  })]).finally(() => clearTimeout(timer));
};
const require = condition => { if (!condition) { throw new Error('invariant'); } };
const result = (status, checks) => ({ schema: 1, status, checks: CHECKS.filter(name => checks.has(name)) });

function parseRevisionStatus(lines) {
  if (!Array.isArray(lines)) { throw new Error('revision'); }
  const candidates = lines.filter(line => typeof line === 'string' && line.startsWith('Status:'));
  if (candidates.length !== 1) { throw new Error('revision'); }
  const line = candidates[0];
  const match = /^Status: [a-z][a-z-]*; catalog revision: (absent|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/.exec(line);
  if (!match || match[0] !== line) { throw new Error('revision'); }
  return match[1];
}

function parseEntryMetadata(lines) {
  if (!Array.isArray(lines) || lines.length !== 1 || typeof lines[0] !== 'string') { throw new Error('entry'); }
  const match = /^Entry revision: ([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}); preview: (ab\*{4}yz|\*{8})$/.exec(lines[0]);
  if (!match || match[0] !== lines[0]) { throw new Error('entry'); }
  return { revision: match[1], preview: match[2] };
}

function commandBudget(journeyDeadline, conditionDeadline, now) {
  if (![journeyDeadline, conditionDeadline, now].every(Number.isFinite)) { throw new Error('deadline'); }
  const budget = Math.min(10000, journeyDeadline - now, conditionDeadline - now);
  if (!Number.isFinite(budget) || budget <= 0) { throw new Error('deadline'); }
  return budget;
}

function parseReopened(value, previous) {
  require(typeof value === 'string' && value.length < 8192);
  const reply = JSON.parse(value);
  require(Object.keys(reply).sort().join(',') === 'kind,management,pairing,schema');
  require(reply.schema === 1 && reply.kind === 'REOPENED');
  require(typeof reply.management === 'string' && /^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(reply.management));
  const port = Number(new URL(reply.management).port);
  require(port > 0 && port <= 65535 && reply.management !== previous.management);
  require(typeof reply.pairing === 'string' && reply.pairing.length > 0 && reply.pairing !== previous.pairing);
  return reply;
}
function sameEntry(actual, expected) {
  return actual.revision === expected.revision && actual.preview === expected.preview;
}

function taskProjection(view) {
  require(view && view.page === 'tasks' && view.status === 'available');
  require(typeof view.revision === 'string' && /^[0-9a-f]{64}$/.test(view.revision) && view.revision.length === 64);
  require(Array.isArray(view.rows) && view.rows.length === 0);
  require(Array.isArray(view.actions) && view.actions.length === 1 && view.actions[0].id === 'SAVE' &&
    view.actions[0].paid === false && view.actions[0].input === true);
  return view.revision;
}
function namesProjection(view, expected) {
  require(view && Object.keys(view).sort().join(',') === 'actions,message,page,revision,rows,status');
  require(view.message === 'Names only; unavailable while locked. Suggestions are not task credential grants.');
  require(view && view.page === 'secrets' && view.status === 'available' && view.revision === expected.catalog);
  require(Array.isArray(view.actions) && view.actions.length === 0 && Array.isArray(view.rows) && view.rows.length === 2);
  require(view.rows.map(row => row.id).sort().join(',') === 'SHORT,TOKEN');
  for (const row of view.rows) {
    require(Object.keys(row).sort().join(',') === 'actions,fields,id,revision,title');
    require(row.title === row.id && row.revision === expected[row.id].revision);
    require(row.fields && Object.keys(row.fields).length === 0 && Array.isArray(row.actions) && row.actions.length === 0);
  }
  return true;
}
function referenceDraft(text) {
  const draft = JSON.parse(text);
  require(draft && Object.keys(draft).join(',') === 'definition');
  require(draft.definition && Object.keys(draft.definition).join(',') === 'restrictions');
  const restrictions = draft.definition.restrictions;
  require(restrictions && Object.keys(restrictions).join(',') === 'environment');
  const environment = restrictions.environment;
  require(environment && Object.keys(environment).join(',') === 'PREP_TOKEN' && environment.PREP_TOKEN === '${secrets.TOKEN}');
  return true;
}

// Inputs are not retained in result JSON. The caller must not serialize thrown errors or socket events.
export async function runSecrets(privateLines, socket, privateControl, binding) {
  const checks = new Set();
  const pending = new Map();
  let sequence = 0;
  let active = true;
  let context;
  let collecting = false;
  let unexpectedWrite = false;
  let collector;
  let subscription;
  const observations = [];
  const deadline = performance.now() + 70000;
  const clientBound = (promise, maximum) => bounded(promise, Math.min(maximum, Math.max(1, deadline - performance.now())));
  const onMessage = event => {
    try {
      const message = JSON.parse(event.data);
if (!message.id) {
  if (collecting && message.method === 'network.beforeRequestSent' && message.params.context === context &&
    new URL(message.params.request.url).pathname.startsWith('/api/bestie/') && message.params.request.method !== 'GET') {
    unexpectedWrite = true;
  }
        if (collecting && message.method === 'network.responseCompleted' && message.params.context === context) {
          const event = message.params;
          const url = new URL(event.response.url);
          if (url.pathname === '/api/bestie/tasks' || url.pathname === '/api/bestie/secrets/names') {
            // Passive BiDi response observation only: no fetch wrapper, interception, or altered response.
            observations.push({ request: event.request.request, method: event.request.method,
              url: event.response.url, status: event.response.status, cached: event.response.fromCache });
          }
        }
        return;
      }
      const waiter = pending.get(message.id);
      if (!waiter) { return; }
      pending.delete(message.id);
      if (message.type === 'error') { waiter.reject(new Error('protocol')); }
      else { waiter.resolve(message.result); }
    } catch { for (const waiter of pending.values()) { waiter.reject(new Error('protocol')); } }
  };
  const onClose = () => { for (const waiter of pending.values()) { waiter.reject(new Error('closed')); } };
  socket.addEventListener('message', onMessage);
  socket.addEventListener('close', onClose);
  socket.addEventListener('error', onClose);
  const command = async (method, params = {}, conditionDeadline = deadline) => {
    require(active);
    const budget = commandBudget(deadline, conditionDeadline, performance.now());
    const id = ++sequence;
    try {
      return await bounded(new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject });
        socket.send(JSON.stringify({ id, method, params }));
      }), budget);
    } finally { pending.delete(id); }
  };
  const evaluate = async (expression, conditionDeadline = deadline) => {
    const value = await command('script.evaluate', {
      target: { context }, expression: `(async () => JSON.stringify(await (${expression})))()`, awaitPromise: true,
    }, conditionDeadline);
    require(value.type === 'success' && value.result.type === 'string');
    return JSON.parse(value.result.value);
  };
  // Condition polling only, never retries an owner mutation or reflects failure details.
  const waitFor = async expression => {
    const end = Math.min(deadline, performance.now() + 8000);
    while (active && performance.now() < end) {
      const satisfied = await evaluate(`Boolean(await (${expression}))`, end);
      if (performance.now() < end && satisfied) { return; }
      await new Promise(resolve => setImmediate(resolve));
    }
    throw new Error('condition');
  };
  const button = text => `Array.from(document.querySelectorAll('button')).find(b => b.textContent === ${JSON.stringify(text)})`;
  const click = async text => {
    const find = button(text);
    await waitFor(`!!(${find}) && !(${find}).disabled`);
    require(await evaluate(`(() => { const b = ${find}; if (!b || b.disabled) { return false; } b.click(); return true; })()`));
  };
  const input = async (label, text, password = true) => {
    const selector = `input[aria-label=${JSON.stringify(label)}]`;
    const find = `document.querySelector(${JSON.stringify(selector)})`;
    await waitFor(`!!(${find})`);
    // Native value setter and actual input event, matching existing qualification helper.
    // Only password elements can receive synthetic secrets. Pairing/name are separate non-secret roles.
    require(await evaluate(`(() => { const e = ${find};
      if (!e || e.disabled || ${password} && e.type !== 'password') { return false; }
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(e, ${JSON.stringify(text)});
      e.dispatchEvent(new Event('input', { bubbles: true })); return true; })()`));
  };
  const noChallenge = `!document.querySelector('[aria-label="Vault password challenge"]')`;
  const status = text => `document.body.innerText.includes(${JSON.stringify('Status: ' + text + ';')})`;
  const count = n => `document.querySelectorAll('main article').length === ${n}`;
  const revision = async () => parseRevisionStatus(await evaluate(`Array.from(document.querySelectorAll('main p'), p => p.textContent)`));
  const entry = async name => {
    const rows = await evaluate(`Array.from(document.querySelectorAll('main article'))
      .filter(a => a.querySelector('h2')?.textContent === ${JSON.stringify(name)})
      .map(a => Array.from(a.querySelectorAll('p'), p => p.textContent))`);
    require(Array.isArray(rows) && rows.length === 1);
    return parseEntryMetadata(rows[0]);
  };
  let config;
  let reopened;
  const predicate = pageClean;
  const clean = async (extra = []) => {
    const values = [config.password, config.longValue, config.shortValue, config.pairing, ...(reopened ? [reopened.pairing] : [])];
    require(await evaluate('(' + predicate.toString() + ')(' + JSON.stringify(values) + ',' + JSON.stringify(extra) + ',' + JSON.stringify(binding) + ',false,true)') === true);
  };
  const bodyClean = async (extra) => {
    const values = [config.password, config.longValue, config.shortValue, config.pairing, ...(reopened ? [reopened.pairing] : [])];
    require(await evaluate('(' + predicate.toString() + ')(' + JSON.stringify(values) + ',' + JSON.stringify(extra) + ',' + JSON.stringify(binding) + ',true,true)') === true);
  };
  const historyClean = async (extra = []) => {
    // Browser-exposed artifacts only; never export their content or inspect profile files.
    require(await evaluate(`(() => {
      const forbidden = ${JSON.stringify([config.password, config.longValue, config.shortValue, config.pairing, ...(reopened ? [reopened.pairing] : []), ...extra])};
      const surfaces = [location.href, document.referrer, JSON.stringify(history.state),
        ...performance.getEntries().map(e => e.name),
        ...(window.navigation ? window.navigation.entries().flatMap(e => [e.url, JSON.stringify(e.getState())]) : [])];
      return !surfaces.some(s => forbidden.some(v => String(s).includes(v)));
    })()`));
  };
  const challenge = async (purpose, cancel = false) => {
    await waitFor(`document.querySelector('[aria-label="Vault password challenge"]')?.innerText.includes(${JSON.stringify('Password required: ' + purpose)})`);
    if (!cancel) { await input('Vault password', config.password); }
    await click(cancel ? 'Cancel password challenge' : 'Answer password challenge');
    await waitFor(noChallenge);
  };
  const settled = async () => {
    await waitFor(`${noChallenge} && !!(${button('Add secret')}) && !(${button('Add secret')}).disabled`);
  };
  const mutation = async (name, value, remove = false, replace = false) => {
    require(!(remove && replace));
    const catalog = replace ? await revision() : undefined;
    const target = replace ? await entry(name) : undefined;
    await click(remove ? 'Remove ' + name : replace ? 'Replace ' + name : 'Add secret');
    await waitFor(`!!document.querySelector('[aria-label="Confirm secret mutation"]')`);
    if (!remove) {
      if (replace) {
        require(await evaluate(`(() => {
          const d = document.querySelector('[aria-label="Confirm secret mutation"]');
          const n = d?.querySelector('input[aria-label="Secret name"]');
          const p = d?.querySelector('p');
          return d?.getAttribute('role') === 'dialog' && d.querySelector('h2')?.textContent === 'Replace secret' &&
            n?.disabled === true && n.value === ${JSON.stringify(name)} &&
            p?.textContent === ${JSON.stringify('Catalog revision: ' + catalog + '; entry revision: ' + target.revision)} &&
            p.getClientRects().length > 0 && getComputedStyle(p).visibility === 'visible';
        })()`));
      } else {
        await input('Secret name', name, false);
      }
      await input('Secret value', value);
    }
    require(await evaluate(`(() => {
      const d = document.querySelector('[aria-label="Confirm secret mutation"]');
      const c = d?.querySelector('input[type="checkbox"]');
      if (!c || c.checked) { return false; } c.click(); return true;
    })()`));
    await click('Apply secret mutation');
  };
  try {
    require(binding && Array.isArray(binding.scripts) && binding.scripts.length > 0);
    const line = await clientBound(privateLines.next(), 5000);
    require(!line.done && typeof line.value === 'string' && line.value.length < 8192);
    config = JSON.parse(line.value);
    require(Object.keys(config).sort().join(',') === 'longValue,management,pairing,password,schema,shortValue');
    require(config.schema === 1 && /^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(config.management));
    require(typeof config.pairing === 'string' && config.pairing.length > 0);
    require(/^[a-f0-9]{48}$/.test(config.password) && /^ab[a-f0-9]{48}yz$/.test(config.longValue)
      && /^![a-f0-9]{2}~$/.test(config.shortValue));
    await command('session.new', { capabilities: { alwaysMatch: { acceptInsecureCerts: false } } });
    ({ context } = await command('browsingContext.create', { type: 'tab' }));
    await command('browsingContext.navigate', { context, url: config.management + '/manage/secrets', wait: 'complete' });
    await input('Pairing credential', config.pairing, false);
    // Pairing form uses the actual production submit button; no token capture or fetch wrapper.
    await waitFor(`!!document.querySelector('form button') && !document.querySelector('form button').disabled`);
    require(await evaluate(`(() => { const b = document.querySelector('form button'); if (!b || b.disabled) { return false; } b.click(); return true; })()`));
    await waitFor(`${status('locked')} && ${noChallenge} && ${count(0)}`);
    await clean(); checks.add('lazy-locked');
    await click('UNLOCK'); await challenge('UNLOCK');
    await waitFor(`${status('available')} && ${count(0)}`); await settled(); await clean(); checks.add('unlock-empty');
    const dialogBefore = await revision();
    await click('Add secret');
    await waitFor(`!!document.querySelector('[role="dialog"][aria-label="Confirm secret mutation"]')`);
    await input('Secret name', 'TOKEN', false);
    await input('Secret value', config.longValue);
    await click('Cancel');
    await waitFor(`!document.querySelector('[aria-label="Confirm secret mutation"]') &&
      Array.from(document.querySelectorAll('input[type="password"]')).every(e => e.value === '')`);
    require(await revision() === dialogBefore); require(await evaluate(count(0)));
    await clean(); checks.add('dialog-cancel-unchanged');
    const before = await revision();
    require(await clientBound(privateControl('MARK_CANCEL'), 5000) === 'OK');
    await mutation('TOKEN', config.longValue); await challenge('PERSIST', true); await settled();
    await waitFor(`document.querySelector('[role="status"]')?.textContent === 'Operation not confirmed. Reload metadata; nothing will be retried.'`);
    const after = await revision();
    require(after === before); require(await evaluate(count(0)));
    require(await clientBound(privateControl('CHECK_CANCEL'), 5000) === 'OK');
    await clean(); checks.add('cancel-save-unchanged');
    await mutation('TOKEN', config.longValue); await challenge('PERSIST'); await settled();
    await waitFor(`${count(1)} && document.querySelector('article').innerText.includes('preview: ab****yz')`);
    await clean(); checks.add('save-long-preview');
    await mutation('SHORT', config.shortValue); await challenge('PERSIST'); await settled();
    await waitFor(`${count(2)} && Array.from(document.querySelectorAll('article')).some(a => a.querySelector('h2')?.textContent === 'SHORT' && a.innerText.includes('preview: ********'))`);
    await clean(); checks.add('save-short-mask');
    const replaceCatalog = await revision();
    const replaceEntry = await entry('TOKEN');
    require(replaceEntry.preview === 'ab****yz');
    await mutation('TOKEN', config.shortValue, false, true); await challenge('PERSIST'); await settled();
    await waitFor(`${count(2)} && Array.from(document.querySelectorAll('article')).some(a => a.querySelector('h2')?.textContent === 'TOKEN' && a.innerText.includes('preview: ********'))`);
    require(await revision() !== replaceCatalog);
    const replaced = await entry('TOKEN');
    require(replaced.revision !== replaceEntry.revision && replaced.preview === '********');
    require((await entry('SHORT')).preview === '********');
    await clean(); checks.add('replace-short-mask');
    await click('LOCK'); await waitFor(`${status('locked')} && ${noChallenge} && ${count(0)}`);
    await clean(); checks.add('lock-hidden');
    await click('UNLOCK'); await challenge('UNLOCK'); await settled();
    await waitFor(`${count(2)} && Array.from(document.querySelectorAll('article')).some(a => a.querySelector('h2')?.textContent === 'TOKEN' && a.innerText.includes('preview: ********')) && Array.from(document.querySelectorAll('article')).some(a => a.querySelector('h2')?.textContent === 'SHORT' && a.innerText.includes('preview: ********'))`);
    // Same-instance lock/unlock above is retained, but earns no persistence award.
    const persisted = { catalog: await revision(), TOKEN: await entry('TOKEN'), SHORT: await entry('SHORT') };
    require(persisted.catalog !== 'absent');
    await click('LOCK'); await waitFor(`${status('locked')} && ${noChallenge} && ${count(0)}`);
    await clean();
    await command('browsingContext.navigate', { context, url: 'about:blank', wait: 'complete' });
    await command('browsingContext.close', { context });
    context = undefined;
    reopened = parseReopened(await clientBound(privateControl('REOPEN_SAME_VAULT'), 10000), config);
    ({ context } = await command('browsingContext.create', { type: 'tab' }));
    await command('browsingContext.navigate', { context, url: reopened.management + '/manage/secrets', wait: 'complete' });
    // Actual Pairing form clears the selected credential before its asynchronous request.
    await input('Pairing credential', config.pairing);
    await click('Pair explicitly');
    await waitFor(`document.querySelector('[role="alert"]')?.textContent === 'Pairing denied, expired or unavailable.' &&
      document.querySelector('input[aria-label="Pairing credential"]')?.value === '' &&
      !!(${button('Pair explicitly')}) && (${button('Pair explicitly')}).disabled &&
      document.querySelector('main h1')?.textContent === 'Pair this Bestie origin'`);
    await clean();
    await input('Pairing credential', reopened.pairing);
    await click('Pair explicitly');
    await waitFor(`${status('locked')} && ${noChallenge} && ${count(0)}`);
    await clean();
    await click('UNLOCK'); await challenge('UNLOCK'); await settled(); await waitFor(count(2));
    require(await revision() === persisted.catalog);
    require(sameEntry(await entry('TOKEN'), persisted.TOKEN) && sameEntry(await entry('SHORT'), persisted.SHORT));
    await clean(); checks.add('unlock-persistence');
    // Observe actual authenticated packaged-UI requests, never manufacture a view or credential.
    // Collector support is mandatory: protocol rejection fails closed, with no alternate transport.
    ({ subscription } = await command('session.subscribe', { events: ['network.responseCompleted', 'network.beforeRequestSent'], contexts: [context] }));
    ({ collector } = await command('network.addDataCollector', {
      contexts: [context], dataTypes: ['response'], maxEncodedDataSize: 65536,
    }));
    require(typeof subscription === 'string' && typeof collector === 'string');
    collecting = true;
    const response = async (path, start) => {
      // Receipt wait shares the existing whole-journey cap; it never repeats an HTTP operation.
      const end = Math.min(deadline, performance.now() + 8000);
      while (observations.length === start && active && performance.now() < end) {
        await new Promise(resolve => setImmediate(resolve));
      }
      require(performance.now() < end && observations.length === start + 1);
      const observed = observations[start];
      require(observed.method === 'GET' && observed.url === reopened.management + path &&
        observed.status === 200 && observed.cached === false);
      const data = await command('network.getData', { collector, request: observed.request, dataType: 'response' }, end);
      require(data.bytes && ['string', 'base64'].includes(data.bytes.type) && typeof data.bytes.value === 'string');
      const text = data.bytes.type === 'base64' ? Buffer.from(data.bytes.value, 'base64').toString('utf8') : data.bytes.value;
      require(text.length <= 65536);
      const value = JSON.parse(text);
      await command('network.disownData', { collector, request: observed.request, dataType: 'response' }, end);
      return value;
    };
    await click('Back to Tasks');
    await waitFor(`document.querySelector('main h1')?.textContent === 'Tasks' && !!(${button('SAVE')})`);
    const initialTasks = taskProjection(await response('/api/bestie/tasks', 0));
    // A real Refresh before editing is required even after the initial navigation response.
    let receipt = observations.length;
    await click('Refresh');
    const taskBefore = taskProjection(await response('/api/bestie/tasks', receipt));
    require(taskBefore === initialTasks);
    await waitFor(`Array.from(document.querySelectorAll('main p')).some(p => p.textContent === ${JSON.stringify('Revision: ')} + ${JSON.stringify(taskBefore)}) && ${count(0)} && !!(${button('SAVE')})`);
    await click('SAVE');
    await waitFor(`document.querySelector('[aria-label="Explicit management action"] h2')?.textContent === 'SAVE' &&
      !!document.querySelector('input[aria-label="Environment variable"]') && !!document.querySelector('input[aria-label="Secret reference"][list]')`);
    receipt = observations.length;
    await click('Refresh secret name suggestions');
    require(namesProjection(await response('/api/bestie/secrets/names', receipt), persisted));
    const options = `(() => {
      const e = document.querySelector('input[aria-label="Secret reference"]');
      const d = e?.list;
      return d?.tagName === 'DATALIST' && d.options.length === 2 &&
        Array.from(d.options, o => o.value).sort().join(',') === '\${secrets.SHORT},\${secrets.TOKEN}' &&
        Array.from(d.options).every(o => o.textContent === '' && o.label === '' &&
          o.attributes.length === 1 && o.hasAttribute('value'));
    })()`;
    await waitFor(options);
        await clean(['ab****yz', '********']); await historyClean(['ab****yz', '********']);
    await bodyClean(['ab****yz', '********']);
    await input('Environment variable', 'PREP_TOKEN', false);
    // Select the exact supplied option value, not a hardcoded substitute or JSON injection.
    require(await evaluate(`(() => {
      const e = document.querySelector('input[aria-label="Secret reference"]');
      const selected = e?.list && Array.from(e.list.options).find(o => o.value === '\${secrets.TOKEN}');
      if (!selected || e.disabled || e.type !== 'text') { return false; }
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(e, selected.value);
      e.dispatchEvent(new Event('input', { bubbles: true })); return true;
    })()`));
    await click('Add environment reference to draft');
    await waitFor(`document.querySelector('input[aria-label="Environment variable"]')?.value === '' &&
      document.querySelector('input[aria-label="Secret reference"]')?.value === '' &&
      !!(${button('Remove environment PREP_TOKEN')})`);
    require(referenceDraft(await evaluate(`document.querySelector('textarea[aria-label="JSON input"]')?.value`)));
    require(await evaluate(`(() => {
      const d = document.querySelector('[aria-label="Explicit management action"]');
      return d?.querySelector('input[type="checkbox"]')?.checked === false && (${button('Apply explicit action')})?.disabled === true;
    })()`));
        await clean(['ab****yz', '********']); await historyClean(['ab****yz', '********']);
    await click('Cancel without changes');
    await waitFor(`!document.querySelector('[aria-label="Explicit management action"]')`);
    receipt = observations.length;
    await click('Refresh');
    const taskAfter = taskProjection(await response('/api/bestie/tasks', receipt));
    require(taskAfter === taskBefore);
    await waitFor(`Array.from(document.querySelectorAll('main p')).some(p => p.textContent === ${JSON.stringify('Revision: ')} + ${JSON.stringify(taskAfter)}) && ${count(0)} && !!(${button('SAVE')})`);
    // End passive collection before later Secrets requests; no change to the original private pipe.
    require(!unexpectedWrite);
    collecting = false;
    await command('network.removeDataCollector', { collector }); collector = undefined;
    await command('session.unsubscribe', { subscriptions: [subscription] }); subscription = undefined;
    observations.length = 0;
    await click('Secrets');
    await waitFor(`document.querySelector('main h1')?.textContent === 'Secrets' && ${status('available')} && ${noChallenge} && ${count(2)}`);
    await settled();
    require(await revision() === persisted.catalog);
    require(sameEntry(await entry('TOKEN'), persisted.TOKEN) && sameEntry(await entry('SHORT'), persisted.SHORT));
        await clean(); await historyClean();
    const completionVerified = true;
    await mutation('TOKEN', undefined, true); await challenge('PERSIST'); await settled(); await waitFor(count(1));
    await mutation('SHORT', undefined, true); await challenge('PERSIST'); await settled(); await waitFor(count(0));
    await clean(); checks.add('delete-empty');
    await click('LOCK'); await waitFor(`${status('locked')} && ${count(0)}`);
    await click('UNLOCK'); await challenge('UNLOCK'); await settled(); await waitFor(count(0));
    await clean(); checks.add('dom-storage-clean');
    // Pending local dialog only: never Apply, answer a challenge, or dispatch a write.
    // ManagementPage swaps SecretsPage for Tasks, then mounts a fresh SecretsPage.
    const navigationBefore = await revision();
    await click('Add secret');
    await input('Secret name', 'NAV_PENDING', false);
    await input('Secret value', config.longValue);
    require(await evaluate(`(() => {
      const d = document.querySelector('[role="dialog"][aria-label="Confirm secret mutation"]');
      const c = d?.querySelector('input[type="checkbox"]');
      const v = d?.querySelector('input[aria-label="Secret value"]');
      if (!c || c.checked || v?.type !== 'password' || v.value !== ${JSON.stringify(config.longValue)}) { return false; }
      c.click(); return true;
    })()`));
    await waitFor(`!!(${button('Apply secret mutation')}) && !(${button('Apply secret mutation')}).disabled`);
    // Keep original element references only in this bounded page-local closure.
    // Checking the detached elements proves cleanup, not just absence from the new DOM.
    require(await evaluate(`(() => new Promise(resolve => {
      const d = document.querySelector('[role="dialog"][aria-label="Confirm secret mutation"]');
      const fields = d ? Array.from(d.querySelectorAll('input[type="password"]')) : [];
      const back = ${button('Back to Tasks')};
      if (fields.length !== 1 || fields[0].value !== ${JSON.stringify(config.longValue)} || !back || back.disabled) {
        resolve(false); return;
      }
      let timer;
      const observer = new MutationObserver(() => {
        if (document.querySelector('main h1')?.textContent === 'Tasks' && !d.isConnected) {
          observer.disconnect(); clearTimeout(timer);
          resolve(fields.every(e => !e.isConnected && e.value === ''));
        }
      });
      timer = setTimeout(() => { observer.disconnect(); resolve(false); }, 5000);
      observer.observe(document.body, { childList: true, subtree: true });
      back.click();
    }))()`));
    await clean(); await historyClean();
    await click('Secrets');
    await waitFor(`document.querySelector('main h1')?.textContent === 'Secrets' && ${status('available')} && ${noChallenge} && ${count(0)}`);
    await settled();
    require(await evaluate(`!document.querySelector('[role="dialog"]') &&
      Array.from(document.querySelectorAll('input[type="password"],textarea')).every(e => e.value === '')`));
    require(await revision() === navigationBefore);
    await clean(); await historyClean();
    // Reopen the real dialog: name/value/consent must not survive the route swap.
    await click('Add secret');
    await waitFor(`!!document.querySelector('[role="dialog"][aria-label="Confirm secret mutation"]')`);
    require(await evaluate(`(() => {
      const d = document.querySelector('[aria-label="Confirm secret mutation"]');
      const n = d?.querySelector('input[aria-label="Secret name"]');
      const v = d?.querySelector('input[aria-label="Secret value"]');
      const c = d?.querySelector('input[type="checkbox"]');
      const apply = ${button('Apply secret mutation')};
      return n?.value === '' && !n.disabled && v?.type === 'password' && v.value === '' &&
        c?.checked === false && apply?.disabled === true;
    })()`));
    await clean(); await historyClean();
    await click('Cancel');
    await waitFor(`!document.querySelector('[aria-label="Confirm secret mutation"]')`);
    require(await revision() === navigationBefore); require(await evaluate(count(0)));
    await clean(); await historyClean(); checks.add('navigation-pending-add-unchanged');
    // Award only after the new draft/cancel/fresh-response proof AND all twelve old proofs.
    require(completionVerified && checks.size === 12);
    checks.add('task-environment-reference-completion-unchanged');
    return result('passed', checks);
  } catch {
    return result('failed', checks);
  } finally {
    // Release passive protocol resources even on a failed assertion, without resetting deadlines.
    collecting = false;
    try {
      if (collector) { await command('network.removeDataCollector', { collector }); }
      if (subscription) { await command('session.unsubscribe', { subscriptions: [subscription] }); }
    } catch { /* The external observer still owns complete session teardown. */ }
    observations.length = 0;
    active = false;
    for (const waiter of pending.values()) { waiter.reject(new Error('closed')); }
    pending.clear();
    socket.removeEventListener('message', onMessage);
    socket.removeEventListener('close', onClose);
    socket.removeEventListener('error', onClose);
    config = undefined;
    reopened = undefined;
    // Do NOT claim cleanup: the unchanged reviewed observer must close/observe Firefox,
    // socket, server, private pipe and profile even on partial startup, timeout or failure.
  }
}
