import { afterEach, expect, it, vi } from 'vitest';
import { configureWebTransport, openSessionEventStream, webFetch } from './transport';
import { call, dispatchServerRequest, onServerRequest } from './rpc';

afterEach(() => { configureWebTransport(); vi.unstubAllGlobals(); });

it('preserves native EventSource for plain coding', () => {
  const source = {};
  const native = vi.fn(function () { return source; });
  vi.stubGlobal('EventSource', native);
  expect(openSessionEventStream('/api/stream?session=local')).toBe(source);
  expect(native).toHaveBeenCalledWith('/api/stream?session=local');
});

it('routes both RPC directions through the selected in-memory transport', async () => {
  const transport = vi.fn<typeof fetch>(async () => new Response(JSON.stringify({ result: [] })));
  configureWebTransport(transport);
  await call('sessions.list');
  const remove = onServerRequest((request, respond) => respond({ allowed: true }));
  try { dispatchServerRequest(7, 'approval', {}); } finally { remove(); }
  expect(transport).toHaveBeenCalledTimes(2);
  expect(transport.mock.calls.map(args => args[0])).toEqual(['/api/rpc', '/api/rpc']);
  configureWebTransport();
  const plain = vi.fn(async () => new Response('plain'));
  vi.stubGlobal('fetch', plain);
  await webFetch('/ordinary');
  expect(plain).toHaveBeenCalledWith('/ordinary', undefined);
});

it('reads authenticated fetch SSE across UTF-8/chunk boundaries and closes only the connection', async () => {
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start(value) { controller = value; } });
  const transport = vi.fn<typeof fetch>(async () => new Response(body, { headers: { 'content-type': 'text/event-stream' } }));
  configureWebTransport(transport);
  const source = openSessionEventStream('/api/stream?session=local');
  const opened = new Promise<void>(resolve => { source.onopen = () => resolve(); });
  const received = new Promise<string>(resolve => {
    source.addEventListener('agent', event => resolve(event.data as string));
  });
  await opened;
  const bytes = new TextEncoder().encode(': ping\r\nevent: agent\r\ndata: caf\u00e9\r\ndata: next\r\n\r\n');
  for (const byte of bytes) { controller.enqueue(Uint8Array.of(byte)); }
  expect(await received).toBe('caf\u00e9\nnext');
  const errors = vi.fn(); source.onerror = errors;
  source.close();
  expect((transport.mock.calls[0][1]?.signal as AbortSignal).aborted).toBe(true);
  expect(transport.mock.calls[0][0]).toBe('/api/stream?session=local');
  expect(errors).not.toHaveBeenCalled();
});

it('reports authentication failure without emitting stream content', async () => {
  configureWebTransport(vi.fn(async () => new Response('unauthorized', { status: 401 })));
  const source = openSessionEventStream('/api/stream?session=local');
  const rejected = new Promise<void>(resolve => { source.onerror = () => resolve(); });
  const opened = vi.fn(); source.onopen = opened;
  await rejected;
  expect(opened).not.toHaveBeenCalled();
  source.close();
});

it('reports EOF so the owning hook can reconnect without a second retry loop', async () => {
  const transport = vi.fn<typeof fetch>(async () => new Response('event: agent\ndata: final\n\n', {
    headers: { 'content-type': 'text/event-stream' },
  }));
  configureWebTransport(transport);
  const source = openSessionEventStream('/api/stream?session=local');
  const frames: string[] = [];
  source.addEventListener('agent', event => frames.push(String(event.data)));
  const ended = new Promise<void>(resolve => { source.onerror = () => resolve(); });
  await ended;
  expect(frames).toEqual(['final']);
  expect(transport).toHaveBeenCalledTimes(1);
  source.close();
});

it('bounds unfinished frames and cancels the reader on rejection', async () => {
  const cancelled = vi.fn();
  const body = new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(new TextEncoder().encode('data: ' + 'x'.repeat(8 * 1024 * 1024))); },
    cancel: cancelled,
  });
  configureWebTransport(vi.fn(async () => new Response(body, { headers: { 'content-type': 'text/event-stream' } })));
  const source = openSessionEventStream('/api/stream?session=local');
  await new Promise<void>(resolve => { source.onerror = () => resolve(); });
  expect(cancelled).toHaveBeenCalledTimes(1);
  source.close();
});
