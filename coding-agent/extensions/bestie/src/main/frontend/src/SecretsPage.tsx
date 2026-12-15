import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { read, mutate, type Action, type Command, type Page, type Row, type View } from './management';

type Selection = { id: 'SAVE' | 'DELETE'; catalog: string; revision: string; entry?: string };
const action = (id: string): Action => ({ id, paid: false, destructive: id === 'SAVE' || id === 'DELETE', input: false });
const validName = /^[A-Za-z_][A-Za-z0-9_]{0,127}$/;
const supports = (view: View, selection: Selection) => {
  if (view.revision !== selection.catalog) { return false; }
  const entry = selection.entry === undefined ? undefined : view.rows.find(row => row.id === selection.entry);
  return selection.entry === undefined ? view.actions.some(item => item.id === selection.id)
    : entry?.revision === selection.revision && entry.actions.some(item => item.id === selection.id);
};

/** Write-only UI. Secret material lives only in password elements and the single outgoing request. */
export function SecretsPage({ navigate }: { navigate?: (page: Page) => void }) {
  const [view, setView] = useState<View>();
  const [selection, setSelection] = useState<Selection>();
  const [name, setName] = useState('');
  const [consent, setConsent] = useState(false);
  const [busy, setBusy] = useState(false);
  const [answering, setAnswering] = useState(false);
  const [notice, setNotice] = useState('');
  const value = useRef<HTMLInputElement>(null);
  const password = useRef<HTMLInputElement>(null);
  const editor = useRef<HTMLHeadingElement>(null);
  const vaultHeading = useRef<HTMLHeadingElement>(null);
  const previousPrompt = useRef<string | undefined>(undefined);
  const trigger = useRef<HTMLButtonElement | null>(null);
  const live = useRef(false);
  const active = useRef(false);
  const answeringNow = useRef(false);
  const challenge = useRef('');
  const loadVersion = useRef(0);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const polling = useRef(false);
  const pollUntil = useRef(0);
  const clear = () => { if (value.current) { value.current.value = ''; } if (password.current) { password.current.value = ''; } };
  useLayoutEffect(() => () => { clear(); }, []);
  const prompt = view?.rows.find(row => typeof row.fields.challengeId === 'string');
  const promptKey = prompt && `${prompt.fields.challengeId}:${prompt.revision}`;
  useLayoutEffect(() => {
    const field = password.current;
    if (field) { field.focus(); }
    else if (previousPrompt.current && document.activeElement === document.body) { vaultHeading.current?.focus(); }
    previousPrompt.current = promptKey;
    return () => { if (field) { field.value = ''; } };
  }, [promptKey]);
  useEffect(() => { if (selection) { editor.current?.focus(); } }, [selection]);
  const reset = () => { clear(); setSelection(undefined); setName(''); setConsent(false); };
  useEffect(() => {
    if (selection && view && (prompt || !supports(view, selection))) {
      if (value.current) { value.current.value = ''; }
      setSelection(undefined); setName(''); setConsent(false);
      setNotice('Vault metadata changed. Select the action again and review its current revisions.');
    }
  }, [view, selection, prompt]);
  const command = (catalog: string, revision: string, target: string, input: Record<string, unknown>): Command => ({
    target, expectedRevision: catalog, targetRevision: revision, requestId: crypto.randomUUID(), consent: true, input,
  });
  const load = async () => {
    const version = ++loadVersion.current;
    try {
      const next = await read('secrets');
      if (!live.current || loadVersion.current !== version) { return; }
      setView(next);
      challenge.current = String(next.rows.find(row => typeof row.fields.challengeId === 'string')?.fields.challengeId ?? '');
      if (next.status === 'available' && !active.current && !challenge.current) { pollUntil.current = 0; }
    } catch { if (live.current && loadVersion.current === version) { setNotice('Secrets unavailable. Reload metadata before any new action.'); } }
  };
  const poll = async () => {
    if (!live.current || polling.current) { return; }
    polling.current = true;
    await load();
    polling.current = false;
    if (live.current && (active.current || Date.now() < pollUntil.current)) { timer.current = setTimeout(() => { void poll(); }, 300); }
  };
  useEffect(() => {
    live.current = true; void load();
    return () => {
      live.current = false; clear(); clearTimeout(timer.current);
      // Closing an active write/unlock session cancels password acquisition; never replays the write.
      if (active.current || challenge.current || pollUntil.current) {
        void mutate('secrets', action('LOCK'), command('closed', 'closed', '', {})).catch(() => {});
      }
    };
  }, []);
  const send = async (id: string, request: Command, monitor = false) => {
    if (monitor ? active.current : answeringNow.current) { request.input = {}; return; }
    if (monitor) {
      active.current = true; setBusy(true); pollUntil.current = id === 'UNLOCK' ? Date.now() + 30000 : 0;
      clearTimeout(timer.current); void poll();
    } else {
      answeringNow.current = true; setAnswering(true);
    }
    try {
      // Never display arbitrary receipt fields/messages (including on error), nor retain a retry command.
      const result = await mutate('secrets', action(id), request);
      if (live.current) { setNotice(result.status === 'not-confirmed' ? 'Operation not confirmed. Reload metadata; nothing will be retried.' : 'Operation answered. Inspect current metadata.'); }
    } catch { if (live.current) { setNotice('Operation not confirmed. Reload metadata; nothing will be retried.'); } }
    finally {
      request.input = {};
      if (monitor) { active.current = false; if (live.current) { setBusy(false); } }
      else { answeringNow.current = false; if (live.current) { setAnswering(false); } }
      if (live.current) { await load(); if (id === 'UNLOCK' && pollUntil.current) { clearTimeout(timer.current); void poll(); } }
    }
  };
  const select = (button: HTMLButtonElement, id: Selection['id'], row?: Row) => {
    if (!view || busy || active.current || prompt) { return; }
    trigger.current = button;
    clear(); setConsent(false); setName(row?.id ?? '');
    setSelection({ id, catalog: view.revision, revision: row?.revision ?? view.revision, entry: row?.id });
  };
  const submit = () => {
    if (!view || !selection || !consent || busy || active.current || prompt || !supports(view, selection) || !validName.test(name)) { return; }
    // A catalog SAVE targeting an existing name must first select that exact entry/revision.
    if (!selection.entry && view.rows.some(row => row.id === name)) {
      reset(); setNotice('Select Replace on the existing entry and confirm its exact revisions.'); editor.current?.focus(); return;
    }
    const input = selection.id === 'SAVE' ? { value: value.current?.value ?? '' } : {};
    const request = command(selection.catalog, selection.revision, name, input);
    reset(); editor.current?.focus();
    void send(selection.id, request, true);
  };
  const entries = view?.rows.filter(row => typeof row.fields.challengeId !== 'string') ?? [];
  const blocked = busy || !!prompt;
  const verb = selection?.id === 'DELETE' ? 'Remove' : selection?.entry ? 'Replace' : 'Add';
  return <main className="bestie-page bestie-secrets"><h1>Secrets</h1>
    <p className="bestie-muted">Values are write-only. Navigation never unlocks the vault. Task use requires a separate grant, and interactive input cannot override server policy.</p>
    <section className="bestie-card" aria-labelledby="vault-heading">
      <h2 ref={vaultHeading} tabIndex={-1} id="vault-heading">Vault</h2>
      <p>{view ? <>Status: <strong>{view.status}</strong>; catalog revision: <code>{view.revision}</code></> : 'No vault metadata loaded.'}</p>
      <div className="bestie-actions">
        {view?.actions.filter(item => ['UNLOCK', 'LOCK'].includes(item.id)).map(item => <button type="button" key={item.id} disabled={blocked} onClick={() => {
          reset(); void send(item.id, command(view.revision, view.revision, '', {}), true);
        }}>{item.id === 'UNLOCK' ? 'Unlock vault' : 'Lock vault'}</button>)}
        <button type="button" disabled={blocked} onClick={() => { void load(); }}>Refresh metadata</button>
        {navigate && <button type="button" onClick={() => navigate('tasks')}>Go to Tasks</button>}
      </div>
      <p role="status">{busy || answering ? 'Vault operation in progress.' : notice}</p>
    </section>
    {prompt && view && <section key={promptKey} className="bestie-card" aria-labelledby="challenge-heading">
      <h2 id="challenge-heading">Vault password challenge</h2>
      <p>Password required: {String(prompt.fields.purpose)}</p>
      <form onSubmit={event => {
        event.preventDefault();
        const input = { challengeId: prompt.fields.challengeId, password: password.current?.value ?? '' };
        clear(); void send('UNLOCK', command(view.revision, prompt.revision, '', input));
      }}>
        <label>Vault password<input ref={password} aria-label="Vault password" type="password" autoComplete="off" maxLength={4096} disabled={answering} /></label>
        <div className="bestie-actions">
          <button type="submit" disabled={answering}>Answer password challenge</button>
          <button type="button" disabled={answering} onClick={() => { clear(); pollUntil.current = 0; void send('UNLOCK', command(view.revision, prompt.revision, '', { challengeId: prompt.fields.challengeId, cancel: true })); }}>Cancel password challenge</button>
        </div>
      </form>
    </section>}
    <section className={selection ? "bestie-management-editor" : "bestie-card"} aria-labelledby="secret-editor-heading">
      <h2 ref={editor} tabIndex={-1} id="secret-editor-heading">{selection ? `${verb} secret` : 'Secret editor'}</h2>
      {view?.actions.some(item => item.id === 'SAVE') && <button type="button" className="bestie-primary" disabled={blocked} onClick={event => select(event.currentTarget, 'SAVE')}>Add secret</button>}
      {selection ? <form aria-label="Confirm secret mutation" onSubmit={event => { event.preventDefault(); submit(); }}>
        <label>Secret name<input aria-label="Secret name" aria-describedby={selection.entry ? undefined : 'secret-name-help'} value={name} readOnly={!!selection.entry} required maxLength={128} onChange={event => { setName(event.target.value); setConsent(false); }} /></label>
        {!selection.entry && <p className="bestie-muted" id="secret-name-help">Start with a letter or underscore. Use up to 128 letters, digits, or underscores.</p>}
        <p className="bestie-muted">Catalog revision: {selection.catalog}; entry revision: {selection.revision}</p>
        {selection.id === 'SAVE' && <label>Secret value<input ref={value} aria-label="Secret value" type="password" autoComplete="off" maxLength={65536} onChange={() => setConsent(false)} /></label>}
        {selection.id === 'DELETE' && <p>This removes the selected vault entry; it does not change task definitions.</p>}
        <label><input type="checkbox" checked={consent} onChange={event => setConsent(event.target.checked)} />I confirm this exact name, operation, catalog and entry revisions.</label>
        <div className="bestie-actions">
          <button type="submit" className={selection.id === 'DELETE' ? 'bestie-danger' : 'bestie-primary'} disabled={!consent || blocked || !validName.test(name)}>{selection.id === 'DELETE' ? 'Remove secret' : 'Save secret'}</button>
          {selection.id === 'SAVE' && <button type="button" onClick={() => { clear(); setConsent(false); value.current?.focus(); }}>Clear value</button>}
          <button type="button" onClick={() => { reset(); trigger.current?.focus(); }}>Cancel edit</button>
        </div>
      </form> : <p className="bestie-muted">{view?.status === 'available' ? 'Add an entry, or select Replace or Remove on a stored entry.' : 'Unlock the vault to manage entries.'}</p>}
    </section>
    {view?.status === 'available' && <section className="bestie-card" aria-labelledby="entries-heading">
      <h2 id="entries-heading">Stored entries</h2>
      {entries.length === 0 ? <p>No secrets stored.</p> : <ul>{entries.map(row => <li key={row.id} className="bestie-secret-entry">
        <div><h3>{row.id}</h3><p className="bestie-muted">Entry revision: {row.revision}; preview: <code>{typeof row.fields.preview === 'string' ? row.fields.preview : '********'}</code></p></div>
        <div className="bestie-actions">
          {row.actions.some(item => item.id === 'SAVE') && <button type="button" disabled={blocked} onClick={event => select(event.currentTarget, 'SAVE', row)}>Replace {row.id}</button>}
          {row.actions.some(item => item.id === 'DELETE') && <button type="button" className="bestie-danger" disabled={blocked} onClick={event => select(event.currentTarget, 'DELETE', row)}>Remove {row.id}</button>}
        </div>
      </li>)}</ul>}
    </section>}
  </main>;
}
