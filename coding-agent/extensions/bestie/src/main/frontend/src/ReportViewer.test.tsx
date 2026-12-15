import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ReportViewer } from './ReportViewer';

vi.mock('./BestieApp', () => ({ Pairing: ({ onPaired }: { onPaired: (token: string) => void }) => <button onClick={() => onPaired('viewer-only')}>Pair viewer</button> }));
let container: HTMLDivElement;
let root: Root;
let hidden = false;
let status = 200;
let calls: string[];
let metadataExpiry: number | undefined;
let contentExpiry: number | undefined;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  hidden = false; status = 200; calls = [];
  metadataExpiry = undefined; contentExpiry = undefined;
  window.history.replaceState({}, '', '/reports/report1');
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const request = input as Request; calls.push(new URL(request.url).pathname);
    expect(request.headers.get('authorization')).toBe('Bearer viewer-only');
    if (request.url.endsWith('/status')) {
      return new Response(JSON.stringify({ status: 'published', expiresAt: metadataExpiry ?? Date.now() + 10000 }), { status });
    }
    return new Response('<html><body><script>untrusted()</script><p>Unverified</p></body></html>', {
      headers: { 'content-type': 'text/html', 'X-Bestie-Report-Expires-At': String(contentExpiry ?? Date.now() + 10000) },
    });
  }));
  container = document.createElement('div'); document.body.append(container); root = createRoot(container);
});
afterEach(async () => { await act(async () => root.unmount()); container.remove(); delete document.documentElement.dataset.bestieReportAuth; vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });
async function mountAndPair() {
  await act(async () => { root.render(<ReportViewer />); });
  expect(calls).toHaveLength(0);
  await act(async () => { container.querySelector('button')!.click(); });
}

it('uses an empty sandbox, never inserts report markup in the parent, and clears on hide/logout', async () => {
  await mountAndPair();
  const iframe = container.querySelector('iframe')!;
  expect(container.querySelector('.bestie-shell-header .bestie-brand')?.textContent).toBe('Bestie');
  expect(container.querySelector('main h1')).toBeNull();
  expect(container.querySelector('.bestie-shell-header time')?.parentElement?.textContent).toContain('Available until');
  expect(iframe).not.toBeNull(); expect(iframe.getAttribute('sandbox')).toBe('');
  expect(iframe.hasAttribute('allow')).toBe(false); expect(iframe.getAttribute('srcdoc')).toContain('Unverified');
  expect(container.querySelector('script')).toBeNull(); expect(calls).toEqual(['/api/reports/report1/status', '/api/reports/report1/content']);
  hidden = true;
  await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
  expect(container.querySelector('iframe')).toBeNull();
  hidden = false;
  await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
  expect(container.querySelector('iframe')).not.toBeNull();
  await act(async () => { container.querySelector('button')!.click(); });
  expect(container.querySelector('iframe')).toBeNull();
});

it('provides a same-origin back link on a Basic report deep link', async () => {
  document.documentElement.dataset.bestieReportAuth = 'basic';
  vi.mocked(fetch).mockImplementation(async (path, options) => {
    expect(options?.credentials).toBe('same-origin');
    const expiresAt = Date.now() + 10000;
    expect(path).toBe('/api/reports/report1/content');
    return new Response('<p>Report</p>', {
      headers: { 'content-type': 'text/html', 'X-Bestie-Report-Expires-At': String(expiresAt) },
    });

it.each([true, false])('keeps approval controls in the report header and applies only local copies (Basic=%s)', async basic => {
  if (basic) { document.documentElement.dataset.bestieReportAuth = 'basic'; }
  vi.mocked(fetch).mockImplementation(async path => {
    const expiresAt = Date.now() + 10000;
    if (`${path instanceof Request ? path.url : path}`.endsWith('/status')) {
      return Response.json({ status: 'published', expiresAt });
    }
    return new Response('<!doctype html><html><head>' +
      '<meta name="bestie-report-resource" content="Stylesheet: https://cdn.example/theme.css" data-css=".ok{color:red}">' +
      '<meta name="bestie-report-resource" content="Stylesheet: https://cdn.example/text.css" data-css="p{font-weight:bold}">' +
      '<meta name="bestie-report-resource" content="Script">' +
      '</head><body><p class="ok">Report</p></body></html>', {
      headers: { 'content-type': 'text/html', 'X-Bestie-Report-Expires-At': String(expiresAt) },
    });
  });
  if (basic) { await act(async () => root.render(<ReportViewer />)); } else { await mountAndPair(); }
  const header = container.querySelector('header')!;
  const frame = container.querySelector('iframe')!;
  const press = async (label: string) => await act(async () => {
    Array.from(header.querySelectorAll('button')).find(b => b.textContent === label)!.click();
  });
  expect(header.querySelector('summary')?.textContent).toBe('Blocked resources (3)');
  expect(frame.srcdoc).toContain('<p class="ok">');
  await press('Allow once');
  expect(frame.srcdoc).toContain('style="color:red"');
  expect(header.querySelector('summary')?.textContent).toBe('Blocked resources (2)');
  await press('Allow all eligible');
  expect(frame.srcdoc).toContain('style="font-weight:bold;color:red"');
  expect(header.querySelector('summary')?.textContent).toBe('Blocked resources (1)');
  expect(header.textContent).toContain('Not eligible');
  await press('Reset view approvals');
  expect(frame.srcdoc).toContain('<p class="ok">');
  expect(fetch).toHaveBeenCalledTimes(basic ? 1 : 2);
});
  });
  await act(async () => root.render(<ReportViewer />));
  const back = container.querySelector('.bestie-shell-header a');
  expect(back?.getAttribute('href')).toBe('/');
  expect(back?.textContent).toContain('All reports');
  const frame = container.querySelector('iframe');
  expect(frame?.getAttribute('sandbox')).toBe('allow-popups allow-popups-to-escape-sandbox');
  expect(frame?.closest('.bestie-report-viewport')).not.toBeNull();
  expect(back?.closest('nav')?.getAttribute('aria-label')).toBe('Bestie report navigation');
  expect(frame?.getAttribute('srcdoc')).toBe('<p>Report</p>');
  expect(fetch).toHaveBeenCalledTimes(1);
});

it('uses browser credentials for the Basic index and removes the list when access is revoked', async () => {
  vi.useFakeTimers();
  document.documentElement.dataset.bestieReportAuth = 'basic';
  window.history.replaceState({}, '', '/');
  vi.mocked(fetch).mockImplementation(async (path, options) => {
    expect(path).toBe('/api/reports');
    expect(options?.credentials).toBe('same-origin');
    expect(options?.headers).toBeUndefined();
    return new Response(JSON.stringify([{ reportId: 'published', title: 'Published report',
      summary: 'Report summary', expiresAt: Date.now() + 10000 }, { reportId: 'old', title: 'Expired report', expiresAt: Date.now() - 1 }]), { status });
  });
  await act(async () => root.render(<ReportViewer />));
  expect(container.querySelector('main h1')?.textContent).toBe('Bestie reports');
  const card = container.querySelector('li.bestie-card');
  expect(card?.querySelector('a')?.getAttribute('href')).toBe('/reports/published');
  expect(card?.querySelector('p')?.textContent).toBe('Report summary');
  expect(container.textContent).not.toContain('Expired report');
  expect(container.textContent).not.toContain('Pair viewer');
  status = 401;
  await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
  expect(container.querySelector('a')).toBeNull();
  expect(container.textContent).toContain('Reports unavailable');
});

it('keeps the index visible during refresh but removes expired entries without waiting on the network', async () => {
  vi.useFakeTimers();
  document.documentElement.dataset.bestieReportAuth = 'basic';
  window.history.replaceState({}, '', '/');
  const expiresAt = Date.now() + 6000;
  vi.mocked(fetch).mockResolvedValueOnce(new Response(JSON.stringify([{ reportId: 'published', title: 'Published report', expiresAt }])));
  vi.mocked(fetch).mockImplementation(() => new Promise(() => {}));
  await act(async () => root.render(<ReportViewer />));
  await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
  expect(container.querySelector('a[href="/reports/published"]')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
  expect(container.querySelector('a[href="/reports/published"]')).toBeNull();
});

it('preserves run-start order from the index within groups and shows local publication times', async () => {
  document.documentElement.dataset.bestieReportAuth = 'basic';
  window.history.replaceState({}, '', '/');
  const old = Date.UTC(2026, 11, 12, 14);
  const recent = old + 3600000;
  const expiresAt = Date.now() + 10000;
  const report = (reportId: string, context: { taskId: string }, publishedAt?: number,
    source?: string, automationId?: string) => ({ reportId, title: reportId, expiresAt, publishedAt, context, source, automationId });
  const task = { taskId: 'shared-task' };
  vi.mocked(fetch).mockResolvedValue(new Response(JSON.stringify([
    report('auto-new', { taskId: 'other-task' }, old, 'scheduled', 'daily'),
    report('manual-new', task, old, 'manual'),
    report('auto-old', task, recent, 'scheduled', 'daily'),
    report('manual-old', task, recent, 'manual'),
    report('auto-other', task, recent, 'scheduled', 'weekly'),
    report('manual-other', { taskId: 'other-task' }, recent, 'manual'),
    report('unbound-schedule', task, recent, 'scheduled'),
    report('undated', task),
  ])));
  await act(async () => root.render(<ReportViewer />));
  const group = (heading: string) => [...container.querySelectorAll('h2, h3')]
    .find(element => element.textContent === heading)?.parentElement;
  const links = (heading: string) => [...(group(heading)?.querySelectorAll('a') ?? [])].map(a => a.textContent);
  expect(links('Automation: daily')).toEqual(['auto-new', 'auto-old']);
  expect(links('Automation: weekly')).toEqual(['auto-other']);
  expect(group('Manual')?.contains(group('Task: shared-task') ?? null)).toBe(true);
  expect(links('Task: shared-task')).toEqual(['manual-new', 'manual-old']);
  expect(links('Task: other-task')).toEqual(['manual-other']);
  expect(links('Unknown source')).toEqual(['unbound-schedule', 'undated']);
  const times = group('Automation: daily')?.querySelectorAll('li:first-child time');
  expect(times?.[0].getAttribute('datetime')).toBe('2026-12-12T14:00:00.000Z');
  expect(times?.[0].getAttribute('title')).toBe('2026-12-12T14:00:00.000Z');
  const date = new Intl.DateTimeFormat(undefined, { year: 'numeric', month: '2-digit', day: '2-digit' });
  const time = new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  expect(times?.[0].textContent).toBe(`${date.format(old)} ${time.format(old)}`);
  expect(times?.[1].getAttribute('datetime')).toBe(new Date(expiresAt).toISOString());
  expect(container.querySelector('a[href="/reports/undated"]')?.closest('li')?.textContent).not.toContain('Published:');
});

it('revalidates on focus/reconnect and discards content on purge or authentication loss', async () => {
  await mountAndPair(); expect(container.querySelector('iframe')).not.toBeNull();
  status = 410;
  await act(async () => { window.dispatchEvent(new Event('focus')); });
  expect(container.querySelector('iframe')).toBeNull(); expect(container.textContent).toContain('no longer available');
  status = 401;
  await act(async () => { window.dispatchEvent(new Event('online')); });
  expect(container.querySelector('iframe')).toBeNull(); expect(container.textContent).toContain('Pair viewer');
});

it('notices purge in an already-visible viewer without downloading the HTML again', async () => {
  vi.useFakeTimers();
  await mountAndPair();
  expect(container.querySelector('iframe')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
  expect(calls.filter(path => path.endsWith('/content'))).toHaveLength(1);
  expect(container.querySelector('iframe')).not.toBeNull();
  status = 410;
  await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.textContent).toContain('no longer available');
});

it('discards visible content when availability cannot be established within its bounded poll', async () => {
  vi.useFakeTimers();
  await mountAndPair();
  vi.mocked(fetch).mockImplementation(() => new Promise(() => {}));
  await act(async () => { await vi.advanceTimersByTimeAsync(7000); });
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.textContent).toContain('no longer available');
});

it('applies a shortened metadata deadline immediately rather than waiting for another poll', async () => {
  vi.useFakeTimers();
  await mountAndPair();
  metadataExpiry = Date.now() + 2500;
  await act(async () => { await vi.advanceTimersByTimeAsync(2499); });
  expect(container.querySelector('iframe')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(1); });
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.textContent).toContain('This report has expired');
  expect(calls.filter(path => path.endsWith('/content'))).toHaveLength(1);
});

it('uses the earlier status deadline even when the content header advertises a later expiry', async () => {
  vi.useFakeTimers();
  metadataExpiry = Date.now() + 5000;
  contentExpiry = Date.now() + 10000;
  await mountAndPair();
  await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
  expect(container.querySelector('iframe')).toBeNull();
});

it('cannot extend an observed deadline by refreshing the same report', async () => {
  vi.useFakeTimers();
  metadataExpiry = Date.now() + 4000;
  contentExpiry = Date.now() + 8000;
  await mountAndPair();
  await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
  metadataExpiry = Date.now() + 20000;
  contentExpiry = metadataExpiry;
  await act(async () => { window.dispatchEvent(new Event('focus')); });
  expect(container.querySelector('iframe')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(3000); });
  expect(container.querySelector('iframe')).toBeNull();
});
