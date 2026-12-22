import { useEffect, useState } from 'react';
import { ReferencePicker, ReferenceMultiPicker, type ChoiceStatus } from './ReferencePicker';
import { read, readTaskChoices, type Page, type Row } from './management';
import { KnowledgeForm } from './KnowledgeForm';
import { TaskDetailFields } from './TaskDetailFields';
import { AutomationScheduleField, changeAutomationTrigger, isTriggerKind, TRIGGER_KINDS } from './AutomationScheduleField';
import { AutomationActionFields, hasUnsafeAutomationNumber } from './AutomationActionFields';
import { TimezoneChooser } from './TimezoneChooser';
import { RunInputForm } from './RunInputForm';
import { definitionLabels, type DefinitionKind } from './ConfigurationDefinitions';
import { assessTaskProject, reusableWorkspace, type TaskProjectScope, workspaceInputError, workspacePath } from './taskWorkspace';
import specs from '../../resources/META-INF/bestie/form-spec.json';

enum FieldType { TEXT = 'TEXT', MULTILINE = 'MULTILINE', CHOICE = 'CHOICE', BOOLEAN = 'BOOLEAN', TEXT_LIST = 'TEXT_LIST', CHOICE_LIST = 'CHOICE_LIST', TIMEZONE = 'TIMEZONE' }
type FieldSpec = {
  id: string; label: string; type: string;
  options?: readonly string[]; when?: string[]; help?: string; choiceKey?: string;
};
const taskFields: FieldSpec[] = specs.tasks.fields;
const automationFields: FieldSpec[] = specs.automations.fields;
const settingsFields: FieldSpec[] = specs.settings.fields;
const allowNextRun = 'allow-next-run';
const requireReconciliation = 'require-reconciliation';

type ObjectValue = Record<string, unknown>;
export function objectInput(text: string): ObjectValue {
  const value: unknown = JSON.parse(text);
  if (!value || typeof value !== 'object' || Array.isArray(value)) { throw new Error('Input must be a JSON object.'); }
  return value as ObjectValue;
}
export function containsRedaction(value: unknown): boolean {
  return value === '<redacted>' || (Array.isArray(value) ? value.some(containsRedaction)
    : !!value && typeof value === 'object' && Object.values(value).some(containsRedaction));
}

const isObject = (value: unknown): value is ObjectValue => !!value && typeof value === 'object' && !Array.isArray(value);
export type PickerKind = DefinitionKind | 'savedTask';
export const pickerLabel = (kind: PickerKind) => kind === 'savedTask' ? 'saved task' : definitionLabels[kind];
export type CreateFromPicker = (kind: PickerKind, select: (id: string) => void, trigger: HTMLButtonElement) => void;

/** Structured fields and advanced JSON share one draft; never reconstruct an effective redacted document. */
export function ManagementForm({ page, action, text, setText, rowFields, discoverChoices = false, createFromPicker, choiceRefresh, protectedTask, prefillCompaction, taskScope }: {
  page: Page; action: string; text: string; setText: (value: string) => void; rowFields?: Record<string, unknown>; discoverChoices?: boolean;
  createFromPicker?: CreateFromPicker; choiceRefresh?: string; protectedTask?: ObjectValue; prefillCompaction?: boolean; taskScope?: TaskProjectScope;
}) {
  let parsed: ObjectValue | undefined;
  try { parsed = objectInput(text); } catch { /* Leave invalid JSON editable without rebuilding the draft. */ }
  const envelope = parsed ?? {};
  const definition = isObject(envelope.definition) ? envelope.definition : {};
  const definitionEditor = action === 'SAVE' && (page === 'tasks' || page === 'automations');
  const structured = !!parsed && !hasUnsafeAutomationNumber(parsed) && (parsed.definition === undefined || isObject(parsed.definition));
  const showBackgroundRoutes = structured && definitionEditor && page === 'tasks' && !protectedTask;
  const modelRef = showBackgroundRoutes && typeof definition.modelRef === 'string' && definition.modelRef !== '<redacted>'
    ? definition.modelRef.trim() : '';
  const { choices: referenceChoices, status: referenceStatus, backgroundRoutes, backgroundLoading } = useTaskCatalog(discoverChoices && (definitionEditor
    || (action === 'SAVE' && page === 'settings') || (page === 'knowledge' && ['REMEMBER', 'IMPORT', 'ACCEPT', 'REJECT'].includes(action))),
  page === 'automations' ? objectFields(definition.action) : definition, modelRef, choiceRefresh);
  const compaction = definition.compactionModelRef;
  const suggestion = backgroundRoutes?.suggestedCompactionModelRef;
  const primaryProvider = modelProvider(modelRef);
  const suggestedProvider = modelProvider(suggestion ?? '');
  const compatibleSuggestion = suggestedProvider && (primaryProvider === suggestedProvider || !modelRef) ? suggestion : undefined;
  // Once set or deliberately cleared, a later catalog response must not change this draft's choice.
  const [compactionDecided, setCompactionDecided] = useState(false);
  useEffect(() => {
    if (!showBackgroundRoutes || compactionDecided) { return; }
    if (compaction !== undefined) { setCompactionDecided(true); }
    else if (prefillCompaction && compatibleSuggestion) {
      setCompactionDecided(true);
      setText(JSON.stringify({ ...envelope, definition: { ...definition, compactionModelRef: compatibleSuggestion } }, null, 2));
    }
  }, [showBackgroundRoutes, compactionDecided, compaction, prefillCompaction, compatibleSuggestion, envelope, definition, setText]);
  const choicePage = discoverChoices && definitionEditor && page === 'automations' ? 'tasks' : undefined;
  const choiceKey = choiceRefresh ?? '';
  const [discovery, setDiscovery] = useState<{ key: string; tasks?: Row[]; canCreateTask?: boolean }>();
  const [jsonRevision, setJsonRevision] = useState(0);
  useEffect(() => {
    if (!choicePage) { return; }
    const controller = new AbortController();
    void read(choicePage, '', controller.signal).then(view => {
      if (controller.signal.aborted) { return; }
      setDiscovery({ key: choiceKey, tasks: view.status === 'available' ? view.rows : undefined,
        canCreateTask: view.status === 'available' && view.actions.some(item => item.id === 'SAVE' && item.input && !item.paid) });
    }).catch(() => {
      if (!controller.signal.aborted) { setDiscovery({ key: choiceKey }); }
    });
    return () => controller.abort();
  }, [choiceKey, choicePage]);
  if (action === 'RUN') { return <RunInputForm text={text} setText={setText} draft={parsed} declarations={rowFields?.inputs} />; }
  const choices = referenceChoices;
  const savedTasks = discovery?.key === choiceKey ? discovery.tasks : undefined;
  const update = (key: string, value: unknown) => setText(JSON.stringify({ ...envelope, definition: writeField(definition, key, value) }, null, 2));
  const trigger = objectFields(definition.trigger);
  const taskField = (field: FieldSpec) => {
    const change = (value: unknown) => setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, value === '' ? undefined : value) }, null, 2));
    const kind = field.id;
    if (kind === 'compactionModelRef') {
      const chooseCompaction = (value: unknown) => { setCompactionDecided(true); change(value); };
      const selected = typeof compaction === 'string' ? compaction.trim() : '';
      const provider = modelProvider(selected);
      const fallback = compaction == null || (typeof compaction === 'string' && !selected);
      const warning = fallback ? undefined : !provider ? 'Enter an exact compaction model reference in $provider/model format.'
        : primaryProvider && provider !== primaryProvider ? 'Incompatible compaction model: it must use the same provider as the primary model.'
        : selected !== compatibleSuggestion && !backgroundLoading ? 'Compatibility is not confirmed by the current choices. Verify the provider and support for both main and compaction calls before saving.'
        : undefined;
      return <div key={kind}>
        <StructuredField field={field} value={compaction} suggestions={compatibleSuggestion ? [compatibleSuggestion] : undefined}
          status={backgroundLoading ? 'loading' : undefined} change={chooseCompaction} />
        {fallback && <p role="status">Falls back to the primary model{modelRef ? <> (<code>{modelRef}</code>)</> : ' (the task default)'} when model-based compaction is needed.</p>}
        {warning && <p role="status">{warning}</p>}
        {suggestedProvider && primaryProvider && suggestedProvider !== primaryProvider &&
          <p role="status">The suggested compaction model was ignored because it uses a different provider.</p>}
        <button type="button" onClick={() => chooseCompaction('')}>Use primary model for compaction</button>
      </div>;
    }
    return <div key={kind}><StructuredField field={field} value={readField(definition, kind)} suggestions={field.choiceKey ? choices[field.choiceKey] : undefined} status={field.choiceKey ? referenceStatus : undefined} change={change} />
      {createFromPicker && (kind === 'agent' || kind === 'project' || kind === 'executionPolicy') &&
        <button type="button" onClick={event => createFromPicker(kind, change, event.currentTarget)}>Create {pickerLabel(kind)}</button>}</div>;
  };
  const overlay = objectFields(envelope.overlay);
  const bestie = objectFields(overlay.bestie);
  const editableOverlay = isObject(envelope.overlay) && (overlay.bestie === undefined || isObject(overlay.bestie));
  const settingsEditor = action === 'SAVE' && page === 'settings';
  const taskReferenceFields = ['name', 'agent', 'project', 'executionPolicy'];
  const visibleTaskFields = protectedTask ? taskFields.filter(({ id }) => ['name', 'prompt'].includes(id)
    || (['agent', 'project', 'executionPolicy', 'mode'].includes(id) && readField(protectedTask, id) !== '<redacted>')) : taskFields;
  const protectedRecovery = protectedTask?.recovery;
  const recoveryWithheld = protectedRecovery === '<redacted>' || objectFields(protectedRecovery).onUnconfirmedEffects === '<redacted>';
  const project = assessTaskProject(definition, taskScope);
  return <>
    {page === 'knowledge' && parsed && <KnowledgeForm action={action} value={parsed} choices={choices} change={value => setText(JSON.stringify(value, null, 2))} />}
    {referenceStatus && <p role="status">{referenceStatus === 'unavailable'
      ? 'Configured choices are unavailable or denied. Enter an exact reference if you know it.' : 'Loading configured choices...'}</p>}
    {structured && definitionEditor && page === 'tasks' && <fieldset><legend>{specs.tasks.title}</legend>
      <fieldset className="bestie-task-fields"><legend>Task and references</legend>
        <div className="bestie-form-fields">{visibleTaskFields.filter(field => taskReferenceFields.includes(field.id)).map(taskField)}</div>
        {project.scopeMessage && <p role="status">{project.scopeMessage}</p>}
        {project.sharing.length > 0 && <p className="bestie-project-notice" role="status">Saving this assignment will share the project with {taskIds(project.sharing)}. A shared project cannot use independent runs with a reusable workspace.</p>}
        {project.blockedBy.length > 0 && <p className="bestie-project-notice" role="alert">{project.unresolved ? 'Cannot save this unresolved assignment:' : 'Cannot save this assignment:'} {taskIds(project.blockedBy)} already opted into independent runs with a reusable workspace. Choose a different project, or edit the listed tasks separately to use a Bestie-managed workspace, move projects, or turn off independent runs before saving this assignment.</p>}
      </fieldset>
      <fieldset className="bestie-task-fields"><legend>Execution</legend>
        <div className="bestie-form-fields">{visibleTaskFields.filter(field => !taskReferenceFields.includes(field.id) && field.type !== FieldType.MULTILINE).map(taskField)}</div>
      </fieldset>
      {!recoveryWithheld && <TaskRecoveryField value={definition.recovery} change={value => update('recovery', value)} />}
      <TaskWorkspaceField key={jsonRevision} definition={definition} protectedTask={protectedTask} change={update} />
      <TaskIndependentRunsField definition={definition} protectedTask={protectedTask} workspaceReason={project.workspaceReason} change={value => update('independentRuns', value)} />
      {showBackgroundRoutes && <BackgroundRoutes modelRef={modelRef} routes={backgroundRoutes} loading={backgroundLoading}
        explicitCompaction={typeof compaction === 'string' && !!compaction.trim()} />}
      {visibleTaskFields.filter(field => field.type === FieldType.MULTILINE).map(taskField)}
      {!protectedTask && <p>Policy, sandbox qualification, credential visibility and enforced limits remain server-owned; no audit/no-write guarantee is inferred from a prompt or mode.</p>}
      <TaskDetailFields definition={definition} change={update} choices={choices} choiceStatus={referenceStatus} invalidate={() => setText(text)}
        protectedTask={protectedTask} createDataPolicy={createFromPicker && ((select, trigger) => createFromPicker('dataPolicy', select, trigger))} />
      {!protectedTask && <details><summary>Advanced task JSON sections</summary>
        <p>Use these section editors or the complete definition JSON for fields not supported by the form. All editors share the same draft.</p>
        {['inputs', 'restrictions', 'knowledge', 'limits', 'continuation', 'reports', 'delivery'].map(key => <JsonSection key={key} name={key} value={definition[key]} update={value => update(key, value)} />)}
      </details>}
    </fieldset>}
    {structured && definitionEditor && page === 'automations' && <fieldset><legend>{specs.automations.title}</legend>
      <div className="bestie-form-fields">
      {automationFields.filter(field => !field.id.startsWith('action.') && (!field.when || field.when.includes(String(trigger.type)))).map(field => {
        if (field.id === 'trigger.type') {
          return <StructuredField key={field.id} field={{ ...field, options: TRIGGER_KINDS }} value={trigger.type} change={value => {
            if (value === '' || isTriggerKind(value)) { update('trigger', changeAutomationTrigger(trigger, value)); }
          }} />;
        }
        const change = (value: unknown) => {
          if (field.id === 'trigger.weekdays' && Array.isArray(value) && !value.length) {
            setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, undefined) }, null, 2));
          }
          else { setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, value) }, null, 2)); }
        };
        const value = readField(definition, field.id);
        return <AutomationScheduleField key={field.id} field={field} value={value} timezone={trigger.timezone} change={change}>
          <StructuredField field={field} value={value} change={change} suggestions={choices[field.id]} />
        </AutomationScheduleField>;
      })}
      </div>
      <AutomationActionFields value={definition.action} change={value => update('action', value)}
        tasks={savedTasks} choices={choices} choiceStatus={referenceStatus} taskChoiceStatus={choicePage && !savedTasks
          ? (discovery?.key === choiceKey ? 'unavailable' : 'loading') : undefined} jsonRevision={jsonRevision}
        invalidate={() => setText(text)} createTask={createFromPicker && discovery?.key === choiceKey && discovery.canCreateTask
          ? (select, trigger) => createFromPicker('savedTask', select, trigger) : undefined} />
      {trigger.type === 'daily' && <p>Leave weekdays unselected for every day.</p>}
      {trigger.type === 'cron' && <p>Restricted day-of-month and day-of-week use OR, not AND. Occurrences, DST and catch-up require a connected server preview; this form does not invent them.</p>}
      <p>Pausing or removing a schedule affects future occurrences, not existing waiting runs. Cancel those separately in Runs.</p>
      <details><summary>Advanced automation fields</summary>
        {['action', 'delivery'].map(key => <JsonSection key={key} name={key} value={definition[key]} update={value => update(key, value)} />)}
      </details>
    </fieldset>}
    {page === 'settings' && <p>Edit the saved partial overlay, or import a replacement. Do not copy the effective settings into the overlay. Existing runtime/session remains unchanged; no service is activated.</p>}
    {settingsEditor && editableOverlay && <fieldset><legend>{specs.settings.title}</legend>
      <p>Blank fields inherit their values. Review the complete overlay before saving.</p>
      <div className="bestie-form-fields">{settingsFields.filter(field => {
        const [section] = field.id.split('.');
        return bestie[section] === undefined || isObject(bestie[section]);
      }).map(field => <StructuredField key={field.id} field={field} value={readField(bestie, field.id)}
        suggestions={field.choiceKey ? choices[field.choiceKey] : undefined} status={field.choiceKey ? referenceStatus : undefined} change={value => {
        const next = writeField(bestie, field.id, value === '' ? undefined : value);
        setText(JSON.stringify({ ...envelope, overlay: writeField(overlay, 'bestie', Object.keys(next).length ? next : undefined) }, null, 2));
      }} />)}</div>
    </fieldset>}
    {settingsEditor && <label>Import overlay file (local preview only)<input type="file" accept="application/json,.json" aria-label="Import overlay file" onChange={event => {
      const file = event.target.files?.[0];
      if (!file || file.size > 1048576) { return; }
      void file.text().then(value => {
        try { setText(JSON.stringify({ overlay: objectInput(value) }, null, 2)); }
        catch { setText(value); }
      });
    }} /></label>}
    {definitionEditor || page === 'knowledge' ? <details open={!structured || undefined}><summary>{protectedTask ? 'Editable task JSON' : definitionEditor ? 'Complete definition JSON' : 'Advanced JSON'}</summary>
      {!structured && <p role="alert">Restore a valid JSON object with a definition object to use structured fields.</p>}
      <label>JSON input<textarea aria-label="JSON input" value={text} onChange={event => { setJsonRevision(revision => revision + 1); setText(event.target.value); }} /></label>
    </details> : <label>{page === 'settings' ? 'Overlay JSON input' : 'JSON input'}<textarea aria-label="JSON input" value={text} onChange={event => setText(event.target.value)} /></label>}
  </>;
}

const objectFields = (value: unknown) => isObject(value) ? value : {};
const taskIds = (rows: Row[]) => rows.map(row => row.id).join(', ');

function TaskWorkspaceField({ definition, protectedTask, change }: {
  definition: ObjectValue; protectedTask?: ObjectValue; change: (key: string, value: unknown) => void;
}) {
  const [enteringPath, setEnteringPath] = useState(false);
  const wasReusable = reusableWorkspace({}, protectedTask);
  const reuse = reusableWorkspace(definition, protectedTask) || enteringPath;
  const inputError = workspaceInputError(definition, protectedTask);
  return <fieldset className="bestie-task-fields"><legend>Workspace</legend>
    <label>Workspace mode<select aria-label="Workspace mode" value={reuse ? 'reusable' : 'managed'} disabled={!!protectedTask && !wasReusable}
      onChange={event => {
        const selectedReuse = event.target.value === 'reusable';
        if (protectedTask) { change('workspaceMode', selectedReuse ? undefined : 'managed'); }
        else {
          setEnteringPath(selectedReuse);
          if (!selectedReuse) { change('workspace', undefined); }
        }
      }}>
      <option value="managed">Bestie-managed (default)</option>
      {(!protectedTask || wasReusable) && <option value="reusable">Reuse an existing workspace</option>}
    </select></label>
    {!protectedTask && reuse && <label>Reusable workspace path<input aria-label="Reusable workspace path" value={workspacePath(definition)}
      onChange={event => {
        const path = event.target.value;
        setEnteringPath(true);
        change('workspace', path.trim() ? { path } : undefined);
      }} /></label>}
    {protectedTask ? <p>{wasReusable ? 'The saved reusable path is hidden. Switching to Bestie-managed removes the reusable workspace setting on save.'
      : 'Use trusted local configuration to set a reusable workspace path for this saved task.'}</p>
      : <p>A blank path uses the task-specific Bestie-managed workspace. Reusable paths must point to an existing directory within the trusted project. Bestie never automatically cleans reusable folders.</p>}
    {inputError && <p role="status">{inputError}</p>}
  </fieldset>;
}

const independentRunsReasons = new Map([
  ['continuation', 'Remove the continuation policy.'],
  ['conflicts', 'Remove explicit conflict keys.'],
  ['restrictions.gitGrants', 'Remove task Git grants.'],
]);

function TaskIndependentRunsField({ definition, protectedTask, workspaceReason, change }: {
  definition: ObjectValue; protectedTask?: ObjectValue; workspaceReason?: string; change: (item: boolean) => void;
}) {
  const value = definition.independentRuns;
  const malformed = value !== undefined && typeof value !== 'boolean';
  const reasons = new Set<string>();
  const saved = protectedTask?.independentRunsIneligibilityReasons;
  if (protectedTask) {
    // Hidden fields cannot be evaluated from the draft. The server projects only safe reason codes.
    if (Array.isArray(saved)) {
      for (const reason of strings(saved)) {
        if (reason !== 'workspace' && (reason !== 'continuation' || containsRedaction(protectedTask.continuation))) {
          reasons.add(reason);
        }
      }
    } else {
      reasons.add('eligibility-unknown');
    }
  } else {
    if (definition.conflicts != null && (!Array.isArray(definition.conflicts) || definition.conflicts.length)) { reasons.add('conflicts'); }
    const restrictions = definition.restrictions;
    const grants = objectFields(restrictions).gitGrants;
    if ((restrictions != null && !isObject(restrictions)) || (grants != null && (!Array.isArray(grants) || grants.length))) {
      reasons.add('restrictions.gitGrants');
    }
  }
  const hiddenReasons = !!protectedTask && reasons.size > 0;
  if (reusableWorkspace(definition, protectedTask) && workspaceReason) { reasons.add('workspace'); }
  if (definition.continuation != null) { reasons.add('continuation'); }
  return <fieldset className="bestie-task-fields"><legend>Independent runs</legend>
    <label><input type="checkbox" checked={value === true} disabled={malformed || (value !== true && reasons.size > 0)}
      onChange={event => change(event.target.checked)} />Allow independent future runs</label>
    <p>After verified local closure, a later run can proceed even if earlier external effects are unknown. Those effects may already have happened and could be duplicated. This does not retry the earlier run or permit overlapping runs.</p>
    {malformed && <p role="status">Set independentRuns to true or false (or omit it) in the task JSON.</p>}
    {reasons.size > 0 && <div role="status"><p>This draft is not eligible for independent runs:</p><ul>{[...reasons].map(reason => <li key={reason}>
      {(reason === 'workspace' ? workspaceReason : independentRunsReasons.get(reason)) ?? 'Eligibility could not be confirmed from this observation.'}
    </li>)}</ul>{hiddenReasons && <p>Change any hidden settings in trusted local configuration.</p>}</div>}
  </fieldset>;
}

function TaskRecoveryField({ value, change }: { value: unknown; change: (item: ObjectValue) => void }) {
  if (value !== undefined && !isObject(value)) {
    return <p role="status">Recovery must be an object. Fix it in the task JSON to use the recovery selector.</p>;
  }
  const recovery = objectFields(value);
  const policy = recovery.onUnconfirmedEffects;
  const supported = policy === undefined || policy === allowNextRun || policy === requireReconciliation;
  return <fieldset className="bestie-task-fields"><legend>Recovery</legend>
    <label>Unconfirmed external effects<select aria-label="Unconfirmed external effects"
      value={supported ? policy ?? allowNextRun : ''} onChange={event => change({ ...recovery, onUnconfirmedEffects: event.target.value })}>
      {!supported && <option value="" disabled>Unsupported value in task JSON</option>}
      <option value={allowNextRun}>Allow next run (default)</option>
      <option value={requireReconciliation}>Require reconciliation</option>
    </select></label>
    <p>After verified local cleanup, allowing the next run despite unconfirmed command effects can duplicate external effects, such as sending a message twice. Require reconciliation to retain the run's claims while those effects remain unconfirmed.</p>
  </fieldset>;
}

type BackgroundPreview = { values: string[]; warnings: string[]; suggestedCompactionModelRef?: string };
const strings = (value: unknown) => Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : [];

const modelProvider = (ref: string) => /^\$([A-Za-z0-9][A-Za-z0-9_.-]{0,127})\/[A-Za-z0-9][A-Za-z0-9_.:/@+~-]{0,191}$/.exec(ref)?.[1];

function BackgroundRoutes({ modelRef, routes, loading, explicitCompaction }: {
  modelRef: string; routes?: BackgroundPreview; loading: boolean; explicitCompaction: boolean;
}) {
  return <section aria-label="Automatic background routes">
    <p>Automatically granted background routes for {modelRef ? <code>{modelRef}</code> : 'the default model'}:</p>
    {explicitCompaction && <p>This preview shows automatic routes only, not the explicit compaction choice above.</p>}
    <div role="status">{loading ? 'Loading background routes…' : !routes ? 'Background route preview unavailable.'
      : routes.values.length ? <ul>{routes.values.map((route, i) => <li key={i}>{route}</li>)}</ul> : 'No automatic background routes granted.'}
      {!!routes?.warnings.length && <><p>Warnings:</p><ul>{routes.warnings.map((warning, i) => <li key={i}>{warning}</li>)}</ul></>}
    </div>
    <p>Background model calls share the task’s run budget.</p>
  </section>;
}

function useTaskCatalog(enabled: boolean, definition: ObjectValue, modelRef: string, refresh = '') {
  const policy = typeof definition.executionPolicy === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(definition.executionPolicy)
    ? definition.executionPolicy : '';
  const agent = typeof definition.agent === 'string' && /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(definition.agent) ? definition.agent : '';
  // Keep the picker's choices while typing a model ref, but never reuse the previous route preview.
  const scope = JSON.stringify([policy, agent, refresh]);
  const key = JSON.stringify([scope, modelRef]);
  const [catalog, setCatalog] = useState<{ scope: string; choices?: Record<string, string[]> }>();
  const [preview, setPreview] = useState<{ key: string; routes?: BackgroundPreview }>();
  useEffect(() => {
    setPreview(undefined);
    if (!enabled) { return; }
    const controller = new AbortController();
    const unavailable = () => {
      if (controller.signal.aborted) { return; }
      setCatalog(current => current?.scope === scope ? current : { scope });
      setPreview({ key });
    };
    void readTaskChoices(policy, agent, modelRef, controller.signal).then(view => {
      if (controller.signal.aborted) { return; }
      if (view.status !== 'available') { unavailable(); return; }
      const routes = view.rows.find(row => row.id === 'backgroundModels')?.fields;
      setCatalog({ scope, choices: Object.fromEntries(view.rows.filter(row => row.id !== 'backgroundModels' && Array.isArray(row.fields.values))
        .map(row => [row.id, strings(row.fields.values)])) });
      setPreview({ key, routes: routes && Array.isArray(routes.values) && Array.isArray(routes.warnings)
        ? { values: strings(routes.values), warnings: strings(routes.warnings),
          suggestedCompactionModelRef: typeof routes.suggestedCompactionModelRef === 'string' ? routes.suggestedCompactionModelRef.trim() : undefined } : undefined });
    }).catch(unavailable);
    return () => controller.abort();
  }, [enabled, key, scope, policy, agent, modelRef]);
  const current = catalog?.scope === scope ? catalog : undefined;
  const status: ChoiceStatus | undefined = !enabled ? undefined : !current ? 'loading' : !current.choices ? 'unavailable' : undefined;
  const currentPreview = enabled && preview?.key === key ? preview : undefined;
  return { choices: enabled ? current?.choices ?? {} : {}, status, backgroundRoutes: currentPreview?.routes, backgroundLoading: enabled && !currentPreview };
}

function readField(value: ObjectValue, id: string): unknown {
  return id.split('.').reduce<unknown>((parent, key) => objectFields(parent)[key], value);
}

function writeField(value: ObjectValue, id: string, next: unknown): ObjectValue {
  const [key, ...rest] = id.split('.');
  const result = { ...value };
  if (rest.length) {
    const child = writeField(objectFields(result[key]), rest.join('.'), next);
    if (Object.keys(child).length) { result[key] = child; }
    else { delete result[key]; }
  } else if (next === undefined) { delete result[key]; }
  else { result[key] = next; }
  return result;
}

function StructuredField({ field, value, change, suggestions, status }: {
  field: FieldSpec; value: unknown; change: (item: unknown) => void; suggestions?: string[]; status?: ChoiceStatus;
}) {
  const text = typeof value === 'string' ? value : '';
  const help = field.help && <small>{field.help}</small>;
  switch (field.type) {
    case FieldType.TIMEZONE: return <TimezoneChooser label={field.label} value={text} help={field.help} change={change} />;
    case FieldType.BOOLEAN: return <label><input type="checkbox" aria-label={field.label} checked={value === true}
      onChange={event => change(event.target.checked)} />{field.label}{help}</label>;
    case FieldType.TEXT_LIST: return <ReferenceMultiPicker label={field.label} value={value} change={change} suggestions={suggestions} status={status} />;
    case FieldType.CHOICE_LIST: {
      const selected: unknown[] = Array.isArray(value) ? value : [];
      return <fieldset><legend>{field.label}</legend>{field.options?.map(option => <label key={option}>
        <input type="checkbox" checked={selected.includes(option)} onChange={event => change(event.target.checked ? [...selected, option]
          : selected.filter(item => item !== option))} />{option}</label>)}</fieldset>;
    }
    case FieldType.CHOICE: return <label>{field.label}<select aria-label={field.label} value={text} onChange={event => change(event.target.value)}>
      <option value="">Select {field.label.toLowerCase()}</option>{field.options?.map(option => <option key={option}>{option}</option>)}
    </select>{help}</label>;
    case FieldType.MULTILINE: return <label>{field.label}<textarea className="bestie-management-prompt" aria-label={field.label} value={text}
      onChange={event => change(event.target.value)} />{help}</label>;
    case FieldType.TEXT: return <><ReferencePicker label={field.label} value={text} suggestions={suggestions} status={status} change={change} />{help}</>;
    default: throw new Error(`Unknown Bestie field type: ${field.type}`);
  }
}

function JsonSection({ name, value, update }: { name: string; value: unknown; update: (value: ObjectValue) => void }) {
  const [draft, setDraft] = useState<string>();
  const [error, setError] = useState('');
  return <details><summary>{name}</summary><label>{name} JSON<textarea aria-label={`${name} JSON`} value={draft ?? JSON.stringify(value ?? {}, null, 2)} onChange={event => {
    setDraft(event.target.value);
    try { const parsed = objectInput(event.target.value); update(parsed); setError(''); event.target.setCustomValidity(''); setDraft(undefined); }
    catch { setError('Invalid object. This section is not applied to the draft until valid.'); event.target.setCustomValidity('Valid JSON object required'); }
  }} /></label>{error && <p role="alert">{error}</p>}</details>;
}
