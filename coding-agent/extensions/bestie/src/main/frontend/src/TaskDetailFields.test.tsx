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
const add = async (label: string, value: string) => {
  await edit(label, value);
  await act(async () => field(label).dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })));
};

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
  await add('Allow read paths', 'src'); await add('Allow read paths', 'path,with,commas');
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
  await edit('Data policy ID', 'local'); await edit('Data policy revision', '42'); await add('Allowed model references', '$owner/model');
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

it('edits local stylesheet approvals only when reports are enabled and shares the advanced reports draft', async () => {
  const url = 'https://style.example/Report-A.css';
  const otherUrl = 'https://style.example/other.css';
  const other = { css: '#note { color: blue }', auto: true };
  await mount({ reports: { required: false, extra: true } });
  expect(field('New stylesheet URL')).toBeNull();
  await edit('Reports enabled', 'true');
  expect(container.textContent).toContain('Bestie never fetches it or runs scripts');
  expect(container.textContent).toContain('simple element, class, or ID selectors');
  expect(container.textContent).toContain('manual approval in the report view');
  await edit('New local CSS copy', 'p { color: black }');
  for (const invalid of ['http://style.example/a.css', 'https:///style.example/a.css', 'https://style.example/a.css?',
    'https://style.example/a.css#', 'https://example@style.example/a.css', 'https://@style.example/a.css', ` ${url}`]) {
    await edit('New stylesheet URL', invalid);
    expect(button('Add stylesheet').disabled).toBe(true);
  }
  await edit('reports JSON', JSON.stringify({ ...draft().definition.reports, stylesheets: { [otherUrl]: other } }));
  await edit('New stylesheet URL', otherUrl);
  expect(button('Add stylesheet').disabled).toBe(true);
  await edit('New stylesheet URL', url);
  await click('Add stylesheet');
  expect(draft().definition.reports.stylesheets[url]).toEqual({ css: 'p { color: black }', auto: false });
  const css = '.summary { color: navy }';
  await edit(`Local CSS copy for ${url}`, css);
  await act(async () => field(`Automatically approve for this task: ${url}`).click());
  const stylesheets = { [otherUrl]: other, [url]: { css, auto: true } };
  expect(draft()).toEqual({ envelopeExtra: true, definition: { reports: { enabled: true, required: false, extra: true, stylesheets } } });
  expect(JSON.parse(field('reports JSON').value).stylesheets).toEqual(stylesheets);
  await edit('Reports enabled', 'false');
  expect(field(`Local CSS copy for ${url}`)).toBeNull();
  expect(draft().definition.reports.stylesheets).toEqual(stylesheets);
  await edit('Reports enabled', 'true');
  await click(`Remove stylesheet ${url}`);
  await click(`Remove stylesheet ${otherUrl}`);
  expect(draft().definition.reports).toEqual({ enabled: true, required: false, extra: true });
});

it('caps structured stylesheet edits at eight entries and 4096 characters per local copy', async () => {
  const urls = Array.from({ length: 8 }, (_, i) => `https://style.example/${i}.css`);
  const initialCss = 'p{color:red}';
  await mount({ reports: { enabled: true, stylesheets: Object.fromEntries(urls.slice(0, 7).map(url => [url, { css: initialCss, auto: false }])) } });
  await edit('New stylesheet URL', urls[7]);
  expect(button('Add stylesheet').disabled).toBe(true);
  await edit('New local CSS copy', initialCss.padEnd(4097));
  expect(button('Add stylesheet').disabled).toBe(true);
  await edit('New local CSS copy', initialCss);
  await click('Add stylesheet');
  expect(button('Add stylesheet')).toBeUndefined();
  const label = `Local CSS copy for ${urls[7]}`;
  const css = initialCss.padEnd(4096);
  expect((field(label) as HTMLTextAreaElement).maxLength).toBe(4096);
  await edit(label, css);
  await edit(label, `${css} `);
  expect(draft().definition.reports.stylesheets[urls[7]].css).toBe(css);
  expect(Object.keys(draft().definition.reports.stylesheets)).toHaveLength(8);
  await click(`Remove stylesheet ${urls[0]}`);
  expect(field('New stylesheet URL')).not.toBeNull();
});

it('treats optional choices as suggestions without removing unlisted IDs', async () => {
  function Editor() {
    const [definition, setDefinition] = useState<Record<string, unknown>>({ restrictions: { tools: ['unlisted'] } });
    return <TaskDetailFields definition={definition} choices={{ tools: ['read', 'artifact_output', 'read'] }}
      change={(key, value) => setDefinition(previous => ({ ...previous, [key]: value }))} />;
  }
  await act(async () => root.render(<Editor />));
  expect(field('Tool IDs selected values').textContent).toContain('unlisted');
  await act(async () => field('Browse Tool IDs choices').click());
  const options = container.querySelectorAll<HTMLElement>('[role=option]');
  expect(options).toHaveLength(2);
  await act(async () => options[0].click());
  expect(field('Tool IDs selected values').textContent).toContain('read');
  await act(async () => container.querySelector<HTMLElement>('[role=option]')!.click());
  expect(field('Tool IDs selected values').textContent).toContain('artifact_output');
  expect(container.textContent).toContain('All choices already selected.');
});

it('preserves fallback order and distinguishes an empty fallback list from an omitted one', async () => {
  await mount({ modelRef: 'primary', fallbackModelRefs: ['old'] });
  await add('Fallback model references', 'new');
  await act(async () => field('Move new earlier in Fallback model references').click());
  expect(draft().definition).toEqual({ modelRef: 'primary', fallbackModelRefs: ['new', 'old'] });
  await act(async () => field('Remove new from Fallback model references').click());
  await act(async () => field('Remove old from Fallback model references').click());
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
