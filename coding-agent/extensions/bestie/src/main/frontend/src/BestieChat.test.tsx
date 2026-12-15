import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport as configureTransport } from '@shared/api/transport';
import { BestieChat, sendBestieChat, type BestieChatRequest } from './BestieChat';

let container: HTMLDivElement;
let root: Root;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); configureTransport(); vi.restoreAllMocks(); vi.useRealTimers(); });

const projectsPath = '/api/bestie/foreground/projects';
const configureWebTransport = (transport: typeof fetch, catalog: unknown = { mode: 'legacy' }) => {
  configureTransport((path, init) => String(path) === projectsPath
    ? Promise.resolve(new Response(JSON.stringify(catalog))) : transport(path, init));
};

const command: BestieChatRequest = { requestId: 'stable-id', prompt: 'human prompt', send: true, resume: null,
  project: 'project', workingDir: '/work', provider: 'provider', model: 'literal-model', remember: null, profile: null };
const click = async (label: string) => { await act(async () => {
  const button = [...container.querySelectorAll('button')].find(value => value.textContent === label);
  expect(button).toBeDefined(); button!.click();
}); };
const type = async (label: string, value: string) => { await act(async () => {
  const input = container.querySelector<HTMLInputElement | HTMLTextAreaElement>(`[aria-label="${label}"]`)!;
  const setter = Object.getOwnPropertyDescriptor(input instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value')!.set!;
  setter.call(input, value); input.dispatchEvent(new Event('input', { bubbles: true }));
}); };

function deferredTransport(catalog?: unknown) {
  const calls: { body: BestieChatRequest; path: string; signal: AbortSignal | null | undefined; resolve: (value: Response) => void; reject: (error: Error) => void }[] = [];
  configureWebTransport(((path, init) => new Promise<Response>((resolve, reject) => {
    calls.push({ body: JSON.parse(init?.body as string) as BestieChatRequest, path: String(path), signal: init?.signal, resolve, reject });
  })) as typeof fetch, catalog);
  return calls;
}
const finish = async (call: ReturnType<typeof deferredTransport>[number], text: string) => {
  await act(async () => call.resolve(new Response(JSON.stringify({ requestId: call.body.requestId,
    status: 'complete', sessionId: 'owned-session', assistantTexts: [text] }))));
};
const startMain = async () => {
  await type('Prompt', 'Main');
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
};
const startSideAndCancel = async () => {
  await type('BTW question', 'Side');
  await act(async () => container.querySelector<HTMLInputElement>('[aria-label="BTW side question"] input[type=checkbox]')!.click());
  await click('Ask BTW');
  await click('Cancel BTW only (no model)');
};

const advance = async (millis: number) => { await act(async () => { await vi.advanceTimersByTimeAsync(millis); }); };
const respond = async (call: ReturnType<typeof deferredTransport>[number], value: unknown, status = 200) => {
  await act(async () => call.resolve(new Response(JSON.stringify(value), { status })));
};
const taskChallenge = (challengeId: string, prompt = `Full prompt for ${challengeId}\n<script>plain text</script>`, expiresInMillis = 120000) =>
  ({ status: 'pending', challengeId, prompt, options: ['Confirm', 'Cancel'], expiresInMillis });
const taskButtons = () => [...container.querySelectorAll<HTMLButtonElement>('[aria-label="Task confirmation"] button')];

const catalog = { mode: 'catalog', projects: [{ id: 'one', path: '/work/one' }, { id: 'two', path: '/work/two' }],
  defaultProject: 'two', allowCustomProjectDir: false };
const picker = () => container.querySelector<HTMLSelectElement>('select[aria-label="Project"]')!;
const choose = async (value: string) => { await act(async () => {
  picker().value = value;
  picker().dispatchEvent(new Event('change', { bubbles: true }));
}); };

it('shows configured route suggestions and defaults without sending default overrides', async () => {
  const calls = deferredTransport({ ...catalog, defaultProvider: 'first', defaultModel: 'one-model',
    providers: [{ id: 'first', models: ['one-model'] }, { id: 'second', models: ['two-model'] }], personas: [] });
  await act(async () => root.render(<BestieChat />));
  const input = (label: string) => container.querySelector<HTMLInputElement>(`[aria-label="${label}"]`)!;
  const browse = (label: string) => act(async () => container.querySelector<HTMLButtonElement>(`[aria-label="Browse ${label} choices"]`)!.click());
  const options = (label: string) => [...container.querySelectorAll<HTMLElement>(`[aria-label="${label} choices"] [role="option"]`)];
  const values = (label: string) => options(label).map(option => option.textContent);
  expect(container.querySelector('.bestie-chat-directory')?.textContent).toBe('/work/two');
  expect(input('Provider').placeholder).toBe('first');
  expect(input('Literal model').placeholder).toBe('one-model');
  await browse('Provider');
  expect(values('Provider')).toEqual(['first', 'second']);
  await browse('Literal model');
  expect(values('Literal model')).toEqual(['one-model']);
  expect(input('Persona')).toBeNull();
  await type('Literal model', 'old override');
  await browse('Provider');
  await act(async () => options('Provider')[1].click());
  await browse('Literal model');
  expect(values('Literal model')).toEqual(['two-model']);
  expect(input('Literal model').value).toBe('');
  await type('Provider', '');
  await startMain();
  expect(calls[0].body).toMatchObject({ project: 'two', provider: null, model: null, profile: null });
});
it('preselects the default but sends a chosen ID, pinning it during recovery and continuation', async () => {
  const calls = deferredTransport(catalog);
  await act(async () => root.render(<BestieChat />));
  expect(calls).toHaveLength(0);
  expect(picker().value).toBe('id:two');
  expect(picker().textContent).toContain('one (/work/one)');
  expect(picker().textContent).not.toContain('Custom absolute directory');
  expect(container.querySelector('[aria-label="Working directory"]')).toBeNull();
  await choose('id:one');
  await startMain();
  expect(calls[0].body).toMatchObject({ project: 'one', workingDir: null });
  expect(picker().closest('fieldset')!.disabled).toBe(true);
  await act(async () => calls[0].reject(new Error('Lost response')));
  await click('Inspect receipt (no model)');
  expect(calls[1].body).toEqual(calls[0].body);
  await finish(calls[1], 'Recovered');
  await click('Prepare another explicit turn');
  expect(picker().disabled).toBe(true);
  await startMain();
  expect(calls[2].body).toMatchObject({ project: 'one', resume: 'owned-session', workingDir: null });
  await finish(calls[2], 'Continued');
  await click('Prepare another explicit turn');
  await click('Start a new conversation');
  expect(picker().disabled).toBe(false);
  expect(container.querySelector<HTMLInputElement>('[aria-label="Resume session"]')!.value).toBe('');
});

it('only sends an absolute custom directory in the project field when opted in', async () => {
  const calls = deferredTransport({ ...catalog, allowCustomProjectDir: true });
  await act(async () => root.render(<BestieChat />));
  await choose('custom');
  await type('Custom project directory', '../relative');
  await startMain();
  expect(calls).toHaveLength(0);
  await type('Custom project directory', '/work/custom project');
  await click('Send explicit human turn');
  expect(calls[0].body).toMatchObject({ project: '/work/custom project', workingDir: null });
});

it('does not expose legacy free-form inputs when catalog loading fails', async () => {
  configureTransport(async () => new Response('{}', { status: 503 }));
  await act(async () => root.render(<BestieChat />));
  expect(container.textContent).toContain('Project catalog unavailable');
  expect(container.querySelector('[aria-label="Project"]')).toBeNull();
  await startMain();
  expect(container.querySelector<HTMLButtonElement>('button[type="submit"]')!.disabled).toBe(true);
});

it.each([null, 'saved-session'])('confirms and cancels separate fresh task challenges during %s without replaying the turn', async resume => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await advance(10000);
  expect(calls).toHaveLength(0);
  if (resume) { await type('Resume session', resume); }
  await startMain();
  expect(calls[0].path).toBe(`/api/bestie/foreground/${resume ? 'resume' : 'send'}`);
  await advance(500);
  expect(calls[1].path).toBe('/api/bestie/foreground/feedback');
  expect(calls[1].body).toEqual({ requestId: calls[0].body.requestId });
  await respond(calls[1], taskChallenge('first'));
  expect(container.querySelector('[aria-label="Task confirmation"] pre')!.textContent).toBe(taskChallenge('first').prompt);
  expect(container.querySelector('script')).toBeNull();
  await click('Confirm'); await click('Cancel'); await click('Confirm');
  expect(calls).toHaveLength(3);
  expect(calls[2].path).toBe('/api/bestie/foreground/feedback-answer');
  expect(calls[2].body).toEqual({ requestId: calls[0].body.requestId, challengeId: 'first', answer: 'Confirm' });
  expect(taskButtons().every(button => button.disabled)).toBe(true);
  await advance(1000);
  expect(calls).toHaveLength(3);
  await respond(calls[2], { status: 'accepted' });
  expect(taskButtons()).toHaveLength(0);
  expect(container.textContent).toContain('Confirm accepted. This does not mean the task mutation is complete');
  expect(container.textContent).not.toContain('Outcome: complete');
  // Even a lagging snapshot must not re-enable a single-use answer.
  await advance(1000); await respond(calls[3], taskChallenge('first'));
  expect(taskButtons()).toHaveLength(0);
  await advance(1000); await respond(calls[4], taskChallenge('second'));
  expect(taskButtons().every(button => !button.disabled)).toBe(true);
  await click('Cancel');
  expect(calls[5].body).toEqual({ requestId: calls[0].body.requestId, challengeId: 'second', answer: 'Cancel' });
  await respond(calls[5], { status: 'accepted' });
  expect(container.textContent).toContain('Cancel accepted. This does not mean the task mutation is complete');
  await finish(calls[0], 'Turn completed');
  await advance(300000);
  expect(calls).toHaveLength(6);
  expect(container.textContent).toContain('Turn completed');
});

it.each([400, 401, 409, 'lost', 'malformed'] as const)('fails closed on answer %s without retrying answers or sends', async outcome => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500); await respond(calls[1], taskChallenge('one'));
  await click('Confirm');
  if (outcome === 'lost') { await act(async () => calls[2].reject(new Error('Lost answer'))); }
  else { await respond(calls[2], { status: outcome === 'malformed' ? 'complete' : 'unavailable' }, typeof outcome === 'number' ? outcome : 200); }
  expect(container.textContent).toContain('answer rejected or outcome unknown');
  expect(taskButtons()).toHaveLength(0);
  await advance(300000);
  expect(calls).toHaveLength(3);
  expect(calls[2].signal!.aborted).toBe(true);
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  await finish(calls[0], 'Main still owns its outcome');
});

it.each([['poll', 'result'], ['poll', 'error'], ['answer', 'result'], ['answer', 'error']] as const)(
  'aborts and ignores stale %s %s on component unmount', async (lane, outcome) => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat key="old" />));
  await startMain(); await advance(500);
  if (lane === 'answer') { await respond(calls[1], taskChallenge('old')); await click('Confirm'); }
  const stale = calls.at(-1)!;
  await act(async () => root.render(<BestieChat key="new" />));
  expect(stale.signal!.aborted).toBe(true);
  if (outcome === 'error') { await act(async () => stale.reject(new Error('STALE'))); }
  else { await respond(stale, lane === 'poll' ? taskChallenge('STALE') : { status: 'accepted' }); }
  await advance(300000);
  expect(container.textContent).not.toContain('STALE');
  expect(container.textContent).not.toContain('Confirm accepted');
  expect(taskButtons()).toHaveLength(0);
  expect(calls).toHaveLength(lane === 'poll' ? 2 : 3);
});

it.each([['poll', 'result'], ['poll', 'error'], ['answer', 'result'], ['answer', 'error']] as const)(
  'does not publish stale %s %s or stop a new turn when the original send completes', async (lane, outcome) => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500);
  if (lane === 'answer') { await respond(calls[1], taskChallenge('old')); await click('Confirm'); }
  const stale = calls.at(-1)!;
  await finish(calls[0], 'Old main');
  expect(taskButtons()).toHaveLength(0);
  expect(stale.signal!.aborted).toBe(true);
  await click('Prepare another explicit turn'); await startMain();
  const main = calls.at(-1)!;
  await advance(500);
  await respond(calls.at(-1)!, taskChallenge('new', 'New turn confirmation'));
  if (outcome === 'error') { await act(async () => stale.reject(new Error('STALE'))); }
  else { await respond(stale, lane === 'poll' ? taskChallenge('STALE') : { status: 'accepted' }); }
  expect(container.textContent).not.toContain('STALE');
  expect(container.textContent).not.toContain('Confirm accepted');
  expect(container.textContent).toContain('New turn confirmation');
  await click('Cancel');
  expect(calls.at(-1)!.body).toEqual({ requestId: main.body.requestId, challengeId: 'new', answer: 'Cancel' });
  await respond(calls.at(-1)!, { status: 'accepted' });
  await finish(main, 'New main');
});

it('expires challenges locally and never refreshes or answers the same expired challenge', async () => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500); await respond(calls[1], taskChallenge('short', 'Short-lived', 100));
  expect(taskButtons()).toHaveLength(2);
  await advance(100);
  expect(taskButtons()).toHaveLength(0);
  expect(container.textContent).toContain('Task confirmation expired');
  await advance(900); await respond(calls[2], taskChallenge('short'));
  expect(taskButtons()).toHaveLength(0);
  await advance(1000); await respond(calls[3], taskChallenge('fresh'));
  expect(taskButtons()).toHaveLength(2);
  await finish(calls[0], 'Done');
});

it('ignores a snapshot already in flight when an answer is clicked and requires a fresh challenge afterwards', async () => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500); await respond(calls[1], taskChallenge('first'));
  await advance(1000);
  expect(calls[2].path).toBe('/api/bestie/foreground/feedback');
  await click('Confirm');
  await respond(calls[2], taskChallenge('second', 'Racing snapshot'));
  expect(container.textContent).not.toContain('Racing snapshot');
  expect(taskButtons().every(button => button.disabled)).toBe(true);
  await respond(calls[3], { status: 'accepted' });
  await advance(1000); await respond(calls[4], taskChallenge('second', 'Fresh second challenge'));
  expect(container.textContent).toContain('Fresh second challenge');
  expect(taskButtons().every(button => !button.disabled)).toBe(true);
  await click('Cancel');
  expect(calls[5].body).toMatchObject({ challengeId: 'second', answer: 'Cancel' });
  await respond(calls[5], { status: 'accepted' });
  await finish(calls[0], 'Done');
});

it('does not publish a late answer failure after its challenge expires', async () => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500); await respond(calls[1], taskChallenge('short', 'Short-lived', 100));
  await click('Confirm'); await advance(100);
  await act(async () => calls[2].reject(new Error('Late answer failure')));
  expect(container.textContent).toContain('Task confirmation expired');
  expect(container.textContent).not.toContain('answer rejected');
  await advance(900); await respond(calls[3], taskChallenge('next'));
  expect(taskButtons()).toHaveLength(2);
  await finish(calls[0], 'Done');
});

it.each(['/btw side question', '/btw-cancel'])('does not poll task confirmations for a top-level %s command', async prompt => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', prompt);
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  await advance(300000);
  expect(calls).toHaveLength(1);
  expect(calls[0].path).toBe(`/api/bestie/foreground/${prompt === '/btw-cancel' ? 'btw-cancel' : 'btw'}`);
  await finish(calls[0], 'Done');
});

it.each(['idle', 'unavailable', 'malformed', 'unauthorized', 'lost'] as const)('handles feedback %s without dispatching model work or an answer', async outcome => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500);
  if (outcome === 'lost') { await act(async () => calls[1].reject(new Error('Lost poll'))); }
  else { await respond(calls[1], outcome === 'malformed' ? { ...taskChallenge('bad'), options: ['yes'] }
    : { status: outcome }, outcome === 'unauthorized' ? 401 : 200); }
  expect(taskButtons()).toHaveLength(0);
  if (outcome === 'idle') {
    await advance(1000); expect(calls).toHaveLength(3);
    await respond(calls[2], taskChallenge('after-idle'));
    expect(taskButtons()).toHaveLength(2);
  } else {
    expect(container.textContent).toContain('Task confirmations unavailable');
    await advance(300000); expect(calls).toHaveLength(2);
  }
  await finish(calls[0], 'Done');
});

it('bounds polling lifetime, aborts a hung feedback fetch, and never polls receipt inspection', async () => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await advance(500);
  await advance(299500);
  expect(calls).toHaveLength(2);
  expect(calls[1].signal!.aborted).toBe(true);
  expect(container.textContent).toContain('polling ended');
  await respond(calls[1], taskChallenge('TOO LATE'));
  expect(taskButtons()).toHaveLength(0);
  await act(async () => calls[0].reject(new Error('Lost send')));
  await click('Inspect receipt (no model)');
  expect(calls[2].path).toBe('/api/bestie/foreground/receipt');
  await advance(300000); expect(calls).toHaveLength(3);
  await finish(calls[2], 'Inspected');
});

it.each(['result', 'error'] as const)('fences stale BTW/cancel %s and finally across turn replacement without blocking new attempts', async outcome => {
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await startSideAndCancel();
  await finish(calls[0], 'First main');
  await click('Prepare another explicit turn');
  expect(container.textContent).not.toContain('BTW request ID:');
  expect(container.textContent).not.toContain('Cancellation ID:');
  await startMain(); await startSideAndCancel();
  expect(calls).toHaveLength(6);
  if (outcome === 'result') {
    await finish(calls[1], 'STALE SIDE'); await finish(calls[2], 'STALE CANCEL');
  } else {
    await act(async () => { calls[1].reject(new Error('STALE SIDE')); calls[2].reject(new Error('STALE CANCEL')); });
  }
  expect(container.textContent).not.toContain('STALE');
  expect(container.textContent).not.toContain('Cancellation receipt:');
  expect(container.textContent).not.toContain('Cancellation outcome unknown');
  for (const label of ['Inspect BTW receipt (no model)', 'Retry BTW (same ID)', 'Inspect cancellation receipt', 'Retry cancellation (same ID)']) {
    expect([...container.querySelectorAll('button')].find(button => button.textContent === label)!.disabled).toBe(true);
  }
  await click('Retry BTW (same ID)'); await click('Retry cancellation (same ID)');
  expect(calls).toHaveLength(6);
  await finish(calls[4], 'Current side'); await finish(calls[5], 'Current cancellation');
  expect(container.textContent).toContain('Current side');
  expect(container.textContent).toContain('Cancellation receipt: complete');
  await click('Inspect BTW receipt (no model)'); await click('Inspect cancellation receipt');
  expect(calls[6].body).toEqual(calls[4].body); expect(calls[6].path).toBe('/api/bestie/foreground/receipt');
  expect(calls[7].body).toEqual(calls[5].body); expect(calls[7].path).toBe('/api/bestie/foreground/receipt');
  await finish(calls[6], 'Inspected side'); await finish(calls[7], 'Inspected cancellation');
  await click('Retry BTW (same ID)'); await click('Retry cancellation (same ID)');
  expect(calls[8].body).toEqual(calls[4].body); expect(calls[8].path).toBe(calls[4].path);
  expect(calls[9].body).toEqual(calls[5].body); expect(calls[9].path).toBe(calls[5].path);
  await finish(calls[8], 'Retried side'); await finish(calls[9], 'Retried cancellation');
  await finish(calls[3], 'Second main');
  expect(container.textContent).toContain('Second main');
});

it.each(['result', 'error'] as const)('ignores all old component %s/finally after unmount and remount', async outcome => {
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat key="old" />));
  await startMain(); await startSideAndCancel();
  await act(async () => root.render(<BestieChat key="new" />));
  await startMain(); await startSideAndCancel();
  for (const call of calls.slice(0, 3)) {
    if (outcome === 'result') { await finish(call, 'STALE COMPONENT'); }
    else { await act(async () => call.reject(new Error('STALE COMPONENT'))); }
  }
  expect(container.textContent).not.toContain('STALE');
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  await click('Retry explicit human send (same ID)'); await click('Retry BTW (same ID)'); await click('Retry cancellation (same ID)');
  expect(calls).toHaveLength(6);
  await finish(calls[3], 'Current main'); await finish(calls[4], 'Current side'); await finish(calls[5], 'Current cancel');
  expect(container.textContent).toContain('Current main'); expect(container.textContent).toContain('Current side');
});

it('keeps BTW and cancellation ownership when the foreground receipt is inspected or retried with the same ID', async () => {
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain(); await startSideAndCancel();
  await act(async () => calls[0].reject(new Error('Lost foreground response')));
  await click('Inspect receipt (no model)');
  expect(calls[3].body).toEqual(calls[0].body);
  expect(calls[3].path).toBe('/api/bestie/foreground/receipt');
  await finish(calls[1], 'Side survives foreground inspection');
  await finish(calls[2], 'Cancellation survives foreground inspection');
  expect(container.textContent).toContain('Side survives foreground inspection');
  expect(container.textContent).toContain('Cancellation receipt: complete');
  await finish(calls[3], 'Inspected foreground');
  await click('Retry explicit human send (same ID)');
  expect(calls[4].body).toEqual(calls[0].body);
  expect(calls[4].path).toBe(calls[0].path);
  expect(container.textContent).toContain('Side survives foreground inspection');
  expect(container.textContent).toContain('Cancellation receipt: complete');
  await finish(calls[4], 'Retried foreground');
});

it('mounts and edits without a request or model action', async () => {
  const transport = vi.fn(); configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', 'explicit human prompt');
  expect(transport).not.toHaveBeenCalled();
  const button = [...container.querySelectorAll('button')].find(value => value.textContent === 'Send explicit human turn')!;
  expect(button.disabled).toBe(true);
});

it('keeps the exact ID and input after a lost response; receipt inspection is separate and model-free', async () => {
  const calls: { path: string; body: BestieChatRequest }[] = [];
  configureWebTransport((async (path, init) => {
    const body = JSON.parse(init?.body as string) as BestieChatRequest;
    calls.push({ path: String(path), body });
    if (calls.length === 1) { throw new Error('Lost response'); }
    return new Response(JSON.stringify({ requestId: body.requestId, status: 'complete', sessionId: 'owned-session',
    assistantTexts: ['**Recovered**\n\n<script>not HTML</script>'] }));
}) as typeof fetch, { mode: 'legacy', personas: ['trusted-persona'] });
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', 'explicit human prompt'); await type('Provider', 'provider'); await type('Literal model', 'literal-model');
  await type('Persona', 'trusted-persona');
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  expect(calls).toHaveLength(1);
  expect(calls[0].path).toBe('/api/bestie/foreground/send');
expect(calls[0].body).toMatchObject({ prompt: 'explicit human prompt', send: true, provider: 'provider', model: 'literal-model', resume: null, profile: 'trusted-persona' });
  expect(calls[0].body.requestId).toMatch(/^[a-f0-9-]+$/);
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  await click('Inspect receipt (no model)');
  expect(calls[1].path).toBe('/api/bestie/foreground/receipt');
  expect(calls[1].body).toEqual(calls[0].body);
  expect(container.querySelector('script')).toBeNull();
  expect(container.querySelector('.bestie-chat-reply .aui-md strong')?.textContent).toBe('Recovered');
  await click('Retry explicit human send (same ID)');
  expect(calls[2]).toEqual(calls[0]);
  await click('Prepare another explicit turn');
  expect(container.querySelector('.bestie-chat-reply .aui-md strong')?.textContent).toBe('Recovered');
  expect(container.querySelector<HTMLInputElement>('[aria-label="Resume session"]')!.value).toBe('owned-session');
  expect(container.querySelector<HTMLInputElement>('input[type=checkbox]')!.checked).toBe(false);
  expect(calls).toHaveLength(3);
});

it('supports CLI resume arguments and sends no credentials in URLs; never retries automatically', async () => {
  const transport = vi.fn(async (_path, init) => {
    expect(init).toMatchObject({ method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error' });
    return new Response(JSON.stringify({ requestId: 'stable-id', status: 'uncertain', sessionId: 'owned', assistantTexts: [] }));
  });
  configureWebTransport(transport as typeof fetch);
  expect(await sendBestieChat({ ...command, resume: 'owned' })).toMatchObject({ status: 'uncertain' });
  expect(transport).toHaveBeenCalledTimes(1);
  expect(transport.mock.calls[0][0]).toBe('/api/bestie/foreground/resume');
  expect(JSON.parse(transport.mock.calls[0][1]?.body as string)).toEqual({ ...command, resume: 'owned' });
});

it.each([
  ['admission-denied', 'Check the project, session, and routing options'],
  ['foreground-busy', 'foreground turn limit'],
  ['authorization-lost', 'Restore your Bestie access'],
  ['private server detail', 'Review the request'],
  [undefined, 'Review the request'],
])('announces a definitive rejection (%s) and returns to an editable draft without sending', async (rejectionReason, guidance) => {
  vi.useFakeTimers();
  const calls = deferredTransport(catalog);
  await act(async () => root.render(<BestieChat />));
  await choose('id:one');
  await type('Provider', 'invalid-provider');
  await startMain();
  await respond(calls[0], { requestId: calls[0].body.requestId, status: 'rejected', sessionId: '', assistantTexts: [], rejectionReason }, 400);
  const alert = container.querySelector('[role="alert"]')!.textContent;
  expect(alert).toContain('Foreground turn rejected. No model turn was sent.');
  expect(alert).toContain(guidance);
  expect(alert).not.toContain('private server detail');
  expect(container.textContent).not.toContain('Retry explicit human send (same ID)');
  await click('Return to draft');
  expect(container.querySelector('[role="alert"]')).toBeNull();
  expect(picker().value).toBe('id:one');
  expect(container.querySelector<HTMLTextAreaElement>('[aria-label="Prompt"]')!.value).toBe('Main');
  expect(container.querySelector<HTMLInputElement>('[aria-label="Provider"]')!.value).toBe('invalid-provider');
  expect(container.querySelector<HTMLInputElement>('input[type=checkbox]')!.checked).toBe(false);
  await click('Send explicit human turn');
  await advance(2000);
  expect(calls).toHaveLength(1);
  await type('Provider', 'corrected-provider');
  await startMain();
  expect(calls[1].body).toMatchObject({ provider: 'corrected-provider', project: 'one', prompt: 'Main' });
  expect(calls[1].body.requestId).not.toBe(calls[0].body.requestId);
  await finish(calls[1], 'Accepted');
});

it.each(['network', 'non-json', 'wrong-id', 'untrusted-http-rejection'])('announces %s as unknown and recovers only the identical request', async kind => {
  vi.useFakeTimers();
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain();
  const rejection = { requestId: calls[0].body.requestId, status: 'rejected', sessionId: '', assistantTexts: [] };
  if (kind === 'network') { await act(async () => calls[0].reject(new Error('private transport detail'))); }
  else if (kind === 'non-json') { await act(async () => calls[0].resolve(new Response('private transport detail', { status: 503 }))); }
  else if (kind === 'wrong-id') { await respond(calls[0], { ...rejection, requestId: 'other-id' }, 400); }
  else { await respond(calls[0], rejection, 503); }
  const alert = () => container.querySelector('[role="alert"]')?.textContent;
  expect(alert()).toContain('outcome unknown');
  expect(alert()).toContain('same ID and input');
  expect(alert()).not.toContain('private transport detail');
  expect(container.textContent).not.toContain('Return to draft');
  expect(container.querySelector<HTMLDetailsElement>('[aria-label="Turn recovery"]')!.open).toBe(true);
  await advance(2000);
  expect(calls).toHaveLength(1);
  await click('Inspect receipt (no model)');
  expect(calls[1].path).toBe('/api/bestie/foreground/receipt');
  expect(calls[1].body).toEqual(calls[0].body);
  await respond(calls[1], { error: 'private inspection detail' }, 503);
  expect(alert()).toContain('receipt inspection failed; the outcome could not be verified');
  expect(alert()).not.toContain('private inspection detail');
  await click('Retry explicit human send (same ID)');
  expect(calls[2].body).toEqual(calls[0].body);
  expect(calls[2].path).toBe(calls[0].path);
  await finish(calls[2], 'Recovered');
  expect(alert()).toBeUndefined();
});

it('gives specific safe guidance for a request binding conflict without opening the draft', async () => {
  const calls = deferredTransport();
  await act(async () => root.render(<BestieChat />));
  await startMain();
  await respond(calls[0], { error: 'request-input-mismatch', detail: 'private binding detail' }, 409);
  expect(container.querySelector('[role="alert"]')!.textContent).toContain('recover the original input');
  expect(container.textContent).not.toContain('private binding detail');
  expect(container.textContent).not.toContain('Return to draft');
  expect(calls).toHaveLength(1);
});

it('does not offer a new request identity for an uncertain outcome', async () => {
  configureWebTransport((async (_path, init) => {
    const body = JSON.parse(init?.body as string) as BestieChatRequest;
    return new Response(JSON.stringify({ requestId: body.requestId, status: 'uncertain', sessionId: '', assistantTexts: [] }));
  }) as typeof fetch);
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', 'human prompt');
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  expect(container.textContent).toContain('may have billed');
  expect(container.textContent).not.toContain('Prepare another explicit turn');
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
});

it('sends only a separately consented BTW while main input remains busy and never changes its route', async () => {
  const calls: { path: string; body: BestieChatRequest }[] = [];
  let finishMain!: (value: Response) => void;
  configureWebTransport((async (path, init) => {
    const body = JSON.parse(init?.body as string) as BestieChatRequest;
    calls.push({ path: String(path), body });
    if (calls.length === 1) { return new Promise<Response>(resolve => { finishMain = resolve; }); }
    return new Response(JSON.stringify({ requestId: body.requestId, status: 'complete', sessionId: 'active-session', assistantTexts: ['Side answer'] }));
  }) as typeof fetch);
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', 'Main prompt'); await type('Provider', 'provider'); await type('Literal model', 'literal-model');
  await type('Remember directive', 'Main-only human authority');
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  expect(calls).toHaveLength(1);
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  await type('BTW question', 'Side question');
  await click('Ask BTW');
  expect(calls).toHaveLength(1);
  await act(async () => container.querySelector<HTMLInputElement>('[aria-label="BTW side question"] input[type=checkbox]')!.click());
  await click('Ask BTW');
  expect(calls).toHaveLength(2);
  expect(calls[1].path).toBe('/api/bestie/foreground/btw');
  expect(calls[1].body).toEqual({ ...calls[0].body, requestId: calls[1].body.requestId,
    prompt: '/btw Side question', resume: `request:${calls[0].body.requestId}`, remember: null });
  expect(calls[1].body.requestId).not.toBe(calls[0].body.requestId);
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  expect(container.textContent).toContain('Side answer');
  await click('Retry BTW (same ID)');
  expect(calls[2]).toEqual(calls[1]);
  await act(async () => finishMain(new Response(JSON.stringify({ requestId: calls[0].body.requestId,
    status: 'complete', sessionId: 'active-session', assistantTexts: ['Main answer'] }))));
  expect(container.textContent).toContain('Main answer');
});

it('cancels only BTW with a separate stable model-free receipt while both requests remain pending', async () => {
  const calls: { path: string; body: BestieChatRequest }[] = [];
  let finishMain!: (value: Response) => void;
  let finishSide!: (value: Response) => void;
  configureWebTransport((async (path, init) => {
    const body = JSON.parse(init?.body as string) as BestieChatRequest;
    calls.push({ path: String(path), body });
    if (calls.length === 1) { return new Promise<Response>(resolve => { finishMain = resolve; }); }
    if (calls.length === 2) { return new Promise<Response>(resolve => { finishSide = resolve; }); }
    return new Response(JSON.stringify({ requestId: body.requestId, status: 'complete', sessionId: 'active', assistantTexts: [] }));
  }) as typeof fetch);
  await act(async () => root.render(<BestieChat />));
  await type('Prompt', 'Main');
  await act(async () => container.querySelector<HTMLInputElement>('input[type=checkbox]')!.click());
  await click('Send explicit human turn');
  await type('BTW question', 'Side');
  await act(async () => container.querySelector<HTMLInputElement>('[aria-label="BTW side question"] input[type=checkbox]')!.click());
  await click('Ask BTW');
  await click('Cancel BTW only (no model)');
  expect(calls).toHaveLength(3);
  expect(calls[2].path).toBe('/api/bestie/foreground/btw-cancel');
  expect(calls[2].body).toEqual({ ...calls[1].body, requestId: calls[2].body.requestId, prompt: '/btw-cancel' });
  expect(calls[2].body.requestId).not.toBe(calls[1].body.requestId);
  expect(container.querySelector('fieldset')!.disabled).toBe(true);
  await click('Retry cancellation (same ID)');
  expect(calls[3]).toEqual(calls[2]);
  await act(async () => {
    finishSide(new Response(JSON.stringify({ requestId: calls[1].body.requestId, status: 'uncertain', sessionId: 'active', assistantTexts: [] })));
    finishMain(new Response(JSON.stringify({ requestId: calls[0].body.requestId, status: 'complete', sessionId: 'active', assistantTexts: ['Main survived'] })));
  });
  expect(container.textContent).toContain('Main survived');
});
