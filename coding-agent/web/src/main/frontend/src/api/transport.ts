/** Distribution-owned, in-memory transport. No credential persistence or URL credentials.
 * Configure before mounting App; an authenticated distribution wraps fetch to attach its capability.
 * Both RPC directions and fetch-based SSE then use the same transport.
 */
let selectedFetch: typeof fetch | undefined;
export function configureWebTransport(transport?: typeof fetch) {
  selectedFetch = transport;
}
export function webFetch(input: RequestInfo | URL, init?: RequestInit) {
  return (selectedFetch ?? fetch)(input, init);
}

export type SessionEventStream = {
  close(): void;
  onopen: ((event: Event) => void) | null;
  onerror: ((event: Event) => void) | null;
  addEventListener(type: string, listener: (event: MessageEvent) => void): void;
};

export function openSessionEventStream(url: string): SessionEventStream {
  if (!selectedFetch) {
    return new EventSource(url);
  }
  return new FetchEventStream(url);
}

/** The existing hook owns reconnect/backoff; this adapter owns only one bounded connection. */
class FetchEventStream implements SessionEventStream {
  private readonly events = new EventTarget();
  onopen: SessionEventStream['onopen'] = null;
  onerror: SessionEventStream['onerror'] = null;
  addEventListener(type: string, listener: (event: MessageEvent) => void): void {
    this.events.addEventListener(type, listener as EventListener);
  }
  private readonly controller = new AbortController();
  constructor(url: string) {
    // Start after the hook has installed handlers.
    queueMicrotask(() => { void this.read(url); });
  }
  close() { this.controller.abort(); }
  private async read(url: string) {
    try {
      if (this.controller.signal.aborted) { return; }
      const response = await webFetch(url, {
        headers: { accept: 'text/event-stream' }, signal: this.controller.signal,
      });
      if (!response.ok || !response.headers.get('content-type')?.startsWith('text/event-stream') || !response.body) {
        throw new Error('Stream unavailable');
      }
      this.onopen?.(new Event('open'));
      const reader = response.body.getReader();
      const cancel = () => { void reader.cancel().catch(() => undefined); };
      this.controller.signal.addEventListener('abort', cancel, { once: true });
      const decoder = new TextDecoder();
      let buffer = '';
      let type = 'message';
      let data: string[] = [];
      let frameSize = 0;
      try {
        while (!this.controller.signal.aborted) {
          const chunk = await reader.read();
          if (chunk.done) { break; }
          buffer += decoder.decode(chunk.value, { stream: true });
          if (buffer.length + frameSize > 8 * 1024 * 1024) { throw new Error('Stream frame too large'); }
          let end: number;
          while ((end = buffer.indexOf('\n')) >= 0) {
            const line = buffer.slice(0, end).replace(/\r$/, '');
            buffer = buffer.slice(end + 1);
            if (!line) {
              if (data.length) {
                this.events.dispatchEvent(new MessageEvent(type, { data: data.join('\n') }));
              }
              type = 'message'; data = []; frameSize = 0;
            } else if (line.startsWith('event:')) {
              type = line.slice(6).trimStart();
            } else if (line.startsWith('data:')) {
              const value = line.slice(5).replace(/^ /, '');
              data.push(value); frameSize += value.length;
            }
          }
        }
      } finally {
        this.controller.signal.removeEventListener('abort', cancel);
        await reader.cancel().catch(() => undefined);
        reader.releaseLock();
      }
      if (!this.controller.signal.aborted) { throw new Error('Stream ended'); }
    } catch {
      if (!this.controller.signal.aborted) {
        this.onerror?.(new Event('error'));
      }
    }
  }
}
