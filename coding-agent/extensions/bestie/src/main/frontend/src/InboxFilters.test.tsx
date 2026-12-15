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
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.restoreAllMocks(); });
const flush = async () => { await act(async () => { await Promise.resolve(); }); };
const titles = () => [...container.querySelectorAll('article h2')].map(element => element.textContent);
const toggle = async (label: string) => { await act(async () => {
  const field = [...container.querySelectorAll('label')].find(element => element.textContent === label);
  expect(field).toBeDefined(); field!.querySelector<HTMLInputElement>('input')!.click();
}); };
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(element => element.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };
const search = async (value: string) => { await act(async () => {
  const input = container.querySelector<HTMLInputElement>('input[aria-label="Search this bounded projection"]')!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
}); };
const row = (title: string, fields: Record<string, unknown>) => ({ id: title, revision: '2', title, fields, actions: [] });
const projection = (rows: unknown[]) => new Response(JSON.stringify({ page: 'inbox', revision: '7', status: 'available', message: 'Bounded inbox', rows, actions: [] }));

it('filters boolean inbox markers independently and composes their intersection with text search without mutation', async () => {
  const requests: RequestInit[] = [];
  const rows = [
    row('Unread blocked', { unread: true, content: { needsAttention: true } }),
    row('Unread complete', { unread: true, content: { needsAttention: false } }),
    row('Read blocked', { unread: false, content: { needsAttention: true } }),
    row('Read complete', { unread: false, content: { needsAttention: false } }),
  ];
  configureWebTransport((async (_input, init) => { requests.push(init ?? {}); return projection(rows); }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="inbox" />)); await flush();
  expect(titles()).toEqual(rows.map(item => item.title));
  await toggle('Unread only'); expect(titles()).toEqual(['Unread blocked', 'Unread complete']);
  await toggle('Needs attention only'); expect(titles()).toEqual(['Unread blocked']);
  await toggle('Unread only'); expect(titles()).toEqual(['Unread blocked', 'Read blocked']);
  await search('Read blocked'); expect(titles()).toEqual(['Unread blocked', 'Read blocked']);
  await search('Unread blocked'); expect(titles()).toEqual(['Unread blocked']);
  await click('Refresh'); await flush(); expect(titles()).toEqual(['Unread blocked']);
  expect(requests).toHaveLength(2); expect(requests.every(request => request.method !== 'POST')).toBe(true);
});

it('uses nested attention booleans and leaves malformed or missing markers unknown', async () => {
  const rows = [
    row('Blocked', { unread: true, content: { needsAttention: true }, needsAttention: false }),
    row('Complete', { unread: false, content: { needsAttention: false }, attention: true }),
    row('Missing', { attention: false }),
    row('Malformed', { unread: 'false', content: { needsAttention: 'false' }, needsAttention: true }),
    row('Array content', { content: [{ needsAttention: true }] }),
    row('Null content', { content: null }),
  ];
  configureWebTransport((async () => projection(rows)) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="inbox" />)); await flush();
  const articles = [...container.querySelectorAll('article')];
  expect(articles[0].textContent).toContain('Unread: true; attention: true.');
  expect(articles[1].textContent).toContain('Unread: false; attention: false.');
  for (const article of articles.slice(2)) { expect(article.textContent).toContain('Unread: unknown; attention: unknown.'); }
  await toggle('Needs attention only'); expect(titles()).toEqual(['Blocked']);
  await toggle('Needs attention only'); await toggle('Unread only'); expect(titles()).toEqual(['Blocked']);
});

it('acknowledges only the presented revision while attention survives the read marker and filtering', async () => {
  let unread = true;
  const commands: Record<string, unknown>[] = [];
  configureWebTransport((async (_input, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(init.body as string)); unread = false;
      return new Response(JSON.stringify({ status: 'applied', message: 'Read marker only', data: {} }));
    }
    return projection([{ ...row('Blocked', { unread, content: { needsAttention: true } }), actions: [{ id: 'ACKNOWLEDGE', paid: false, destructive: false, input: false }] }]);
  }) as typeof fetch);
  await act(async () => root.render(<ManagementPage page="inbox" />)); await flush();
  await toggle('Needs attention only'); await toggle('Unread only');
  expect(commands).toHaveLength(0);
  await click('Mark as read');
  await act(async () => container.querySelector<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')!.click());
  await click('Confirm: Mark as read'); await flush();
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'Blocked', targetRevision: '2', expectedRevision: '7', consent: true, input: {} });
  expect(titles()).toEqual([]);
  await toggle('Unread only'); expect(titles()).toEqual(['Blocked']);
  expect(container.querySelector('article')!.textContent).toContain('Unread: false; attention: true.');
  await click('Refresh'); await flush(); expect(titles()).toEqual(['Blocked']);
  expect(commands).toHaveLength(1);
});
