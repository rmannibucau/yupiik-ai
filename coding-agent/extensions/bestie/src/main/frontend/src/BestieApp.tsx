import { useEffect, useRef, useState } from 'react';
import { NavLink, Navigate, Route, Routes, useLocation, useNavigate, useParams } from 'react-router';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage, pageLabel } from './BestiePages';
import { authenticatedTransport, logout, pages, pair, type Page } from './management';
import { BestieConversation } from './BestieConversation';
import { ConfigurationPage, ConfigurationPairingInstructions } from './ConfigurationPage';
import { definitionCatalogs, type DefinitionCatalog } from './ConfigurationDefinitions';
import bestieLogo from './bestie.svg?inline';
import { ManagementReportPreview, ReportViewer } from './ReportViewer';

function BestieBrand({ image = true }: { image?: boolean }) {
  return <span className="bestie-brand">{image && <img src={bestieLogo} width={36} height={36} alt="" />}Bestie</span>;
}

export function Pairing({ onPaired, viewer = false }: { onPaired: (token: string, configurationCapability?: string) => void; viewer?: boolean }) {
  const [credential, setCredential] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return <main className="bestie-page bestie-pairing"><BestieBrand image={!viewer} /><h1>Pair this Bestie origin</h1>
    <p>Obtain a single-use pairing credential from explicit local instance control. Never put credentials in links. Viewer and management origins require separate pairing.</p>
    {!viewer && <p>Need to create or edit Bestie configuration? <ConfigurationPairingInstructions /></p>}
    <form className="bestie-card" onSubmit={event => {
      event.preventDefault(); if (busy) { return; }
      setBusy(true); setError('');
      const selected = credential; setCredential('');
      pair(selected).then(({ accessCapability, configurationCapability }) => onPaired(accessCapability, viewer ? undefined : configurationCapability))
        .catch(() => setError('Pairing denied, expired or unavailable.')).finally(() => setBusy(false));
    }}><label>Pairing credential<input aria-label="Pairing credential" autoComplete="off" type="password" value={credential} onChange={event => setCredential(event.target.value)} /></label>
      <button disabled={busy || !credential}>Pair explicitly</button></form>{error && <p role="alert">{error}</p>}
  </main>;
}

export function BestieApp() {
  const mode = document.documentElement.dataset.bestieReportAuth;
  if (mode === 'session') { return <VaultSignIn />; }
  if (mode === 'basic' || mode === 'paired') { return <ReportViewer />; }
  return <PairedManagement />;
}

const sessionKey = 'bestie.session';
const sessionPath = '/api/bestie-session';
const sessionFetch = (options?: RequestInit) => fetch(sessionPath, {
  // CORS mode preserves the exact Origin on writes even under the shell's no-referrer policy.
  ...options, credentials: 'omit', cache: 'no-store', mode: 'cors', redirect: 'error',
});

function VaultSignIn() {
  const [session, setSession] = useState<{ token: string; management: boolean; transport: typeof fetch }>();
  const [checking, setChecking] = useState(true);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const activeToken = useRef<string>(undefined);
  const remember = (token?: string) => {
    try { if (token) { sessionStorage.setItem(sessionKey, token); } else { sessionStorage.removeItem(sessionKey); } }
    catch { /* No persistent storage fallback; an in-memory session still works. */ }
  };
  const forget = (token: string) => {
    if (activeToken.current !== token) { return; }
    activeToken.current = undefined; remember(); configureWebTransport(); setSession(undefined);
  };
  const authorize = (token: string, management: boolean) => {
    activeToken.current = token;
    const transport = authenticatedTransport(token, () => forget(token));
    configureWebTransport(transport); remember(token); setSession({ token, management, transport });
  };
  useEffect(() => {
    const controller = new AbortController();
    void (async () => {
      try {
        const token = sessionStorage.getItem(sessionKey);
        if (!token || !/^[A-Za-z0-9_-]{43}$/.test(token)) { return; }
        const response = await sessionFetch({ signal: controller.signal, headers: { authorization: `Bearer ${token}` } });
        if (response.ok) {
          const value = await response.json();
          if (!controller.signal.aborted) { authorize(token, value.management === true); }
        } else if (response.status === 401) { remember(); }
      } catch { /* Sign-in is still available when storage is disabled. */ }
      finally { if (!controller.signal.aborted) { setChecking(false); } }
    })();
    return () => { controller.abort(); configureWebTransport(); };
  }, []);
  if (checking) { return <p role="status">Checking Bestie session…</p>; }
  if (session) {
    return <BestieShell account={session} configurationCapability={session.management ? session.token : undefined}
      onConfigurationLost={() => forget(session.token)} onLogout={() => {
        if (pending) { return; }
        setPending(true); setError('');
        void sessionFetch({ method: 'DELETE', headers: { authorization: `Bearer ${session.token}` } })
          .then(response => { if (!response.ok) { throw new Error(); } forget(session.token); })
          .catch(() => setError('Could not sign out. Try again when Bestie is available.'))
          .finally(() => setPending(false));
      }} sessionError={error} />;
  }
  return <main className="bestie-page bestie-pairing"><BestieBrand /><h1>Sign in to Bestie</h1>
    <p>Use your Bestie account. Ask the local Bestie owner if you need an account.</p>
    <form className="bestie-card" onSubmit={event => {
      event.preventDefault(); if (pending) { return; }
      const form = event.currentTarget;
      const fields = new FormData(form);
      form.reset(); setPending(true); setError('');
      const bytes = new TextEncoder().encode(`${fields.get('username')}:${fields.get('password')}`);
      const authorization = `Basic ${btoa(String.fromCharCode(...bytes))}`;
      bytes.fill(0);
      void sessionFetch({ method: 'POST', headers: { authorization } }).then(async response => {
        if (!response.ok) { throw new Error(); }
        const value = await response.json();
        if (typeof value.token !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(value.token)) { throw new Error(); }
        authorize(value.token, value.management === true);
      }).catch(() => setError('Sign-in failed. Check your username and password, or try again later.'))
        .finally(() => setPending(false));
    }}>
      <label>Username<input name="username" autoComplete="username" required maxLength={128} /></label>
      <label>Password<input name="password" type="password" autoComplete="current-password" required maxLength={1024} /></label>
      <button disabled={pending}>Sign in</button>
    </form>{error && <p role="alert">{error}</p>}
  </main>;
}

function PairedManagement() {
  const [paired, setPaired] = useState(false);
  const [configurationCapability, setConfigurationCapability] = useState<string>();
  const forget = () => { configureWebTransport(); setConfigurationCapability(undefined); setPaired(false); };
  useEffect(() => () => configureWebTransport(), []);
  if (!paired) { return <Pairing onPaired={(token, configuration) => {
    configureWebTransport(authenticatedTransport(token, forget)); setConfigurationCapability(configuration); setPaired(true);
  }} />; }
  return <BestieShell configurationCapability={configurationCapability} onConfigurationLost={() => setConfigurationCapability(undefined)}
    onLogout={() => { setConfigurationCapability(undefined); void logout().finally(forget); }} />;
}

const groups = [
  { label: 'Workspace', pages: ['conversation', 'activity', 'inbox'] },
  { label: 'Operations', pages: ['tasks', 'automations', 'runs', 'reports', 'diagnostics'] },
  { label: 'Configuration', pages: ['configuration', ...definitionCatalogs, 'knowledge', 'custom-tools', 'secrets', 'report-users', 'settings'] },
] as const satisfies readonly { label: string; pages: readonly (Page | 'conversation' | DefinitionCatalog)[] }[];

function BestieShell({ configurationCapability, onConfigurationLost, onLogout, account, sessionError }: {
  configurationCapability?: string; onConfigurationLost: () => void; onLogout: () => void;
  account?: { management: boolean; transport: typeof fetch }; sessionError?: string;
}) {
  const { key, pathname } = useLocation();
  const [open, setOpen] = useState(false);
  const menu = useRef<HTMLButtonElement>(null);
  const content = useRef<HTMLDivElement>(null);
  const lastLocation = useRef(key);
  useEffect(() => {
    if (lastLocation.current === key) { return; }
    lastLocation.current = key;
    setOpen(false);
    content.current?.focus();
  }, [key]);
  return <div className="bestie-shell" data-reports-only={account ? !account.management : undefined} onKeyDown={event => {
    if (event.key === 'Escape' && open && menu.current?.getClientRects().length) {
      setOpen(false); menu.current.focus();
    }
  }}>
    <header className="bestie-shell-header">
      <BestieBrand />
      {(!account || account.management) && <NavLink to="/manage/activity" end>{account ? 'Management' : 'Home'}</NavLink>}
      {account && <NavLink to="/reports">Reports</NavLink>}
      {account && !account.management && <NavLink to="/chat" end>Conversation</NavLink>}
      {sessionError && <p role="alert">{sessionError}</p>}
      <button className="bestie-logout" aria-label="Log out and discard in-memory access" onClick={onLogout}>Log out</button>
      {(!account || account.management) && <button ref={menu} className="bestie-menu" aria-controls="bestie-navigation" aria-expanded={open} onClick={() => setOpen(previous => !previous)}>Menu</button>}
    </header>
    {(!account || account.management) && <aside className="bestie-sidebar" data-open={open}>
      <nav id="bestie-navigation" aria-label="Bestie navigation">
        {groups.map(group => <section key={group.label} aria-labelledby={`bestie-group-${group.label}`}>
          <h2 id={`bestie-group-${group.label}`}>{group.label}</h2>
          <ul>{group.pages.map(page => typeof page === 'object'
            ? <li key={page.path}><NavLink to={`/manage/${page.path}`}>{page.title}</NavLink></li>
            : <li key={page}>{page === 'conversation' ? <NavLink to="/chat" end>Conversation</NavLink>
              : <NavLink to={`/manage/${page}`}>{pageLabel(page)}</NavLink>}</li>)}</ul>
        </section>)}
      </nav>
    </aside>}
    <div className="bestie-content" tabIndex={-1} ref={content}>
      <Routes>{account ? <Route path="/reports/:id?" element={<ReportViewer transportOverride={account.transport} pathname={pathname} />} />
        : <Route path="/reports/:id" element={<PairedReportPreview />} />}
      <Route path="/chat" element={<BestieConversation canUseProject={!account || account.management} />} />
      {(!account || account.management) && <>
      {definitionCatalogs.map(catalog => <Route key={catalog.path} path={`/manage/${catalog.path}/*`}
        element={<ConfigurationPage catalog={catalog} capability={configurationCapability} onAccessLost={onConfigurationLost} />} />)}
      {pages.map(page =>
        <Route key={page} path={`/manage/${page}/*`} element={page === 'configuration'
          ? <ConfigurationPage capability={configurationCapability} onAccessLost={onConfigurationLost} />
          : <RoutedManagement key={page} page={page} configurationCapability={configurationCapability} onConfigurationLost={onConfigurationLost} />} />)}</>}
        <Route path="*" element={<Navigate to={account && !account.management ? '/reports' : '/manage/activity'} replace />} /></Routes>
    </div>
  </div>;
}

function PairedReportPreview() {
  const { id } = useParams();
  const navigate = useNavigate();
  if (!id || !/^[A-Za-z0-9_-]+$/.test(id)) { return <Navigate to="/manage/reports" replace />; }
  return <ManagementReportPreview key={id} id={id} close={() => { void navigate('/chat'); }} />;
}

function RoutedManagement({ page, configurationCapability, onConfigurationLost }: {
  page: Page; configurationCapability?: string; onConfigurationLost: () => void;
}) {
  const navigate = useNavigate();
  const { state } = useLocation();
  const target = typeof state?.target === 'string' ? state.target : '';
  return <ManagementPage page={page} initialTarget={target} configurationAccess={{ capability: configurationCapability, onAccessLost: onConfigurationLost }} onNavigate={(next, target = '') => {
    void navigate(`/manage/${next}`, { state: { target } });
  }} />;
}
