import { useState } from 'react';
import type { ConfigurationField } from '../configuration-fields';

declare const BESTIE_CONFIGURATION_FIELDS: Record<string, ConfigurationField>;
const fields = new Map(Object.entries(BESTIE_CONFIGURATION_FIELDS));
export const configurationField = (path: string) => fields.get(path);

export function ConfigurationFieldReference() {
  const [query, setQuery] = useState('');
  const search = query.trim().toLowerCase();
  const matches = search ? [...fields].filter(([path, field]) =>
    path.toLowerCase().includes(search) || field.description?.toLowerCase().includes(search)) : [];
  return <details>
    <summary>Configuration field reference</summary>
    <p>Search schema field names and descriptions. Defaults describe the schema, not the current effective settings.</p>
    <label>Search configuration fields<input type="search" value={query} onChange={event => setQuery(event.target.value)} /></label>
    {search && <p role="status">{matches.length ? `Showing ${Math.min(matches.length, 20)} of ${matches.length} matches.` : 'No matching fields.'}</p>}
    <dl>{matches.slice(0, 20).map(([path, field]) => <div key={path}>
      <dt><code>{path}</code></dt>
      <dd>{field.description ?? 'No description in the schema.'}
        {field.default !== undefined && <> Default: <code>{JSON.stringify(field.default)}</code>.</>}
      </dd>
    </div>)}</dl>
  </details>;
}
