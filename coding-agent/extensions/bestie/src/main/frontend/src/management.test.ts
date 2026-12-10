import { afterEach, describe, expect, it, vi } from 'vitest';
import { configureWebTransport, webFetch } from '@shared/api/transport';
import { authenticatedTransport, mutate, read, reportLink } from './management';

afterEach(() => { configureWebTransport(); vi.restoreAllMocks(); });
describe('authenticated transport and actual management API shape', () => {
  it('uses header-only memory access, rejects foreign origins/URLs and preserves Request bodies', async () => {
    const sent: Request[] = [];
    const lost = vi.fn();
    const options: RequestInit[] = [];
    const backend = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      options.push(init ?? {});
      sent.push(input as Request);
      return new Response('{}', { status: 200 });
    }) as unknown as typeof fetch;
    const transport = authenticatedTransport('secret', lost, backend);
    configureWebTransport(transport);
    await webFetch('/api/rpc', { method: 'POST', body: '{"method":"help"}' });
    expect(sent[0].headers.get('authorization')).toBe('Bearer secret');
    expect(sent[0].url).not.toContain('secret');
    expect(options[0]).toMatchObject({ credentials: 'omit', cache: 'no-store', redirect: 'error' });
    expect(await sent[0].text()).toContain('help');
    await transport(new Request(new URL('/api/rpc', window.location.origin), { method: 'POST', body: 'preserve-body' }));
    expect(await sent[1].text()).toBe('preserve-body');
    for (const url of ['https://evil.test/api/rpc', '/api/rpc?token=secret', '/api/rpc#secret', '/reports/id']) {
      await expect(transport(url)).rejects.toThrow();
    }
    expect(sent).toHaveLength(2); expect(lost).not.toHaveBeenCalled();
  });

  it('invalidates authentication and does not automatically retry a mutation', async () => {
    const lost = vi.fn();
    const backend = vi.fn(async () => new Response('{}', { status: 401 })) as unknown as typeof fetch;
    configureWebTransport(authenticatedTransport('secret', lost, backend));
    await expect(mutate('tasks', { id: 'RUN', paid: true, destructive: false, input: false }, {
      target: 'task', expectedRevision: 'config1', targetRevision: 'task1', requestId: 'stable-request', consent: true, input: {},
    })).rejects.toThrow('status unknown');
    expect(lost).toHaveBeenCalledTimes(1); expect(backend).toHaveBeenCalledTimes(1);
  });

  it('binds actions to expected revisions, target and idempotency identity', async () => {
    const sent: Request[] = [];
    const backend = vi.fn(async (input: RequestInfo | URL) => {
      sent.push(input as Request); return new Response('{}');
    }) as unknown as typeof fetch;
    configureWebTransport(authenticatedTransport('secret', () => {}, backend));
    await read('inbox', 'item');
    await mutate('inbox', { id: 'ACKNOWLEDGE', paid: false, destructive: false, input: false }, {
      target: 'item', expectedRevision: 'journal7', targetRevision: 'content2', requestId: 'ack-123', consent: false, input: {},
    });
    expect(new URL(sent[0].url).pathname).toBe('/api/bestie/inbox/item');
    expect(new URL(sent[1].url).pathname).toBe('/api/bestie/inbox/actions/ACKNOWLEDGE');
    expect(await sent[1].json()).toEqual({ target: 'item', expectedRevision: 'journal7', targetRevision: 'content2', requestId: 'ack-123', consent: false, input: {} });
  });

  it('never navigates report credentials, remote URLs, javascript or management origin', () => {
    for (const url of ['javascript:alert(1)', 'https://evil.test/reports/id', 'http://user:pass@127.0.0.1:7000/reports/id',
      'http://127.0.0.1:7000/reports/id?token=abc', `${window.location.origin}/reports/id`, '//evil.test/reports/id']) {
      expect(reportLink(url)).toBeUndefined();
    }
    expect(reportLink('http://127.0.0.1:7000/reports/id')).toBe('http://127.0.0.1:7000/reports/id');
  });
});
