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

it('uses browser credentials for the Basic index and removes the list when access is revoked', async () => {
  vi.useFakeTimers();
  document.documentElement.dataset.bestieReportAuth = 'basic';
  window.history.replaceState({}, '', '/');
  vi.mocked(fetch).mockImplementation(async (path, options) => {
    expect(path).toBe('/api/reports');
    expect(options?.credentials).toBe('same-origin');
    expect(options?.headers).toBeUndefined();
    return new Response(JSON.stringify([{ reportId: 'published', title: 'Published report',
      expiresAt: Date.now() + 10000 }, { reportId: 'old', title: 'Expired report', expiresAt: Date.now() - 1 }]), { status });
  });
  await act(async () => root.render(<ReportViewer />));
  expect(container.querySelector('a')?.getAttribute('href')).toBe('/reports/published');
  expect(container.textContent).not.toContain('Expired report');
  expect(container.textContent).not.toContain('Pair viewer');
  status = 401;
  await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
  expect(container.querySelector('a')).toBeNull();
  expect(container.textContent).toContain('Reports unavailable');
});

it('revalidates on focus/reconnect and discards content on purge or authentication loss', async () => {
  await mountAndPair(); expect(container.querySelector('iframe')).not.toBeNull();
  status = 410;
  await act(async () => { window.dispatchEvent(new Event('focus')); });
  expect(container.querySelector('iframe')).toBeNull(); expect(container.textContent).toContain('unavailable');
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
  expect(container.textContent).toContain('Controlled copy discarded');
});

it('discards visible content when availability cannot be established within its bounded poll', async () => {
  vi.useFakeTimers();
  await mountAndPair();
  vi.mocked(fetch).mockImplementation(() => new Promise(() => {}));
  await act(async () => { await vi.advanceTimersByTimeAsync(7000); });
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.textContent).toContain('Controlled copy discarded');
});

it('applies a shortened metadata deadline immediately rather than waiting for another poll', async () => {
  vi.useFakeTimers();
  await mountAndPair();
  metadataExpiry = Date.now() + 2500;
  await act(async () => { await vi.advanceTimersByTimeAsync(2499); });
  expect(container.querySelector('iframe')).not.toBeNull();
  await act(async () => { await vi.advanceTimersByTimeAsync(1); });
  expect(container.querySelector('iframe')).toBeNull();
  expect(container.textContent).toContain('Report expired');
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
