import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';
import type { Command, View } from './management';

let container: HTMLDivElement;
let root: Root;
const view = (): View => ({ page: 'report-users', revision: 'accounts', status: 'available', message: '', actions: [],
  rows: [{ id: 'reader', title: 'reader', revision: 'account', fields: {}, actions: [] }] });
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(item => item.textContent === label);
  expect(button, label).toBeDefined(); button!.click();
}); };
const field = (label: string) => container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.useRealTimers(); vi.restoreAllMocks(); });

it('lists usernames only and removes with consent and no secret or receipt echo', async () => {
  const posts: Command[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'SECRET-ECHO', data: { password: 'SECRET-ECHO' } }); }
    return Response.json(String(url).endsWith('/secrets') ? { ...view(), rows: [] } : view());
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="report-users" />));
  expect(posts).toHaveLength(0); expect(container.querySelector('textarea')).toBeNull();
  await click('Remove reader');
  expect(field('Report password')).toBeNull(); expect(posts).toHaveLength(0);
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Remove account');
  expect(posts).toHaveLength(1); expect(posts[0]).toMatchObject({ target: 'reader', consent: true, input: {} });
  expect(container.textContent).not.toContain('SECRET-ECHO');
});

it('uses a write-only password, clears on cancel/submission, and never retains failed commands', async () => {
  const posts: Command[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); throw new Error('PRIVATE-PASSWORD'); }
    return Response.json(String(url).endsWith('/secrets') ? { ...view(), rows: [] } : view());
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="report-users" />));
  await click('Create report user'); const cancelled = field('Report password'); cancelled.value = 'CANCELLED';
  await click('Cancel'); expect(cancelled.value).toBe('');
  await click('Create report user');
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field('Username'), 'new-reader');
    field('Username').dispatchEvent(new Event('input', { bubbles: true }));
  });
  const password = field('Report password'); expect(password.type).toBe('password'); password.value = 'PRIVATE-PASSWORD';
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Create account');
  expect(posts).toHaveLength(1); expect(posts[0]).toMatchObject({ target: 'new-reader', input: { password: 'PRIVATE-PASSWORD' } });
  expect(password.value).toBe(''); expect(container.textContent).not.toContain('PRIVATE-PASSWORD');
  expect(container.textContent).not.toContain('Recover exact');
  await click('Refresh usernames'); expect(posts).toHaveLength(1);
});

it('keeps polling an asynchronous unlock challenge and clears the vault password on answer', async () => {
  vi.useFakeTimers();
  let pending = false;
  let unlocked = false;
  const posts: Command[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      const request = JSON.parse(String(init.body)) as Command; posts.push(request);
      if (request.input.challengeId) { pending = false; unlocked = true; }
      else { pending = true; }
      return Response.json({ status: 'unlock-pending', message: 'NEVER-ECHO', data: {} });
    }
    if (String(url).endsWith('/secrets')) {
      return Response.json({ ...view(), rows: pending ? [{ id: 'challenge', revision: 'locked', title: '', fields: { challengeId: 'challenge' }, actions: [] }] : [] });
    }
    return Response.json({ ...view(), status: unlocked ? 'available' : 'locked', rows: [] });
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="report-users" />));
  expect(posts).toHaveLength(0);
  await click('Unlock vault');
  await act(async () => { await vi.advanceTimersByTimeAsync(300); });
  const password = field('Vault password'); expect(password.type).toBe('password'); password.value = 'VAULT-PRIVATE';
  await click('Answer password challenge');
  await act(async () => { await vi.advanceTimersByTimeAsync(300); });
  expect(posts[1].input).toEqual({ challengeId: 'challenge', password: 'VAULT-PRIVATE' });
  expect(password.value).toBe(''); expect(container.textContent).not.toMatch(/VAULT-PRIVATE|NEVER-ECHO/);
  expect(container.textContent).toContain('Vault status: available');
});
