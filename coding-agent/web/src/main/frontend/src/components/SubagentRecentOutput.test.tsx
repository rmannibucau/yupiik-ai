// @vitest-environment happy-dom
import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { SubagentRecentOutput } from './SubagentRecentOutput';
import { activeRecentOutput, reconcileSlots, rotateSlots, rollingTranscript, ACTIVITY_LINE_CHARS, SubagentActivityBuffer } from '../api/subagentActivity';
import { TAIL_LIMIT } from '../api/useSessionStream';
import { eventsToBlocks } from '../api/eventLog';
import type { WebEvent } from '../api/useSessionStream';

const event = (id: string, type = 'subagent-started', message = '', data: Record<string, unknown> = {}): WebEvent =>
  ({ sessionId: 'parent', subagentId: id, subagentName: `Worker ${id}`, type, message, data });
let host: HTMLDivElement;
let root: Root;
let events: WebEvent[];
function render(count = 2) { act(() => root.render(<SubagentRecentOutput events={events} visibleAgents={count} />)); }
const ids = () => [...host.querySelectorAll('article')].map(element => element.getAttribute('data-agent-id'));
function click(label: string) {
  const button = [...host.querySelectorAll('button')].find(element => element.textContent === label)!;
  act(() => button.click());
}
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true); vi.useFakeTimers();
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
  events = Array.from({ length: 12 }, (_, index) => event(String(index)));
});
afterEach(() => { act(() => root.unmount()); host.remove(); vi.useRealTimers(); vi.unstubAllGlobals(); });

describe('active-only recent subagent output', () => {
  it.each(['fallback', 'live'])('hides reasoning without losing bounded normal output or thoughts (%s)', source => {
    events = [event('a'), event('a', 'text-delta', 'normal'), event('a', 'thinking-delta', 'private')];
    const buffer = new SubagentActivityBuffer();
    events.forEach(entry => buffer.accept(entry));
    const paint = (showThinking?: boolean) => act(() => root.render(<SubagentRecentOutput events={events}
      activityAgents={source === 'live' ? buffer.snapshot() : undefined} visibleAgents={2} showThinking={showThinking} />));
    paint(); expect(host.querySelector('pre')!.textContent).toBe('normal\nprivate');
    paint(false); expect(host.querySelector('pre')!.textContent).toBe('normal');
    const thought = event('a', 'thinking-delta', 'x'.repeat(10_000));
    events = [...events, thought]; buffer.accept(thought);
    paint(false); expect(host.querySelector('pre')!.textContent).toBe('normal');
    paint(true); expect(host.querySelector('pre')!.textContent).toBe('x'.repeat(ACTIVITY_LINE_CHARS));
    const tool = event('a', 'tool-stream', '', { fragment: 'tool output' });
    events = [...events, tool]; buffer.accept(tool);
    paint(false); expect(host.querySelector('pre')!.textContent).toBe('normal');
    expect(buffer.snapshot()[0].output.length).toBeLessThanOrEqual(4 * ACTIVITY_LINE_CHARS);
    expect(buffer.snapshot()[0].outputWithoutThinking.length).toBeLessThanOrEqual(4 * ACTIVITY_LINE_CHARS);
    const reset = event('a', 'text-reset');
    events = [...events, reset]; buffer.accept(reset);
    paint(false); expect(host.querySelector('pre')).toBeNull();
    paint(true); expect(host.querySelector('pre')).toBeNull();
  });
  it.each(['succeeded', 'failed', 'cancelled', 'budget_exhausted', 'taken_over'])('keeps %s tombstones against stale lifecycle but permits a higher invocation', state => {
    const buffer = new SubagentActivityBuffer();
    const history = [event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 2 }),
      event('a', 'text-delta', 'discard this output'), event('a', 'thinking-delta', 'discard these thoughts'),
      event('a', 'subagent-invocation-changed', 'discard this report', { state, invocation: 2 })];
    history.forEach(entry => buffer.accept(entry));
    const stale = [event('a'), event('a', 'subagent-completed', 'legacy report'),
      event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 1 }),
      event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 2 }),
      event('a', 'subagent-invocation-changed', '', { state: 'succeeded', invocation: 1 }),
      event('a', 'text-delta', 'late output')];
    for (const entry of stale) {
      history.push(entry); buffer.accept(entry);
      expect(buffer.snapshot()).toEqual([]);
      expect(activeRecentOutput(history)).toEqual([]);
    }
    const resumed = event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 3 });
    history.push(resumed); buffer.accept(resumed);
    expect(buffer.snapshot()).toEqual([expect.objectContaining({ id: 'a', output: '', outputWithoutThinking: '' })]);
    expect(activeRecentOutput(history)).toEqual(buffer.snapshot());
    buffer.accept(event('a', 'subagent-invocation-changed', 'older completion', { state: 'succeeded', invocation: 2 }));
    expect(buffer.snapshot()).toHaveLength(1);
  });
  it.each([{ success: true }, { success: false }, { cancelled: true }])('keeps legacy terminal tombstones until a versioned invocation arrives (%j)', data => {
    const buffer = new SubagentActivityBuffer();
    const history = [event('a'), event('a', 'text-delta', 'discarded normal'),
      event('a', 'thinking-delta', 'discarded thinking'), event('a', 'subagent-completed', 'report', data), event('a')];
    history.forEach(entry => buffer.accept(entry));
    expect(buffer.snapshot()).toEqual([]);
    expect(activeRecentOutput(history)).toEqual([]);
    buffer.accept(event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 2 }));
    expect(buffer.snapshot()).toEqual([expect.objectContaining({ id: 'a', output: '', outputWithoutThinking: '' })]);
  });
  it('bounds lifecycle-only tombstones to the frontend history limit during churn', () => {
    const buffer = new SubagentActivityBuffer();
    for (let index = 0; index <= TAIL_LIMIT; index++) {
      buffer.accept(event(String(index)));
      buffer.accept(event(String(index), 'text-delta', 'discarded output'));
      buffer.accept(event(String(index), 'subagent-completed', 'discarded report'));
    }
    expect(buffer.snapshot()).toEqual([]);
    // The oldest tombstone was evicted; all others still reject a late legacy start.
    for (let index = 1; index <= TAIL_LIMIT; index++) { buffer.accept(event(String(index))); }
    expect(buffer.snapshot()).toEqual([]);
    buffer.accept(event('0'));
    expect(buffer.snapshot()).toEqual([expect.objectContaining({ id: '0', output: '', outputWithoutThinking: '' })]);
  });
  it('rotates through every child after holes are filled without starving hidden children', () => {
    const active = ['b', 'c', 'd', 'e', 'f', 'g'];
    let slots = reconcileSlots(['a', 'b'], active, 2);
    expect(slots).toEqual(['c', 'b']);
    const seen = new Set(slots);
    for (let index = 0; index < active.length; index++) {
      slots = rotateSlots(slots, active, 2, 1);
      slots.forEach(id => seen.add(id));
    }
    expect([...seen].sort()).toEqual(active);
  });
  it('retains only bounded active output across many fragments and releases terminal children', () => {
    const buffer = new SubagentActivityBuffer();
    for (let index = 0; index < 10; index++) { buffer.accept(event(String(index))); }
    for (let index = 0; index < 10_000; index++) {
      buffer.accept(event(String(index % 10), 'text-delta', 'actual output fragment'));
    }
    expect(buffer.snapshot()).toHaveLength(10);
    expect(buffer.snapshot().every(agent => agent.output.length <= 4 * ACTIVITY_LINE_CHARS)).toBe(true);
    buffer.accept(event('0', 'subagent-invocation-changed', 'NOT OUTPUT', { state: 'running', invocation: 2 }));
    expect(buffer.snapshot()[0].output).toBe('');
    buffer.accept(event('0', 'thinking-delta', 'thinking'));
    buffer.accept(event('0', 'thinking-delta', ' tail'));
    expect(buffer.snapshot()[0].output).toBe('thinking tail');
    buffer.accept(event('0', 'subagent-invocation-changed', 'stale task', { state: 'running', invocation: 1 }));
    expect(buffer.snapshot()[0].output).toBe('thinking tail');
    buffer.accept(event('0', 'text-reset'));
    expect(buffer.snapshot()[0].output).toBe('');
    for (let index = 0; index < 10; index++) {
      buffer.accept(event(String(index), 'subagent-invocation-changed', 'report', { state: 'succeeded', invocation: 2 }));
    }
    expect(buffer.snapshot()).toEqual([]);
  });
  it.each([0, 1, 2, 10])('honors configured visible count %i without a fixed cap', count => {
    render(count); expect(ids()).toHaveLength(count);
    expect(host.querySelector('section') === null).toBe(count === 0);
  });
  it('rotates every ten seconds, preserves slots on removal, fills oldest hidden, and hides when empty', () => {
    render(); expect(ids()).toEqual(['0', '1']);
    act(() => vi.advanceTimersByTime(9999)); expect(ids()).toEqual(['0', '1']);
    act(() => vi.advanceTimersByTime(1)); expect(ids()).toEqual(['2', '3']);
    events = [...events, event('2', 'subagent-completed', 'report', { success: true })];
    render(); expect(ids()).toEqual(['0', '3']);
    events = [...events, ...Array.from({ length: 12 }, (_, index) => event(String(index), 'subagent-completed', 'report', { cancelled: true }))];
    render(); expect(host.querySelector('section')).toBeNull();
  });
  it('retains the right-hand slot when the first child is removed', () => {
    expect(reconcileSlots(['a', 'b'], ['b', 'c', 'd'], 2)).toEqual(['c', 'b']);
  });
  it('supports next, previous, explicit pause, resume, and pointer interaction pause', () => {
    render(); click('Next'); expect(ids()).toEqual(['2', '3']);
    act(() => vi.advanceTimersByTime(20_000)); expect(ids()).toEqual(['2', '3']);
    click('Previous'); expect(ids()).toEqual(['0', '1']);
    expect(host.textContent).toContain('Preview rotation manually paused');
    click('Resume preview rotation');
    act(() => host.querySelector('section')!.dispatchEvent(new MouseEvent('pointerover', { bubbles: true })));
    expect(host.textContent).toContain('Preview rotation paused while interacting');
    expect(host.textContent).toContain('agents keep running');
    act(() => vi.advanceTimersByTime(20_000)); expect(ids()).toEqual(['0', '1']);
    act(() => host.querySelector('section')!.dispatchEvent(new MouseEvent('pointerout', { bubbles: true })));
    act(() => vi.advanceTimersByTime(10_000)); expect(ids()).toEqual(['2', '3']);
    click('Pause preview rotation'); act(() => vi.advanceTimersByTime(10_000)); expect(ids()).toEqual(['2', '3']);
  });
  it('shows assistant text, thinking, and compact tool calls, not successful raw output', () => {
    events = [event('a', 'subagent-started', 'NOT OUTPUT', { model: 'configured-model', speakerLabel: 'Configured label' }),
      event('a', 'text-delta', 'actual text'), event('a', 'thinking-delta', 'actual thinking'),
      event('a', 'tool-started', 'bash', { args: JSON.stringify({ command: 'npm test' }) }),
      event('a', 'tool-stream', 'bash', { fragment: 'actual tool output' })];
    render(); expect(host.querySelector('pre')!.textContent).toBe('actual text\nactual thinking\n$ npm test');
    expect(host.textContent).toContain('configured-model'); expect(host.textContent).toContain('Configured label');
    expect(host.textContent).not.toContain('NOT OUTPUT');
    events = [...events, event('a', 'tool-finished', 'bash', { output: 'x'.repeat(100_000) + '\n1\n2\n3\n4\n5' })];
    render(); expect(host.querySelector('pre')!.textContent).toBe('actual text\nactual thinking\n$ npm test');
    const output = activeRecentOutput([...events, event('a', 'text-delta', 'x'.repeat(1_000_000))])[0].output;
    expect(output.length).toBeLessThanOrEqual(4 * ACTIVITY_LINE_CHARS);
    expect(output.split('\n').length).toBeLessThanOrEqual(4);
  });
  it('uses natural height up to four lines without stretching or empty placeholders', () => {
    render();
    expect(host.textContent).toContain('Active subagents: 12 total, 2 shown');
    expect(host.querySelector('pre')).toBeNull();
    expect(host.textContent).not.toContain('No output yet');
    expect((host.querySelector('article')!.parentElement as HTMLElement).style.alignItems).toBe('start');
    events = [...events, event('0', 'text-delta', 'one line')];
    render();
    expect(host.querySelector('pre')!.style.height).toBe('');
    expect(host.querySelector('pre')!.style.maxHeight).toBe('5em');
    expect(host.querySelector('pre')!.textContent).toBe('one line');
  });
  it('does not reserve rows for whitespace-only output or blank natural text lines', () => {
    events = [event('a'), event('a', 'text-delta', ' \n\t\n')];
    render(); expect(host.querySelector('pre')).toBeNull();
    events = [...events, event('a', 'text-delta', 'one\n\n two\n')];
    render(); expect(host.querySelector('pre')!.textContent).toBe('one\n two');
  });
  it('temporarily pauses preview rotation on keyboard focus, independently of manual pause', () => {
    render();
    act(() => host.querySelector('button')!.focus());
    expect(host.textContent).toContain('Preview rotation paused while interacting');
    expect(host.querySelector('button[aria-pressed]')!.getAttribute('aria-pressed')).toBe('false');
    act(() => vi.advanceTimersByTime(20_000)); expect(ids()).toEqual(['0', '1']);
    act(() => host.querySelector('button')!.blur());
    expect(host.textContent).toContain('Preview rotates every 10s');
    act(() => vi.advanceTimersByTime(10_000)); expect(ids()).toEqual(['2', '3']);
  });
  it.each(['succeeded', 'failed', 'cancelled', 'budget_exhausted', 'taken_over'])('drops %s immediately while preserving reports and parent transcript', state => {
    events = [event('a'), event('a', 'text-delta', 'raw child'),
      { type: 'text-delta', sessionId: 'parent', message: 'parent text' },
      event('a', 'subagent-invocation-changed', '[Report](https://example.test/report)', { invocation: 1, state })];
    render(); expect(ids()).toEqual([]);
    const blocks = eventsToBlocks(rollingTranscript(events));
    expect(blocks).toEqual(expect.arrayContaining([
      expect.objectContaining({ kind: 'text', content: 'parent text' }),
      expect.objectContaining({ kind: 'subagent', summary: '[Report](https://example.test/report)' }),
    ]));
    expect(JSON.stringify(blocks)).not.toContain('raw child');
    expect(eventsToBlocks(events).some(block => block.kind === 'text' && block.content.includes('raw child'))).toBe(true);
  });
  it('does not regress a versioned active child on stale legacy completion, or retain completed output', () => {
    events = [event('a', 'subagent-invocation-changed', '', { state: 'running', invocation: 2 }),
      event('a', 'subagent-completed', 'stale'), event('a', 'text-delta', 'live')];
    expect(activeRecentOutput(events)).toEqual([expect.objectContaining({ id: 'a', output: 'live' })]);
    expect(activeRecentOutput([...events, event('a', 'subagent-invocation-changed', 'report', { state: 'succeeded', invocation: 2 })])).toEqual([]);
  });
});
