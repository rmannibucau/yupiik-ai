import { useEffect, useId, useRef, useState } from 'react';
import { webFetch } from '@shared/api/transport';
import { MarkdownContent } from '@shared/components/MarkdownContent';

export type BestieChatInput = {
  prompt: string; send: true; resume: string | null; project: string | null;
  workingDir: string | null; provider: string | null; model: string | null; remember: string | null; profile: string | null;
};
export type BestieChatRequest = BestieChatInput & { requestId: string };
export type BestieChatReceipt = {
  requestId: string; status: 'complete' | 'not-sent' | 'rejected' | 'uncertain' | 'absent';
  sessionId: string; assistantTexts: string[];
  rejectionReason?: string;
};
function rejectionMessage(receipt: BestieChatReceipt) {
  switch (receipt.rejectionReason) {
    case 'admission-denied': return 'Check the project, session, and routing options before sending again.';
    case 'authorization-lost': return 'Restore your Bestie access before sending again.';
    case 'foreground-busy': return 'Bestie is at its foreground turn limit. Wait for other turns to finish before sending again.';
    case 'side-target-unavailable': return 'The active turn is unavailable for this BTW action.';
    default: return 'Review the request before sending again.';
  }
}
const receiptRecovery = 'Keep the request ID and exact input. Inspect the receipt or retry only with that same ID and input. Do not start a replacement request.';
class RequestInputMismatch extends Error {}
function receiptFailure(action: string, failure: unknown, inspect: boolean) {
  return failure instanceof RequestInputMismatch
    ? `${action}: request ID is bound to different input. Keep the ID and recover the original input; do not start a replacement request.`
    : `${action}: ${inspect ? 'receipt inspection failed; the outcome could not be verified' : 'outcome unknown; no usable receipt was received'}. ${receiptRecovery}`;
}
type TaskChallenge = { challengeId: string; prompt: string; expiresAt: number; used: boolean };
type ChatChoices = {
  providers?: { id: string; models: string[] }[];
  personas?: string[];
  defaultProvider?: string | null;
  defaultModel?: string | null;
  defaultWorkingDir?: string | null;
};
type ProjectCatalog = ChatChoices & ({ mode: 'legacy' } | {
  mode: 'catalog'; projects: { id: string; path: string }[]; defaultProject: string | null; allowCustomProjectDir: boolean;
});
const projectsPath = '/api/bestie/foreground/projects';

async function loadProjects(signal: AbortSignal): Promise<ProjectCatalog> {
  const response = await webFetch(projectsPath, {
    method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error', signal,
  });
  if (!response.ok) { throw new Error('Project catalog unavailable'); }
  const value = await response.json() as ProjectCatalog | null;
  if ((value?.providers !== undefined && (!Array.isArray(value.providers) || !value.providers.every(provider =>
    provider && typeof provider.id === 'string' && Array.isArray(provider.models) && provider.models.every(model => typeof model === 'string'))))
    || (value?.personas !== undefined && (!Array.isArray(value.personas) || !value.personas.every(persona => typeof persona === 'string')))) {
    throw new Error('Invalid chat choices');
  }
  if (value?.mode === 'legacy') { return value; }
  if (value?.mode === 'catalog' && Array.isArray(value.projects) && typeof value.allowCustomProjectDir === 'boolean'
      && value.projects.every(project => project && typeof project.id === 'string' && typeof project.path === 'string')
      && (value.defaultProject === null || value.projects.some(project => project.id === value.defaultProject))) {
    return value;
  }
  throw new Error('Invalid project catalog');
}

const absoluteDirectory = /^(?:\/|[a-z]:[\\/]|\\\\[^\\/]+[\\/][^\\/]+)/i;

function ChatChoice({ label, ariaLabel = label, value, onChange, choices, placeholder }: {
  label: string; ariaLabel?: string; value: string; onChange: (value: string) => void; choices: string[]; placeholder?: string;
}) {
  const id = useId();
  return <label>{label}<input aria-label={ariaLabel} list={id} value={value} placeholder={placeholder} autoComplete="off"
    onChange={event => onChange(event.target.value)} />
    <datalist id={id}>{choices.map(choice => <option key={choice} value={choice} />)}</datalist>
  </label>;
}

function ChatTurn({ command, receipt, busy }: { command: BestieChatRequest; receipt?: BestieChatReceipt; busy?: boolean }) {
  return <article className="bestie-chat-turn">
    <div className="bestie-chat-user"><strong>You</strong><p>{command.prompt}</p></div>
    {receipt?.assistantTexts.length ? <div className="bestie-chat-reply"><strong>Bestie</strong>
      {receipt.assistantTexts.map((text, index) => <MarkdownContent key={index} content={text} variant="assistant" />)}</div> : null}
    {busy && <p role="status">Waiting for Bestie...</p>}
  </article>;
}

/** Uses the already paired same-origin transport. Never auto-retries or invokes ordinary YCA RPC. */
export async function sendBestieChat(command: BestieChatRequest, inspect = false): Promise<BestieChatReceipt> {
  const response = await webFetch(`/api/bestie/foreground/${inspect ? 'receipt' : command.prompt === '/btw-cancel' ? 'btw-cancel' : command.prompt.startsWith('/btw ') ? 'btw' : command.resume === null ? 'send' : 'resume'}`, {
    method: 'POST', headers: { 'content-type': 'application/json' },
    credentials: 'omit', cache: 'no-store', redirect: 'error', body: JSON.stringify(command),
  });
  const value: unknown = await response.json();
  if (typeof value !== 'object' || value === null) { throw new Error('Receipt unavailable'); }
  if (response.status === 409 && 'error' in value && value.error === 'request-input-mismatch') {
    throw new RequestInputMismatch();
  }
  const receipt = value as BestieChatReceipt;
  if (receipt.requestId !== command.requestId || !['complete', 'not-sent', 'rejected', 'uncertain', 'absent'].includes(receipt.status)
      || typeof receipt.sessionId !== 'string' || !Array.isArray(receipt.assistantTexts)
      || !receipt.assistantTexts.every(text => typeof text === 'string') || (!response.ok && !(response.status === 400 && receipt.status === 'rejected'))
      || (receipt.status === 'rejected' && (receipt.sessionId !== '' || receipt.assistantTexts.length !== 0))) {
    throw new Error('Receipt unavailable');
  }
  return receipt;
}

/** Mount/navigation is model-free. The parent supplies this as an optional foreground page after pairing. */
export function BestieChat() {
  const [prompt, setPrompt] = useState('');
  const [resume, setResume] = useState('');
  const [project, setProject] = useState('');
  const [workingDir, setWorkingDir] = useState('');
  const [catalog, setCatalog] = useState<ProjectCatalog>();
  const [catalogError, setCatalogError] = useState(false);
  const [catalogAttempt, setCatalogAttempt] = useState(0);
  const [projectChoice, setProjectChoice] = useState('');
  const [customDir, setCustomDir] = useState('');
  const [scope, setScope] = useState<Pick<BestieChatInput, 'resume' | 'project' | 'workingDir'>>();
  useEffect(() => {
    const controller = new AbortController();
    setCatalogError(false);
    void loadProjects(controller.signal).then(value => {
      if (controller.signal.aborted) { return; }
      setCatalog(value);
      if (value.mode === 'catalog' && value.defaultProject !== null) {
        setProjectChoice(`id:${value.defaultProject}`);
      }
    }).catch(() => {
      if (!controller.signal.aborted) { setCatalogError(true); }
    });
    return () => controller.abort();
  }, [catalogAttempt]);
  const [provider, setProvider] = useState('');
  const [model, setModel] = useState('');
  const [profile, setProfile] = useState('');
  const [remember, setRemember] = useState('');
  const [consent, setConsent] = useState(false);
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState<BestieChatRequest>();
  const [receipt, setReceipt] = useState<BestieChatReceipt>();
  const [history, setHistory] = useState<{ command: BestieChatRequest; receipt: BestieChatReceipt }[]>([]);
  const [lastRoute, setLastRoute] = useState<{ provider: string; model: string }>();
  const [error, setError] = useState('');
  const [sideQuestion, setSideQuestion] = useState('');
  const [sideConsent, setSideConsent] = useState(false);
  const [sidePending, setSidePending] = useState<BestieChatRequest>();
  const [sideBusy, setSideBusy] = useState(false);
  const [sideReceipt, setSideReceipt] = useState<BestieChatReceipt>();
  const [sideError, setSideError] = useState('');
  const [cancelPending, setCancelPending] = useState<BestieChatRequest>();
  const [cancelBusy, setCancelBusy] = useState(false);
  const [cancelStatus, setCancelStatus] = useState<{ text: string; error: boolean }>();
  const [challenge, setChallenge] = useState<TaskChallenge>();
  const [feedbackStatus, setFeedbackStatus] = useState('');
  const feedback = useRef<{ stop: () => void; answer: (challengeId: string, answer: 'Confirm' | 'Cancel') => Promise<void> } | undefined>(undefined);
  // A request ID identifies server work, not a UI attempt. Inspection/retry keeps that ID,
  // but only the current component, turn and lane attempt may publish or release its flight.
  type Lane = 'foreground' | 'btw' | 'cancel';
  const ownership = useRef({ mounted: true, generation: 0, attempts: {} as Partial<Record<Lane, symbol>> });
  useEffect(() => {
    ownership.current.mounted = true;
    return () => {
      ownership.current.mounted = false;
      feedback.current?.stop();
      ownership.current.generation++;
      ownership.current.attempts = {};
    };
  }, []);
  const beginAttempt = (lane: Lane) => {
    const owner = ownership.current;
    if (!owner.mounted || owner.attempts[lane]) { return; }
    const generation = owner.generation;
    const attempt = Symbol(lane);
    owner.attempts[lane] = attempt;
    return {
      owns: () => owner.mounted && owner.generation === generation && owner.attempts[lane] === attempt,
      release: () => { delete owner.attempts[lane]; },
    };
  };
  const replaceTurn = () => {
    feedback.current?.stop();
    setChallenge(undefined); setFeedbackStatus('');
    ownership.current.generation++;
    ownership.current.attempts = {};
    setBusy(false); setSideBusy(false); setCancelBusy(false);
    setSidePending(undefined); setSideReceipt(undefined); setSideQuestion(''); setSideConsent(false); setSideError('');
    setCancelPending(undefined); setCancelStatus(undefined);
  };
  const startFeedback = (requestId: string, owns: () => boolean) => {
    feedback.current?.stop();
    setChallenge(undefined); setFeedbackStatus('');
    const controller = new AbortController();
    const seen = new Set<string>();
    let active = true;
    let current: TaskChallenge | undefined;
    let answering = false;
    let pollTimer: ReturnType<typeof setTimeout>;
    let expiryTimer: ReturnType<typeof setTimeout>;
    let deadlineTimer: ReturnType<typeof setTimeout>;
    const live = () => active && owns();
    const clearChallenge = () => {
      clearTimeout(expiryTimer);
      current = undefined;
      if (live()) { setChallenge(undefined); }
    };
    const stop = () => {
      clearChallenge();
      active = false;
      clearTimeout(pollTimer); clearTimeout(deadlineTimer);
      controller.abort();
    };
    const post = (path: string, body: object) => webFetch(`/api/bestie/foreground/${path}`, {
      method: 'POST', headers: { 'content-type': 'application/json' }, credentials: 'omit',
      cache: 'no-store', redirect: 'error', signal: controller.signal, body: JSON.stringify(body),
    });
    const fail = (message: string) => {
      if (!live()) { return; }
      setFeedbackStatus(message);
      stop();
    };
    const poll = async () => {
      if (!live()) { return; }
      if (answering) { pollTimer = setTimeout(() => { void poll(); }, 1000); return; }
      // Measure expiry from before the fetch, never extending a challenge on later snapshots.
      const requestedAt = Date.now();
      try {
        const response = await post('feedback', { requestId });
        const value = await response.json();
        if (!live()) { return; }
        // A snapshot begun before a click cannot replace that challenge while its answer is in flight.
        if (answering) { pollTimer = setTimeout(() => { void poll(); }, 1000); return; }
        if (!response.ok || !value || !['pending', 'idle', 'unavailable'].includes(value.status)) {
          throw new Error('Invalid feedback response');
        }
        if (value.status === 'unavailable') {
          fail('Task confirmations unavailable. No answer or turn will be retried automatically.'); return;
        }
        if (value.status === 'idle') { clearChallenge(); }
        else {
          if (typeof value.challengeId !== 'string' || !value.challengeId || typeof value.prompt !== 'string'
              || !Array.isArray(value.options) || value.options.length !== 2
              || value.options[0] !== 'Confirm' || value.options[1] !== 'Cancel'
              || typeof value.expiresInMillis !== 'number' || !Number.isFinite(value.expiresInMillis)
              || value.expiresInMillis < 0) { throw new Error('Invalid task challenge'); }
          if (current?.challengeId !== value.challengeId) {
            clearChallenge();
            if (!seen.has(value.challengeId)) {
              seen.add(value.challengeId);
              const expiresAt = requestedAt + Math.min(value.expiresInMillis, 120000);
              if (expiresAt > Date.now()) {
                current = { challengeId: value.challengeId, prompt: value.prompt, expiresAt, used: false };
                setChallenge(current); setFeedbackStatus('');
                expiryTimer = setTimeout(() => {
                  if (live()) { clearChallenge(); setFeedbackStatus('Task confirmation expired. No answer was retried.'); }
                }, expiresAt - Date.now());
              }
            }
          }
        }
        pollTimer = setTimeout(() => { void poll(); }, 1000);
      } catch {
        fail('Task confirmations unavailable. No answer or turn will be retried automatically.');
      }
    };
    feedback.current = { stop, answer: async (challengeId, answer) => {
      const target = current;
      if (!live() || !target || target.challengeId !== challengeId || answering || target.used || target.expiresAt <= Date.now()) { return; }
      target.used = true; answering = true;
      setChallenge({ ...target });
      try {
        const response = await post('feedback-answer', { requestId, challengeId: target.challengeId, answer });
        const value = await response.json();
        if (!live() || current !== target) { return; }
        if (!response.ok || value?.status !== 'accepted') { throw new Error('Answer not accepted'); }
        clearChallenge();
        setFeedbackStatus(`${answer} accepted. This does not mean the task mutation is complete; wait for the turn outcome.`);
      } catch {
        if (current === target) { fail('Task confirmation answer rejected or outcome unknown. No answer will be retried automatically.'); }
      } finally {
        answering = false;
      }
    } };
    // Both total lifetime and cadence are bounded; even a hung fetch is aborted at the deadline.
    deadlineTimer = setTimeout(() => fail('Task confirmation polling ended. The turn may still be running.'), 300000);
    pollTimer = setTimeout(() => { void poll(); }, 500);
    return stop;
  };
  const cancelSide = async (command: BestieChatRequest, inspect = false) => {
    const attempt = beginAttempt('cancel');
    if (!attempt) { return; }
    setCancelBusy(true); setCancelPending(command); setCancelStatus(undefined);
    try {
      const value = await sendBestieChat(command, inspect);
      if (attempt.owns()) {
        setCancelStatus(value.status === 'rejected' ? { text: `Cancellation rejected. ${rejectionMessage(value)}`, error: true }
          : { text: `Cancellation receipt: ${value.status}. Resources may still be draining.`, error: false });
      }
    } catch (failure) {
      if (attempt.owns()) { setCancelStatus({ text: receiptFailure('Cancellation', failure, inspect), error: true }); }
    } finally {
      if (attempt.owns()) { attempt.release(); setCancelBusy(false); }
    }
  };
  const sendSide = async (command: BestieChatRequest, inspect = false) => {
    const attempt = beginAttempt('btw');
    if (!attempt) { return; }
    setSideBusy(true); setSidePending(command); setSideError(''); setSideReceipt(undefined);
    try {
      const value = await sendBestieChat(command, inspect);
      if (attempt.owns()) {
        if (value.status === 'rejected') { setSideError(`BTW request rejected. ${rejectionMessage(value)}`); }
        else { setSideReceipt(value); }
      }
    } catch (failure) {
      if (attempt.owns()) { setSideError(receiptFailure('BTW request', failure, inspect)); }
    } finally {
      if (attempt.owns()) { attempt.release(); setSideBusy(false); }
    }
  };
  const nullable = (value: string) => value === '' ? null : value;
  const modern = catalog?.mode === 'catalog';
  const canChooseCustom = modern && catalog.allowCustomProjectDir;
  const custom = projectChoice === 'custom';
  const selectedProject = modern ? (custom ? customDir : projectChoice.slice(3)) : project;
  const pinnedProject = scope ? scope.project : selectedProject;
  const restoring = !!(scope?.resume || resume);
  const defaultWorkingDir = restoring ? undefined : catalog?.defaultWorkingDir ?? undefined;
  const selectedDirectory = modern ? catalog.projects.find(entry => entry.id === pinnedProject)?.path
    ?? (pinnedProject && absoluteDirectory.test(pinnedProject) ? pinnedProject : '') : (scope?.workingDir ?? workingDir) || defaultWorkingDir;
  const displayedProvider = lastRoute?.provider || (!restoring ? catalog?.defaultProvider : undefined);
  const shownModel = !provider || provider === displayedProvider
    ? lastRoute?.model || (!restoring ? catalog?.defaultModel : undefined) : undefined;
  const providers = catalog?.providers ?? [];
  const modelOptions = providers.find(entry => entry.id === (provider || displayedProvider))?.models ?? [];
  const scopeReady = !!scope || (catalog?.mode === 'legacy' || (modern && (custom
    ? canChooseCustom && absoluteDirectory.test(customDir)
    : catalog.projects.some(entry => `id:${entry.id}` === projectChoice))));
  const prepare = (continueSession: boolean) => {
    if (continueSession && pending && receipt) {
      setHistory(current => [...current, { command: pending, receipt }]);
      if (receipt.status === 'complete' && receipt.sessionId) {
        setLastRoute({ provider: pending.provider ?? displayedProvider ?? '', model: pending.model ?? shownModel ?? '' });
        setProvider(''); setModel(''); setProfile('');
      }
    } else if (!continueSession) {
      setHistory([]); setLastRoute(undefined); setProvider(''); setModel(''); setProfile('');
    }
    replaceTurn();
    setScope(continueSession
      ? (receipt?.sessionId && pending
        ? { resume: receipt.sessionId, project: pending.project, workingDir: pending.workingDir }
        : scope)
      : undefined);
    setResume(continueSession ? receipt?.sessionId || resume : '');
    setPrompt(''); setRemember(''); setConsent(false);
    setPending(undefined); setReceipt(undefined); setError('');
  };
  const send = async (command: BestieChatRequest, inspect = false) => {
    if (ownership.current.attempts.foreground) { return; }
    if (!inspect && !pending) { replaceTurn(); }
    const attempt = beginAttempt('foreground');
    if (!attempt) { return; }
    setBusy(true); setError(''); setPending(command); setReceipt(undefined);
    const stopFeedback = inspect || command.prompt === '/btw-cancel' || command.prompt.startsWith('/btw ')
      ? undefined : startFeedback(command.requestId, attempt.owns);
    try {
      const value = await sendBestieChat(command, inspect);
      if (attempt.owns()) { setReceipt(value); }
    } catch (failure) {
      if (attempt.owns()) { setError(receiptFailure('Foreground turn', failure, inspect)); }
    } finally {
      stopFeedback?.();
      if (attempt.owns()) { attempt.release(); setBusy(false); }
    }
  };
  return <main className="bestie-page bestie-conversation" aria-labelledby="bestie-conversation-title">
    <header className="bestie-management-header"><div>
      <h1 id="bestie-conversation-title">Foreground conversation</h1>
      {selectedDirectory && <p className="bestie-chat-directory" title={selectedDirectory}>{selectedDirectory}</p>}
    </div>{scope && !pending && <button type="button" onClick={() => prepare(false)}>Start a new conversation</button>}</header>
    <details><summary>How sending, tools and recovery work</summary>
      <p>Inspection is model-free. Only explicit send can use a model. Admitted foreground tools apply; BTW is limited to read-only tools. This web entry supports task confirmations only, not general interactive tool or permission approvals.</p>
      <p>Keep the request ID and exact input if the response is lost. Retrying the same ID and exact input cannot dispatch a second turn. Uncertain outcomes are never replayed. Pending input is kept in memory only; copy it before leaving this page.</p>
    </details>
    {!catalog && (catalogError
      ? <p role="alert">Project catalog unavailable. <button onClick={() => setCatalogAttempt(attempt => attempt + 1)}>Retry project catalog</button></p>
      : <p role="status">Loading project catalog...</p>)}
    <section className="bestie-chat-transcript" aria-label="Conversation transcript">
      {!history.length && !pending && <p className="bestie-chat-empty">Start a conversation with Bestie.</p>}
      {history.map(turn => <ChatTurn key={turn.command.requestId} {...turn} />)}
      {pending && <ChatTurn command={pending} receipt={receipt} busy={busy} />}
    </section>
    <form hidden={!!pending} className="bestie-card bestie-composer" onSubmit={event => {
      event.preventDefault();
      if (pending || busy || !scopeReady || !consent || !prompt.trim()) { return; }
      void send({ requestId: crypto.randomUUID(), prompt, send: true,
        ...(scope ?? { resume: nullable(resume), project: nullable(selectedProject), workingDir: modern ? null : nullable(workingDir) }), provider: nullable(provider),
        model: nullable(model), remember: restoring ? null : nullable(remember), profile: nullable(profile) });
    }}>
      <fieldset disabled={busy || !!pending}>
        <legend>Compose a turn</legend>
        {modern && <div className="bestie-composer-options">
          <label>Project<select aria-label="Project" value={projectChoice} disabled={!!scope}
            onChange={event => setProjectChoice(event.target.value)}>
            <option value="" disabled>Choose a project</option>
            {catalog.projects.map(entry => <option key={entry.id} value={`id:${entry.id}`}>{entry.id} ({entry.path})</option>)}
            {canChooseCustom && <option value="custom">Custom absolute directory</option>}
          </select></label>
          {custom && canChooseCustom && <label>Custom project directory<input aria-label="Custom project directory"
            value={customDir} disabled={!!scope} onChange={event => setCustomDir(event.target.value)} />
            {customDir && !absoluteDirectory.test(customDir) && <small>Enter an absolute directory on the Bestie host.</small>}
          </label>}
          {catalog.projects.length === 0 && !canChooseCustom && <p>No foreground projects are available.</p>}
        </div>}
        <label>Prompt<textarea aria-label="Prompt" placeholder="Message Bestie" value={prompt} onChange={event => setPrompt(event.target.value)} required /></label>
        <details><summary>Session and routing options</summary><div className="bestie-composer-options">
        <label>Resume session<input aria-label="Resume session" value={resume} disabled={!!scope} onChange={event => setResume(event.target.value)} /></label>
        {catalog?.mode === 'legacy' && <>
          <label>Project<input aria-label="Project" value={project} disabled={!!scope} onChange={event => setProject(event.target.value)} /></label>
          <label>Working directory<input aria-label="Working directory" value={workingDir} placeholder={defaultWorkingDir} disabled={!!scope} onChange={event => setWorkingDir(event.target.value)} /></label>
        </>}
        <ChatChoice label="Provider" value={provider} placeholder={displayedProvider ?? (restoring ? 'Saved provider' : 'Default provider')}
          choices={providers.map(entry => entry.id)} onChange={value => { setProvider(value); setModel(''); }} />
        <ChatChoice label="Model" ariaLabel="Literal model" value={model} choices={modelOptions} onChange={setModel}
          placeholder={shownModel ?? (restoring && !provider ? 'Saved model' : 'Default model')} />
        {!!catalog?.personas?.length && <><ChatChoice label="Persona" value={profile} choices={catalog.personas} onChange={setProfile}
          placeholder={restoring ? 'Saved persona' : 'Default persona'} />
          <p>Optional instructions for how Bestie responds. A persona cannot change the model, tools, or permissions.</p></>}
        {!restoring && <label>Remember directive (new sessions only)<input aria-label="Remember directive" value={remember} onChange={event => setRemember(event.target.value)} /></label>}
        </div></details>
        <label><input type="checkbox" checked={consent} onChange={event => setConsent(event.target.checked)} />I authorize this human turn and its model cost</label>
        <button type="submit" disabled={!scopeReady || !consent || !prompt.trim()}>Send explicit human turn</button>
      </fieldset>
    </form>
    {pending && <details open={error ? true : undefined} className="bestie-chat-recovery" aria-label="Turn recovery"><summary>Request and recovery details</summary><p>Request ID: <code>{pending.requestId}</code></p>
      {receipt?.status !== 'rejected' && <><p>Keep this ID and exact input before leaving the page. Uncertain outcomes are not replayed automatically.</p>
      <div className="bestie-actions">
      <button disabled={busy} onClick={() => { void send(pending, true); }}>Inspect receipt (no model)</button>
      <button disabled={busy} onClick={() => { void send(pending); }}>Retry explicit human send (same ID)</button></div></>}
    </details>}
    {challenge && <section className="bestie-card" aria-label="Task confirmation">
      <h2>Task confirmation</h2>
      <pre>{challenge.prompt}</pre>
      <p>Answer only this task challenge. Acceptance is not mutation completion.</p>
      {(['Confirm', 'Cancel'] as const).map(answer => <button key={answer} disabled={challenge.used}
        onClick={() => { void feedback.current?.answer(challenge.challengeId, answer); }}>{answer}</button>)}
    </section>}
    {feedbackStatus && <p role="status">{feedbackStatus}</p>}
    {pending && <form className="bestie-card" aria-label="BTW side question" onSubmit={event => {
      event.preventDefault();
      if (!busy || sidePending || !sideConsent || !sideQuestion.trim()) { return; }
      void sendSide({ ...pending, requestId: crypto.randomUUID(), resume: `request:${pending.requestId}`,
        prompt: `/btw ${sideQuestion.trim()}`, remember: null });
    }}>
      <p>BTW is an independent bounded read-only question on the active turn's exact route. It cannot change its pin or queue ordinary input.</p>
      <fieldset disabled={!busy || sideBusy || !!sidePending}>
        <label>BTW question<input aria-label="BTW question" maxLength={16384} value={sideQuestion} onChange={event => setSideQuestion(event.target.value)} /></label>
        <label><input type="checkbox" checked={sideConsent} onChange={event => setSideConsent(event.target.checked)} />I authorize this BTW question and its model cost</label>
        <button type="submit" disabled={!sideConsent || !sideQuestion.trim()}>Ask BTW</button>
      </fieldset>
    </form>}
    {sidePending && <div><p>BTW request ID: <code>{sidePending.requestId}</code></p>
      <button disabled={sideBusy} onClick={() => { void sendSide(sidePending, true); }}>Inspect BTW receipt (no model)</button>
      <button disabled={sideBusy} onClick={() => { void sendSide(sidePending); }}>Retry BTW (same ID)</button>
      <button disabled={!sideBusy || !!cancelPending} onClick={() => {
        void cancelSide({ ...sidePending, requestId: crypto.randomUUID(), prompt: '/btw-cancel' });
      }}>Cancel BTW only (no model)</button>
    </div>}
    {cancelPending && <div><p>Cancellation ID: <code>{cancelPending.requestId}</code></p>
      <button disabled={cancelBusy} onClick={() => { void cancelSide(cancelPending, true); }}>Inspect cancellation receipt</button>
      <button disabled={cancelBusy} onClick={() => { void cancelSide(cancelPending); }}>Retry cancellation (same ID)</button>
      {cancelStatus && <p role={cancelStatus.error ? 'alert' : 'status'}>{cancelStatus.text}</p>}
    </div>}
    {sideError && <p role="alert">{sideError}</p>}
    {sideReceipt && <div aria-label="BTW answer"><p>BTW outcome: {sideReceipt.status}</p>
      {sideReceipt.assistantTexts.map((text, index) => <MarkdownContent key={index} content={text} variant="assistant" />)}</div>}
    {error && <p role="alert">{error}</p>}
    {receipt?.status === 'rejected' && <div className="bestie-card"><p role="alert">Foreground turn rejected. No model turn was sent. {rejectionMessage(receipt)}</p>
      <button type="button" onClick={() => {
        replaceTurn();
        setConsent(false); setPending(undefined); setReceipt(undefined); setError('');
      }}>Return to draft</button>
    </div>}
    {receipt && receipt.status !== 'rejected' && <div className="bestie-card" role="status"><p>Outcome: {receipt.status}</p><p>Session: <code>{receipt.sessionId}</code></p>
      {receipt.status === 'uncertain' && <p>The provider may have billed this turn. No replay will be attempted.</p>}
      {receipt.status === 'absent' && <p>No claim exists yet. Only an explicit retry with the same ID may send this turn.</p>}
      {['complete', 'not-sent'].includes(receipt.status) && <button disabled={busy} onClick={() => prepare(true)}>Prepare another explicit turn</button>}
    </div>}
  </main>;
}
