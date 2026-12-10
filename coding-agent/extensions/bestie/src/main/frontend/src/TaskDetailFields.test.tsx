import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it } from 'vitest';
import { ManagementForm } from './ManagementForm';
import { TaskDetailFields } from './TaskDetailFields';

let container: HTMLDivElement;
let root: Root;
const field = (label: string) => container.querySelector<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>(`[aria-label="${label}"]`)!;
const draft = () => JSON.parse(field('JSON input').value);
const mount = async (definition: object = {}) => {
  function Editor() {
    const [text, setText] = useState(JSON.stringify({ definition, envelopeExtra: true }));
    return <ManagementForm page="tasks" action="SAVE" text={text} setText={setText} />;
  }
  await act(async () => root.render(<Editor />));
};
const type = async (element: ReturnType<typeof field>, value: string) => {
  await act(async () => {
    const prototype = Object.getPrototypeOf(element);
    Object.getOwnPropertyDescriptor(prototype, 'value')!.set!.call(element, value);
    element.dispatchEvent(new Event(element.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  });
};
const edit = (label: string, value: string) => type(field(label), value);
const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label)!;
const click = async (label: string) => { await act(async () => button(label).click()); };

beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); });

it('adds and removes named inputs, emitting matching typed defaults and preserving unknown siblings', async () => {
  await mount({ inputs: { limit: { type: 'string', maxBytes: 32, defaultValue: { type: 'string', stringValue: 'all' }, extension: true } } });
  await edit('Input type', 'integer');
  expect(draft().definition.inputs.limit).toEqual({ type: 'integer', extension: true });
  await edit('Input minimum', '-10'); await edit('Input maximum', '25');
  await edit('Input required', 'false'); await edit('Input default value', '0');
  expect(draft().definition.inputs.limit).toEqual({ type: 'integer', extension: true, minimum: -10, maximum: 25, required: false, defaultValue: { type: 'integer', integerValue: 0 } });
  const name = [...container.querySelectorAll('label')].find(label => label.textContent === 'New input name')!.control as HTMLInputElement;
  await type(name, 'limit'); expect(button('Add input').disabled).toBe(true);
  await type(name, 'enabled'); await click('Add input'); await click('Remove input limit');
  await edit('Input type', 'boolean'); await edit('Input default value', 'false');
  expect(draft().definition.inputs).toEqual({ enabled: { type: 'boolean', defaultValue: { type: 'boolean', booleanValue: false } } });
  await click('Remove input enabled');
  expect(draft().definition).toEqual({});
});

it('preserves restrictions and distinguishes omitted from explicitly empty lists', async () => {
  const environment = { TOKEN: '${secrets.API_TOKEN}' };
  await mount({ restrictions: { environment, filesystem: { denyWrite: ['dist'] }, network: 'unrecognized', extension: true } });
  expect(container.textContent).toContain('Unsupported value');
  await edit('Allow read paths', 'src\npath,with,commas');
  await click('Set tool ids to empty');
  expect(draft()).toEqual({ envelopeExtra: true, definition: { restrictions: {
    environment, filesystem: { denyWrite: ['dist'], allowRead: ['src', 'path,with,commas'] }, network: 'unrecognized', extension: true, tools: [],
  } } });
  await click('Unset tool ids');
  expect(draft().definition.restrictions).not.toHaveProperty('tools');
  expect(draft().definition.restrictions.environment).toEqual(environment);
});

it('edits knowledge rows with the task schema without replacing existing row fields', async () => {
  await mount({ knowledge: { references: [{ kind: 'skill', id: 'existing', extension: 1 }] } });
  await edit('Knowledge reference required', 'false');
  await click('Add knowledge scope'); await edit('Scope kind', 'project'); await edit('Scope project ID', 'main');
  await click('Add provider exception'); await edit('Knowledge source ID', 'docs');
  await edit('Data policy ID', 'local'); await edit('Data policy revision', '42'); await edit('Allowed model references', '$owner/model');
  expect(draft().definition.knowledge).toEqual({
    references: [{ kind: 'skill', id: 'existing', extension: 1, required: false }], scopes: [{ kind: 'project', id: 'main' }],
    providerExceptions: [{ sourceId: 'docs', policyId: 'local', policyRevision: '42', allowedModelRefs: ['$owner/model'] }],
  });
  await edit('Scope kind', 'owner-global'); await click('Remove knowledge reference 1');
  expect(draft().definition.knowledge.scopes).toEqual([{ kind: 'owner-global' }]);
  expect(draft().definition.knowledge.references).toEqual([]);
});

it('uses one JSON draft and does not apply invalid integer edits', async () => {
  await mount();
  expect(draft()).toEqual({ definition: {}, envelopeExtra: true });
  await edit('JSON input', '{"definition":{"limits":{"maxRequests":10,"future":true},"delivery":{"type":"future-inbox","extra":"keep"}}}');
  expect(field('Maximum model requests').value).toBe('10');
  expect(field('Delivery destination').value).toBe('future-inbox');
  expect(field('Delivery destination').textContent).toContain('future-inbox (unavailable)');
  await edit('Maximum model requests', '9007199254740992');
  expect(field('Maximum model requests').checkValidity()).toBe(false);
  expect(draft().definition.limits).toEqual({ maxRequests: 10, future: true });
  await edit('Maximum model requests', '20');
  expect(field('Maximum model requests').checkValidity()).toBe(true);
  await edit('Reports enabled', 'false'); await edit('Maximum report bytes', '128');
  await edit('Delivery destination', 'agent-inbox');
  expect(draft().definition).toEqual({ limits: { maxRequests: 20, future: true }, reports: { enabled: false, maxReportBytes: 128 }, delivery: { type: 'agent-inbox', extra: 'keep' } });
});

it('treats optional choices as suggestions without removing unlisted IDs', async () => {
  function Editor() {
    const [definition, setDefinition] = useState<Record<string, unknown>>({ restrictions: { tools: ['unlisted'] } });
    return <TaskDetailFields definition={definition} choices={{ tools: ['read', 'read'] }}
      change={(key, value) => setDefinition(previous => ({ ...previous, [key]: value }))} />;
  }
  await act(async () => root.render(<Editor />));
  expect(field('Tool IDs').value).toBe('unlisted');
  await edit('Add from tool ids suggestions', 'read');
  expect(field('Tool IDs').value).toBe('unlisted\nread');
  expect(field('Add from tool ids suggestions')).toBeNull();
});

it('preserves fallback order and distinguishes an empty fallback list from an omitted one', async () => {
  await mount({ modelRef: 'primary', fallbackModelRefs: ['old'] });
  await edit('Fallback model references', 'new\nold');
  expect(draft().definition).toEqual({ modelRef: 'primary', fallbackModelRefs: ['new', 'old'] });
  await edit('Fallback model references', '');
  expect(draft().definition.fallbackModelRefs).toEqual([]);
  await click('Unset fallback model references');
  expect(draft().definition).toEqual({ modelRef: 'primary' });
});

it('invalidates a pending review even when the invalid integer does not change JSON', async () => {
  let invalidations = 0;
  await act(async () => root.render(<TaskDetailFields definition={{ limits: { maxRequests: 10 } }}
    change={() => { throw new Error('Invalid value applied'); }} invalidate={() => { invalidations++; }} />));
  await edit('Maximum model requests', '-');
  expect(invalidations).toBe(1);
  expect(field('Maximum model requests').checkValidity()).toBe(false);
});
