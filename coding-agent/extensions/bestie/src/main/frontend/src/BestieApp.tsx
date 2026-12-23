import { useEffect, useRef, useState } from 'react';
import { NavLink, Navigate, Route, Routes, useLocation, useNavigate, useParams } from 'react-router';
import { configureWebTransport } from '@shared/api/transport';
import { pageLabel, type HeldCleanupState } from './BestiePages';
import { RoutedManagement } from './RoutedManagement';
import type { RestoreAdmissionsState } from './ServicePage';
import { RoutedConfiguration } from './RoutedConfiguration';
import { pages, pair, type Page } from './management';
import { BestieConversation } from './BestieConversation';
import { ConfigurationPage, ConfigurationPairingInstructions, ConfigurationTransport } from './ConfigurationPage';
import { definitionCatalogs, type DefinitionCatalog } from './ConfigurationDefinitions';
import bestieLogo from './bestie.svg?inline';
import { ManagementReportPreview, ReportViewer } from './ReportViewer';
import { bestieSession, isViewerCapability, signIn, type SessionView } from './session';

function BestieBrand({ image = true }: { image?: boolean }) {
  return <span className="bestie-brand">{image && <img src={bestieLogo} width={36} height={36} alt="" />}Bestie</span>;
}

export function Pairing(props: { viewer: true; onPaired: (token: string) => void } | { viewer?: false; onPaired: (response: unknown) => void }) {
  const { viewer } = props;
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
      pair(selected).then(value => {
        if (!props.viewer) { props.onPaired(value); return; }
        const token = (value as { accessCapability?: unknown } | null)?.accessCapability;
        if (!isViewerCapability(token)) { throw new Error('Invalid viewer pairing'); }
        props.onPaired(token);
      })
        .catch(() => setError('Pairing denied, expired or unavailable.')).finally(() => setBusy(false));
    }}><label>Pairing credential<input aria-label="Pairing credential" autoComplete="off" type="password" value={credential} onChange={event => setCredential(event.target.value)} /></label>
      <button disabled={busy || !credential}>Pair explicitly</button></form>{error && <p role="alert">{error}</p>}
  </main>;
}

export function BestieApp() {
  const mode = document.documentElement.dataset.bestieReportAuth;
  if (mode === 'basic' || mode === 'paired') { return <ReportViewer />; }
  const daemon = mode === 'session';
  return <ManagedSession key={daemon ? 'daemon' : 'management'} daemon={daemon} />;
}

function ManagedSession({ daemon }: { daemon: boolean }) {
  const [session, setSession] = useState<SessionView>();
  const [checking, setChecking] = useState(true);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const controller = useRef<ReturnType<typeof bestieSession>>(undefined);
  useEffect(() => {
    const active = bestieSession(daemon, view => {
      configureWebTransport(view ? active.accessTransport : undefined);
      setSession(view);
    });
    controller.current = active;
    void active.restore().finally(() => { if (!active.signal.aborted) { setChecking(false); } });
    return () => { active.dispose(); configureWebTransport(); };
  }, [daemon]);
  if (checking) { return <p role="status">Checking Bestie session…</p>; }
  const active = controller.current!;
  if (session) {
    return <ConfigurationTransport.Provider value={active.configurationTransport}>
      <BestieShell key={JSON.stringify([session.identity.sub, session.identity.sid, session.management])}
        account={daemon ? { management: session.management, transport: active.accessTransport } : undefined}
        identity={session.identity} configurationCapability={session.configuration ? 'session-configuration' : undefined}
        onConfigurationLost={active.dropConfiguration} onLogout={() => {
          if (pending) { return; }
          setPending(true); setError('');
          void active.logout()
            .catch(() => setError('Could not sign out. Try again when Bestie is available.'))
            .finally(() => setPending(false));
        }} sessionError={error} logoutPending={pending} />
    </ConfigurationTransport.Provider>;
  }
  if (!daemon) { return <Pairing onPaired={active.authorize} />; }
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
      void signIn(authorization, active.signal).then(active.authorize)
        .catch(() => setError('Sign-in failed. Check your username and password, or try again later.'))
        .finally(() => setPending(false));
    }}>
      <label>Username<input name="username" autoComplete="username" required maxLength={128} /></label>
      <label>Password<input name="password" type="password" autoComplete="current-password" required maxLength={1024} /></label>
      <button disabled={pending}>Sign in</button>
    </form>{error && <p role="alert">{error}</p>}
  </main>;
}

const groups = [
  { label: 'Workspace', pages: ['conversation', 'activity', 'inbox'] },
  { label: 'Operations', pages: ['tasks', 'automations', 'runs', 'reports', 'diagnostics', 'service'] },
  { label: 'Configuration', pages: ['configuration', ...definitionCatalogs, 'knowledge', 'custom-tools', 'secrets', 'report-users', 'settings'] },
] as const satisfies readonly { label: string; pages: readonly (Page | 'conversation' | DefinitionCatalog)[] }[];

function BestieShell({ configurationCapability, onConfigurationLost, onLogout, account, sessionError, identity, logoutPending }: {
  configurationCapability?: string; onConfigurationLost: () => void; onLogout: () => void;
  account?: { management: boolean; transport: typeof fetch }; sessionError?: string;
  identity: SessionView['identity']; logoutPending: boolean;
}) {
  const { pathname } = useLocation();
  // Keep only display summaries for this authenticated session, never in storage or history.
  const heldCleanup: HeldCleanupState = useState<HeldCleanupState[0]>();
  const restoreAdmissions: RestoreAdmissionsState = useState<RestoreAdmissionsState[0]>();
  const [open, setOpen] = useState(false);
  const menu = useRef<HTMLButtonElement>(null);
  const content = useRef<HTMLDivElement>(null);
  const lastLocation = useRef(pathname);
  useEffect(() => {
    if (lastLocation.current === pathname) { return; }
    lastLocation.current = pathname;
    setOpen(false);
    content.current?.focus();
  }, [pathname]);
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
      <span className="bestie-identity"><strong>{identity.sub}</strong>{identity.roles.length > 0 && ` (${identity.roles.join(', ')})`}
        {' - '}{[!account || account.management ? 'Management' : 'Reports and conversation', configurationCapability && 'Configuration'].filter(Boolean).join(', ')}</span>
      {sessionError && <p role="alert">{sessionError}</p>}
      <button className="bestie-logout" disabled={logoutPending} onClick={onLogout}>Log out</button>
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
        element={<RoutedConfiguration catalog={catalog} capability={configurationCapability} onAccessLost={onConfigurationLost} />} />)}
      {pages.map(page =>
        <Route key={page} path={`/manage/${page}/*`} element={page === 'configuration'
          ? <ConfigurationPage capability={configurationCapability} onAccessLost={onConfigurationLost} />
          : <RoutedManagement key={page} page={page} configurationCapability={configurationCapability} onConfigurationLost={onConfigurationLost}
            heldCleanup={page === 'runs' ? heldCleanup : undefined} restoreAdmissions={page === 'service' ? restoreAdmissions : undefined} />} />)}</>}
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
