// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { expect, it, vi } from 'vitest';
import { App } from './App';
import { call } from './api/rpc';

vi.mock('./api/rpc', () => ({ call: vi.fn() }));
vi.mock('./pages/ChatPage', () => ({ ChatPage: () => null }));

it('shares the activity poll across Sessions and background tabs, but not an SSE-only view', async () => {
  vi.useFakeTimers();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const host = document.createElement('div');
  const root = createRoot(host);
  let hidden = false;
  const visibility = vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
  const sessions = ['first', 'second', 'third', 'fourth'].map(id => ({ id, title: id, sizeBytes: 1, modifiedAt: 1 }));
  let activity = [
    { id: 'first', state: 'WORKING', message: 'Running tools' },
    { id: 'second', state: 'APPROVAL', message: 'Approve a tool' },
    { id: 'third', state: 'QUESTION', message: 'Pick an option' },
    { id: 'fourth', state: 'WAITING', message: 'Waiting for a slot on Provider' },
  ];
  vi.mocked(call).mockImplementation(async method => {
    switch (method) {
      case 'sessions.list': return sessions;
      case 'sessions.activity': return activity;
      case 'sessions.restore': return [];
      default: return {};
    }
  });
  const polls = () => vi.mocked(call).mock.calls.filter(([method]) => method === 'sessions.activity');
  const tabs = () => host.querySelector('[aria-label="Open sessions"]')!;
  const click = async (target: HTMLElement) => { await act(async () => { target.click(); }); };
  try {
    await act(async () => root.render(<MemoryRouter initialEntries={['/session/first']}><App /></MemoryRouter>));
    expect(tabs().textContent).toContain('first');
    expect(polls()).toEqual([]);

    await click(host.querySelector<HTMLElement>('[title="Sessions"]')!);
    await click([...host.querySelectorAll<HTMLElement>('.absolute div')].find(element => element.textContent === 'Sessions')!);
    expect(polls()).toEqual([['sessions.activity', {}]]);
    for (const [label, { message }] of ['Working', 'Approval needed', 'Question pending', 'Waiting'].map((label, index) => [label, activity[index]] as const)) {
      expect(host.querySelector('[role="listbox"]')?.textContent).toContain(`${label}: ${message}`);
    }

    await click([...host.querySelectorAll<HTMLElement>('[role="option"]')].find(row => row.textContent?.includes('second'))!);
    expect(tabs().querySelector('[title="first"]')?.textContent).toContain('Working');
    expect(tabs().querySelector('[title="second"]')?.textContent).not.toContain('Approval needed');
    expect(polls()).toHaveLength(1);

    hidden = true;
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    await act(async () => { await vi.advanceTimersByTimeAsync(15_000); });
    expect(polls()).toHaveLength(1);
    hidden = false;
    activity = [{ id: 'first', state: 'QUESTION', message: 'Pick an option' }];
    await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
    expect(polls()).toHaveLength(2);
    expect(tabs().querySelector('[title="Question pending: Pick an option"]')?.textContent).toBe('Question pending');

    activity = [];
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000); });
    expect(polls()).toHaveLength(3);
    expect(tabs().textContent).not.toContain('Question pending');
    await click(tabs().querySelector<HTMLElement>('[title="second"] button')!);
    await act(async () => { await vi.advanceTimersByTimeAsync(15_000); });
    expect(polls()).toHaveLength(3);
  } finally {
    act(() => root.unmount());
    visibility.mockRestore();
    vi.useRealTimers();
    vi.unstubAllGlobals();
  }
});
