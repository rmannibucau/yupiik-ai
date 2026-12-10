import { useState } from 'react';
import type { Page } from './management';
import { KnowledgeForm } from './KnowledgeForm';
import { TaskEnvironmentFields } from './TaskEnvironmentFields';
import { CustomToolFields } from './CustomToolFields';
import specs from '../../resources/META-INF/bestie/form-spec.json';

enum FieldType { TEXT = 'TEXT', MULTILINE = 'MULTILINE', CHOICE = 'CHOICE', BOOLEAN = 'BOOLEAN', TEXT_LIST = 'TEXT_LIST', CHOICE_LIST = 'CHOICE_LIST' }
type FieldSpec = {
  id: string; label: string; type: string;
  options?: string[]; when?: string[]; help?: string;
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

/** Structured fields and advanced JSON share one draft; never reconstruct an effective redacted document. */
export function ManagementForm({ page, action, text, setText }: {
  page: Page; action: string; text: string; setText: (value: string) => void;
}) {
  let parsed: ObjectValue | undefined;
  try { parsed = objectInput(text); } catch { /* Leave invalid JSON editable without rebuilding the draft. */ }
  const envelope = parsed ?? {};
  const definition = isObject(envelope.definition) ? envelope.definition : {};
  const definitionEditor = action === 'SAVE' && (page === 'tasks' || page === 'automations');
  const structured = !!parsed && (parsed.definition === undefined || isObject(parsed.definition));
  const update = (key: string, value: unknown) => setText(JSON.stringify({ ...envelope, definition: { ...definition, [key]: value } }, null, 2));
  const trigger = objectFields(definition.trigger);
  const taskField = (field: FieldSpec) => <StructuredField key={field.id} field={field} value={readField(definition, field.id)}
    change={value => setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, value) }, null, 2))} />;
  const overlay = objectFields(envelope.overlay);
  const bestie = objectFields(overlay.bestie);
  const editableOverlay = isObject(envelope.overlay) && (overlay.bestie === undefined || isObject(overlay.bestie));
  const settingsEditor = action === 'SAVE' && page === 'settings';
  return <>
    {page === 'knowledge' && <KnowledgeForm action={action} value={envelope} change={value => setText(JSON.stringify(value, null, 2))} />}
    {structured && definitionEditor && page === 'tasks' && <fieldset><legend>{specs.tasks.title}</legend>
      <div className="bestie-management-fields">{taskFields.filter(field => field.type !== FieldType.MULTILINE).map(taskField)}</div>
      {taskFields.filter(field => field.type === FieldType.MULTILINE).map(taskField)}
      <p>An omitted workspace uses the task-specific Bestie workspace. Reusable folders are never automatically cleaned. Policy, sandbox qualification, credential visibility and enforced limits remain server-owned; no audit/no-write guarantee is inferred from a prompt or mode.</p>
      <details><summary>Advanced task fields and policy references</summary>
      <p>Use the complete definition JSON for fields not shown here, including instruction references, fallback models and conflicts. This form does not grant authority or budgets.</p>
      <TaskEnvironmentFields value={(definition.restrictions as ObjectValue | undefined)?.environment} change={environment => update('restrictions', { ...(definition.restrictions as ObjectValue | undefined), environment })} />
      {['inputs', 'restrictions', 'knowledge', 'limits', 'continuation', 'reports', 'delivery'].map(key => <JsonSection key={key} name={key} value={definition[key]} update={value => update(key, value)} />)}
      <CustomToolFields key={String(definition.executionPolicy ?? '')} policy={definition.executionPolicy} value={(definition.restrictions as ObjectValue | undefined)?.tools} change={tools => update('restrictions', { ...(definition.restrictions as ObjectValue | undefined), tools })} />
      </details>
    </fieldset>}
    {structured && definitionEditor && page === 'automations' && <fieldset><legend>{specs.automations.title}</legend>
      <div className="bestie-management-fields">
      {automationFields.filter(field => (!field.when || field.when.includes(String(trigger.type)))
        && (field.id !== 'action.task' || canEditTaskReference(definition.action))).map(field => <StructuredField key={field.id}
        field={field} value={readField(definition, field.id)} change={value => {
          if (field.id === 'trigger.type') { update('trigger', changedTrigger(trigger, String(value))); }
          else if (field.id === 'action.task') { update('action', { ...objectFields(definition.action), type: 'agent-task', task: value }); }
          else { setText(JSON.stringify({ ...envelope, definition: writeField(definition, field.id, value) }, null, 2)); }
        }} />)}
      </div>
      {!canEditTaskReference(definition.action) && <p>This action is not a simple task reference. Edit it in the complete definition JSON to preserve its fields.</p>}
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
    {action === 'RUN' && <p>Typed task inputs use {'{ "values": { "inputName": { "type": "string", "stringValue": "value" } } }'}. Admission is not execution or delivery. No audit guarantee is added by this action.</p>}
    {action === 'RECONCILE' && <p>Supply the exact evidence required by the connected owner. A browser assertion is not proof of worker termination or remote-effect certainty.</p>}
    {definitionEditor ? <details open={!structured || undefined}><summary>Complete definition JSON</summary>
      {!structured && <p role="alert">Restore a valid JSON object with a definition object to use structured fields.</p>}
      <label>JSON input<textarea aria-label="JSON input" value={text} onChange={event => setText(event.target.value)} /></label>
    </details> : <label>{page === 'settings' ? 'Overlay JSON input' : 'JSON input'}<textarea aria-label="JSON input" value={text} onChange={event => setText(event.target.value)} /></label>}
  </>;
}

const objectFields = (value: unknown) => isObject(value) ? value : {};

function canEditTaskReference(value: unknown): boolean {
  return value === undefined || (isObject(value) && (value.type === undefined || value.type === 'agent-task')
    && Object.keys(value).every(key => ['type', 'task', 'inputs'].includes(key)));
}

function changedTrigger(trigger: ObjectValue, type: string): ObjectValue {
  const obsolete = automationFields.filter(field => field.when?.includes(String(trigger.type)) && !field.when.includes(type))
    .map(field => field.id.substring('trigger.'.length));
  return { ...Object.fromEntries(Object.entries(trigger).filter(([key]) => !obsolete.includes(key))), type };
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

function StructuredField({ field, value, change }: { field: FieldSpec; value: unknown; change: (item: unknown) => void }) {
  const text = typeof value === 'string' ? value : '';
  const help = field.help && <small>{field.help}</small>;
  switch (field.type) {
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
    case FieldType.TEXT: return <label>{field.label}<input aria-label={field.label} value={text} onChange={event => change(event.target.value)} />{help}</label>;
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
