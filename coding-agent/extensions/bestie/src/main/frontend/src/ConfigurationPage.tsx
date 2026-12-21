import { createContext, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { ConfigurationError, configurationRequest, isConfigurationDocument,
  type ConfigurationChange, type ConfigurationDocument, type ConfigurationDraft, type GuidedEdit } from './configuration';
import { GuidedConfiguration } from './GuidedConfiguration';
import { ConfigurationFieldReference } from './ConfigurationFieldReference';
import { GuidedDraftFields, LearningDiagnostic, guidedDisplay, samePath } from './GuidedDraftFields';
import { ConfigurationDefinitionCatalog, ConfigurationDefinitions, CreateConfigurationDefinition, DefinitionReview,
  definitionLabels, inheritsAgentList, type CatalogRouting, type DefinitionCatalog, type DefinitionKind } from './ConfigurationDefinitions';

type Layer = 'base' | 'overlay';
type Operation = 'read' | 'preview' | 'save';
const json = (document: ConfigurationDocument) => JSON.stringify(document, null, 2);
const definitionKinds = Object.keys(definitionLabels) as DefinitionKind[];
export const ConfigurationTransport = createContext<typeof fetch | undefined>(undefined);

export function ConfigurationPairingInstructions() {
  return <>Start local management with <code>bestie management --allow-configuration true</code> and pair with the separate,
    single-use Configuration pairing credential printed in the terminal. The ordinary pairing credential does not grant Configuration access.</>;
}

export function ConfigurationPage({ capability, onAccessLost, catalog, catalogRouting }: {
  capability?: string; onAccessLost: () => void; catalog?: DefinitionCatalog; catalogRouting?: CatalogRouting;
}) {
  return <main className="bestie-page bestie-management">
    {catalog ? <header className="bestie-management-header"><div><h1>{catalog.title}</h1><p>{catalog.help}</p></div></header>
      : <><h1>Configuration</h1>
        <p>Set up AI services, agents, projects, and policies. Nothing changes on disk until you review and save.</p></>}
    {capability ? <ConfigurationEditor key={JSON.stringify([catalog?.path, catalogRouting?.layer, catalogRouting?.id])}
      capability={capability} onAccessLost={onAccessLost} catalog={catalog} catalogRouting={catalogRouting} />
      : <p role="status">Owner configuration access is unavailable or expired. Log out before pairing again. <ConfigurationPairingInstructions /></p>}
  </main>;
}

type Creation = { kind: DefinitionKind; onCancel: () => void; onSaved: (id: string) => void };

export function ConfigurationPickerEditor({ capability, onAccessLost, creation }: {
  capability?: string; onAccessLost: () => void; creation: Creation;
}) {
  return <section className="bestie-management-editor" aria-label={`Create ${definitionLabels[creation.kind]}`}>
    <h2>Create {definitionLabels[creation.kind]}</h2>
    <p>Your parent draft is kept separately. Saving this definition does not save the parent.</p>
    {capability ? <ConfigurationEditor capability={capability} onAccessLost={onAccessLost} creation={creation} />
      : <><p role="alert">Owner configuration access is unavailable or expired. Return to your parent draft before logging out. <ConfigurationPairingInstructions /></p>
        <button type="button" onClick={creation.onCancel}>Back to parent draft</button></>}
  </section>;
}

function ConfigurationEditor({ capability, onAccessLost, creation, catalog, catalogRouting }: {
  capability: string; onAccessLost: () => void; creation?: Creation; catalog?: DefinitionCatalog; catalogRouting?: CatalogRouting;
}) {
  const access = useContext(ConfigurationTransport) ?? capability;
  const [draft, setDraft] = useState<ConfigurationDraft>();
  const [loadCount, setLoadCount] = useState(0);
  const [documents, setDocuments] = useState<Record<Layer, string>>({ base: '', overlay: '' });
  const parsedBase = useMemo(() => parseDocument(documents.base), [documents.base]);
  const parsedOverlay = useMemo(() => parseDocument(documents.overlay), [documents.overlay]);
  const [localLayer, setLocalLayer] = useState<Layer>('overlay');
  const layer = catalogRouting?.layer ?? localLayer;
  const setLayer = catalogRouting?.onLayer ?? setLocalLayer;
  const [mode, setMode] = useState<'guided' | 'json'>('guided');
  const [edits, setEdits] = useState<GuidedEdit[]>([]);
  const [preview, setPreview] = useState<{ change: ConfigurationChange; result: ConfigurationDraft }>();
  const [busy, setBusy] = useState<Operation>();
  const [reloadRequired, setReloadRequired] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [createdId, setCreatedId] = useState('');
  const [newDefinition, setNewDefinition] = useState<DefinitionKind>();
  const creationTrigger = useRef<HTMLButtonElement>(null);
  const request = useRef<AbortController>(null);

  function applyDraft(value: ConfigurationDraft) {
    setDraft(value);
    setLoadCount(count => count + 1);
    setDocuments({ base: json(value.base), overlay: json(value.overlay) });
    setEdits([]);
    setCreatedId('');
    setNewDefinition(undefined);
    setReloadRequired(false);
  }

  async function send(operation: Operation, change?: ConfigurationChange) {
    if (request.current) { return; }
    const controller = new AbortController();
    request.current = controller;
    setBusy(operation);
    setError('');
    setNotice('');
    setPreview(undefined);
    try {
      const value = await configurationRequest(access, operation, controller.signal, change);
      if (controller.signal.aborted) { return; }
      if (operation === 'preview' && change) { setPreview({ change, result: value }); }
      else { applyDraft(value); }
      if (operation === 'save') {
        if (creation && createdId) { creation.onSaved(createdId); }
        else { setNotice(value.restartNotice ? `Configuration saved. ${value.restartNotice}` : 'Configuration saved.'); }
      }
    } catch (failure) {
      if (controller.signal.aborted) { return; }
      const status = failure instanceof ConfigurationError ? failure.status : undefined;
      if (typeof access === 'string' && (status === 401 || status === 403)) { onAccessLost(); }
      else if (status === 409) {
        setReloadRequired(true);
        setError('Configuration changed on disk. Reload before previewing or saving again.');
      } else if (status === 400 || status === 413 || status === 422) {
        setError('The server rejected the configuration. Check document size, setting names, values, and references.');
      } else if (operation === 'save') {
        setReloadRequired(true);
        setError('The save result is unknown. Reload to check the stored configuration before trying again.');
      } else {
        setError(operation === 'read' ? 'Could not load configuration.' : 'Could not preview configuration. Nothing was saved.');
      }
    } finally {
      if (request.current === controller) { request.current = null; setBusy(undefined); }
    }
  }

  useEffect(() => {
    void send('read');
    return () => { request.current?.abort(); request.current = null; };
  }, [access]);

  function edit(text: string) {
    setDocuments(previous => ({ ...previous, [layer]: text }));
    setPreview(undefined);
    setError('');
    setNotice('');
  }

  function stage(next: GuidedEdit) {
    setEdits(previous => {
      const index = previous.findIndex(edit => edit.layer === next.layer && samePath(edit.path, next.path));
      return index < 0 ? [...previous, next] : previous.map((edit, i) => i === index ? next : edit);
    });
    setPreview(undefined);
    setError('');
    setNotice('');
  }

  function discard(layer: Layer, path: string[]) {
    setEdits(previous => previous.filter(edit => edit.layer !== layer || !samePath(edit.path, path)));
    setPreview(undefined);
    setError('');
  }

  function previewDraft(definition?: ConfigurationDocument) {
    if (!draft || reloadRequired || (definition && readOnly)) { return; }
    const base = !draft.baseWritable ? draft.base : (layer === 'base' ? definition : undefined) ?? parsedBase;
    const overlay = (layer === 'overlay' ? definition : undefined) ?? parsedOverlay;
    if (!base || !overlay) {
      setError(`${!base ? 'Base' : 'Overlay'} must be a valid JSON object.`);
      return;
    }
    const unchanged = edits.length > 0 && !definition && documents.base === json(draft.base) && documents.overlay === json(draft.overlay);
    const ordered = [...edits.filter(edit => edit.op !== 'configure'), ...edits.filter(edit => edit.op === 'configure')];
    void send('preview', unchanged ? { revision: draft.revision, edits: ordered }
      : { revision: draft.revision, base, overlay, ...(edits.length ? { edits: ordered } : {}) });
  }

  const readOnly = layer === 'base' && !draft?.baseWritable;
  const selectedLabel = layer === 'base' ? 'Base' : 'Overlay';
  const selected = layer === 'base' ? parsedBase : parsedOverlay;
  const other = layer === 'base' ? parsedOverlay : parsedBase;
  const inheritsAgents = creation?.kind === 'agent' && draft && inheritsAgentList(draft.overlay, draft.base);
  const creationLayer = inheritsAgents ? 'base' : 'overlay';
  const layerLabel = layer === 'base' ? 'Shared defaults' : 'Bestie settings';
  const closeCreation = () => { setNewDefinition(undefined); creationTrigger.current?.focus(); };

  return <>
    {busy && <p role="status">{busy === 'read' ? 'Loading configuration...' : busy === 'preview' ? 'Previewing configuration...' : 'Saving configuration...'}</p>}
    {error && <p role="alert">{error}</p>}
    {notice && <p role="status">{notice}</p>}
    {draft && creation && <fieldset disabled={!!busy || reloadRequired}>
      <legend>{creationLayer === 'base' ? 'Shared defaults' : 'Bestie settings'}</legend>
      {inheritsAgents && <p>Bestie inherits its agent list from shared defaults. Adding an agent there may also affect other tools.</p>}
      {inheritsAgents && !draft.baseWritable ? <p>The inherited agent list cannot be changed here.</p>
        : <><CreateConfigurationDefinition kind={creation.kind} layer={creationLayer}
            document={draft[creationLayer]} other={draft[creationLayer === 'base' ? 'overlay' : 'base']}
            onChange={(value, id) => {
              setDocuments({ ...documents, [creationLayer]: json(value) });
              setCreatedId(id); setPreview(undefined); setError('');
            }} />
          {createdId && <p>Staged {definitionLabels[creation.kind]} <strong>{createdId}</strong>. Apply any further form edits before previewing.</p>}</>}
    </fieldset>}
    {draft && catalog && selected && other && <ConfigurationDefinitionCatalog key={loadCount} catalog={catalog}
      document={selected} other={other} layer={layer} baseWritable={draft.baseWritable}
      locked={!!busy || reloadRequired || !!preview} onLayer={setLayer} onPreview={previewDraft} routing={catalogRouting} />}
    {draft && !creation && !catalog && <section className="bestie-management-editor" aria-label="Configuration draft">
      <fieldset disabled={!!busy}>
        <legend>Set up Bestie</legend>
        {mode === 'guided' && <section aria-label="Create a definition">
          <h2>Create a definition</h2>
          <p>New definitions are staged in {layerLabel}. Preview and confirm to save; this does not start a chat or task.</p>
          <div className="bestie-actions">
            {definitionKinds.map(kind => <button key={kind} type="button" aria-expanded={newDefinition === kind}
              disabled={reloadRequired} onClick={event => {
                creationTrigger.current = event.currentTarget;
                setNewDefinition(newDefinition === kind ? undefined : kind);
              }}>Create {definitionLabels[kind]}</button>)}
          </div>
          {newDefinition && <section key={`${newDefinition}:${layer}`} aria-label={`Create ${definitionLabels[newDefinition]}`}>
            <h3>Create {definitionLabels[newDefinition]} in {layerLabel}</h3>
            {readOnly ? <p>Shared defaults are read only. <button type="button" onClick={() => setLayer('overlay')}>Create in Bestie settings instead</button></p>
              : !selected || !other ? <p>Fix the invalid configuration document in JSON mode before creating a definition.</p>
              : newDefinition === 'agent' && layer === 'overlay' && inheritsAgentList(selected, other)
                ? <p>Bestie inherits its agent list from shared defaults. Create the agent there rather than replacing that list here.{' '}
                  {draft.baseWritable ? <button type="button" onClick={() => setLayer('base')}>Create in shared defaults instead</button>
                    : 'Shared defaults cannot be changed here.'}</p>
                : <>{layer === 'base' && <p>Changes to shared defaults may also affect other tools.</p>}
                  <CreateConfigurationDefinition kind={newDefinition} layer={layer} document={selected} other={other}
                    onChange={(value, id) => {
                      if (busy || reloadRequired) { return; }
                      edit(json(value));
                      setNotice(`Staged ${definitionLabels[newDefinition]} ${id} in ${layerLabel}. Preview and confirm to save.`);
                      closeCreation();
                    }} /></>}
            <button type="button" onClick={closeCreation}>Cancel creation</button>
          </section>}
        </section>}
        <details>
          <summary>Advanced: shared defaults and file editor</summary>
          <p>Use Bestie settings for changes that should apply only here. Shared defaults may also be used by other tools.</p>
          <label>Document<select value={layer} onChange={event => setLayer(event.target.value === 'base' ? 'base' : 'overlay')}>
            <option value="overlay">Bestie settings</option><option value="base">Shared defaults{draft.baseWritable ? '' : ' (view only)'}</option>
          </select></label>
          <p>Shared defaults: <code>{draft.basePath}</code><br />Bestie settings: <code>{draft.overlayPath}</code></p>
          <div className="bestie-actions" aria-label="Editor mode">
            <button type="button" aria-pressed={mode === 'guided'} onClick={() => setMode('guided')}>Guided</button>
            <button type="button" aria-pressed={mode === 'json'} onClick={() => setMode('json')}>JSON</button>
          </div>
          {draft.effective && <details><summary>Combined settings (private values hidden)</summary><pre>{json(draft.effective)}</pre></details>}
          <ConfigurationFieldReference />
        </details>
        {layer === 'base' && <p role="status">Viewing shared defaults{readOnly ? '. These settings cannot be changed here.' : '. Changes here may also affect other tools.'}{' '}
          <button type="button" onClick={() => setLayer('overlay')}>Return to Bestie settings</button></p>}
        {edits.length > 0 && <p role="status">{edits.length} unsaved {edits.length === 1 ? 'change' : 'changes'}.{mode === 'json' && ' Guided changes are not shown in this editor.'}{' '}
          <button type="button" onClick={() => { setEdits([]); setPreview(undefined); setError(''); }}>Discard guided changes</button></p>}
        {mode === 'guided' && edits.some(edit => edit.op === 'create' || edit.op === 'configure') && <ul aria-label="New setup choices">
          {edits.filter(edit => edit.op === 'create' || edit.op === 'configure').map(edit =>
            <li key={`${edit.layer}:${edit.path.join('/')}`}>{setupChange(edit)}{' '}
              <button type="button" onClick={() => discard(edit.layer, edit.path)}>Undo</button></li>)}
        </ul>}
        {mode === 'json' ? <>
          <label>{selectedLabel} JSON<textarea value={documents[layer]} readOnly={readOnly}
            spellCheck={false} autoComplete="off" onChange={event => edit(event.target.value)} /></label>
          {documents[layer].includes('"<redacted>"') && <p>Leave existing <code>{'<redacted>'}</code> values in place to keep them.</p>}
        </>
          : selected ? draft.guided ? <>
            <GuidedDraftFields key={draft.revision} guided={draft.guided} layer={layer} readOnly={readOnly} edits={edits}
              baseWritable={draft.baseWritable} onSharedDefaults={() => setLayer('base')} onStage={stage} onDiscard={discard} />
          </> : <GuidedConfiguration document={selected} layer={layer} readOnly={readOnly} onChange={value => edit(json(value))} />
          : <p>Switch to JSON mode to fix this document. Your draft has been kept.</p>}
        {mode === 'guided' && selected && <ConfigurationDefinitions key={`${loadCount}:${layer}`}
          document={selected} other={other} layer={layer} readOnly={readOnly} onChange={value => edit(json(value))} />}
      </fieldset>
    </section>}
    <div className="bestie-actions">
      <button type="button" disabled={!!busy} onClick={() => void send('read')}>{draft ? 'Reload and discard draft' : 'Reload configuration'}</button>
      {draft && !catalog && <button type="button" className="bestie-primary" disabled={!!busy || reloadRequired || (!!creation && !createdId)} onClick={() => previewDraft()}>Preview changes</button>}
      {creation && <button type="button" disabled={!!busy} onClick={creation.onCancel}>Back to parent draft</button>}
    </div>
    {preview && <section ref={element => element?.focus()} tabIndex={-1} className="bestie-management-editor" aria-label="Configuration preview">
      <h2>Review configuration before saving</h2>
      <p>Nothing has been saved yet. Saving keeps your choices for the next time Bestie starts. It will not restart Bestie.</p>
      {preview.result.restartNotice && <p>{preview.result.restartNotice}</p>}
      {catalog && <p>Review the definition shown above. Cancel the preview to make further edits.</p>}
      {draft && !catalog && preview.result.guided && <GuidedReview initial={draft} proposed={preview.result} change={preview.change} />}
      {draft && <DefinitionReview initial={draft} change={preview.change} />}
      <details open={mode === 'json' && layer === 'base'}><summary>Preview base JSON</summary><pre>{json(preview.result.base)}</pre></details>
      <details open={mode === 'json' && layer === 'overlay'}><summary>Preview overlay JSON</summary><pre>{json(preview.result.overlay)}</pre></details>
      {preview.result.effective && <details><summary>Proposed effective settings (redacted)</summary><pre>{json(preview.result.effective)}</pre></details>}
      <button type="button" onClick={() => setPreview(undefined)}>Cancel preview</button>
      <button type="button" className="bestie-primary" onClick={() => void send('save', preview.change)}>Confirm and save configuration</button>
    </section>}
  </>;
}

function GuidedReview({ initial, proposed, change }: {
  initial: ConfigurationDraft; proposed: ConfigurationDraft; change: ConfigurationChange;
}) {
  return <>
    {proposed.guided && <LearningDiagnostic learning={proposed.guided.learning} />}
    {(['base', 'overlay'] as const).map(layer => {
      const staged = change.edits?.filter(edit => edit.layer === layer) ?? [];
      const fields = proposed.guided?.fields.flatMap(field => {
        const previous = initial.guided?.fields.find(item => samePath(item.path, field.path));
        if (jsonValue(previous?.[layer]) === jsonValue(field[layer]) && !staged.some(edit => samePath(edit.path, field.path))) {
          return [];
        }
        return [{ field, previous }];
      }) ?? [];
      const raw = change[layer];
      const rawChanged = raw !== undefined && json(raw) !== json(initial[layer]);
      return <div key={layer}>
        <h3>{layer === 'base' ? 'Shared defaults' : 'Bestie settings'}</h3>
        {staged.some(edit => edit.op === 'create' || edit.op === 'configure') && <ul>{staged
          .filter(edit => edit.op === 'create' || edit.op === 'configure').map(edit =>
            <li key={JSON.stringify(edit.path)}>{setupChange(edit)}</li>)}</ul>}
        {!rawChanged && staged.length === 0 && json(initial[layer]) === json(proposed[layer]) && <p>No changes requested.</p>}
        {fields.length > 0 && <ul>{fields.map(({ field, previous }) => <li key={JSON.stringify(field.path)}>
          <strong>{field.label}</strong>: {guidedDisplay(field, previous?.[layer])} to {guidedDisplay(field, field[layer])}.
          {' '}Bestie will use: {guidedDisplay(field, field.effective)}.
        </li>)}</ul>}
        {rawChanged && <p>This file also has JSON draft changes. Open its redacted JSON preview to inspect them.</p>}
      </div>;
    })}
  </>;
}

const jsonValue = (value: unknown) => JSON.stringify(value ?? { state: 'unset' });

function setupChange(edit: GuidedEdit) {
  if (edit.op === 'configure') {
    return edit.value.mode === 'PAID_REQUEST_BUDGET' ? 'Set aside money for each paid learning request.' : 'Count learning requests for a model that does not charge per request.';
  }
  if (edit.op !== 'create') { return ''; }
  if (edit.path[0] === 'provider') { return `Connect ${edit.path[2]} using model ${edit.value.model}.`; }
  if (edit.path[0] === 'model') { return `Add model shortcut ${edit.path[1]}.`; }
  return `Add ${edit.path[3]} as a learning source with the ${edit.value.dataPolicy} data-sharing rules.`;
}

function parseDocument(text: string): ConfigurationDocument | undefined {
  let value: unknown;
  try { value = JSON.parse(text); } catch { return undefined; } // Do not expose parser errors that can echo config content.
  return isConfigurationDocument(value) ? value : undefined;
}
