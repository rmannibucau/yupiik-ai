import { webFetch, configureWebTransport } from '@shared/api/transport';

export const pages = ['tasks', 'automations', 'runs', 'inbox', 'knowledge', 'settings', 'configuration', 'reports', 'diagnostics', 'activity', 'custom-tools', 'secrets', 'report-users'] as const;
export type Page = typeof pages[number];
export type Action = { id: string; paid: boolean; destructive: boolean; input: boolean };
export type Row = { id: string; revision: string; title: string; fields: Record<string, unknown>; actions: Action[] };
export type View = { page: Page; revision: string; status: string; message: string; rows: Row[]; actions: Action[] };
export type Command = { target: string; expectedRevision: string; targetRevision: string; requestId: string; consent: boolean; input: Record<string, unknown> };
export type Result = { status: string; message: string; data: Record<string, unknown> };
export const managementChatPath = '/api/bestie/management-chat';

function isTaskChoiceQuery(url: URL, method: string) {
  if (method !== 'GET' || !/^\/api\/bestie\/task-choices(?:\/[A-Za-z0-9][A-Za-z0-9_-]{0,127})?$/.test(url.pathname)) { return false; }
  const keys = new Set<string>();
  for (const [key, value] of url.searchParams) {
    if ((key !== 'agent' && key !== 'modelRef') || !value || keys.has(key)) { return false; }
    keys.add(key);
  }
  return keys.size > 0;
}

/** One in-memory capability for the management origin only. Never sends it to viewer URLs or URL parameters. */
export function authenticatedTransport(token: string, lost: () => void, transport: typeof fetch = fetch): typeof fetch {
  return async (input, init) => {
    const request = input instanceof Request ? new Request(input, init)
      : new Request(new URL(String(input), window.location.origin), init);
    const url = new URL(request.url);
    if (url.origin !== window.location.origin || !url.pathname.startsWith('/api/') || url.hash
        || (url.search && !isTaskChoiceQuery(url, request.method))) {
      throw new Error('Cross-origin or URL-credential transport refused');
    }
    const headers = new Headers(request.headers);
    headers.set('authorization', `Bearer ${token}`);
    const response = await transport(new Request(request, { headers }), { credentials: 'omit', cache: 'no-store', redirect: 'error' });
    if (response.status === 401 || response.status === 403) {
      const chatRoute = url.pathname === managementChatPath || url.pathname === `${managementChatPath}/confirm`;
      // These chat denials describe policy/route availability, not whether the bearer is still valid.
      const reason = chatRoute ? (await response.clone().json().catch(() => undefined))?.error : undefined;
      const chatDenial = response.status === 403 && reason === 'management-chat-unavailable'
        || response.status === 401 && request.method === 'GET' && url.pathname === managementChatPath
          && reason === 'management-authentication-required'; // Older vault listeners gate the absent route as admin-only.
      if (!chatDenial) { lost(); }
    }
    return response;
  };
}

export async function pair(credential: string): Promise<{ accessCapability: string; configurationCapability?: string }> {
  const response = await fetch('/api/pair', {
    method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error',
    headers: { 'content-type': 'application/json' }, body: JSON.stringify({ credential }),
  });
  if (!response.ok) { throw new Error('Pairing unavailable, denied or expired'); }
  const { accessCapability, configurationCapability } = await response.json() as Record<string, unknown>;
  const valid = (token: unknown): token is string => typeof token === 'string' && /^[A-Za-z0-9_-]{43}$/.test(token);
  if (!valid(accessCapability)) { throw new Error('Invalid pairing response'); }
  return { accessCapability, configurationCapability: valid(configurationCapability) && configurationCapability !== accessCapability
    ? configurationCapability : undefined };
}

async function checked<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await webFetch(`/api/bestie/${path}`, { ...init, cache: 'no-store', credentials: 'omit' });
  if (!response.ok) {
    let admissionDetail: string | undefined;
    if (response.status === 400 && (path === 'tasks/actions/RUN' || path === 'runs/actions/RESUME')) {
      const rejection = await response.json().catch(() => undefined);
      // Only this management envelope carries a server-allowlisted diagnostic.
      if (rejection?.error === 'admission-rejected' && typeof rejection.detail === 'string') {
        admissionDetail = rejection.detail;
      }
    }
    const error = new Error(admissionDetail ?? (response.status === 409 ? 'Revision changed. Reload; do not resubmit an old action.'
      : 'Unavailable, denied, or action status unknown. Inspect receipts before starting a new action.'));
    if ([400, 401, 403, 409, 413].includes(response.status)) { error.name = 'ManagementRejected'; }
    throw error;
  }
  return response.json() as Promise<T>;
}
export function read(page: Page | 'task-choices', target = '', signal?: AbortSignal) {
  return checked<View>(page + (target ? `/${encodeURIComponent(target)}` : ''), { signal });
}
export function readEditDraft(page: 'tasks' | 'automations' | 'settings', target: string, signal: AbortSignal) {
  return checked<{ input: unknown; revision: string; targetRevision: string }>(
    `${page}${page === 'settings' ? '' : `/${encodeURIComponent(target)}`}/draft`, { signal });
}
export const managementReportTransport: typeof fetch = async (input, init) => {
  const route = /^\/api\/reports\/([A-Za-z0-9_-]+)\/(content|status)$/.exec(String(input));
  if (!route) { throw new Error('Invalid report request'); }
  const content = route[2] === 'content';
  const response = await webFetch(`/api/bestie/reports/${route[1]}/${content ? 'preview' : 'status'}`, init);
  if (!content || !response.ok) { return response; }
  const preview = await response.json() as { html?: unknown; expiresAt?: unknown };
  if (typeof preview.html !== 'string' || typeof preview.expiresAt !== 'number') { throw new Error('Invalid report preview'); }
  return new Response(preview.html, { headers: {
    'content-type': 'text/html', 'X-Bestie-Report-Expires-At': String(preview.expiresAt),
  } });
};
export function readTaskChoices(policy: string, agent: string, modelRef: string, signal?: AbortSignal) {
  const query = [agent && `agent=${encodeURIComponent(agent)}`, modelRef && `modelRef=${encodeURIComponent(modelRef)}`].filter(Boolean).join('&');
  return checked<View>(`task-choices${policy ? `/${encodeURIComponent(policy)}` : ''}${query ? `?${query}` : ''}`, { signal });
}
export function mutate(page: Page, action: Action, command: Command, runInputJson?: string) {
  let body: string;
  if (action.id === 'RUN' && runInputJson !== undefined) {
    // Validate the fragment but preserve its number tokens (task integers are signed 64-bit).
    const parsed: unknown = JSON.parse(runInputJson);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) { throw new Error('Run input must be a JSON object'); }
    const { input: _input, ...envelope } = command;
    body = `${JSON.stringify(envelope).slice(0, -1)},"input":${runInputJson}}`;
  } else {
    body = JSON.stringify(command);
  }
  return checked<Result>(`${page}/actions/${action.id}`, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body,
  });
}
export async function logout() {
  try { await checked('logout', { method: 'POST', headers: { 'content-type': 'application/json' }, body: '{}' }); }
  finally { configureWebTransport(); }
}

/** Link metadata is untrusted. Only an exact literal-loopback report navigation is supported; no credentials. */
export function reportLink(value: unknown): string | undefined {
  if (typeof value !== 'string') { return undefined; }
  try {
    const url = new URL(value);
    if (url.protocol !== 'http:' || !['127.0.0.1', '[::1]', 'localhost'].includes(url.hostname)
        || url.origin === window.location.origin || url.username || url.password || url.search || url.hash
        || !/^\/reports\/[A-Za-z0-9_-]+$/.test(url.pathname)) { return undefined; }
    return url.href;
  } catch { return undefined; }
}
