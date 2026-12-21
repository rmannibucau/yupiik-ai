import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { definitionCatalogs } from './ConfigurationDefinitions';
import { RoutedConfiguration, configurationCatalogPath } from './RoutedConfiguration';

let container: HTMLDivElement;
let root: Root;
let calls: string[];
const [agents, projects, policies] = definitionCatalogs;
const capability = 'b'.repeat(43);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
  calls = [];
  vi.stubGlobal('fetch', vi.fn(async (url: URL, init: RequestInit) => {
    calls.push(url.pathname);
    expect(url.search + url.hash).toBe('');
    expect(new Headers(init.headers).get('authorization')).toBe(`Bearer ${capability}`);
    expect(init.method).toBe('GET');
    return Response.json({ revision: 'r1', baseWritable: false, basePath: '/private/base.json', overlayPath: '/private/overlay.json',
      base: { agents: [{ name: 'analyst %2F', prompt: 'Shared instructions' }, { name: 'other', prompt: 'Different instructions' }] },
      overlay: { bestie: { projects: { 'sample-project': { root: '/example/project' } }, executionPolicies: { 'safe-policy': {} } } } });
  }));
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); vi.unstubAllGlobals(); });

function HistoryControls() {
  const location = useLocation();
  const navigate = useNavigate();
  return <><output>{location.pathname + location.search + location.hash}</output>
    <button onClick={() => void navigate(-1)}>Browser Back</button><button onClick={() => void navigate(1)}>Browser Forward</button></>;
}
async function open(entry: string) {
  await act(async () => root.render(<MemoryRouter initialEntries={[entry]}><HistoryControls /><Routes>
    {definitionCatalogs.map(catalog => <Route key={catalog.path} path={`${configurationCatalogPath(catalog)}/*`}
      element={<RoutedConfiguration catalog={catalog} capability={capability} onAccessLost={vi.fn()} />} />)}
  </Routes></MemoryRouter>));
}
const button = (label: string) => [...container.querySelectorAll('button')].find(item => (item.getAttribute('aria-label') ?? item.textContent) === label)!;
const click = async (label: string) => act(async () => { expect(button(label)).toBeDefined(); button(label).click(); });
const url = () => container.querySelector('output')!.textContent;
const search = () => container.querySelector<HTMLInputElement>('input[type=search]')!;
async function filter(value: string) {
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search(), value);
    search().dispatchEvent(new Event('input', { bubbles: true }));
  });
}

it('routes the configuration layer, filter, and encoded agent ID and restores list state with Back', async () => {
  const base = configurationCatalogPath(agents);
  await open(base);
  await click('View shared defaults');
  expect(url()).toBe(`${base}#layer=base`);
  const reads = calls.length;
  await filter('analyst %');
  expect(url()).toBe(`${base}#layer=base&q=analyst+%25`);
  expect(calls).toHaveLength(reads);
  expect(button('View other')).toBeUndefined();
  await click('View analyst %2F');
  expect(url()).toBe(`${base}/analyst%20%252F#layer=base&q=analyst+%25`);
  expect(container.querySelector('textarea')?.value).toBe('Shared instructions');
  await click('Browser Back');
  expect(search().value).toBe('analyst %');
  expect(container.querySelector('select')?.value).toBe('base');
  await click('Browser Forward');
  await click('Close definition');
  expect(url()).toBe(`${base}#layer=base&q=analyst+%25`);
  await click('Browser Back');
  expect(url()).toBe(base);
  expect(calls.every(path => path === '/api/bestie/configuration')).toBe(true);
});

it.each([[projects, 'sample-project', 'project'], [policies, 'safe-policy', 'execution policy']] as const)
('opens a direct catalog definition and can return to its list', async (catalog, id, noun) => {
  const base = configurationCatalogPath(catalog);
  await open(`${base}/${id}`);
  expect(container.querySelector('h2')?.textContent).toBe(`Edit ${noun}`);
  expect(container.querySelector('section code')?.textContent).toBe(id);
  await click('Cancel edit');
  expect(url()).toBe(base);
  expect(button(`Edit ${id}`)).toBeDefined();
});

it('does not turn a missing bookmarked definition into a create form', async () => {
  const base = configurationCatalogPath(projects);
  await open(`${base}/missing-project`);
  expect(container.textContent).toContain('No matching definition in this file.');
  expect(container.querySelector('form')).toBeNull();
  await click('Close definition');
  expect(url()).toBe(base);
});
