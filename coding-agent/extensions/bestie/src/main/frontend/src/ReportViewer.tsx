import { useEffect, useState, type ReactNode } from 'react';
import { Pairing } from './BestieApp';
import { authenticatedTransport, managementReportTransport } from './management';
import { useReportResources } from './ReportResourceFrame';
import { LocalTimestamp } from './LocalTimestamp';

type ReportLink = {
  reportId: string; title: string; summary: string; expiresAt: number; publishedAt?: number;
  source?: string; automationId?: string; context?: { taskId?: string };
};
const browserTransport: typeof fetch = (path, options) => fetch(path, {
  ...options, credentials: 'same-origin', cache: 'no-store', mode: 'same-origin', redirect: 'error',
});

function ReportPage({ title, message, action, expiresAt, immersive, warnings, children }: {
  title?: string; message: string; action?: ReactNode; expiresAt?: number; immersive?: boolean; warnings?: ReactNode; children: ReactNode;
}) {
  return <div className={immersive ? 'bestie-report-viewport' : undefined}>
    <header className="bestie-shell-header">
      <span className="bestie-brand">Bestie</span>
      <ReportDate label="Available until" value={expiresAt} />
      {action && <nav aria-label="Bestie report navigation">{action}</nav>}
      {warnings}
    </header>
    <main className="bestie-page bestie-management">
      {title && <header className="bestie-management-header"><h1>{title}</h1></header>}
      {message && <div className="bestie-management-status"><p role="status">{message}</p></div>}
      {children}
    </main>
  </div>;
}

function validReportDate(value?: number): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && Math.abs(value) <= 8640000000000000;
}

function ReportDate({ label, value }: { label: string; value?: number }) {
  if (!validReportDate(value)) { return null; }
  return <p>{label}: <LocalTimestamp value={value} /></p>;
}

function ReportLinks({ reports, heading: Heading }: { reports: ReportLink[]; heading: 'h3' | 'h4' }) {
  // The index is already ordered by committed run start time. Grouping preserves that order.
  return <ul role="list">{reports.map(report => <li className="bestie-card" key={report.reportId}>
    <Heading><a className="underline" href={`/reports/${report.reportId}`}>{report.title}</a></Heading>
    {report.summary && <p className="bestie-muted">{report.summary}</p>}
    <ReportDate label="Published" value={report.publishedAt} />
    <ReportDate label="Expires" value={report.expiresAt} />
  </li>)}</ul>;
}

function ReportGroups({ reports }: { reports: ReportLink[] }) {
  const automation = new Map<string, ReportLink[]>();
  const manual = new Map<string, ReportLink[]>();
  const unknown: ReportLink[] = [];
  for (const report of reports) {
    const taskId = report.context?.taskId;
    const group = report.source === 'scheduled' && report.automationId ? [automation, report.automationId] as const
      : report.source === 'manual' && taskId ? [manual, taskId] as const : undefined;
    if (!group) { unknown.push(report); continue; }
    const [groups, id] = group;
    const links = groups.get(id);
    if (links) { links.push(report); } else { groups.set(id, [report]); }
  }
  const byId = (groups: Map<string, ReportLink[]>) => [...groups].sort(([a], [b]) => a.localeCompare(b));
  return <>
    {byId(automation).map(([id, links]) => <section key={id}>
      <h2>Automation: {id}</h2><ReportLinks reports={links} heading="h3" />
    </section>)}
    {manual.size > 0 && <section><h2>Manual</h2>
      {byId(manual).map(([id, links]) => <section key={id}>
        <h3>Task: {id}</h3><ReportLinks reports={links} heading="h4" />
      </section>)}
    </section>}
    {unknown.length > 0 && <section><h2>Unknown source</h2><ReportLinks reports={unknown} heading="h3" /></section>}
  </>;
}

function ReportIndex({ transport = browserTransport }: { transport?: typeof fetch }) {
  const [reports, setReports] = useState<ReportLink[]>([]);
  const [message, setMessage] = useState('Loading reports…');
  useEffect(() => {
    let active: AbortController | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let expiryTimer: ReturnType<typeof setTimeout> | undefined;
    let timeout: ReturnType<typeof setTimeout> | undefined;
    const clear = () => { active?.abort(); active = undefined; clearTimeout(timer); clearTimeout(expiryTimer); clearTimeout(timeout); setReports([]); };
    const refresh = async () => {
      if (document.hidden) { clear(); return; }
      if (active) { return; }
      clearTimeout(timer);
      const request = new AbortController();
      active = request;
      timeout = setTimeout(() => {
        clear();
        setMessage('Reports unavailable. Reload this page to try again.');
      }, 5000);
      try {
        const response = await transport('/api/reports', { signal: request.signal });
        if (!response.ok) { throw new Error(); }
        const value = await response.json() as ReportLink[];
        if (request.signal.aborted) { return; }
        const now = Date.now();
        const available = value.filter(r => /^[A-Za-z0-9_-]+$/.test(r.reportId) && validReportDate(r.expiresAt) && r.expiresAt > now);
        setReports(available);
        setMessage(available.length ? '' : 'No published reports are available.');
        clearTimeout(expiryTimer);
        const delayToExpiry = (reports: ReportLink[], time: number) => reports.reduce(
          (delay, report) => Math.min(delay, report.expiresAt - time), 2147483647);
        const pruneExpired = () => {
          const current = Date.now();
          const remaining = available.filter(r => r.expiresAt > current);
          setReports(remaining);
          if (!remaining.length) { setMessage('No published reports are available.'); return; }
          expiryTimer = setTimeout(pruneExpired, delayToExpiry(remaining, current));
        };
        if (available.length) {
          expiryTimer = setTimeout(pruneExpired, delayToExpiry(available, now));
        }
        timer = setTimeout(() => { void refresh(); }, 5000);
      } catch {
        if (!request.signal.aborted) { clear(); setMessage('Reports unavailable. Reload this page to try again.'); }
      } finally {
        if (active === request) { active = undefined; clearTimeout(timeout); }
      }
    };
    const update = () => { void refresh(); };
    window.addEventListener('pageshow', update);
    window.addEventListener('pagehide', clear);
    document.addEventListener('visibilitychange', update);
    update();
    return () => {
      clear(); window.removeEventListener('pageshow', update); window.removeEventListener('pagehide', clear);
      document.removeEventListener('visibilitychange', update);
    };
  }, [transport]);
  return <ReportPage title="Bestie reports" message={message}>
    <ReportGroups reports={reports} />
  </ReportPage>;
}

/** No report markup enters the management DOM or any persistent browser cache. */
export function ReportViewer({ transportOverride, pathname = window.location.pathname }: { transportOverride?: typeof fetch; pathname?: string } = {}) {
  const basic = document.documentElement.dataset.bestieReportAuth === 'basic';
  const [pairedTransport, setTransport] = useState<typeof fetch>();
  const transport = transportOverride ?? (basic ? browserTransport : pairedTransport);
  const id = /^\/reports\/([A-Za-z0-9_-]+)$/.exec(pathname)?.[1];
  if (!id && (transportOverride || basic && pathname === '/')) { return <ReportIndex transport={transport} />; }
  if (!transport) { return <Pairing viewer onPaired={token => {
    setTransport(() => authenticatedTransport(token, () => setTransport(undefined)));
  }} />; }
  return <ReportDocument key={id} id={id} transport={transport} singleRead={basic || !!transportOverride} inertDelivery={!!transportOverride} popups={basic && !transportOverride} action={transportOverride
    ? <a className="underline" href="/reports">← All reports</a> : basic
    ? <a className="underline" href="/">← All reports</a>
    : <button className="bestie-logout" onClick={() => setTransport(undefined)}>Discard content and local viewer access</button>} />;
}

export function ManagementReportPreview({ id, close }: { id: string; close: () => void }) {
  return <ReportDocument id={id} transport={managementReportTransport} singleRead
    action={<button type="button" className="bestie-logout" onClick={close}>Close report preview</button>} />;
}

function ReportDocument({ id, transport, singleRead, inertDelivery, popups, action }: {
  id?: string; transport: typeof fetch; singleRead: boolean; inertDelivery?: boolean; popups?: boolean; action: ReactNode;
}) {
  const [html, setHtml] = useState('');
  const report = useReportResources(html);
  const [expiresAt, setExpiresAt] = useState<number>();
  const [message, setMessage] = useState('Loading report…');
  useEffect(() => {
    if (!transport || !id) { return; }
    let generation = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let monitorTimer: ReturnType<typeof setTimeout> | undefined;
    let timeout: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | undefined;
    let earliestExpiry: number | undefined;
    const clear = () => { generation++; controller?.abort(); clearTimeout(timer); clearTimeout(monitorTimer); clearTimeout(timeout); setHtml(''); setExpiresAt(undefined); };
    const unavailable = () => { clear(); setMessage('This report is no longer available or you no longer have access.'); };
    const fenceExpiry = (advertised: number) => {
      earliestExpiry = Math.min(earliestExpiry ?? advertised, advertised);
      clearTimeout(timer);
      const expire = () => { clear(); setMessage('This report has expired.'); };
      if (earliestExpiry <= Date.now()) { expire(); return false; }
      timer = setTimeout(expire, Math.min(earliestExpiry - Date.now(), 2147483647));
      setExpiresAt(earliestExpiry);
      setMessage('');
      return true;
    };
    // A visible viewer must notice deletion/revocation without waiting for focus or advertised expiry.
    // Poll only metadata, serially; never download the report again just to establish availability.
    const monitor = async (current: number) => {
      if (current !== generation || document.hidden) { return; }
      controller = new AbortController();
      timeout = setTimeout(() => { if (current === generation) { unavailable(); } }, 5000);
      try {
        const status = await transport(`/api/reports/${id}/status`, { signal: controller.signal });
        const metadata = status.ok ? await status.json() as { status?: string; expiresAt?: number } : undefined;
        if (current !== generation) { return; }
        if (!metadata || metadata.status !== 'published' || !validReportDate(metadata.expiresAt) || metadata.expiresAt <= Date.now()) { unavailable(); return; }
        if (!fenceExpiry(metadata.expiresAt)) { return; }
        clearTimeout(timeout);
        monitorTimer = setTimeout(() => { void monitor(current); }, 2000);
      } catch { if (current === generation) { unavailable(); } }
    };
    const validate = async () => {
      clear();
      if (document.hidden) { return; }
      const current = generation;
      controller = new AbortController();
      const signal = controller.signal;
      timeout = setTimeout(() => { if (current === generation) { unavailable(); } }, 5000);
      try {
        // The Basic content endpoint authorizes the read and returns its effective deadline.
        // Start the metadata monitor immediately after display instead of authenticating twice before paint.
        let statusExpiry = Infinity;
        if (!singleRead) {
          const status = await transport(`/api/reports/${id}/status`, { signal });
          if (!status.ok) { throw new Error(); }
          const metadata = await status.json() as { status?: string; expiresAt?: number };
          if (metadata.status !== 'published' || !validReportDate(metadata.expiresAt) || metadata.expiresAt <= Date.now()) { throw new Error(); }
          statusExpiry = metadata.expiresAt;
        }
        const content = await transport(`/api/reports/${id}/content`, { signal });
        const expiry = Number(content.headers.get('X-Bestie-Report-Expires-At'));
        if (!content.ok || !content.headers.get('content-type')?.startsWith(inertDelivery ? 'text/plain' : 'text/html')
            || !validReportDate(expiry) || expiry <= Date.now()) { throw new Error(); }
        const value = await content.text();
        if (value.length > 5242880 || current !== generation || document.hidden || expiry <= Date.now()) { throw new Error(); }
        if (!fenceExpiry(Math.min(expiry, statusExpiry))) { return; }
        clearTimeout(timeout);
        setHtml(value);
        monitorTimer = setTimeout(() => { void monitor(current); }, 2000);
      } catch {
        if (current === generation) { unavailable(); }
      }
    };
    const revalidate = () => { void validate(); };
    const restore = (event: PageTransitionEvent) => { if (event.persisted) { revalidate(); } };
    const visibility = () => { if (document.hidden) { clear(); } else { revalidate(); } };
    window.addEventListener('focus', revalidate);
    window.addEventListener('online', revalidate);
    window.addEventListener('pageshow', restore);
    window.addEventListener('pagehide', clear);
    document.addEventListener('visibilitychange', visibility);
    revalidate();
    return () => {
      clear(); window.removeEventListener('focus', revalidate); window.removeEventListener('online', revalidate);
      window.removeEventListener('pageshow', restore); window.removeEventListener('pagehide', clear);
      document.removeEventListener('visibilitychange', visibility);
    };
  }, [singleRead, transport, id]);
  return <ReportPage immersive={!!id} message={message} expiresAt={expiresAt} warnings={report.warnings} action={action}>
    {html && <iframe title="Report" sandbox={popups ? 'allow-popups allow-popups-to-escape-sandbox' : ''}
referrerPolicy="no-referrer" srcDoc={report.html} />}
  </ReportPage>;
}
