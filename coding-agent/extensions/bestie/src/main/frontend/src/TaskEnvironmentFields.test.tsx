import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementForm } from './ManagementForm';

let container: HTMLDivElement;
let root: Root;
function Draft({ initial = '{}' }: { initial?: string }) {
  const [text, setText] = useState(initial);
  return <ManagementForm page="tasks" action="SAVE" text={text} setText={setText} />;
}
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(item => item.textContent === label)!;
  expect(button).toBeDefined(); button.click();
}); };
const input = async (label: string, value: string) => { await act(async () => {
  const element = container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(element, value);
  element.dispatchEvent(new Event('input', { bubbles: true }));
}); };
const draft = () => JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value);
const browseButton = () => container.querySelector<HTMLButtonElement>('[aria-label="Browse Secret reference choices"]');
const browse = () => act(async () => browseButton()!.click());
const options = () => [...container.querySelectorAll<HTMLElement>('[aria-label="Secret reference choices"] [role="option"]')];
const suggestions = () => options().map(item => item.textContent);
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); });

it('loads names only on explicit request and preserves unrelated restrictions in the draft', async () => {
  const calls: string[] = [];
  configureWebTransport((async (url, init) => {
    calls.push(`${init?.method ?? 'GET'} ${url}`);
    expect(url).toBe('/api/bestie/secrets/names');
    return Response.json({ status: 'available', revision: 'catalog-7', rows: [
      { id: 'TOKEN', fields: { preview: 'ignored-preview' } }, { id: 'TOKEN' }, { id: 'bad.name' }, { id: 'ALPHA' },
    ] });
  }) as typeof fetch);
  await act(async () => root.render(<Draft initial={'{"definition":{"restrictions":{"tools":["bash"]},"continuation":{"maxInvocations":2}}}'} />));
  expect(calls).toHaveLength(0);
  expect(browseButton()).toBeNull();
  await click('Refresh secret name suggestions');
  expect(calls).toEqual(['GET /api/bestie/secrets/names']);
  await input('Environment variable', 'GH_TOKEN'); await browse();
  expect(suggestions()).toEqual(['${secrets.ALPHA}', '${secrets.TOKEN}']);
  await act(async () => options()[1].click());
  expect(draft().definition.restrictions).toEqual({ tools: ['bash'] });
  expect(container.textContent).not.toContain('ignored-preview');
  await click('Add environment reference to draft');
  expect(draft()).toEqual({ definition: { restrictions: { tools: ['bash'], environment: { GH_TOKEN: '${secrets.TOKEN}' } }, continuation: { maxInvocations: 2 } } });
  expect(calls).toHaveLength(1); // No mutation or unlock, including on draft edits.
  await click('Remove environment GH_TOKEN');
  expect(draft().definition.restrictions).toEqual({ tools: ['bash'], environment: {} });
});

it.each(['locked', 'unavailable'])('clears stale suggestions when %s metadata replaces a previous observation, without unlocking', async status => {
  let calls = 0;
  configureWebTransport((async (url, init) => {
    expect(url).toBe('/api/bestie/secrets/names'); expect(init?.method ?? 'GET').toBe('GET');
    return Response.json(++calls === 1
      ? { status: 'available', revision: '1', rows: [{ id: 'TOKEN' }] }
      : { status, revision: status, rows: [] });
  }) as typeof fetch);
  await act(async () => root.render(<Draft />));
  await click('Refresh secret name suggestions'); await browse(); expect(suggestions()).toEqual(['${secrets.TOKEN}']);
  await act(async () => options()[0].click());
  await click('Refresh secret name suggestions'); await browse(); expect(suggestions()).toEqual([]);
  expect(container.textContent).toContain('Choices unavailable');
  expect(container.querySelector<HTMLInputElement>('input[aria-label="Secret reference"]')!.value).toBe('${secrets.TOKEN}');
  expect(container.textContent).toContain('this form never unlocks'); expect(calls).toBe(2);
});

it.each(['prefix ${secrets.TOKEN}', '${secrets.TOKEN} suffix', '${secrets.bad.name}', 'literal-value'])('refuses non-whole or malformed reference %s', async expression => {
  await act(async () => root.render(<Draft />));
  await input('Environment variable', 'TOKEN'); await input('Secret reference', expression);
  const add = [...container.querySelectorAll('button')].find(item => item.textContent === 'Add environment reference to draft')!;
  expect(add.disabled).toBe(true); await click('Add environment reference to draft'); expect(draft()).toEqual({});
});

it('does not silently replace invalid advanced input or duplicate an existing environment destination', async () => {
  await act(async () => root.render(<Draft initial={'{"definition":{"restrictions":{"environment":{"TOKEN":"literal-unsupported"}}}}'} />));
  expect(container.querySelector('[role="alert"]')).not.toBeNull();
  await input('Environment variable', 'TOKEN'); await input('Secret reference', '${secrets.TOKEN}');
  await click('Add environment reference to draft');
  expect(draft().definition.restrictions.environment).toEqual({ TOKEN: 'literal-unsupported' });
  await act(async () => root.render(<Draft key="valid" initial={'{"definition":{"restrictions":{"environment":{"TOKEN":"${secrets.TOKEN}"}}}}'} />));
  await input('Environment variable', 'TOKEN'); await input('Secret reference', '${secrets.OTHER}');
  expect([...container.querySelectorAll('button')].find(item => item.textContent === 'Add environment reference to draft')!.disabled).toBe(true);
});
