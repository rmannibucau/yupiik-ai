// Only Boolean results; no logging, DOM writes, string replacement, or error reflection.
// Serialized into the page; binding comes only from independently pinned offline artifact metadata.
export async function pageClean(secrets, previews, binding, bodyOnly = false, pairedManagement = false) {
  try {
    if (!binding || !Array.isArray(binding.scripts) || !binding.scripts.length) { return false; }
    const root = document.documentElement.cloneNode(true);
    const body = root.querySelector('body');
    const scripts = Array.from(root.querySelectorAll('script'));
    if (!body || scripts.length !== binding.scripts.length) { return false; }
    const extras = [location.href, document.cookie,
      ...Array.from(document.querySelectorAll('*')).flatMap(e => Array.from(e.attributes).map(a => a.value)),
      ...Array.from(document.querySelectorAll('input,textarea')).map(e => e.value),
      ...Object.entries(sessionStorage).flat()];
    const session = Object.entries(localStorage);
    const contains = (surfaces, forbidden) => surfaces.some(s => forbidden.some(v => String(s).includes(v)));
    // SECRET uses untouched HTML, text and EVERY script, including authenticated static members.
    const surfaces = [root.outerHTML, body.innerText, ...scripts.map(s => s.textContent), ...extras];
    if (contains([...surfaces, ...session.flat()], secrets)) { return false; }
    // The paired Secrets journey permits only the refresh slot, never access or configuration credentials.
    // The Firefox session journey separately verifies the value against the real HTTP response.
    if (pairedManagement) {
      const [[key, value] = []] = session;
      if (session.length !== 1 || key !== 'bestie.refresh' || contains(surfaces, [value])) { return false; }
      if (!/^[A-Za-z0-9_-]{43}$/.test(value)) {
        const payload = /^[\w-]+\.([\w-]+)\.[\w-]+$/.exec(value)?.[1];
        if (!payload) { return false; }
        const { purpose, jti } = JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/')));
        if (purpose !== 'refresh' || typeof jti !== 'string' || !jti.trim()) { return false; }
      }
    }
    if (!globalThis.crypto?.subtle || typeof TextEncoder !== 'function') { return false; }
    for (let i = 0; i < scripts.length; i++) {
      const expected = binding.scripts[i]?.sha256;
      // These slots authenticate inline HTML code only, never SVG or an external resource.
      if (scripts[i].namespaceURI !== 'http://www.w3.org/1999/xhtml' || scripts[i].hasAttribute('src')) { return false; }
      // Parser-produced inline SCRIPT content is text only. Never erase nested elements/attributes.
      if (!Array.from(scripts[i].childNodes).every(node => node.nodeType === 3)) { return false; }
      if (typeof expected !== 'string' || !/^[0-9a-f]{64}$/.test(expected)) { return false; }
      const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(scripts[i].textContent));
      if (!(digest instanceof ArrayBuffer) || digest.byteLength !== 32) { return false; }
      const hex = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
      if (hex !== expected) { return false; }
    }
    // Only text children of verified SCRIPTs in a detached snapshot are removed. Attributes remain.
    for (const script of scripts) {
      for (const text of Array.from(script.childNodes)) { text.remove(); }
    }
    const previewSurfaces = bodyOnly ? [body.innerText, body.textContent] : [root.outerHTML, body.innerText, body.textContent, ...extras, ...session.flat()];
    if (contains(previewSurfaces, previews)) { return false; }
    if (bodyOnly) { return true; }
    return sessionStorage.length === 0 && localStorage.length === (pairedManagement ? 1 : 0) && document.cookie === '' &&
      (await indexedDB.databases()).length === 0 && (await caches.keys()).length === 0 &&
      (await navigator.serviceWorker.getRegistrations()).length === 0;
  } catch { return false; }
}
