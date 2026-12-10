import { useId, useState, type ReactNode } from 'react';
import { CustomToolFields } from './CustomToolFields';
import { TaskEnvironmentFields } from './TaskEnvironmentFields';
import specs from '../../resources/META-INF/bestie/form-spec.json';

type Fields = Record<string, unknown>;
type Change = (key: string, value: unknown) => void;
const isObject = (value: unknown): value is Fields => !!value && typeof value === 'object' && !Array.isArray(value);
const setField = (fields: Fields, key: string, value: unknown): Fields => {
  if (value !== undefined) { return { ...fields, [key]: value }; }
  const next = { ...fields };
  delete next[key];
  return next;
};
const unsupported = <p>Unsupported value. Use the advanced JSON editor to change it.</p>;
const inputTypes = ['string', 'integer', 'boolean'] as const;
const defaultKeys = { string: 'stringValue', integer: 'integerValue', boolean: 'booleanValue' } as const;
const defaultValueKeys: readonly string[] = Object.values(defaultKeys);
const detailFields = Object.fromEntries(specs.tasks.detailFields.map(field => [field.id, field]));
const scalarSections = ['limits', 'continuation', 'reports', 'delivery'];

/** Form controls edit only their own paths in the same definition used by the advanced JSON editor. */
export function TaskDetailFields({ definition, change, choices = {}, createDataPolicy, invalidate }: {
  definition: Fields; change: Change; choices?: Record<string, string[]>;
  createDataPolicy?: (select: (id: string) => void) => void;
  invalidate?: () => void;
}) {
  const section = (key: string, render: RenderFields) => <details key={key}>
    <summary>{detailFields[key].label}</summary>
    {detailFields[key].help && <p>{detailFields[key].help}</p>}
    {objectEditor(definition[key], value => change(key, value), render)}
  </details>;
  const list = (path: string, value: unknown, update: (value: string[] | undefined) => void) => {
    const field = detailFields[path];
    return <StringList key={path} label={field.label} value={value} suggestions={field.choiceKey ? choices[field.choiceKey] : undefined} change={update} />;
  };
  const scalar = (path: string, value: unknown, update: (value: unknown) => void, overrides?: ScalarOverrides) =>
    <MetadataScalar key={path} path={path} value={value} change={update} choices={choices} invalidate={invalidate} {...overrides} />;
  const objectFields = (path: string, fields: Fields, update: Change) => specs.tasks.detailFields
    .filter(field => field.id.startsWith(`${path}.`) && !field.id.slice(path.length + 1).includes('.'))
    .map(field => {
      const key = field.id.slice(path.length + 1);
      return scalar(field.id, fields[key], value => update(key, value));
    });
  return <>
    {list('fallbackModelRefs', definition.fallbackModelRefs, value => change('fallbackModelRefs', value))}
    {section('inputs', (fields, update) => <Inputs fields={fields} update={update} invalidate={invalidate} />)}
    {section('restrictions', (fields, update) => <>
      {['tools', 'integrations', 'credentials', 'gitGrants'].map(key => list(`restrictions.${key}`, fields[key], value => update(key, value)))}
      <fieldset><legend>Filesystem restrictions</legend>
        {objectEditor(fields.filesystem, value => update('filesystem', value), (fs, set) => <>
          {['allowRead', 'allowWrite', 'denyRead', 'denyWrite'].map(key => list(`restrictions.filesystem.${key}`, fs[key], value => set(key, value)))}
        </>)}
      </fieldset>
      {objectEditor(fields.network, value => update('network', value), (network, set) =>
        list('restrictions.network.allowedDomains', network.allowedDomains, value => set('allowedDomains', value)))}
      <TaskEnvironmentFields value={fields.environment} change={value => update('environment', value)} />
      <CustomToolFields key={String(definition.executionPolicy ?? '')} policy={definition.executionPolicy} value={fields.tools} change={value => update('tools', value)} />
    </>)}
    {section('knowledge', (fields, update) => <>
      {list('instructions', definition.instructions, value => change('instructions', value))}
      <Rows label="Knowledge scope" value={fields.scopes} change={value => update('scopes', value)} initial={{ kind: 'owner-global' }}
        render={(row, set, edit) => <>
          <Scalar label="Scope kind" value={row.kind} options={['owner-global', 'project']} change={kind => edit(setField(kind === 'owner-global' && row.kind === 'project'
            ? setField(row, 'id', undefined) : row, 'kind', kind))} />
          {row.kind === 'project' && <Scalar label="Scope project ID" value={row.id} suggestions={choices.project} change={value => set('id', value)} />}
        </>} />
      <Rows label="Knowledge reference" value={fields.references} change={value => update('references', value)} initial={{ kind: 'skill' }}
        render={(row, set) => <>
          <Scalar label="Reference kind" value={row.kind} options={['skill', 'instruction', 'memory']} change={value => set('kind', value)} />
          <Scalar label="Knowledge entry ID" value={row.id} suggestions={choices[`knowledge.references.${String(row.kind)}`] ?? choices['knowledge.references.id']} change={value => set('id', value)} />
          <Scalar label="Knowledge reference required" kind="boolean" unsetLabel="Default (required)" value={row.required} change={value => set('required', value)} />
        </>} />
      <Rows label="Provider exception" value={fields.providerExceptions} change={value => update('providerExceptions', value)} initial={{ allowedModelRefs: [] }}
        render={(row, set, replace) => <>
          <Scalar label="Knowledge source ID" value={row.sourceId} suggestions={choices['knowledge.providerExceptions.sourceId']} change={value => set('sourceId', value)} />
          {scalar('knowledge.providerExceptions[].policyId', row.policyId, value => {
            if (value !== row.policyId) { replace(setField(setField(row, 'policyId', value), 'policyRevision', undefined)); }
          })}
          {createDataPolicy && <><button type="button" onClick={() => createDataPolicy(id =>
            replace(setField({ ...row, policyId: id }, 'policyRevision', undefined)))}>Create data policy</button>
            <small>A new policy needs its own exact revision. The previous policy revision is not reused.</small></>}
          {scalar('knowledge.providerExceptions[].policyRevision', row.policyRevision, value => set('policyRevision', value))}
          {list('knowledge.providerExceptions[].allowedModelRefs', row.allowedModelRefs, value => set('allowedModelRefs', value))}
        </>} />
    </>)}
    {scalarSections.map(path => section(path, (fields, update) => objectFields(path, fields, update)))}
    <details><summary>Conflicts and enrichment</summary>
      <p>Shared conflict keys prevent concurrent runs. Enrichment also requires the matching tool in the task restrictions and owner policy.</p>
      {list('conflicts', definition.conflicts, value => change('conflicts', value))}
      {objectEditor(definition.enrichment, value => change('enrichment', value), (fields, update) => objectFields('enrichment', fields, update))}
    </details>
  </>;
}

type RenderFields = (fields: Fields, set: Change, replace: (fields: Fields) => void) => ReactNode;
type ScalarOverrides = Pick<Parameters<typeof Scalar>[0], 'suggestions' | 'unsetLabel' | 'kind' | 'keepEmptyString'>;
function MetadataScalar({ path, value, change, choices, invalidate, ...overrides }: ScalarOverrides & {
  path: string; value: unknown; change: (value: unknown) => void; choices?: Record<string, string[]>; invalidate?: () => void;
}) {
  const field = detailFields[path];
  return <div><Scalar label={field.label} value={value} change={change} options={field.options}
    kind={field.type === 'INTEGER' ? 'integer' : field.type === 'BOOLEAN' ? 'boolean' : 'string'}
    invalidate={invalidate} {...overrides} suggestions={overrides.suggestions ?? (field.choiceKey ? choices?.[field.choiceKey] : undefined)} />
    {field.help && <small>{field.help}</small>}</div>;
}
function objectEditor(value: unknown, change: (value: Fields | undefined) => void, render: RenderFields) {
  if (value !== undefined && !isObject(value)) { return unsupported; }
  const fields = value ?? {};
  const replace = (next: Fields) => change(Object.keys(next).length ? next : undefined);
  return render(fields, (key, item) => replace(setField(fields, key, item)), replace);
}

function Inputs({ fields, update, invalidate }: { fields: Fields; update: Change; invalidate?: () => void }) {
  const [name, setName] = useState('');
  const canAdd = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(name) && !Object.hasOwn(fields, name) && Object.keys(fields).length < 256;
  return <>
    <p>Use unique input names with up to 64 letters, digits, underscores or hyphens, starting with a letter or digit. String inputs need a byte limit; integer inputs need both bounds.</p>
    <label>New input name<input value={name} onChange={event => setName(event.target.value)} /></label>
    <button type="button" disabled={!canAdd} onClick={() => { update(name, { type: 'string' }); setName(''); }}>Add input</button>
    {Object.entries(fields).map(([key, value]) => <fieldset key={key}><legend>Input: {key}</legend>
      {isObject(value) ? <InputFields fields={value} change={next => update(key, next)} invalidate={invalidate} /> : unsupported}
      <button type="button" onClick={() => update(key, undefined)}>Remove input {key}</button>
    </fieldset>)}
  </>;
}

function InputFields({ fields, change, invalidate }: { fields: Fields; change: (value: Fields) => void; invalidate?: () => void }) {
  const { type, defaultValue } = fields;
  const declared = inputTypes.find(item => item === type);
  const set: Change = (key, value) => change(setField(fields, key, value));
  return <>
    <Scalar label="Input type" value={type} options={inputTypes} unsetLabel="Select type" change={next => {
      let updated = setField(fields, 'type', next);
      for (const key of next === 'string' ? ['minimum', 'maximum'] : next === 'integer' ? ['maxBytes'] : ['maxBytes', 'minimum', 'maximum']) {
        updated = setField(updated, key, undefined);
      }
      if (isObject(defaultValue)) {
        const extra = Object.fromEntries(Object.entries(defaultValue).filter(([key]) => key !== 'type' && !defaultValueKeys.includes(key)));
        updated = setField(updated, 'defaultValue', Object.keys(extra).length ? extra : undefined);
      }
      change(updated);
    }} />
    <small>Changing the type clears incompatible bounds and the typed default.</small>
    <Scalar label="Input required" kind="boolean" value={fields.required} change={value => set('required', value)} />
    {declared === 'string' && <MetadataScalar path="inputs.*.maxBytes" value={fields.maxBytes} change={value => set('maxBytes', value)} invalidate={invalidate} />}
    {declared === 'integer' && <>
      <MetadataScalar path="inputs.*.minimum" value={fields.minimum} change={value => set('minimum', value)} invalidate={invalidate} />
      <MetadataScalar path="inputs.*.maximum" value={fields.maximum} change={value => set('maximum', value)} invalidate={invalidate} />
    </>}
    {declared && objectEditor(defaultValue, value => set('defaultValue', value), defaults => {
      const key = defaultKeys[declared];
      if ((defaults.type !== undefined && defaults.type !== declared) || defaultValueKeys.some(other => other !== key && defaults[other] !== undefined)) {
        return unsupported;
      }
      return <>
        <MetadataScalar key={declared} path="inputs.*.defaultValue" kind={declared} value={defaults[key]} keepEmptyString invalidate={invalidate}
          change={value => {
            const next = setField(setField(defaults, 'type', value === undefined ? undefined : declared), key, value);
            set('defaultValue', Object.keys(next).length ? next : undefined);
          }} />
        {declared === 'string' && typeof defaults[key] === 'string' && <button type="button" onClick={() => {
          const next = setField(setField(defaults, 'type', undefined), key, undefined);
          set('defaultValue', Object.keys(next).length ? next : undefined);
        }}>Unset string default</button>}
      </>;
    })}
  </>;
}

function Rows({ label, value, initial, change, render }: {
  label: string; value: unknown; initial: Fields; change: (value: Fields[]) => void; render: RenderFields;
}) {
  const rows = value === undefined ? [] : value;
  return <fieldset><legend>{label}s</legend>
    {Array.isArray(rows) && rows.every(isObject) ? <>
      {rows.map((row, index) => {
        const replace = (next: Fields) => change(rows.map((other, i) => i === index ? next : other));
        return <fieldset key={index}><legend>{label} {index + 1}</legend>
          {render(row, (key, item) => replace(setField(row, key, item)), replace)}
          <button type="button" onClick={() => change(rows.filter((_, i) => i !== index))}>Remove {label.toLowerCase()} {index + 1}</button>
        </fieldset>;
      })}
      <button type="button" onClick={() => change([...rows, initial])}>Add {label.toLowerCase()}</button>
    </> : unsupported}
  </fieldset>;
}

function StringList({ label, value, change, suggestions }: {
  label: string; value: unknown; change: (value: string[] | undefined) => void; suggestions?: string[];
}) {
  if (value !== undefined && (!Array.isArray(value) || !value.every(item => typeof item === 'string' && item.length && !/[\r\n]/.test(item)))) {
    return <div>{label}{unsupported}</div>;
  }
  const items = value as string[] | undefined;
  const available = [...new Set(suggestions)].filter(item => item && !/[\r\n]/.test(item) && !items?.includes(item));
  return <div>
    <label>{label} (one per line)<ListText label={label} value={items} change={change} /></label>
    {!!items?.length && <ul aria-label={`${label} selected values`}>{items.map((item, index) => <li key={index}>
      {item}{suggestions && !suggestions.includes(item) && <small> (not in the current suggestions)</small>}
      <button type="button" aria-label={`Remove ${item} from ${label}`} onClick={() => change(items.filter((_, i) => i !== index))}>Remove</button>
    </li>)}</ul>}
    {!!available.length && <Scalar label={`Add from ${label.toLowerCase()} suggestions`} value={undefined} options={available}
      unsetLabel="Select a suggestion" change={item => { if (typeof item === 'string') { change([...(items ?? []), item]); } }} />}
    {value === undefined ? <button type="button" onClick={() => change([])}>Set {label.toLowerCase()} to empty</button>
      : <button type="button" onClick={() => change(undefined)}>Unset {label.toLowerCase()}</button>}
  </div>;
}

function ListText({ label, value, change }: { label: string; value: string[] | undefined; change: (value: string[]) => void }) {
  const text = value?.join('\n') ?? '';
  const [draft, setDraft] = useState<{ text: string; normalized: string }>();
  return <textarea aria-label={label} placeholder={value === undefined ? 'Not set' : 'Empty list'}
    value={draft?.normalized === text ? draft.text : text} onBlur={() => setDraft(undefined)} onChange={event => {
      const next = event.target.value.split('\n').filter(Boolean);
      setDraft({ text: event.target.value, normalized: next.join('\n') });
      change(next);
    }} />;
}

function Scalar({ label, value, change, kind = 'string', options, suggestions, unsetLabel = 'Not set', keepEmptyString = false, invalidate }: {
  label: string; value: unknown; change: (value: string | number | boolean | undefined) => void;
  kind?: typeof inputTypes[number]; options?: readonly string[]; suggestions?: string[]; unsetLabel?: string; keepEmptyString?: boolean;
  invalidate?: () => void;
}) {
  const list = useId();
  const [invalid, setInvalid] = useState<{ text: string; base: unknown }>();
  if (value !== undefined && (kind === 'integer' ? !Number.isSafeInteger(value) : typeof value !== kind)) { return <div>{label}{unsupported}</div>; }
  const text = value === undefined ? '' : String(value);
  if (kind === 'boolean' || options) {
    const items = options ?? ['true', 'false'];
    return <label>{label}<select aria-label={label} value={text} onChange={event => {
      const next = event.target.value;
      change(next === '' ? undefined : kind === 'boolean' ? next === 'true' : next);
    }}>
      <option value="">{unsetLabel}</option>
      {text && !items.includes(text) && <option value={text} disabled>{text} (unavailable)</option>}
      {items.map(item => <option key={item} value={item}>{item}</option>)}
    </select></label>;
  }
  if (kind === 'integer') {
    const pending = invalid?.base === value ? invalid?.text : undefined;
    return <label>{label}<input aria-label={label} value={pending ?? text}
      ref={element => { element?.setCustomValidity(pending === undefined ? '' : 'Enter a whole number within the safe integer range.'); }}
      onChange={event => {
        const next = event.target.value;
        if (next && (!/^-?\d+$/.test(next) || !Number.isSafeInteger(Number(next)))) {
          setInvalid({ text: next, base: value }); invalidate?.();
        }
        else { setInvalid(undefined); change(next === '' ? undefined : Number(next)); }
    }} />{pending !== undefined && <small>Enter a whole number in the safe integer range (±9,007,199,254,740,991).</small>}</label>;
  }
  const onText = (next: string) => change(next || keepEmptyString ? next : undefined);
  return <label>{label}{keepEmptyString ? <textarea aria-label={label} value={text} onChange={event => onText(event.target.value)} />
    : <input aria-label={label} list={suggestions?.length ? list : undefined} value={text} onChange={event => onText(event.target.value)} />}
    {!!suggestions?.length && <datalist id={list}>{[...new Set(suggestions)].map(item => <option key={item} value={item} />)}</datalist>}
    {suggestions && text && !suggestions.includes(text) && <small>Not in the current suggestions; this value has been kept.</small>}
  </label>;
}
