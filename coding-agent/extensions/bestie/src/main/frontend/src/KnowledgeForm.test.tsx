import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';
import { KnowledgeForm } from './KnowledgeForm';
import type { Action, Command, View } from './management';

let container: HTMLDivElement;
let root: Root;
const action = (id: string): Action => ({ id, input: id !== 'FORGET', paid: false, destructive: true });
const view = (id: string, row = false): View => ({ page: 'knowledge', revision: '7', status: 'ready', message: 'Canonical knowledge',
  actions: row ? [] : [action(id)], rows: row ? [{ id: id === 'REVOKE_SOURCE' ? 'source-registered' : 'pending-item', revision: '7', title: 'Current item', fields: {}, actions: [action(id)] }] : [] });
const click = async (text: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(item => item.textContent === text);
  expect(button).toBeDefined(); button!.click();
}); };
const edit = async (label: string, value: string) => { await act(async () => {
  const element = container.querySelector<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>(`[aria-label="${label}"]`)!;
  const prototype = element.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : element.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
  Object.getOwnPropertyDescriptor(prototype, 'value')!.set!.call(element, value);
  element.dispatchEvent(new Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
}); };
const check = async (label?: string) => { await act(async () => {
  (label ? container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!
    : [...container.querySelectorAll<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')].at(-1)!).click();
}); };
const mount = async () => { await act(async () => root.render(<ManagementPage page="knowledge" />)); };
beforeEach(() => { (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true; container = document.createElement('div'); document.body.append(container); root = createRoot(container); });
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.restoreAllMocks(); });

it('imports literal Markdown only after exact owner consent and recovers a lost response with byte-identical input', async () => {
  const bodies: string[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { bodies.push(String(init.body)); if (bodies.length === 1) { throw new Error('lost receipt'); }
      return Response.json({ status: 'imported', message: 'Unverified; model-free', data: { receiptId: 'receipt' } }); }
    return Response.json(view('IMPORT'));
  }) as typeof fetch);
  await mount(); expect(bodies).toHaveLength(0); await click('Import knowledge');
  expect(container.querySelector<HTMLInputElement>('[aria-label="Target identity"]')!.value).toBe('new');
  await edit('Literal knowledge text', '# Testing\nRun focused tests.'); await edit('Knowledge scope', 'owner-global');
  await edit('Applicability', 'Testing'); await edit('Configured data policy', 'private'); await edit('Exact configured model reference', '$configured/model');
  await check(); await edit('Knowledge kind', 'SKILL');
  expect([...container.querySelectorAll('button')].find(item => item.textContent === 'Confirm: Import knowledge')!.disabled).toBe(true);
  expect(bodies).toHaveLength(0); await check(); await click('Confirm: Import knowledge');
  const command = JSON.parse(bodies[0]) as Command;
  expect(command).toMatchObject({ target: 'new', consent: true, expectedRevision: '7', targetRevision: '7', input: { type: 'markdown', kind: 'SKILL', text: '# Testing\nRun focused tests.', scope: 'owner-global', applicability: 'Testing', dataPolicy: 'private', modelRef: '$configured/model' } });
  expect(command.input).not.toHaveProperty('instant'); expect(command.input).not.toHaveProperty('path');
  await click('Refresh'); expect(bodies).toHaveLength(1); await click('Recover exact request receipt');
  expect(bodies[1]).toBe(bodies[0]); expect(container.textContent).toContain('receipt');
});

it('requires a separate historical uncertainty selection and never offers a filesystem path', async () => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'imported', message: 'Registered; not learned', data: {} }); } return Response.json(view('IMPORT')); }) as typeof fetch);
  await mount(); await click('Import knowledge'); await edit('Import type', 'historical');
  await edit('Registered source template identity', 'source-trusted'); await edit('Historical session identity', 'old-session');
  await edit('Configured data policy', 'private'); await edit('Exact configured model reference', '$configured/model');
  expect(container.textContent).toContain('no arbitrary filesystem paths');
  expect(container.querySelector('[aria-label="Literal knowledge text"]')).toBeNull();
  expect(commands).toHaveLength(0); await check(); await click('Confirm: Import knowledge');
  expect(commands).toHaveLength(0);
  await check('Acknowledge historical uncertainty'); await check(); await click('Confirm: Import knowledge');
  expect(commands[0].input).toEqual({ type: 'historical', templateSource: 'source-trusted', session: 'old-session', historicalUncertaintyAcknowledged: true, dataPolicy: 'private', modelRef: '$configured/model' });
});

it.each([['ACCEPT', 'Accept proposal'], ['REJECT', 'Reject proposal'], ['REVOKE_SOURCE', 'Revoke source']])('submits %s only with the exact observed identity/revisions and displayed consequences', async (id, label) => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'recorded', message: 'Receipt', data: {} }); } return Response.json(view(id, true)); }) as typeof fetch);
  await mount(); await click(label); expect(commands).toHaveLength(0);
  expect(container.querySelector<HTMLInputElement>('[aria-label="Target identity"]')!.disabled).toBe(true);
  if (id === 'REVOKE_SOURCE') { await check('Purge controlled source copies'); expect(container.textContent).toContain('Original YCA transcripts'); }
  else { await edit('Configured data policy', 'private'); await edit('Exact configured model reference', '$configured/model'); }
  await check(); await click(`Confirm: ${label}`);
  expect(commands[0]).toMatchObject({ target: id === 'REVOKE_SOURCE' ? 'source-registered' : 'pending-item', expectedRevision: '7', targetRevision: '7', consent: true });
  expect(commands[0].input).toEqual(id === 'REVOKE_SOURCE' ? { purgeControlledCopies: true } : { dataPolicy: 'private', modelRef: '$configured/model' });
});

it('inspects canonical knowledge detail without invoking a mutation', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => { expect(init?.method).not.toBe('POST'); calls.push(String(url)); return Response.json(view('FORGET', true)); }) as typeof fetch);
  await mount(); await click('Inspect knowledge details');
  expect(calls).toEqual(['/api/bestie/knowledge', '/api/bestie/knowledge/pending-item']);
});

it('suggests owner-global and visible project scopes without selecting either automatically', async () => {
  configureWebTransport((async (url, init) => {
    expect(init?.method).not.toBe('POST');
    if (String(url).endsWith('/task-choices')) {
      return Response.json({ page: 'task-choices', status: 'available', rows: [
        { id: 'project', revision: '', title: 'Projects', fields: { values: ['docs'] }, actions: [] },
      ], actions: [] });
    }
    return Response.json(view('REMEMBER'));
  }) as typeof fetch);
  await mount(); await click('Remember knowledge');
  const scope = container.querySelector<HTMLInputElement>('[aria-label="Knowledge scope"]')!;
  expect(scope.value).toBe('');
  await act(async () => container.querySelector<HTMLButtonElement>('[aria-label="Browse Knowledge scope choices"]')!.click());
  const options = container.querySelectorAll<HTMLElement>('[aria-label="Knowledge scope choices"] [role="option"]');
  expect([...options].map(option => option.textContent)).toEqual(['owner-global', 'docs']);
  await act(async () => options[1].click());
  expect(scope.value).toBe('docs');
  await edit('Knowledge scope', 'archived');
  expect(scope.value).toBe('archived');
  expect(container.textContent).toContain('this value has been kept');
});

it('distinguishes an empty configuration projection from a field without suggestions', async () => {
  await act(async () => root.render(<KnowledgeForm action="ACCEPT" value={{ modelRef: '$stored/model' }} change={vi.fn()} choices={{ dataPolicy: [] }} />));
  expect(container.querySelector('[aria-label="Browse Exact configured model reference choices"]')).toBeNull();
  expect(container.querySelector<HTMLInputElement>('[aria-label="Exact configured model reference"]')!.value).toBe('$stored/model');
  await act(async () => container.querySelector<HTMLButtonElement>('[aria-label="Browse Configured data policy choices"]')!.click());
  expect(container.querySelector('[aria-label="Configured data policy choices"]')).not.toBeNull();
  expect(container.textContent).toContain('No configured choices');
});
