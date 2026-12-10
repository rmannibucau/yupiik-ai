import { useEffect, useState } from 'react';
import { Pairing } from './BestieApp';
import { authenticatedTransport } from './management';

/** No report markup enters the management DOM or any persistent browser cache. */
export function ReportViewer() {
  const [transport, setTransport] = useState<typeof fetch>();
  const [html, setHtml] = useState('');
  const [message, setMessage] = useState('Pair the viewer origin explicitly.');
  const id = /^\/reports\/([A-Za-z0-9_-]+)$/.exec(window.location.pathname)?.[1];
  useEffect(() => {
    if (!transport || !id) { return; }
    let generation = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let monitorTimer: ReturnType<typeof setTimeout> | undefined;
    let timeout: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | undefined;
    let earliestExpiry: number | undefined;
    const clear = () => { generation++; controller?.abort(); clearTimeout(timer); clearTimeout(monitorTimer); clearTimeout(timeout); setHtml(''); };
    const unavailable = () => { clear(); setMessage('Report unavailable, expired, purged, or authorization lost. Controlled copy discarded.'); };
    const fenceExpiry = (advertised: number) => {
      earliestExpiry = Math.min(earliestExpiry ?? advertised, advertised);
      clearTimeout(timer);
      const expire = () => { clear(); setMessage('Report expired; controlled copy discarded.'); };
      if (earliestExpiry <= Date.now()) { expire(); return false; }
      timer = setTimeout(expire, Math.min(earliestExpiry - Date.now(), 2147483647));
      setMessage('Unverified task output; static HTML only. Expires at ' + new Date(earliestExpiry).toISOString());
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
        if (!metadata || metadata.status !== 'published' || !Number.isSafeInteger(metadata.expiresAt) || !metadata.expiresAt || metadata.expiresAt <= Date.now()) { unavailable(); return; }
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
      try {
        const status = await transport(`/api/reports/${id}/status`, { signal });
        if (!status.ok) { throw new Error(); }
        const metadata = await status.json() as { status?: string; expiresAt?: number };
        if (metadata.status !== 'published' || !Number.isSafeInteger(metadata.expiresAt) || !metadata.expiresAt || metadata.expiresAt <= Date.now()) { throw new Error(); }
        const content = await transport(`/api/reports/${id}/content`, { signal });
        const expiry = Number(content.headers.get('X-Bestie-Report-Expires-At'));
        if (!content.ok || !content.headers.get('content-type')?.startsWith('text/html')
            || !Number.isSafeInteger(expiry) || expiry <= Date.now()) { throw new Error(); }
        const value = await content.text();
        if (value.length > 5242880 || current !== generation || document.hidden || expiry <= Date.now()) { throw new Error(); }
        if (!fenceExpiry(Math.min(expiry, metadata.expiresAt))) { return; }
        setHtml(value);
        monitorTimer = setTimeout(() => { void monitor(current); }, 2000);
      } catch {
        if (current === generation) { unavailable(); }
      }
    };
    const revalidate = () => { void validate(); };
    const visibility = () => { if (document.hidden) { clear(); } else { revalidate(); } };
    window.addEventListener('focus', revalidate);
    window.addEventListener('online', revalidate);
    window.addEventListener('pageshow', revalidate);
    window.addEventListener('pagehide', clear);
    document.addEventListener('visibilitychange', visibility);
    revalidate();
    return () => {
      clear(); window.removeEventListener('focus', revalidate); window.removeEventListener('online', revalidate);
      window.removeEventListener('pageshow', revalidate); window.removeEventListener('pagehide', clear);
      document.removeEventListener('visibilitychange', visibility);
    };
  }, [transport, id]);
  if (!transport) { return <Pairing viewer onPaired={token => {
    setTransport(() => authenticatedTransport(token, () => { setHtml(''); setTransport(undefined); }));
  }} />; }
  return <main className="bestie-page"><header className="bestie-management-header"><div>
    <h1>Bestie report viewer</h1><p role="status">{message}</p>
    </div><button onClick={() => { setHtml(''); setTransport(undefined); }}>Discard content and local viewer access</button>
    </header>
    {html && <iframe title="Unverified report" sandbox="" referrerPolicy="no-referrer" srcDoc={html} />}
  </main>;
}
