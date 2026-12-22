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
const editDraft = (view: View, input: Record<string, unknown> = { definition: view.rows[0].fields }, targetRevision = view.rows[0]?.revision ?? view.revision) =>
  Response.json({ input, revision: view.revision, targetRevision });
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
const recoveryLabel = 'Unconfirmed external effects';
const recoverySelect = () => container.querySelector<HTMLSelectElement>(`select[aria-label="${recoveryLabel}"]`);
it('browses delayed choices by keyboard and refreshes the tool catalog without replacing selected tools', async () => {
  const pending: ((response: Response) => void)[] = [];
  configureWebTransport(((url: string) => String(url).includes('task-choices')
    ? new Promise<Response>(resolve => pending.push(resolve))
    : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }))) as typeof fetch);
  const catalog = (values: Record<string, string[]>) => Response.json({ status: 'available', rows: Object.entries(values)
    .map(([id, options]) => ({ id, fields: { values: options } })) });
  const element = (label: string) => container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!;
  const press = async (label: string, key: string) => act(async () => {
    element(label).dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }));
  });
  await mount('tasks'); await click('New task');
  await act(async () => element('Browse Model reference choices').click());
  expect(container.textContent).toContain('Loading choices…');
  await act(async () => pending.shift()!(catalog({ modelRef: ['$owner/alpha', '$owner/beta'], tools: ['read'], executionPolicy: ['audit', 'other'] })));
  await input('Model reference', 'zzz');
  expect(container.textContent).toContain('No matching choices.');
  await input('Model reference', 'BETA');
  await press('Model reference', 'ArrowDown'); await press('Model reference', 'Enter');
  expect(definitionDraft().modelRef).toBe('$owner/beta');
  await act(async () => pending.pop()!(catalog({ modelRef: ['$owner/alpha', '$owner/beta'], tools: ['read'], executionPolicy: ['audit', 'other'] })));
  await act(async () => element('Browse Tool IDs choices').click());
  await act(async () => (container.querySelector('[role=option]') as HTMLElement).click());
  expect(definitionDraft().restrictions.tools).toEqual(['read']);
  await act(async () => element('Existing execution policy').focus());
  await input('Existing execution policy', 'other');
  await act(async () => element('Browse Tool IDs choices').click());
  expect(container.textContent).toContain('Loading choices…');
  await act(async () => pending.pop()!(catalog({ tools: [] })));
  expect(container.textContent).toContain('No configured choices.');
  expect(definitionDraft()).toMatchObject({ modelRef: '$owner/beta', executionPolicy: 'other', restrictions: { tools: ['read'] } });
});
it('previews server-granted background routes for the current model without editing the task draft', async () => {
  const pending: { url: string; signal?: AbortSignal | null; resolve: (response: Response) => void }[] = [];
  configureWebTransport(((url: string, init?: RequestInit) => url.includes('task-choices')
    ? new Promise<Response>(resolve => pending.push({ url, signal: init?.signal, resolve }))
    : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }))) as typeof fetch);
  const preview = () => container.querySelector('[aria-label="Automatic background routes"]')!;
  const catalog = (values: string[], warnings: string[]) => Response.json({ status: 'available', rows: [
    { id: 'backgroundModels', fields: { values, warnings } },
  ] });
  await mount('tasks'); await click('New task');
  expect(pending[0].url).toBe('/api/bestie/task-choices');
  await act(async () => pending[0].resolve(catalog(['Title: $owner/default-title'], ['Default warning'])));
  expect(preview().textContent).toContain('Title: $owner/default-title');
  expect(preview().textContent).toContain('Default warning');
  expect(preview().textContent).toContain('share the task’s run budget');
  expect(preview().querySelector('input, button, select, textarea')).toBeNull();
  expect(definitionDraft()).not.toHaveProperty('backgroundModels');

  await input('Model reference', '$owner/first');
  expect(preview().textContent).toContain('Loading background routes');
  expect(preview().textContent).not.toContain('Default warning');
  expect(preview().textContent).not.toContain('default-title');
  const draft = { modelRef: '$owner/second', executionPolicy: 'audit', agent: 'reviewer' };
  await input('JSON input', JSON.stringify({ definition: draft }));
  expect(pending[1].signal?.aborted).toBe(true);
  expect(pending[2].url).toBe('/api/bestie/task-choices/audit?agent=reviewer&modelRef=%24owner%2Fsecond');
  await act(async () => pending[2].resolve(catalog(['Compaction: $owner/summary'], ['Title route unavailable for $owner/second'])));
  await act(async () => pending[1].resolve(catalog(['Title: $owner/stale'], ['Stale warning'])));
  expect(preview().textContent).toContain('Compaction: $owner/summary');
  expect(preview().textContent).toContain('Title route unavailable for $owner/second');
  expect(preview().textContent).not.toMatch(/stale/i);
  expect(definitionDraft()).toEqual(draft);

  await input('Model reference', '');
  expect(pending[3].url).toBe('/api/bestie/task-choices/audit?agent=reviewer');
  await act(async () => pending[3].resolve(catalog([], [])));
  expect(preview().textContent).toContain('No automatic background routes granted.');
  await input('Model reference', '$owner/missing');
  await act(async () => pending[4].resolve(Response.json({ status: 'available', rows: [] })));
  expect(preview().textContent).toContain('Background route preview unavailable.');
  expect(preview().textContent).not.toContain('No automatic background routes granted.');
});

const compactionCatalog = (suggestedCompactionModelRef?: unknown, warnings: string[] = []) => Response.json({
  status: 'available', rows: [{ id: 'backgroundModels', fields: { values: [], warnings, suggestedCompactionModelRef } }],
});
const compactionLabel = 'Compaction model reference';

it('prefills the current compatible compaction suggestion and saves it in the definition', async () => {
  const pending: ((response: Response) => void)[] = [];
  const commands: Command[] = [];
  configureWebTransport(((url: string, init?: RequestInit) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(String(init.body)));
      return Promise.resolve(Response.json({ status: 'applied', message: 'Saved', data: {} }));
    }
    return url.includes('task-choices') ? new Promise<Response>(resolve => pending.push(resolve))
      : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }));
  }) as typeof fetch);
  await mount('tasks'); await click('New task');
  expect(container.textContent).toContain('Falls back to the primary model');
  await input('Target identity', 'new-task');
  await input('Model reference', '$owner/main');
  await act(async () => pending[0](compactionCatalog('$owner/stale')));
  expect(definitionDraft()).not.toHaveProperty('compactionModelRef');
  await authorize();
  await act(async () => pending[1](compactionCatalog('$owner/summary', ['Server compatibility warning'])));
  expect(container.querySelector<HTMLInputElement>(`[aria-label="${compactionLabel}"]`)?.value).toBe('$owner/summary');
  expect(container.textContent).toContain('Server compatibility warning');
  expect(definitionDraft()).toEqual({ modelRef: '$owner/main', compactionModelRef: '$owner/summary' });
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Save task')?.disabled).toBe(true);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: { modelRef: '$owner/main', compactionModelRef: '$owner/summary' } });
});

it('warns on a provider mismatch without replacing the choice and honors a clear across catalog refreshes', async () => {
  const pending: ((response: Response) => void)[] = [];
  configureWebTransport(((url: string) => url.includes('task-choices') ? new Promise<Response>(resolve => pending.push(resolve))
    : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }))) as typeof fetch);
  await mount('tasks'); await click('New task');
  await input('Model reference', '$owner/main');
  await input(compactionLabel, '$other/manual');
  await act(async () => pending[1](compactionCatalog('$owner/summary')));
  expect(definitionDraft().compactionModelRef).toBe('$other/manual');
  expect(container.textContent).toContain('must use the same provider as the primary model');
  await click('Use primary model for compaction');
  expect(definitionDraft()).not.toHaveProperty('compactionModelRef');
  expect(container.textContent).toContain('Falls back to the primary model ($owner/main)');
  await input('Model reference', '$owner/updated');
  await act(async () => pending[2](compactionCatalog('$owner/new-summary')));
  expect(definitionDraft()).not.toHaveProperty('compactionModelRef');
  await click('Cancel without changes'); await click('New task');
  await act(async () => pending[3](compactionCatalog('$owner/default-summary')));
  expect(definitionDraft().compactionModelRef).toBe('$owner/default-summary');
});

it('ignores a cross-provider suggestion and keeps the primary fallback', async () => {
  const pending: ((response: Response) => void)[] = [];
  configureWebTransport(((url: string) => url.includes('task-choices') ? new Promise<Response>(resolve => pending.push(resolve))
    : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }))) as typeof fetch);
  await mount('tasks'); await click('New task');
  await input('Model reference', '$owner/main');
  await act(async () => pending[1](compactionCatalog('$other/summary')));
  expect(definitionDraft()).toEqual({ modelRef: '$owner/main' });
  expect(container.textContent).toContain('The suggested compaction model was ignored because it uses a different provider.');
});

it.each([null, ''])('preserves an explicit JSON opt-out (%j) when choices arrive', async compactionModelRef => {
  let resolve!: (response: Response) => void;
  configureWebTransport(((url: string) => url.includes('task-choices') ? new Promise<Response>(done => { resolve = done; })
    : Promise.resolve(Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }))) as typeof fetch);
  await mount('tasks'); await click('New task');
  await input('JSON input', JSON.stringify({ definition: { compactionModelRef } }));
  await act(async () => resolve(compactionCatalog('$owner/summary')));
  expect(definitionDraft()).toEqual({ compactionModelRef });
  expect(container.textContent).toContain('Falls back to the primary model');
});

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
    const view = { ...projection('tasks'), revision, actions: [action('SAVE', true)] };
    if (saved && conflict) { view.rows[0] = { ...view.rows[0], revision: 'definition-changed', fields: { name: 'Concurrent edit' } }; }
    if (String(url).endsWith('/draft')) { return editDraft(view); }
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
it('explains how to get Configuration access without blocking task edits or offering unauthorized creation', async () => {
  const { commands } = pickerTransport('project');
  await mount('tasks');
  await click('Edit task');
  const editor = container.querySelector('section[aria-label="Edit task"]')!;
  expect(editor.textContent).toContain('bestie management --allow-configuration true');
  expect(editor.textContent).toContain('select existing references or enter exact IDs');
  expect([...editor.querySelectorAll('button')].map(button => button.textContent)).not.toContain('Create project');
  await input('Task name', 'Management-only edit');
  expect(definitionDraft().name).toBe('Management-only edit');
  expect(commands).toHaveLength(0);
});


it.each([
  ['agent', 'agent', { id: 'new-ref', prompt: 'Review guidelines' }, { agent: 'new-ref' }],
  ['project', 'project', { id: 'new-ref', path: '/local/project' }, { project: 'new-ref' }],
  ['execution policy', 'executionPolicy', { id: 'new-ref' }, { executionPolicy: 'new-ref' }],
  ['data policy', 'dataPolicy', { id: 'new-ref' }, { knowledge: { providerExceptions: [{ policyId: 'new-ref', allowedModelRefs: ['$provider/model'] }] } }],
] as const)('creates a new %s and rebases only on explicit request, without losing the task draft', async (label, kind, fields, selected) => {
  const { commands, configurationCalls } = pickerTransport(kind);
  await mountOwner(); await click(kind === 'dataPolicy' ? 'New task' : 'Edit task');
  if (kind === 'dataPolicy') { await input('Target identity', 'new-task'); }
  expect(container.textContent).toContain('explicitly rebase this task draft');
  const draft = { name: 'Unsaved name', continuation: { maxInvocations: 3 }, ...(kind === 'dataPolicy' && {
    knowledge: { providerExceptions: [{ policyId: 'old', policyRevision: 'old-revision', allowedModelRefs: ['$provider/model'] }] },
  }) };
  await input('JSON input', JSON.stringify({ definition: draft }));
  const create = [...container.querySelectorAll('button')].find(button => button.textContent === `Create ${label}`)!;
  await authorize(); await click(`Create ${label}`);
  expect(pickerSection().previousElementSibling).toBe(create.closest('section.bestie-management-editor'));
  expect(document.activeElement).toBe(pickerSection().querySelector('h2'));
  expect(definitionDraft()).toEqual(draft);
  await populateCreation(fields);
  if (kind === 'dataPolicy') {
    await input('Allowed model destinations', '$provider/model');
    await act(async () => [...pickerSection().querySelectorAll('button')].find(button => button.textContent === 'Add exact value')!.click());
  }
  await click(`Apply ${label} to draft`); await click('Preview changes');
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
  expect(commands[0]).toMatchObject({ expectedRevision: 'config-8', targetRevision: kind === 'dataPolicy' ? 'config-8' : 'definition-3', consent: true });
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
    if (String(url).endsWith('/draft')) { return editDraft(view); }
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
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Future work only', data: { revision: '8' } }); }
    return String(url).endsWith('/draft') ? editDraft(view) : Response.json(view);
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

it('shows the default recovery policy for a new task without rewriting its draft, and saves an explicit choice', async () => {
  const commands: Command[] = [];
  const view = { ...projection('tasks'), actions: [action('SAVE', true)] };
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(view); }
    commands.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'applied', message: 'Saved', data: {} });
  }) as typeof fetch);
  await mount('tasks'); await click('New task');
  expect(recoverySelect()?.value).toBe('allow-next-run');
  expect(container.textContent).toContain('can duplicate external effects');
  expect(definitionDraft()).not.toHaveProperty('recovery');
  await input('Target identity', 'new-task');
  await input('Task name', 'New task name');
  await input(recoveryLabel, 'require-reconciliation');
  expect(definitionDraft()).toEqual({ name: 'New task name', recovery: { onUnconfirmedEffects: 'require-reconciliation' } });
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: { name: 'New task name', recovery: { onUnconfirmedEffects: 'require-reconciliation' } } });
});

it('prefills the saved recovery policy and changes only its value in the protected draft', async () => {
  const view = projection('tasks');
  const savedDefinition = { name: 'Original', limits: { maxRequests: 12 }, recovery: { onUnconfirmedEffects: 'require-reconciliation' } };
  view.rows[0].fields = { ...savedDefinition, name: '<redacted>' };
  const commands: Command[] = [];
  configureWebTransport((async (url, init) => {
    if (String(url).endsWith('/draft')) { return editDraft(view, { definition: savedDefinition }); }
    if (init?.method !== 'POST') { return Response.json(view); }
    commands.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'applied', message: 'Saved', data: {} });
  }) as typeof fetch);
  await mount('tasks'); await click('Edit task');
  expect(recoverySelect()?.value).toBe('require-reconciliation');
  await input('Task name', 'Local edit'); await authorize();
  await input(recoveryLabel, 'allow-next-run');
  const definition = { ...savedDefinition, name: 'Local edit', recovery: { onUnconfirmedEffects: 'allow-next-run' } };
  expect(definitionDraft()).toEqual(definition);
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Save task')?.disabled).toBe(true);
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'task', expectedRevision: 'config-7', targetRevision: 'definition-3', consent: true });
  expect(commands[0].input).toEqual({ definition, preserveHidden: true });
});

const independentRunsCheckbox = () => [...container.querySelectorAll<HTMLInputElement>('input[type=checkbox]')]
  .find(item => item.closest('label')?.textContent === 'Allow independent future runs')!;
const saveTaskButton = () => [...container.querySelectorAll('button')].find(button => button.textContent === 'Save task')!;
const workspaceMode = () => container.querySelector<HTMLSelectElement>('[aria-label="Workspace mode"]')!;

it('keeps independent runs off by default and syncs the checkbox and complete JSON both ways', async () => {
  const view = { ...projection('tasks'), actions: [action('SAVE', true)] };
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(view); }
    commands.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'applied', message: 'Saved', data: {} });
  }) as typeof fetch);
  await mount('tasks'); await click('New task');
  expect(independentRunsCheckbox().checked).toBe(false);
  expect(definitionDraft()).not.toHaveProperty('independentRuns');
  const write = (value: Record<string, unknown>) => input('JSON input', JSON.stringify({ definition: value }));
  await write({ independentRuns: 'true' });
  expect(independentRunsCheckbox().disabled).toBe(true);
  await write({ independentRuns: true, workspace: { path: 'a' }, continuation: {}, conflicts: ['b'], restrictions: { gitGrants: [{}] } });
  expect(independentRunsCheckbox().checked).toBe(true);
  for (const reason of ['reusable workspace', 'continuation policy', 'explicit conflict keys', 'task Git grants']) {
    expect(container.textContent).toContain(reason);
  }
  await act(async () => independentRunsCheckbox().click());
  expect(definitionDraft().independentRuns).toBe(false);
  expect(independentRunsCheckbox().disabled).toBe(true);
  const eligible = { conflicts: [], restrictions: { gitGrants: [], tools: ['read_file'] }, recovery: { onUnconfirmedEffects: 'require-reconciliation' } };
  await write(eligible); await input('Target identity', 'new-task'); await authorize();
  expect(independentRunsCheckbox().disabled).toBe(false);
  await act(async () => independentRunsCheckbox().click());
  expect(commands).toHaveLength(0);
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Save task')?.disabled).toBe(true);
  await authorize(); await click('Save task');
  expect(commands[0].input).toEqual({ definition: { ...eligible, independentRuns: true } });
});

it('uses safe saved eligibility metadata for protected edits and shows the enabled badge in list and detail', async () => {
  const view = projection('tasks');
  const savedDefinition = { independentRuns: true, prompt: 'saved' };
  view.rows[0].fields = { workspaceMode: 'managed', independentRuns: true, permitsIndependentRuns: true, independentRunsIneligibilityReasons: [], restrictions: '<redacted>' };
  view.rows.push({ ...view.rows[0], id: 'hidden-workspace', fields: {
    independentRuns: false, permitsIndependentRuns: false, independentRunsIneligibilityReasons: ['workspace'], workspace: '<redacted>', workspaceMode: 'reusable',
  } });
  configureWebTransport((async (url) => String(url).endsWith('/draft') ? editDraft(view, { definition: String(url).includes('hidden-workspace') ? {} : savedDefinition })
    : Response.json({ ...view, rows: view.rows.filter(row => !String(url).includes('/tasks/') || String(url).endsWith(`/tasks/${row.id}`)) })) as typeof fetch);
  await mount('tasks');
  expect(container.querySelectorAll('.bestie-policy-badge')).toHaveLength(1);
  const inspect = [...container.querySelectorAll('button')].filter(button => button.textContent === 'Inspect task');
  await act(async () => inspect[0].click());
  expect(container.querySelector('.bestie-policy-badge')?.textContent).toBe('Independent runs');
  await click('Edit task');
  expect(independentRunsCheckbox().checked).toBe(true);
  expect(independentRunsCheckbox().disabled).toBe(false);
  await click('Cancel without changes'); await click('Back to complete bounded list');
  await act(async () => [...container.querySelectorAll('button')].filter(button => button.textContent === 'Inspect task')[1].click());
  await click('Edit task');
  expect(independentRunsCheckbox().disabled).toBe(true);
  expect(container.textContent).toContain('Select a private project');
  expect(definitionDraft()).toEqual({});
});

it('looks beyond a task detail, blocks an alias collision with a disabled opted-in reusable task, and permits ordinary sharing', async () => {
  const view = projection('tasks');
  const original = { project: 'old', name: 'Moving task' };
  view.rows[0].fields = { ...original, workspaceMode: 'managed', projectAliases: ['old'], independentRunsIneligibilityReasons: [] };
  const neighbor = (id: string, fields: Record<string, unknown>) => ({ ...view.rows[0], id, fields, actions: [] });
  view.rows.push(
    neighbor('sleeping-task', { project: 'busy', projectAliases: ['busy', 'busy-alias'], enabled: false, workspaceMode: 'reusable', independentRuns: true }),
    neighbor('ordinary-task', { project: 'ordinary', projectAliases: ['ordinary'], workspaceMode: 'managed', independentRuns: true }),
    neighbor('removed-task', { status: 'removed-by-overlay', projectAliases: ['ordinary'], workspaceMode: 'reusable', independentRuns: true }),
  );
  const commands: Command[] = [];
  const transport = vi.fn(async (url: string, init?: RequestInit) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved' }); }
    if (url.endsWith('/draft')) { return editDraft(view, { definition: original }); }
    return Response.json(url.endsWith('/tasks/task') ? { ...view, rows: [view.rows[0]] } : view);
  });
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="tasks" initialTarget="task" />));
  await click('Edit task');
  expect(transport.mock.calls.map(([url]) => url)).toContain('/api/bestie/tasks');
  expect(workspaceMode().disabled).toBe(true);
  expect(container.querySelector('[aria-label="Reusable workspace path"]')).toBeNull();
  await input('Project', 'busy-alias'); await authorize();
  expect(container.querySelector('[role=alert]')?.textContent).toContain('sleeping-task');
  expect(saveTaskButton().disabled).toBe(true);
  await click('Save task'); expect(commands).toHaveLength(0);
  await input('Project', 'ordinary');
  expect(container.querySelector('[role=alert]')).toBeNull();
  expect(container.querySelector('.bestie-project-notice')?.textContent).toContain('ordinary-task');
  expect(container.querySelector('.bestie-project-notice')?.textContent).not.toContain('removed-task');
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: { ...original, project: 'ordinary' }, preserveHidden: true });
});

it('recomputes workspace eligibility but keeps other hidden reasons, and sends only the explicit protected mode switch', async () => {
  const view = projection('tasks');
  view.rows[0].fields = { project: 'shared', projectAliases: ['shared'], workspace: '<redacted>', workspaceMode: 'reusable',
    independentRunsIneligibilityReasons: ['workspace', 'conflicts'], conflicts: '<redacted>' };
  view.rows.push({ ...view.rows[0], id: 'neighbor', fields: { project: 'shared', projectAliases: ['shared'], workspaceMode: 'managed' }, actions: [] });
  const commands: Command[] = [];
  configureWebTransport((async (url: string, init?: RequestInit) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved' }); }
    if (url.endsWith('/draft')) { return editDraft(view, { definition: { project: 'shared' } }); }
    return Response.json(view);
  }) as typeof fetch);
  await mount('tasks'); await click('Edit task');
  expect(workspaceMode().value).toBe('reusable');
  expect(definitionDraft()).toEqual({ project: 'shared' });
  expect(container.textContent).toContain('This project is shared');
  await input('Project', 'private');
  expect(container.textContent).not.toContain('This project is shared');
  expect(container.textContent).toContain('Remove explicit conflict keys');
  expect(independentRunsCheckbox().disabled).toBe(true);
  await input('Workspace mode', 'managed');
  expect(definitionDraft()).toEqual({ project: 'private', workspaceMode: 'managed' });
  await input('Workspace mode', 'reusable');
  expect(definitionDraft()).toEqual({ project: 'private' });
  await input('Workspace mode', 'managed'); await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: { project: 'private', workspaceMode: 'managed' }, preserveHidden: true });
});

it('uses an explicit path for a new reusable workspace and omits the setting when cleared', async () => {
  const view = { ...projection('tasks'), actions: [action('SAVE', true)], resolvedProjectIds: ['private'] };
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(view); }
    commands.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'applied', message: 'Saved' });
  }) as typeof fetch);
  await mount('tasks'); await click('New task');
  expect(workspaceMode().value).toBe('managed');
  expect(definitionDraft()).toEqual({});
  await input('Target identity', 'new-task');
  await input('Workspace mode', 'reusable');
  expect(definitionDraft()).toEqual({});
  await input('Reusable workspace path', 'local-work');
  expect(definitionDraft()).toEqual({ workspace: { path: 'local-work' } });
  expect(independentRunsCheckbox().disabled).toBe(true);
  await input('Project', 'private');
  expect(independentRunsCheckbox().disabled).toBe(false);
  expect(independentRunsCheckbox().checked).toBe(false);
  await input('Reusable workspace path', '');
  expect(definitionDraft()).toEqual({ project: 'private' });
  await input('Reusable workspace path', 'local-work'); await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: { project: 'private', workspace: { path: 'local-work' } } });
});

it('blocks unresolved unassigned projects without treating picker choices as proof of availability', async () => {
  const view = { ...projection('tasks'), actions: [action('SAVE', true)], resolvedProjectIds: ['busy', 'unused'] };
  view.rows[0].fields = { project: 'busy', projectAliases: ['busy'], workspaceMode: 'reusable', independentRuns: true };
  const commands: Command[] = [];
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(String(init.body)));
      return Response.json({ status: 'applied', message: 'Saved' });
    }
    if (String(url).includes('/task-choices')) {
      return Response.json({ ...view, rows: [{ id: 'project', fields: { values: ['busy', 'offline'] } }] });
    }
    return Response.json(view);
  }) as typeof fetch);
  await mount('tasks'); await click('New task');
  await input('Target identity', 'new-task');
  await input('Project', 'offline'); await authorize();
  expect(container.querySelector('[role=alert]')?.textContent).toContain('Cannot save this unresolved assignment: task');
  expect(saveTaskButton().disabled).toBe(true);
  await click('Save task'); expect(commands).toHaveLength(0);
  await input('Project', 'unused');
  await input('Workspace mode', 'reusable'); await input('Reusable workspace path', 'local-work');
  expect(independentRunsCheckbox().disabled).toBe(false);
  await act(async () => independentRunsCheckbox().click());
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ definition: {
    project: 'unused', workspace: { path: 'local-work' }, independentRuns: true,
  } });
});

it('treats a different unresolved task membership as a reason not to opt into reusable independent runs', async () => {
  const view = projection('tasks');
  view.rows[0].fields = { project: 'private', projectAliases: ['private', 'private-alias'], workspaceMode: 'reusable',
    independentRunsIneligibilityReasons: ['workspace'] };
  view.rows.push({ ...view.rows[0], id: 'unresolved', fields: { project: '<redacted>', projectAliases: [], projectMembershipUncertain: true }, actions: [] });
  configureWebTransport((async (url: string) => url.endsWith('/draft') ? editDraft(view, { definition: { project: 'private' } }) : Response.json(view)) as typeof fetch);
  await mount('tasks'); await click('Edit task');
  expect(independentRunsCheckbox().disabled).toBe(true);
  expect(container.textContent).toContain('Another task has an unresolved project');
  await input('Workspace mode', 'managed');
  expect(independentRunsCheckbox().disabled).toBe(false);
  expect(independentRunsCheckbox().checked).toBe(false);
});

it('does not use a full task list from a different revision to clear a project reassignment', async () => {
  const view = projection('tasks');
  const definition = { project: 'old' };
  view.rows[0].fields = { ...definition, projectAliases: ['old'], workspaceMode: 'managed', independentRunsIneligibilityReasons: [] };
  const transport = vi.fn(async (url: string, init?: RequestInit) => {
    expect(init?.method).not.toBe('POST');
    if (url.endsWith('/draft')) { return editDraft(view, { definition }); }
    return Response.json(url.endsWith('/tasks') ? { ...view, revision: 'config-8' } : view);
  });
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="tasks" initialTarget="task" />));
  await click('Edit task');
  await authorize();
  expect(saveTaskButton().disabled).toBe(false);
  await input('Project', 'different'); await authorize();
  expect(container.textContent).toContain('Cancel and refresh before assigning a project');
  expect(saveTaskButton().disabled).toBe(true);
  await click('Save task');
  expect(transport.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
});

it('duplicates only through an advertised save and accepts a complete new identity without dispatch on edit', async () => {
  const commands: Command[] = [];
  configureWebTransport((async (url, init) => {
    expect(String(url)).not.toContain('/draft');
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved', data: {} }); }
    return Response.json(projection('tasks'));
  }) as typeof fetch);
  await mount('tasks');
  const more = [...container.querySelectorAll('summary')].find(summary => summary.textContent === 'More definition actions')!;
  await act(async () => { more.click(); });
  expect(more.closest('details')!.open).toBe(true);
  await click('Duplicate with new identity'); await input('Target identity', 'new-task');
  expect(commands).toHaveLength(0); expect(container.querySelector<HTMLInputElement>('[aria-label="Target identity"]')!.disabled).toBe(false);
  expect(container.querySelector<HTMLTextAreaElement>('textarea[aria-label="Task instructions"]')?.value).toBe('');
  await authorize(); await click('Save task');
  expect(commands[0]).toMatchObject({ target: 'new-task', targetRevision: 'config-7', input: { definition: { name: 'Original' } } });
  expect(commands[0].input).not.toHaveProperty('preserveHidden');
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
    if (String(url).endsWith('/draft')) { return editDraft(view); }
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

it('prefills the saved task name and multiline instructions and keeps them on an unrelated edit', async () => {
  const view = projection('tasks');
  view.rows[0].fields = { name: '<redacted>', prompt: '<redacted>', restrictions: '<redacted>', compactionModelRef: '<redacted>',
    executionPolicy: 'audit', mode: 'BUILD', limits: { maxRequests: 12, maxInputTokens: '<redacted>' } };
  const definition = { name: 'Saved task', prompt: 'First line\n\n  Indented line\n', executionPolicy: 'audit', mode: 'BUILD', limits: { maxRequests: 12 } };
  const commands: Command[] = [];
  const transport = vi.fn(async (url: string, init?: RequestInit) => {
    if (init?.method === 'POST') {
      commands.push(JSON.parse(String(init.body)));
      return Response.json({ status: 'applied', message: 'Saved', data: {} });
    }
    return url === '/api/bestie/tasks/task/draft' ? editDraft(view, { definition }) : Response.json(view);
  });
  configureWebTransport(transport as typeof fetch);
  await mount('tasks');
  expect(container.textContent).not.toContain('Duplicate with new identity');
  await click('Edit task');
  const editor = container.querySelector('section[aria-label="Edit task"]')!;
  expect(definitionDraft()).toEqual(definition);
  expect(editor.querySelector<HTMLInputElement>('[aria-label="Task name"]')?.value).toBe(definition.name);
  expect(editor.querySelector<HTMLTextAreaElement>('textarea[aria-label="Task instructions"]')?.value).toBe(definition.prompt);
  expect(editor.querySelector('[aria-label="Model reference"]')).toBeNull();
  expect(editor.querySelector('[aria-label="Tool IDs"]')).toBeNull();
  expect(editor.querySelector('[aria-label="Maximum input tokens"]')).toBeNull();
  expect(transport.mock.calls.map(call => call[0])).toEqual(['/api/bestie/tasks', '/api/bestie/tasks/task/draft', '/api/bestie/task-choices/audit']);
  await input('Fixed mode', 'PLAN');
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0]).toMatchObject({ target: 'task', expectedRevision: 'config-7', targetRevision: 'definition-3', consent: true,
    input: { definition: { ...definition, mode: 'PLAN' }, preserveHidden: true } });
});

it.each([
  ['view revision', { revision: 'config-8' }, 'no longer matches the observed revision'],
  ['target revision', { targetRevision: 'definition-4' }, 'no longer matches the observed revision'],
  ['malformed input', { input: { definition: [] } }, 'Could not load the saved edit draft'],
  ['redacted task input', { input: { definition: { prompt: '<redacted>' } } }, 'Could not load the saved edit draft'],
  ['unavailable endpoint', undefined, 'Could not load the saved edit draft'],
] as const)('does not open a task editor on %s', async (_label, override, error) => {
  const view = projection('tasks');
  const transport = vi.fn(async (url: string) => {
    if (!url.endsWith('/draft')) { return Response.json(view); }
    return override ? Response.json({ input: { definition: { name: 'Private draft' } },
      revision: view.revision, targetRevision: view.rows[0].revision, ...override }) : new Response(null, { status: 503 });
  });
  configureWebTransport(transport as typeof fetch);
  await mount('tasks');
  expect(transport).toHaveBeenCalledTimes(1);
  await click('Edit task');
  expect(container.querySelector('.bestie-management-editor')).toBeNull();
  expect(container.querySelector('[role=alert]')?.textContent).toContain(error);
  expect(container.textContent).not.toContain('Private draft');
  expect(transport.mock.calls.map(([url]) => url)).toEqual(['/api/bestie/tasks', '/api/bestie/tasks/task/draft']);
});

it('saves stylesheet changes through the protected task action without contacting the stylesheet origin', async () => {
  const view = projection('tasks');
  const savedUrl = 'https://style.example/original.css';
  const newUrl = 'https://style.example/Report.css';
  const reports = { enabled: true, required: false, stylesheets: { [savedUrl]: { css: 'p{color:red}', auto: true } } };
  view.rows[0].fields = { name: '<redacted>', reports };
  const commands: Command[] = [];
  const transport = vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/draft')) { return editDraft(view, { definition: { reports } }); }
    if (init?.method !== 'POST') { return Response.json(view); }
    commands.push(JSON.parse(String(init.body)));
    return Response.json({ status: 'applied', message: 'Saved', data: {} });
  });
  configureWebTransport(transport as typeof fetch);
  await mount('tasks');
  await click('Edit task');
  expect(definitionDraft()).toEqual({ reports });
  await click(`Remove stylesheet ${savedUrl}`);
  const css = '.summary { color: navy }';
  await input('New stylesheet URL', newUrl);
  await input('New local CSS copy', css);
  await click('Add stylesheet');
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save task');
  expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ preserveHidden: true, definition: { reports: {
    enabled: true, required: false, stylesheets: { [newUrl]: { css, auto: false } },
  } } });
  expect(transport.mock.calls.every(([url]) => url.startsWith('/api/bestie/'))).toBe(true);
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

const fencedTaskRun = () => Response.json({ error: 'admission-rejected', reasonCode: 'service-admissions-fenced',
  detail: 'Bestie service admissions are fenced. Check service status and ask the service operator to restore admission readiness. Refresh before submitting a new run.',
}, { status: 400 });
const requestTaskRun = async () => { await mount('tasks'); await click('Run task (paid)'); await authorize(); await click('Request task run'); };
const actionReceipt = () => JSON.parse(container.querySelector('details > pre')!.textContent!);

it('shows a typed fenced Run refusal with guidance and the original request ID, without replay', async () => {
  const commands: Command[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(projection('tasks', [action('RUN', true)])); }
    commands.push(JSON.parse(String(init.body)));
    return fencedTaskRun();
  }) as typeof fetch);
  await requestTaskRun();
  expect(container.querySelector('[role=alert]')?.textContent).toContain('Run task request refused. Bestie service admissions are fenced. Check service status');
  expect(container.textContent).not.toContain('Recover exact request receipt');
  expect(actionReceipt()).toMatchObject({ requestId: commands[0].requestId, status: 'refused', reasonCode: 'service-admissions-fenced' });
  await click('Refresh');
  expect(commands).toHaveLength(1);
});

it.each([
  () => Response.json({ error: 'operation-not-applied-or-receipt-required', detail: 'private-value' }, { status: 400 }),
  () => Response.json({ error: 'admission-rejected', detail: 'private-value' }, { status: 400 }),
  () => Response.json({ error: 'operation-status-unknown-reload-do-not-replay', detail: 'private-value' }, { status: 503 }),
  () => Response.json({ message: 'private-value' }),
  () => { throw new Error('private-value'); },
])('keeps an unverified Run outcome unknown, including after a refused recovery submission (%#)', async respond => {
  const bodies: string[] = [];
  configureWebTransport((async (_url, init) => {
    if (init?.method !== 'POST') { return Response.json(projection('tasks', [action('RUN', true)])); }
    bodies.push(String(init.body));
    return bodies.length === 1 ? respond() : fencedTaskRun();
  }) as typeof fetch);
  await requestTaskRun();
  const requestId = JSON.parse(bodies[0]).requestId;
  expect(actionReceipt()).toEqual({ requestId, status: 'not-confirmed' });
  expect(container.querySelector('[role=alert]')?.textContent).toContain('Task run status is unknown');
  expect(container.textContent).not.toMatch(/private-value|request refused/i);
  await click('Refresh');
  expect(bodies).toHaveLength(1);
  await click('Recover exact request receipt');
  expect(bodies).toEqual([bodies[0], bodies[0]]);
  expect(actionReceipt()).toEqual({ requestId, status: 'not-confirmed' });
  expect(container.querySelector('[role=alert]')?.textContent).toMatch(/recovery submission was refused.*Task run status is unknown/);
  expect([...container.querySelectorAll('button')].find(button => button.textContent === 'Run task (paid)')?.disabled).toBe(true);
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
  expect(bodies).toHaveLength(1); expect(container.querySelector('.bestie-management-editor')).toBeNull();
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

it('allows an explicit settings replacement without copying inherited effective settings', async () => {
  const commands: Command[] = [];
  const view = projection('settings', []); view.actions = [action('SAVE', true)]; view.rows[0].fields = { effective: { secret: '<redacted>' }, origins: { secret: 'base' } };
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'No activation', data: {} }); }
    return String(url) === '/api/bestie/settings/draft' ? editDraft(view, { overlay: {} }, view.revision) : Response.json(view);
  }) as typeof fetch);
  await mount('settings'); await click('Edit settings overlay'); expect(JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value)).toEqual({ overlay: {} });
  expect(container.querySelector('[role=dialog]')).toBeNull();
  await input('JSON input', '{"overlay":{"bestie":{"monitoring":{"refreshInterval":"PT5S"}}}}'); await authorize(); await click('Save settings overlay'); expect(commands).toHaveLength(1);
  expect(commands[0].input).toEqual({ overlay: { bestie: { monitoring: { refreshInterval: 'PT5S' } } }, preserveHidden: true });
});

it('edits trigger-specific fields without schedule activation on inspection or edit', async () => {
  const commands: Command[] = [];
  const view = projection('automations');
  view.rows[0].fields = { action: '<redacted>' };
  const definition = { enabled: false, trigger: { type: 'daily', time: '08:30', timezone: 'Europe/Paris', weekdays: ['MON'] },
    action: { type: 'agent-task', task: 'review', inputs: '<redacted>' }, delivery: { notify: true } };
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Definition only', data: {} }); }
    return String(url) === '/api/bestie/automations/task/draft' ? editDraft(view, { definition }) : Response.json(view);
  }) as typeof fetch);
  await mount('automations'); await click('Edit automation');
  expect(definitionDraft()).toEqual(definition);
  expect(container.querySelector<HTMLInputElement>('[aria-label="Existing task identity"]')?.value).toBe('review');
  await input('Trigger', 'cron'); await input('Five-field cron expression', '30 8 * * 1-5');
  expect(commands).toHaveLength(0); await authorize(); await click('Save automation');
  expect(commands[0]).toMatchObject({ expectedRevision: 'config-7', targetRevision: 'definition-3', input: {
    definition: { ...definition, trigger: { type: 'cron', expression: '30 8 * * 1-5', timezone: 'Europe/Paris' } }, preserveHidden: true,
  } });
  expect((commands[0].input.definition as Record<string, unknown>).trigger).not.toHaveProperty('weekdays');
});

it('keeps schedule summary fields out of duplicated automation definitions', async () => {
  const view = projection('automations');
  const definition = { enabled: false, trigger: { type: 'cron', expression: '30 8 * * *', timezone: 'UTC' },
    action: { type: 'agent-task', task: 'review' } };
  view.rows[0].fields = { ...definition, triggerDetails: definition.trigger,
    scheduleForecast: { status: 'disabled' }, scheduleObservation: { status: 'unavailable' }, taskPermitsIndependentRuns: false };
  configureWebTransport((async (url, init) => {
    expect(String(url)).not.toContain('/draft');
    expect(init?.method).not.toBe('POST');
    return Response.json(view);
  }) as typeof fetch);
  await mount('automations');
  const facts = container.querySelector('[aria-label="Automation schedule summary"]')!;
  expect(facts.textContent).toContain('30 8 * * *');
  expect(facts.textContent).toContain('Next scheduled occurrenceDisabled');
  const more = [...container.querySelectorAll('summary')].find(summary => summary.textContent === 'More definition actions')!;
  await act(async () => { more.click(); });
  await click('Duplicate with new identity');
  expect(definitionDraft()).toEqual(definition);
});

it.each(['RESUME', 'RECONCILE'])('sends %s only when advertised and explicitly authorized with exact generation', async id => {
  const commands: Command[] = [];
  const view = projection('runs', [{ ...action(id), destructive: id === 'RECONCILE' }]);
  view.rows[0].fields = { status: id === 'RESUME' ? 'WAITING' : 'RECONCILIATION_REQUIRED', claimsHeld: true };
  view.rows[0].revision = '4';
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'recorded', message: 'Owner observation, not termination proof', data: { generation: 4 } }); } return Response.json(view); }) as typeof fetch);
  await mount('runs'); expect(commands).toHaveLength(0); await click(id === 'RESUME' ? 'Resume run (paid)' : 'Review run recovery');
  if (id === 'RECONCILE') { expect(document.querySelector('[aria-label="JSON input"]')).toBeNull(); }
  await authorize(); await click(id === 'RESUME' ? 'Confirm: Resume run' : 'Check and release claims if verified');
  expect(commands[0]).toMatchObject({ expectedRevision: 'config-7', targetRevision: '4', target: 'task' });
  if (id === 'RECONCILE') { expect(commands[0].input).toEqual({}); }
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
  configureWebTransport((async (_url, init) => { if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); } return Response.json({ ...projection('tasks'), actions: [action('SAVE', true)] }); }) as typeof fetch);
  await mount('tasks'); await click('New task'); await input('Target identity', 'new-task'); await input('limits JSON', '{'); await authorize(); await click('Save task');
  expect(commands).toHaveLength(0); expect(container.textContent).toContain('Correct invalid form sections');
});

it('prefills the saved partial overlay and removes an override without losing siblings or redaction markers', async () => {
  const commands: Command[] = [];
  const view = { ...projection('settings', []), actions: [action('SAVE', true)] };
  const overlay = { bestie: { monitoring: { refreshInterval: 'PT30S' }, execution: { foregroundMode: 'PLAN', foregroundTools: ['read'] } }, secret: '<redacted>' };
  configureWebTransport((async (url, init) => {
    if (init?.method === 'POST') { commands.push(JSON.parse(String(init.body))); return Response.json({ status: 'applied', message: 'Saved', data: {} }); }
    return String(url).endsWith('/draft') ? editDraft(view, { overlay }, view.revision) : Response.json(view);
  }) as typeof fetch);
  await mount('settings'); await click('Edit settings overlay');
  expect(container.querySelector<HTMLInputElement>('[aria-label="Monitoring refresh interval"]')?.value).toBe('PT30S');
  expect(container.querySelector<HTMLSelectElement>('[aria-label="Foreground mode"]')?.value).toBe('PLAN');
  await input('Monitoring refresh interval', ''); await input('Foreground mode', 'BUILD');
  expect(commands).toHaveLength(0);
  await authorize(); await click('Save settings overlay');
  expect(commands[0]).toMatchObject({ target: '', expectedRevision: 'config-7', targetRevision: 'config-7', input: {
    overlay: { bestie: { execution: { foregroundMode: 'BUILD', foregroundTools: ['read'] } }, secret: '<redacted>' }, preserveHidden: true,
  } });
});

it('keeps common trigger fields and unrelated JSON when changing trigger type', async () => {
  const view = projection('automations');
  configureWebTransport((async url => String(url).endsWith('/draft') ? editDraft(view) : Response.json(view)) as typeof fetch);
  await mount('automations'); await click('Edit automation');
  await input('JSON input', '{"definition":{"trigger":{"type":"daily","time":"09:00","timezone":"UTC","weekdays":["MON"],"extra":"keep"}}}');
  expect(container.querySelector('[aria-label="Local time"]')).not.toBeNull();
  await input('Trigger', 'cron');
  expect(container.querySelector('[aria-label="Local time"]')).toBeNull();
  expect(container.querySelector('[aria-label="Five-field cron expression"]')).not.toBeNull();
  expect(JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value).definition.trigger)
    .toEqual({ type: 'cron', timezone: 'UTC', extra: 'keep' });
});
