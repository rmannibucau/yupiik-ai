import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';

let container: HTMLDivElement;
let root: Root;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.useRealTimers(); vi.restoreAllMocks(); });
const flush = async () => { await act(async () => { await Promise.resolve(); }); };
const click = async (label: string, scope: ParentNode = container) => { await act(async () => {
  const button = [...scope.querySelectorAll('button')].find(value => value.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };

it('uses projected task names as text and falls back to stable IDs for unusable names', async () => {
  const rows = [
    { id: 'named-task', title: 'named-task', fields: { name: '<img src=x>', prompt: '<redacted>' } },
    { id: 'redacted-task', title: 'redacted-task', fields: { name: '<redacted>' } },
    { id: 'missing-name', title: '<redacted>', fields: {} },
    { id: 'blank-name', title: '', fields: { name: '  ' } },
    { id: 'invalid-name', title: '<redacted>', fields: { name: 123 } },
  ];
  configureWebTransport((async () => Response.json({
    page: 'tasks', status: 'available', revision: '7', message: 'Task definitions', actions: [],
    rows: rows.map(row => ({ ...row, revision: '2', actions: [] })),
  })) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="tasks" />)); await flush();
  expect([...container.querySelectorAll('article h2')].map(heading => heading.textContent))
    .toEqual(['<img src=x>', 'redacted-task', 'missing-name', 'blank-name', 'invalid-name']);
  expect(container.querySelector('img')).toBeNull();
  expect(container.querySelectorAll('article pre')[1].textContent).toContain('"name": "<redacted>"');
});

it('renders adversarial metadata as text; listing and canceling do not acknowledge or dispatch', async () => {
  const calls: RequestInit[] = [];
  configureWebTransport((async (_input, init) => {
    calls.push(init ?? {});
    return new Response(JSON.stringify({ page: 'inbox', revision: 'journal2', status: 'available', message: 'Explicit read only', actions: [], rows: [{
      id: 'item', revision: 'content1', title: '<img src=x onerror=alert(1)>',
      fields: { summary: '<script>paid()</script>', link: '[click](javascript:paid())' },
      actions: [{ id: 'ACKNOWLEDGE', paid: false, destructive: false, input: false }],
    }] }));
  }) as typeof fetch);
  await act(async () => { root.render(<ManagementPage page="inbox" />); }); await flush();
  expect(container.querySelector('img')).toBeNull(); expect(container.querySelector('script')).toBeNull(); expect(container.querySelector('a')).toBeNull();
  expect(container.textContent).toContain('<script>paid()</script>');
  expect(calls).toHaveLength(1);
  await click('Mark as read');
  expect(document.activeElement).toBe(container.querySelector('.bestie-management-editor'));
  expect(container.querySelector<HTMLButtonElement>('button:not([disabled])')).not.toBeNull();
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Confirm: Mark as read')!.disabled).toBe(true);
  await click('Cancel without changes');
  expect(document.activeElement?.textContent).toBe('Mark as read');
  expect(calls).toHaveLength(1);
});

it('requires fresh explicit consent and sends exactly the shown revision once', async () => {
  const commands: unknown[] = [];
  configureWebTransport((async (_input, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string)); return new Response(JSON.stringify({ status: 'applied', message: 'Read marker only', data: {} }));
    }
    return new Response(JSON.stringify({ page: 'inbox', revision: '7', status: 'available', message: 'Read only', actions: [], rows: [{
      id: 'item', revision: '2', title: 'Uncertain run', fields: { unread: true, content: { needsAttention: true } },
      actions: [{ id: 'ACKNOWLEDGE', paid: false, destructive: false, input: false }],
    }] }));
  }) as typeof fetch);
  await act(async () => { root.render(<ManagementPage page="inbox" />); }); await flush();
  await click('Mark as read');
  await act(async () => { container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click(); });
  await click('Confirm: Mark as read');
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'item', expectedRevision: '7', targetRevision: '2', consent: true, input: {} });
  expect((commands[0] as { requestId: string }).requestId).toMatch(/^[a-f0-9-]+$/);
});

it('filters inbox booleans independently and with search without acknowledging or dispatching', async () => {
  const calls: RequestInit[] = [];
  const entries = [
    { id: 'both', unread: true, content: { needsAttention: true } },
    { id: 'unread', unread: true, content: { needsAttention: false } },
    { id: 'read-blocked', unread: false, content: { needsAttention: true } },
    { id: 'read-clear', unread: false, content: { needsAttention: false } },
    { id: 'unknown', unread: null, content: {} },
    { id: 'malformed', unread: 'true', content: { needsAttention: 'true' } },
  ];
  configureWebTransport((async (_input, init) => {
    calls.push(init ?? {});
    return new Response(JSON.stringify({ page: 'inbox', revision: '7', status: 'available', message: 'Read only', actions: [],
      rows: entries.map(entry => ({ id: entry.id, revision: '2', title: entry.id, fields: entry, actions: [] })) }));
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="inbox" />)); await flush();
  const titles = () => [...container.querySelectorAll('article h2')].map(element => element.textContent);
  const toggle = async (label: string) => { await act(async () => {
    [...container.querySelectorAll('label')].find(element => element.textContent === label)!.querySelector('input')!.click();
  }); };
  expect(titles()).toEqual(entries.map(entry => entry.id));
  expect(container.querySelectorAll('article')[0].textContent).toContain('Unread: true; attention: true');
  expect(container.querySelectorAll('article')[3].textContent).toContain('Unread: false; attention: false');
  expect(container.querySelectorAll('article')[4].textContent).toContain('Unread: unknown; attention: unknown');
  expect(container.querySelectorAll('article')[5].textContent).toContain('Unread: unknown; attention: unknown');
  await toggle('Unread only'); expect(titles()).toEqual(['both', 'unread']);
  await toggle('Needs attention only'); expect(titles()).toEqual(['both']);
  await toggle('Unread only'); expect(titles()).toEqual(['both', 'read-blocked']);
  const search = container.querySelector<HTMLInputElement>('[aria-label="Search this bounded projection"]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search, 'read-blocked');
    search.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(titles()).toEqual(['read-blocked']);
  expect(calls).toHaveLength(1);
  await click('Refresh'); await flush();
  expect(titles()).toEqual(['read-blocked']);
  expect(calls).toHaveLength(2); expect(calls.every(call => call.method !== 'POST')).toBe(true);
});

it('keeps acknowledged blocked inbox content under attention but not unread', async () => {
  let unread = true;
  const commands: unknown[] = [];
  configureWebTransport((async (_input, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string)); unread = false;
      return new Response(JSON.stringify({ status: 'applied', message: 'Read marker only', data: {} }));
    }
    return new Response(JSON.stringify({ page: 'inbox', revision: '7', status: 'available', message: 'Read only', actions: [], rows: [{
      id: 'item', revision: '2', title: 'Blocked item', fields: { unread, content: { needsAttention: true } },
      actions: [{ id: 'ACKNOWLEDGE', paid: false, destructive: false, input: false }],
    }] }));
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="inbox" />)); await flush();
  const filters = container.querySelectorAll<HTMLInputElement>('fieldset input[type=checkbox]');
  await act(async () => { filters[1].click(); });
  await click('Mark as read');
  await act(async () => { container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click(); });
  await click('Confirm: Mark as read'); await flush();
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'item', expectedRevision: '7', targetRevision: '2' });
  expect(container.querySelector('article')?.textContent).toContain('Unread: false; attention: true');
  await act(async () => { filters[0].click(); });
  expect(container.querySelector('article')).toBeNull();
  expect(commands).toHaveLength(1);
});

it('shows an honest unavailable state with no hidden model action', async () => {
  const transport = vi.fn(async () => new Response(JSON.stringify({ page: 'knowledge', revision: 'unavailable', status: 'unavailable', message: 'Controller adapter not connected', rows: [], actions: [] })));
  configureWebTransport(transport as typeof fetch);
  await act(async () => { root.render(<ManagementPage page="knowledge" />); }); await flush();
  expect(container.textContent).toContain('unavailable'); expect(transport).toHaveBeenCalledTimes(1);
  expect(container.querySelector('.bestie-management-editor')).toBeNull();
});

it('forgets only the exact displayed canonical item after explicit consent', async () => {
  const commands: unknown[] = [];
  configureWebTransport((async (_input, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string));
      return new Response(JSON.stringify({ status: 'forgotten', message: 'Journal-controlled copies only', data: { itemId: 'canonical-item' } }));
    }
    return new Response(JSON.stringify({ page: 'knowledge', revision: '12', status: 'ready', message: 'Canonical knowledge', actions: [], rows: [{
      id: 'canonical-item', revision: '12', title: 'Explicit preference', fields: { humanProtected: true },
      actions: [{ id: 'FORGET', paid: false, destructive: true, input: false }],
    }] }));
  }) as typeof fetch);
  await act(async () => { root.render(<ManagementPage page="knowledge" />); }); await flush();
  expect(commands).toHaveLength(0);
  await click('Forget item');
  expect(container.querySelector<HTMLInputElement>('input[aria-label="Target identity"]')!.disabled).toBe(true);
  expect(commands).toHaveLength(0);
  await act(async () => { container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click(); });
  await click('Confirm: Forget item');
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'canonical-item', expectedRevision: '12', targetRevision: '12', consent: true, input: {} });
  expect(container.textContent).toContain('Journal-controlled copies only');
});

it('refreshes Activity sequentially at configured cadence, retains stale observations and stops on navigation', async () => {
  vi.useFakeTimers();
  let calls = 0;
  let settle: (response: Response) => void = () => {};
  const observation = () => new Response(JSON.stringify({ page: 'activity', revision: '5', status: 'partial', message: 'Persisted only', actions: [], rows: [{
    id: 'activity', revision: '5', title: 'Activity and storage monitoring', actions: [], fields: {
      sampledAt: '2026-11-29T00:00:00Z', committedRevision: 5, refreshIntervalMillis: 3000,
      work: { status: 'last-recorded', waiting: 2, active: null }, retention: { maxAge: 'P7D' },
      runRecordsStatus: 'observed', runRecordsRevision: '6', runRecords: [{ runId: 'waiting1', taskId: 'task1', status: 'WAITING', claimsHeld: true, nextEligible: '2026-11-29T01:00:00Z' }],
      storage: [{ category: 'workspaces', status: 'partial', observedBytes: 12, sampledAt: '2026-11-28T00:00:00Z' }],
    },
  }] }));
  configureWebTransport((async (_input, init) => {
    expect(init?.method).not.toBe('POST'); calls++;
    if (calls === 1) { return observation(); }
    if (calls === 2) { return new Promise<Response>(resolve => { settle = resolve; }); }
    throw new Error('offline');
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="activity" />)); await flush();
  expect(container.querySelector('[aria-label="Activity overview"]')?.textContent).toContain('unknown');
  expect(container.querySelector('table')?.textContent).toContain('workspaces');
  expect(container.querySelectorAll('table:first-of-type thead th').length).toBeGreaterThan(0);
  expect([...container.querySelectorAll('table')].every(table => table.querySelectorAll('thead th').length === 2)).toBe(true);
  expect(container.querySelector('[aria-label="Run state WAITING"]')?.textContent).toContain('claims held: true');
  expect(container.querySelector('[aria-label="Run state WAITING"] time')?.getAttribute('datetime')).toBe('2026-11-29T01:00:00.000Z');
  await act(async () => { await vi.advanceTimersByTimeAsync(2999); }); expect(calls).toBe(1);
  await act(async () => { await vi.advanceTimersByTimeAsync(1); }); expect(calls).toBe(2);
  await act(async () => { await vi.advanceTimersByTimeAsync(60000); }); expect(calls).toBe(2);
  await act(async () => { settle(observation()); }); await flush();
  await act(async () => { await vi.advanceTimersByTimeAsync(3000); }); expect(calls).toBe(3);
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('stale');
  expect(container.querySelector('table')?.textContent).toContain('12');
  await act(async () => root.render(<ManagementPage page="tasks" />)); await flush();
  const stopped = calls;
  await act(async () => { await vi.advanceTimersByTimeAsync(60000); }); expect(calls).toBe(stopped);
});

it.each(['runs', 'activity'] as const)('shows resume timing only for waiting runs in %s', async (page) => {
  const nextEligible = '2026-11-29T01:00:00Z';
  const records = [
    { runId: 'valid', status: 'waiting', nextEligible },
    { runId: 'missing', status: 'WAITING' },
    { runId: 'invalid', status: 'waiting', nextEligible: 'not a timestamp' },
    { runId: 'failed', status: 'failed' },
    { runId: 'cancelled', status: 'cancelled', nextEligible },
  ];
  const row = { revision: '1', actions: [] };
  configureWebTransport((async () => Response.json({ revision: '1', status: 'available', message: '', actions: [], rows: page === 'activity'
    ? [{ ...row, id: 'activity', title: 'Activity', fields: { runRecords: records.map(record => ({ ...record, taskId: record.runId })) } }]
    : records.map(record => ({ ...row, id: record.runId, title: record.runId, fields: record }))
  })) as typeof fetch);
  await act(async () => root.render(<ManagementPage page={page} />));
  await flush();
  const entry = (id: string) => [...container.querySelectorAll(page === 'runs' ? 'article' : '.bestie-activity-runs > li')]
    .find(element => element.querySelector(page === 'runs' ? 'h2' : 'strong')?.textContent?.split(' / ')[0] === id)!;
  expect(entry('valid').textContent).toContain('Earliest resume time:');
  expect(entry('valid').querySelector('time')?.getAttribute('datetime')).toBe('2026-11-29T01:00:00.000Z');
  for (const id of ['missing', 'invalid']) {
    expect(entry(id).textContent).toContain('Earliest resume time: Unavailable. Inspect run diagnostics.');
    expect(entry(id).querySelector('time')).toBeNull();
  }
  for (const id of ['failed', 'cancelled']) {
    expect(entry(id).textContent).not.toContain('Earliest resume time:');
    expect(entry(id).querySelector('time')).toBeNull();
  }
});

it('shows recent limits without accounting and separates a retained worker claim from publication evidence', async () => {
  const denial = { code: 'invocation-limit-exhausted', detail: 'No invocation slots remain for this run.', used: 1, cap: 1 };
  configureWebTransport((async (input, init) => {
    expect(init?.method).not.toBe('POST');
    const activity = String(input).endsWith('/activity');
    return Response.json({ revision: '7', status: 'observed', message: '', actions: [], rows: [{
      id: activity ? 'activity' : 'run-1', revision: '1', title: 'Review', actions: [], fields: activity ? {
        runRecordsStatus: 'observed', runRecords: [{ runId: 'run-1', taskId: 'review', budgetDenial: denial }],
      } : {
        status: 'FAILED', reason: denial.code, budgetDenial: denial,
        workerOutcome: { status: 'BLOCKED', summary: 'Report not published', reason: '<b>Publisher rejected the label</b>' },
      },
    }] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="activity" />));
  await flush();
  const recent = container.querySelector('[aria-label="Recent run limits"]')!;
  expect(recent.textContent).toContain('1 / 1 invocations used');
  await click('Inspect limit for run-1');
  await flush();
  const article = container.querySelector('article')!;
  expect([...article.querySelectorAll('h3')].map(heading => heading.textContent)).toEqual([
    'Report publication', 'Worker-reported outcome: BLOCKED', 'Controller disposition',
  ]);
  expect(article.textContent).toContain('No publication receipt is available');
  expect(article.textContent).toContain('<b>Publisher rejected the label</b>');
  expect(article.textContent).not.toContain('Review the task’s continuation settings');
  expect(article.querySelector('b')).toBeNull();
});

it('shows timestamped controller budget denials in Activity and run detail without mixing in worker text', async () => {
  const admittedAt = '2026-12-01T10:00:00Z';
  const observedAt = '2026-12-01T10:01:00Z';
  const workerText = 'Unverified worker explanation';
  const denials = [
    { runId: 'run-1', taskId: 'review', observedAt, limit: 'daily-money-limit', used: 0, cap: 1250000, requested: 1300000, currency: 'EUR', reason: workerText },
    { runId: 'run-1', observedAt: '2026-12-01T10:00:30Z', limit: 'run-money-limit', used: null, cap: 3000000, requested: null, detail: 'The controller could not reserve the monetary envelope.' },
    { runId: 'run-1', observedAt: '2026-12-01T10:00:15Z', limit: 'daily-request-limit', used: 20, cap: 20, requested: 1 },
  ];
  const transport = vi.fn(async (input: unknown, init?: RequestInit) => {
    expect(init?.method).not.toBe('POST');
    const activity = String(input).endsWith('/activity');
    return Response.json({ revision: '7', status: 'observed', message: '', actions: [], rows: [{
      id: activity ? 'activity' : 'run-1', revision: '1', title: 'Review', actions: [], fields: activity ? {
        budgetDenials: denials, budgetDenialsStatus: 'last-recorded',
        runRecords: [{ runId: 'run-1', taskId: 'review', admittedAt, reason: 'budget-exhausted' }],
      } : {
        budgetDenials: denials, admittedAt, reason: 'budget-exhausted', workerOutcome: { status: 'BLOCKED', summary: workerText },
      },
    }] });
  });
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="activity" />));
  await flush();
  const history = () => container.querySelector('[aria-label="Budget denial history"]')!;
  const facts = (row: Element) => Object.fromEntries([...row.querySelectorAll('dl > div')].map(item => [item.querySelector('dt')!.textContent, item.querySelector('dd')!.textContent]));
  const rows = [...history().querySelectorAll('li')];
  expect(rows).toHaveLength(3);
  expect([...history().querySelectorAll('time')].map(time => time.title)).toEqual(denials.map(denial => denial.observedAt));
  expect(rows[0]?.textContent).toContain('Blocked by the daily monetary limit.');
  expect(facts(rows[0]!)).toMatchObject({ Run: 'run-1', Task: 'review', Limit: 'daily-money-limit', Used: '0 EUR micros', Cap: '1250000 EUR micros', Requested: '1300000 EUR micros' });
  expect(rows[1]?.querySelector('p')?.textContent).toBe(denials[1]?.detail);
  expect(facts(rows[1]!)).toMatchObject({ Used: 'unknown', Cap: '3000000 micros', Requested: 'unknown' });
  expect(facts(rows[1]!)).not.toHaveProperty('Task');
  expect(facts(rows[2]!)).toMatchObject({ Used: '20', Requested: '1' });
  expect(history().textContent).not.toContain(workerText);
  expect(history().textContent).not.toContain('exact controller cause was not recorded');
  expect(container.querySelector('[aria-label="Recent run limits"] time')).toBeNull();

  await act(async () => rows[0]!.querySelector('button')!.click());
  await flush();
  expect(transport.mock.calls.at(-1)?.[0]).toBe('/api/bestie/runs/run-1');
  expect(history().querySelector('time')?.title).toBe(observedAt);
  expect(history().querySelector(`time[title="${admittedAt}"]`)).toBeNull();
  expect(container.querySelector(`time[title="${admittedAt}"]`)).not.toBeNull();
  expect(facts(history().querySelector('li')!)).not.toHaveProperty('Task');
  expect(history().textContent).not.toContain(workerText);
  expect(container.querySelector('[aria-label="Worker-reported outcome"]')?.textContent).toContain(workerText);
  expect(container.textContent).toContain('Budget limit reached; the exact controller cause was not recorded.');
});

it.each([
  ['last-recorded', 'No recorded budget denials.'],
  ['unavailable', 'Budget denial history is unavailable.'],
])('distinguishes empty Activity history with status %s from unavailable history', async (budgetDenialsStatus, message) => {
  configureWebTransport((async () => Response.json({ revision: '7', status: 'observed', message: '', actions: [], rows: [{
    id: 'activity', revision: '1', title: 'Activity', actions: [], fields: { budgetDenials: [], budgetDenialsStatus },
  }] })) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="activity" />));
  await flush();
  const history = container.querySelector('[aria-label="Budget denial history"]')!;
  expect(history.querySelector('p')?.textContent).toBe(message);
  expect(history.querySelector('li')).toBeNull();
});

it('groups reports by owning task and run and drills into exact records with model-free reads', async () => {
  const calls: string[] = [];
  configureWebTransport((async (input, init) => {
    expect(init?.method).not.toBe('POST'); calls.push(String(input));
    return new Response(JSON.stringify({ page: 'reports', revision: '9', status: 'available', message: 'Unverified', actions: [], rows: [
      { id: 'report1', revision: '1', title: '<script>report</script>', fields: { taskId: 'task1', runId: 'run1' }, actions: [] },
      { id: 'report2', revision: '2', title: 'Second', fields: { context: { taskId: 'task1', runId: 'run2' }, privacyPurgeStatus: 'pending' }, actions: [] },
    ] }));
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="reports" />)); await flush();
  const groups = container.querySelector('[aria-label="Reports grouped by task and run"]')!;
  expect(groups.querySelectorAll('h3')).toHaveLength(1);
  expect(groups.querySelectorAll('h4')).toHaveLength(2);
  expect(groups.querySelector('script')).toBeNull();
  expect(groups.querySelectorAll('article')).toHaveLength(2);
  expect(container.querySelectorAll('article')).toHaveLength(2);
  expect(groups.textContent).toContain('Privacy purgepending');
  await click('Inspect report Second'); await flush();
  expect(calls.at(-1)).toBe('/api/bestie/reports/report2');
  expect(document.activeElement).toBe(container.querySelector('h1'));
  await click('Back to complete bounded list'); await flush();
  expect(calls.at(-1)).toBe('/api/bestie/reports');
  await click('Inspect run run1'); await flush();
  expect(calls.at(-1)).toBe('/api/bestie/runs/run1');
});

it('shows purged report dates as unknown while preserving real report dates', async () => {
  const publishedAt = Date.parse('2026-12-03T00:00:00Z');
  const expiresAt = Date.parse('2026-12-04T00:00:00Z');
  configureWebTransport((async () => Response.json({ revision: '2', status: 'available', message: '', actions: [], rows: [
    { id: 'purged', revision: '1', title: 'Unavailable report', fields: { status: 'expired', publishedAt: 0, expiresAt: 0 }, actions: [] },
    { id: 'dated', revision: '2', title: 'Dated report', fields: { status: 'expired', publishedAt, expiresAt }, actions: [] },
  ] })) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="reports" />));
  await flush();
  const articles = [...container.querySelectorAll('article')];
  const purged = articles.find(article => article.textContent?.includes('Unavailable report'))!;
  const dated = articles.find(article => article.textContent?.includes('Dated report'))!;
  expect(purged.querySelector('dl')?.textContent).toContain('PublicationexpiredPublished atunknownExpires atunknown');
  expect(purged.querySelector('time')).toBeNull();
  expect([...dated.querySelectorAll('time')].map(time => time.dateTime)).toEqual([
    '2026-12-03T00:00:00.000Z', '2026-12-04T00:00:00.000Z',
  ]);
});

it('shows recorded run state and drills into a run and its sanitized diagnostics without POSTing', async () => {
  const calls: string[] = [];
  const failureCause = { code: 'TURN_INTERNAL', phase: 'agent turn', detail: 'An unexpected internal error stopped the agent.' };
  const failureExcerpt = ['java.lang.IllegalStateException', '    at io.yupiik.ia.Example.run:42', 'Caused by: java.io.IOException'];
  configureWebTransport((async (url, init) => {
    expect(init?.method).not.toBe('POST'); calls.push(String(url));
    const diagnostics = String(url).includes('/diagnostics');
    return Response.json({ status: 'available', revision: '42', message: 'Recorded data only', actions: [], rows: diagnostics ? [
      { id: 'event', revision: '3', title: 'policy-denied', actions: [], fields: { phase: 'preparing', outcome: 'blocked', createdAt: 0, detail: '<script>untrusted</script>', failureCause } },
    ] : [
      { id: 'run-1', revision: '4', title: 'Task', actions: [], fields: { status: 'FAILED', reason: 'worker-failed', admittedAt: '2026-12-03T00:00:00.094805218Z', expiresAt: '2026-12-03T00:30:00Z', cancelRequested: false, failureCause, failureExcerpt: String(url).endsWith('/run-1') ? failureExcerpt : null } },
      ...(!String(url).endsWith('/run-1') ? [{ id: 'run-2', revision: '4', title: 'Held task', actions: [], fields: { status: 'RECONCILIATION_REQUIRED', reason: 'effects-unconfirmed', claimsHeld: true } }] : []),
    ] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  expect(container.querySelector('article dl')?.textContent).toContain('Recorded stateFAILED');
  expect([...container.querySelectorAll('article:first-of-type dt')].map(dt => dt.textContent)).toEqual(expect.arrayContaining(['Admitted at', 'Expires at']));
  const [admitted, expires] = container.querySelectorAll('article time');
  expect(admitted.getAttribute('datetime')).toBe('2026-12-03T00:00:00.094Z');
  expect(admitted.getAttribute('title')).toBe('2026-12-03T00:00:00.094805218Z');
  expect(expires.getAttribute('datetime')).toBe('2026-12-03T00:30:00.000Z');
  expect(container.querySelector('article')?.textContent).toContain('The worker ended without an accepted completion');
  expect(container.querySelector('[aria-label="Failure cause"]')?.textContent).toContain(failureCause.detail);
  expect(container.querySelector('article dl')?.textContent).toContain('Cancellation requestedfalse');
  expect(container.textContent).toContain('External effects could not be confirmed');
  expect(container.querySelector('[aria-label="Exception excerpt"]')).toBeNull();
  await click('Inspect run', container.querySelector('article')!);
  expect(container.querySelector('[aria-label="Exception excerpt"]')?.textContent).toBe(failureExcerpt.join('\n'));
  await click('Inspect run diagnostics');
  expect(calls).toEqual(['/api/bestie/runs', '/api/bestie/runs/run-1', '/api/bestie/diagnostics/run-1']);
  expect(document.activeElement).toBe(container.querySelector('h1'));
  expect(container.querySelector('article time')?.getAttribute('datetime')).toBe('1970-01-01T00:00:00.000Z');
  expect(container.querySelector('article')?.textContent).toContain('<script>untrusted</script>');
  expect(container.querySelector('[aria-label="Failure cause"]')?.textContent).toContain(failureCause.code);
  expect(container.querySelector('script')).toBeNull();
});

const recoveryAction = { id: 'RECONCILE', paid: false, destructive: true, input: false };
const heldRun = { id: 'held-run', title: 'Held task', revision: '4', actions: [recoveryAction], fields: {
  status: 'RECONCILIATION_REQUIRED', claimsHeld: true, reason: 'effects-unconfirmed',
} };
const runsObservation = (rows = [heldRun], revision = '42') => Response.json({ status: 'observed', revision, message: '', actions: [], rows });
const reviewRecovery = 'Review run recovery';
const confirmRecovery = 'Check and release claims if verified';
const authorizeRecovery = async () => { await act(async () => {
  container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click();
}); };

it.each(['list', 'detail'])('offers direct recovery from the held run %s, then requires exact-attempt consent', async (entry) => {
  const calls: string[] = [];
  const commands: unknown[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(String(url));
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string));
      return Response.json({ status: 'recorded', message: '', data: { generation: 4, blockers: [] } });
    }
    return runsObservation(commands.length ? [{ ...heldRun, actions: [], fields: { ...heldRun.fields, status: 'FAILED', claimsHeld: false } }] : [heldRun]);
  }) as typeof fetch);
  const scope = entry === 'detail' ? '/api/bestie/runs/held-run' : '/api/bestie/runs';
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={entry === 'detail' ? heldRun.id : ''} />));
  await click(reviewRecovery, container.querySelector('article')!);
  const editor = () => container.querySelector('.bestie-management-editor')!;
  expect(document.activeElement).toBe(editor());
  expect(editor().querySelector<HTMLInputElement>('[aria-label="Target identity"]')).toMatchObject({ value: heldRun.id, disabled: true });
  expect(editor().textContent).toContain('Run generation: 4');
  expect(editor().textContent).toContain('does not retry, resume, or start a run');
  await click(confirmRecovery, editor());
  await authorizeRecovery();
  await click('Cancel without changes', editor());
  expect(document.activeElement?.textContent).toBe(reviewRecovery);
  await click(reviewRecovery);
  expect(editor().querySelector<HTMLInputElement>('input[type=checkbox]')?.checked).toBe(false);
  expect(calls).toEqual([scope]);
  await authorizeRecovery();
  await click(confirmRecovery, editor());
  expect(calls).toEqual([scope, '/api/bestie/runs/actions/RECONCILE', scope]);
  expect(commands).toEqual([{ target: heldRun.id, expectedRevision: '42', targetRevision: '4', consent: true, input: {}, requestId: expect.any(String) }]);
  expect(container.querySelector('[aria-label="Run recovery result"]')?.textContent).toContain('Run closed as failed; claims released without replay');
  expect([...container.querySelectorAll('button')].map(button => button.textContent)).not.toContain(reviewRecovery);
});

it('explains every recovery blocker and does not offer unadvertised or inapplicable recovery', async () => {
  const guidance = {
    'service-fenced': 'verify ownership and drain status',
    'active-owner-or-drain-required': 'complete a drain before inspecting recovery offline',
    'attempt-unavailable': 'investigate the controller record',
    'nonzero-worker-exit-unverified': 'check the worker exit record',
    'resources-not-drained': 'check custom tool, HTTPS, and Git activity',
    'mediated-effects-unsettled': 'investigate the recorded effects',
    'outcome-present': 'Review the run and Inbox outcome',
    'request-accounting-unsettled': 'review the request records',
    'report-staging-cleanup-unverified': 'check managed report staging',
    'future-blocker': 'ask the service operator to investigate',
  };
  const rows = [heldRun, { ...heldRun, id: 'no-action', actions: [] },
    { ...heldRun, id: 'waiting', fields: { ...heldRun.fields, status: 'WAITING' } }];
  configureWebTransport((async (_url, init) => init?.method === 'POST'
    ? Response.json({ status: 'held', message: '', data: { generation: 4, blockers: Object.keys(guidance) } }) : runsObservation(rows)) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  expect([...container.querySelectorAll('button')].filter(button => button.textContent === reviewRecovery)).toHaveLength(1);
  expect(container.textContent).toContain('Recovery is not offered in this observation');
  await click(reviewRecovery);
  await authorizeRecovery();
  await click(confirmRecovery);
  const result = container.querySelector('[aria-label="Run recovery result"]')!;
  expect(result.textContent).toContain('Run held-run, generation 4: Claims retained');
  expect(result.textContent).toContain('Do not retry this run or submit a replacement');
  const items = [...result.querySelectorAll('li')].map(item => item.textContent);
  for (const [code, detail] of Object.entries(guidance)) {
    expect(items.find(text => text?.startsWith(`${code}:`))).toContain(detail);
  }
});

it.each([409, 503])('does not replay a rejected or uncertain recovery (%s)', async (status) => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    return init?.method === 'POST' ? new Response(null, { status }) : runsObservation([heldRun], calls.length === 1 ? '42' : '43');
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} />));
  await click(reviewRecovery);
  await authorizeRecovery();
  await click(confirmRecovery);
  expect(container.querySelector('[aria-label="Run recovery result"]')).toBeNull();
  expect(container.textContent).not.toContain('Recover exact request receipt');
  expect(container.textContent).toContain(status === 409 ? 'Revision changed' : 'Run recovery outcome is unknown');
  await click(status === 409 ? 'Refresh' : 'Refresh run observation');
  expect(calls).toEqual(['GET /api/bestie/runs/held-run', 'POST /api/bestie/runs/actions/RECONCILE', 'GET /api/bestie/runs/held-run']);
  await click(reviewRecovery);
  expect(container.querySelector('.bestie-management-editor')?.textContent).toContain('Revision 43');
  expect(container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')?.checked).toBe(false);
});

it('does not request diagnostics for a run identity until the bounded lookup is submitted', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    expect(init?.method).not.toBe('POST'); calls.push(String(url));
    return Response.json({ status: 'available', revision: '42', message: 'Recorded data only', actions: [], rows: [] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="diagnostics" />));
  const input = container.querySelector<HTMLInputElement>('form input')!;
  const enter = async (value: string) => { await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  }); };
  await enter('invalid/path');
  expect(container.querySelector<HTMLButtonElement>('form button')!.disabled).toBe(true);
  await enter('run-1');
  expect(calls).toEqual(['/api/bestie/diagnostics']);
  await click('Load diagnostics');
  expect(calls).toEqual(['/api/bestie/diagnostics', '/api/bestie/diagnostics/run-1']);
  expect(container.textContent).toContain('No sanitized events in this projection for the selected run');
  await click('Clear run selection');
  expect(input.value).toBe('');
  expect(calls.at(-1)).toBe('/api/bestie/diagnostics');
});

it('browses to a run with blank inputs and filters its loaded diagnostics without further requests', async () => {
  const calls: string[] = [];
  const run = { id: 'run-1', revision: '4', title: 'Run one', actions: [], fields: { status: 'FAILED' } };
  const events = [
    { id: 'event-1', revision: '1', title: 'policy-denied', actions: [], fields: { phase: 'preparing', outcome: 'blocked' } },
    { id: 'event-2', revision: '2', title: 'provider-http-auth', actions: [], fields: {
      phase: 'provider', outcome: 'failed', detail: 'Check the selected provider credentials in Bestie.',
    } },
  ];
  configureWebTransport((async (url, init) => {
    expect(init?.method).not.toBe('POST'); calls.push(String(url));
    const rows = String(url) === '/api/bestie/runs' ? [run] : String(url) === '/api/bestie/diagnostics/run-1' ? events : [];
    return Response.json({ status: 'available', revision: '42', message: 'Recorded data only', actions: [], rows });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="diagnostics" />));
  expect(container.querySelector<HTMLInputElement>('form input')!.value).toBe('');
  expect(container.querySelector('input[aria-describedby="bestie-diagnostic-filter-help"]')).toBeNull();
  await click('Browse runs');
  await click('Inspect run diagnostics');
  const filter = container.querySelector<HTMLInputElement>('input[aria-describedby="bestie-diagnostic-filter-help"]')!;
  const titles = () => [...container.querySelectorAll('article h2')].map(heading => heading.textContent);
  const enter = async (value: string) => { await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(filter, value);
    filter.dispatchEvent(new Event('input', { bubbles: true }));
  }); };
  expect(filter.value).toBe('');
  expect(filter.form).toBeNull();
  expect(container.textContent).toContain('Leave blank to show all loaded events for this run');
  expect(titles()).toEqual(['policy-denied', 'provider-http-auth']);
  expect(container.textContent).toContain('Check the selected provider credentials in Bestie.');
  await enter(' BLOCKED ');
  expect(titles()).toEqual(['policy-denied']);
  await enter('not present');
  expect(container.textContent).toContain('No loaded events match');
  await enter('');
  expect(titles()).toEqual(['policy-denied', 'provider-http-auth']);
  expect(calls).toEqual(['/api/bestie/diagnostics', '/api/bestie/runs', '/api/bestie/diagnostics/run-1']);
});
