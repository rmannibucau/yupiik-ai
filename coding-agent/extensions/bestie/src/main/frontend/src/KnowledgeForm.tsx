import { useId } from 'react';

type Input = Record<string, unknown>;

/** Literal owner selection only. File contents stay in the draft until an explicit consented submission. */
export function KnowledgeForm({ action, value, change, choices }: {
  action: string; value: Input; change: (value: Input) => void; choices?: Record<string, string[]>;
}) {
  const id = useId();
  const update = (key: string, item: unknown) => change({ ...value, [key]: item });
  const field = (key: string, label: string, options = choices?.[key]) => {
    const list = options?.length ? `${id}-${key}` : undefined;
    return <label key={key}>{label}<input aria-label={label} list={list}
      value={typeof value[key] === 'string' ? value[key] as string : ''} onChange={event => update(key, event.target.value)} />
      {list && <datalist id={list}>{options?.map(option => <option key={option} value={option} />)}</datalist>}
      {options?.length === 0 && <small>No configured suggestions. Set up policies and models in Configuration.</small>}
      {options?.length && typeof value[key] === 'string' && value[key] && !options.includes(value[key] as string)
        ? <small>Not in the current suggestions; this value has been kept.</small> : null}
    </label>;
  };
  const route = <>{field('dataPolicy', 'Configured data policy')}{field('modelRef', 'Exact configured model reference')}
    <p>Select an existing policy name and exact $provider/model. Endpoints, credentials and policy JSON are never accepted. This action does not invoke a model.</p></>;
  if (action === 'REVOKE_SOURCE') {
    return <fieldset><legend>Permanent source revocation</legend>
      <p>Fences only this registered source and its descendants, not other sources sharing a policy name. It cannot be undone here.</p>
      <label><input type="checkbox" aria-label="Purge controlled source copies" checked={value.purgeControlledCopies === true}
        onChange={event => update('purgeControlledCopies', event.target.checked)} />Also purge journal-controlled source copies</label>
      <p>Original YCA transcripts, provider logs, exports and external backups are not deleted. Worker termination and external effects are independent.</p>
    </fieldset>;
  }
  if (action === 'ACCEPT' || action === 'REJECT') {
    return <fieldset><legend>Review under current source restrictions</legend>{route}
      <p>Human acceptance does not fabricate verification or expand disclosure. Expired or revoked source material cannot be accepted or rejected through a stale observation.</p>
    </fieldset>;
  }
  if (action !== 'REMEMBER' && action !== 'IMPORT') { return null; }
  const historical = action === 'IMPORT' && value.type === 'historical';
  return <fieldset><legend>{action === 'REMEMBER' ? 'Explicit owner directive' : 'Explicit knowledge import'}</legend>
    {action === 'IMPORT' && <label>Import type<select aria-label="Import type" value={historical ? 'historical' : 'markdown'} onChange={event => {
      change(event.target.value === 'historical'
        ? { type: 'historical', templateSource: '', session: '', historicalUncertaintyAcknowledged: false, dataPolicy: value.dataPolicy ?? '', modelRef: value.modelRef ?? '' }
        : { type: 'markdown', kind: 'MEMORY', text: '', scope: '', applicability: '', dataPolicy: value.dataPolicy ?? '', modelRef: value.modelRef ?? '' });
    }}><option value="markdown">Literal Markdown</option><option value="historical">Historical session under registered source metadata</option></select></label>}
    {historical ? <>
      {field('templateSource', 'Registered source template identity', choices?.['knowledge.providerExceptions.sourceId']?.map(id => `source-${id}`))}{field('session', 'Historical session identity')}
      <p>Select a source- identity from the controller projection. Its trusted root, project and restrictions are retained; no arbitrary filesystem paths are accepted. This does not start learning or authorize spending.</p>
      <label><input type="checkbox" required aria-label="Acknowledge historical uncertainty" checked={value.historicalUncertaintyAcknowledged === true}
        onChange={event => update('historicalUncertaintyAcknowledged', event.target.checked)} />I explicitly acknowledge that historical opt-outs and exposure may be unknown.</label>
    </> : <>
      {action === 'IMPORT' && <><label>Knowledge kind<select aria-label="Knowledge kind" value={String(value.kind ?? 'MEMORY')} onChange={event => update('kind', event.target.value)}>
        <option>MEMORY</option><option>SKILL</option></select></label>
        <label>Read local Markdown into draft<input type="file" accept="text/markdown,.md" aria-label="Read local Markdown into draft" onChange={event => {
          const file = event.target.files?.[0];
          if (!file || file.size > 16384) { event.target.setCustomValidity('Select a Markdown file of at most 16384 bytes.'); return; }
          event.target.setCustomValidity('');
          void file.text().then(body => change({ ...value, text: body }));
        }} /></label></>}
      <label>Literal knowledge text<textarea aria-label="Literal knowledge text" maxLength={16384} value={String(value.text ?? '')} onChange={event => update('text', event.target.value)} /></label>
      {field('scope', 'Knowledge scope', [...new Set(['owner-global', ...(choices?.project ?? [])])])}
      <small>Use owner-global or a configured project ID. The server checks the selected policy.</small>
      {action === 'IMPORT' && field('applicability', 'Applicability')}
      <p>Remember protects an explicit human directive. Markdown import remains unverified; it is not executed as a script, hook or tool and cannot grant authority. Secret-bearing content is refused server-side.</p>
    </>}{route}
  </fieldset>;
}

export function knowledgeDraft(action: string): Input {
  if (action === 'REMEMBER') { return { text: '', scope: '', dataPolicy: '', modelRef: '' }; }
  if (action === 'IMPORT') { return { type: 'markdown', kind: 'MEMORY', text: '', scope: '', applicability: '', dataPolicy: '', modelRef: '' }; }
  if (action === 'REVOKE_SOURCE') { return { purgeControlledCopies: false }; }
  if (action === 'ACCEPT' || action === 'REJECT') { return { dataPolicy: '', modelRef: '' }; }
  return {};
}
