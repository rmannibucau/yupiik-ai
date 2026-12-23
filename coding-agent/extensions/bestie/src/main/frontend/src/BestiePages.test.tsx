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

it('looks up exact log IDs outside the recent Runs list and copies the emitted ID', async () => {
  const recent = 'a'.repeat(64);
  const retained = 'b'.repeat(64);
  const missing = 'c'.repeat(64);
  const calls: string[] = [];
  const row = (id: string, logCorrelationId: string) => ({ id, title: id, revision: '1', fields: { logCorrelationId }, actions: [] });
  configureWebTransport((async (path, init) => {
    expect(init?.method).not.toBe('POST');
    calls.push(String(path));
    return Response.json({ page: 'runs', status: 'last-recorded', revision: '2', message: '', actions: [],
      rows: String(path).endsWith(retained) ? [row('older-run', retained)]
        : String(path).endsWith('/runs') ? [row('recent-run', recent)] : [] });
  }) as typeof fetch);
  const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
  await act(async () => root.render(<ManagementPage page="runs" />)); await flush();
  const search = container.querySelector<HTMLInputElement>('[aria-label="Search Runs"]')!;
  const enter = (value: string) => act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search, value);
    search.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(container.textContent).toContain('recent-run');
  await enter(recent.slice(0, 63));
  expect(container.querySelector('article')).toBeNull();
  await enter(`run=${retained.slice(0, 63)}`);
  expect(container.textContent).toContain('Enter the full 64-character');
  expect(calls).toEqual(['/api/bestie/runs']);
  await enter(` run=${retained} `);
  expect(calls.at(-1)).toBe(`/api/bestie/runs/correlation/${retained}`);
  expect(container.textContent).toContain('older-run');
  expect(container.querySelector<HTMLInputElement>('article input[readonly]')?.value).toBe(retained);
  await click('Copy log correlation ID');
  expect(writeText).toHaveBeenCalledWith(retained);
  expect(container.querySelector('article [role="status"]')?.textContent).toBe('Log correlation ID copied.');
  await enter(missing);
  expect(calls.at(-1)).toBe(`/api/bestie/runs/correlation/${missing}`);
  expect(container.textContent).toContain('No retained run matches this log correlation ID.');
  expect(container.querySelector('article')).toBeNull();
  await enter('');
  expect(calls.at(-1)).toBe('/api/bestie/runs');
  expect(container.textContent).toContain('recent-run');
});

it('shows pending retention only on the matching run, without offering a cleanup action', async () => {
  const reads: string[] = [];
  configureWebTransport((async (path, init) => {
    expect(init?.method).not.toBe('POST');
    reads.push(String(path));
    const row = { id: 'terminal', title: 'Terminal run', revision: '3', actions: [], fields: {
      status: 'succeeded', pendingRetention: { trigger: 'task-deletion', holds: ['accounting-unsettled', 'delivery-unverified'] },
    } };
    return Response.json({ page: 'runs', status: 'observed', revision: '8', message: '', actions: [],
      rows: String(path).endsWith('/terminal') ? [row] : [row,
        { id: 'other', title: 'Other run', revision: '1', actions: [], fields: { status: 'running' } }],
    });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />)); await flush();
  const [terminal, other] = container.querySelectorAll('article');
  const retention = terminal.querySelector('[aria-label="Pending retention"]')!;
  expect(retention.textContent).toContain('Task deletion queued a retention check for this run.');
  expect([...retention.querySelectorAll('li')].map(item => item.textContent))
    .toEqual(['Usage accounting unsettled', 'Terminal delivery unverified']);
  expect(retention.querySelector('button')).toBeNull();
  expect(other.querySelector('[aria-label="Pending retention"]')).toBeNull();
  await click('Inspect run', terminal);
  expect(container.querySelectorAll('[aria-label="Pending retention"]')).toHaveLength(1);
  expect(reads).toEqual(['/api/bestie/runs', '/api/bestie/runs/terminal']);
});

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

it('opens a recorded schedule blocker without invoking run control', async () => {
  const requested: string[] = [];
  configureWebTransport((async (input, init) => {
    expect(init?.method).not.toBe('POST');
    const url = String(input);
    requested.push(url);
    const view = { revision: '7', status: 'available', message: '', actions: [] };
    return Response.json({ ...view, rows: /\/automations(?:\/daily-task)?$/.test(url) ? [{
      id: 'daily-task', revision: 'schedule-7', title: 'Daily task', actions: [], fields: {
        triggerDetails: { type: 'daily', time: '10:00', timezone: 'UTC', weekdays: ['MON', 'WED'] },
        scheduleForecast: { status: 'calculated', nextInstant: '2026-12-02T10:00:00Z' },
        enabled: true, scheduleObservation: { status: 'last-recorded', pendingOccurrence: 'occ-1',
          pendingInstant: '2026-12-01T10:00:00Z', coalesced: true,
          blockedBy: [{ runId: 'blocking-run', generation: 4, status: 'reconciliation-required' }],
        },
      },
    }] : [{ id: 'blocking-run', revision: '4', title: 'Blocking run', actions: [], fields: {
      status: 'reconciliation-required', claimsHeld: true, independentRuns: true, settlement: 'held',
    } }] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="automations" />)); await flush();
  const checkSummary = () => {
    const summary = container.querySelector('[aria-label="Automation schedule summary"]')!;
    expect(summary.textContent).toContain('MON, WED');
    expect(summary.textContent).toContain('Next scheduled occurrence');
    expect(summary.querySelector('time')?.getAttribute('datetime')).toBe('2026-12-02T10:00:00.000Z');
  };
  checkSummary();
  await click('Inspect automation'); await flush();
  checkSummary();
  const schedule = container.querySelector('[aria-label="Recorded schedule state"]')!;
  expect(schedule.textContent).toContain('occ-1');
  expect(schedule.textContent).toContain('generation 4');
  expect(schedule.querySelector('time')?.getAttribute('datetime')).toBe('2026-12-01T10:00:00.000Z');
  await click('Open blocking run blocking-run'); await flush();
  expect(requested.some(url => url.endsWith('/runs/blocking-run'))).toBe(true);
  const warning = container.querySelector('[aria-label="Recovery required"]')!;
  expect(warning.textContent).toContain('Editing the task does not change this run');
  expect(warning.textContent).toContain('Independent runs still require verified local closure');
  expect(container.textContent).toContain('Claims held; reconciliation required');
});

it('separates the pinned run policy from release with unconfirmed effects', async () => {
  configureWebTransport((async (input, init) => {
    expect(init?.method).not.toBe('POST');
    expect(String(input)).toMatch(/\/runs$/);
    return Response.json({ revision: '7', status: 'observed', message: '', actions: [], rows: [{
      id: 'run-1', revision: '4', title: 'Task', actions: [], fields: {
        taskId: 'edited-task', status: 'failed', claimsHeld: false, independentRuns: true, settlement: 'released-effects-unconfirmed',
      },
    }] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />)); await flush();
  expect(container.textContent).toContain('Run policy (pinned at admission)');
  expect(container.textContent).toContain('Independent runs enabled');
  expect(container.textContent).toContain('Claims released; external effects remain unconfirmed');
  expect(container.querySelector('[aria-label="Recovery required"]')).toBeNull();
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
      journalStorage: { status: 'measured', usedBytes: 100, limitBytes: 200, reservedBytes: 30, reclaimableBytes: 4, sampledAt: '2026-11-29T00:00:00Z' },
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
  expect(container.textContent).toContain('Journal storage: 100 bytes used of 200 bytes; 30 bytes reserved');
  expect(container.textContent).toContain('at least 4 bytes reclaimable');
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
      { id: 'run-1', revision: '4', title: 'Task', actions: [], fields: { status: 'FAILED', reason: 'worker-failed', admittedAt: '2026-12-03T00:00:00.094805218Z', expiresAt: '2026-12-03T00:30:00Z', cancelRequested: false, failureCause, failureExcerpt: String(url).endsWith('/run-1') ? failureExcerpt : null,
        workerEvidence: String(url).endsWith('/run-1') ? ['NONZERO_EXIT: Worker process exited with code 1.', 'TURN_INTERNAL: Lock acquisition: OS_DEADLOCK'] : undefined } },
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
  expect(container.textContent).not.toContain('OS_DEADLOCK');
  await click('Inspect run', container.querySelector('article')!);
  expect(container.querySelector('[aria-label="Worker failure evidence"]')?.textContent).toContain('OS_DEADLOCK');
  expect(container.textContent).toContain('exited with code 1');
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
const acknowledgmentLabel = 'Acknowledge unknown effects';
const confirmAcknowledgment = 'Acknowledge risk and request release';
const acknowledgmentAction = { ...recoveryAction, id: 'ACKNOWLEDGE_UNKNOWN_EFFECTS' };
const acknowledgmentBlocker = 'custom-effects-acknowledgment-required';
const heldWithAcknowledgment = { ...heldRun, actions: [recoveryAction, acknowledgmentAction] };
const eligibleReview = { status: 'held', message: '', data: { runId: heldRun.id, generation: 4, blockers: [acknowledgmentBlocker] } };
const recoveryPanel = () => container.querySelector('[aria-label="Recovery required"]')!;
const authorizeRecovery = async () => { await act(async () => {
  container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click();
}); };
const reviewHeldRun = async () => {
  await click(reviewRecovery, recoveryPanel());
  await authorizeRecovery();
  await click(confirmRecovery);
};

const checkAction = { ...recoveryAction, id: 'CHECK_RECOVERY', destructive: false };
const checkLabel = 'Check recovery';

const cleanupLabel = 'Clean up held runs';
const confirmCleanup = 'Confirm verified cleanup';
const cleanupPreviewPanel = () => container.querySelector('[aria-label="Held-run cleanup preview"]')!;
const cleanupResultsPanel = () => container.querySelector('[aria-label="Held-run cleanup results"]')!;
const cleanupButton = () => [...container.querySelectorAll('button')].find(button => button.textContent === cleanupLabel);

it('previews only eligible exact held runs matching the bounded list search, without sending a command', async () => {
  const row = (id: string, status = 'RECONCILIATION_REQUIRED') => ({ ...heldRun, id, fields: { ...heldRun.fields, status } });
  const rows = [row('match-held'), row('outside-search'), row('match-live', 'RUNNING'), row('match-queued', 'QUEUED'),
    { ...row('match-ack-only'), actions: [acknowledgmentAction] },
    { ...row('match-no-claims'), fields: { ...heldRun.fields, claimsHeld: false } },
    { ...row('match-bad-generation'), revision: '4.5' },
    { ...row('match-paid'), actions: [{ ...recoveryAction, paid: true }] }];
  const transport = vi.fn(async () => runsObservation(rows));
  configureWebTransport(transport as typeof fetch);
  const render = (query: string) => root.render(<ManagementPage page="runs" routing={{
    filters: { query, unreadOnly: false, attentionOnly: false, preview: false }, updateFilters: () => undefined,
  }} />);
  await act(async () => render('match-'));
  await click(cleanupLabel);
  const panel = cleanupPreviewPanel();
  expect([...panel.querySelectorAll('li')].map(li => li.textContent)).toEqual(['match-held / generation 4']);
  expect(panel.textContent).toContain('loaded, bounded Runs list matching the current search');
  expect(panel.textContent).toContain('not a service-wide scan');
  expect(panel.textContent).toContain('3 other visible held records are not eligible');
  expect(panel.textContent).toContain('admission fence is unchanged');
  await act(async () => render('outside-search'));
  expect(panel.textContent).toContain('The observation or search changed');
  await click(confirmCleanup, panel);
  await click('Cancel cleanup', panel);
  expect(cleanupPreviewPanel()).toBeNull();
  expect(transport).toHaveBeenCalledTimes(1);
});

it('does not offer list cleanup on exact-run detail or a last-recorded (stale) list', async () => {
  configureWebTransport((async (url) => String(url).endsWith('/held-run') ? runsObservation() : Response.json({
    status: 'last-recorded', revision: '42', message: '', actions: [recoveryAction], rows: [heldRun],
  })) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} />));
  expect(cleanupButton()).toBeUndefined();
  await act(async () => root.render(<ManagementPage page="runs" />));
  expect(cleanupButton()).toBeUndefined();
});

it('submits one exact verified release per previewed run sequentially after one confirmation, even when double-clicked', async () => {
  const second = { ...heldRun, id: 'held-second', revision: '7' };
  const calls: string[] = [];
  const commands: Record<string, unknown>[] = [];
  let releaseFirst!: (response: Response) => void;
  const first = new Promise<Response>(resolve => { releaseFirst = resolve; });
  const recorded = (id: string, generation: number) => Response.json({ status: 'recorded', message: '', data: { runId: id, generation, blockers: [] } });
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string));
      return commands.length === 1 ? first : recorded(second.id, 7);
    }
    return commands.length ? runsObservation([], '44') : runsObservation([heldRun, second]);
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await click(cleanupLabel);
  const confirm = [...cleanupPreviewPanel().querySelectorAll('button')].find(button => button.textContent === confirmCleanup)!;
  await act(async () => { confirm.click(); confirm.click(); });
  expect(commands).toHaveLength(1);
  expect(cleanupResultsPanel().textContent).toContain('Checking: 1');
  await act(async () => releaseFirst(recorded(heldRun.id, 4)));
  expect(commands).toEqual([heldRun, second].map(row => ({ target: row.id, targetRevision: row.revision, expectedRevision: '42',
    consent: true, input: {}, requestId: expect.any(String) })));
  expect(commands[0].requestId).not.toBe(commands[1].requestId);
  expect(calls).toEqual(['GET /api/bestie/runs', 'POST /api/bestie/runs/actions/RECONCILE',
    'POST /api/bestie/runs/actions/RECONCILE', 'GET /api/bestie/runs']);
  const result = cleanupResultsPanel().textContent;
  expect(result).toContain('Released: 2');
  expect(result).toContain('held-second / generation 7: Released');
  expect(result).toContain('successor execution was not confirmed');
  await click('Refresh');
  expect(cleanupResultsPanel().textContent).toBe(result);
  expect(cleanupButton()).toBeUndefined();
});

it('retains mixed released, held, no-change and refused outcomes with actionable guidance', async () => {
  const rows = ['released-run', 'stale-run', 'held-effects', 'changed-run'].map(id => ({ ...heldWithAcknowledgment, id }));
  const sent: string[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method !== 'POST') { return runsObservation(rows); }
    expect(url).toBe('/api/bestie/runs/actions/RECONCILE');
    const { target } = JSON.parse(init.body as string);
    sent.push(target);
    if (target === 'stale-run') { return new Response(null, { status: 409 }); }
    const held = target === 'held-effects';
    return Response.json({ status: held ? 'held' : target === 'changed-run' ? 'active' : 'recorded', message: '',
      data: { runId: target, generation: '4', blockers: held ? [acknowledgmentBlocker] : [] } });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await click(cleanupLabel);
  expect(sent).toEqual([]);
  await click(confirmCleanup);
  expect(sent).toEqual(rows.map(row => row.id));
  const text = cleanupResultsPanel().textContent;
  expect(text).toContain('Released: 1; Still held: 1; No change: 1; Refused: 1; Unknown: 0; Not attempted: 0');
  expect(text).toContain('stale-run / generation 4: Refused');
  expect(text).toContain('Inspect the refreshed Runs view');
  expect(text).toContain(acknowledgmentBlocker);
  expect(text).toContain('Inspect the external system');
  expect(container.textContent).not.toContain(acknowledgmentLabel);
});

it.each(['network', 'unknown receipt', 'wrong generation', 'invalid JSON', 'owner denied'])('stops without replay on %s and refreshes', async mode => {
  const remaining = { ...heldRun, id: 'not-attempted' };
  const writes: string[] = [];
  let reads = 0;
  configureWebTransport((async (url, init) => {
    if (init?.method !== 'POST') { reads++; return runsObservation([heldRun, remaining]); }
    writes.push(`${url} ${JSON.parse(init.body as string).target}`);
    if (mode === 'network') { throw new Error('connection lost'); }
    if (mode === 'owner denied') { return new Response(null, { status: 403 }); }
    if (mode === 'invalid JSON') { return new Response('bad response'); }
    return Response.json({ status: mode === 'unknown receipt' ? 'unknown' : 'recorded', message: '',
      data: { runId: heldRun.id, generation: mode === 'wrong generation' ? '5' : '4' } });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await click(cleanupLabel);
  await click(confirmCleanup);
  expect(writes).toEqual(['/api/bestie/runs/actions/RECONCILE held-run']);
  expect(reads).toBe(2);
  const result = cleanupResultsPanel().textContent;
  expect(result).toContain('not-attempted / generation 4: Not attempted');
  if (mode === 'owner denied') {
    expect(result).toContain('Refused: 1; Unknown: 0');
    expect(result).toContain('Reconnect as the owner');
  } else {
    expect(result).toContain('Refused: 0; Unknown: 1');
    expect(result).toContain('No request was retried');
    expect(cleanupButton()?.disabled).toBe(true);
  }
  await click('Refresh');
  expect(cleanupResultsPanel().textContent).toBe(result);
  expect(writes).toHaveLength(1);
});

it.each(['ready', 'held'] as const)('checks the exact generation without authorizing release (%s)', async status => {
  const generation = '9223372036854775807';
  const row = { ...heldWithAcknowledgment, revision: generation, actions: [checkAction, ...heldWithAcknowledgment.actions] };
  const blockers = status === 'held' ? ['git-effects-unsettled', 'report-staging-cleanup-unverified', acknowledgmentBlocker] : [];
  const guidance = ['Use verified Git reconciliation.', 'Consult the report cleanup diagnostics.', 'Inspect the external system.'];
  const commands: unknown[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method !== 'POST') { return runsObservation([row]); }
    expect(url).toBe('/api/bestie/runs/actions/CHECK_RECOVERY');
    commands.push(JSON.parse(init.body as string));
    return Response.json({ status, message: '', data: { runId: row.id, generation, blockers, guidance: guidance.slice(0, blockers.length) } });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={row.id} />));
  expect(commands).toHaveLength(0);
  expect(recoveryPanel().textContent).toContain(`Check recovery on generation ${generation}`);
  await click(checkLabel, recoveryPanel());
  const result = container.querySelector('[aria-label="Run recovery result"]')!;
  expect(result.textContent).toContain('This check did not release claims or verify external effects');
  expect(result.textContent).toContain(status === 'ready' ? 'No blockers reported at check time' : 'Claims retained');
  expect([...result.querySelectorAll('li')].map(li => li.textContent)).toEqual(blockers.map((code, index) => `${code}: ${guidance[index]}`));
  expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  expect(container.querySelector('.bestie-management-editor')).toBeNull();
  expect(commands).toEqual([{ target: row.id, targetRevision: generation, expectedRevision: '42', consent: false, input: {}, requestId: expect.any(String) }]);
});

it.each([false, true])('requires separate acknowledgment consent after an eligible check (generation changed: %s)', async changed => {
  const row = { ...heldWithAcknowledgment, actions: [checkAction, ...heldWithAcknowledgment.actions] };
  const posts: string[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      posts.push(String(url));
      return Response.json({ ...eligibleReview, data: { ...eligibleReview.data, generation: row.revision } });
    }
    return runsObservation([{ ...row, revision: changed && posts.length ? '5' : row.revision }]);
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await click(checkLabel, recoveryPanel());
  if (changed) {
    expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  } else {
    await click(acknowledgmentLabel, recoveryPanel());
    expect(recoveryPanel().textContent).toContain('Acknowledgment is not safety evidence');
    const submit = [...recoveryPanel().querySelectorAll('button')].find(button => button.textContent === confirmAcknowledgment);
    expect(submit?.disabled).toBe(true);
  }
  expect(posts).toEqual(['/api/bestie/runs/actions/CHECK_RECOVERY']);
});

it('does not present a mismatched recovery check as evidence about the held attempt', async () => {
  const row = { ...heldWithAcknowledgment, actions: [checkAction, ...heldWithAcknowledgment.actions] };
  const transport = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => init?.method === 'POST'
    ? Response.json({ ...eligibleReview, data: { ...eligibleReview.data, generation: '5' } }) : runsObservation([row]));
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await click(checkLabel, recoveryPanel());
  expect(container.textContent).toContain('Recovery check could not be verified. No release was requested.');
  expect(container.querySelector('[aria-label="Run recovery result"]')).toBeNull();
  expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  expect(transport.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1);
});

it('follows a queued successor to the claim holder, then requires separate consent after ordinary review', async () => {
  const successor = { ...heldRun, id: 'successor', revision: '0', title: 'Queued successor', actions: [], fields: {
    ...heldRun.fields, status: 'queued', claimsHeld: false, blockedBy: [{ runId: heldRun.id, generation: 4, status: 'reconciliation-required' }],
  } };
  const requests: { url: string; body: Record<string, unknown> }[] = [];
  configureWebTransport((async (url, init) => {
    const path = String(url);
    if (init?.method === 'POST') {
      requests.push({ url: path, body: JSON.parse(init.body as string) });
      return Response.json(path.endsWith('/RECONCILE') ? eligibleReview : { status: 'recorded', message: '', data: { runId: heldRun.id, generation: 4, blockers: [] } });
    }
    if (path.endsWith('/held-run')) {
      return requests.length < 2 ? runsObservation([heldWithAcknowledgment], requests.length ? '43' : '42')
        : runsObservation([{ ...heldRun, actions: [], fields: { ...heldRun.fields, status: 'FAILED', claimsHeld: false } }], '44');
    }
    return Response.json({ status: 'observed', revision: '42', message: '', actions: [acknowledgmentAction], rows: [successor] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget="successor" />));
  expect(container.textContent).not.toContain(acknowledgmentLabel);
  expect(recoveryPanel()).toBeNull();
  await click('Open blocking run held-run');
  expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  await reviewHeldRun();
  await click(acknowledgmentLabel, recoveryPanel());
  expect(container.textContent).toContain('Prior effects may already have happened');
  expect(container.textContent).toContain('may start immediately and cause duplicate effects');
  const submit = [...recoveryPanel().querySelectorAll('button')].find(button => button.textContent === confirmAcknowledgment)!;
  expect(submit.disabled).toBe(true);
  expect(requests).toEqual([{ url: '/api/bestie/runs/actions/RECONCILE', body: expect.objectContaining({
    target: heldRun.id, expectedRevision: '42', targetRevision: '4', consent: true, input: {},
  }) }]);
  await authorizeRecovery();
  await click(confirmAcknowledgment);
  expect(requests[1]).toEqual({ url: '/api/bestie/runs/actions/ACKNOWLEDGE_UNKNOWN_EFFECTS', body: expect.objectContaining({
    target: heldRun.id, expectedRevision: '43', targetRevision: '4', consent: true, input: {},
  }) });
  expect(requests).toHaveLength(2);
  expect(requests[1].body.requestId).not.toBe(requests[0].body.requestId);
  expect(container.textContent).toContain('claims released without replay');
  expect(recoveryPanel()).toBeNull();
});

it.each(['list', 'detail'])('offers direct recovery from the held run %s, then requires exact-attempt consent', async (entry) => {
  const calls: string[] = [];
  const commands: unknown[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(String(url));
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string));
      return Response.json({ status: 'recorded', message: '', data: {
        runId: heldRun.id, generation: 4, settlement: 'released-verified-orphan', blockers: [],
      } });
    }
    return runsObservation(commands.length ? [{ ...heldRun, actions: [], fields: { ...heldRun.fields, status: 'FAILED', claimsHeld: false } }] : [heldRun]);
  }) as typeof fetch);
  const scope = entry === 'detail' ? '/api/bestie/runs/held-run' : '/api/bestie/runs';
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={entry === 'detail' ? heldRun.id : ''} />));
  expect(recoveryPanel().querySelector('h3')?.textContent).toBe('Recovery required');
  expect(recoveryPanel().textContent).toContain('Other runs that need the same claims are blocked');
  expect(recoveryPanel().textContent).toContain('Do not retry this run or submit a replacement');
  expect(recoveryPanel().querySelector('.bestie-actions')?.textContent)
    .toBe(`${reviewRecovery}Inspect run diagnostics${entry === 'detail' ? 'Unblock run' : ''}`);
  expect(recoveryPanel().querySelector('button.bestie-primary')?.textContent).toBe(reviewRecovery);
  await click(reviewRecovery, recoveryPanel());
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
  const result = container.querySelector('article [aria-label="Run recovery result"]');
  expect(result?.textContent).toContain('Controller reports the run closed as failed and claims released without replay');
  expect(result?.textContent).toContain('Claims released after verified orphan recovery');
  expect(result?.textContent).toContain('does not establish what happened externally');
  expect(container.querySelector('article')?.textContent).toContain('FAILED');
  expect(recoveryPanel()).toBeNull();
  expect([...container.querySelectorAll('button')].map(button => button.textContent)).not.toContain(reviewRecovery);
});

it('keeps the refusal beside the recovery action across observation refreshes', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    if (init?.method === 'POST') {
      return Response.json({ status: 'held', message: 'Claims remain held.', data: {
        runId: heldRun.id, generation: 4, settlement: 'held',
        blockers: ['worker-termination-proof-unavailable', 'active-owner-or-drain-required'],
        guidance: [
          'No trusted exact termination and scope-cleanup proof is available.',
          "Use Check recovery in the active owner's Management for an orphan. Offline CLI apply still requires a completed drain.",
        ],
      } });
    }
    return runsObservation([heldRun], calls.length === 1 ? '42' : '43');
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} />));
  await reviewHeldRun();
  const assertRefusal = () => {
    const result = recoveryPanel().querySelector('[aria-label="Run recovery result"]');
    expect(result?.querySelector('[role="status"]')?.textContent).toBe('Run held-run, generation 4: No change: claims were not released and remained held.');
    expect(result?.textContent).toContain("could not verify that this run's worker stopped and its resources were cleaned up");
    expect(result?.textContent).toContain('Only the controller that owns the service can check its live resources');
    expect(recoveryPanel().textContent).toContain(reviewRecovery);
    expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
    expect(container.textContent).toContain('Revision: 43');
  };
  assertRefusal();
  await click('Refresh');
  assertRefusal();
  expect(calls).toEqual(['GET /api/bestie/runs/held-run', 'POST /api/bestie/runs/actions/RECONCILE',
    'GET /api/bestie/runs/held-run', 'GET /api/bestie/runs/held-run']);
});

it('reports an unchanged release request without inferring claims are still held', async () => {
  let submitted = false;
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') {
      submitted = true;
      return Response.json({ status: 'unchanged', message: 'No change.', data: { runId: heldRun.id, generation: 4, blockers: [] } });
    }
    return runsObservation(submitted ? [{ ...heldRun, actions: [], fields: { ...heldRun.fields, status: 'SUCCEEDED', claimsHeld: false } }] : [heldRun]);
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await reviewHeldRun();
  const result = container.querySelector('article [aria-label="Run recovery result"]');
  expect(result?.textContent).toContain('No change from this request');
  expect(result?.textContent).not.toContain('claims released');
  expect(recoveryPanel()).toBeNull();
  expect(container.querySelector('article')?.textContent).toContain('SUCCEEDED');
});

it('opens diagnostics for the held run from the recovery panel without dispatching', async () => {
  const navigate = vi.fn();
  const transport = vi.fn(async () => runsObservation());
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" onNavigate={navigate} />));
  await click('Inspect run diagnostics', recoveryPanel());
  expect(navigate).toHaveBeenCalledExactlyOnceWith('diagnostics', heldRun.id);
  expect(transport).toHaveBeenCalledTimes(1);
});

it('abandons only the previewed exact generation after both fresh owner confirmations', async () => {
  const generation = '9223372036854775807';
  const bound = { runId: heldRun.id, generation };
  const writes: { path: string; body: unknown }[] = [];
  const navigate = vi.fn();
  configureWebTransport((async (url, init) => {
    const path = String(url);
    if (init?.method !== 'POST') {
      return runsObservation([writes.some(write => write.path.endsWith('/apply'))
        ? { ...heldRun, revision: generation, actions: [], fields: { ...heldRun.fields, status: 'FAILED', claimsHeld: false } }
        : { ...heldRun, revision: generation }]);
    }
    expect(new Headers(init.headers).get('x-bestie-owner-unblock')).toBe('1');
    writes.push({ path, body: JSON.parse(init.body as string) });
    return Response.json(path.endsWith('/check')
      ? { ...bound, status: 'eligible', reason: 'Legacy hold', token: `preview-${writes.length}` }
      : { ...bound, status: 'abandoned', reason: 'Recorded' });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} onNavigate={navigate} />));
  const scope = '/api/bestie/runs/held-run/unblock';
  const panel = () => container.querySelector('[aria-label="Unblock run preview"]')!;
  const confirm = 'Confirm irreversible abandonment';
  const checkbox = (index: number) => panel().querySelectorAll('input')[index];
  expect(writes).toEqual([]);
  await click('Unblock run');
  expect(panel().textContent).toContain(`held-run, generation ${generation}`);
  expect(panel().textContent).toContain('all descendants have stopped');
  expect(panel().textContent).toContain('original physical host and Bestie home');
  expect(panel().textContent).toContain('UNKNOWN');
  expect(panel().textContent).toContain('duplicate effects');
  await act(async () => checkbox(0).click());
  await click(confirm, panel());
  expect(writes).toEqual([{ path: `${scope}/check`, body: { generation } }]);
  await click('Cancel unblock');
  expect(panel()).toBeNull();
  await click('Unblock run');
  expect(checkbox(0).checked).toBe(false);
  await act(async () => checkbox(1).click());
  await click('Refresh');
  expect(panel()).toBeNull();
  await click('Unblock run');
  expect(checkbox(1).checked).toBe(false);
  await act(async () => { checkbox(0).click(); checkbox(1).click(); });
  await click(confirm, panel());
  expect(writes).toEqual([
    ...Array.from({ length: 3 }, () => ({ path: `${scope}/check`, body: { generation } })),
    { path: `${scope}/apply`, body: { generation, token: 'preview-3', acceptance: 'verified-cleanup-accept-unknown-effects-no-replay' } },
  ]);
  expect(container.textContent).toContain('administratively abandoned and claims released');
  expect(container.textContent).toContain('Service admissions are separate and were not changed');
  expect(container.textContent).toContain('If admissions are fenced, use Restore admissions as a separate step. Do not retry the abandoned run.');
  expect(recoveryPanel()).toBeNull();
  await click('Open Service');
  expect(navigate).toHaveBeenCalledExactlyOnceWith('service');
  expect(writes).toHaveLength(4);
});

it.each(['blocked', 'mismatched'])('does not offer owner confirmation for a %s preview', async (outcome) => {
  const transport = vi.fn(async (_url, init?: RequestInit) => init?.method !== 'POST' ? runsObservation() : Response.json({
    runId: heldRun.id, generation: outcome === 'blocked' ? '4' : '5', status: outcome === 'blocked' ? 'blocked' : 'eligible',
    reason: 'Not a legacy hold', token: 'not-for-this-generation',
  }));
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} />));
  await click('Unblock run');
  expect(container.querySelector('[aria-label="Unblock run preview"]')).toBeNull();
  expect(container.querySelector('[role="alert"]')?.textContent).toContain(outcome === 'blocked' ? 'Not a legacy hold' : 'No abandonment was requested');
  expect(transport).toHaveBeenCalledTimes(2);
});

it.each(['network failure', 'unknown reply', 'blocked reply'])('does not replay an unconfirmed owner apply (%s)', async (outcome) => {
  const transport = vi.fn(async (url, init?: RequestInit) => {
    if (init?.method !== 'POST') { return runsObservation(); }
    if (String(url).endsWith('/apply')) {
      if (outcome === 'network failure') { throw new Error('Connection lost'); }
      if (outcome === 'unknown reply') {
        return Response.json({ error: 'operation-status-unknown-reload-do-not-replay' }, { status: 503 });
      }
      return Response.json({ runId: heldRun.id, generation: '4', status: 'blocked', reason: 'Controller reply unavailable' });
    }
    return Response.json({ runId: heldRun.id, generation: '4', status: 'eligible', reason: 'Legacy hold', token: 'preview' });
  });
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={heldRun.id} />));
  await click('Unblock run');
  const panel = container.querySelector('[aria-label="Unblock run preview"]')!;
  await act(async () => panel.querySelectorAll('input').forEach(input => input.click()));
  await click('Confirm irreversible abandonment', panel);
  expect(container.querySelector('[role="alert"]')?.textContent)
    .toContain(outcome === 'blocked reply' ? 'Abandonment not confirmed' : 'Unblock outcome unknown');
  expect(container.querySelector('[aria-label="Unblock run preview"]')).toBeNull();
  expect([...container.querySelectorAll('button')].map(button => button.textContent)).not.toContain('Open Service');
  await click('Unblock run');
  expect(transport).toHaveBeenCalledTimes(3);
});

it.each([
  ['only acknowledgment is advertised on the row', { ...heldRun, actions: [acknowledgmentAction] }, ''],
  ['wrong detail target', heldWithAcknowledgment, 'different-run'],
  ['invalid run ID', { ...heldWithAcknowledgment, id: 'invalid/run' }, ''],
  ['invalid generation', { ...heldWithAcknowledgment, revision: 'config-7' }, ''],
  ['claims not held', { ...heldWithAcknowledgment, fields: { ...heldRun.fields, claimsHeld: false } }, ''],
  ['active run', { ...heldWithAcknowledgment, fields: { ...heldRun.fields, status: 'running' } }, ''],
] as const)('does not offer recovery for %s', async (_label, row, target) => {
  const transport = vi.fn(async () => Response.json({
    status: 'observed', revision: '42', message: '', actions: [recoveryAction, acknowledgmentAction], rows: [row],
  }));
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" initialTarget={target} />));
  const labels = [...container.querySelectorAll('button')].map(button => button.textContent);
  expect(labels).not.toContain(reviewRecovery);
  expect(labels).not.toContain(acknowledgmentLabel);
  expect(transport).toHaveBeenCalledTimes(1);
});

it.each([
  ['a hard Git blocker as well', { ...eligibleReview.data, blockers: [acknowledgmentBlocker, 'git-effects-unsettled'] }, 'held'],
  ['an unknown blocker as well', { ...eligibleReview.data, blockers: [acknowledgmentBlocker, 'future-blocker'] }, 'held'],
  ['malformed blocker entries', { ...eligibleReview.data, blockers: [acknowledgmentBlocker, null] }, 'held'],
  ['malformed blocker data', { ...eligibleReview.data, blockers: acknowledgmentBlocker }, 'held'],
  ['no blockers', { ...eligibleReview.data, blockers: [] }, 'held'],
  ['a different response target', { ...eligibleReview.data, runId: 'other-run' }, 'held'],
  ['a different response generation', { ...eligibleReview.data, generation: 5 }, 'held'],
  ['no response identity', { blockers: [acknowledgmentBlocker] }, 'held'],
  ['a non-held result', eligibleReview.data, 'unchanged'],
] as const)('does not offer acknowledgment when the review returns %s', async (_label, data, status) => {
  const transport = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => init?.method === 'POST'
    ? Response.json({ ...eligibleReview, status, data }) : runsObservation([heldWithAcknowledgment]));
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await reviewHeldRun();
  expect(container.textContent).not.toContain(acknowledgmentLabel);
  expect(transport.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1);
});

it.each([
  ['no acknowledgment advertisement', heldRun],
  ['no reconcile advertisement', { ...heldRun, actions: [acknowledgmentAction] }],
  ['a different generation', { ...heldWithAcknowledgment, revision: '5' }],
  ['a different run', { ...heldWithAcknowledgment, id: 'another-held-run' }],
  ['claims released', { ...heldWithAcknowledgment, fields: { ...heldRun.fields, claimsHeld: false, status: 'failed' } }],
] satisfies [string, typeof heldRun][])('does not carry an eligible review into a refreshed projection with %s', async (_label, row) => {
  let reviewed = false;
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { reviewed = true; return Response.json(eligibleReview); }
    return runsObservation(reviewed ? [row] : [heldWithAcknowledgment]);
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await reviewHeldRun();
  expect(container.textContent).not.toContain(acknowledgmentLabel);
});

it('requires a new ordinary review after an explicit refresh', async () => {
  configureWebTransport((async (_url, init) => init?.method === 'POST'
    ? Response.json(eligibleReview) : runsObservation([heldWithAcknowledgment])) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await reviewHeldRun();
  expect(recoveryPanel().textContent).toContain(acknowledgmentLabel);
  await click('Refresh');
  expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  expect(recoveryPanel().querySelector('[aria-label="Run recovery result"]')).not.toBeNull();
});

it('does not use an acknowledgment receipt as a substitute for ordinary review', async () => {
  configureWebTransport((async (_url, init) => init?.method === 'POST'
    ? Response.json(eligibleReview) : runsObservation([heldWithAcknowledgment])) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  await reviewHeldRun();
  await click(acknowledgmentLabel, recoveryPanel());
  await authorizeRecovery();
  await click(confirmAcknowledgment);
  expect(recoveryPanel().textContent).not.toContain(acknowledgmentLabel);
  expect(recoveryPanel().textContent).toContain(reviewRecovery);
});

it('explains every recovery blocker and does not offer unadvertised or inapplicable recovery', async () => {
  const guidance = {
    'service-fenced': 'verify ownership and drain status',
    'active-owner-or-drain-required': 'finish shutting down active work (a drain) before inspecting recovery offline',
    'attempt-unavailable': 'investigate the controller record',
    'nonzero-worker-exit-unverified': 'check the worker exit record',
    'resources-not-drained': 'check custom tool, HTTPS, and Git activity',
    'mediated-effects-unsettled': 'investigate the recorded effects',
    [acknowledgmentBlocker]: 'Inspect the external system',
    'custom-effect-history-unverified': 'acknowledgment cannot override these records',
    'git-effects-unsettled': 'Acknowledgment cannot override Git obligations',
    'no-unknown-effects-to-acknowledge': 'no eligible unknown effects were found',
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
  expect(result.textContent).toContain('Run held-run, generation 4: No change: claims were not released');
  expect(result.textContent).toContain('Do not retry this run or submit a replacement');
  const items = [...result.querySelectorAll('li')].map(item => item.textContent);
  for (const [code, detail] of Object.entries(guidance)) {
    expect(items.find(text => text?.startsWith(`${code}:`))).toContain(detail);
  }
});

it.each([409, 503, 200])('does not replay a rejected or uncertain recovery (%s)', async (status) => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    return init?.method === 'POST'
      ? status === 200
        ? Response.json({ status: 'unknown', message: 'Recovery result unknown. Check this run and generation again.', data: {} })
        : new Response(null, { status })
      : runsObservation([heldRun], calls.length === 1 ? '42' : '43');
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
