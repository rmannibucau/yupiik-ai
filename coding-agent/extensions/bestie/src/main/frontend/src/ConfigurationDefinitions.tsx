import { useEffect, useRef, useState, type FormEvent } from 'react';
import { isConfigurationDocument as isObject, type ConfigurationChange, type ConfigurationDocument, type ConfigurationDraft,
  type ConfigurationLayer } from './configuration';
import { ReferenceMultiPicker } from './ReferencePicker';
import { SkillJarConfiguration } from './SkillJarConfiguration';

const hidden = '<redacted>';
const artifactOutput = 'artifact_output';
const suggestedTools = ['apply_patch', artifactOutput, 'bash', 'edit_file', 'glob', 'grep', 'read', 'webfetch', 'write_file'];
const validId = '[A-Za-z0-9][A-Za-z0-9_\\-]{0,63}';
const definitions = [
  { key: 'projects', title: 'Projects', item: 'project', legend: 'Configure a project',
    help: 'Register a local directory. Projects are not selectable in chat unless you allow interactive use.' },
  { key: 'executionPolicies', title: 'Execution policies', item: 'execution policy', legend: 'Configure an execution policy',
    help: 'Limit task tools. The installation sandbox still applies. An empty tool list allows no tools.' },
  { key: 'dataPolicies', title: 'Data policies', item: 'data policy', legend: 'Configure a data policy',
    help: 'List eligible model destinations. An empty list allows no destinations. This does not grant consent to share data.' },
] as const;
type Definition = typeof definitions[number];
export const definitionLabels = { agent: 'agent', project: 'project', executionPolicy: 'execution policy', dataPolicy: 'data policy' } as const;
export type DefinitionKind = keyof typeof definitionLabels;
export const inheritsAgentList = (overlay: ConfigurationDocument, base?: ConfigurationDocument) =>
  overlay.agents === undefined && (!base || (base.agents !== undefined && (!Array.isArray(base.agents) || base.agents.length > 0)));
const collectionByKind = { project: 'projects', executionPolicy: 'executionPolicies', dataPolicy: 'dataPolicies' } as const;
type Change = (value: ConfigurationDocument, id: string) => void;

export const definitionCatalogs = [
  { path: 'agents', kind: 'agent', title: 'Agents', help: 'Manage reusable agent instructions and descriptions.' },
  { path: 'projects', kind: 'project', title: definitions[0].title, help: definitions[0].help },
  { path: 'execution-policies', kind: 'executionPolicy', title: definitions[1].title, help: definitions[1].help },
] as const;
export type DefinitionCatalog = typeof definitionCatalogs[number];

const object = (value: unknown) => isObject(value) ? value : {};
const array = (value: unknown): unknown[] => Array.isArray(value) ? value : [];
const visible = (value: unknown) => typeof value === 'string' && value !== hidden ? value : '';
const text = (form: FormData, key: string) => String(form.get(key) ?? '').trim();
const equivalent = (left: unknown, right: unknown) => JSON.stringify(left) === JSON.stringify(right);
type ListEdit = { value: string[] | undefined };

function agentListAvailable(agents: unknown, list: ConfigurationDocument[]) {
  return agents === undefined || (Array.isArray(agents) && agents.length === list.length &&
    list.every(agent => visible(agent.name) && !JSON.stringify(agent).includes(JSON.stringify(hidden))));
}

function collectionAvailable(document: ConfigurationDocument, collection: unknown) {
  return (document.bestie === undefined || isObject(document.bestie)) && (collection === undefined || isObject(collection));
}

function referenceSuggestions(document: ConfigurationDocument, other?: ConfigurationDocument) {
  const tools = new Set(suggestedTools);
  const models = new Set<string>();
  // These are hints from the visible drafts, not an effective runtime catalog.
  for (const draft of [document, other]) {
    const policies = Object.values(object(object(draft?.bestie).executionPolicies));
    for (const record of [...array(draft?.agents), ...policies]) {
      for (const id of array(object(record).tools)) {
        if (typeof id === 'string' && /^[A-Za-z0-9_][A-Za-z0-9_.-]*$/.test(id)) { tools.add(id); }
      }
    }
    const provider = object(draft?.provider);
    const providers = array(provider.providers).map(object);
    for (const entry of providers.length ? providers : [{ ...provider, id: 'default' }]) {
      const id = visible(entry.id);
      if (!/^[A-Za-z0-9][A-Za-z0-9_.-]*$/.test(id)) { continue; }
      for (const model of [entry.model, ...array(entry.models).map(item => object(item).model)]) {
        const name = visible(model);
        if (/^[A-Za-z0-9][A-Za-z0-9_.:/@+~-]*$/.test(name)) { models.add(`$${id}/${name}`); }
      }
    }
  }
  return { tools: [...tools].sort(), models: [...models].sort() };
}

function ToolListHelp() {
  return <p>Tool choices are suggestions, not grants. <code>{artifactOutput}</code> is for worker reports only:
    explicitly include it in the agent, execution policy, and task tool lists. Enable report generation in Bestie and on the task.
    Normal tool permissions still apply.</p>;
}

function listError(value: string[] | undefined, models = false) {
  if (value?.some(item => !item.trim() || item.trim() === hidden)) { return 'Enter nonblank values. Do not enter the reserved redaction marker.'; }
  if (models && value?.some(ref => !/^\$[^/\s]+\/\S+$/.test(ref))) { return 'Enter an exact $provider/model destination.'; }
  return '';
}

export function ConfigurationDefinitions({ document, other, layer, readOnly, onChange }: {
  document: ConfigurationDocument; other?: ConfigurationDocument; layer: ConfigurationLayer; readOnly: boolean;
  onChange: (value: ConfigurationDocument) => void;
}) {
  const suggestions = referenceSuggestions(document, other);
  return <section aria-label="Agents, projects, and policies">
    <h2>Agents, projects, and policies</h2>
    <SkillJarConfiguration document={document} readOnly={readOnly} onChange={onChange} />
    <p>Apply each form to the selected draft, then preview and confirm to save. Forms do not start a chat or task.</p>
    <AgentForm document={document} other={other} layer={layer} readOnly={readOnly} onChange={onChange} suggestions={suggestions.tools} />
    {definitions.map(definition => <DefinitionForm key={definition.key} definition={definition} document={document}
      readOnly={readOnly} onChange={onChange} suggestions={definition.key === 'executionPolicies' ? suggestions.tools : suggestions.models} />)}
  </section>;
}

export function CreateConfigurationDefinition({ kind, document, other, layer, onChange }: {
  kind: DefinitionKind; document: ConfigurationDocument; other: ConfigurationDocument; layer: ConfigurationLayer; onChange: Change;
}) {
  return <FocusedDefinition kind={kind} document={document} other={other} layer={layer} onChange={onChange} />;
}

function FocusedDefinition({ kind, document, other, layer, onChange, inlineId, readOnly = false }: {
  kind: DefinitionKind; document: ConfigurationDocument; other: ConfigurationDocument; layer: ConfigurationLayer; onChange: Change;
  inlineId?: string; readOnly?: boolean;
}) {
  const suggestions = referenceSuggestions(document, other);
  return kind === 'agent'
    ? <AgentForm document={document} other={other} layer={layer} readOnly={readOnly} onChange={onChange}
      suggestions={suggestions.tools} focused inlineId={inlineId} />
    : <DefinitionForm definition={definitions.find(item => item.key === collectionByKind[kind])!}
      document={document} other={other} readOnly={readOnly} onChange={onChange}
      suggestions={kind === 'executionPolicy' ? suggestions.tools : suggestions.models} focused inlineId={inlineId} />;
}

export type CatalogRouting = { id: string; layer: ConfigurationLayer; query: string; onQuery: (query: string) => void;
  onLayer: (layer: ConfigurationLayer) => void; onDefinition: (id: string) => void };

export function ConfigurationDefinitionCatalog({ catalog, document, other, layer, baseWritable, locked, onLayer, onPreview, routing }: {
  catalog: DefinitionCatalog; document: ConfigurationDocument; other: ConfigurationDocument; layer: ConfigurationLayer;
  baseWritable: boolean; locked: boolean; onLayer: (layer: ConfigurationLayer) => void; onPreview: Change; routing?: CatalogRouting;
}) {
  const [localQuery, setLocalQuery] = useState('');
  const [localEditor, setLocalEditor] = useState<string>();
  const query = routing?.query ?? localQuery;
  const editorId = routing?.id || localEditor;
  const heading = useRef<HTMLHeadingElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (editorId !== undefined) { if (!locked) { heading.current?.focus(); } }
    else { trigger.current?.focus(); trigger.current = null; }
  }, [editorId, locked]);

  const { kind, title } = catalog;
  const item = definitionLabels[kind];
  const agents = array(document.agents).filter(isObject);
  const collection = kind === 'agent' ? undefined : object(document.bestie)[collectionByKind[kind]];
  const inherited = kind === 'agent' && layer === 'overlay' && inheritsAgentList(document, other);
  const available = kind === 'agent' ? agentListAvailable(document.agents, agents) : collectionAvailable(document, collection);
  const readOnly = layer === 'base' && !baseWritable;
  const records = object(collection);
  const ids = kind === 'agent' ? agents.map(agent => visible(agent.name)) : Object.keys(records);
  const needle = query.trim().toLowerCase();
  const visibleIds = [...new Set(ids)].filter(id => id && id !== hidden);
  const matches = visibleIds.filter(id => id.toLowerCase().includes(needle)).sort();
  const canEdit = (id: string) => !readOnly && available && (kind === 'agent' || isObject(records[id]));
  const missing = !!editorId && (inherited || !visibleIds.includes(editorId));
  const editorTitle = editorId ? `${!missing && canEdit(editorId) ? 'Edit' : 'View'} ${item}` : `Create ${item}`;
  const open = (id: string, button: HTMLButtonElement) => {
    if (routing && id) { routing.onDefinition(id); }
    else { trigger.current = button; setLocalEditor(id); }
  };

  return <>
    <fieldset disabled={locked || editorId !== undefined}>
      <legend>{title} in the selected file</legend>
      <div className="bestie-management-filters">
        <label>Configuration layer<select value={layer} onChange={event => onLayer(event.target.value === 'base' ? 'base' : 'overlay')}>
          <option value="overlay">Bestie settings</option><option value="base">Shared defaults{baseWritable ? '' : ' (view only)'}</option>
        </select></label>
        <label>Filter by ID<input type="search" value={query} onChange={event => (routing?.onQuery ?? setLocalQuery)(event.target.value)} /></label>
      </div>
      <p className="bestie-muted">{layer === 'base' ? (readOnly ? 'Shared defaults cannot be changed here.' : 'Changes to shared defaults may also affect other tools.')
        : kind === 'agent' ? 'Bestie settings take precedence when they define their own agent list.' : 'A matching ID in Bestie settings replaces the shared definition.'}</p>
      {inherited ? <p>This file inherits its agent list.{' '}
        <button type="button" onClick={event => {
          onLayer('base'); event.currentTarget.closest('fieldset')?.querySelector('select')?.focus();
        }}>View shared defaults</button></p>
        : <>
          {!available && <p>This collection contains hidden or unavailable definitions and cannot be edited here.</p>}
          <div className="bestie-actions"><button className="bestie-primary" type="button" disabled={readOnly || !available}
            onClick={event => open('', event.currentTarget)}>New {item}</button></div>
          {matches.length ? <ul aria-label={`${title} entries`}>
            {matches.map(id => <li key={id}><code>{id}</code>{' '}
              <button type="button" aria-label={`${canEdit(id) ? 'Edit' : 'View'} ${id}`}
                onClick={event => open(id, event.currentTarget)}>{canEdit(id) ? 'Edit' : 'View'}</button>
            </li>)}
          </ul> : <p>{needle ? 'No matching definitions in this file.' : 'No visible definitions in this file.'}</p>}
        </>}
    </fieldset>
    {editorId !== undefined && <section className="bestie-management-editor" aria-label={editorTitle}>
      <h2 tabIndex={-1} ref={heading}>{editorTitle}</h2>
      <p className="bestie-muted">{layer === 'base' ? 'Shared defaults' : 'Bestie settings'}{editorId && <> · <code>{editorId}</code></>}</p>
      {missing ? <p role="status">No matching definition in this file.</p>
        : <FocusedDefinition kind={kind} document={document} other={other} layer={layer} onChange={onPreview} inlineId={editorId}
          readOnly={locked || readOnly} />}
      <button type="button" disabled={locked} onClick={() => {
        if (routing?.id) { routing.onDefinition(''); }
        else { setLocalEditor(undefined); }
      }}>
        {missing || (editorId && !canEdit(editorId)) ? 'Close definition' : 'Cancel edit'}
      </button>
    </section>}
  </>;
}

function AgentForm({ document, other, layer, readOnly, onChange, suggestions, focused, inlineId }: {
  document: ConfigurationDocument; other?: ConfigurationDocument; layer: ConfigurationLayer; readOnly: boolean;
  onChange: Change; suggestions: string[]; focused?: boolean; inlineId?: string;
}) {
  const [selected, setSelected] = useState(inlineId ?? '');
  const inline = inlineId !== undefined;
  const [error, setError] = useState('');
  const [toolEdit, setToolEdit] = useState<ListEdit>();
  const agents = document.agents;
  const inherited = other?.agents;
  const inheritedList = layer === 'overlay' && inheritsAgentList(document, other);
  const list = Array.isArray(agents) ? agents.filter(isObject) : [];
  const available = !inheritedList && agentListAvailable(agents, list);
  const current = list.find(agent => agent.name === selected);

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (readOnly || !available) { return; }
    const form = new FormData(event.currentTarget);
    const name = visible(current?.name) || text(form, 'id');
    const prompt = String(form.get('prompt') ?? '');
    const description = text(form, 'description');
    if (!name || name === hidden || !prompt.trim() || prompt === hidden || description === hidden) {
      setError('Enter an agent name and instructions. Do not enter the reserved redaction marker.');
      return;
    }
    if (!current && list.some(agent => agent.name === name)) { setError('That agent name already exists in this file.'); return; }
    if (focused && !current && (!new RegExp(`^${validId}$`).test(name) ||
      (Array.isArray(inherited) && inherited.some(agent => object(agent).name === name)))) {
      setError('Choose an unused agent ID of up to 64 letters, digits, underscores, or hyphens, starting with a letter or digit.');
      return;
    }
    const updated: ConfigurationDocument = { ...current, name, prompt };
    if (description) { updated.description = description; } else { delete updated.description; }
    if (toolEdit) {
      const invalid = listError(toolEdit.value);
      if (invalid) { setError(invalid); return; }
      if (toolEdit.value === undefined) { delete updated.tools; } else { updated.tools = toolEdit.value; }
    }
    setError('');
    if (!equivalent(current, updated)) {
      onChange({ ...document, agents: current ? list.map(agent => agent === current ? updated : agent) : [...list, updated] }, name);
    } else if (inline) { setError('No changes to preview.'); }
    if (focused) { return; }
    setSelected(name);
    setToolEdit(undefined);
  }

  const content = <>
    <p>Define reusable instructions for an agent. If the instructions point to an existing file, Bestie reads that file at runtime.</p>
    {!available ? <p>{inheritedList
      ? 'This file inherits an agent list. Edit the defining file rather than replacing that list here.'
      : 'The stored agent list is hidden or unavailable. Use a local configuration editor to change it without replacing it.'}</p>
      : <fieldset disabled={readOnly}>
        <legend>Configure an agent</legend>
        {layer === 'base' && inherited !== undefined && <p>Bestie settings define their own agent list and take precedence over shared defaults.</p>}
        {!focused && <label>Agent to configure<select value={selected} onChange={event => {
          setSelected(event.target.value); setError(''); setToolEdit(undefined);
        }}>
          <option value="">Add an agent</option>{list.map(agent => {
            const name = visible(agent.name);
            return <option key={name} value={name}>{name}</option>;
          })}
        </select></label>}
        <form key={selected} className={inline ? 'bestie-form-fields' : undefined} onSubmit={apply}>
          {!current && <label>Agent name<input name="id" required autoComplete="off" /></label>}
          <label>Agent instructions<textarea name="prompt" defaultValue={visible(current?.prompt)} required /></label>
          <label>Agent description<input name="description" defaultValue={visible(current?.description)} /></label>
          <ToolListHelp />
          <ReferenceMultiPicker label="Configured tools" value={toolEdit ? toolEdit.value : current?.tools}
            suggestions={suggestions} change={value => setToolEdit({ value })} />
          {error && <p role="alert">{error}</p>}
          {inline ? <div className="bestie-actions"><button type="submit" className="bestie-primary">Preview changes</button></div>
            : <button type="submit">Apply agent to draft</button>}
        </form>
      </fieldset>}
  </>;
  return focused ? content : <details><summary>Agents</summary>{content}</details>;
}

function DefinitionForm({ definition, document, readOnly, onChange, other, suggestions, focused, inlineId }: {
  definition: Definition; document: ConfigurationDocument; readOnly: boolean; onChange: Change;
  other?: ConfigurationDocument; suggestions: string[]; focused?: boolean; inlineId?: string;
}) {
  const [selected, setSelected] = useState(inlineId ?? '');
  const inline = inlineId !== undefined;
  const [error, setError] = useState('');
  const bestie = object(document.bestie);
  const collection = bestie[definition.key];
  const records = object(collection);
  const current = Object.hasOwn(records, selected) ? records[selected] : undefined;
  const record = object(current);
  const available = collectionAvailable(document, collection);
  const project = definition.key === 'projects';
  const tools = definition.key === 'executionPolicies';
  const listKey = tools ? 'tools' : 'allowedModelRefs';
  const list = record[listKey];
  const [listEdit, setListEdit] = useState<ListEdit>();
  const [reset, setReset] = useState(0);

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (readOnly || !available || (selected && !isObject(current))) { return; }
    const form = new FormData(event.currentTarget);
    const id = selected || text(form, 'id');
    if (!selected && (!new RegExp(`^${validId}$`).test(id) || Object.hasOwn(records, id)
      || (focused && Object.hasOwn(object(object(other?.bestie)[definition.key]), id)))) {
      setError('Choose an unused ID of up to 64 letters, digits, underscores, or hyphens, starting with a letter or digit.');
      return;
    }
    const next = { ...record };
    if (project) {
      const path = text(form, 'path');
      if ((!path && record.path !== hidden) || path === hidden) { setError('Enter a local directory path.'); return; }
      if (path) { next.path = path; }
      const foreground = form.has('foreground');
      if (foreground || Object.hasOwn(record, 'foreground')) { next.foreground = foreground; }
    } else if (listEdit) {
      const invalid = listError(listEdit.value, !tools);
      if (invalid) { setError(invalid); return; }
      if (listEdit.value === undefined) {
        if (list !== hidden) { delete next[listKey]; }
      } else { next[listKey] = listEdit.value; }
    } else if (!selected && tools) { next[listKey] = []; }
    setError('');
    if (!equivalent(current, next)) {
      onChange({ ...document, bestie: { ...bestie, [definition.key]: { ...records, [id]: next } } }, id);
    } else if (inline) { setError('No changes to preview.'); }
    if (focused) { return; }
    setSelected(id);
    setListEdit(undefined);
    setReset(count => count + 1);
  }

  const content = <>
    <p>{definition.help}{!focused && ' Forms edit definitions in the selected file. A matching ID in Bestie settings replaces the shared definition.'}</p>
    {!available ? <p>This section cannot be edited in guided mode.</p> : <fieldset disabled={readOnly}>
      <legend>{definition.legend}</legend>
      {!focused && <label>{`${definition.title} in this file`}<select value={selected} onChange={event => {
        setSelected(event.target.value); setError(''); setListEdit(undefined);
      }}>
        <option value="">Add {definition.item}</option>
        {Object.keys(records).sort().map(id => <option key={id} value={id}>{id}</option>)}
      </select></label>}
      {selected && !isObject(current) ? <p>This stored definition is hidden and cannot be changed here.</p>
        : <form key={`${selected}:${reset}`} className={inline ? 'bestie-form-fields' : undefined} onSubmit={apply}>
          {!selected && <label>Definition ID<input name="id" required pattern={validId} autoComplete="off" /></label>}
          {project ? <>
            <label>Local directory<input name="path" required={record.path !== hidden} defaultValue={visible(record.path)}
              placeholder={record.path === hidden ? 'Leave blank to keep stored path' : undefined} /></label>
            <label><input name="foreground" type="checkbox" defaultChecked={record.foreground === true} /> Allow in interactive chats</label>
          </> : <>
            {tools ? <ToolListHelp /> : <p>Search model suggestions from the configuration files or add an exact <code>$provider/model</code> destination.</p>}
            {array(list).includes(hidden) ? <p>This stored list contains hidden values. Use a local editor to change it.</p>
              : <ReferenceMultiPicker label={tools ? 'Allowed tool IDs' : 'Allowed model destinations'}
                value={listEdit ? listEdit.value : list === hidden ? undefined : list} suggestions={suggestions}
                change={value => setListEdit({ value })} />}
            {list === hidden && <p>The existing list is hidden. Applying a list replaces it; leaving it unset keeps the stored list.</p>}
          </>}
          {error && <p role="alert">{error}</p>}
          {inline ? <div className="bestie-actions"><button type="submit" className="bestie-primary">Preview changes</button></div>
            : <button type="submit">Apply {definition.item} to draft</button>}
        </form>}
    </fieldset>}
  </>;
  return focused ? content : <details><summary>{definition.title}</summary>{content}</details>;
}

export function DefinitionReview({ initial, change }: { initial: ConfigurationDraft; change: ConfigurationChange }) {
  const changes = (['base', 'overlay'] as const).flatMap(layer => {
    const next = change[layer];
    if (!next) { return []; }
    const previous = initial[layer];
    const groups = [
      ...(!equivalent(previous.agents, next.agents) ? ['Agents'] : []),
      ...(!equivalent(object(object(previous.bestie).knowledge).skillJars, object(object(next.bestie).knowledge).skillJars) ? ['SkillsJars'] : []),
      ...definitions.filter(({ key }) => !equivalent(object(previous.bestie)[key], object(next.bestie)[key])).map(({ title }) => title),
    ];
    return groups.map(group => <li key={`${layer}:${group}`}>{layer === 'base' ? 'Shared defaults' : 'Bestie settings'}: {group}</li>);
  });
  return changes.length > 0 && <><h3>Definition changes</h3><ul>{changes}</ul>
    <p>Open the redacted JSON previews to check the proposed documents. Stored private values are not shown.</p></>;
}
