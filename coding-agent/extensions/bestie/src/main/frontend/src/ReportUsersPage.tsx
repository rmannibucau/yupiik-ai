import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { read, mutate, type Action, type Command, type Page, type Row, type View } from './management';

const action = (id: string): Action => ({ id, paid: false, destructive: id === 'DELETE', input: id === 'SAVE' });
const command = (target: string, input: Record<string, unknown> = {}): Command => ({
  target, input, expectedRevision: 'accounts', targetRevision: 'account', requestId: crypto.randomUUID(), consent: true,
});

/** Passwords stay in uncontrolled password fields and the one outgoing request, never retry state. */
export function ReportUsersPage({ navigate }: { navigate?: (page: Page) => void }) {
  const [view, setView] = useState<View>();
  const [selection, setSelection] = useState<'SAVE' | 'DELETE'>();
  const [username, setUsername] = useState('');
  const [consent, setConsent] = useState(false);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [challenge, setChallenge] = useState<Row>();
  const password = useRef<HTMLInputElement>(null);
  const vaultPassword = useRef<HTMLInputElement>(null);
  const live = useRef(false);
  const active = useRef(false);
  const answering = useRef(false);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const clear = () => { if (password.current) { password.current.value = ''; } if (vaultPassword.current) { vaultPassword.current.value = ''; } };
  useLayoutEffect(() => () => clear(), []);
  useLayoutEffect(() => {
    const field = vaultPassword.current;
    field?.focus();
    return () => { if (field) { field.value = ''; } };
  }, [challenge?.id]);
  const load = async () => {
    try { const next = await read('report-users'); if (live.current) { setView(next); } }
    catch { if (live.current) { setNotice('Report accounts unavailable. Refresh before a new action.'); } }
  };
  useEffect(() => {
    live.current = true; void load();
    return () => {
      live.current = false; clearTimeout(timer.current);
      if (active.current) { void mutate('secrets', action('LOCK'), command('')).catch(() => {}); }
    };
  }, []);
  const poll = async () => {
    if (!live.current || !active.current) { return; }
    try {
      const metadata = await read('secrets');
      if (live.current) { setChallenge(metadata.rows.find(row => typeof row.fields.challengeId === 'string')); }
    } catch { /* Never echo transport errors or challenge response data. */ }
    if (live.current && active.current) { timer.current = setTimeout(() => { void poll(); }, 300); }
  };
  const send = async (page: 'secrets' | 'report-users', id: string, request: Command) => {
    if (active.current) { request.input = {}; return; }
    active.current = true; setBusy(true); setNotice('');
    void poll();
    try {
      await mutate(page, action(id), request);
      if (page === 'secrets' && id === 'UNLOCK') {
        const deadline = Date.now() + 30000;
        while (live.current && Date.now() < deadline) {
          const current = await read('report-users');
          if (current.status === 'available') { break; }
          await new Promise(resolve => setTimeout(resolve, 300));
        }
        if (live.current && Date.now() >= deadline) {
          await mutate('secrets', action('LOCK'), command(''));
          throw new Error('Unlock timed out');
        }
      }
      if (live.current) { setNotice('Operation answered. Refresh and inspect the username list.'); }
    } catch { if (live.current) { setNotice('Operation not confirmed. Refresh the list; nothing will be retried automatically.'); } }
    finally {
      request.input = {}; active.current = false; clearTimeout(timer.current);
      if (live.current) { setBusy(false); setChallenge(undefined); await load(); }
    }
  };
  const answer = async (cancel: boolean) => {
    if (!challenge || answering.current) { return; }
    answering.current = true;
    const request = command('', { challengeId: challenge.fields.challengeId,
      ...(cancel ? { cancel: true } : { password: vaultPassword.current?.value ?? '' }) });
    clear();
    try { await mutate('secrets', action('UNLOCK'), request); }
    catch { if (live.current) { setNotice('Vault answer not confirmed. No automatic retry.'); } }
    finally { request.input = {}; answering.current = false; }
  };
  const reset = () => { clear(); setSelection(undefined); setUsername(''); setConsent(false); };
  return <main className="bestie-page"><h1>Report users</h1>
    <p>These Bestie-only accounts can read reports using a username and password. They cannot manage Bestie. They are separate from your temporary management access.</p>
    <p>Only usernames are listed. Passwords cannot be shown or edited. To change one, remove the account and create it again.</p>
    <div className="bestie-actions">
      <button disabled={busy} onClick={() => { reset(); void load(); }}>Refresh usernames</button>
      <button disabled={busy} onClick={() => { reset(); void send('secrets', 'UNLOCK', command('')); }}>Unlock vault</button>
      {navigate && <button disabled={busy} onClick={() => navigate('secrets')}>Go to Secrets</button>}
    </div>
    <p role="status">{busy ? 'Vault operation in progress. Answer a vault password challenge below if requested.' : notice}</p>
    {challenge && <form onSubmit={event => { event.preventDefault(); void answer(false); }}>
      <h2>Vault password challenge</h2><p>The vault needs its password to complete this operation.</p>
      <label>Vault password<input ref={vaultPassword} aria-label="Vault password" type="password" autoComplete="off" maxLength={4096} /></label>
      <button type="submit">Answer password challenge</button><button type="button" onClick={() => { void answer(true); }}>Cancel password challenge</button>
    </form>}
    <p>Vault status: {view?.status ?? 'not loaded'}</p>
    {view?.status === 'locked' && <p>Choose Unlock vault, then refresh usernames. No password is requested just by opening this page.</p>}
    {view?.status === 'available' && <>
      <button disabled={busy} onClick={() => { reset(); setSelection('SAVE'); }}>Create report user</button>
      <ul>{view.rows.map(row => <li key={row.id}>{row.id} <button disabled={busy} onClick={() => {
        reset(); setUsername(row.id); setSelection('DELETE');
      }}>Remove {row.id}</button></li>)}</ul>
      {view.rows.length === 0 && <p>No report users.</p>}
    </>}
    {selection && <form aria-label="Confirm report account" onSubmit={event => {
      event.preventDefault(); if (!consent || busy || active.current) { return; }
      const request = command(username, selection === 'SAVE' ? { password: password.current?.value ?? '' } : {});
      const id = selection; reset(); void send('report-users', id, request);
    }}>
      <h2>{selection === 'SAVE' ? 'Create report user' : 'Remove report user'}</h2>
      <label>Username<input aria-label="Username" value={username} required maxLength={128} pattern="[A-Za-z0-9_][A-Za-z0-9_.@\-]{0,127}"
        readOnly={selection === 'DELETE'} onChange={event => { setUsername(event.target.value); setConsent(false); }} /></label>
      {selection === 'SAVE' && <><p>Use letters, digits, underscores, dots, @ or hyphens, starting with a letter, digit or underscore. Choose a unique username.</p>
        <label>Report password<input ref={password} aria-label="Report password" type="password" autoComplete="new-password" required maxLength={1024} onChange={() => setConsent(false)} /></label></>}
      {selection === 'DELETE' && <p>This account will no longer be able to read reports. Reports themselves are not deleted.</p>}
      <label><input type="checkbox" checked={consent} onChange={event => setConsent(event.target.checked)} />I confirm this username and operation.</label>
      <button type="submit" disabled={!consent || busy}>{selection === 'SAVE' ? 'Create account' : 'Remove account'}</button>
      <button type="button" onClick={reset}>Cancel</button>
    </form>}
  </main>;
}
