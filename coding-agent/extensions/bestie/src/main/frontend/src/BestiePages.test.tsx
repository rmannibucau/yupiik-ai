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
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(value => value.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };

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
  expect(document.activeElement).toBe(container.querySelector('[role=dialog]'));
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
  await act(async () => { container.querySelector<HTMLInputElement>('[role=dialog] input[type=checkbox]')!.click(); });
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
  await act(async () => { container.querySelector<HTMLInputElement>('[role=dialog] input[type=checkbox]')!.click(); });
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
  expect(container.querySelector('[role=dialog]')).toBeNull();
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
  expect(container.querySelector('[aria-label="Run state WAITING"]')?.textContent).toContain('2026-11-29T01:00:00Z');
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

it('shows recorded run state and drills into a run and its sanitized diagnostics without POSTing', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    expect(init?.method).not.toBe('POST'); calls.push(String(url));
    const diagnostics = String(url).includes('/diagnostics');
    return Response.json({ status: 'available', revision: '42', message: 'Recorded data only', actions: [], rows: diagnostics ? [
      { id: 'event', revision: '3', title: 'policy-denied', actions: [], fields: { phase: 'preparing', outcome: 'blocked', createdAt: 0, detail: '<script>untrusted</script>' } },
    ] : [
      { id: 'run-1', revision: '4', title: 'Task', actions: [], fields: { status: 'WAITING', claimsHeld: true, cancelRequested: false, nextEligible: '2026-12-03T00:00:00Z' } },
    ] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="runs" />));
  expect(container.querySelector('article dl')?.textContent).toContain('Recorded stateWAITING');
  expect(container.querySelector('article dl')?.textContent).toContain('Cancellation requestedfalse');
  await click('Inspect run');
  await click('Inspect run diagnostics');
  expect(calls).toEqual(['/api/bestie/runs', '/api/bestie/runs/run-1', '/api/bestie/diagnostics/run-1']);
  expect(document.activeElement).toBe(container.querySelector('h1'));
  expect(container.querySelector('article')?.textContent).toContain('Recorded at (UTC)1970-01-01T00:00:00.000Z');
  expect(container.querySelector('article')?.textContent).toContain('<script>untrusted</script>');
  expect(container.querySelector('script')).toBeNull();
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
