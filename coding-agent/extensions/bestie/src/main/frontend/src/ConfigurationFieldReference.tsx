import { useState } from 'react';
import definitions from '../../../../../../../documentation/src/main/minisite/assets/jsonschema/bestie-configuration.jsonschema.json';

type Schema = {
  type?: string | string[];
  $ref?: string;
  description?: string;
  default?: unknown;
  properties?: Record<string, Schema>;
  items?: Schema;
  additionalProperties?: boolean | Schema;
};

const schema: Schema & { $defs: Record<string, Schema> } = definitions;
const fields = new Map<string, { description?: string; default?: unknown }>();

function index(node: Schema, path: string, ancestors: ReadonlySet<string>) {
  const ref = node.$ref?.startsWith('#/$defs/') ? node.$ref.slice('#/$defs/'.length) : undefined;
  const target = ref && Object.hasOwn(schema.$defs, ref) ? schema.$defs[ref] : undefined;
  if (path) {
    fields.set(path, { description: node.description ?? target?.description, default: node.default ?? target?.default });
  }
  if (ref && ancestors.has(ref)) { return; }
  const seen = ref ? new Set([...ancestors, ref]) : ancestors;
  const shape = { ...target, ...node };
  for (const [name, child] of Object.entries(shape.properties ?? {})) {
    index(child, path ? `${path}.${name}` : name, seen);
  }
  if (shape.items) { index(shape.items, `${path}[]`, seen); }
  if (typeof shape.additionalProperties === 'object') { index(shape.additionalProperties, `${path}.*`, seen); }
}

index(schema, '', new Set());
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
