// Serialized as a BiDi preload on the two session-enabled fixture origins only.
// Fetch responses reach the app unchanged; refresh credentials stay in this document's closure.
export function observeSession(origins) {
  const bootstrap = origins[location.origin];
  if (!bootstrap || window !== window.top) { return; }
  const refreshPath = '/api/bestie-session/refresh';
  const original = window.fetch.bind(window);
  let credentials;
  let bootstrapStatus;
  let refresh;
  let previousRefresh;
  let logoutRequested = false;
  let activityAuthorization;
  const jwt = /^[\w-]+\.([\w-]+)\.[\w-]+$/;
  const refreshId = token => {
    const payload = jwt.exec(token)?.[1];
    if (!payload) { return undefined; }
    try {
      const { purpose, jti } = JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/')));
      if (purpose === 'refresh' && typeof jti === 'string' && jti.trim()) { return jti; }
    } catch { /* Invalid JWT payload. */ }
  };
  window.fetch = (input, init) => {
    const url = new URL(input instanceof Request ? input.url : input, location.href);
    const response = original(input, init);
    if (url.origin !== location.origin) { return response; }
    const method = (init?.method ?? (input instanceof Request ? input.method : 'GET')).toUpperCase();
    const authorization = new Headers(init?.headers ?? (input instanceof Request ? input.headers : undefined)).get('authorization');
    if (url.pathname === '/api/bestie/activity') { activityAuthorization = authorization; }
    if (method === 'DELETE' && url.pathname === refreshPath) { logoutRequested = true; }
    if (method !== 'POST' || (url.pathname !== bootstrap && url.pathname !== refreshPath)) { return response; }
    const isRefresh = url.pathname === refreshPath;
    let observed;
    if (isRefresh) {
      const entries = Object.values(localStorage);
      observed = { fromStorage: entries.length === 1 && authorization === 'Bearer ' + entries[0] };
      previousRefresh = authorization?.startsWith('Bearer ') ? authorization.slice(7) : undefined;
      refresh = observed;
    } else {
      bootstrapStatus = undefined;
    }
    void response.then(async result => {
      if (isRefresh) { observed.status = result.status; } else { bootstrapStatus = result.status; }
      if (result.ok) {
        const reply = await result.clone().json();
        if (isRefresh) {
          const previousId = refreshId(authorization?.slice(7));
          const nextId = refreshId(reply.refreshToken);
          observed.rotated = authorization !== 'Bearer ' + reply.refreshToken;
          observed.changedJti = !!previousId && !!nextId && previousId !== nextId;
        }
        credentials = { access: reply.accessCapability ?? reply.token, refresh: reply.refreshToken,
          configuration: reply.configurationCapability };
      }
    }).catch(() => {});
    return response;
  };
  window.__bestieSession = {
    bootstrapStatus: () => bootstrapStatus,
    refresh: () => refresh,
    logoutRequested: () => logoutRequested,
    accessAuthorization: () => credentials?.access && 'Bearer ' + credentials.access,
    activityUsesAccess: () => !!credentials?.access && activityAuthorization === 'Bearer ' + credentials.access,
    refreshOnly: () => {
      const entries = Object.entries(localStorage);
      const { access, refresh: token, configuration } = credentials ?? {};
      if (typeof access !== 'string' || !jwt.test(access) || !refreshId(token) ||
          token === access || token === configuration || entries.length !== 1 ||
          entries[0][0] !== 'bestie.refresh' || entries[0][1] !== token) { return false; }
      const surfaces = [location.href, document.referrer, document.documentElement.outerHTML, document.cookie,
        JSON.stringify(history.state), ...Array.from(document.querySelectorAll('input,textarea'), field => field.value),
        ...Object.entries(sessionStorage).flat(), entries[0][0]];
      return !surfaces.some(surface => [access, token, configuration].some(value => value && String(surface).includes(value)));
    },
    probe: async (path, authority, init = {}, contentType = false) => {
      const credential = authority === 'previousRefresh' ? previousRefresh : credentials?.[authority];
      if (authority && !credential) { return null; }
      const headers = new Headers(init.headers);
      if (credential) { headers.set('authorization', 'Bearer ' + credential); }
      const response = await original(path, { ...init, headers, credentials: 'omit', cache: 'no-store', redirect: 'error' });
      return contentType ? response.headers.get('content-type')?.split(';')[0] : response.status;
    },
  };
}
