import { useId, useState } from 'react';

type Fields = Record<string, unknown>;
const isObject = (value: unknown): value is Fields => !!value && typeof value === 'object' && !Array.isArray(value);
const valueKeys = { string: 'stringValue', integer: 'integerValue', boolean: 'booleanValue' } as const;
type InputType = keyof typeof valueKeys;
const isInputType = (type: unknown): type is InputType => typeof type === 'string' && Object.hasOwn(valueKeys, type);
const unsafeNumber = (value: unknown): boolean => typeof value === 'number'
  ? !Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value))
  : !!value && typeof value === 'object' && Object.values(value).some(unsafeNumber);

export function RunInputForm({ text, setText, draft, declarations }: {
  text: string; setText: (value: string) => void; draft?: Fields; declarations: unknown;
}) {
  const [jsonRevision, setJsonRevision] = useState(0);
  const rawValues = draft?.values;
  const values = isObject(rawValues) ? rawValues : undefined;
  const editable = !!draft && (rawValues === undefined || !!values) && !unsafeNumber(draft);
  const entries = isObject(declarations) ? Object.entries(declarations) : undefined;
  const update = (name: string, type: InputType, value: string | number | boolean | undefined) => {
    const next = { ...values, [name]: { type, [valueKeys[type]]: value } };
    if (value === undefined) { delete next[name]; }
    setText(JSON.stringify({ ...draft, values: next }, null, 2));
  };
  return <>
    <p>Admission is not execution or delivery. No audit guarantee is added by this action.</p>
    {editable && <fieldset><legend>Task inputs</legend>
      {!entries ? <p>Input declarations are unavailable. Use Advanced JSON if you know the expected inputs.</p>
        : !entries.length ? <p>This task declares no inputs.</p>
        : <><p>Omitted inputs use task defaults where configured.</p>
          <div className="bestie-management-fields">{entries.map(([name, declaration]) => {
            if (!isObject(declaration) || !isInputType(declaration.type)) {
              return <p key={name}>{name}: unsupported declaration; use Advanced JSON.</p>;
            }
            const type = declaration.type;
            const present = !!values && Object.hasOwn(values, name);
            const entry = present ? values[name] : undefined;
            const key = valueKeys[type];
            const scalar = isObject(entry) ? entry[key] : undefined;
            if (present && (!isObject(entry) || entry.type !== type || Object.keys(entry).length !== 2
                || !Object.hasOwn(entry, key) || (type === 'integer' ? !Number.isSafeInteger(scalar) : typeof scalar !== type))) {
              return <p key={name}>{name}: current value is not supported by this form; edit it in Advanced JSON.</p>;
            }
            return <RunInput key={`${jsonRevision}/${name}`} name={name} type={type} declaration={declaration} value={scalar}
              changed={value => update(name, type, value)} invalid={() => setText(text)} />;
          })}</div></>}
    </fieldset>}
    <details open={!editable || undefined}><summary>Advanced JSON</summary>
      {!editable && <p role="alert">Structured editing requires a valid JSON object, an object for values if present, and numbers the browser can safely edit.</p>}
      <p>Both editors share the same draft. For example: {'{ "values": { "inputName": { "type": "string", "stringValue": "value" } } }'}.</p>
      <label>JSON input<textarea aria-label="JSON input" value={text} onChange={event => {
        setJsonRevision(revision => revision + 1);
        setText(event.target.value);
      }} /></label>
    </details>
  </>;
}

function RunInput({ name, type, declaration, value, changed, invalid }: {
  name: string; type: InputType; declaration: Fields; value: unknown;
  changed: (value: string | number | boolean | undefined) => void; invalid: () => void;
}) {
  const hintId = useId();
  const [unapplied, setUnapplied] = useState<string>();
  const invalidInteger = type === 'integer' && unapplied !== undefined;
  const error = invalidInteger ? 'Enter a safe whole number or leave unset.'
    : value === undefined && declaration.required === true && declaration.defaultValue == null ? 'Set a value for this required input.'
    : type === 'string' && typeof value === 'string' && typeof declaration.maxBytes === 'number'
      && new TextEncoder().encode(value).length > declaration.maxBytes ? 'Text exceeds the UTF-8 byte limit.'
    : type === 'integer' && typeof value === 'number' && (
      (typeof declaration.minimum === 'number' && Number.isSafeInteger(declaration.minimum) && value < declaration.minimum)
      || (typeof declaration.maximum === 'number' && Number.isSafeInteger(declaration.maximum) && value > declaration.maximum)
    ) ? 'Number is outside the declared range.' : '';
  const hints = [declaration.required === true ? 'Required.' : 'Optional.'];
  if (declaration.defaultValue != null) { hints.push('A task default is configured.'); }
  if (type === 'string' && typeof declaration.maxBytes === 'number') { hints.push(`Maximum ${declaration.maxBytes} UTF-8 bytes.`); }
  if (type === 'integer') {
    if (Number.isSafeInteger(declaration.minimum)) { hints.push(`Minimum ${declaration.minimum}.`); }
    if (Number.isSafeInteger(declaration.maximum)) { hints.push(`Maximum ${declaration.maximum}.`); }
  }
  const attributes = { 'aria-label': name, 'aria-describedby': hintId, 'aria-invalid': error ? true : undefined,
    ref: (node: HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement | null) => { node?.setCustomValidity(error); } };
  return <div>
    <label>{name}
      {type === 'boolean' ? <select {...attributes} value={value === undefined ? '' : String(value)}
        onChange={event => changed(event.target.value === '' ? undefined : event.target.value === 'true')}>
        <option value="">Unset</option><option value="true">True</option><option value="false">False</option>
      </select> : type === 'string' ? <textarea {...attributes} value={typeof value === 'string' ? value : ''}
        placeholder={value === undefined ? 'Unset' : undefined} onChange={event => changed(event.target.value)} />
        : <input {...attributes} inputMode="numeric" placeholder="Unset"
          value={invalidInteger ? unapplied : String(value ?? '')} onChange={event => {
            const raw = event.target.value;
            const number = Number(raw);
            if (raw === '' || (/^-?\d+$/.test(raw) && Number.isSafeInteger(number))) {
              setUnapplied(undefined);
              changed(raw === '' ? undefined : number);
            } else {
              setUnapplied(raw);
              invalid(); // Revoke consent even though the exact JSON draft cannot be updated yet.
            }
          }} />}
    </label>
    {type === 'string' && <button type="button" onClick={() => changed(value === undefined ? '' : undefined)}>
      {value === undefined ? `Set ${name} to empty string` : `Unset ${name}`}</button>}
    <small id={hintId}>{hints.join(' ')}{error && ` ${error}`}</small>
  </div>;
}
