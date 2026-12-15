import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';
import type { Action, Command, View } from './management';

let container: HTMLDivElement;
let root: Root;
let mounted = true;
const action = (id: string): Action => ({ id, paid: false, destructive: false, input: id === 'SAVE' });
const view = (locked = false): View => ({ page: 'secrets', revision: 'catalog-7', status: locked ? 'locked' : 'available', message: 'Metadata only',
  actions: locked ? [action('UNLOCK')] : [action('SAVE'), action('LOCK')], rows: locked ? [] : [{ id: 'TOKEN', revision: 'entry-3', title: 'TOKEN', fields: { preview: 'ab****yz' }, actions: [action('SAVE'), action('DELETE')] }] });
const click = async (text: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(item => item.textContent === text);
  expect(button, text).toBeDefined(); button!.click();
}); };
const field = (name: string) => container.querySelector<HTMLInputElement>(`[aria-label="${name}"]`)!;
const consent = async () => { await act(async () => { container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click(); }); };
const mount = async () => { await act(async () => { root.render(<ManagementPage page="secrets" />); }); };
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  mounted = true; container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { if (mounted) { await act(async () => root.unmount()); } container.remove(); configureWebTransport(); vi.useRealTimers(); vi.restoreAllMocks(); });

it('navigation and refresh read metadata without unlocking; uses no generic secret editor', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => { calls.push(`${init?.method ?? 'GET'} ${url}`); return Response.json(view(true)); }) as typeof fetch);
  await mount(); await click('Refresh metadata');
  expect(calls).toEqual(['GET /api/bestie/secrets', 'GET /api/bestie/secrets']);
  expect(container.querySelector('textarea')).toBeNull(); expect(container.textContent).not.toContain('Apply explicit action');
});

it('replaces only after exact revision consent; masks input and never echoes receipts or retains replay', async () => {
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); return Response.json({ status: 'saved', message: 'SECRET-RECEIPT', data: { password: 'SECRET-RECEIPT' } }); }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); await click('Replace TOKEN');
  expect(container.textContent).toContain('Catalog revision: catalog-7; entry revision: entry-3');
  const input = field('Secret value'); expect(input.type).toBe('password'); input.value = 'PRIVATE-VALUE';
  expect(container.querySelector('[role=dialog]')).toBeNull();
  expect(posts).toHaveLength(0); await consent(); await click('Save secret');
  expect(posts[0]).toMatchObject({ target: 'TOKEN', expectedRevision: 'catalog-7', targetRevision: 'entry-3', consent: true, input: { value: 'PRIVATE-VALUE' } });
  expect(input.value).toBe(''); expect(container.textContent).not.toMatch(/PRIVATE-VALUE|SECRET-RECEIPT|Recover exact/);
});

it('clears cancelled values, sends DELETE with empty input, and never echoes transport errors', async () => {
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); throw new Error('PRIVATE-VALUE'); }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); await click('Replace TOKEN'); const input = field('Secret value'); input.value = 'PRIVATE-VALUE'; await click('Cancel edit');
  expect(input.value).toBe(''); expect(posts).toHaveLength(0);
  await click('Remove TOKEN'); expect(field('Secret value')).toBeNull(); await consent(); await click('Remove secret');
  expect(posts).toHaveLength(1); expect(posts[0]).toMatchObject({ expectedRevision: 'catalog-7', targetRevision: 'entry-3', input: {} });
  expect(container.textContent).not.toContain('PRIVATE-VALUE'); expect(container.textContent).not.toContain('Recover exact');
  await click('Refresh metadata'); expect(posts).toHaveLength(1);
});

it('polls PERSIST challenge while SAVE POST is pending and clears password on answer', async () => {
  vi.useFakeTimers();
  const posts: { url: string; command: Command }[] = [];
  let pending = false;
  let answered = false;
  let finish!: (response: Response) => void;
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      const command = JSON.parse(String(init.body)) as Command; posts.push({ url: String(url), command });
      if (String(url).endsWith('/SAVE')) { pending = true; return new Promise<Response>(resolve => { finish = resolve; }); }
      if (command.input.challengeId) { answered = true; pending = false; finish(Response.json({ status: 'saved', message: 'do not echo', data: {} })); }
      return Response.json({ status: 'ok', message: '', data: {} });
    }
    const next = view();
    if (pending) { next.rows.push({ id: 'challenge-1', revision: next.revision, title: 'Password', fields: { challengeId: 'challenge-1', purpose: 'PERSIST' }, actions: [] }); }
    return Response.json(next);
  }) as typeof fetch);
  await mount(); await click('Replace TOKEN'); field('Secret value').value = 'PRIVATE-VALUE'; await consent(); await click('Save secret');
  await act(async () => { await vi.advanceTimersByTimeAsync(300); });
  expect(posts).toHaveLength(1); expect(container.textContent).toContain('PERSIST');
  const password = field('Vault password'); expect(password.type).toBe('password'); password.value = 'PRIVATE-PASSWORD';
  await click('Answer password challenge');
  expect(answered).toBe(true); expect(password.value).toBe('');
  expect(posts[1].command.input).toEqual({ challengeId: 'challenge-1', password: 'PRIVATE-PASSWORD' });
  expect(container.textContent).not.toMatch(/PRIVATE-VALUE|PRIVATE-PASSWORD|do not echo/);
  const count = posts.length; await act(async () => { await vi.advanceTimersByTimeAsync(1000); }); expect(posts).toHaveLength(count);
});

it('initiates unlock explicitly and cancels with only the challenge identity', async () => {
  vi.useFakeTimers(); let initiated = false; let cancelled = false; const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { const command = JSON.parse(String(init.body)); posts.push(command); if (command.input.cancel) { cancelled = true; } else { initiated = true; } return Response.json({ status: 'unlock-pending', data: {} }); }
    const next = view(true); if (initiated && !cancelled) { next.rows = [{ id: 'challenge-2', revision: 'locked', title: 'Password', fields: { challengeId: 'challenge-2', purpose: 'UNLOCK' }, actions: [] }]; } return Response.json(next);
  }) as typeof fetch);
  await mount(); expect(posts).toHaveLength(0); await click('Unlock vault');
  expect(posts[0].input).toEqual({}); const password = field('Vault password'); password.value = 'PRIVATE-PASSWORD'; await click('Cancel password challenge');
  expect(password.value).toBe(''); expect(posts[1].input).toEqual({ challengeId: 'challenge-2', cancel: true });
  const count = posts.length; await act(async () => { await vi.advanceTimersByTimeAsync(2000); }); expect(posts).toHaveLength(count);
});

it('erases detached inputs on unmount without persisting draft secrets', async () => {
  const local = vi.spyOn(Storage.prototype, 'setItem');
  configureWebTransport((async () => Response.json(view())) as typeof fetch);
  await mount(); await click('Replace TOKEN'); const input = field('Secret value'); input.value = 'PRIVATE-VALUE';
  await act(async () => { root.unmount(); }); mounted = false;
  expect(input.value).toBe(''); expect(local).not.toHaveBeenCalled();
});

it('locks with empty input on explicit lock and cancels an active unlock on unmount', async () => {
  const posts: { url: string; command: Command }[] = [];
  let locked = false;
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      posts.push({ url: String(url), command: JSON.parse(String(init.body)) });
      if (String(url).endsWith('/LOCK')) { locked = true; }
      return Response.json({ status: 'answered', data: {} });
    }
    return Response.json(view(locked));
  }) as typeof fetch);
  await mount(); await click('Lock vault');
  expect(posts[0].url).toBe('/api/bestie/secrets/actions/LOCK'); expect(posts[0].command.input).toEqual({});
  await click('Unlock vault');
  await act(async () => { root.unmount(); }); mounted = false;
  expect(posts.map(post => post.url.split('/').at(-1))).toEqual(['LOCK', 'UNLOCK', 'LOCK']);
  expect(posts.at(-1)!.command.input).toEqual({});
});

it.each([409, 403])('drops rejected secret input on %s without replay or password-policy override', async status => {
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); return new Response('PRIVATE-ERROR', { status }); }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); await click('Replace TOKEN'); field('Secret value').value = 'PRIVATE-VALUE'; await consent(); await click('Save secret');
  expect(container.querySelector('form')).toBeNull(); expect(container.textContent).not.toMatch(/PRIVATE|Recover exact/);
  await click('Refresh metadata'); expect(posts).toHaveLength(1); expect(posts[0].input).toEqual({ value: 'PRIVATE-VALUE' });
  expect(JSON.stringify(posts[0])).not.toMatch(/interactive|allowPassword/);
});

it('keeps the editor in place on metadata refresh, clears values explicitly, and invalidates changed revisions', async () => {
  let revision = 'entry-3';
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); }
    const snapshot = view(); snapshot.rows[0].revision = revision;
    return Response.json(snapshot);
  }) as typeof fetch);
  await mount();
  const section = container.querySelector('[aria-labelledby="secret-editor-heading"]');
  expect(section).not.toBeNull();
  await click('Replace TOKEN');
  const input = field('Secret value'); input.value = 'PRIVATE-DRAFT'; await consent();
  await click('Refresh metadata');
  expect(field('Secret value')).toBe(input);
  expect(input.value).toBe('PRIVATE-DRAFT');
  await click('Clear value');
  expect(input.value).toBe('');
  expect(container.querySelector<HTMLInputElement>('input[type=checkbox]')!.checked).toBe(false);
  input.value = 'OTHER-DRAFT'; await consent();
  revision = 'entry-4'; await click('Refresh metadata');
  expect(container.querySelector('[aria-labelledby="secret-editor-heading"]')).toBe(section);
  expect(input.value).toBe(''); expect(field('Secret value')).toBeNull();
  expect(container.textContent).toContain('Vault metadata changed');
  expect(posts).toHaveLength(0);
});

it.each(['NEW_TOKEN', 'TOKEN'])('adds only a new name with explicit catalog consent (%s)', async name => {
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); return Response.json({ status: 'saved' }); }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); await click('Add secret');
  await act(async () => {
    const input = field('Secret name');
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, name);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  const value = field('Secret value'); value.value = 'PRIVATE-DRAFT';
  await consent(); await click('Save secret');
  expect(value.value).toBe('');
  if (name === 'TOKEN') {
    expect(posts).toHaveLength(0);
    expect(container.textContent).toContain('Select Replace');
  } else {
    expect(posts).toHaveLength(1);
    expect(posts[0]).toMatchObject({ target: name, expectedRevision: 'catalog-7', targetRevision: 'catalog-7', consent: true, input: { value: 'PRIVATE-DRAFT' } });
  }
});
