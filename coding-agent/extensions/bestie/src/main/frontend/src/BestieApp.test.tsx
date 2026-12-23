import { act, StrictMode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport, webFetch } from '@shared/api/transport';
import { BestieApp } from './BestieApp';
import { bestieSession } from './session';
import { pages } from './management';

let container: HTMLDivElement;
let root: Root;
let calls: string[];
let configurationCapability: string | undefined;
const refreshPath = '/api/bestie-session/refresh';
const refreshKey = 'bestie.refresh';
const signed = (claims: object, signature = 'signature') =>
  `eyJhbGciOiJSUzI1NiJ9.${btoa(JSON.stringify(claims)).replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_')}.${signature}`;
const refresh = (jti: string, signature?: string) => signed({ purpose: 'refresh', jti }, signature);
const initialRefresh = refresh('initial-id');
const nextRefresh = refresh('next-id');
const opaqueRefresh = 'R'.repeat(43);
const nextOpaqueRefresh = 'S'.repeat(43);
const access = (roles = ['manage', 'rpc', 'stream'], sub = 'local-pairing', generation = 'first') =>
  `eyJhbGciOiJIUzI1NiJ9.${btoa(JSON.stringify({ sub, roles, sid: 'stable-session', exp: Math.floor(Date.now() / 1000) + 3600 })).replace(/=/g, '')}.${generation}`;
let accessCapability: string;
const deferResponse = () => {
  let resolve!: (response: Response) => void;
  const promise = new Promise<Response>(complete => { resolve = complete; });
  return { promise, resolve };
};
const readDraft = () => Response.json({ revision: 'r1', base: {}, overlay: {}, basePath: 'base.json', overlayPath: 'overlay.json', baseWritable: true });
const click = async (label: string) => {
  await act(async () => [...container.querySelectorAll('button')].find(button => button.textContent === label)!.click());
};
const catalogs = [
  ['agents', 'Agents'], ['projects', 'Projects'], ['execution-policies', 'Execution policies'],
] as const;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  calls = [];
  configurationCapability = undefined;
  accessCapability = access();
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = input instanceof Request ? new URL(input.url).pathname : input instanceof URL ? input.pathname : String(input);
    calls.push(path);
    if (path === '/api/pair') {
      return Response.json({ accessCapability, configurationCapability, refreshToken: initialRefresh });
    }
    expect(input).toBeInstanceOf(Request);
    const request = input as Request;
    if (path === '/api/bestie/configuration') {
      expect(request.headers.get('authorization')).toBe(`Bearer ${configurationCapability}`);
      return new Response(null, { status: 403 });
    }
    expect(request.headers.get('authorization')).toBe(`Bearer ${accessCapability}`);
    expect(request.method).toBe('GET');
    if (path === '/api/bestie/management-chat') { return Response.json({ available: true, model: 'bestie-model' }); }
    if (path === '/api/bestie/foreground/projects') {
      expect(request.cache).toBe('no-store');
      return Response.json({ mode: 'legacy' });
    }
    const page = path.split('/')[3];
    expect(pages).toContain(page);
    return Response.json({ page, revision: '1', status: 'ready', message: 'Observed', actions: [], rows: page === 'runs'
      ? [{ id: 'run-1', revision: '1', title: 'Run', fields: {}, actions: [] }] : [] });
  }));
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => {
  await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks();
  delete document.documentElement.dataset.bestieReportAuth;
  localStorage.clear(); sessionStorage.clear(); vi.useRealTimers();
});

const pairExplicitly = async (path: string) => {
  await act(async () => root.render(<MemoryRouter initialEntries={[path]}><BestieApp /></MemoryRouter>));
  expect(calls).toEqual([]);
  expect(container.querySelector('nav')).toBeNull();
  expect(container.querySelector('.bestie-brand img')?.getAttribute('alt')).toBe('');
  expect(container.textContent).toContain('bestie management --allow-configuration true');
  await submitPairing();
};

const submitPairing = async () => {
  await act(async () => {
    const input = container.querySelector<HTMLInputElement>('[aria-label="Pairing credential"]')!;
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, 'explicit-local-credential');
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await act(async () => { container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); });
};

it('pairs into Bestie-only navigation without ordinary RPC, session creation or automatic chat', async () => {
  await pairExplicitly('/');
  expect(calls).toEqual(['/api/pair', '/api/bestie/activity']);
  expect(container.textContent).toContain('Observed');
  const chat = [...container.querySelectorAll('a')].find(link => link.textContent === 'Conversation')!;
  await act(async () => { chat.click(); });
  expect(container.textContent).toContain('Management chat');
  expect(calls).toEqual(['/api/pair', '/api/bestie/activity', '/api/bestie/management-chat']);
  expect(container.querySelector('[aria-label="Message Bestie management"]')).not.toBeNull();
  expect(container.querySelector('[aria-label="Prompt"]')).toBeNull();
  await act(async () => [...container.querySelectorAll('button')].find(button => button.textContent === 'Project')!.click());
  expect(calls.at(-1)).toBe('/api/bestie/foreground/projects');
  expect(container.querySelector('[aria-label="Prompt"]')).not.toBeNull();
});

it('uses the vault bearer for chat without exposing Project or management pages to a report account', async () => {
  document.documentElement.dataset.bestieReportAuth = 'session';
  const token = access(['reports.read'], 'report-reader');
  localStorage.setItem(refreshKey, initialRefresh);
  const requests: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    if (input === refreshPath) {
      expect(init?.method).toBe('POST');
      expect(new Headers(init?.headers).get('authorization')).toBe(`Bearer ${initialRefresh}`);
      requests.push('refresh');
      return Response.json({ token, management: false, refreshToken: nextRefresh });
    }
    const request = input as Request;
    expect(new URL(request.url).pathname).toBe('/api/bestie/management-chat');
    expect(request.headers.get('authorization')).toBe(`Bearer ${token}`);
    requests.push(request.method);
    if (request.method === 'POST') {
      expect(await request.json()).toEqual({ message: 'Find my report' });
      return Response.json({ conversationId: 'conversation', text: 'Here it is.' });
    }
    return Response.json({ available: true });
  }));
  try {
    await act(async () => root.render(<MemoryRouter initialEntries={['/chat']}><BestieApp /></MemoryRouter>));
    expect(requests).toEqual(['refresh', 'GET']);
    expect(container.querySelector('.bestie-identity')?.textContent).toContain('report-reader (reports.read)');
    expect(container.querySelector('.bestie-sidebar, [aria-label="Chat mode"]')).toBeNull();
    const draft = container.querySelector<HTMLTextAreaElement>('[aria-label="Message Bestie management"]')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(draft, 'Find my report');
      draft.dispatchEvent(new Event('input', { bubbles: true }));
    });
    await act(async () => draft.form!.requestSubmit());
    expect(requests).toEqual(['refresh', 'GET', 'POST']);
    expect(container.textContent).toContain('Here it is.');
  } finally {
    delete document.documentElement.dataset.bestieReportAuth;
    localStorage.removeItem(refreshKey);
  }
});

it('groups every destination once and keeps contextual navigation, active state and logout in the shell', async () => {
  await pairExplicitly('/manage/runs');
  expect(container.querySelector('header .bestie-brand img')).not.toBeNull();
  const nav = container.querySelector('nav')!;
  expect(container.querySelectorAll('nav')).toHaveLength(1);
  expect([...nav.querySelectorAll('h2')].map(heading => heading.textContent)).toEqual(['Workspace', 'Operations', 'Configuration']);
  expect([...nav.querySelectorAll('a')].map(link => link.getAttribute('href')).sort()).toEqual([
    '/chat', ...pages.map(page => `/manage/${page}`), ...catalogs.map(([path]) => `/manage/${path}`),
  ].sort());
  const active = () => nav.querySelector('[aria-current="page"]')?.textContent;
  expect(active()).toBe('Runs');
  const menu = container.querySelector<HTMLButtonElement>('[aria-controls="bestie-navigation"]')!;
  await act(async () => menu.click());
  expect(menu.getAttribute('aria-expanded')).toBe('true');
  const click = async (text: string) => {
    await act(async () => [...container.querySelectorAll('button')].find(button => button.textContent === text)!.click());
  };
  await click('Inspect run diagnostics');
  expect(active()).toBe('Diagnostics');
  expect(menu.getAttribute('aria-expanded')).toBe('false');
  expect(calls).toEqual(['/api/pair', '/api/bestie/runs', '/api/bestie/diagnostics/run-1']);
  await click('Log out');
  expect(calls).toEqual(['/api/pair', '/api/bestie/runs', '/api/bestie/diagnostics/run-1']);
  expect(localStorage.getItem(refreshKey)).toBeNull();
  expect(container.querySelector('nav')).toBeNull();
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
});

it('retains a pending restore and its unknown outcome when navigating away from Service', async () => {
  const pending = deferResponse();
  const requests: string[] = [];
  const scope = '/api/bestie/service/admissions';
  const fence = { generation: 'current-generation', revision: '4' };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    if (input === '/api/pair') { return Response.json({ accessCapability, refreshToken: initialRefresh }); }
    const request = input as Request;
    const path = new URL(request.url).pathname;
    requests.push(path);
    if (path === '/api/bestie/tasks') { return Response.json({ status: 'available', rows: [], actions: [] }); }
    expect(request.headers.get('authorization')).toBe(`Bearer ${accessCapability}`);
    expect(request.headers.get('x-bestie-owner-restore')).toBe('1');
    if (path === `${scope}/check`) { return Response.json({ ...fence, status: 'eligible', reason: 'clean-fence' }); }
    expect(path).toBe(`${scope}/apply`);
    return pending.promise;
  }));
  await pairExplicitly('/manage/service');
  await click('Check service status');
  await click('Restore admissions');
  await click('Confirm restore admissions');
  const navigate = (label: string) => act(async () => {
    [...container.querySelectorAll<HTMLAnchorElement>('nav a')].find(link => link.textContent === label)!.click();
  });
  await navigate('Tasks');
  await navigate('Service');
  expect(container.textContent).toContain('Waiting for the running service to confirm restoration');
  await act(async () => pending.resolve(Response.json({ error: 'operation-status-unknown-reload-do-not-replay' }, { status: 503 })));
  expect(container.textContent).toContain('Restore admissions outcome unknown');
  await click('Check service status');
  expect(container.textContent).toContain('not offered for the same fence');
  expect(requests).toEqual([`${scope}/check`, `${scope}/apply`, '/api/bestie/tasks', `${scope}/check`]);
  expect(localStorage.length).toBe(1);
  expect(sessionStorage.length).toBe(0);
});

function mockHeldCleanup() {
  const pending = deferResponse();
  const writes: string[] = [];
  const runs = ['held-first', 'held-second'].map(id => ({ id, title: id, revision: '4',
    fields: { status: 'reconciliation-required', claimsHeld: true },
    actions: [{ id: 'RECONCILE', label: 'Review recovery', paid: false, destructive: true }],
  }));
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    if (input === '/api/pair') { return Response.json({ accessCapability, refreshToken: initialRefresh }); }
    const request = input as Request;
    const path = new URL(request.url).pathname;
    if (request.method === 'POST') {
      expect(path).toBe('/api/bestie/runs/actions/RECONCILE');
      writes.push((await request.json()).target);
      return (await pending.promise).clone();
    }
    return Response.json({ status: 'available', revision: '42', message: '', actions: [],
      rows: path === '/api/bestie/runs' ? runs : runs.filter(row => path.endsWith(`/${row.id}`)) });
  }));
  return { writes, resolve: pending.resolve };
}

const cleanupResults = () => container.querySelector('[aria-label="Held-run cleanup results"]');
const cleanupButton = () => [...container.querySelectorAll('button')].find(button => button.textContent === 'Clean up held runs');

it('retains the confirmed cleanup summary through run detail and back without replay or browser storage', async () => {
  const cleanup = mockHeldCleanup();
  await pairExplicitly('/manage/runs');
  await click('Clean up held runs');
  await click('Confirm verified cleanup');
  await act(async () => cleanup.resolve(Response.json({ status: 'held', message: 'private receipt text',
    data: { runId: 'held-first', generation: '4', blockers: ['private-token'], guidance: ['private guidance'] } })));
  // The second response does not match the second run, so it remains unknown.
  const summary = cleanupResults()?.textContent;
  expect(summary).toContain('held-first / generation 4: Still held');
  expect(summary).toContain('held-second / generation 4: Unknown');
  expect(summary).not.toContain('private');
  await click('Inspect run');
  expect(cleanupResults()).toBeNull();
  await click('Back to complete bounded list');
  expect(cleanupResults()?.textContent).toBe(summary);
  expect(cleanupButton()?.disabled).toBe(true);
  expect(cleanup.writes).toEqual(['held-first', 'held-second']);
  expect(localStorage.length).toBe(1);
  expect(localStorage.getItem(refreshKey)).toBe(initialRefresh);
  expect(sessionStorage.length).toBe(0);
});

it.each(['return before settlement', 'sign in again before settlement'])('does not resume a cleanup after leaving the Runs route (%s)', async mode => {
  const cleanup = mockHeldCleanup();
  await pairExplicitly('/manage/runs');
  await click('Clean up held runs');
  await click('Confirm verified cleanup');
  expect(cleanupResults()?.textContent).toContain('Checking: 1');
  if (mode === 'return before settlement') {
    const navigate = async (label: string) => act(async () => {
      [...container.querySelectorAll<HTMLAnchorElement>('nav a')].find(link => link.textContent === label)!.click();
    });
    await navigate('Tasks');
    await navigate('Runs');
    expect(cleanupResults()?.textContent).toContain('Checking: 1');
    expect(cleanupButton()?.disabled).toBe(true);
  } else {
    await click('Log out');
    await submitPairing();
    expect(cleanupResults()).toBeNull();
    expect(cleanupButton()?.disabled).toBe(false);
  }
  await act(async () => cleanup.resolve(Response.json({ status: 'recorded', message: '', data: { runId: 'held-first', generation: 4 } })));
  if (mode === 'return before settlement') {
    expect(cleanupResults()?.textContent).toContain('held-first / generation 4: Released');
    expect(cleanupResults()?.textContent).toContain('held-second / generation 4: Not attempted');
    expect(cleanupButton()?.disabled).toBe(false);
  } else {
    expect(cleanupResults()).toBeNull();
    expect(cleanupButton()?.disabled).toBe(false);
  }
  expect(cleanup.writes).toEqual(['held-first']);
});

it('keeps standalone report pairing separate and memory-only across remounts', async () => {
  document.documentElement.dataset.bestieReportAuth = 'paired';
  localStorage.setItem(refreshKey, initialRefresh);
  const viewer = access(['reports.read'], 'standalone-viewer');
  const requests = vi.fn(async (input: RequestInfo | URL) => {
    if (input === '/api/pair') { return Response.json({ accessCapability: viewer, expiresInSeconds: 3600 }); }
    const request = input as Request;
    expect(new URL(request.url).pathname).toMatch(/^\/api\/reports\//);
    expect(request.headers.get('authorization')).toBe(`Bearer ${viewer}`);
    return new Response(null, { status: 404 });
  });
  vi.stubGlobal('fetch', requests);
  const render = (key: string) => <MemoryRouter><BestieApp key={key} /></MemoryRouter>;
  await act(async () => root.render(render('first')));
  expect(requests).not.toHaveBeenCalled();
  const field = container.querySelector<HTMLInputElement>('[aria-label="Pairing credential"]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, 'standalone-pairing');
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await act(async () => field.form!.requestSubmit());
  expect(requests.mock.calls[0][0]).toBe('/api/pair');
  expect(container.textContent).not.toContain('Pair this Bestie origin');
  expect(requests.mock.calls.some(([input]) => input === refreshPath)).toBe(false);
  const count = requests.mock.calls.length;
  await act(async () => root.render(render('remount')));
  expect(requests).toHaveBeenCalledTimes(count);
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
  expect(localStorage.getItem(refreshKey)).toBe(initialRefresh);
  expect(localStorage.length).toBe(1);
  expect(sessionStorage.length).toBe(0);
});

it('highlights a nested management deep link only after pairing', async () => {
  await pairExplicitly('/manage/secrets/nested');
  expect(container.querySelector('[aria-current="page"]')?.textContent).toBe('Secrets');
  expect(calls).toEqual(['/api/pair', '/api/bestie/secrets']);
});
it('does not request the configuration draft with a management-only capability', async () => {
  await pairExplicitly('/manage/configuration');
  expect(calls).toEqual(['/api/pair']);
  expect(container.querySelector('[aria-current="page"]')?.textContent).toBe('Configuration');
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  expect(container.textContent).toContain('separate, single-use Configuration pairing credential');
  expect(container.querySelector('[aria-label="Create a definition"]')).toBeNull();
});

it.each(catalogs)('opens /manage/%s directly without reading configuration for management-only access', async (path, title) => {
  await pairExplicitly(`/manage/${path}`);
  const active = container.querySelector('nav [aria-current="page"]');
  expect(active?.textContent).toBe(title);
  expect(active?.closest('section')?.querySelector('h2')?.textContent).toBe('Configuration');
  expect(container.querySelector('h1')?.textContent).toBe(title);
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  expect(container.querySelector('main form')).toBeNull();
  expect(calls).toEqual(['/api/pair']);
});

it('uses the owner capability on a catalog and does not retry if access is lost', async () => {
  configurationCapability = access(['configure']);
  await pairExplicitly('/manage/agents');
  expect(calls).toEqual(['/api/pair', '/api/bestie/configuration']);
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/projects"]')!.click());
  expect(container.querySelector('h1')?.textContent).toBe('Projects');
  expect(calls).toEqual(['/api/pair', '/api/bestie/configuration']);
});

it('uses the owner capability for configuration and keeps management paired when it expires', async () => {
  configurationCapability = access(['configure']);
  await pairExplicitly('/manage/configuration');
  expect(calls).toEqual(['/api/pair', '/api/bestie/configuration']);
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/activity"]')!.click());
  expect(calls.at(-1)).toBe('/api/bestie/activity');
  expect(container.textContent).toContain('Observed');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/configuration"]')!.click());
  expect(calls.filter(path => path === '/api/bestie/configuration')).toHaveLength(1);
});

it('restores a management deep link via one rotation before rendering the shell, including in StrictMode', async () => {
  localStorage.setItem(refreshKey, initialRefresh);
  const renewal = deferResponse();
  const requests = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    if (input === refreshPath) {
      expect(init?.method).toBe('POST');
      expect(new Headers(init?.headers).get('authorization')).toBe(`Bearer ${initialRefresh}`);
      return renewal.promise;
    }
    const request = input as Request;
    expect(new URL(request.url).pathname).toBe('/api/bestie/runs');
    expect(request.headers.get('authorization')).toBe(`Bearer ${accessCapability}`);
    return Response.json({ page: 'runs', revision: '1', status: 'ready', message: 'Restored runs', actions: [], rows: [] });
  });
  vi.stubGlobal('fetch', requests);
  await act(async () => root.render(<StrictMode><MemoryRouter initialEntries={['/manage/runs']}><BestieApp /></MemoryRouter></StrictMode>));
  expect(container.textContent).toContain('Checking Bestie session');
  expect(container.querySelector('nav, form')).toBeNull();
  expect(requests).toHaveBeenCalledTimes(1);
  await act(async () => renewal.resolve(Response.json({ accessCapability, refreshToken: nextRefresh })));
  expect(container.querySelector('[aria-current="page"]')?.textContent).toBe('Runs');
  expect(container.textContent).toContain('Restored runs');
  expect(container.querySelector('.bestie-identity')?.textContent).toContain('local-pairing (manage, rpc, stream)');
  expect(localStorage.length).toBe(1);
  expect(localStorage.getItem(refreshKey)).toBe(nextRefresh);
  expect(sessionStorage.length).toBe(0);
});

it('serializes two tab restores and revokes the most recent opaque credential', async () => {
  let queue = Promise.resolve();
  vi.stubGlobal('navigator', { locks: { request: (_name: string, work: () => Promise<void>) => {
    queue = queue.then(work);
    return queue;
  } } });
  const sent: string[] = [];
  const last = 'T'.repeat(43);
  localStorage.setItem(refreshKey, opaqueRefresh);
  vi.stubGlobal('fetch', async (_path: string, init: RequestInit) => {
    sent.push(`${init.method} ${new Headers(init.headers).get('authorization')}`);
    return Response.json({ accessCapability: access(), refreshToken: sent.length === 1 ? nextOpaqueRefresh : last });
  });
  const first = bestieSession(false, vi.fn());
  const second = bestieSession(false, vi.fn());
  try {
    await Promise.all([first.restore(), second.restore()]);
    await first.logout();
    expect(sent).toEqual([`POST Bearer ${opaqueRefresh}`, `POST Bearer ${nextOpaqueRefresh}`, `DELETE Bearer ${last}`]);
    expect(localStorage.getItem(refreshKey)).toBeNull();
  } finally { first.dispose(); second.dispose(); }
});

it('clears in-memory access when another tab logs out during renewal', async () => {
  const renewal = deferResponse();
  vi.stubGlobal('fetch', () => renewal.promise);
  const changed = vi.fn();
  const tab = bestieSession(false, changed);
  try {
    tab.authorize({ accessCapability: access(), refreshToken: initialRefresh });
    const pending = tab.restore();
    await Promise.resolve();
    await Promise.resolve();
    localStorage.removeItem(refreshKey);
    window.dispatchEvent(new StorageEvent('storage', { key: refreshKey, oldValue: initialRefresh, storageArea: localStorage }));
    renewal.resolve(Response.json({ accessCapability: access(), refreshToken: nextRefresh }));
    await pending;
    expect(changed).toHaveBeenLastCalledWith(undefined);
    expect(localStorage.getItem(refreshKey)).toBeNull();
  } finally { tab.dispose(); }
});

it('bootstraps with Basic, renews after one hour, and revokes the latest opaque refresh on logout', async () => {
  vi.useFakeTimers(); vi.setSystemTime(new Date('2026-12-21T00:00:00Z'));
  document.documentElement.dataset.bestieReportAuth = 'session';
  const token = access(['reports.read', 'manage', 'configure'], 'owner');
  const renewal = deferResponse();
  const authCalls: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    if (typeof input === 'string') {
      const bearer = new Headers(init?.headers).get('authorization');
      authCalls.push(`${init?.method} ${input} ${bearer}`);
      if (input === '/api/bestie-session') { return Response.json({ token, management: true, refreshToken: opaqueRefresh }); }
      if (init?.method === 'POST') { return renewal.promise; }
      return new Response(null, { status: 204 });
    }
    const request = input as Request;
    expect(new URL(request.url).pathname).toBe('/api/bestie/configuration');
    expect(request.headers.get('authorization')).toBe(`Bearer ${token}`);
    return readDraft();
  }));
  await act(async () => root.render(<MemoryRouter initialEntries={['/manage/configuration']}><BestieApp /></MemoryRouter>));
  const form = container.querySelector('form')!;
  form.querySelector<HTMLInputElement>('[name="username"]')!.value = 'owner';
  form.querySelector<HTMLInputElement>('[name="password"]')!.value = 'test-password';
  await act(async () => form.requestSubmit());
  expect(container.querySelector('[aria-label="Configuration draft"]')).not.toBeNull();
  expect(container.querySelector('.bestie-identity')?.textContent).toContain('Management, Configuration');
  await act(async () => { await vi.advanceTimersByTimeAsync(3_599_000); });
  expect(authCalls).toEqual([`POST /api/bestie-session Basic ${btoa('owner:test-password')}`]);
  await act(async () => { await vi.advanceTimersByTimeAsync(1_000); });
  expect(authCalls.at(-1)).toBe(`POST ${refreshPath} Bearer ${opaqueRefresh}`);
  await click('Log out');
  expect(authCalls).toHaveLength(2);
  await act(async () => renewal.resolve(Response.json({ token: access(['reports.read', 'manage', 'configure'], 'owner', 'second'),
    management: true, refreshToken: nextOpaqueRefresh })));
  expect(authCalls.slice(1)).toEqual([`POST ${refreshPath} Bearer ${opaqueRefresh}`, `DELETE ${refreshPath} Bearer ${nextOpaqueRefresh}`]);
  expect(container.querySelector('h1')?.textContent).toBe('Sign in to Bestie');
  expect(localStorage.getItem(refreshKey)).toBeNull();
});
it('logs out locally during signed refresh and ignores the late reply, including on remount', async () => {
  vi.useFakeTimers();
  const renewal = deferResponse();
  const requests = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
    if (_input === refreshPath) { return renewal.promise; }
    if (_input === '/api/pair') { return Response.json({ accessCapability, refreshToken: initialRefresh }); }
    expect(init).toBeUndefined();
    return Response.json({ page: 'runs', revision: '1', status: 'ready', actions: [], rows: [] });
  });
  accessCapability = access();
  vi.stubGlobal('fetch', requests);
  await pairExplicitly('/manage/runs');
  await act(async () => { await vi.advanceTimersByTimeAsync(3_600_000); });
  expect(requests).toHaveBeenLastCalledWith(refreshPath, expect.objectContaining({ method: 'POST' }));
  await click('Log out');
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
  expect(localStorage.getItem(refreshKey)).toBeNull();
  await act(async () => renewal.resolve(Response.json({ accessCapability: access(), refreshToken: nextRefresh })));
  await act(async () => root.render(<MemoryRouter key="reload" initialEntries={['/manage/runs']}><BestieApp /></MemoryRouter>));
  expect(requests).toHaveBeenCalledTimes(3);
  expect(localStorage.getItem(refreshKey)).toBeNull();
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
});


it('coalesces management and configuration 401s, retries only reads, and preserves the configuration draft', async () => {
  const owner = access(['configure']);
  const nextOwner = access(['configure'], 'local-pairing', 'second');
  const nextAccess = access(undefined, undefined, 'second');
  const renewal = deferResponse();
  const sent: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    if (input === '/api/pair') { return Response.json({ accessCapability, configurationCapability: owner, refreshToken: initialRefresh }); }
    if (input === refreshPath) {
      expect(init?.method).toBe('POST');
      expect(new Headers(init?.headers).get('authorization')).toBe(`Bearer ${initialRefresh}`);
      sent.push('renew');
      return renewal.promise;
    }
    const request = input as Request;
    const path = new URL(request.url).pathname;
    const authorization = request.headers.get('authorization');
    const config = path.startsWith('/api/bestie/configuration');
    const rotated = authorization === `Bearer ${config ? nextOwner : nextAccess}`;
    expect(authorization).toBe(`Bearer ${config ? (rotated ? nextOwner : owner) : (rotated ? nextAccess : accessCapability)}`);
    sent.push(`${request.method} ${path} ${rotated ? 'new' : 'old'}`);
    if (path.endsWith('/save') || path.endsWith('/RUN') || !config && !rotated) { return new Response(null, { status: 401 }); }
    return config ? readDraft() : Response.json({ status: 'ok' });
  }));
  await pairExplicitly('/manage/configuration');
  await click('Preview changes');
  await act(async () => {
    const rejected = webFetch('/api/bestie/tasks/actions/RUN', { method: 'POST', body: '{}' });
    [...container.querySelectorAll('button')].find(button => button.textContent === 'Confirm and save configuration')!.click();
    expect((await rejected).status).toBe(401);
  });
  await act(async () => renewal.resolve(Response.json({ accessCapability: nextAccess, configurationCapability: nextOwner, refreshToken: nextRefresh })));
  expect(sent).toHaveLength(5);
  expect(sent).toEqual(expect.arrayContaining([
    'GET /api/bestie/configuration old', 'POST /api/bestie/configuration/preview old', 'POST /api/bestie/configuration/save old',
    'POST /api/bestie/tasks/actions/RUN old', 'renew',
  ]));
  expect(container.textContent).toContain('The save result is unknown');
  expect(container.querySelector('[aria-label="Configuration draft"]')).not.toBeNull();
  expect(localStorage.getItem(refreshKey)).toBe(nextRefresh);
  await click('Reload and discard draft');
  expect(sent.at(-1)).toBe('GET /api/bestie/configuration new');
});

it('retries a rejected read once with renewed access and removes configuration if the grant is no longer present', async () => {
  localStorage.setItem(refreshKey, initialRefresh);
  const nextAccess = access(undefined, undefined, 'second');
  const requests: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    if (input === refreshPath) {
      const previous = new Headers(init?.headers).get('authorization');
      requests.push(previous!);
      return Response.json(previous === `Bearer ${initialRefresh}`
        ? { accessCapability, configurationCapability: access(['configure']), refreshToken: nextRefresh }
        : { accessCapability: nextAccess, refreshToken: refresh('final-id') });
    }
    const request = input as Request;
    expect(request.method).toBe('GET');
    const renewed = request.headers.get('authorization') === `Bearer ${nextAccess}`;
    requests.push(renewed ? 'new read' : 'old read');
    return renewed ? Response.json({ page: 'activity', revision: '1', status: 'ready', message: 'Renewed view', actions: [], rows: [] })
      : new Response(null, { status: 401 });
  }));
  await act(async () => root.render(<MemoryRouter initialEntries={['/manage/activity']}><BestieApp /></MemoryRouter>));
  expect(requests).toEqual([`Bearer ${initialRefresh}`, 'old read', `Bearer ${nextRefresh}`, 'new read']);
  expect(container.textContent).toContain('Renewed view');
  expect(container.querySelector('.bestie-identity')?.textContent).not.toContain('Configuration');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/configuration"]')!.click());
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  expect(requests).toHaveLength(4);
});

it('clears a rejected refresh and never mounts management before a new pairing', async () => {
  localStorage.setItem(refreshKey, initialRefresh);
  const requests = vi.fn(async () => new Response(null, { status: 401 }));
  vi.stubGlobal('fetch', requests);
  await act(async () => root.render(<MemoryRouter initialEntries={['/manage/runs']}><BestieApp /></MemoryRouter>));
  expect(requests).toHaveBeenCalledExactlyOnceWith(refreshPath, expect.objectContaining({ method: 'POST' }));
  expect(localStorage.getItem(refreshKey)).toBeNull();
  expect(container.querySelector('nav')).toBeNull();
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
});

it.each([access(), signed({ purpose: 'refresh' }), signed({ purpose: 'refresh', jti: ' ' }), 'header.payload.signature'])(
  'clears a stored JWT without valid refresh claims before making any request (%s)', async credential => {
    localStorage.setItem(refreshKey, credential);
    const requests = vi.fn();
    vi.stubGlobal('fetch', requests);
    await act(async () => root.render(<MemoryRouter><BestieApp /></MemoryRouter>));
    expect(requests).not.toHaveBeenCalled();
    expect(localStorage.getItem(refreshKey)).toBeNull();
    expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
  },
);

it('rejects a renewed signed refresh that reuses the previous jti even if the token differs', async () => {
  localStorage.setItem(refreshKey, initialRefresh);
  const requests = vi.fn(async () => Response.json({ accessCapability, refreshToken: refresh('initial-id', 'different') }));
  vi.stubGlobal('fetch', requests);
  await act(async () => root.render(<MemoryRouter><BestieApp /></MemoryRouter>));
  expect(requests).toHaveBeenCalledExactlyOnceWith(refreshPath, expect.objectContaining({ method: 'POST' }));
  expect(localStorage.getItem(refreshKey)).toBeNull();
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
});
