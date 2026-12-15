import { useEffect, useRef, useState } from 'react';
import { read } from './management';
import { ReferencePicker } from './ReferencePicker';

type Environment = Record<string, string>;
const namePattern = /^[A-Za-z_][A-Za-z0-9_]{0,127}$/;
const referencePattern = /^\$\{secrets\.([A-Za-z_][A-Za-z0-9_]{0,127})\}$/;

/** Catalog-name suggestions only. Neither selecting a name nor reading metadata grants task authority. */
export function TaskEnvironmentFields({ value, change }: { value: unknown; change: (value: Environment) => void }) {
  const generation = useRef(0);
  const [names, setNames] = useState<string[]>();
  const [observation, setObservation] = useState('Names have not been loaded.');
  const [key, setKey] = useState('');
  const [reference, setReference] = useState('');
  const [status, setStatus] = useState<'loading' | 'unavailable'>();
  useEffect(() => () => { generation.current++; }, []);
  const valid = value === undefined || (!!value && typeof value === 'object' && !Array.isArray(value)
    && Object.entries(value).length <= 32 && Object.entries(value).every(([name, expression]) => namePattern.test(name)
      && typeof expression === 'string' && referencePattern.test(expression)));
  const entries = valid && value ? Object.entries(value as Environment) : [];
  const load = async () => {
    const request = ++generation.current;
    setNames(undefined); setStatus('loading'); setObservation('Loading names only.');
    try {
      const catalog = await read('secrets', 'names');
      if (request !== generation.current) { return; }
      if (catalog.status !== 'available') {
        setStatus('unavailable');
        setObservation('Names unavailable. Unlock separately in Secrets if desired; this form never unlocks.');
        return;
      }
      setNames([...new Set(catalog.rows.map(row => row.id).filter(name => namePattern.test(name)))].sort().slice(0, 1024));
      setStatus(undefined);
      setObservation(`Catalog revision ${catalog.revision}. Suggestions may become stale and are not policy grants.`);
    } catch {
      if (request === generation.current) {
        setStatus('unavailable');
        setObservation('Names unavailable. No unlock or mutation was requested.');
      }
    }
  };
  const add = () => {
    if (!valid || !namePattern.test(key) || !referencePattern.test(reference) || entries.length >= 32 || entries.some(([name]) => name === key)) { return; }
    change(Object.fromEntries([...entries, [key, reference]])); setKey(''); setReference('');
  };
  return <fieldset><legend>Task environment secret references</legend>
    <p>Only whole {'${secrets.NAME}'} references are accepted. No secret values are requested; masked previews are not used in suggestions or the draft. Runtime use still requires an owner credential grant for this exact environment destination, policy and model.</p>
    <button type="button" disabled={status === 'loading'} onClick={() => { void load(); }}>Refresh secret name suggestions</button>
    <p role="status">{observation}</p>
    {!valid && <p role="alert">Environment is not a bounded reference map. Correct it in restrictions JSON; this editor will not discard unsupported data.</p>}
    {entries.map(([name, expression]) => <p key={name}>{name} = {expression} <button type="button" onClick={() => change(Object.fromEntries(entries.filter(([other]) => other !== name)))}>Remove environment {name}</button></p>)}
    <label>Environment variable<input aria-label="Environment variable" maxLength={128} value={key} onChange={event => setKey(event.target.value)} /></label>
    <ReferencePicker label="Secret reference" maxLength={139} value={reference} change={setReference}
      suggestions={names?.map(name => `\${secrets.${name}}`)} status={status} />
    <button type="button" disabled={!valid || !namePattern.test(key) || !referencePattern.test(reference) || entries.length >= 32 || entries.some(([name]) => name === key)} onClick={add}>Add environment reference to draft</button>
  </fieldset>;
}
