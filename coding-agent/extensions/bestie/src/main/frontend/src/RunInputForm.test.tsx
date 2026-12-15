import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ManagementForm } from './ManagementForm';

const rowFields = { inputs: {
  branch: { type: 'string', required: true, maxBytes: 32 },
  retries: { type: 'integer', minimum: -5, maximum: 10 },
  publish: { type: 'boolean', defaultValue: { type: 'boolean', booleanValue: true } },
  future: { type: 'unknown' },
} };

let container: HTMLDivElement;
let root: Root;
const changed = vi.fn();
function Draft({ fields, initial }: { fields?: Record<string, unknown>; initial: string }) {
  const [text, setText] = useState(initial);
  return <ManagementForm page="tasks" action="RUN" text={text} rowFields={fields} setText={value => { changed(value); setText(value); }} />;
}
const mount = (fields?: Record<string, unknown>, initial = '{"values":{}}') => act(async () => root.render(<Draft fields={fields} initial={initial} />));
const field = <T extends HTMLElement>(name: string) => container.querySelector<T>(`[aria-label="${name}"]`)!;
const json = () => field<HTMLTextAreaElement>('JSON input');
const draft = () => JSON.parse(json().value);
const change = (node: HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement, value: string) => act(async () => {
  Object.getOwnPropertyDescriptor(Object.getPrototypeOf(node), 'value')!.set!.call(node, value);
  node.dispatchEvent(new Event(node instanceof HTMLSelectElement ? 'change' : 'input', { bubbles: true }));
});
const click = (label: string) => act(async () => [...container.querySelectorAll('button')].find(button => button.textContent === label)!.click());

beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
  changed.mockClear();
});
afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
});

it('writes typed literals and distinguishes unset, empty string, zero, and false', async () => {
  await mount(rowFields);
  expect(json().closest('details')?.open).toBe(false);
  expect(draft()).toEqual({ values: {} });
  expect(changed).not.toHaveBeenCalled();
  expect(container.textContent).toContain('Required. Maximum 32 UTF-8 bytes.');
  expect(container.textContent).toContain('A task default is configured.');
  expect(container.textContent).toContain('future: unsupported declaration');
  await change(field<HTMLTextAreaElement>('branch'), '  literal\n${branch}  ');
  expect(draft().values.branch).toEqual({ type: 'string', stringValue: '  literal\n${branch}  ' });
  await change(field<HTMLInputElement>('retries'), '0');
  await change(field<HTMLSelectElement>('publish'), 'false');
  await change(field<HTMLTextAreaElement>('branch'), '');
  expect(draft()).toEqual({ values: {
    branch: { type: 'string', stringValue: '' }, retries: { type: 'integer', integerValue: 0 }, publish: { type: 'boolean', booleanValue: false },
  } });
  await click('Unset branch');
  await change(field<HTMLInputElement>('retries'), '');
  await change(field<HTMLSelectElement>('publish'), '');
  expect(draft()).toEqual({ values: {} });
  await click('Set branch to empty string');
  expect(draft().values.branch.stringValue).toBe('');
});

it('reflects Advanced JSON edits and preserves unrelated or unsupported values on a structured edit', async () => {
  await mount(rowFields);
  const next = { extension: { tag: 'keep' }, values: {
    retries: { type: 'integer', integerValue: -2 },
    branch: { type: 'unknown', payload: 1 },
    extra: { type: 'string', stringValue: 'keep' },
    publish: { type: 'boolean', booleanValue: true },
  } };
  await change(json(), JSON.stringify(next));
  expect(field<HTMLInputElement>('retries').value).toBe('-2');
  expect(field<HTMLSelectElement>('publish').value).toBe('true');
  expect(field('branch')).toBeNull();
  await change(field<HTMLInputElement>('retries'), '-3');
  expect(draft()).toEqual({ ...next, values: { ...next.values, retries: { type: 'integer', integerValue: -3 } } });
});

it('keeps invalid integer edits visible and blocks submission until corrected', async () => {
  await mount(rowFields, '{"values":{"retries":{"type":"integer","integerValue":2}}}');
  const retries = field<HTMLInputElement>('retries');
  for (const invalid of ['-', '1.5', '9007199254740993']) {
    await change(retries, invalid);
    expect(retries.value).toBe(invalid);
    expect(retries.checkValidity()).toBe(false);
    expect(draft().values.retries.integerValue).toBe(2);
  }
  expect(changed).toHaveBeenCalledWith(json().value); // Invalidate consent without changing the payload.
  await change(field<HTMLSelectElement>('publish'), 'true');
  expect(retries.checkValidity()).toBe(false);
  await change(retries, '-1');
  expect(retries.checkValidity()).toBe(true);
  expect(draft().values.retries.integerValue).toBe(-1);
});

it.each(['{ broken', '{"values":[]}', '{"values":{"retries":{"type":"integer","integerValue":9007199254740993}}}'])(
  'retains a draft that cannot be edited safely: %s', async initial => {
    await mount(rowFields, initial);
    expect(json().closest('details')?.open).toBe(true);
    expect(json().value).toBe(initial);
    expect(field('branch')).toBeNull();
    await change(json(), '{"values":{}}');
    expect(field('branch')).not.toBeNull();
  },
);

it.each([[undefined, 'Input declarations are unavailable.'], [{ inputs: {} }, 'This task declares no inputs.']] as const)(
  'retains Advanced JSON without usable declarations', async (fields, message) => {
    await mount(fields);
    expect(container.textContent).toContain(message);
    await change(json(), '{"values":{"branch":{"type":"string","stringValue":"literal"}}}');
    expect(draft().values.branch.stringValue).toBe('literal');
  },
);
