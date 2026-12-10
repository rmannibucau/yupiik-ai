import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { BestieApp } from './BestieApp';
import { pages } from './management';

let container: HTMLDivElement;
let root: Root;
let calls: string[];
let configurationCapability: string | undefined;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  calls = [];
  configurationCapability = undefined;
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = input instanceof Request ? new URL(input.url).pathname : input instanceof URL ? input.pathname : String(input);
    calls.push(path);
    if (path === '/api/pair') {
      return Response.json({ accessCapability: 'a'.repeat(43), configurationCapability });
    }
    if (path === '/api/bestie/configuration') {
      expect(new Headers(init?.headers).get('authorization')).toBe(`Bearer ${configurationCapability}`);
      return new Response(null, { status: 403 });
    }
    expect(input).toBeInstanceOf(Request);
    const request = input as Request;
    expect(request.headers.get('authorization')).toBe(`Bearer ${'a'.repeat(43)}`);
    if (path === '/api/bestie/logout') {
      expect(request.method).toBe('POST'); return Response.json({});
    }
    expect(request.method).toBe('GET');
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
});

const pairExplicitly = async (path: string) => {
  await act(async () => root.render(<MemoryRouter initialEntries={[path]}><BestieApp /></MemoryRouter>));
  expect(calls).toEqual([]);
  expect(container.querySelector('nav')).toBeNull();
  expect(container.querySelector('.bestie-brand img')?.getAttribute('alt')).toBe('');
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
  expect(container.textContent).toContain('Foreground conversation');
  expect(calls).toEqual(['/api/pair', '/api/bestie/activity', '/api/bestie/foreground/projects']);
  expect(container.querySelector('[aria-label="Prompt"]')).not.toBeNull();
});

it('groups every destination once and keeps contextual navigation, active state and logout in the shell', async () => {
  await pairExplicitly('/manage/runs');
  expect(container.querySelector('header .bestie-brand img')).not.toBeNull();
  const nav = container.querySelector('nav')!;
  expect(container.querySelectorAll('nav')).toHaveLength(1);
  expect([...nav.querySelectorAll('h2')].map(heading => heading.textContent)).toEqual(['Workspace', 'Operations', 'Configuration']);
  expect([...nav.querySelectorAll('a')].map(link => link.getAttribute('href')).sort()).toEqual(['/chat', ...pages.map(page => `/manage/${page}`)].sort());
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
  expect(calls.at(-1)).toBe('/api/bestie/logout');
  expect(container.querySelector('nav')).toBeNull();
  expect(container.querySelector('h1')?.textContent).toBe('Pair this Bestie origin');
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
});

it('uses the owner capability for configuration and keeps management paired when it expires', async () => {
  configurationCapability = 'b'.repeat(43);
  await pairExplicitly('/manage/configuration');
  expect(calls).toEqual(['/api/pair', '/api/bestie/configuration']);
  expect(container.textContent).toContain('Owner configuration access is unavailable');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/activity"]')!.click());
  expect(calls.at(-1)).toBe('/api/bestie/activity');
  expect(container.textContent).toContain('Observed');
  await act(async () => container.querySelector<HTMLAnchorElement>('a[href="/manage/configuration"]')!.click());
  expect(calls.filter(path => path === '/api/bestie/configuration')).toHaveLength(1);
});
