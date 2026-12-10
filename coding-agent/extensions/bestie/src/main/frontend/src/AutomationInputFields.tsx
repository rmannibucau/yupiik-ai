import { useId, useState } from 'react';

type Fields = Record<string, unknown>;
const isObject = (value: unknown): value is Fields => !!value && typeof value === 'object' && !Array.isArray(value);
const valueKeys = { string: 'stringValue', integer: 'integerValue', boolean: 'booleanValue' } as const;
type InputType = keyof typeof valueKeys;
type Scalar = string | number | boolean;
const isType = (type: unknown): type is InputType => typeof type === 'string' && Object.hasOwn(valueKeys, type);
const isScalar = (type: InputType, value: unknown): value is Scalar => type === 'integer' ? Number.isSafeInteger(value) : typeof value === type;

/** Edit literal `action.inputs` values, never the task declarations or defaults. */
export function AutomationInputFields({ value, declarations, change, invalidate }: {
  value: unknown; declarations: unknown; change: (value: Fields | undefined) => void; invalidate: () => void;
}) {
  const values = value == null ? {} : value;
  if (!isObject(values)) { return <p>Current task inputs are not an object. Use Advanced automation fields to edit them.</p>; }
  if (!isObject(declarations)) { return <p>Task input declarations are unavailable. Use Advanced automation fields to edit literal inputs.</p>; }
  const entries = Object.entries(declarations);
  return <fieldset><legend>Scheduled task inputs</legend>
    <p>{entries.length ? 'Omitted inputs use task defaults where configured.' : 'This task declares no inputs.'}</p>
    <div className="bestie-management-fields">{entries.map(([name, declaration]) => {
      if (!isObject(declaration) || !isType(declaration.type)) {
        return <p key={name}>{name}: unsupported declaration; use Advanced automation fields.</p>;
      }
      const type = declaration.type;
      const entry = Object.hasOwn(values, name) ? values[name] : undefined;
      const key = valueKeys[type];
      const scalar = isObject(entry) && isScalar(type, entry[key]) ? entry[key] : undefined;
      if (Object.hasOwn(values, name) && (!isObject(entry) || entry.type !== type || scalar === undefined
        || Object.keys(entry).some(other => other !== 'type' && other !== key && !(Object.values(valueKeys).some(item => item === other) && entry[other] === null)))) {
        return <p key={name}>{name}: existing value is unsupported or differs from the declared type. Use Advanced automation fields.</p>;
      }
      return <AutomationInput key={`${name}/${type}`} name={name} type={type} declaration={declaration} value={scalar}
        invalidate={invalidate} change={next => {
          const updated = { ...values, [name]: { ...(isObject(entry) ? entry : {}), type, [key]: next } };
          if (next === undefined) { delete updated[name]; }
          change(Object.keys(updated).length ? updated : undefined);
        }} />;
    })}</div>
    {Object.keys(values).filter(name => !Object.hasOwn(declarations, name)).map(name =>
      <p key={name}>{name}: existing value has no matching declaration; it is kept in Advanced automation fields.</p>)}
  </fieldset>;
}

function AutomationInput({ name, type, declaration, value, change, invalidate }: {
  name: string; type: InputType; declaration: Fields; value?: Scalar;
  change: (value: Scalar | undefined) => void; invalidate: () => void;
}) {
  const hintId = useId();
  const [unapplied, setUnapplied] = useState<{ raw: string; base: Scalar | undefined }>();
  const invalid = unapplied !== undefined && unapplied.base === value;
  const hints = [declaration.required === true ? 'Required.' : 'Optional.'];
  if (declaration.defaultValue != null) { hints.push('A task default is configured.'); }
  if (type === 'string' && Number.isSafeInteger(declaration.maxBytes)) { hints.push(`Maximum ${declaration.maxBytes} UTF-8 bytes.`); }
  if (type === 'integer') {
    if (Number.isSafeInteger(declaration.minimum)) { hints.push(`Minimum ${declaration.minimum}.`); }
    if (Number.isSafeInteger(declaration.maximum)) { hints.push(`Maximum ${declaration.maximum}.`); }
  }
  const attributes = { 'aria-label': name, 'aria-describedby': hintId };
  return <div><label>{name}
    {type === 'boolean' ? <select {...attributes} value={value === undefined ? '' : String(value)}
      onChange={event => change(event.target.value === '' ? undefined : event.target.value === 'true')}>
      <option value="">Unset</option><option value="true">True</option><option value="false">False</option>
    </select> : type === 'string' ? <textarea {...attributes} value={typeof value === 'string' ? value : ''}
      placeholder={value === undefined ? 'Unset' : undefined} onChange={event => change(event.target.value)} />
      : <input {...attributes} inputMode="numeric" placeholder="Unset" aria-invalid={invalid || undefined}
        ref={node => { node?.setCustomValidity(invalid ? 'Enter a safe whole number or leave unset.' : ''); }}
        value={invalid ? unapplied.raw : String(value ?? '')} onChange={event => {
          const raw = event.target.value;
          const number = Number(raw);
          if (raw === '' || (/^-?\d+$/.test(raw) && Number.isSafeInteger(number))) {
            setUnapplied(undefined);
            change(raw === '' ? undefined : number);
          } else {
            setUnapplied({ raw, base: value });
            invalidate();
          }
        }} />}
  </label>
  {type === 'string' && <button type="button" onClick={() => change(value === undefined ? '' : undefined)}>
    {value === undefined ? `Set ${name} to empty string` : `Unset ${name}`}</button>}
  <small id={hintId}>{hints.join(' ')}{invalid && ' Enter a safe whole number or leave unset.'}</small></div>;
}
