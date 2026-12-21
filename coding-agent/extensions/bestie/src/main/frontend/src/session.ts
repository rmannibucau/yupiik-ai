import { authenticatedTransport } from './management';

const refreshKey = 'bestie.refresh';
const sessionPath = '/api/bestie-session';
const refreshPath = `${sessionPath}/refresh`;
const opaque = (value: unknown): value is string => typeof value === 'string' && /^[A-Za-z0-9_-]+$/.test(value);
const jwt = /^[A-Za-z0-9_-]+\.([A-Za-z0-9_-]+)\.[A-Za-z0-9_-]+$/;

type Identity = { sub: string; roles: string[]; exp: number; sid: string };
type Refresh = { token: string; kind: 'opaque' } | { token: string; kind: 'signed'; jti: string };
type Session = { access: string; configuration?: string; refresh: Refresh; identity: Identity; management: boolean };
export type SessionView = { identity: Identity; management: boolean; configuration: boolean };

export const isViewerCapability = (value: unknown): value is string => typeof value === 'string' && jwt.test(value);

// Decoded claims are for client-side session handling only. The server validates credentials and permissions.
function decodePayload(payload: string): Record<string, unknown> | null {
  const bytes = Uint8Array.from(atob(payload.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
  return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
}

function parseRefresh(token: unknown): Refresh | undefined {
  if (opaque(token)) { return { token, kind: 'opaque' }; }
  if (!isViewerCapability(token)) { return undefined; }
  try {
    const claims = decodePayload(jwt.exec(token)![1]);
    if (claims?.purpose === 'refresh' && typeof claims.jti === 'string' && claims.jti.trim()) {
      return { token, kind: 'signed', jti: claims.jti };
    }
  } catch { /* Invalid JWT payload. */ }
}

function parseSession(value: unknown, daemon: boolean): Session {
  const invalid = () => new Error('Invalid Bestie session');
  if (!value || typeof value !== 'object') { throw invalid(); }
  const data = value as Record<string, unknown>;
  const access = daemon ? data.token : data.accessCapability;
  const payload = typeof access === 'string' && jwt.exec(access)?.[1];
  const refresh = parseRefresh(data.refreshToken);
  if (typeof access !== 'string' || !payload || !refresh) { throw invalid(); }
  const identity = decodePayload(payload);
  if (!identity || identity.purpose === 'refresh' || typeof identity.sub !== 'string' || !identity.sub || typeof identity.sid !== 'string' || !identity.sid
      || typeof identity.exp !== 'number' || !Number.isSafeInteger(identity.exp) || identity.exp * 1000 <= Date.now()
      || !Array.isArray(identity.roles) || !identity.roles.every(role => typeof role === 'string' && role)) { throw invalid(); }
  const management = identity.roles.includes('manage') && (!daemon || data.management === true);
  if (!daemon && !management || daemon && !identity.roles.includes('reports.read')) { throw invalid(); }
  const config = data.configurationCapability;
  const configuration = daemon ? (management && identity.roles.includes('configure') ? access : undefined)
    : isViewerCapability(config) && config !== access ? config : undefined;
  return { access, configuration, refresh, identity: identity as Identity, management };
}

const sessionFetch = (path: string, method: 'POST' | 'DELETE', authorization: string, signal?: AbortSignal) => fetch(path, {
  method, headers: { authorization }, signal, credentials: 'omit', cache: 'no-store', mode: 'cors', redirect: 'error',
});

export async function signIn(authorization: string, signal?: AbortSignal): Promise<unknown> {
  const response = await sessionFetch(sessionPath, 'POST', authorization, signal);
  if (!response.ok) { throw new Error('Sign-in rejected'); }
  return response.json();
}

export function bestieSession(daemon: boolean, changed: (view?: SessionView) => void) {
  const lifecycle = new AbortController();
  let current: Session | undefined;
  let generation = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let flight: Promise<boolean> | undefined;
  let signingOut = false;

  function publish() {
    changed(current && { identity: current.identity, management: current.management, configuration: !!current.configuration });
  }

  function schedule() {
    clearTimeout(timer);
    if (!current || signingOut) { return; }
    const remaining = current.identity.exp * 1000 - Date.now();
    timer = setTimeout(() => {
      if (current && current.identity.exp * 1000 <= Date.now()) { void renew(); }
      else { schedule(); }
    }, Math.min(Math.max(0, remaining), 2_147_483_647));
  }

  let persistent = true;

  function stored() {
    if (persistent) {
      try { return localStorage.getItem(refreshKey); }
      catch { persistent = false; }
    }
    return current?.refresh.token ?? null;
  }

  async function exclusive<T>(work: () => Promise<T>): Promise<T> {
    if (persistent && navigator.locks) { return await navigator.locks.request(refreshKey, work); }
    return work();
  }

  function update(next?: Session, mode: 'store' | 'login' | 'memory' = 'store') {
    current = next;
    generation++;
    if (persistent && mode !== 'memory') {
      try {
        // Unlike rotation, a new login ends the previous session in other tabs.
        if (!next || mode === 'login') { localStorage.removeItem(refreshKey); }
        if (next) { localStorage.setItem(refreshKey, next.refresh.token); }
      } catch { persistent = false; }
    }
    schedule();
    publish();
  }

  window.addEventListener('storage', event => {
    if (!persistent || (event.key !== refreshKey && event.key !== null)) { return; }
    if (event.storageArea && event.storageArea !== localStorage) { return; }
    if (event.newValue === null) {
      flight = undefined;
      update(undefined, 'memory');
    }
  }, { signal: lifecycle.signal });

  function renew(): Promise<boolean> {
    if (flight) { return flight; }
    if (signingOut || lifecycle.signal.aborted) { return Promise.resolve(false); }
    const prior = current;
    const started = generation;
    const superseded = () => lifecycle.signal.aborted || generation !== started;
    const pending = Promise.resolve().then(() => exclusive(async () => {
      if (superseded()) { return false; }
      // Another tab may have rotated the single-use token while we waited.
      const refresh = parseRefresh(stored());
      if (!refresh) { update(); return false; }
      try {
        const response = await sessionFetch(refreshPath, 'POST', `Bearer ${refresh.token}`, lifecycle.signal);
        if (!response.ok) { throw new Error('Renewal rejected'); }
        const next = parseSession(await response.json(), daemon);
        if (superseded()) { return false; }
        if (stored() !== refresh.token) { update(undefined, 'memory'); return false; }
        if (next.refresh.kind !== refresh.kind || next.refresh.token === refresh.token
            || (next.refresh.kind === 'signed' && refresh.kind === 'signed' && next.refresh.jti === refresh.jti)
            || (prior && (prior.identity.sid !== next.identity.sid || prior.identity.sub !== next.identity.sub))) {
          throw new Error('Invalid renewal');
        }
        update(next);
        return true;
      } catch {
        // Require sign-in again if renewal fails, including when an opaque token may have been spent.
        if (!superseded()) { update(undefined, stored() === refresh.token ? 'store' : 'memory'); }
        return false;
      }
    })).finally(() => { if (flight === pending) { flight = undefined; } });
    flight = pending;
    return pending;
  }

  function dropConfiguration() {
    if (!current?.configuration) { return; }
    current = { ...current, configuration: undefined };
    publish();
  }

  function transport(scope: 'access' | 'configuration') {
    return authenticatedTransport({
      credential: async () => {
        if (!current || signingOut) { throw new Error('Bestie session unavailable'); }
        if (flight) { await flight; }
        else if (current.identity.exp * 1000 <= Date.now()) { await renew(); }
        const token = current?.[scope];
        if (!token || signingOut || lifecycle.signal.aborted) { throw new Error('Bestie access unavailable'); }
        return { token, generation };
      },
      renewAfterDenial: sentGeneration => {
        if (!current || !current[scope] || signingOut || lifecycle.signal.aborted) { return Promise.resolve(false); }
        return generation === sentGeneration ? renew() : Promise.resolve(true);
      },
      forbidden: scope === 'configuration' ? sentGeneration => {
        if (generation === sentGeneration) { dropConfiguration(); }
      } : undefined,
    }, () => {});
  }

  return {
    signal: lifecycle.signal,
    accessTransport: transport('access'),
    configurationTransport: transport('configuration'),
    dropConfiguration,
    authorize(value: unknown) {
      if (!lifecycle.signal.aborted) { update(parseSession(value, daemon), 'login'); }
    },
    async restore() {
      // Do not consume a rotating token in an effect that React has already cleaned up.
      await Promise.resolve();
      if (lifecycle.signal.aborted) { return; }
      if (stored() !== null) { await renew(); }
    },
    async logout() {
      if (!current || signingOut) { return; }
      if (current.refresh.kind === 'signed') {
        // Stateless logout is local. Discard any late renewal result as well as the current credentials.
        flight = undefined;
        update();
        return;
      }
      signingOut = true;
      clearTimeout(timer);
      try {
        // Revoke with the latest refresh token, never race a rotation.
        await flight;
        await exclusive(async () => {
          if (lifecycle.signal.aborted || !current) { return; }
          const token = stored();
          if (!token) { update(undefined, 'memory'); return; }
          const response = await sessionFetch(refreshPath, 'DELETE', 'Bearer ' + token, lifecycle.signal);
          if (!response.ok && response.status !== 401) { throw new Error('Revocation rejected'); }
          if (!lifecycle.signal.aborted) { update(undefined, stored() === token ? 'store' : 'memory'); }
        });
      } finally {
        signingOut = false;
        schedule();
      }
    },
    dispose() {
      lifecycle.abort();
      clearTimeout(timer);
      current = undefined;
    },
  };
}
