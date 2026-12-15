import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { BestieConversation } from './BestieConversation';

const management = '/api/bestie/management-chat';
const project = '/api/bestie/foreground';
let container: HTMLDivElement;
let root: Root;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); });

const mount = (canUseProject = true) => act(async () => root.render(<MemoryRouter><BestieConversation canUseProject={canUseProject} /></MemoryRouter>));
const button = (label: string) => [...container.querySelectorAll('button')].find(element => element.textContent === label)!;
const click = (label: string) => act(async () => button(label).click());
const draft = (label = 'Message Bestie management') => container.querySelector<HTMLTextAreaElement>(`textarea[aria-label="${label}"]`)!;
const type = (text: string, label?: string) => act(async () => {
  const input = draft(label);
  Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(input, text);
  input.dispatchEvent(new Event('input', { bubbles: true }));
});
const send = async (text: string) => { await type(text); await click('Send message'); };
const visibleTranscript = () => [...container.querySelectorAll('[role="log"]')].find(log => !log.closest('[hidden]'))!;

it('keeps Management and Project drafts, histories and conversation IDs independent across switches', async () => {
  const requests: { path: string; method: string; body?: Record<string, string> }[] = [];
  const transport: typeof fetch = async (input, init) => {
    const path = String(input);
    const body = init?.body ? JSON.parse(String(init.body)) : undefined;
    requests.push({ path, method: init?.method ?? 'GET', body });
    expect(init).toMatchObject({ credentials: 'omit', cache: 'no-store', redirect: 'error' });
    if (path === `${project}/projects`) { return Response.json({ mode: 'legacy' }); }
    if (path === `${project}/send` || path === `${project}/resume`) {
      return Response.json({ requestId: body.requestId, status: 'complete', sessionId: 'project-session', assistantTexts: ['Project reply'] });
    }
    if (path === `${project}/feedback`) { return Response.json({ status: 'closed' }); }
    if (path === `${management}/clear`) { return Response.json({ status: 'cleared' }); }
    expect(path).toBe(management);
    return init?.method === 'GET' ? Response.json({ available: true, provider: 'Provider A', model: 'Model B' })
      : Response.json({ conversationId: 'management-session', text: 'Management reply' });
  };
  configureWebTransport(transport);
  await mount();
  expect(requests).toEqual([{ path: management, method: 'GET', body: undefined }]);
  expect(container.textContent).toContain('Provider A / Model B');
  expect(button('Send message').disabled).toBe(true);
  await send('Management question');
  expect(requests.at(-1)?.body).toEqual({ message: 'Management question' });
  expect(visibleTranscript().textContent).toContain('Management reply');
  await type('Management follow-up');
  await click('Project');
  expect(visibleTranscript().textContent).not.toContain('Management reply');
  await type('Project question', 'Prompt');
  await act(async () => container.querySelector<HTMLInputElement>('.bestie-project-composer input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  expect(visibleTranscript().textContent).toContain('Project reply');
  await click('Prepare another explicit turn');
  await click('Management');
  expect(draft().value).toBe('Management follow-up');
  expect(visibleTranscript().textContent).not.toContain('Project reply');
  await click('Send message');
  expect(requests.at(-1)).toMatchObject({ path: management, method: 'POST', body: { message: 'Management follow-up', conversationId: 'management-session' } });
  await click('New management conversation');
  expect(requests.at(-1)).toMatchObject({ path: `${management}/clear`, method: 'POST', body: { conversationId: 'management-session' } });
  await send('New question');
  expect(requests.at(-1)?.body).toEqual({ message: 'New question' });
  await click('Project');
  expect(visibleTranscript().textContent).toContain('Project reply');
  await type('Project follow-up', 'Prompt');
  await act(async () => container.querySelector<HTMLInputElement>('.bestie-project-composer input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  expect(requests.findLast(request => request.path === `${project}/resume`)?.body?.resume).toBe('project-session');
});

it('shows only safe structured report links and confirms a proposal once with its originating IDs', async () => {
  const posts: { path: string; body: unknown }[] = [];
  let confirm: (reply: Response) => void = () => {};
  configureWebTransport(async (input, init) => {
    const path = String(input);
    if (init?.method === 'GET') { return Response.json({ available: true }); }
    posts.push({ path, body: JSON.parse(String(init?.body)) });
    if (path.endsWith('/confirm')) { return new Promise(resolve => { confirm = resolve; }); }
    return Response.json({ conversationId: 'c1', text: '**Review** this proposal.', links: [
      { label: 'Report one', url: '/reports/report-1' },
      { label: 'External report viewer', url: 'http://127.0.0.1:6062/reports/report-2' },
      { label: 'Script', url: 'javascript:alert(1)' },
      { label: 'Untrusted origin', url: 'https://example.com/reports/r' },
      { label: 'Token link', url: '/reports/r?token=secret' },
    ], proposal: { id: 'p1', label: 'Run the task', description: '<b>Review the inputs</b>' } });
  });
  await mount(false);
  await send('Can you prepare this?');
  expect(posts).toHaveLength(1);
  expect(container.querySelector('.bestie-chat-reply strong:last-of-type')?.textContent).toBe('Bestie');
  expect([...container.querySelectorAll('a')].map(link => link.getAttribute('href'))).toEqual([
    '/reports/report-1', 'http://127.0.0.1:6062/reports/report-2',
  ]);
  const card = container.querySelector('[aria-label="Proposed action"]')!;
  expect(card.textContent).toContain('<b>Review the inputs</b>');
  expect(card.querySelector('b')).toBeNull();
  await act(async () => { button('Confirm action').click(); button('Confirm action').click(); });
  expect(posts).toEqual([{ path: management, body: { message: 'Can you prepare this?' } },
    { path: `${management}/confirm`, body: { conversationId: 'c1', proposalId: 'p1' } }]);
  await act(async () => confirm(Response.json({ conversationId: 'c1', text: 'Run queued.' })));
  expect(visibleTranscript().textContent).toContain('Run queued.');
  expect(container.textContent).toContain('Confirmation received');
  expect(button('Confirm action')).toBeUndefined();
});

it('does not retry or report success after an ambiguous confirmation failure', async () => {
  const transport = vi.fn<typeof fetch>(async (input, init) => {
    if (init?.method === 'GET') { return Response.json({ available: true }); }
    if (String(input).endsWith('/confirm')) { throw new Error('lost response'); }
    return Response.json({ conversationId: 'c1', text: 'Review', proposal: { id: 'p1', label: 'Action', description: 'Check first.' } });
  });
  configureWebTransport(transport);
  await mount();
  await send('Propose');
  await click('Confirm action');
  expect(container.textContent).toContain('Confirmation outcome unknown');
  expect(button('Confirm action')).toBeUndefined();
  await click('Project'); await click('Management');
  expect(transport.mock.calls.filter(([path]) => String(path).endsWith('/confirm'))).toHaveLength(1);
});

it.each([200, 404])('does not show a management composer when unavailable (HTTP %i)', async status => {
  const transport = vi.fn<typeof fetch>(async () => Response.json({ available: false }, { status }));
  configureWebTransport(transport);
  await mount();
  expect(container.textContent).toContain('You can still use Project chat');
  expect(draft()).toBeNull();
  expect(transport).toHaveBeenCalledTimes(1);
});
