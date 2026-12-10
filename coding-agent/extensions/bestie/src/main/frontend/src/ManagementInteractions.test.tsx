import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';
import type { Page, View, Command, Action } from './management';

let container: HTMLDivElement;
let root: Root;
const action = (id: string, input = false): Action => ({ id, input, paid: id === 'RUN' || id === 'RESUME', destructive: id === 'SAVE' });
const projection = (page: Page, actions = [action('SAVE', true)]): View => ({ page, revision: 'config-7', status: 'available', message: 'Owner connected', actions: [], rows: [{ id: 'task', revision: 'definition-3', title: 'Task', fields: { name: 'Original', executionPolicy: 'audit', mode: 'BUILD' }, actions }] });
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(value => value.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };
const input = async (label: string, value: string) => { await act(async () => {
  const element = container.querySelector<HTMLInputElement | HTMLTextAreaElement>(`[aria-label="${label}"]`)!;
  const prototype = element.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : element.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
  Object.getOwnPropertyDescriptor(prototype, 'value')!.set!.call(element, value);
  element.dispatchEvent(new Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
}); };
const authorize = async () => { await act(async () => { [...container.querySelectorAll<HTMLInputElement>('.bestie-management-editor input[type=checkbox]')].at(-1)!.click(); }); };
const mount = async (page: Page) => { await act(async () => { root.render(<ManagementPage page={page} />); }); };
beforeEach(() => { (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true; container = document.createElement('div'); document.body.append(container); root = createRoot(container); });
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

const pickerSection = () => container.querySelector<HTMLElement>('[aria-label="Create from picker"]')!;
const definitionDraft = () => JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value).definition;
const populateCreation = async (values: Record<string, string>) => {
  await act(async () => {
    for (const [name, value] of Object.entries(values)) {
      pickerSection().querySelector<HTMLInputElement | HTMLTextAreaElement>(`[name="${name}"]`)!.value = value;
    }
  });
};

function pickerTransport(kind: string, conflict = false) {
  let saved = false;
  const commands: Command[] = [];
  const configurationCalls: { operation: string; input: Record<string, unknown> }[] = [];
  const configuration = { revision: 'file-7', base: {}, overlay: {}, basePath: '/base', overlayPath: '/overlay', baseWritable: false };
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(String(init.body)));
      return Response.json({ status: 'applied', message: 'Saved', data: {} });
    }
    const revision = saved ? 'config-8' : 'config-7';
    if (String(url).includes('task-choices')) {
      return Response.json({ status: 'available', revision, rows: [{ id: kind, fields: { values: saved ? ['new-ref'] : [] } }] });
    }
    const view = { ...projection('tasks'), revision };
    if (saved && conflict) { view.rows[0] = { ...view.rows[0], revision: 'definition-changed', fields: { name: 'Concurrent edit' } }; }
    return Response.json(view);
  }) as typeof fetch);
  vi.stubGlobal('fetch', async (url: URL, init: RequestInit) => {
    expect(new Headers(init.headers).get('authorization')).toBe('Bearer owner-only');
    if (init.method === 'GET') { return Response.json(configuration); }
    const operation = url.pathname.split('/').at(-1)!;
    const input = JSON.parse(String(init.body));
    configurationCalls.push({ operation, input });
    if (operation === 'save') { saved = true; }
    return Response.json({ ...configuration, overlay: input.overlay, revision: saved ? 'file-8' : 'file-7' });
  });
  return { commands, configurationCalls };
}

const mountOwner = () => act(async () => {
  root.render(<ManagementPage page="tasks" configurationAccess={{ capability: 'owner-only', onAccessLost: vi.fn() }} />);
});

it.each([
  ['agent', 'agent', { id: 'new-ref', prompt: 'Review guidelines' }, { agent: 'new-ref' }],
  ['project', 'project', { id: 'new-ref', path: '/local/project' }, { project: 'new-ref' }],
  ['execution policy', 'executionPolicy', { id: 'new-ref', items: '' }, { executionPolicy: 'new-ref' }],
  ['data policy', 'dataPolicy', { id: 'new-ref', items: '$provider/model' }, { knowledge: { providerExceptions: [{ policyId: 'new-ref', allowedModelRefs: ['$provider/model'] }] } }],
] as const)('creates a new %s and rebases only on explicit request, without losing the task draft', async (label, kind, fields, selected) => {
  const { commands, configurationCalls } = pickerTransport(kind);
  await mountOwner(); await click('Edit task');
  const draft = { name: 'Unsaved name', continuation: { maxInvocations: 3 }, ...(kind === 'dataPolicy' && {
    knowledge: { providerExceptions: [{ policyId: 'old', policyRevision: 'old-revision', allowedModelRefs: ['$provider/model'] }] },
  }) };
  await input('JSON input', JSON.stringify({ definition: draft }));
  await authorize(); await click(`Create ${label}`);
  expect(definitionDraft()).toEqual(draft);
  await populateCreation(fields); await click(`Apply ${label} to draft`); await click('Preview changes');
  expect(configurationCalls.map(item => item.operation)).toEqual(['preview']);
  await click('Confirm and save configuration');
  expect(configurationCalls[1]).toMatchObject({ operation: 'save', input: { confirm: true, revision: 'file-7' } });
  expect(definitionDraft()).toEqual(draft);
  expect(commands).toHaveLength(0);
  await click('Rebase draft and select new-ref');
  expect(definitionDraft()).toEqual({ ...draft, ...selected });
  await click('Save task'); expect(commands).toHaveLength(0);
  if (kind === 'dataPolicy') { await input('Data policy revision', 'manually-reviewed-revision'); }
  await authorize(); await click('Save task');
  expect(commands[0]).toMatchObject({ expectedRevision: 'config-8', targetRevision: 'definition-3', consent: true });
});

it('keeps the original task draft on cancel and refuses a rebase if its definition changed', async () => {
  const { commands, configurationCalls } = pickerTransport('project', true);
  await mountOwner(); await click('Edit task'); await input('Task name', 'Local edits');
  await click('Create project'); await populateCreation({ id: 'new-ref', path: '/local/project' });
  await click('Back to parent draft'); expect(definitionDraft().name).toBe('Local edits');
  expect(configurationCalls).toHaveLength(0);
  await click('Create project'); await populateCreation({ id: 'new-ref', path: '/local/project' });
  await click('Apply project to draft'); await click('Preview changes'); await click('Confirm and save configuration');
  await click('Rebase draft and select new-ref');
  expect(pickerSection().querySelector('[role=alert]')?.textContent).toContain('parent changed');
  await click('Back without rebasing');
  expect(definitionDraft()).not.toHaveProperty('project');
  expect(container.textContent).toContain('Revision config-7; target revision definition-3');
  expect(commands).toHaveLength(0);
});

it('creates an advertised saved task from an automation, preserves its trigger and inputs, and never saves it implicitly', async () => {
  const commands: { page: string; command: Command }[] = [];
  const draft = { enabled: false, trigger: { type: 'cron', expression: '5 * * * *', timezone: 'UTC' }, action: { type: 'agent-task', task: 'old-task', inputs: { subject: 'today' } } };
  configureWebTransport((async (url, init) => {
    const page = String(url).split('/')[3] as Page;
    if (init?.method === 'POST') {
      commands.push({ page, command: JSON.parse(String(init.body)) });
      return Response.json({ status: 'applied', message: 'Saved', data: {} });
    }
    const saved = commands.some(item => item.page === 'tasks');
    const view = { ...projection(page), revision: saved ? 'config-8' : 'config-7', actions: [action('SAVE', true)] };
    if (page === 'automations') { view.rows[0].fields = draft; }
    if (page === 'tasks' && saved) { view.rows.push({ ...view.rows[0], id: 'new-task' }); }
    return Response.json(view);
  }) as typeof fetch);
  await mount('automations'); await click('Edit automation'); await click('Create saved task'); await click('New task');
  await act(async () => {
    const element = pickerSection().querySelector<HTMLInputElement>('[aria-label="Target identity"]')!;
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(element, 'new-task');
    element.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await input('Task name', 'New reusable task');
  await act(async () => { [...pickerSection().querySelectorAll<HTMLInputElement>('input[type=checkbox]')].at(-1)!.click(); });
  await click('Save task');
  expect(commands.map(item => item.page)).toEqual(['tasks']);
  expect(definitionDraft()).toEqual(draft);
  await click('Rebase draft and select new-task');
  expect(definitionDraft()).toEqual({ ...draft, action: { ...draft.action, task: 'new-task' } });
  expect(commands.map(item => item.page)).toEqual(['tasks']);
});

it('edits the full task without dropping advanced policy/continuation fields and resets consent after draft changes', async () => {
  const commands: Command[] = [];
  const view = projection('tasks'); view.rows[0].fields.continuation = { maxInvocations: 3, minDelay: 'PT1M' };
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Future work only', data: { revision: '8' } }); }
    return Response.json(view);
  }) as typeof fetch);
  await mount('tasks'); expect(commands).toHaveLength(0);
  await click('Edit task'); await input('Task name', 'Edited');
  expect(container.querySelector('article section[aria-label="Edit task"]')).not.toBeNull();
  expect(container.querySelector('[role=dialog]')).toBeNull();
  await input('Existing agent', 'reviewer'); await authorize(); await input('Default continuation delay', 'PT2M');
  expect([...container.querySelectorAll('button')].find(value => value.textContent === 'Save task')!.disabled).toBe(true);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'task', expectedRevision: 'config-7', targetRevision: 'definition-3', input: { definition: { name: 'Edited', agent: 'reviewer', continuation: { maxInvocations: 3, minDelay: 'PT1M', defaultDelay: 'PT2M' }, executionPolicy: 'audit' } } });
  expect(container.textContent).toContain('Action receipt');
});

it('duplicates only through an advertised save and accepts a complete new identity without dispatch on edit', async () => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved', data: {} }); } return Response.json(projection('tasks')); }) as typeof fetch);
  await mount('tasks');
  const more = [...container.querySelectorAll('summary')].find(summary => summary.textContent === 'More definition actions')!;
  await act(async () => { more.click(); });
  expect(more.closest('details')!.open).toBe(true);
  await click('Duplicate with new identity'); await input('Target identity', 'new-task');
  expect(commands).toHaveLength(0); expect(container.querySelector<HTMLInputElement>('[aria-label="Target identity"]')!.disabled).toBe(false);
  await authorize(); await click('Save task');
  expect(commands[0]).toMatchObject({ target: 'new-task', targetRevision: 'config-7', input: { definition: { name: 'Original' } } });
});

it('drills into a task with a bounded read and saves independently of an advertised paid run', async () => {
  const reads: string[] = [];
  const posts: { url: string; command: Command }[] = [];
  const view = projection('tasks', [action('SAVE', true), action('RUN', true)]);
  view.actions = [action('SAVE', true)];
  view.rows.push({ id: 'readonly', revision: '2', title: 'Read only', fields: { mode: 'PLAN' }, actions: [] });
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      posts.push({ url: String(url), command: JSON.parse(String(init.body)) });
      return Response.json({ status: 'applied', message: 'Saved', data: {} });
    }
    reads.push(String(url));
    return Response.json(String(url).endsWith('/task') ? { ...view, rows: [view.rows[0]] } : view);
  }) as typeof fetch);
  await mount('tasks');
  const exact = [...container.querySelectorAll('article summary')].find(summary => summary.textContent === 'Exact management observation')!;
  expect(exact.closest('details')!.open).toBe(false);
  expect(container.querySelectorAll('article')[1].textContent).not.toMatch(/Edit task|Run task/);
  await click('Inspect task');
  expect(reads).toEqual(['/api/bestie/tasks', '/api/bestie/tasks/task']);
  expect(container.querySelectorAll('article')).toHaveLength(1);
  expect(posts).toHaveLength(0);
  await click('Edit task'); await input('Task name', 'Saved, not run');
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Run task (paid)')!.disabled).toBe(true);
  await authorize(); await click('Save task');
  expect(posts).toHaveLength(1);
  expect(posts[0]).toMatchObject({ url: '/api/bestie/tasks/actions/SAVE', command: { target: 'task', targetRevision: 'definition-3', consent: true } });
  expect(reads.at(-1)).toBe('/api/bestie/tasks');
  expect(container.querySelector('[aria-label="Saved task"]')?.textContent).toContain('Saved, not run (task)');
  await click('Open saved task');
  expect(reads.at(-1)).toBe('/api/bestie/tasks/task');
});

it('starts a new definition inline and refuses to replace an already-listed identity from that editor', async () => {
  const view = projection('tasks'); view.actions = [action('SAVE', true)];
  const transport = vi.fn(async (_url: string) => Response.json(view));
  configureWebTransport(transport as typeof fetch);
  await mount('tasks'); await click('New task');
  expect(container.querySelector('main > section[aria-label="New task"]')).not.toBeNull();
  await input('Target identity', 'task'); await authorize(); await click('Save task');
  expect(container.querySelector('[role=alert]')?.textContent).toContain('already listed');
  await click('Cancel without changes');
  expect(container.querySelector('.bestie-management-editor')).toBeNull();
  expect(transport.mock.calls.map(call => call[0])).toEqual(['/api/bestie/tasks', '/api/bestie/task-choices']);
});

it('does not seed or duplicate an observed task containing redaction placeholders', async () => {
  const view = projection('tasks'); view.rows[0].fields.prompt = '<redacted>';
  const transport = vi.fn(async (_url: string) => Response.json(view));
  configureWebTransport(transport as typeof fetch);
  await mount('tasks');
  expect(container.textContent).not.toContain('Duplicate with new identity');
  await click('Edit task');
  const editor = container.querySelector('section[aria-label="Edit task"]')!;
  expect(editor.querySelector('[role=note]')?.textContent).toContain('draft starts blank');
  expect(JSON.parse(editor.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value)).toEqual({ definition: {} });
  expect(transport.mock.calls.map(call => call[0])).toEqual(['/api/bestie/tasks', '/api/bestie/task-choices']);
});

it.each([409, 403, 400])('surfaces stale/denied/invalid action %s without silently retrying or treating it as completion', async status => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return new Response('{}', { status }); } return Response.json(projection('runs', [action('CANCEL')])); }) as typeof fetch);
  await mount('runs'); await click('Cancel run'); await authorize(); await click('Confirm: Cancel run');
  expect(commands).toHaveLength(1); expect(container.querySelector('[role=alert]')).not.toBeNull();
  expect(container.textContent).toContain(status === 409 ? 'Revision changed' : 'Unavailable, denied');
  expect(container.textContent).not.toContain('Recover exact request receipt');
  await click('Refresh'); expect(commands).toHaveLength(1);
});

it('recovers a duplicate request receipt with byte-identical authority, revisions, inputs and identity after a lost response', async () => {
  const bodies: string[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') {
      bodies.push(String(init.body));
      if (bodies.length === 1) { throw new Error('lost response after commit'); }
      return Response.json({ status: 'duplicate', message: 'Existing durable receipt; no redispatch', data: { runId: 'run-1' } });
    }
    return Response.json(projection('tasks', [action('RUN', true)]));
  }) as typeof fetch);
  const exact = '{ "values": { "limit": { "type": "integer", "integerValue": 9223372036854775807 } } }';
  await mount('tasks'); await click('Run task (paid)'); await input('JSON input', exact); await authorize(); await click('Request task run');
  expect(bodies).toHaveLength(1); expect(container.querySelector('[role=dialog]')).toBeNull();
  expect(bodies[0]).toContain(`"input":${exact}`);
  await click('Refresh'); expect(bodies).toHaveLength(1);
  await click('Recover exact request receipt');
  expect(bodies).toHaveLength(2); expect(bodies[1]).toBe(bodies[0]);
  expect(container.textContent).toContain('duplicate'); expect(container.textContent).toContain('run-1');
});

it('submits typed Run literals only after renewed consent, fenced to the observed task definition', async () => {
  const posts: Command[] = [];
  const view = projection('tasks', [action('RUN', true)]);
  view.rows[0].fields.inputs = { note: { type: 'string' }, count: { type: 'integer' } };
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(view); }
    posts.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'admitted', message: 'Admission only', data: {} });
  }) as typeof fetch);
  await mount('tasks'); await click('Run task (paid)'); await authorize();
  await input('note', ' literal '); await input('count', '0');
  await click('Request task run'); expect(posts).toHaveLength(0);
  await authorize(); await click('Request task run');
  expect(posts).toHaveLength(1);
  expect(posts[0]).toMatchObject({ target: 'task', expectedRevision: 'config-7', targetRevision: 'definition-3', consent: true, input: {
    values: { note: { type: 'string', stringValue: ' literal ' }, count: { type: 'integer', integerValue: 0 } },
  } });
});

it('keeps read state independent from attention, execution and report expiry; performs no mutation on inspection', async () => {
  const posts: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { posts.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Read marker', data: {} }); }
    const view = projection('inbox', [action('ACKNOWLEDGE')]);
    view.rows[0].fields = { unread: posts.length === 0, content: { needsAttention: true, outcome: 'blocked' }, deliveryStatus: 'delivered', learningStatus: 'unknown', reportStatus: 'expired' };
    return Response.json(view);
  }) as typeof fetch);
  await mount('inbox'); expect(posts).toHaveLength(0);
  await click('Mark as read'); await authorize(); await click('Confirm: Mark as read');
  expect(container.textContent).toContain('Unread: false; attention: true');
  expect(container.textContent).toContain('blocked'); expect(container.textContent).toContain('expired'); expect(posts).toHaveLength(1);
});

it('does not open expired, purged, or untrusted report URLs and never fetches report HTML', async () => {
  const calls: string[] = [];
  const view = projection('reports', []);
  view.rows = ['expired', 'purged', 'published'].map((status, index) => ({ id: `report-${index}`, revision: '1', title: status, actions: [], fields: { status, expiresAt: status === 'expired' ? 1 : Date.now() + 100000, location: { viewerUrl: `http://127.0.0.1:6062/reports/report-${index}`, servingStatus: 'ready' } } }));
  configureWebTransport((async url => { calls.push(String(url)); return Response.json(view); }) as typeof fetch);
  await mount('reports'); expect(container.querySelectorAll('a')).toHaveLength(1);
  expect(container.querySelector('a')!.href).toBe('http://127.0.0.1:6062/reports/report-2'); expect(calls).toEqual(['/api/bestie/reports']);
});

it('navigates run to diagnostics through bounded identities without a control request', async () => {
  const calls: string[] = [];
  configureWebTransport((async url => { calls.push(String(url)); return Response.json(projection(calls.length === 1 ? 'runs' : 'diagnostics', [])); }) as typeof fetch);
  await mount('runs'); await click('Inspect run diagnostics');
  expect(calls).toEqual(['/api/bestie/runs', '/api/bestie/diagnostics/task']);
});

it('imports only an explicit overlay, rejects redaction, and never submits the effective settings as editable defaults', async () => {
  const commands: Command[] = [];
  const view = projection('settings', []); view.actions = [action('SAVE', true)]; view.rows[0].fields = { effective: { secret: '<redacted>' }, origins: { secret: 'base' } };
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'No activation', data: {} }); } return Response.json(view); }) as typeof fetch);
  await mount('settings'); await click('Edit settings overlay'); expect(JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value)).toEqual({ overlay: {} });
  expect(container.querySelector('[role=dialog]')).toBeNull();
  await input('JSON input', '{"overlay":{"secret":"<redacted>"}}'); await authorize(); await click('Save settings overlay'); expect(commands).toHaveLength(0);
  await input('JSON input', '{"overlay":{"bestie":{"monitoring":{"refreshInterval":"PT5S"}}}}'); await authorize(); await click('Save settings overlay'); expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ overlay: { bestie: { monitoring: { refreshInterval: 'PT5S' } } } });
});

it('edits trigger-specific fields without schedule activation on inspection or edit', async () => {
  const commands: Command[] = [];
  const view = projection('automations'); view.rows[0].fields = { enabled: false, trigger: { type: 'daily', time: '08:30', timezone: 'Europe/Paris', weekdays: ['MON'] }, action: { type: 'agent-task', task: 'review', inputs: { branch: { type: 'string', stringValue: 'main' } } }, delivery: { notify: true } };
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Definition only', data: {} }); } return Response.json(view); }) as typeof fetch);
  await mount('automations'); await click('Edit automation'); await input('Trigger', 'cron'); await input('Five-field cron expression', '30 8 * * 1-5'); await input('Existing task identity', 'new-review');
  expect(commands).toHaveLength(0); await authorize(); await click('Save automation');
  expect(commands[0].input).toMatchObject({ definition: { enabled: false, trigger: { type: 'cron', expression: '30 8 * * 1-5', timezone: 'Europe/Paris' }, action: { ...view.rows[0].fields.action as object, task: 'new-review' }, delivery: { notify: true } } });
  expect((commands[0].input.definition as Record<string, unknown>).trigger).not.toHaveProperty('weekdays');
});

it.each(['RESUME', 'RECONCILE'])('sends %s only when advertised and explicitly authorized with exact generation', async id => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'recorded', message: 'Owner observation, not termination proof', data: { generation: 4 } }); } return Response.json(projection('runs', [action(id, id === 'RECONCILE')])); }) as typeof fetch);
  const label = id === 'RESUME' ? 'Resume run' : 'Reconcile run';
  await mount('runs'); expect(commands).toHaveLength(0); await click(id === 'RESUME' ? `${label} (paid)` : label);
  if (id === 'RECONCILE') { await input('JSON input', '{"evidenceId":"trusted-observation"}'); }
  await authorize(); await click(`Confirm: ${label}`);
  expect(commands[0]).toMatchObject({ expectedRevision: 'config-7', targetRevision: 'definition-3', target: 'task' });
  if (id === 'RECONCILE') { expect(commands[0].input).toEqual({ evidenceId: 'trusted-observation' }); }
});

it('removes report navigation at expiry without making another request or changing inbox markers', async () => {
  vi.useFakeTimers(); const expiresAt = Date.now() + 1000;
  const view = projection('reports', []); view.rows[0].id = 'report1'; view.rows[0].fields = { status: 'published', expiresAt, location: { viewerUrl: 'http://127.0.0.1:6062/reports/report1', servingStatus: 'ready' } };
  const transport = vi.fn(async () => Response.json(view)); configureWebTransport(transport as typeof fetch);
  await mount('reports'); expect(container.querySelector('a')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(1001); });
  expect(container.querySelector('a')).toBeNull(); expect(container.textContent).toContain('expired'); expect(transport).toHaveBeenCalledTimes(1);
});

it('refuses to dispatch while an advanced form section contains invalid JSON', async () => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); } return Response.json(projection('tasks')); }) as typeof fetch);
  await mount('tasks'); await click('Edit task'); await input('limits JSON', '{'); await authorize(); await click('Save task');
  expect(commands).toHaveLength(0); expect(container.textContent).toContain('Correct invalid form sections');
});

it('edits structured settings as a partial overlay and removes an override without losing siblings', async () => {
  const commands: Command[] = [];
  const view = { ...projection('settings', []), actions: [action('SAVE', true)] };
  configureWebTransport((async (_url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved', data: {} }); }
    return Response.json(view);
  }) as typeof fetch);
  await mount('settings'); await click('Edit settings overlay');
  await input('JSON input', '{"overlay":{"bestie":{"monitoring":{"refreshInterval":"PT30S"},"execution":{"foregroundMode":"PLAN","foregroundTools":["read"]}}}}');
  await input('Monitoring refresh interval', ''); await input('Foreground mode', 'BUILD');
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save settings overlay');
  expect(commands[0].input).toEqual({ overlay: { bestie: { execution: { foregroundMode: 'BUILD', foregroundTools: ['read'] } } } });
});

it('keeps common trigger fields and unrelated JSON when changing trigger type', async () => {
  configureWebTransport((async () => Response.json(projection('automations'))) as typeof fetch);
  await mount('automations'); await click('Edit automation');
  await input('JSON input', '{"definition":{"trigger":{"type":"daily","time":"09:00","timezone":"UTC","weekdays":["MON"],"extra":"keep"}}}');
  expect(container.querySelector('[aria-label="Local time"]')).not.toBeNull();
  await input('Trigger', 'cron');
  expect(container.querySelector('[aria-label="Local time"]')).toBeNull();
  expect(container.querySelector('[aria-label="Five-field cron expression"]')).not.toBeNull();
  expect(JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value).definition.trigger)
    .toEqual({ type: 'cron', timezone: 'UTC', extra: 'keep' });
});
