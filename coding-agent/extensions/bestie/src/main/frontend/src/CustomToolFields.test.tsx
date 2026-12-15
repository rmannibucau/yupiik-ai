import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementForm } from './ManagementForm';

let container: HTMLDivElement;
let root: Root;
function Draft({ initial = '{"definition":{"executionPolicy":"reviewed"}}' }: { initial?: string }) {
  const [text, setText] = useState(initial);
  return <ManagementForm page="tasks" action="SAVE" text={text} setText={setText} />;
}
const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label)!;
const click = async (label: string) => { await act(async () => { button(label).click(); }); };
const input = async (label: string, value: string) => { await act(async () => {
  const element = container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(element, value);
  element.dispatchEvent(new Event('input', { bubbles: true }));
}); };
const draft = () => JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value);
const row = (name = 'query', enabled = true) => ({ id: name, fields: {
  name, description: '<script>metadata</script>', readonly: true, enabled, trust: `custom:${name}`,
  binary: '/private/binary', environment: { TOKEN: 'private-value' },
} });
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); });

it('discovers only on explicit policy read and adds an exact name without trust or private metadata', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    return Response.json({ status: 'available', rows: [row()] });
  }) as typeof fetch);
  await act(async () => root.render(<Draft initial={'{"definition":{"executionPolicy":"reviewed","restrictions":{"tools":["read_file"],"environment":{"TOKEN":"${secrets.TOKEN}"}},"limits":{"maxRequests":2}}}'} />));
  expect(calls).toEqual([]);
  await click('Refresh custom tool choices');
  expect(calls).toEqual(['GET /api/bestie/custom-tools/reviewed']);
  expect(container.textContent).toContain('custom:query');
  expect(container.textContent).toContain('readonly; enabled');
  expect(container.querySelector('script')).toBeNull();
  expect(container.textContent).not.toContain('/private/binary');
  expect(container.textContent).not.toContain('private-value');
  await click('Add custom tool query to draft');
  expect(draft()).toEqual({ definition: { executionPolicy: 'reviewed', restrictions: {
    tools: ['read_file', 'query'], environment: { TOKEN: '${secrets.TOKEN}' },
  }, limits: { maxRequests: 2 } } });
  expect(button('Add custom tool query to draft').disabled).toBe(true);
  expect(calls).toHaveLength(1);
});

it.each(['disabled', 'unavailable'])('does not select a %s tool observation', async status => {
  configureWebTransport((async () => Response.json({ status, rows: [row()] })) as typeof fetch);
  await act(async () => root.render(<Draft />));
  await click('Refresh custom tool choices');
  const add = button('Add custom tool query to draft');
  if (status === 'disabled') { expect(add.disabled).toBe(true); }
  else { expect(add).toBeUndefined(); }
  expect(draft().definition.restrictions).toBeUndefined();
});

it('clears choices on policy changes and ignores late responses for an old policy', async () => {
  let finish: (value: Response) => void = () => {};
  configureWebTransport((() => new Promise<Response>(resolve => { finish = resolve; })) as typeof fetch);
  await act(async () => root.render(<Draft />));
  await click('Refresh custom tool choices');
  await input('Existing execution policy', 'other');
  await act(async () => { finish(Response.json({ status: 'available', rows: [row()] })); });
  expect(button('Add custom tool query to draft')).toBeUndefined();
  expect(draft().definition.executionPolicy).toBe('other');
});

it('requires a policy and preserves unsupported advanced tool data instead of overwriting it', async () => {
  await act(async () => root.render(<Draft initial="{}" />));
  expect(button('Refresh custom tool choices').disabled).toBe(true);
  configureWebTransport((async () => Response.json({ status: 'available', rows: [row()] })) as typeof fetch);
  await act(async () => root.render(<Draft key="invalid" initial={'{"definition":{"executionPolicy":"reviewed","restrictions":{"tools":{"unsupported":true}}}}'} />));
  await click('Refresh custom tool choices');
  expect(button('Add custom tool query to draft').disabled).toBe(true);
  expect(draft().definition.restrictions.tools).toEqual({ unsupported: true });
});

it('rejects malformed or mismatched trust metadata and disabled entries', async () => {
  configureWebTransport((async () => Response.json({ status: 'available', rows: [
    row('off', false), { ...row('wrong'), fields: { ...row('wrong').fields, trust: 'custom:other' } }, row('../unsafe'),
  ] })) as typeof fetch);
  await act(async () => root.render(<Draft />));
  await click('Refresh custom tool choices');
  expect(button('Add custom tool off to draft').disabled).toBe(true);
  expect(button('Add custom tool wrong to draft')).toBeUndefined();
  expect(container.textContent).not.toContain('../unsafe');
});
