export const managementIdentity = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/;

export function detailLocation(base: string, id: string) {
  return id ? `${base}/${encodeURIComponent(id)}` : base;
}

// Read the raw pathname so percent escapes are decoded exactly once, including catalog names.
export function detailIdentity(base: string, pathname: string): string | undefined {
  if (pathname === base || pathname === `${base}/`) { return ''; }
  if (!pathname.startsWith(`${base}/`)) { return undefined; }
  const segment = pathname.slice(base.length + 1).replace(/\/$/, '');
  if (!segment || segment.includes('/')) { return undefined; }
  try {
    const id = decodeURIComponent(segment);
    return id !== '.' && id !== '..' && id !== '<redacted>' && !/[\x00-\x1f\x7f]/.test(id) ? id : undefined;
  } catch { return undefined; }
}

// The Java host rejects query strings on app routes. Fragments are browser-only.
export function filterHash(values: Record<string, string | boolean>) {
  const params = new URLSearchParams();
  for (const [key, value] of Object.entries(values)) {
    if (value) { params.set(key, value === true ? '1' : value); }
  }
  return params.size ? `#${params}` : '';
}
