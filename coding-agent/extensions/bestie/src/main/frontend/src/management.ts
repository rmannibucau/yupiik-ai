import { webFetch } from '@shared/api/transport';

export const pages = ['tasks', 'automations', 'runs', 'inbox', 'knowledge', 'settings', 'configuration', 'reports', 'diagnostics', 'activity', 'custom-tools', 'secrets', 'report-users', 'service'] as const;
export type Page = typeof pages[number];
export type Action = { id: string; paid: boolean; destructive: boolean; input: boolean };
export type Row = { id: string; revision: string; title: string; fields: Record<string, unknown>; actions: Action[] };
export type View = { page: Page; revision: string; status: string; message: string; rows: Row[]; actions: Action[]; resolvedProjectIds?: string[] };
export type Command = { target: string; expectedRevision: string; targetRevision: string; requestId: string; consent: boolean; input: Record<string, unknown> };
export type Result = { status: string; message: string; data: Record<string, unknown> };
export class TaskRunRefused extends Error {
  constructor(readonly reasonCode: string, detail: string) { super(detail); }
}
export class ManagementRejected extends Error {
  constructor(readonly status: number, detail: string) { super(detail); this.name = 'ManagementRejected'; }
}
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

type AccessCredential = { token: string; generation: number };
type RenewableAccess = {
  credential: () => Promise<AccessCredential>;
  renewAfterDenial: (generation: number) => Promise<boolean>;
  forbidden?: (generation: number) => void;
};

/** Same-origin access only. A sent write is never replayed, even after successful renewal. */
export function authenticatedTransport(access: string | RenewableAccess, lost: () => void, transport: typeof fetch = fetch): typeof fetch {
  return async (input, init) => {
    const request = input instanceof Request ? new Request(input, init)
      : new Request(new URL(String(input), window.location.origin), init);
    const url = new URL(request.url);
    if (url.origin !== window.location.origin || !url.pathname.startsWith('/api/') || url.hash
        || url.pathname === '/api/pair' || url.pathname.startsWith('/api/bestie-session')
        || (url.search && !isTaskChoiceQuery(url, request.method))) {
      throw new Error('Cross-origin or URL-credential transport refused');
    }
    const send = (token: string) => {
      request.signal.throwIfAborted();
      const headers = new Headers(request.headers);
      headers.set('authorization', `Bearer ${token}`);
      return transport(new Request(request, { headers }), { credentials: 'omit', cache: 'no-store', mode: 'cors', redirect: 'error' });
    };
    request.signal.throwIfAborted();
    const credential = typeof access === 'string' ? { token: access, generation: 0 } : await access.credential();
    const response = await send(credential.token);
    if (response.status === 401 || response.status === 403) {
      const chatRoute = url.pathname === managementChatPath || url.pathname === `${managementChatPath}/confirm`;
      // These chat denials describe policy/route availability, not whether the bearer is still valid.
      const reason = chatRoute ? (await response.clone().json().catch(() => undefined))?.error : undefined;
      const chatDenial = response.status === 403 && reason === 'management-chat-unavailable'
        || response.status === 401 && request.method === 'GET' && url.pathname === managementChatPath
          && reason === 'management-authentication-required'; // Older vault listeners gate the absent route as admin-only.
      if (!chatDenial) {
        if (typeof access === 'string') { lost(); }
        else if (response.status === 403) { access.forbidden?.(credential.generation); }
        else {
          const renewed = access.renewAfterDenial(credential.generation);
          if (request.method === 'GET' && await renewed) {
            const retryCredential = await access.credential();
            const retry = await send(retryCredential.token);
            if (retry.status === 403) { access.forbidden?.(retryCredential.generation); }
            return retry;
          }
        }
      }
    }
    return response;
  };
}

export async function pair(credential: string): Promise<unknown> {
  const response = await fetch('/api/pair', {
    method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error',
    headers: { 'content-type': 'application/json' }, body: JSON.stringify({ credential }),
  });
  if (!response.ok) { throw new Error('Pairing unavailable, denied or expired'); }
  return response.json();
}

async function checked<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await webFetch(`/api/bestie/${path}`, { ...init, cache: 'no-store', credentials: 'omit' });
  if (!response.ok) {
    let detail: string | undefined;
    const taskRun = path === 'tasks/actions/RUN';
    const admission = taskRun || path === 'runs/actions/RESUME';
    const taskSave = path === 'tasks/actions/SAVE';
    if (response.status === 400 && (admission || taskSave)) {
      const rejection = await response.json().catch(() => undefined);
      // These management envelopes carry server-allowlisted diagnostics.
      const diagnostic: unknown = rejection?.detail;
      if (rejection?.error === (admission ? 'admission-rejected' : 'task-policy-rejected') && typeof diagnostic === 'string') {
        detail = diagnostic;
        if (taskRun && diagnostic.trim() && typeof rejection.reasonCode === 'string' && /^[a-z][a-z-]{0,63}$/.test(rejection.reasonCode)) {
          throw new TaskRunRefused(rejection.reasonCode, diagnostic);
        }
      }
    }
    if (taskRun) { throw new Error('Task run status unknown'); }
    const message = detail ?? (response.status === 409 ? 'Revision changed. Reload; do not resubmit an old action.'
      : 'Unavailable, denied, or action status unknown. Inspect receipts before starting a new action.');
    if ([400, 401, 403, 409, 413].includes(response.status) || (path === 'runs/actions/RECONCILE' && response.status === 404)) {
      throw new ManagementRejected(response.status, message);
    }
    throw new Error(message);
  }
  return response.json() as Promise<T>;
}
export function read(page: Page | 'task-choices', target = '', signal?: AbortSignal) {
  return checked<View>(page + (target ? `/${encodeURIComponent(target)}` : ''), { signal });
}

export function readRunsByLogCorrelation(id: string, signal?: AbortSignal) {
  return checked<View>(`runs/correlation/${encodeURIComponent(id)}`, { signal });
}
export type UnblockResult = { status: 'eligible'; reason: string; token: string }
  | { status: 'blocked' | 'abandoned'; reason: string };
export async function ownerUnblock(runId: string, generation: string, confirmationToken?: string): Promise<UnblockResult> {
  const apply = confirmationToken !== undefined;
  const result = await checked<{ status?: unknown; reason?: unknown; token?: unknown; runId?: unknown; generation?: unknown }>(
    `runs/${encodeURIComponent(runId)}/unblock/${apply ? 'apply' : 'check'}`, {
      method: 'POST', headers: { 'content-type': 'application/json', 'x-bestie-owner-unblock': '1' },
      body: JSON.stringify(apply ? { generation, token: confirmationToken,
        acceptance: 'verified-cleanup-accept-unknown-effects-no-replay' } : { generation }),
    });
  if (result?.runId === runId && result.generation === generation && typeof result.reason === 'string' && result.reason.trim()) {
    if (result.status === 'blocked' || (apply && result.status === 'abandoned')) {
      return { status: result.status, reason: result.reason };
    }
    if (!apply && result.status === 'eligible' && typeof result.token === 'string' && result.token.trim() && result.token.length <= 4096) {
      return { status: result.status, reason: result.reason, token: result.token };
    }
  }
  throw new Error('Unbound owner recovery response');
}

export type AdmissionFence = { generation: string; revision: string };
export type AdmissionRestoration = AdmissionFence & { status: 'eligible' | 'blocked' | 'restored'; reason: string };

export async function ownerRestoreAdmissions(fence?: AdmissionFence): Promise<AdmissionRestoration> {
  const response = await webFetch(`/api/bestie/service/admissions/${fence ? 'apply' : 'check'}`, {
    method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error',
    headers: { 'content-type': 'application/json', 'x-bestie-owner-restore': '1' },
    body: JSON.stringify(fence ? { generation: fence.generation, revision: fence.revision,
      acceptance: 'restore-admissions-no-replay' } : {}),
  });
  if (response.status === 401 || response.status === 403) {
    throw new ManagementRejected(response.status, 'Owner authorization was denied.');
  }
  if (response.status !== 200) { throw new Error('Admission restoration response unavailable'); }
  const result = await response.json() as Partial<AdmissionRestoration> | null;
  if (typeof result?.generation === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(result.generation)
    && typeof result.revision === 'string' && /^[1-9][0-9]{0,18}$/.test(result.revision)
    && (result.revision.length < 19 || result.revision <= '9223372036854775807')
    && typeof result.reason === 'string' && /^[a-z][a-z0-9-]{0,127}$/.test(result.reason)
    && (result.status === 'blocked' || (!fence && result.status === 'eligible' && result.reason === 'clean-fence')
      || (fence && result.status === 'restored' && result.reason === 'admissions-restored'
        && result.generation === fence.generation && BigInt(result.revision) > BigInt(fence.revision)))) {
    return { generation: result.generation, revision: result.revision, reason: result.reason, status: result.status };
  }
  throw new Error('Unverified admission restoration response');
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
