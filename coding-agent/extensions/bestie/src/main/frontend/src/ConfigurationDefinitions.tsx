import { useState, type FormEvent } from 'react';
import { isConfigurationDocument as isObject, type ConfigurationChange, type ConfigurationDocument, type ConfigurationDraft,
  type ConfigurationLayer } from './configuration';

const hidden = '<redacted>';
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
const collectionByKind = { project: 'projects', executionPolicy: 'executionPolicies', dataPolicy: 'dataPolicies' } as const;
type Change = (value: ConfigurationDocument, id: string) => void;

const object = (value: unknown) => isObject(value) ? value : {};
const visible = (value: unknown) => typeof value === 'string' && value !== hidden ? value : '';
const text = (form: FormData, key: string) => String(form.get(key) ?? '').trim();
const entries = (value: string) => [...new Set(value.split(/\r?\n/).map(line => line.trim()).filter(Boolean))];
const equivalent = (left: unknown, right: unknown) => JSON.stringify(left) === JSON.stringify(right);

export function ConfigurationDefinitions({ document, other, layer, readOnly, onChange }: {
  document: ConfigurationDocument; other?: ConfigurationDocument; layer: ConfigurationLayer; readOnly: boolean;
  onChange: (value: ConfigurationDocument) => void;
}) {
  return <section aria-label="Agents, projects, and policies">
    <h2>Agents, projects, and policies</h2>
    <p>Apply each form to the selected draft, then preview and confirm to save. Forms do not start a chat or task.</p>
    <AgentForm document={document} other={other} layer={layer} readOnly={readOnly} onChange={onChange} />
    {definitions.map(definition => <DefinitionForm key={definition.key} definition={definition} document={document}
      readOnly={readOnly} onChange={onChange} />)}
  </section>;
}

export function CreateConfigurationDefinition({ kind, document, other, layer, onChange }: {
  kind: DefinitionKind; document: ConfigurationDocument; other: ConfigurationDocument; layer: ConfigurationLayer; onChange: Change;
}) {
  return kind === 'agent'
    ? <AgentForm document={document} other={other} layer={layer} readOnly={false} onChange={onChange} createOnly />
    : <DefinitionForm definition={definitions.find(item => item.key === collectionByKind[kind])!}
      document={document} other={other} readOnly={false} onChange={onChange} createOnly />;
}

function AgentForm({ document, other, layer, readOnly, onChange, createOnly }: {
  document: ConfigurationDocument; other?: ConfigurationDocument; layer: ConfigurationLayer; readOnly: boolean;
  onChange: Change; createOnly?: boolean;
}) {
  const [selected, setSelected] = useState('');
  const [error, setError] = useState('');
  const agents = document.agents;
  const inherited = other?.agents;
  const inheritedList = agents === undefined && layer === 'overlay' &&
    (!other || (inherited !== undefined && (!Array.isArray(inherited) || inherited.length > 0)));
  const list = Array.isArray(agents) ? agents.filter(isObject) : [];
  const available = !inheritedList && (agents === undefined || (Array.isArray(agents) &&
    agents.length === list.length && list.every(agent => visible(agent.name) && !JSON.stringify(agent).includes(JSON.stringify(hidden)))));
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
    if (createOnly && (!new RegExp(`^${validId}$`).test(name) ||
      (Array.isArray(inherited) && inherited.some(agent => object(agent).name === name)))) {
      setError('Choose an unused agent ID of up to 64 letters, digits, underscores, or hyphens, starting with a letter or digit.');
      return;
    }
    const updated: ConfigurationDocument = { ...current, name, prompt };
    if (description) { updated.description = description; } else { delete updated.description; }
    if (!equivalent(current, updated)) {
      onChange({ ...document, agents: current ? list.map(agent => agent === current ? updated : agent) : [...list, updated] }, name);
      if (createOnly) { return; }
    }
    setSelected(name);
    setError('');
  }

  const content = <>
    <p>Define reusable instructions for an agent. If the instructions point to an existing file, Bestie reads that file at runtime.</p>
    {!available ? <p>{inheritedList
      ? 'This file inherits an agent list. Edit the defining file rather than replacing that list here.'
      : 'The stored agent list is hidden or unavailable. Use a local configuration editor to change it without replacing it.'}</p>
      : <fieldset disabled={readOnly}>
        <legend>Configure an agent</legend>
        {layer === 'base' && inherited !== undefined && <p>Bestie settings define their own agent list and take precedence over shared defaults.</p>}
        {!createOnly && <label>Agent to configure<select value={selected} onChange={event => { setSelected(event.target.value); setError(''); }}>
          <option value="">Add an agent</option>{list.map(agent => {
            const name = visible(agent.name);
            return <option key={name} value={name}>{name}</option>;
          })}
        </select></label>}
        <form key={selected} onSubmit={apply}>
          {!current && <label>Agent name<input name="id" required autoComplete="off" /></label>}
          <label>Agent instructions<textarea name="prompt" defaultValue={visible(current?.prompt)} required /></label>
          <label>Agent description<input name="description" defaultValue={visible(current?.description)} /></label>
          {error && <p role="alert">{error}</p>}
          <button type="submit">Apply agent to draft</button>
        </form>
      </fieldset>}
  </>;
  return createOnly ? content : <details><summary>Agents</summary>{content}</details>;
}

function DefinitionForm({ definition, document, readOnly, onChange, other, createOnly }: {
  definition: Definition; document: ConfigurationDocument; readOnly: boolean; onChange: Change;
  other?: ConfigurationDocument; createOnly?: boolean;
}) {
  const [selected, setSelected] = useState('');
  const [error, setError] = useState('');
  const bestie = object(document.bestie);
  const collection = bestie[definition.key];
  const records = object(collection);
  const current = Object.hasOwn(records, selected) ? records[selected] : undefined;
  const record = object(current);
  const available = (document.bestie === undefined || isObject(document.bestie)) && (collection === undefined || isObject(collection));
  const project = definition.key === 'projects';
  const tools = definition.key === 'executionPolicies';
  const listKey = tools ? 'tools' : 'allowedModelRefs';
  const list = record[listKey];
  const [reset, setReset] = useState(0);

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (readOnly || !available || (selected && !isObject(current))) { return; }
    const form = new FormData(event.currentTarget);
    const id = selected || text(form, 'id');
    if (!selected && (!new RegExp(`^${validId}$`).test(id) || Object.hasOwn(records, id)
      || (createOnly && Object.hasOwn(object(object(other?.bestie)[definition.key]), id)))) {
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
    } else {
      const lines = entries(text(form, 'items'));
      if (lines.includes(hidden) || (!tools && lines.some(ref => !/^\$[^/\s]+\/\S+$/.test(ref)))) {
        setError(tools ? 'Do not enter the reserved redaction marker.' : 'Enter one exact $provider/model destination per line.');
        return;
      }
      if (form.has('clear')) { next[listKey] = []; }
      else if (Array.isArray(list) || lines.length || (!selected && tools)) { next[listKey] = lines; }
    }
    if (!equivalent(current, next)) {
      onChange({ ...document, bestie: { ...bestie, [definition.key]: { ...records, [id]: next } } }, id);
      if (createOnly) { return; }
    }
    setSelected(id);
    setError('');
    setReset(count => count + 1);
  }

  const content = <>
    <p>{definition.help}{!createOnly && ' Forms edit definitions in the selected file. A matching ID in Bestie settings replaces the shared definition.'}</p>
    {!available ? <p>This section cannot be edited in guided mode.</p> : <fieldset disabled={readOnly}>
      <legend>{definition.legend}</legend>
      {!createOnly && <label>{`${definition.title} in this file`}<select value={selected} onChange={event => { setSelected(event.target.value); setError(''); }}>
        <option value="">Add {definition.item}</option>
        {Object.keys(records).sort().map(id => <option key={id} value={id}>{id}</option>)}
      </select></label>}
      {selected && !isObject(current) ? <p>This stored definition is hidden and cannot be changed here.</p>
        : <form key={`${selected}:${reset}`} onSubmit={apply}>
          {!selected && <label>Definition ID<input name="id" required pattern={validId} autoComplete="off" /></label>}
          {project ? <>
            <label>Local directory<input name="path" required={record.path !== hidden} defaultValue={visible(record.path)}
              placeholder={record.path === hidden ? 'Leave blank to keep stored path' : undefined} /></label>
            <label><input name="foreground" type="checkbox" defaultChecked={record.foreground === true} /> Allow in interactive chats</label>
          </> : <>
            <label>{tools ? 'Allowed tool IDs' : 'Allowed model destinations'} (one per line)
              <textarea name="items" defaultValue={Array.isArray(list) ? list.join('\n') : ''}
                placeholder={list === hidden ? 'Leave blank to keep the stored list' : tools ? undefined : '$provider/model'} />
            </label>
            {list === hidden && <label><input name="clear" type="checkbox" /> Replace the stored list with an empty list</label>}
          </>}
          {error && <p role="alert">{error}</p>}
          <button type="submit">Apply {definition.item} to draft</button>
        </form>}
    </fieldset>}
  </>;
  return createOnly ? content : <details><summary>{definition.title}</summary>{content}</details>;
}

export function DefinitionReview({ initial, change }: { initial: ConfigurationDraft; change: ConfigurationChange }) {
  const changes = (['base', 'overlay'] as const).flatMap(layer => {
    const next = change[layer];
    if (!next) { return []; }
    const previous = initial[layer];
    const groups = [
      ...(!equivalent(previous.agents, next.agents) ? ['Agents'] : []),
      ...definitions.filter(({ key }) => !equivalent(object(previous.bestie)[key], object(next.bestie)[key])).map(({ title }) => title),
    ];
    return groups.map(group => <li key={`${layer}:${group}`}>{layer === 'base' ? 'Shared defaults' : 'Bestie settings'}: {group}</li>);
  });
  return changes.length > 0 && <><h3>Definition changes</h3><ul>{changes}</ul>
    <p>Open the redacted JSON previews to check the proposed documents. Stored private values are not shown.</p></>;
}
