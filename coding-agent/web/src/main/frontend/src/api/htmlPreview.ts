import type { WebEvent } from './useSessionStream';

export function isOpenDiffCommand(text: string): boolean {
  return /^\/opendiff(?:\s|$)/i.test(text.trim());
}

export function wantsDiffBrowser(text: string): boolean {
  // Match the shared command's quoting rules, not browser=false text inside an output filename.
  const tokens: string[] = [];
  let token = '';
  let quote = '';
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === '\\' && i + 1 < text.length && (text[i + 1] === '"' || text[i + 1] === '\\')) {
      token += text[++i];
    } else if (ch === quote) {
      quote = '';
    } else if (!quote && (ch === '"' || ch === "'")) {
      quote = ch;
    } else if (!quote && /\s/.test(ch)) {
      if (token) {
        tokens.push(token);
        token = '';
      }
    } else {
      token += ch;
    }
  }
  tokens.push(token);
  return !tokens.includes('browser=false');
}

/** Only this controlled shell shares the application's origin. Preview scripts get an opaque origin. */
function reserveTab(): Window | null {
  const tab = window.open('about:blank', '_blank');
  if (!tab) {
    return null;
  }
  tab.opener = null;
  const doc = tab.document;
  doc.title = 'Local diff';
  doc.body.style.margin = '0';
  doc.body.textContent = 'Capturing local diff...';
  return tab;
}

function renderTab(tab: Window, html: string): boolean {
  try {
    const frame = tab.document.createElement('iframe');
    frame.title = 'Local diff preview';
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.setAttribute('referrerpolicy', 'no-referrer');
    frame.style.cssText = 'display:block;border:0;width:100vw;height:100vh';
    frame.srcdoc = html;
    tab.document.body.replaceChildren(frame);
    return true;
  } catch {
    // The user may have navigated the reserved tab to another origin while capture was running.
    return false;
  }
}

export function openDiffPreview(html: string): boolean {
  const tab = reserveTab();
  if (!tab) {
    return false;
  }
  return renderTab(tab, html);
}

type Pending = {
  tab: Window | null;
  browser: boolean;
  baseline: WeakSet<WebEvent>;
  settled: boolean;
  delivered: boolean;
};

/** Requests stay locked until BOTH the RPC and its terminal SSE event settle (in either order).
 * Kept outside ChatPage so switching session tabs cannot start a second capture for the same session.
 */
export class HtmlPreviews {
  private readonly pending = new Map<string, Pending>();

  begin(sessionId: string, text: string, events: WebEvent[]): Pending {
    if (this.pending.has(sessionId)) {
      throw new Error('A local diff is still being captured for this session.');
    }
    const browser = wantsDiffBrowser(text);
    const request: Pending = { tab: browser ? reserveTab() : null, browser,
      baseline: new WeakSet(events), settled: false, delivered: !browser };
    this.pending.set(sessionId, request);
    return request;
  }

  settle(sessionId: string, request: Pending, failure?: 'failed' | 'cancelled'): void {
    if (this.pending.get(sessionId) !== request) {
      return;
    }
    request.settled = true;
    if (failure) {
      request.tab?.close();
      request.browser = false;
      // A transport failure can race with a successful server capture. Keep its slot until SSE
      // drains so delayed HTML can never fill the next request's tab. Cancelled routing did not run.
      if (failure === 'cancelled') {
        request.delivered = true;
      }
    }
    this.release(sessionId, request);
  }

  abandon(sessionId: string): void {
    const request = this.pending.get(sessionId);
    if (request && !request.delivered) {
      request.tab?.close();
      request.tab = null;
      request.browser = false;
    }
  }

  consume(event: WebEvent): string | null {
    const request = this.pending.get(event.sessionId);
    if (!request || request.delivered || request.baseline.has(event)) {
      return null;
    }
    if (event.type === 'web-command' && event.data?.command === 'opendiff' && typeof event.data.html === 'string') {
      const html = event.data.html;
      request.delivered = true;
      let fallback: string | null = null;
      if (request.browser) {
        if (!request.tab || request.tab.closed || !renderTab(request.tab, html)) {
          fallback = html;
        }
      }
      this.release(event.sessionId, request);
      return fallback;
    }
    if (event.type === 'web-command' && event.data?.command === 'opendiff-failed') {
      request.tab?.close();
      request.delivered = true;
      this.release(event.sessionId, request);
    }
    return null;
  }

  private release(sessionId: string, request: Pending): void {
    if (request.settled && request.delivered) {
      this.pending.delete(sessionId);
    }
  }
}

export const htmlPreviews = new HtmlPreviews();
