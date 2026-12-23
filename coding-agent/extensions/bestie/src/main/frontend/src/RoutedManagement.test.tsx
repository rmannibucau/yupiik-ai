import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { RoutedManagement } from './RoutedManagement';
import { pages, type Row } from './management';

let container: HTMLDivElement;
let root: Root;
let calls: string[];
let observed: (path: string) => Row[];
const row = (id: string, fields: Row['fields'] = {}): Row => ({ id, title: id, fields, actions: [], revision: '2' });

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
  calls = [];
  observed = () => [];
  configureWebTransport(async (input, init) => {
    const path = String(input).replace('/api/bestie/', '');
    calls.push(path);
    expect(init?.method ?? 'GET').toBe('GET');
    if (path === 'reports/monthly/preview') { return Response.json({ html: '<p>Report</p>', expiresAt: Date.now() + 60_000 }); }
    return Response.json({ page: path.split('/')[0], status: 'available', revision: '1', message: '', actions: [], rows: observed(path) });
  });
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureWebTransport(); vi.unstubAllGlobals(); });

function HistoryControls() {
  const location = useLocation();
  const navigate = useNavigate();
  return <><output>{location.pathname + location.search + location.hash}</output>
    <button onClick={() => void navigate(-1)}>Browser Back</button><button onClick={() => void navigate(1)}>Browser Forward</button></>;
}
async function open(entry: string) {
  await act(async () => root.render(<MemoryRouter initialEntries={[entry]}><HistoryControls /><Routes>
    {pages.map(page => <Route key={page} path={`/manage/${page}/*`} element={<RoutedManagement page={page} onConfigurationLost={vi.fn()} />} />)}
  </Routes></MemoryRouter>));
}
const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label)!;
const click = async (label: string) => act(async () => { expect(button(label)).toBeDefined(); button(label).click(); });
const url = () => container.querySelector('output')!.textContent;
const titles = () => [...container.querySelectorAll('article h2')].map(heading => heading.textContent);
async function input(field: HTMLInputElement, value: string) {
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
}

it.each([
  ['tasks', 'Inspect task'], ['automations', 'Inspect automation'], ['knowledge', 'Inspect knowledge details'],
  ['runs', 'Inspect run'], ['reports', 'Inspect report sample'],
])('routes same-page %s inspection and restores its filtered list with Back', async (page, label) => {
  observed = path => path.includes('/') ? [row('sample')] : [row('sample'), row('other')];
  await open(`/manage/${page}#q=sample`);
  await click(label);
  expect(url()).toBe(`/manage/${page}/sample`);
  expect(calls.at(-1)).toBe(`${page}/sample`);
  expect(titles()).toEqual(['sample']);
  await click('Browser Back');
  expect(url()).toBe(`/manage/${page}#q=sample`);
  expect(container.querySelector<HTMLInputElement>(page === 'runs' ? '[aria-label="Search Runs"]'
    : '[aria-label="Search this bounded projection"]')!.value).toBe('sample');
  await click('Browser Forward');
  await click('Back to complete bounded list');
  expect(url()).toBe(`/manage/${page}#q=sample`);
});

it('opens a direct run, follows diagnostics to the exact run, and filters without another read', async () => {
  observed = path => path === 'runs/run-1' ? [row('run-1', { taskId: 'task-1' })] : [row('start'), row('finish')];
  await open('/manage/runs/run-1');
  expect(calls).toEqual(['runs/run-1']);
  await click('Inspect run diagnostics');
  expect(url()).toBe('/manage/diagnostics/run-1');
  expect(calls).toEqual(['runs/run-1', 'diagnostics/run-1']);
  await input(container.querySelector<HTMLInputElement>('[aria-describedby="bestie-diagnostic-filter-help"]')!, 'finish');
  expect(url()).toBe('/manage/diagnostics/run-1#q=finish');
  expect(titles()).toEqual(['finish']);
  expect(calls).toHaveLength(2);
  await click('Browser Back');
  expect(url()).toBe('/manage/runs/run-1');
  await click('Inspect referenced task');
  expect(url()).toBe('/manage/tasks/task-1');
  expect(calls.at(-1)).toBe('tasks/task-1');
});

it('restores inbox filters from a direct fragment and keeps filter state out of API calls', async () => {
  observed = () => [row('needs help', { unread: true, needsAttention: true }), row('quiet', { unread: true, needsAttention: false })];
  await open('/manage/inbox#q=needs+help&unread=1');
  expect(titles()).toEqual(['needs help']);
  const attention = [...container.querySelectorAll('label')].find(label => label.textContent === 'Needs attention only')!.querySelector('input')!;
  await act(async () => attention.click());
  expect(url()).toBe('/manage/inbox#q=needs+help&unread=1&attention=1');
  await click('Browser Back');
  expect(attention.checked).toBe(false);
  await input(container.querySelector<HTMLInputElement>('input[aria-label="Search this bounded projection"]')!, 'quiet');
  expect(titles()).toEqual(['quiet']);
  expect(url()).toBe('/manage/inbox#q=quiet&unread=1');
  expect(calls).toEqual(['inbox']);
});

it('loads and replaces report preview on a direct bookmark, and supports Back after reopening', async () => {
  observed = () => [row('monthly', { status: 'published', expiresAt: Date.now() + 60_000 })];
  await open('/manage/reports/monthly#preview=1');
  expect(container.querySelector('dialog')).not.toBeNull();
  expect(calls).toContain('reports/monthly/preview');
  await click('Close report preview');
  expect(url()).toBe('/manage/reports/monthly');
  await click('Preview report');
  expect(url()).toBe('/manage/reports/monthly#preview=1');
  await click('Browser Back');
  expect(container.querySelector('dialog')).toBeNull();
  expect(url()).toBe('/manage/reports/monthly');
});

it('recovers a malformed detail URL without requesting its target', async () => {
  await open('/manage/tasks/bad%2Ftarget#q=keep');
  expect(url()).toBe('/manage/tasks#q=keep');
  expect(calls).toEqual(['tasks']);
});

it.each([
  ['diagnostics', 'Run ID', 'Load diagnostics'], ['custom-tools', 'Execution policy identity', 'Load policy tools'],
])('uses an explicit lookup to navigate to a %s target', async (page, label, action) => {
  await open(`/manage/${page}`);
  const field = [...container.querySelectorAll('label')].find(item => item.textContent === label)!.querySelector('input')!;
  await input(field, 'candidate');
  expect(calls).toEqual([page]);
  await click(action);
  expect(url()).toBe(`/manage/${page}/candidate`);
  expect(calls).toEqual([page, `${page}/candidate`]);
  await click('Browser Back');
  expect(url()).toBe(`/manage/${page}`);
});
