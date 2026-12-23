import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';

const endpoint = '/api/bestie/service/admissions';
const fence = { generation: 'current-generation', revision: '9223372036854775806' };
const eligible = () => Response.json({ ...fence, status: 'eligible', reason: 'clean-fence' });
const blocked = (reason: string) => Response.json({ ...fence, status: 'blocked', reason });
let container: HTMLDivElement;
let root: Root;

beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); });

const mount = () => act(async () => root.render(<ManagementPage page="service" />));
const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label);
const click = (label: string) => act(async () => { expect(button(label)).toBeDefined(); button(label)!.click(); });
const check = () => click('Check service status');
const review = () => click('Restore admissions');
const confirmLabel = 'Confirm restore admissions';

it('checks only on request, and restores exactly the observed running generation and fence after separate confirmation', async () => {
  let settle!: (response: Response) => void;
  const pending = new Promise<Response>(resolve => { settle = resolve; });
  const transport = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
    expect(init).toMatchObject({ method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error' });
    expect(new Headers(init!.headers).get('x-bestie-owner-restore')).toBe('1');
    expect(new Headers(init!.headers).get('content-type')).toBe('application/json');
    if (url === `${endpoint}/check`) {
      expect(init!.body).toBe('{}');
      return eligible();
    }
    expect(url).toBe(`${endpoint}/apply`);
    expect(JSON.parse(init!.body as string)).toEqual({ ...fence, acceptance: 'restore-admissions-no-replay' });
    return pending;
  });
  configureWebTransport(transport);
  await mount();
  expect(transport).not.toHaveBeenCalled();
  expect(button('Restore admissions')).toBeUndefined();
  await check();
  await review();
  const panel = container.querySelector('[aria-label="Restore admissions confirmation"]');
  expect(panel?.textContent).toContain(fence.revision);
  expect(panel?.textContent).toContain('Eligible queued work may start');
  expect(document.activeElement).toBe(panel);
  await click('Cancel without changes');
  expect(button(confirmLabel)).toBeUndefined();
  expect(transport).toHaveBeenCalledTimes(1);
  await review();
  await act(async () => { const confirm = button(confirmLabel)!; confirm.click(); confirm.click(); });
  expect(transport).toHaveBeenCalledTimes(2);
  expect(button('Check service status')?.disabled).toBe(true);
  await act(async () => settle(Response.json({ ...fence, status: 'restored', reason: 'admissions-restored', revision: '9223372036854775807' })));
  expect(container.textContent).toContain('Admissions restored in the running service');
  expect(container.textContent).toContain('No restart or run replay was requested');
  expect(transport).toHaveBeenCalledTimes(2);
});

it.each([
  ['admissions-already-open', 'Admissions are already open'],
  ['drain-started', 'A stop or drain has started'],
  ['resources-unconfirmed-or-controller-busy', 'could not verify that local resources are closed'],
])('does not offer restoration for check blocker %s', async (reason, message) => {
  const transport = vi.fn(async () => blocked(reason));
  configureWebTransport(transport);
  await mount();
  await check();
  expect(container.textContent).toContain(message);
  expect(button('Restore admissions')).toBeUndefined();
  expect(transport).toHaveBeenCalledTimes(1);
});

it.each([
  ['controller refusal', () => blocked('drain-started')],
  ['authorization refusal', () => Response.json({ error: 'unauthorized' }, { status: 401 })],
])('shows %s distinctly and does not reopen confirmation without a fresh check', async (_label, response) => {
  const transport = vi.fn(async (url: RequestInfo | URL) => url === `${endpoint}/check` ? eligible() : response());
  configureWebTransport(transport);
  await mount(); await check(); await review(); await click(confirmLabel);
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('Restore admissions refused');
  expect(container.textContent).not.toContain('outcome unknown');
  expect(button('Restore admissions')).toBeUndefined();
  expect(transport).toHaveBeenCalledTimes(2);
});

it.each([
  ['network loss', () => { throw new Error('Socket closed'); }],
  ['unverified reply', () => Response.json({ error: 'operation-status-unknown-reload-do-not-replay' }, { status: 503 })],
  ['malformed success reply', () => Response.json({ status: 'restored' })],
  ['another generation', () => Response.json({ ...fence, status: 'restored', reason: 'admissions-restored', generation: 'other' })],
  ['unadvanced revision', () => Response.json({ ...fence, status: 'restored', reason: 'admissions-restored' })],
])('does not resubmit or claim success after %s; only checks on explicit request', async (_label, response) => {
  const transport = vi.fn(async (url: RequestInfo | URL) => url === `${endpoint}/check` ? eligible() : response());
  configureWebTransport(transport);
  await mount(); await check(); await review(); await click(confirmLabel);
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('Restore admissions outcome unknown');
  expect(container.textContent).toContain('Nothing was retried');
  expect(container.textContent).not.toContain('Admissions restored in the running service');
  expect(button('Restore admissions')).toBeUndefined();
  expect(transport).toHaveBeenCalledTimes(2);
  await check();
  expect(transport.mock.calls.map(([url]) => url)).toEqual([`${endpoint}/check`, `${endpoint}/apply`, `${endpoint}/check`]);
  expect(button('Restore admissions')).toBeUndefined();
  expect(container.textContent).toContain('not offered for the same fence');
});
