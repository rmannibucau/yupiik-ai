import { afterEach, describe, expect, it, vi } from 'vitest';
import { configureWebTransport, webFetch } from '@shared/api/transport';
import { authenticatedTransport, mutate, read, readTaskChoices, reportLink } from './management';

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

  it('allows only the task choices GET query through the authenticated transport', async () => {
    const sent: Request[] = [];
    const backend = vi.fn(async (input: RequestInfo | URL) => {
      sent.push(input as Request); return new Response('{}');
    }) as unknown as typeof fetch;
    const transport = authenticatedTransport('secret', vi.fn(), backend);
    configureWebTransport(transport);
    await readTaskChoices('audit', 'reviewer', '$owner/family/model+variant');
    expect(sent[0].method).toBe('GET');
    expect(sent[0].headers.get('authorization')).toBe('Bearer secret');
    expect(sent[0].url).toBe(`${window.location.origin}/api/bestie/task-choices/audit?agent=reviewer&modelRef=%24owner%2Ffamily%2Fmodel%2Bvariant`);
    for (const url of ['/api/bestie/task-choices?token=secret', '/api/bestie/task-choices?agent=a&agent=b',
      '/api/bestie/task-choices?modelRef=', '/api/bestie/task-choices/audit/actions/SAVE?agent=a',
      '/api/bestie/tasks?modelRef=test']) {
      await expect(transport(url)).rejects.toThrow();
    }
    await expect(transport('/api/bestie/task-choices?agent=a', { method: 'POST' })).rejects.toThrow();
    expect(sent).toHaveLength(1);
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

  it('does not sign out on a chat policy denial or an older vault listener’s admin gate', async () => {
    const lost = vi.fn();
    const backend: typeof fetch = async input => {
      const path = new URL((input as Request).url).pathname;
      return path.endsWith('/confirm') ? Response.json({ error: 'management-chat-unavailable' }, { status: 403 })
        : Response.json({ error: 'management-authentication-required' }, { status: 401 });
    };
    const transport = authenticatedTransport('secret', lost, backend);
    expect(await (await transport('/api/bestie/management-chat')).json()).toEqual({ error: 'management-authentication-required' });
    expect(await (await transport('/api/bestie/management-chat/confirm', { method: 'POST' })).json()).toEqual({ error: 'management-chat-unavailable' });
    expect(lost).not.toHaveBeenCalled();
    await transport('/api/bestie/runs');
    expect(lost).toHaveBeenCalledTimes(1);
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
