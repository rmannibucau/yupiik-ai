// @vitest-environment happy-dom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { HtmlPreviews, isOpenDiffCommand, openDiffPreview, wantsDiffBrowser } from './htmlPreview';
import type { WebEvent } from './useSessionStream';

function tab() {
  return { document: document.implementation.createHTMLDocument(), opener: window, closed: false, close: vi.fn() };
}
function preview(sessionId = 's', html = '<script>highlight()</script><p>diff</p>'): WebEvent {
  return { type: 'web-command', sessionId, data: { command: 'opendiff', html, path: '/session/diff.html' } };
}
afterEach(() => vi.restoreAllMocks());

describe('new-tab HTML previews', () => {
  it('recognizes only the command and an explicit browser=false option', () => {
    expect(isOpenDiffCommand(' /opendiff path=src ')).toBe(true);
    expect(isOpenDiffCommand('/opendifference')).toBe(false);
    expect(wantsDiffBrowser('/opendiff path=browser=false')).toBe(true);
    expect(wantsDiffBrowser('/opendiff browser=false path=src')).toBe(false);
    expect(wantsDiffBrowser('/opendiff browser=true')).toBe(true);
    expect(isOpenDiffCommand('/OPENDIFF')).toBe(true);
    expect(wantsDiffBrowser('/opendiff browser="false"')).toBe(false);
    expect(wantsDiffBrowser("/opendiff 'browser=false'")).toBe(false);
    expect(wantsDiffBrowser('/opendiff path="file browser=false review.html"')).toBe(true);
  });

  it('reserves synchronously and delivers only to the matching session in an opaque sandbox', () => {
    const child = tab();
    const open = vi.spyOn(window, 'open').mockReturnValue(child as unknown as Window);
    const previews = new HtmlPreviews();
    const request = previews.begin('s', '/opendiff', []);
    expect(open).toHaveBeenCalledWith('about:blank', '_blank');
    expect(child.opener).toBeNull();
    expect(child.document.body.textContent).toBe('Capturing local diff...');
    previews.consume(preview('other'));
    expect(child.document.querySelector('iframe')).toBeNull();
    expect(previews.consume(preview())).toBeNull();
    const frame = child.document.querySelector('iframe')!;
    expect(frame.getAttribute('sandbox')).toBe('allow-scripts');
    expect(frame.getAttribute('referrerpolicy')).toBe('no-referrer');
    expect(frame.srcdoc).toContain('<script>highlight()</script>');
    expect(frame.style.width).toBe('100vw');
    expect(frame.style.height).toBe('100vh');
    expect(document.querySelector('iframe')).toBeNull();
    expect(() => previews.begin('s', '/opendiff', [])).toThrow('still being captured');
    previews.settle('s', request);
    expect(() => previews.begin('s', '/opendiff', [])).not.toThrow();
  });

  it('locks across an RPC-first completion until SSE arrives and ignores prior events', () => {
    vi.spyOn(window, 'open').mockReturnValue(null);
    const previews = new HtmlPreviews();
    const old = preview('s', 'old');
    const request = previews.begin('s', '/opendiff', [old]);
    previews.settle('s', request);
    expect(() => previews.begin('s', '/opendiff', [])).toThrow();
    expect(previews.consume(old)).toBeNull();
    expect(previews.consume(preview('s', 'new'))).toBe('new');
    expect(previews.consume(preview('s', 'duplicate'))).toBeNull();
    expect(() => previews.begin('s', '/opendiff', [])).not.toThrow();
  });

  it('provides a user-gesture retry when blocked or the reserved tab was closed', () => {
    const child = tab();
    child.closed = true;
    const open = vi.spyOn(window, 'open').mockReturnValue(child as unknown as Window);
    const previews = new HtmlPreviews();
    previews.begin('s', '/opendiff', []);
    expect(previews.consume(preview('s', 'diff'))).toBe('diff');
    open.mockReturnValue(null);
    expect(openDiffPreview('diff')).toBe(false);
    const retry = tab();
    open.mockReturnValue(retry as unknown as Window);
    expect(openDiffPreview('diff')).toBe(true);
    expect(retry.opener).toBeNull();
    expect(retry.document.querySelector('iframe')?.srcdoc).toBe('diff');
  });

  it('closes the reserved tab on an opendiff-specific failure, not unrelated agent errors', () => {
    const child = tab();
    vi.spyOn(window, 'open').mockReturnValue(child as unknown as Window);
    const previews = new HtmlPreviews();
    const request = previews.begin('s', '/opendiff', []);
    previews.consume({ type: 'error', sessionId: 's', data: {} });
    expect(child.close).not.toHaveBeenCalled();
    previews.consume({ type: 'web-command', sessionId: 's', data: { command: 'opendiff-failed' } });
    expect(child.close).toHaveBeenCalledOnce();
    previews.settle('s', request);
    expect(() => previews.begin('s', '/opendiff', [])).not.toThrow();
  });

  it.each(['failed', 'cancelled'] as const)('closes the pending tab on %s input', (failure) => {
    const child = tab();
    vi.spyOn(window, 'open').mockReturnValue(child as unknown as Window);
    const previews = new HtmlPreviews();
    const request = previews.begin('s', '/opendiff', []);
    previews.settle('s', request, failure);
    expect(child.close).toHaveBeenCalledOnce();
    if (failure === 'failed') {
      expect(() => previews.begin('s', '/opendiff', [])).toThrow();
      expect(previews.consume(preview('s', 'late result'))).toBeNull();
    }
    expect(() => previews.begin('s', '/opendiff', [])).not.toThrow();
  });

  it('closes an abandoned pending tab without allowing a later request to steal its result', () => {
    const child = tab();
    vi.spyOn(window, 'open').mockReturnValue(child as unknown as Window);
    const previews = new HtmlPreviews();
    const request = previews.begin('s', '/opendiff', []);
    previews.abandon('s');
    expect(child.close).toHaveBeenCalledOnce();
    previews.settle('s', request);
    expect(() => previews.begin('s', '/opendiff', [])).toThrow();
    expect(previews.consume(preview())).toBeNull();
    expect(() => previews.begin('s', '/opendiff', [])).not.toThrow();
  });

  it('does not open any tab or offer a fallback for browser=false', () => {
    const open = vi.spyOn(window, 'open').mockReturnValue(null);
    const previews = new HtmlPreviews();
    const request = previews.begin('s', '/opendiff browser=false', []);
    expect(previews.consume(preview())).toBeNull();
    previews.settle('s', request);
    expect(open).not.toHaveBeenCalled();
    expect(() => previews.begin('s', '/opendiff browser=false', [])).not.toThrow();
  });
});
