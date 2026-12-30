// @vitest-environment happy-dom
import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { WebEvent } from '../api/useSessionStream';
import { SubagentActivityBuffer, type ActivityAgent } from '../api/subagentActivity';

const state = vi.hoisted(() => ({ activityAgents: undefined as ActivityAgent[] | undefined, events: [] as WebEvent[], busy: false, bootstrapped: true, queued: [] as string[], todos: [] as { content: string; status: string }[], metadata: {} as { permissionMode?: string; sandboxEnabled?: boolean; acp?: boolean; provider?: string; acpProviderIds?: string[] } }));
const rpc = vi.hoisted(() => vi.fn(async (method: string, params: Record<string, unknown> = {}): Promise<unknown> => {
  if (method === 'session.input') { return { disposition: 'accepted' }; }
  if (method === 'session.todos') { return state.todos; }
  if (method === 'session.metadata') {
    return { mode: 'plan', ...state.metadata, mcpServers: state.metadata.acp
      ? [{ name: 'Delegated MCP', state: 'DELEGATED', transport: 'http' }]
      : [{ name: 'Remote MCP', state: 'ENABLED', transport: 'http', url: 'https://mcp.example.test/api' }] };
  }
  if (method === 'session.queuedList') { return { prompts: state.queued }; }
  if (method === 'session.queuedCount') { return { count: state.queued.length }; }
  if (method === 'slash.complete') { return [{ label: 'Commands', replaceStart: 0, replaceEnd: String(params.text).length, items: ['/help', '/model'] }]; }
  return { mode: 'plan' };
}));
vi.mock('../api/rpc', () => ({ call: rpc, onServerRequest: () => () => {} }));
vi.mock('../api/useSessionStream', async (importOriginal) => {
  const original = await importOriginal<typeof import('../api/useSessionStream')>();
  return { ...original, useSessionStream: () => ({ events: state.events, activityAgents: state.activityAgents, connected: true,
    bootstrapped: state.bootstrapped, reconnecting: false, status: { ...original.foldStatus(state.events), busy: state.busy }, moreReplayExists: false, loadEarlier: () => {} }) };
});
import { ChatPage } from './ChatPage';

let host: HTMLDivElement;
let root: Root;
const event = (type: string, message: string, data?: Record<string, unknown>): WebEvent => ({ type, message, data, sessionId: 'test' });
function render(onTitleChange?: (id: string, title: string) => void) {
  act(() => root.render(<MemoryRouter><ChatPage activeSession="test" openSession={() => {}} windowBlocks={2} onTitleChange={onTitleChange} /></MemoryRouter>));
}
function button(label: string) {
  const element = [...host.querySelectorAll('button')].find((entry) => entry.textContent?.trim() === label);
  expect(element, `button ${label}`).toBeDefined();
  return element!;
}
function type(text: string) {
  act(() => {
    const input = host.querySelector('textarea')!;
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(input, text);
    input.setSelectionRange(text.length, text.length);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
}
async function settle() { await act(async () => { await new Promise((resolve) => setTimeout(resolve, 15)); }); }
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue({ width: 1024 } as DOMRect);
  Element.prototype.scrollIntoView = vi.fn();
  rpc.mockClear(); state.activityAgents = undefined; state.events = []; state.busy = false; state.bootstrapped = true; state.queued = []; state.todos = [];
  state.metadata = {};
  host = document.createElement('div'); document.body.append(host); root = createRoot(host);
});
afterEach(() => { act(() => root.unmount()); host.remove(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

describe('mounted external-store chat integration', () => {
  it('shows only the active route quota and restores ACP quota on reconnect', async () => {
    state.metadata = { acp: false, provider: 'native', acpProviderIds: ['peer', 'other'] };
    const usage = (usedPercent: number, acpProvider?: string) => event('usage-updated', '', {
      acpProvider,
      quota: { enabled: true, supported: true, windows: [{ label: 'weekly', usedPercent }] },
    });
    const route = (provider?: string) => event('acp-controls', '', { acp: !!provider, provider: provider ?? 'native' });
    const check = async (shown?: number) => {
      render();
      await settle();
      for (const percent of [71, 37]) {
        if (percent === shown) {
          expect(host.textContent).toContain(`${percent}%`);
        } else {
          expect(host.textContent).not.toContain(`${percent}%`);
        }
      }
    };
    state.events = [usage(71)];
    await check(71);
    state.events = [...state.events, route('peer'), usage(37, 'peer')];
    await check(37);
    state.events = [...state.events, route('other'), usage(37, 'peer'), usage(71)];
    await check();
    state.events = [...state.events, route('peer')];
    await check();
    state.events = [usage(37, 'peer'), route('peer')]; // snapshot precedes the live route state
    await check(37);
    state.events = [...state.events, event('usage-updated', '', { acpProvider: 'peer', quota: null })];
    await check();
    state.events = [...state.events, route(), usage(71)];
    await check(71);
  });

  it('reopens an ACP conversation without submitting another prompt or showing native controls', async () => {
    state.metadata = { acp: true, provider: 'peer', acpProviderIds: ['peer'] };
    state.events = [event('user', 'Read probe'), event('text-delta', 'Probe contents', { speakerLabel: 'peer [ACP]' }),
      event('usage-updated', 'parked-model', { promptTokens: 700 }),
      event('usage-updated', '', {
        acpProvider: 'peer', promptTokens: 42, contextInputTokens: 842, completionTokens: 21,
        estimatedContextTokens: 300, contextPercent: 3,
      })];
    render();
    await settle();
    expect(host.textContent).toContain('peer [ACP]');
    expect(host.textContent).toContain('Probe contents');
    expect(host.textContent).not.toContain('▪ plan');
    expect(host.textContent).not.toContain('Remote MCP');
    act(() => host.querySelector<HTMLButtonElement>('[title="Expand servers"]')!.click());
    const servers = host.querySelector('[data-slot="mcp-server-panel"]')!;
    const server = servers.querySelector<HTMLButtonElement>('button[aria-expanded]')!;
    expect(server.textContent).toContain('Delegated MCP');
    expect(servers.querySelector('[data-slot="mcp-status-icon"]')?.getAttribute('class')).not.toContain('--yca-success');
    expect(host.textContent).not.toContain('parked-model');
    expect(host.textContent).toContain('in 842 · out 21');
    expect(host.textContent).toContain('Context: 300 (3%)');
    expect(rpc.mock.calls.some(([method]) => method === 'session.input' || method === 'session.submit')).toBe(false);
  });

  it('renders the peer route with the server colors and keeps the configured speaker label', async () => {
    state.metadata = { acp: true, provider: 'peer', acpProviderIds: ['peer'] };
    const controls = (model: string, modelDark?: string) => event('acp-controls', '', {
      acp: true, provider: 'peer', model, options: [],
      routeStyle: { providerDark: '#abc123', providerLight: '#125025', modelDark, modelLight: '#243950' },
    });
    state.events = [controls('First model', '#abcdef'), event('text-delta', 'Answer', { speakerLabel: 'Configured ACP assistant' })];
    render();
    await settle();
    const route = (text: string) => [...host.querySelectorAll<HTMLElement>('span.yca-route-label')]
      .find((entry) => entry.textContent === text);
    expect(route('peer [ACP]')?.style.getPropertyValue('--yca-route-light')).toBe('#125025');
    expect(route('First model')?.style.getPropertyValue('--yca-route-dark')).toBe('#abcdef');
    expect(host.querySelector('.yca-turn-assistant .yca-speaker-label')?.textContent).toBe('Configured ACP assistant');

    state.events = [...state.events, controls('Second model', '#fedcba')];
    render();
    await settle();
    expect(route('First model')).toBeUndefined();
    expect(route('Second model')?.style.getPropertyValue('--yca-route-dark')).toBe('#fedcba');
    expect(host.querySelector('.yca-turn-assistant .yca-speaker-label')?.textContent).toBe('Configured ACP assistant');

    state.events = [...state.events, controls('')];
    render();
    await settle();
    expect(route('Second model')).toBeUndefined();
  });

  it('uses only advertised ACP choices and follows peer updates, including a reconnect with no options', async () => {
    state.metadata = { acp: true, provider: 'peer', acpProviderIds: ['peer'] };
    const options = [
      { id: 'm', category: 'mode', name: 'Peer mode', value: 'review', choices: [{ id: 'review', name: 'Review' }, { id: 'write', name: 'Write' }] },
      { id: 'engine', category: 'model', name: 'Peer engine', value: 'first', choices: [{ id: 'first', name: 'First' }, { id: 'second', name: 'Second' }] },
      { id: 'effort', category: 'thought_level', name: 'Effort', value: 'low', choices: [{ id: 'low', name: 'Low' }, { id: 'high', name: 'High' }] },
    ];
    const controls = (current: typeof options) => event('acp-controls', '', { acp: true, provider: 'peer', options: current });
    const select = (name: string) => {
      const label = [...host.querySelectorAll('label')].find((entry) => entry.textContent === name);
      return label?.control as HTMLSelectElement | undefined;
    };
    state.events = [controls(options)];
    render(); await settle();
    expect(select('Peer mode')?.value).toBe('review');
    expect(select('Peer engine')?.value).toBe('first');
    expect(select('Effort')?.value).toBe('low');
    rpc.mockRejectedValueOnce(new Error('ACP rejected the choice'));
    await act(async () => {
      const effort = select('Effort')!;
      effort.value = 'high';
      effort.dispatchEvent(new Event('change', { bubbles: true }));
    });
    expect(rpc).toHaveBeenCalledWith('acp.option.set', { id: 'test', provider: 'peer', option: 'effort', value: 'high' });
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('ACP rejected the choice');
    expect(select('Effort')?.value).toBe('low');
    expect(select('Effort')?.disabled).toBe(false);

    state.events = [...state.events, controls(options.map((option) => option.id === 'effort' ? { ...option, value: 'high' } : option))];
    render(); await settle();
    expect(select('Effort')?.value).toBe('high');
    state.events = [...state.events, controls([])];
    render(); await settle();
    expect(select('Effort')).toBeUndefined();
    expect(select('Permissions')).toBeUndefined();
    expect(rpc.mock.calls.some(([method]) => method === 'model.set' || method === 'mode.set')).toBe(false);
  });

  it('keeps ACP agent feedback and startup errors visible after the turn goes idle', async () => {
    state.events = [event('user', 'Help with this project'), event('status', 'working', { busy: true }),
      event('notice', 'The ACP agent refused the request.', { acpProvider: 'peer', level: 'WARN' }),
      event('error', 'Could not start ACP peer'), event('status', 'ready', { busy: false })];
    render(); await settle();
    expect(host.textContent).toContain('The ACP agent refused the request.');
    expect(host.textContent).toContain('Could not start ACP peer');
    expect(host.querySelector('button[title="Stop"]')).toBeNull();
  });
  it('renders executing tools with ordinal first and distinct subagent sources only in the modal', async () => {
    render(); await settle(); type('/executing-tools');
    await act(async () => button('Send').click());
    state.events = [event('transcript', '**Executing tools**\n\n'
      + '| ordinal | source | tool | command |\n|---|---|---|---|\n'
      + '| #7 | main | grep | grep |\n'
      + '| #7 | subagent: tests [child-1] | bash | sleep 23 |\n'
      + '| #7 | subagent: tests [child-2] | bash | sleep 24 |\n')];
    render(); await settle();
    const modal = host.querySelector('[role="dialog"][aria-label="Executing tools"]')!;
    expect(modal).not.toBeNull();
    expect([...modal.querySelectorAll('th')].map(cell => cell.textContent)).toEqual(['ordinal', 'source', 'tool', 'command']);
    expect(modal.textContent).toContain('subagent: tests [child-1]');
    expect(modal.textContent).toContain('subagent: tests [child-2]');
    expect(modal.textContent).toContain('sleep 23');
    await act(async () => modal.querySelector<HTMLButtonElement>('button[title="Close"]')!.click());
    expect(host.textContent).not.toContain('sleep 23');
  });

  it('uses the latest session title without transcript noise or first-message fallback overwrites', async () => {
    const onTitleChange = vi.fn();
    state.events = [event('user', 'Opening request')];
    render(onTitleChange); await settle();
    expect(onTitleChange).toHaveBeenLastCalledWith('test', 'Opening request');

    state.events = [...state.events, event('title-changed', 'Generated title')];
    render(onTitleChange); await settle();
    expect(onTitleChange).toHaveBeenLastCalledWith('test', 'Generated title');
    expect(host.querySelector('.yca-chat-scroll')?.textContent ?? host.textContent).not.toContain('Generated title');

    state.events = [...state.events, event('text-delta', 'Assistant response'),
      { ...event('title-changed', 'Wrong session title'), sessionId: 'other' }];
    render(onTitleChange); await settle();
    expect(onTitleChange).toHaveBeenLastCalledWith('test', 'Generated title');

    state.events = [...state.events, event('title-changed', 'Updated title')];
    render(onTitleChange); await settle();
    expect(onTitleChange).toHaveBeenLastCalledWith('test', 'Updated title');

    // The title event may leave the bounded live window while the conversation continues.
    state.events = [event('user', 'Opening request'), event('text-delta', 'Later response')];
    render(onTitleChange); await settle();
    expect(onTitleChange).toHaveBeenLastCalledWith('test', 'Updated title');
  });

  it.each(['fallback', 'live'])('applies thinking hide/show to recent subagent output without losing buffered text (%s)', async source => {
    const buffer = new SubagentActivityBuffer();
    const childEvents = [
      { ...event('subagent-started', 'task'), subagentId: 'child' },
      { ...event('text-delta', 'normal child output'), subagentId: 'child' },
      { ...event('thinking-delta', 'private child reasoning'), subagentId: 'child' },
    ];
    childEvents.forEach(entry => buffer.accept(entry));
    state.events = childEvents;
    if (source === 'live') { state.activityAgents = buffer.snapshot(); state.events = []; }
    const output = () => host.querySelector('section[aria-label="Active subagent recent output"] pre')?.textContent;
    render(); await settle();
    expect(output()).toBe('normal child output\nprivate child reasoning');
    state.events = [...state.events, event('settings', '', { showThinking: false })];
    render(); await settle();
    expect(output()).toBe('normal child output');
    expect(host.textContent).not.toContain('private child reasoning');
    state.events = [...state.events, event('settings', '', { showThinking: true })];
    render(); await settle();
    expect(output()).toBe('normal child output\nprivate child reasoning');
  });
  it('uses the web slash switch without changing normal reports and applies authoritative session settings', async () => {
    state.events = [
      { ...event('subagent-started', 'task', { subagentName: 'Worker' }), subagentId: 'child' },
      { ...event('text-delta', 'raw child feed'), subagentId: 'child' },
    ];
    render(); await settle();
    expect(host.querySelector('section[aria-label="Active subagent recent output"] pre')?.textContent).toBe('raw child feed');
    const selector = host.querySelector('select[aria-label="Subagent output"]') as HTMLSelectElement;
    act(() => { selector.value = 'separate'; selector.dispatchEvent(new Event('change', { bubbles: true })); });
    expect(rpc).toHaveBeenLastCalledWith('session.slash', { id: 'test', text: '/subagent-output separate' });
    state.events = [...state.events, event('settings', '', { subagentOutputMode: 'separate', subagentActivityVisibleAgents: 10 })];
    render(); await settle();
    expect(host.querySelector('section[aria-label="Active subagent recent output"]')).toBeNull();
    expect(host.textContent).toContain('raw child feed');
    expect(selector.value).toBe('separate');
    state.events = [...state.events,
      { ...event('subagent-completed', '## Preserved report\n\n[Report link](https://example.test/report)', { success: true }), subagentId: 'child' },
      event('settings', '', { subagentOutputMode: 'rolling', subagentActivityVisibleAgents: 0 }),
    ];
    render(); await settle();
    expect(host.querySelector('section[aria-label="Active subagent recent output"]')).toBeNull();
    expect(host.textContent).not.toContain('raw child feed');
    expect(host.textContent).toContain('Preserved report');
    expect(host.querySelector('a[href="https://example.test/report"]')).not.toBeNull();
  });
  it('renders the configured child header once alongside explicit name/state and Markdown summary', async () => {
    state.events = [{ ...event('subagent-invocation-changed', '## Child report\n\n**Verified** result', {
      state: 'budget_exhausted', invocation: 2, resumable: true, subagentName: 'Worker',
      startedAt: 123, speakerLabel: 'Configured child header', model: 'child-model',
    }), subagentId: 'child' }];
    render(); await settle();
    const labels = [...host.querySelectorAll('.yca-speaker-label')]
      .filter((element) => element.textContent === 'Configured child header');
    expect(labels).toHaveLength(1);
    expect(host.textContent).toContain('Worker');
    expect(host.textContent).toContain('budget exhausted');
    expect(host.textContent).toContain('invocation 2, resumable');
    expect(host.querySelector('h2')?.textContent).toBe('Child report');
    expect(host.querySelector('strong')?.textContent).toBe('Verified');
    expect(host.querySelector('[role="dialog"]')).toBeNull();
  });

  it('switches to named inline blocks with normal markdown, applied diffs, and reversible thinking visibility', async () => {
    const child = (type: string, message: string, data?: Record<string, unknown>) =>
      ({ ...event(type, message, data), subagentId: 'child', subagentName: 'Worker' });
    state.events = [child('subagent-started', 'the task', { subagentName: 'Worker' }),
      child('thinking-delta', 'private thought'), child('text-delta', '**child markdown**'),
      child('tool-started', 'edit_file', { ordinal: 1, args: '{"path":"demo.txt"}' }),
      child('tool-files-changed', 'edit_file', { ordinal: 1, files: [{ path: 'demo.txt', kind: 'update', oldText: 'before\n', newText: 'after\n' }] }),
      child('tool-finished', 'edit_file', { ordinal: 1, output: 'updated' }),
    ];
    render(); await settle();
    const selector = host.querySelector<HTMLSelectElement>('select[aria-label="Subagent output"]')!;
    act(() => { selector.value = 'inline'; selector.dispatchEvent(new Event('change', { bubbles: true })); });
    expect(rpc).toHaveBeenLastCalledWith('session.slash', { id: 'test', text: '/subagent-output inline' });
    state.events = [...state.events, event('settings', '', { subagentOutputMode: 'inline', showThinking: false, showToolOutput: 'shown', diffViewMode: 'simple' })];
    render(); await settle();
    const transcript = () => host.querySelector('section[aria-label="Worker transcript"]');
    expect(selector.value).toBe('inline');
    expect(host.querySelector('section[aria-label="Active subagent recent output"]')).toBeNull();
    expect(transcript()?.querySelector('strong')?.textContent).toBe('child markdown');
    expect(transcript()?.textContent).toContain('before');
    expect(transcript()?.textContent).toContain('after');
    expect(transcript()?.textContent).not.toContain('private thought');
    state.events = [...state.events, event('settings', '', { showThinking: true })];
    render(); await settle();
    const reasoning = transcript()?.querySelector<HTMLButtonElement>('button[aria-expanded="false"]');
    expect(reasoning).not.toBeNull();
    await act(async () => reasoning?.click());
    expect(transcript()?.textContent).toContain('private thought');
    state.events = [...state.events, child('subagent-completed', 'retained report', { success: true }),
      event('settings', '', { subagentOutputMode: 'rolling' })];
    render(); await settle();
    expect(transcript()).toBeNull();
    expect(host.textContent).toContain('retained report');
    state.events = [...state.events, event('settings', '', { subagentOutputMode: 'inline' })];
    render(); await settle();
    expect(transcript()?.querySelector('strong')?.textContent).toBe('child markdown');
  });

  it('reserves an opendiff tab before RPC and fills it from SSE without an app modal', async () => {
    const child = { document: document.implementation.createHTMLDocument(), opener: window, closed: false, close: vi.fn() };
    const open = vi.spyOn(window, 'open').mockImplementation(() => {
      expect(rpc.mock.calls.filter(([method]) => method === 'session.input')).toHaveLength(0);
      return child as unknown as Window;
    });
    await act(async () => render());
    type('/opendiff');
    await act(async () => button('Send').click());
    expect(open).toHaveBeenCalledOnce();
    expect(child.opener).toBeNull();
    // RPC has settled but the same session must remain locked until its HTML arrives.
    type('/opendiff');
    await act(async () => button('Send').click());
    expect(rpc.mock.calls.filter(([method]) => method === 'session.input')).toHaveLength(1);
    state.events = [event('web-command', '', { command: 'opendiff', html: '<script>highlight()</script>', path: '/session/diff.html' })];
    await act(async () => render());
    expect(child.document.querySelector('iframe')?.getAttribute('sandbox')).toBe('allow-scripts');
    expect(child.document.querySelector('iframe')?.srcdoc).toContain('highlight()');
    expect(host.querySelector('iframe, [role="dialog"]')).toBeNull();
  });

  it('offers an explicit Open diff button when the popup was blocked', async () => {
    const open = vi.spyOn(window, 'open').mockReturnValue(null);
    await act(async () => render());
    type('/opendiff');
    await act(async () => button('Send').click());
    state.events = [event('web-command', '', { command: 'opendiff', html: '<p>private diff</p>', path: '/session/diff.html' })];
    await act(async () => render());
    expect(host.textContent).toContain('Allow popups');
    expect(host.textContent).not.toContain('private diff');
    const child = { document: document.implementation.createHTMLDocument(), opener: window, closed: false, close: vi.fn() };
    open.mockReturnValue(child as unknown as Window);
    await act(async () => button('Open diff').click());
    expect(child.document.querySelector('iframe')?.srcdoc).toBe('<p>private diff</p>');
    expect(host.textContent).not.toContain('Allow popups');
  });

  it('does not reserve a tab for opendiff browser=false', async () => {
    const open = vi.spyOn(window, 'open').mockReturnValue(null);
    await act(async () => render());
    type('/opendiff browser=false');
    await act(async () => button('Send').click());
    expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text: '/opendiff browser=false' });
    expect(open).not.toHaveBeenCalled();
  });

  it('keeps applied diff layout independent of tool visibility without inferring changes from arguments', async () => {
    state.events = [
      event('tool-started', 'edit_file', { ordinal: 9, args: '{"path":"Demo.java","oldString":"requested","newString":"intent"}' }),
      event('tool-files-changed', 'edit_file', { ordinal: 9, files: [{ path: 'Demo.java', kind: 'update', oldText: 'class Before {}\n', newText: 'class After {}\n' }] }),
      event('tool-finished', 'edit_file', { ordinal: 9, output: 'Updated', success: true }),
    ];
    render(); await settle();
    expect(host.querySelector('[aria-label="Applied file changes"]')).not.toBeNull();
    act(() => host.querySelector<HTMLButtonElement>('.yca-tool-header')!.click());
    await act(async () => { await import('../assistant/tools/SplitDiff'); });
    await vi.waitFor(async () => {
      await settle();
      expect(host.querySelector('.diff-code-delete')?.textContent).toBe('class Before {}');
    });
    expect(host.querySelector('.diff-code-insert')?.textContent).toBe('class After {}');
    const select = host.querySelector<HTMLSelectElement>('[aria-label="Diff mode"]')!;
    expect(select.value).toBe('auto');
    act(() => { select.value = 'simple'; select.dispatchEvent(new Event('change', { bubbles: true })); });
    expect(rpc).toHaveBeenCalledWith('session.slash', { id: 'test', text: '/diff-view simple' });
    // The backend settings event is authoritative, just like a slash command typed in the composer.
    state.events = [...state.events, event('settings', '', { diffViewMode: 'simple' })];
    render(); await settle();
    expect(select.value).toBe('simple');
    expect(host.querySelector('.diff-split')).toBeNull();
    expect(host.querySelector('pre[aria-label="Applied diff for Demo.java"]')?.textContent).toContain('-class Before {}\n+class After {}');
    state.events = [...state.events, event('settings', '', { showToolOutput: 'hidden' })];
    render(); await settle();
    expect(host.querySelector('.yca-tool-card')).toBeNull();
    act(() => { select.value = 'side-by-side'; select.dispatchEvent(new Event('change', { bubbles: true })); });
    expect(host.querySelector('.diff-split')).toBeNull();
    expect(rpc).toHaveBeenCalledWith('session.slash', { id: 'test', text: '/diff-view side-by-side' });
    state.events = [...state.events, event('settings', '', { showToolOutput: 'shown', diffViewMode: 'side-by-side' })];
    render(); await settle();
    expect(host.querySelector('.diff-code-insert')?.textContent).toBe('class After {}');
    expect(host.querySelector('[aria-label="Applied file changes"]')?.textContent).not.toContain('requested');
  });

  it.each(['auto', 'side-by-side', 'simple'] as const)('gates requested, output and applied diffs by tool visibility in %s mode', async (diffViewMode) => {
    const patch = '--- a/file\n+++ b/file\n@@ -1 +1 @@\n-old\n+new\n';
    state.events = [
      event('tool-started', 'apply_patch', { ordinal: 1, args: JSON.stringify({ patch, other: 'PRIVATE_ARGUMENT' }) }),
      event('tool-files-changed', 'apply_patch', { ordinal: 1, files: [{ path: 'file', kind: 'update', oldText: 'old\n', newText: 'new\n' }] }),
      event('tool-finished', 'apply_patch', { ordinal: 1, output: 'PRIVATE_RESULT', success: false }),
      event('tool-started', 'external', { ordinal: 2, args: '{"secret":"PRIVATE_EXTERNAL"}' }),
      event('tool-finished', 'external', { ordinal: 2, output: patch, success: true }),
      event('settings', '', { diffViewMode, showToolOutput: 'collapsed' }),
    ];
    render(); await settle();
    await act(async () => { await import('../assistant/tools/SplitDiff'); });
    await settle();
    expect(host.querySelector<HTMLSelectElement>('[aria-label="Diff mode"]')?.value).toBe(diffViewMode);
    expect(host.querySelector('[aria-label="Tool request"], [aria-label="Tool result"], details')).toBeNull();
    expect(host.textContent).not.toContain('PRIVATE_RESULT');
    expect(host.textContent).not.toContain('PRIVATE_EXTERNAL');
    expect(host.querySelector('[data-slot="diff-viewer"]')).not.toBeNull();
    expect(host.querySelector('[aria-label="Requested patch"]')).not.toBeNull();
    expect(host.querySelector('[aria-label="Applied file changes"]')).not.toBeNull();
    expect(host.querySelector('[aria-label="External tool output"]')).not.toBeNull();
    state.events = [...state.events, event('settings', '', { showToolOutput: 'hidden' })];
    render(); await settle();
    expect(host.querySelector('.yca-tool-card, [data-slot="diff-viewer"]')).toBeNull();
    state.events = [...state.events, event('settings', '', { showToolOutput: 'shown' })];
    render(); await settle();
    expect(host.querySelector('[aria-label="Tool request"]')).not.toBeNull();
    expect(host.querySelector('[aria-label="Tool result"]')).not.toBeNull();
    expect(host.textContent).toContain('PRIVATE_RESULT');
    expect(host.querySelector('[data-slot="diff-viewer"]')).not.toBeNull();
  });

  it('initializes each mounted session to auto and restores its mode from settings', async () => {
    render(); await settle();
    const select = () => host.querySelector<HTMLSelectElement>('[aria-label="Diff mode"]')!;
    expect(select().value).toBe('auto');
    state.events = [event('settings', '', { diffViewMode: 'simple' })];
    render(); await settle();
    expect(select().value).toBe('simple');
    state.events = [...state.events, event('settings', '', { diffViewMode: 'invalid' })];
    render(); await settle();
    expect(select().value).toBe('simple');
    state.events = [];
    act(() => root.render(<MemoryRouter><ChatPage key="new-session" activeSession="new-session" openSession={() => {}} /></MemoryRouter>));
    await settle();
    expect(select().value).toBe('auto');
  });

  it('synchronizes a composer slash command back to the selector via settings', async () => {
    render(); await settle();
    type('/diff-view simple');
    await act(async () => button('Send').click());
    await settle();
    expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text: '/diff-view simple' });
    state.events = [...state.events, event('settings', '', { diffViewMode: 'simple' })];
    render(); await settle();
    expect(host.querySelector<HTMLSelectElement>('[aria-label="Diff mode"]')?.value).toBe('simple');
  });

  it('carries sandbox metadata to the permission warning and reloads it after selecting full_yolo', async () => {
    state.metadata = { permissionMode: 'YOLO', sandboxEnabled: true };
    render(); await settle();
    const select = host.querySelector<HTMLSelectElement>('select[title="Tool permission level for this session"]')!;
    expect(select.value).toBe('yolo');
    expect(select.nextElementSibling?.getAttribute('style')).toContain('color: var(--yca-warning)');
    state.metadata = { permissionMode: 'FULL_YOLO', sandboxEnabled: false };
    await act(async () => {
      select.value = 'full_yolo';
      select.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await settle();
    expect(rpc).toHaveBeenCalledWith('session.slash', { id: 'test', text: '/permissions full_yolo' });
    expect(select.value).toBe('full_yolo');
    expect(select.nextElementSibling?.getAttribute('style')).toContain('color: var(--yca-yolo)');
    expect(select.nextElementSibling?.textContent).toBe('!');
    expect(select.selectedOptions[0].textContent).toContain('not recommended');
  });

  it('renders captured server speaker labels once per feedback and keeps them through completion and replay', async () => {
    const render = () => act(() => root.render(<MemoryRouter><ChatPage activeSession="test" openSession={() => {}} windowBlocks={4} /></MemoryRouter>));
    const user = event('user', 'question', { speakerLabel: '[10:00:00] Mixed User' });
    state.events = [user,
      event('feedback-started', 'thinking', { startedAt: 1000, speakerLabel: '[10:00:01] model' }),
      event('thinking-delta', 'reason'),
      event('feedback-started', 'text', { startedAt: 2000, speakerLabel: '[10:00:02] model' }),
      event('text-delta', 'answer')];
    render(); await settle();
    const heading = host.querySelector('.yca-turn-assistant .yca-speaker-label')!;
    expect(heading.textContent).toBe('[10:00:02] model');
    expect(heading.classList.contains('opacity-60')).toBe(false);
    const labels = [...host.querySelectorAll('.yca-speaker-label')];
    expect(labels.map(label => label.textContent)).toEqual(['[10:00:00] Mixed User', '[10:00:01] model', '[10:00:02] model']);
    expect(labels.every(label => label.className === 'yca-speaker-label')).toBe(true);
    expect(labels[0].closest('.yca-turn-user')).not.toBeNull();
    expect(heading.closest('.yca-turn-assistant')).not.toBeNull();
    state.events = [...state.events, event('text-delta', ' complete'), event('turn-done', 'answer complete')];
    render(); await settle();
    expect([...host.querySelectorAll('div')].find(entry => entry.textContent === '[10:00:02] model')).toBe(heading);
    expect(host.textContent?.match(/\[10:00:02\] model/g)).toHaveLength(1);
    state.events = [user,
      event('thinking-delta', 'reason', { feedbackStart: true, startedAt: 1000, speakerLabel: '[10:00:01] model' }),
      event('text-delta', 'answer complete', { feedbackStart: true, startedAt: 2000, speakerLabel: '[10:00:02] model' })];
    render(); await settle();
    expect(host.textContent?.match(/\[10:00:02\] model/g)).toHaveLength(1);
    expect(host.textContent).toContain('[10:00:01] model');
  });

  it.each([
    { promptTokens: 100, contextInputTokens: 500, cacheReadTokens: 400, percent: 80 },
    { promptTokens: 0, contextInputTokens: 500, cacheReadTokens: 500, percent: 100 },
    { promptTokens: 500, cacheReadTokens: 400, percent: 80 },
  ])('renders full input consistently in the sidebar and status for %j', async ({ percent, ...data }) => {
    state.events = [event('usage-updated', '', data)];
    render(); await settle();
    const inputLabel = [...host.querySelectorAll('span')].find(entry => entry.textContent === 'tokens in')!;
    expect(inputLabel.parentElement?.textContent).toBe('tokens in500');
    const cacheLabel = [...host.querySelectorAll('span')].find(entry => entry.textContent === 'cached')!;
    expect(cacheLabel.parentElement?.textContent).toBe(`cached${data.cacheReadTokens} (${percent}%)`);
    expect(host.textContent).toContain(`in 500 (cached ${data.cacheReadTokens} (${percent}%))`);
    expect(state.events[0].data?.promptTokens).toBe(data.promptTokens);
  });

  it('expands sidebar MCP connection details and applies enabled-state colors', async () => {
    render(); await settle();
    act(() => host.querySelector<HTMLButtonElement>('[title="Expand servers"]')!.click());
    const panel = host.querySelector('[data-slot="mcp-server-panel"]')!;
    const server = panel.querySelector<HTMLButtonElement>('button[aria-expanded]')!;
    expect(server.getAttribute('aria-expanded')).toBe('false');
    expect(panel.querySelector('[data-slot="mcp-status-icon"]')?.getAttribute('class')).toContain('--yca-success');
    act(() => server.click());
    expect(panel.textContent).toContain('https://mcp.example.test/api');
    expect(server.getAttribute('aria-expanded')).toBe('true');
    act(() => server.click());
    expect(panel.textContent).not.toContain('https://mcp.example.test/api');
  });
  it('keeps the collapsed todo summary inside the header with progress visible and full text available', async () => {
    state.todos = [{ content: 'Finished task', status: 'completed' }, { content: 'Current task with a long description', status: 'in_progress' }];
    render(); await settle();
    const trigger = host.querySelector<HTMLButtonElement>('[title="Collapse todos"]')!;
    expect(trigger).not.toBeNull();
    act(() => trigger.click());
    const summary = host.querySelector('[data-slot="todo-collapsed-summary"]')!;
    expect(summary.parentElement).toBe(trigger);
    expect(summary.textContent).toBe('Current task with a long description');
    expect(summary.getAttribute('title')).toBe(summary.textContent);
    expect(summary.classList.contains('truncate')).toBe(true);
    expect(trigger.textContent).toContain('1/2');
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    expect(host.querySelector('[data-slot="todo-list"]')).toBeNull();
    act(() => trigger.click());
    expect(host.querySelector('[data-slot="todo-collapsed-summary"]')).toBeNull();
    expect(host.querySelector('[data-slot="todo-list"]')?.textContent).toContain('Finished task');
    expect(trigger.getAttribute('aria-expanded')).toBe('true');
  });
  it('keeps oversized malformed arguments available without unbounded runtime JSON recovery', async () => {
    const args = '{"content":"' + 'x'.repeat(1_000_001);
    state.events = [event('user', 'inspect'), event('tool-started', 'write_file', { ordinal: 1, args })];
    render(); await settle();
    expect(host.querySelector('[data-slot="tool-call"]')).not.toBeNull();
    act(() => host.querySelector<HTMLButtonElement>('[data-slot="tool-call-trigger"]')!.click());
    expect(host.textContent).toContain('too large for a structured preview');
    expect(state.events[1].data?.args).toBe(args);
  });
  it('keeps bootstrap blocking the composer until the authoritative snapshot arrives', async () => {
    state.bootstrapped = false; render(); await settle();
    expect(host.textContent).toContain('Loading conversation');
    expect(host.querySelector('textarea')!.readOnly).toBe(true);
    expect(button('Send').disabled).toBe(true);
    state.bootstrapped = true; render(); await settle();
    expect(host.querySelector('textarea')!.readOnly).toBe(false);
  });
  it('dispatches a new prompt through YCA and still queues while busy', async () => {
    state.busy = true; render(); await settle(); type('additional prompt');
    await act(async () => button('Send').click());
    expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text: 'additional prompt' });
    expect(host.querySelector('textarea')!.value).toBe('');
    await act(async () => button('■ Stop').click());
    expect(rpc).toHaveBeenCalledWith('session.cancel', { id: 'test' });
  });
  it('retains a tool disclosure and node identity when reasoning is hidden and history prepends', async () => {
    state.events = [event('user', 'latest'), event('tool-started', 'read', { ordinal: 1, args: '{"path":"file.txt"}' }),
      event('tool-finished', 'read', { ordinal: 1, output: 'exact output', success: true })];
    render(); await settle();
    const trigger = host.querySelector<HTMLButtonElement>('[data-slot="tool-call-trigger"]')!;
    act(() => trigger.click());
    expect(trigger.getAttribute('aria-expanded')).toBe('true');
    state.events = [event('user', 'earlier'), event('text-delta', 'earlier reply'), event('turn-done', ''), ...state.events];
    render(); await settle();
    expect(host.querySelector('[data-slot="tool-call-trigger"]')).toBe(trigger);
    expect(trigger.getAttribute('aria-expanded')).toBe('true');
  });
  it('restores the draft and displays a retryable dispatch failure', async () => {
    render(); await settle();
    rpc.mockImplementationOnce(async () => { throw new Error('offline'); });
    type('do not lose this');
    await act(async () => button('Send').click());
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('offline');
    expect(host.querySelector('textarea')!.value).toBe('do not lose this');
  });
  it.each(['correct', 'cancel'])('restores the original draft on routing disposition %s', async (disposition) => {
    render(); await settle();
    const draft = '  /hlep original spacing  ';
    type(draft);
    rpc.mockImplementationOnce(async () => ({ disposition }));
    await act(async () => button('Send').click());
    expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text: draft.trim() });
    expect(host.querySelector('textarea')!.value).toBe(draft);
    expect(host.querySelector('[role="alert"]')).toBeNull();
    expect(rpc).not.toHaveBeenCalledWith('session.slash', expect.anything());
    expect(rpc).not.toHaveBeenCalledWith('session.prompt', expect.anything());
  });
  it.each(['/tmp/file.txt inspect this', '/help/topic', '/help-extra', '/executing-tools/list', '/executing-tools-extra', '/hlep']) (
    'routes %s through unified input without opening command modals', async (text) => {
      render(); await settle(); type(text);
      await act(async () => button('Send').click());
      expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text });
      expect(rpc).not.toHaveBeenCalledWith('session.slash', expect.anything());
      expect(rpc).not.toHaveBeenCalledWith('session.prompt', expect.anything());
      expect(host.querySelector('[role="dialog"]')).toBeNull();
    });
  it('loads earlier display blocks without replacing the backend log', async () => {
    state.events = [event('user', 'first'), event('text-delta', 'first answer'), event('turn-done', ''), event('user', 'last'), event('text-delta', 'last answer')];
    render(); await settle();
    const before = JSON.stringify(state.events);
    const earlier = [...host.querySelectorAll('button')].find((entry) => entry.textContent?.includes('Load earlier'))!;
    act(() => earlier.click()); await settle();
    expect(host.textContent).toContain('first answer');
    expect(JSON.stringify(state.events)).toBe(before);
  });
  it('navigates into locally windowed prompts and pauses Follow without mutating history', async () => {
    vi.mocked(HTMLElement.prototype.getBoundingClientRect).mockImplementation(function (this: HTMLElement) {
      return { width: 1024, top: this.dataset.ycaKind === 'user' && this.textContent?.includes('first') ? -100 : 0, bottom: 100 } as DOMRect;
    });
    state.events = [event('user', 'first'), event('text-delta', 'first answer'), event('turn-done', ''), event('user', 'last'), event('text-delta', 'last answer')];
    render(); await settle();
    const before = JSON.stringify(state.events);
    expect(host.textContent).not.toContain('first answer');
    const previous = host.querySelector<HTMLButtonElement>('[aria-label="Previous user message"]')!;
    expect(previous.disabled).toBe(false);
    act(() => previous.click());
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 100)); });
    expect(host.textContent).toContain('first answer');
    expect(button('○ Follow')).toBeDefined();
    expect(host.querySelector('[aria-busy="true"]')).toBeNull();
    expect(JSON.stringify(state.events)).toBe(before);
  });
  it('contains absolutely positioned accessible todo status inside the sidebar scroll pane', async () => {
    state.todos = [{ content: 'Sidebar todo', status: 'pending' }];
    render(); await settle();
    const pane = host.querySelector('.overflow-y-auto.border-l')!;
    expect(pane.querySelector('.sr-only')).not.toBeNull();
    // Chrome layout coverage includes this absolute descendant: without a positioned scroll
    // container its overflow escapes to the document even though the sidebar itself scrolls.
    expect(pane.classList.contains('relative')).toBe(true);
  });
  it('selects a slash completion with Tab without dispatching it', async () => {
    render(); await settle(); type('/he');
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 170)); });
    expect(host.querySelector('[role="listbox"]')).not.toBeNull();
    const input = host.querySelector('textarea')!;
    await act(async () => { input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true })); });
    expect(input.value).toBe('/help');
    expect(rpc).not.toHaveBeenCalledWith('session.input', expect.anything());
    expect(host.querySelector('[role="listbox"]')).toBeNull();
    await act(async () => { input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })); });
    expect(rpc).toHaveBeenCalledWith('session.input', { id: 'test', text: '/help' });
  });
  it('dismisses completions on Escape until text changes and ignores IME Enter', async () => {
    render(); await settle(); type('/he');
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 170)); });
    const input = host.querySelector('textarea')!;
    act(() => input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })));
    expect(host.querySelector('[role="listbox"]')).toBeNull();
    act(() => input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: true, bubbles: true, cancelable: true })));
    expect(rpc).not.toHaveBeenCalledWith('session.input', expect.anything());
  });
  it('defaults streaming reasoning to collapsed, preserves a manual fold and leaves the source unchanged', async () => {
    state.events = [event('user', 'question'), event('thinking-delta', 'private reasoning')];
    render(); await settle();
    const trigger = host.querySelector<HTMLButtonElement>('[data-slot="reasoning-trigger"]')!;
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    expect(host.textContent).toContain('Thoughts: Collapsed');
    act(() => trigger.click());
    expect(trigger.getAttribute('aria-expanded')).toBe('true');
    act(() => trigger.click());
    state.events = [...state.events, event('thinking-delta', ' more')]; render(); await settle();
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    state.events = [...state.events, event('turn-done', 'answer')]; render(); await settle();
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    expect(state.events[1].message).toBe('private reasoning');
  });
  it('offers hidden, collapsed and expanded thoughts while preserving backend show/hide commands', async () => {
    state.events = [event('user', 'question'), event('thinking-delta', 'private reasoning'), event('turn-done', '')];
    render(); await settle();
    const choose = async (label: string) => {
      const trigger = [...host.querySelectorAll<HTMLButtonElement>('button')].find(entry => entry.textContent?.startsWith('Thoughts:'))!;
      act(() => trigger.click());
      const menu = host.querySelector('[role="menu"][aria-label="Thoughts visibility"]')!;
      const option = [...menu.querySelectorAll<HTMLButtonElement>('[role="menuitemradio"]')].find(entry => entry.textContent?.endsWith(label))!;
      await act(async () => option.click());
    };
    await choose('Expanded');
    expect(host.querySelector('[data-slot="reasoning-trigger"]')?.getAttribute('aria-expanded')).toBe('true');
    expect(rpc).toHaveBeenLastCalledWith('session.slash', { id: 'test', text: '/thinking show' });
    // A backend boolean update must not undo the locally selected disclosure posture.
    state.events = [...state.events, event('settings', '', { showThinking: true })]; render(); await settle();
    expect(host.textContent).toContain('Thoughts: Expanded');
    await choose('Collapsed');
    expect(host.querySelector('[data-slot="reasoning-trigger"]')?.getAttribute('aria-expanded')).toBe('false');
    await choose('Hidden');
    expect(host.querySelector('[data-slot="reasoning-root"]')).toBeNull();
    expect(rpc).toHaveBeenLastCalledWith('session.slash', { id: 'test', text: '/thinking hide' });
    await choose('Expanded');
    expect(host.querySelector('[data-slot="reasoning-trigger"]')?.getAttribute('aria-expanded')).toBe('true');
    expect(state.events[1].message).toBe('private reasoning');
  });
  it('honors slash-driven thought visibility and restores manual disclosure after hide/show', async () => {
    state.events = [event('user', 'question'), event('thinking-delta', 'private reasoning')];
    render(); await settle();
    act(() => host.querySelector<HTMLButtonElement>('[data-slot="reasoning-trigger"]')!.click());
    state.events = [...state.events, event('settings', '', { showThinking: false })]; render(); await settle();
    expect(host.querySelector('[data-slot="reasoning-root"]')).toBeNull();
    expect(host.textContent).toContain('Thoughts: Hidden');
    state.events = [...state.events, event('settings', '', { showThinking: true })]; render(); await settle();
    expect(host.textContent).toContain('Thoughts: Collapsed');
    expect(host.querySelector('[data-slot="reasoning-trigger"]')?.getAttribute('aria-expanded')).toBe('true');
  });
  it.each([false, true])('does not submit a draft when removing a queued prompt (confirmation %s)', async (confirmed) => {
    state.queued = ['queued prompt'];
    vi.stubGlobal('confirm', vi.fn(() => confirmed));
    render(); await settle(); type('unsent draft'); rpc.mockClear();
    await act(async () => host.querySelector<HTMLButtonElement>('[title="Remove this queued prompt"]')!.click());
    expect(rpc).not.toHaveBeenCalledWith('session.input', expect.anything());
    expect(host.querySelector('textarea')!.value).toBe('unsent draft');
    expect(rpc.mock.calls.some(([method]) => method === 'session.queuedRemove')).toBe(confirmed);
    vi.restoreAllMocks();
  });
  it('restores manual tool disclosure after hide/show without retaining hidden raw output DOM', async () => {
    state.events = [event('user', 'latest'), event('tool-started', 'read', { ordinal: 1 }), event('tool-finished', 'read', { ordinal: 1, output: 'output', success: true })];
    render(); await settle();
    act(() => host.querySelector<HTMLButtonElement>('[data-slot="tool-call-trigger"]')!.click());
    state.events = [...state.events, event('settings', '', { showToolOutput: 'hidden' })]; render(); await settle();
    expect(host.querySelector('[data-slot="tool-call"]')).toBeNull();
    state.events = [...state.events, event('settings', '', { showToolOutput: 'collapsed' })]; render(); await settle();
    expect(host.querySelector('[data-slot="tool-call-trigger"]')?.getAttribute('aria-expanded')).toBe('true');
  });
  it('flushes a continuously streaming open inline span at the maximum hold interval', async () => {
    vi.useFakeTimers();
    try {
      state.events = [event('user', 'question'), event('text-delta', 'prefix `open')];
      render();
      for (let i = 0; i < 22; i++) {
        state.events = [...state.events, event('text-delta', ' x')];
        await act(async () => { render(); await vi.advanceTimersByTimeAsync(100); });
      }
      expect(host.querySelector('[data-yca-kind="text"]')?.textContent).toContain('x x x x');
    } finally {
      vi.useRealTimers();
    }
  });
});
