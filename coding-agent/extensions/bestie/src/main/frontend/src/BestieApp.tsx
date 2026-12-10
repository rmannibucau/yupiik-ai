import { useEffect, useRef, useState } from 'react';
import { NavLink, Navigate, Route, Routes, useLocation, useNavigate } from 'react-router';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage, pageLabel } from './BestiePages';
import { authenticatedTransport, logout, pages, pair, type Page } from './management';
import { BestieChat } from './BestieChat';
import { ConfigurationPage } from './ConfigurationPage';
import bestieLogo from './bestie.svg?inline';

function BestieBrand({ image = true }: { image?: boolean }) {
  return <span className="bestie-brand">{image && <img src={bestieLogo} width={36} height={36} alt="" />}Bestie</span>;
}

export function Pairing({ onPaired, viewer = false }: { onPaired: (token: string, configurationCapability?: string) => void; viewer?: boolean }) {
  const [credential, setCredential] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return <main className="bestie-page bestie-pairing"><BestieBrand image={!viewer} /><h1>Pair this Bestie origin</h1>
    <p>Obtain a single-use pairing credential from explicit local instance control. Never put credentials in links. Viewer and management origins require separate pairing.</p>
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
  { label: 'Configuration', pages: ['configuration', 'knowledge', 'custom-tools', 'secrets', 'report-users', 'settings'] },
] as const satisfies readonly { label: string; pages: readonly (Page | 'conversation')[] }[];

function BestieShell({ configurationCapability, onConfigurationLost, onLogout }: {
  configurationCapability?: string; onConfigurationLost: () => void; onLogout: () => void;
}) {
  const { key } = useLocation();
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
  return <div className="bestie-shell" onKeyDown={event => {
    if (event.key === 'Escape' && open && menu.current?.getClientRects().length) {
      setOpen(false); menu.current.focus();
    }
  }}>
    <header className="bestie-shell-header">
      <BestieBrand />
      <button className="bestie-logout" aria-label="Log out and discard in-memory access" onClick={onLogout}>Log out</button>
      <button ref={menu} className="bestie-menu" aria-controls="bestie-navigation" aria-expanded={open} onClick={() => setOpen(previous => !previous)}>Menu</button>
    </header>
    <aside className="bestie-sidebar" data-open={open}>
      <nav id="bestie-navigation" aria-label="Bestie navigation">
        {groups.map(group => <section key={group.label} aria-labelledby={`bestie-group-${group.label}`}>
          <h2 id={`bestie-group-${group.label}`}>{group.label}</h2>
          <ul>{group.pages.map(page => <li key={page}>{page === 'conversation'
            ? <NavLink to="/chat" end>Conversation</NavLink>
            : <NavLink to={`/manage/${page}`}>{pageLabel(page)}</NavLink>}</li>)}</ul>
        </section>)}
      </nav>
    </aside>
    <div className="bestie-content" tabIndex={-1} ref={content}>
      <Routes><Route path="/chat" element={<BestieChat />} />{pages.map(page =>
        <Route key={page} path={`/manage/${page}/*`} element={page === 'configuration'
          ? <ConfigurationPage capability={configurationCapability} onAccessLost={onConfigurationLost} />
          : <RoutedManagement key={page} page={page} configurationCapability={configurationCapability} onConfigurationLost={onConfigurationLost} />} />)}
        <Route path="*" element={<Navigate to="/manage/activity" replace />} /></Routes>
    </div>
  </div>;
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
