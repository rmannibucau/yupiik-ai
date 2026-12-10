// @vitest-environment happy-dom
import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { App } from './App';
import { contributionPages } from './uiContributions';
import { SnapshotPage } from './pages/SnapshotPage';
import { call } from './api/rpc';

vi.mock('./api/rpc', () => ({ call: vi.fn(async () => []) }));
vi.mock('./pages/ChatPage', () => ({ ChatPage: () => <div>Chat</div> }));
vi.mock('./pages/SessionsPage', () => ({ SessionsPage: () => <div>Sessions</div> }));
vi.mock('./pages/MemoryPage', () => ({ MemoryPage: () => <div>Memory</div> }));
vi.mock('./pages/CodeGraphPage', () => ({ CodeGraphPage: () => <div>Graph</div> }));
vi.mock('./pages/McpPage', () => ({ McpPage: () => <div>MCP</div> }));
vi.mock('./pages/ToolsPage', () => ({ ToolsPage: () => <div>Tools</div> }));
let host: HTMLDivElement;
let root: Root;
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.mocked(call).mockClear();
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
});
afterEach(() => {
  act(() => root.unmount()); host.remove(); vi.useRealTimers(); vi.unstubAllGlobals();
});

it('contributes branding, navigation and nested routes without replacing the chat app', async () => {
  const activity = vi.fn(() => <div>Real snapshot adapter</div>);
  const tasks = vi.fn(() => <div>Task editor adapter</div>);
  await act(async () => root.render(<MemoryRouter initialEntries={['/manage/activity/detail']}>
    <App contribution={{ title: 'Companion', pages: [
      { id: 'activity', label: 'Activity', component: activity },
      { id: 'tasks', label: 'Tasks', component: tasks },
    ] }} />
  </MemoryRouter>));
  expect(document.title).toBe('Companion');
  expect(host.textContent).toContain('Real snapshot adapter');
  expect(tasks).not.toHaveBeenCalled();
  await act(async () => (host.querySelector('[title="Sessions"]') as HTMLElement).click());
  expect(host.textContent).toContain('Activity');
  expect(host.textContent).toContain('Tasks');
  expect(host.textContent).toContain('Memory');
  const taskLink = [...host.querySelectorAll('div')].find(el => el.textContent === 'Tasks')!;
  await act(async () => taskLink.click());
  expect(host.textContent).toContain('Task editor adapter');
  expect(vi.mocked(call).mock.calls.map(args => args[0])).toEqual(['web.config', 'sessions.restore']);
});

it('ordinary composition has no product pages and validates contribution collisions', async () => {
  await act(async () => root.render(<MemoryRouter><App /></MemoryRouter>));
  expect(host.textContent).not.toContain('Companion');
  expect(contributionPages()).toEqual([]);
  const page = { id: 'activity', label: 'Activity', component: () => null };
  expect(() => contributionPages({ title: 'Companion', pages: [page, page] })).toThrow();
  expect(() => contributionPages({ title: 'Companion', pages: [{ ...page, id: '../escape' }] })).toThrow();
});

it('refreshes serially, retains stale data on failure, and aborts on unmount', async () => {
  vi.useFakeTimers();
  let resolve!: (value: string) => void;
  let signal!: AbortSignal;
  const load = vi.fn((input: AbortSignal) => {
    signal = input;
    return new Promise<string>(done => { resolve = done; });
  });
  await act(async () => root.render(<SnapshotPage title="Activity" load={load}>{data => <p>{data}</p>}</SnapshotPage>));
  await act(async () => { await vi.advanceTimersByTimeAsync(10000); });
  expect(load).toHaveBeenCalledTimes(1);
  await act(async () => resolve('revision 7: coordinator offline; storage unknown'));
  expect(host.textContent).toContain('revision 7');
  load.mockRejectedValueOnce(new Error('offline'));
  await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('stale');
  expect(host.textContent).toContain('revision 7');
  act(() => root.unmount());
  expect(signal.aborted).toBe(true);
  root = createRoot(host);
  await act(async () => { await vi.advanceTimersByTimeAsync(10000); });
  expect(load).toHaveBeenCalledTimes(2);
});

it('manual refresh aborts the old request and ignores its late result', async () => {
  const pending: { signal: AbortSignal; resolve: (value: string) => void }[] = [];
  const load = vi.fn((signal: AbortSignal) => new Promise<string>(resolve => {
    pending.push({ signal, resolve });
  }));
  await act(async () => root.render(<SnapshotPage title="Activity" load={load}>{data => <p>{data}</p>}</SnapshotPage>));
  await act(async () => (host.querySelector('button') as HTMLElement).click());
  expect(pending).toHaveLength(2);
  expect(pending[0].signal.aborted).toBe(true);
  await act(async () => pending[1].resolve('revision 8'));
  await act(async () => pending[0].resolve('revision 7'));
  expect(host.textContent).toContain('revision 8');
  expect(host.textContent).not.toContain('revision 7');
});

it.each([0, 999, 60001, NaN, Infinity])('rejects an unbounded snapshot refresh interval: %s', refreshMillis => {
  const load = vi.fn();
  expect(() => SnapshotPage({ title: 'Activity', load, refreshMillis, children: () => null })).toThrow(
    'Snapshot refresh interval must be between 1 and 60 seconds',
  );
  expect(load).not.toHaveBeenCalled();
});
