// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { SessionPauseStatus } from './SessionPauseStatus';

it('ticks from the server timestamps, including child waits, without expiring a pause locally', () => {
  vi.useFakeTimers();
  vi.setSystemTime(20_000);
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const host = document.createElement('div');
  const root = createRoot(host);
  const limit = { message: 'Provider learned limit: 2' };
  try {
    act(() => root.render(<SessionPauseStatus pauses={{ limit, waits: [
      { message: 'Provider is throttling', since: 17_000, durationMs: 5_000 },
      { subagentId: 'child', subagentName: 'Researcher', message: 'Waiting for first output from Provider', since: 19_000, durationMs: 0 },
    ] }} />));
    expect(host.textContent).toContain('Provider is throttling · 3s elapsed · 2s remaining');
    expect(host.textContent).toContain('Researcher: Waiting for first output from Provider · 1s elapsed');
    act(() => { vi.advanceTimersByTime(4_000); });
    expect(host.textContent).toContain('Provider is throttling · 7s elapsed · 0s remaining');
    act(() => root.render(<SessionPauseStatus pauses={{ limit, waits: [] }} />));
    expect(host.textContent).toBe(limit.message);
    expect(vi.getTimerCount()).toBe(0);
  } finally {
    act(() => root.unmount());
    vi.useRealTimers();
    vi.unstubAllGlobals();
  }
});
