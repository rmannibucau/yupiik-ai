// @vitest-environment happy-dom
import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { call } from '../api/rpc';
import { MarkdownContent } from './MarkdownContent';
import { LocalFilePreviewProvider, type LocalFilePreview } from './LocalFilePreviewProvider';
import { SessionRequests } from '../assistant/actions/SessionRequests';

vi.mock('../api/rpc', () => ({ call: vi.fn() }));
const rpc = vi.mocked(call);
let host: HTMLDivElement;
let root: Root;
const preview = (overrides: Partial<LocalFilePreview> = {}): LocalFilePreview => ({
  path: '/session/src/test.ts', offset: 0, lines: ['first', '<script>alert(1)</script>'],
  startLine: 2, endLine: 2, hasPrevious: false, hasNext: true, error: null, ...overrides,
});
function deferred() {
  let resolve!: (value: LocalFilePreview) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<LocalFilePreview>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
function render(sessionId: string | undefined = 'session') {
  act(() => root.render(<LocalFilePreviewProvider sessionId={sessionId}>
    <MarkdownContent content={'[source](src/test.ts#L2) and [other][ref]\n\n[ref]: file:///tmp/a%20b.ts:3:4'} />
  </LocalFilePreviewProvider>));
}
function button(text: string): HTMLButtonElement {
  const found = Array.from(document.querySelectorAll('button')).find(node => node.textContent === text);
  if (!found) {
    throw new Error(`Missing button: ${text}`);
  }
  return found;
}
function click(text: string) {
  act(() => button(text).click());
}
async function settle(action: () => void) {
  await act(async () => { action(); await Promise.resolve(); });
}
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  rpc.mockReset();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

describe('local file previews', () => {
  it('yields focus and background interaction to sandbox approval while the RPC waits', async () => {
    const pending = deferred();
    rpc.mockReturnValue(pending.promise);
    const answer = vi.fn();
    const draw = (approval: boolean) => act(() => root.render(<LocalFilePreviewProvider sessionId="session" suspended={approval}>
      <MarkdownContent content="[source](src/test.ts)" />
      <SessionRequests request={approval ? { id: 1, method: 'session.approval', params: { origin: 'SANDBOX', title: 'Read file?' } } : null} onAnswer={answer} />
    </LocalFilePreviewProvider>));
    draw(false);
    click('source');
    expect(document.querySelector('.yca-file-preview')).not.toBeNull();
    draw(true);
    await settle(() => {});
    expect(document.querySelector('.yca-file-preview')).toBeNull();
    const approval = document.querySelector('.yca-session-requests')!;
    expect(approval.closest('[inert]')).toBeNull();
    expect(approval.contains(document.activeElement)).toBe(true);
    await settle(() => button('Allow once').click());
    expect(answer).toHaveBeenCalledWith(1, 'allow_once');
    draw(false);
    await settle(() => pending.resolve(preview()));
    expect(document.querySelector('.yca-file-preview-source')).not.toBeNull();
  });

  it('uses the owning session and raw target, pages source, and never executes HTML', async () => {
    const first = deferred();
    const next = deferred();
    const previous = deferred();
    rpc.mockReturnValueOnce(first.promise).mockReturnValueOnce(next.promise).mockReturnValueOnce(previous.promise);
    render();
    click('source');
    expect(rpc).toHaveBeenLastCalledWith('session.filePreview', { id: 'session', target: 'src/test.ts#L2', offset: null });
    expect(document.querySelector('[role="status"]')?.textContent).toContain('Loading');
    expect(document.querySelector('[role="dialog"]')?.getAttribute('aria-modal')).toBe('true');
    expect(document.activeElement).toBe(button('Close'));
    await settle(() => first.resolve(preview({ lines: Array.from({ length: 400 }, (_, i) => i === 1 ? '<script>alert(1)</script>' : `line ${i + 1}`) })));
    expect(document.querySelector('.yca-file-preview-source script')).toBeNull();
    expect(document.querySelector('.yca-file-preview-source')?.textContent).toContain('<script>alert(1)</script>');
    expect(document.querySelector('[data-selected]')?.textContent).toContain('2');
    expect(button('Previous').disabled).toBe(true);
    click('Next');
    expect(rpc).toHaveBeenLastCalledWith('session.filePreview', { id: 'session', target: 'src/test.ts#L2', offset: 400 });
    await settle(() => next.resolve(preview({ offset: 400, lines: ['last'], hasPrevious: true, hasNext: false })));
    expect(document.querySelector('.yca-file-preview-number')?.textContent).toBe('401');
    expect(button('Next').disabled).toBe(true);
    click('Previous');
    expect(rpc).toHaveBeenLastCalledWith('session.filePreview', { id: 'session', target: 'src/test.ts#L2', offset: 0 });
    await settle(() => previous.resolve(preview()));
  });

  it('supports reference links without losing file URI escapes or location suffixes', () => {
    rpc.mockReturnValue(new Promise(() => {}));
    render();
    click('other');
    expect(rpc).toHaveBeenCalledWith('session.filePreview', { id: 'session', target: 'file:///tmp/a%20b.ts:3:4', offset: null });
  });

  it('is inert without a session', () => {
    act(() => root.render(<LocalFilePreviewProvider><MarkdownContent content="[source](src/test.ts)" /></LocalFilePreviewProvider>));
    expect(host.querySelector('button, a')).toBeNull();
    expect(host.textContent).toBe('source');
    expect(rpc).not.toHaveBeenCalled();
  });

  it('traps keyboard focus, closes with Escape and restores the trigger focus', async () => {
    rpc.mockResolvedValue(preview());
    render();
    const trigger = button('source');
    trigger.focus();
    await settle(() => trigger.click());
    const close = button('Close');
    expect(document.activeElement).toBe(close);
    act(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, bubbles: true, cancelable: true })));
    expect(document.activeElement).toBe(button('Next'));
    act(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true })));
    expect(document.activeElement).toBe(close);
    // Programmatic focus outside the modal is also contained.
    act(() => trigger.focus());
    expect(document.activeElement).toBe(close);
    await settle(() => { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); });
    expect(document.querySelector('[role="dialog"]')).toBeNull();
    expect(document.activeElement).toBe(trigger);
  });

  it.each(['close', 'session change', 'unmount'])('ignores a pending response after %s', async mode => {
    const pending = deferred();
    rpc.mockReturnValue(pending.promise);
    render();
    click('source');
    if (mode === 'close') {
      click('Close');
    } else if (mode === 'session change') {
      render('new-session');
    } else {
      act(() => root.render(<div>Unmounted</div>));
    }
    await settle(() => pending.resolve(preview()));
    expect(document.querySelector('[role="dialog"]')).toBeNull();
  });

  it('does not replace a newly opened target with an old paging response', async () => {
    const oldPage = deferred();
    const newTarget = deferred();
    rpc.mockResolvedValueOnce(preview()).mockReturnValueOnce(oldPage.promise).mockReturnValueOnce(newTarget.promise);
    render();
    await settle(() => button('source').click());
    click('Next');
    click('Close');
    click('other');
    await settle(() => newTarget.resolve(preview({ path: '/tmp/a b.ts', lines: ['new target'] })));
    await settle(() => oldPage.resolve(preview({ lines: ['stale page'] })));
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('new target');
    expect(document.querySelector('[role="dialog"]')?.textContent).not.toContain('stale page');
  });

  it('shows stable backend errors without rendering returned lines', async () => {
    rpc.mockResolvedValue(preview({ error: 'access_denied', lines: ['must not display'] }));
    render();
    await settle(() => button('source').click());
    expect(document.querySelector('[role="alert"]')?.textContent).toContain('access_denied');
    expect(document.querySelector('.yca-file-preview-source')).toBeNull();
  });

  it('handles transport failure and empty files', async () => {
    rpc.mockRejectedValueOnce(new Error('<b>transport details</b>')).mockResolvedValueOnce(preview({ lines: [], hasNext: false }));
    render();
    await settle(() => button('source').click());
    expect(document.querySelector('[role="alert"]')?.textContent).toBe('Unable to load file preview.');
    click('Close');
    await settle(() => button('source').click());
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('Empty file.');
  });
});
