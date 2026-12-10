import { useEffect, useId, useState } from 'react';
import { read, readTaskChoices, type Page, type Row } from './management';
import { KnowledgeForm } from './KnowledgeForm';
import { TaskDetailFields } from './TaskDetailFields';
import { AutomationScheduleField, changeAutomationTrigger } from './AutomationScheduleField';
import { AutomationActionFields, hasUnsafeAutomationNumber } from './AutomationActionFields';
import { TimezoneChooser } from './TimezoneChooser';
import { RunInputForm } from './RunInputForm';
import { definitionLabels, type DefinitionKind } from './ConfigurationDefinitions';
import specs from '../../resources/META-INF/bestie/form-spec.json';

enum FieldType { TEXT = 'TEXT', MULTILINE = 'MULTILINE', CHOICE = 'CHOICE', BOOLEAN = 'BOOLEAN', TEXT_LIST = 'TEXT_LIST', CHOICE_LIST = 'CHOICE_LIST', TIMEZONE = 'TIMEZONE' }
type FieldSpec = {
  id: string; label: string; type: string;
  options?: string[]; when?: string[]; help?: string; choiceKey?: string;
};
const taskFields: FieldSpec[] = specs.tasks.fields;
const automationFields: FieldSpec[] = specs.automations.fields;
const settingsFields: FieldSpec[] = specs.settings.fields;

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
export type CreateFromPicker = (kind: PickerKind, select: (id: string) => void) => void;

/** Structured fields and advanced JSON share one draft; never reconstruct an effective redacted document. */
export function ManagementForm({ page, action, text, setText, rowFields, discoverChoices = false, createFromPicker, choiceRefresh }: {
  page: Page; action: string; text: string; setText: (value: string) => void; rowFields?: Record<string, unknown>; discoverChoices?: boolean;
  createFromPicker?: CreateFromPicker; choiceRefresh?: string;
}) {
  let parsed: ObjectValue | undefined;
  try { parsed = objectInput(text); } catch { /* Leave invalid JSON editable without rebuilding the draft. */ }
  const envelope = parsed ?? {};
  const definition = isObject(envelope.definition) ? envelope.definition : {};
  const definitionEditor = action === 'SAVE' && (page === 'tasks' || page === 'automations');
  const structured = !!parsed && !hasUnsafeAutomationNumber(parsed) && (parsed.definition === undefined || isObject(parsed.definition));
  const choicePage = !discoverChoices ? undefined : definitionEditor ? (page === 'tasks' ? 'task-choices' : 'tasks')
    : page === 'knowledge' && ['REMEMBER', 'IMPORT', 'ACCEPT', 'REJECT'].includes(action) ? 'task-choices' : undefined;
  const policy = choicePage === 'task-choices' && typeof definition.executionPolicy === 'string'
    && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(definition.executionPolicy) ? definition.executionPolicy : '';
  const agent = choicePage === 'task-choices' && typeof definition.agent === 'string'
    && /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(definition.agent) ? definition.agent : '';
  const choiceKey = choicePage ? `${choicePage}/${policy}/${agent}/${choiceRefresh ?? ''}` : '';
  const [discovery, setDiscovery] = useState<{ key: string; values: Record<string, string[]>; status: string; tasks?: Row[]; canCreateTask?: boolean }>();
  const [jsonRevision, setJsonRevision] = useState(0);
  useEffect(() => {
    if (!choicePage) { return; }
    const controller = new AbortController();
    const observation = choicePage === 'task-choices' ? readTaskChoices(policy, agent, controller.signal)
      : read(choicePage, '', controller.signal);
    void observation.then(view => {
      if (controller.signal.aborted) { return; }
      const values = choicePage === 'tasks' ? { 'action.task': view.rows.map(row => row.id) }
        : Object.fromEntries(view.rows.filter(row => Array.isArray(row.fields.values))
          .map(row => [row.id, (row.fields.values as unknown[]).filter((value): value is string => typeof value === 'string')]));
      setDiscovery({ key: choiceKey, values: view.status === 'available' ? values : {}, status: view.status,
        tasks: choicePage === 'tasks' && view.status === 'available' ? view.rows : undefined,
        canCreateTask: choicePage === 'tasks' && view.status === 'available' && view.actions.some(item => item.id === 'SAVE' && item.input && !item.paid) });
    }).catch(() => {
      if (!controller.signal.aborted) { setDiscovery({ key: choiceKey, values: {}, status: 'unavailable or denied' }); }
    });
    return () => controller.abort();
  }, [choiceKey, choicePage, policy, agent]);
  if (action === 'RUN') { return <RunInputForm text={text} setText={setText} draft={parsed} declarations={rowFields?.inputs} />; }
  const choices = discovery?.key === choiceKey && discovery.status === 'available' ? discovery.values : {};
  const update = (key: string, value: unknown) => setText(JSON.stringify({ ...envelope, definition: { ...definition, [key]: value } }, null, 2));
  const trigger = objectFields(definition.trigger);
  const taskField = (field: FieldSpec) => {
    const change = (value: unknown) => setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, value === '' ? undefined : value) }, null, 2));
    const kind = field.id;
    return <div key={kind}><StructuredField field={field} value={readField(definition, kind)} suggestions={choices[field.choiceKey ?? kind]} change={change} />
      {createFromPicker && (kind === 'agent' || kind === 'project' || kind === 'executionPolicy') &&
        <button type="button" onClick={() => createFromPicker(kind, change)}>Create {pickerLabel(kind)}</button>}</div>;
  };
  const overlay = objectFields(envelope.overlay);
  const bestie = objectFields(overlay.bestie);
  const editableOverlay = isObject(envelope.overlay) && (overlay.bestie === undefined || isObject(overlay.bestie));
  const settingsEditor = action === 'SAVE' && page === 'settings';
  return <>
    {page === 'knowledge' && parsed && <KnowledgeForm action={action} value={parsed} choices={choices} change={value => setText(JSON.stringify(value, null, 2))} />}
    {choicePage && (discovery?.key !== choiceKey || discovery.status !== 'available') && <p role="status">{discovery?.key === choiceKey
      ? 'Configured choices are unavailable or denied. Enter an exact reference if you know it.' : 'Loading configured choices...'}</p>}
    {structured && definitionEditor && page === 'tasks' && <fieldset><legend>{specs.tasks.title}</legend>
      <div className="bestie-management-fields">{taskFields.filter(field => field.type !== FieldType.MULTILINE).map(taskField)}</div>
      {taskFields.filter(field => field.type === FieldType.MULTILINE).map(taskField)}
      <p>An omitted workspace uses the task-specific Bestie workspace. Reusable folders are never automatically cleaned. Policy, sandbox qualification, credential visibility and enforced limits remain server-owned; no audit/no-write guarantee is inferred from a prompt or mode.</p>
      <TaskDetailFields definition={definition} change={update} choices={choices} invalidate={() => setText(text)}
        createDataPolicy={createFromPicker && (select => createFromPicker('dataPolicy', select))} />
      <details><summary>Advanced task JSON sections</summary>
        <p>Use these section editors or the complete definition JSON for fields not supported by the form. All editors share the same draft.</p>
        {['inputs', 'restrictions', 'knowledge', 'limits', 'continuation', 'reports', 'delivery'].map(key => <JsonSection key={key} name={key} value={definition[key]} update={value => update(key, value)} />)}
      </details>
    </fieldset>}
    {structured && definitionEditor && page === 'automations' && <fieldset><legend>{specs.automations.title}</legend>
      <div className="bestie-management-fields">
      {automationFields.filter(field => !field.id.startsWith('action.') && (!field.when || field.when.includes(String(trigger.type)))).map(field => {
        const change = (value: unknown) => {
          if (field.id === 'trigger.type') { update('trigger', changeAutomationTrigger(trigger, String(value))); }
          else if (field.id === 'trigger.weekdays' && Array.isArray(value) && !value.length) {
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
        tasks={discovery?.key === choiceKey ? discovery.tasks : undefined} jsonRevision={jsonRevision}
        invalidate={() => setText(text)} createTask={createFromPicker && discovery?.key === choiceKey && discovery.canCreateTask
          ? select => createFromPicker('savedTask', select) : undefined} />
      {trigger.type === 'daily' && <p>Leave weekdays unselected for every day.</p>}
      {trigger.type === 'cron' && <p>Restricted day-of-month and day-of-week use OR, not AND. Occurrences, DST and catch-up require a connected server preview; this form does not invent them.</p>}
      <p>Pausing or removing a schedule affects future occurrences, not existing waiting runs. Cancel those separately in Runs.</p>
      <details><summary>Advanced automation fields</summary>
        {['action', 'delivery'].map(key => <JsonSection key={key} name={key} value={definition[key]} update={value => update(key, value)} />)}
      </details>
    </fieldset>}
    {page === 'settings' && <p>Import a complete partial overlay as {'{ "overlay": {...} }'}. This replaces the overlay, not the inherited base. Redacted effective settings cannot be submitted. Existing runtime/session remains unchanged; no service is activated.</p>}
    {settingsEditor && editableOverlay && <fieldset><legend>{specs.settings.title}</legend>
      <p>Blank fields inherit their values. Review the complete overlay before saving.</p>
      <div className="bestie-management-fields">{settingsFields.filter(field => {
        const [section] = field.id.split('.');
        return bestie[section] === undefined || isObject(bestie[section]);
      }).map(field => <StructuredField key={field.id} field={field} value={readField(bestie, field.id)} change={value => {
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
    {action === 'RECONCILE' && <p>Supply the exact evidence required by the connected owner. A browser assertion is not proof of worker termination or remote-effect certainty.</p>}
    {definitionEditor || page === 'knowledge' ? <details open={!structured || undefined}><summary>{definitionEditor ? 'Complete definition JSON' : 'Advanced JSON'}</summary>
      {!structured && <p role="alert">Restore a valid JSON object with a definition object to use structured fields.</p>}
      <label>JSON input<textarea aria-label="JSON input" value={text} onChange={event => { setJsonRevision(revision => revision + 1); setText(event.target.value); }} /></label>
    </details> : <label>{page === 'settings' ? 'Overlay JSON input' : 'JSON input'}<textarea aria-label="JSON input" value={text} onChange={event => setText(event.target.value)} /></label>}
  </>;
}

const objectFields = (value: unknown) => isObject(value) ? value : {};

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

function StructuredField({ field, value, change, suggestions }: { field: FieldSpec; value: unknown; change: (item: unknown) => void; suggestions?: string[] }) {
  const listId = useId();
  const text = typeof value === 'string' ? value : '';
  const help = field.help && <small>{field.help}</small>;
  switch (field.type) {
    case FieldType.TIMEZONE: return <TimezoneChooser label={field.label} value={text} help={field.help} change={change} />;
    case FieldType.BOOLEAN: return <label><input type="checkbox" aria-label={field.label} checked={value === true}
      onChange={event => change(event.target.checked)} />{field.label}{help}</label>;
    case FieldType.TEXT_LIST: return <CommaList label={field.label} value={value} change={change} />;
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
    case FieldType.TEXT: return <label>{field.label}<input aria-label={field.label} value={text} list={suggestions?.length ? listId : undefined}
      onChange={event => change(event.target.value)} />
      {suggestions?.length ? <datalist id={listId}>{suggestions.map(option => <option key={option} value={option} />)}</datalist> : undefined}
      {suggestions && (text && !suggestions.includes(text) ? <small>Not in the current choices; this value has been kept.</small>
        : suggestions.length === 0 && <small>No configured choices in this observation.</small>)}{help}</label>;
    default: throw new Error(`Unknown Bestie field type: ${field.type}`);
  }
}

function CommaList({ label, value, change }: { label: string; value: unknown; change: (value: string[]) => void }) {
  const [draft, setDraft] = useState<string>();
  return <label>{label} (comma separated)<input aria-label={label} value={draft ?? (Array.isArray(value) ? value.join(', ') : '')}
    onChange={event => {
      setDraft(event.target.value);
      change(event.target.value.split(',').map(part => part.trim()).filter(Boolean));
    }} onBlur={() => setDraft(undefined)} /></label>;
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
