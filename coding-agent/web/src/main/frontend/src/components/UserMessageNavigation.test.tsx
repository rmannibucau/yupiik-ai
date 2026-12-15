// @vitest-environment happy-dom
import React, { act, createRef } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { UserMessageNavigation, type TranscriptHistory } from './UserMessageNavigation';

let host: HTMLDivElement;
let viewport: HTMLDivElement;
let transcript: HTMLDivElement;
let root: Root;
let history: TranscriptHistory;
let pause: ReturnType<typeof vi.fn<() => void>>;
let more: boolean;
let scrollTop: number;
const rect = (top: number) => ({ top, bottom: top + 100, width: 800, height: 100, left: 0, right: 800, x: 0, y: top, toJSON() {} });
const viewportRef = createRef<HTMLDivElement>();
const historyRef = createRef<TranscriptHistory>();
function message(id: string, top: number, kind = 'user') {
  const node = document.createElement('div');
  node.dataset.ycaKind = kind;
  node.dataset.ycaMessageId = id;
  node.textContent = id;
  node.getBoundingClientRect = () => rect(50 + top - viewport.scrollTop);
  transcript.append(node);
  return node;
}
function render(key = 'first', disabled = false) {
  act(() => root.render(<UserMessageNavigation key={key} viewportRef={viewportRef} historyRef={historyRef}
    onNavigate={pause} disabled={disabled} revision={key} />));
}
const button = (direction: string) => host.querySelector<HTMLButtonElement>(`[aria-label="${direction} user message"]`)!;
const click = (direction: string) => act(() => { button(direction).click(); });
async function settle() {
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 70)); });
}
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} disconnect() {} });
  host = document.createElement('div');
  viewport = document.createElement('div');
  transcript = document.createElement('div');
  viewport.append(transcript);
  viewport.style.paddingTop = '16px';
  viewport.getBoundingClientRect = () => rect(50);
  scrollTop = 0;
  Object.defineProperty(viewport, 'scrollTop', { get: () => scrollTop, set: (value: number) => { scrollTop = Math.max(0, Math.min(900, value)); } });
  document.body.append(host, viewport);
  viewportRef.current = viewport;
  more = false;
  history = { loadEarlier: vi.fn(async () => {}), canLoadEarlier: () => more, cancelAnchor: vi.fn() };
  historyRef.current = history;
  pause = vi.fn();
  root = createRoot(host);
});
afterEach(() => {
  act(() => root.unmount());
  host.remove(); viewport.remove();
  vi.unstubAllGlobals();
});

describe('user-message navigation', () => {
  it('navigates relative to the viewport, skips non-user blocks, and pauses Follow', () => {
    message('one', 16); message('assistant', 160, 'text'); message('two', 416); message('three', 816);
    viewport.scrollTop = 500;
    render();
    click('Previous');
    expect(viewport.scrollTop).toBe(400);
    expect(pause).toHaveBeenCalledOnce();
    expect(history.cancelAnchor).toHaveBeenCalledOnce();
    click('Previous');
    expect(viewport.scrollTop).toBe(0);
    expect(button('Previous').disabled).toBe(true);
    click('Next');
    expect(viewport.scrollTop).toBe(400);
    click('Next');
    expect(viewport.scrollTop).toBe(800);
    expect(button('Next').disabled).toBe(true);
    expect(document.documentElement.scrollTop).toBe(0);
  });

  it('tracks manual scrolling and does not repeatedly select a bottom-clamped prompt', () => {
    message('one', 16); message('two', 1216);
    render(); click('Next');
    expect(viewport.scrollTop).toBe(900);
    expect(button('Next').disabled).toBe(true);
    click('Previous');
    expect(viewport.scrollTop).toBe(0);
    act(() => {
      viewport.dispatchEvent(new Event('wheel'));
      viewport.scrollTop = 500;
      viewport.dispatchEvent(new Event('scroll'));
    });
    expect(button('Previous').disabled).toBe(false);
    expect(button('Next').disabled).toBe(false);
    click('Previous');
    expect(viewport.scrollTop).toBe(0);
  });

  it('reveals earlier history through pages without user messages, with loading boundaries', async () => {
    message('current', 16);
    more = true;
    let finish: (() => void) | undefined;
    history.loadEarlier = vi.fn().mockImplementationOnce(() => new Promise<void>((resolve) => {
      finish = () => { transcript.prepend(message('tool', -200, 'tool')); resolve(); };
    })).mockImplementationOnce(async () => {
      transcript.prepend(message('older', -400));
      more = false;
    });
    viewport.scrollTop = 50;
    render();
    // Align with the current prompt first, then request its predecessor.
    click('Previous'); click('Previous');
    expect(host.querySelector('[aria-busy="true"]')).not.toBeNull();
    expect(button('Previous').disabled).toBe(true);
    expect(button('Next').disabled).toBe(true);
    await act(async () => { finish!(); });
    await settle(); await settle();
    expect(history.loadEarlier).toHaveBeenCalledTimes(2);
    expect(history.cancelAnchor).toHaveBeenCalledTimes(2);
    expect(host.querySelector('[aria-busy="true"]')).toBeNull();
    expect(button('Previous').disabled).toBe(true);
    expect(button('Next').disabled).toBe(false);
  });

  it('stops on a failed or empty page and allows retry instead of issuing repeated loads', async () => {
    more = true;
    render(); click('Previous');
    await settle();
    expect(history.loadEarlier).toHaveBeenCalledOnce();
    expect(host.querySelector('[role="status"]')?.textContent).toContain('Try again');
    expect(button('Previous').disabled).toBe(false);
    history.loadEarlier = vi.fn(async () => { more = false; });
    click('Previous'); await settle();
    expect(history.loadEarlier).toHaveBeenCalledOnce();
    expect(button('Previous').disabled).toBe(true);
    expect(host.querySelector('[role="status"]')).toBeNull();
  });

  it('disables empty and initializing transcripts and resets a selected prompt on session change', () => {
    render();
    expect(button('Previous').disabled).toBe(true);
    expect(button('Next').disabled).toBe(true);
    message('one', 16); message('two', 1216);
    render('initializing', true);
    expect(button('Next').disabled).toBe(true);
    render('ready'); click('Next');
    expect(button('Next').disabled).toBe(true);
    render('other-session');
    expect(button('Next').disabled).toBe(false);
  });

  it('ignores history completion after the session navigation controls unmount', async () => {
    more = true;
    let finish: (() => void) | undefined;
    history.loadEarlier = vi.fn(() => new Promise<void>((resolve) => { finish = resolve; }));
    render(); click('Previous');
    act(() => root.render(null));
    message('old-session', 500);
    await act(async () => { finish!(); }); await settle();
    expect(viewport.scrollTop).toBe(0);
    expect(history.cancelAnchor).not.toHaveBeenCalled();
  });
});
