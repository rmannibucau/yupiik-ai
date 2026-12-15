import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';
import type { View } from './management';

let container: HTMLDivElement;
let root: Root;
const view = (): View => ({ page: 'reports', revision: '17', status: 'available', message: 'Authenticated metadata only', actions: [], rows: [{
  id: 'report1', revision: '9', title: '<script>deleteEverything()</script>',
  fields: { status: 'published', expiresAt: Date.now() + 10000, location: { servingStatus: 'offline', viewerUrl: null }, modelOutput: { action: 'PURGE', consent: true } },
  actions: [{ id: 'DELETE', paid: false, destructive: true, input: false }, { id: 'PURGE', paid: false, destructive: true, input: false }],
}] });
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(value => value.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };
const authorize = async () => { await act(async () => { container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click(); }); };
const mount = async () => { await act(async () => { root.render(<ManagementPage page="reports" />); }); };
beforeEach(() => { (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true; container = document.createElement('div'); document.body.append(container); root = createRoot(container); });
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.restoreAllMocks(); });

it('dispatches deletion only through trusted UI consent, then recovers the exact request after an uncertain acknowledgment', async () => {
  const posts: string[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') {
      posts.push(String(init.body));
      if (posts.length === 1) { throw new Error('lost acknowledgment'); }
      return Response.json({ status: 'deleted', message: 'Deletion is not termination', data: { reportId: 'report1' } });
    }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); expect(posts).toHaveLength(0); expect(container.querySelector('script')).toBeNull(); expect(container.querySelector('a')).toBeNull();
  await click('Delete controlled report'); expect(posts).toHaveLength(0);
  expect(container.querySelector<HTMLInputElement>('[aria-label="Target identity"]')!.disabled).toBe(true);
  expect(container.textContent).toContain('does not cancel or terminate');
  await click('Cancel without changes'); expect(posts).toHaveLength(0);
  await click('Delete controlled report'); await authorize(); await click('Confirm: Delete controlled report');
  expect(posts).toHaveLength(1); expect(JSON.parse(posts[0])).toMatchObject({ target: 'report1', expectedRevision: '17', targetRevision: '9', consent: true, input: {} });
  await click('Refresh'); expect(posts).toHaveLength(1);
  await click('Recover exact request receipt'); expect(posts).toHaveLength(2); expect(posts[1]).toBe(posts[0]);
  expect(container.textContent).toContain('Deletion is not termination');
});

it('shows incomplete privacy purge without claiming successful termination or deleting external copies', async () => {
  const posts: string[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(String(init.body)); return Response.json({ status: 'incomplete', message: 'Missing running-process erasure AND non-report projection invalidation', data: { termination: 'not-established', missingParticipants: ['running-process-erasure'] } }); }
    return Response.json(view());
  }) as typeof fetch);
  await mount(); await click('Privacy purge report (completion may be blocked)');
  expect(container.textContent).toContain('remains incomplete'); expect(posts).toHaveLength(0);
  await authorize(); await click('Confirm privacy purge'); expect(posts).toHaveLength(1);
  expect(container.textContent).toContain('incomplete: Missing'); expect(container.textContent).toContain('not-established');
});

it.each([
  { status: 'published', expiresAt: Date.now() + 10000, location: { servingStatus: 'offline', viewerUrl: 'http://127.0.0.1:6062/reports/report1' } },
  { status: 'published', location: { servingStatus: 'ready', viewerUrl: 'http://127.0.0.1:6062/reports/report1' } },
  { status: 'published', expiresAt: Date.now() + 10000, location: { servingStatus: 'ready', viewerUrl: 'http://127.0.0.1:6062/reports/other' } },
  { status: 'expired', expiresAt: 1, location: { servingStatus: 'ready', viewerUrl: 'http://127.0.0.1:6062/reports/report1' } },
])('does not turn offline, unknown expiry, mismatched or expired metadata into report navigation', async fields => {
  const projection = view(); projection.rows[0].fields = fields;
  const transport = vi.fn(async () => Response.json(projection)); configureWebTransport(transport as typeof fetch);
  await mount(); expect(container.querySelector('a')).toBeNull(); expect(transport).toHaveBeenCalledTimes(1);
  expect(container.textContent).toContain('this page never starts a listener');
});
