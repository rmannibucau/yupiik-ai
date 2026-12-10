import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AutomationActionFields, type AutomationTaskChoice } from './AutomationActionFields';

type Fields = Record<string, unknown>;
const tasks: AutomationTaskChoice[] = [{ id: 'review', fields: { inputs: {
  branch: { type: 'string', maxBytes: 64 }, retries: { type: 'integer', minimum: -5, maximum: 10, defaultValue: {} },
  dryRun: { type: 'boolean' }, custom: { type: 'future' },
} } }];
let container: HTMLDivElement;
let root: Root;
const changed = vi.fn();
const invalidated = vi.fn();

function Draft({ action, choices, createTask }: {
  action?: unknown; choices?: AutomationTaskChoice[]; createTask?: (select: (id: string) => void) => void;
}) {
  const [definition, setDefinition] = useState<Fields>({ enabled: false, trigger: { type: 'daily' }, action });
  return <><AutomationActionFields value={definition.action} change={next => {
    changed(next);
    setDefinition({ ...definition, action: next });
  }} tasks={choices} invalidate={invalidated} createTask={createTask} /><output>{JSON.stringify(definition)}</output></>;
}
const draft = () => JSON.parse(container.querySelector('output')!.textContent!);
const field = (label: string) => container.querySelector<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>(`[aria-label="${label}"]`)!;
const kind = () => container.querySelector('select')!;
const click = (label: string) => act(async () => { [...container.querySelectorAll('button')].find(item => item.textContent === label)!.click(); });
async function input(node: HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement, value: string) {
  await act(async () => {
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(node), 'value')!.set!.call(node, value);
    node.dispatchEvent(new Event(node instanceof HTMLSelectElement ? 'change' : 'input', { bubbles: true }));
  });
}

beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
  changed.mockClear();
  invalidated.mockClear();
});
afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
});

it('creates supported action variants as server-shaped draft data without saving or changing the trigger', async () => {
  await act(async () => root.render(<Draft />));
  expect(changed).not.toHaveBeenCalled();
  await input(kind(), 'reminder');
  await input(field('Reminder text'), 'Review pending changes');
  expect(draft().action).toEqual({ type: 'reminder', text: 'Review pending changes' });
  await input(kind(), 'learn');
  expect(draft().action).toEqual({ type: 'learn' });
  await input(kind(), 'inline');
  await input(field('Inline task instructions'), 'Summarize the report');
  await input(field('Inline reusable workspace'), 'reports');
  await input(field('Inline mode'), 'PLAN');
  expect(draft()).toEqual({ enabled: false, trigger: { type: 'daily' }, action: {
    type: 'agent-task', prompt: 'Summarize the report', workspace: { path: 'reports' }, mode: 'PLAN',
  } });
  await input(field('Inline reusable workspace'), '');
  expect(draft().action).not.toHaveProperty('workspace');
  await input(kind(), 'task');
  await input(field('Existing task identity'), 'known-task');
  expect(draft().action).toEqual({ type: 'agent-task', task: 'known-task' });
});

it('keeps advanced inline data while editing supported fields', async () => {
  const action = { type: 'agent-task', workspace: { path: 'old', extension: true }, restrictions: { tools: [] }, prompt: 'old' };
  await act(async () => root.render(<Draft action={action} />));
  expect(kind().value).toBe('inline');
  await input(field('Inline reusable workspace'), 'new');
  await input(field('Inline task instructions'), 'new prompt');
  expect(draft().action).toEqual({ ...action, workspace: { path: 'new', extension: true }, prompt: 'new prompt' });
});

it('waits for the saved-task picker callback before selecting the new task', async () => {
  const createTask = vi.fn<(select: (id: string) => void) => void>();
  const action = { type: 'agent-task', task: 'review', inputs: { branch: { type: 'string', stringValue: 'main' } } };
  await act(async () => root.render(<Draft action={action} choices={tasks} createTask={createTask} />));
  await click('Create saved task');
  expect(createTask).toHaveBeenCalledOnce();
  expect(changed).not.toHaveBeenCalled();
  await act(async () => createTask.mock.calls[0][0]('new-review'));
  expect(draft().action).toEqual({ ...action, task: 'new-review' });
});

it.each([
  { type: 'future', extension: { value: 1 } }, { type: 'learn', future: null },
  { type: 'agent-task', task: 'review', prompt: 'mixed' }, { type: 'agent-task', inputs: { huge: 9007199254740992 } },
])('preserves unsupported action %j and directs the user to JSON', async action => {
  await act(async () => root.render(<Draft action={action} choices={tasks} />));
  expect(container.textContent).toContain('Use Advanced automation fields');
  expect(kind()).toBeNull();
  expect(changed).not.toHaveBeenCalled();
  expect(draft().action).toEqual(action);
});

it('writes typed literals, keeps unknown values and distinguishes omitted, empty, zero and false', async () => {
  const old = { type: 'future', x: 'kept' };
  const custom = { type: 'future', x: 'retained' };
  await act(async () => root.render(<Draft action={{ type: 'agent-task', task: 'review', inputs: { old, custom } }} choices={tasks} />));
  expect(container.textContent).toContain('old: existing value has no matching declaration');
  expect(container.textContent).toContain('custom: unsupported declaration');
  expect(container.textContent).toContain('A task default is configured');
  await click('Set branch to empty string');
  await input(field('retries'), '0');
  await input(field('dryRun'), 'false');
  expect(draft().action.inputs).toEqual({ old, custom, branch: { type: 'string', stringValue: '' },
    retries: { type: 'integer', integerValue: 0 }, dryRun: { type: 'boolean', booleanValue: false } });
  await click('Unset branch');
  await input(field('dryRun'), '');
  await input(field('retries'), '');
  expect(draft().action.inputs).toEqual({ old, custom });
  await input(field('Existing task identity'), 'unlisted');
  expect(container.textContent).toContain('Task input declarations are unavailable');
  expect(draft().action).toEqual({ type: 'agent-task', task: 'unlisted', inputs: { old, custom } });
});

it('keeps an invalid integer outside the draft and invalidates consent until corrected', async () => {
  await act(async () => root.render(<Draft action={{ type: 'agent-task', task: 'review' }} choices={tasks} />));
  await input(field('retries'), '9007199254740993');
  expect(field('retries').checkValidity()).toBe(false);
  expect(invalidated).toHaveBeenCalledOnce();
  expect(changed).not.toHaveBeenCalled();
  expect(draft().action).not.toHaveProperty('inputs');
  await input(field('retries'), '-1');
  expect(field('retries').checkValidity()).toBe(true);
  expect(draft().action.inputs).toEqual({ retries: { type: 'integer', integerValue: -1 } });
  await input(field('retries'), '');
  expect(draft().action).not.toHaveProperty('inputs');
});
