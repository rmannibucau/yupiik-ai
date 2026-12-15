import { useEffect, useRef, useState } from 'react';
import { read } from './management';

type Choice = { name: string; description: string; readonly: boolean; enabled: boolean; trust: string };
const policyPattern = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/;
const namePattern = /^[A-Za-z_][A-Za-z0-9_-]{0,63}$/;
/** Metadata-only, explicit policy discovery. No configuration, trust or execution is changed here. */
export function CustomToolFields({ policy, value, change }: {
  policy: unknown; value: unknown; change: (tools: string[]) => void;
}) {
  const [choices, setChoices] = useState<Choice[]>([]);
  const [observation, setObservation] = useState('Refresh to discover policy-filtered custom tools.');
  const [loading, setLoading] = useState(false);
  const generation = useRef(0);
  const policyId = typeof policy === 'string' && policyPattern.test(policy) ? policy : '';
  useEffect(() => { generation.current++; setChoices([]); setLoading(false); return () => { generation.current++; }; }, [policyId]);
  const valid = value === undefined || (Array.isArray(value) && value.every(item => typeof item === 'string'));
  const tools = valid && Array.isArray(value) ? value as string[] : [];
  const load = async () => {
    if (!policyId) { return; }
    const request = ++generation.current;
    setChoices([]); setLoading(true);
    try {
      const view = await read('custom-tools', policyId);
      if (request !== generation.current) { return; }
      if (!['available', 'disabled'].includes(view.status)) { setObservation('Custom tool choices unavailable. No authority was granted.'); return; }
      // Project only the safe contract. Do not copy arbitrary server fields into a draft or render them.
      const seen = new Set<string>();
      setChoices(view.rows.flatMap(row => {
        const { name, description, readonly, enabled, trust } = row.fields;
        if (typeof name !== 'string' || !namePattern.test(name) || seen.has(name)
          || typeof description !== 'string' || typeof readonly !== 'boolean' || typeof enabled !== 'boolean'
          || trust !== `custom:${name}`) { return []; }
        seen.add(name);
        return [{ name, description, readonly, enabled: view.status === 'available' && enabled, trust }];
      }));
      setObservation('Policy-filtered observation only. Admission rechecks policy, enablement and exact trust at execution.');
    } catch { if (request === generation.current) { setObservation('Custom tool choices unavailable. No authority was granted.'); } }
    finally { if (request === generation.current) { setLoading(false); } }
  };
  return <fieldset><legend>Custom tool selection</legend>
    <p>Choose an execution policy first. Tools come from owner globals tools.custom; bestie.customTools.enabled defaults to false. Selecting a name only narrows the task draft. Readonly is a declaration, not a confinement guarantee.</p>
    <button type="button" disabled={!policyId || loading} onClick={() => { void load(); }}>Refresh custom tool choices</button>
    <p role="status">{observation}</p>
    {!valid && <p role="alert">Tools must be a string list. Correct restrictions JSON; this picker will not discard unsupported data.</p>}
    {choices.map(choice => <div key={choice.name}>
      <p><strong>{choice.name}</strong> - {choice.description} ({choice.readonly ? 'readonly' : 'may write'}; {choice.enabled ? 'enabled' : 'disabled'})</p>
      <p>Exact owner trust key: <code>{choice.trust}</code> (separate global opt-in, not added by this form).</p>
      <button type="button" disabled={!valid || !choice.enabled || tools.includes(choice.name)} onClick={() => change([...tools, choice.name])}>Add custom tool {choice.name} to draft</button>
    </div>)}
  </fieldset>;
}
