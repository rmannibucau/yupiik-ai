export type ConfigurationDocument = Record<string, unknown>;
export type ConfigurationLayer = 'base' | 'overlay';
export type GuidedLiteral = boolean | string | number;
export type GuidedValue = { state: 'unset' | 'opaque' } | { state: 'value'; value: GuidedLiteral };
export type GuidedEdit = { layer: ConfigurationLayer; path: string[] } &
  ({ op: 'unset' } | { op: 'set'; value: GuidedLiteral } | { op: 'create' | 'configure'; value: Record<string, string> });
export type GuidedField = {
  path: string[]; label: string; description: string;
  choices: { value: GuidedLiteral; label: string }[];
  base: GuidedValue; overlay: GuidedValue; effective: GuidedValue;
  kind?: 'choice' | 'integer' | 'string' | 'decimal';
  min?: string; max?: string;
  baseEditable?: boolean; overlayEditable?: boolean;
};
export type GuidedConfigurationDraft = { fields: GuidedField[]; learning: { eligible: boolean; reason: string };
  creation?: { apiFlavors: string[]; dataPolicies: string[] } };
export type ConfigurationChange = { revision: string; edits?: GuidedEdit[] } & (
  { base: ConfigurationDocument; overlay: ConfigurationDocument } | { base?: never; overlay?: never });
export type ConfigurationDraft = {
  revision: string; base: ConfigurationDocument; overlay: ConfigurationDocument;
  baseWritable: boolean;
  basePath: string;
  overlayPath: string;
  restartNotice?: string;
  effective?: ConfigurationDocument;
  guided?: GuidedConfigurationDraft;
};

export const isConfigurationDocument = (value: unknown): value is ConfigurationDocument =>
  !!value && typeof value === 'object' && !Array.isArray(value);

export class ConfigurationError extends Error {
  constructor(readonly status: number) { super('Configuration request rejected'); }
}

/** Fixed same-origin endpoints, isolated from the shared management/RPC transport. */
export async function configurationRequest(access: string | typeof fetch, operation: 'read' | 'preview' | 'save',
    signal: AbortSignal, change?: ConfigurationChange): Promise<ConfigurationDraft> {
  const url = new URL(`/api/bestie/configuration${operation === 'read' ? '' : `/${operation}`}`, window.location.origin);
  const headers = new Headers();
  if (typeof access === 'string') { headers.set('authorization', `Bearer ${access}`); }
  if (change) { headers.set('content-type', 'application/json'); }
  const transport = typeof access === 'string' ? fetch : access;
  const response = await transport(url, {
    method: operation === 'read' ? 'GET' : 'POST', headers, signal,
    credentials: 'omit', cache: 'no-store', redirect: 'error',
    body: change && JSON.stringify(operation === 'save' ? { ...change, confirm: true } : change),
  });
  if (!response.ok) { throw new ConfigurationError(response.status); }
  const draft: unknown = await response.json();
  if (!isConfigurationDocument(draft) || typeof draft.revision !== 'string' || !draft.revision
      || !isConfigurationDocument(draft.base) || !isConfigurationDocument(draft.overlay)
      || typeof draft.baseWritable !== 'boolean' || typeof draft.basePath !== 'string' || typeof draft.overlayPath !== 'string') {
    throw new Error('Invalid configuration response');
  }
  return {
    revision: draft.revision, base: draft.base, overlay: draft.overlay, baseWritable: draft.baseWritable,
    basePath: draft.basePath, overlayPath: draft.overlayPath,
    effective: isConfigurationDocument(draft.effective) ? draft.effective : undefined,
    guided: isConfigurationDocument(draft.guided) && Array.isArray(draft.guided.fields)
      && isConfigurationDocument(draft.guided.learning) ? draft.guided as GuidedConfigurationDraft : undefined,
    restartNotice: typeof draft.restartNotice === 'string' ? draft.restartNotice : undefined,
  };
}
