import { useId, useState } from 'react';
import specs from '../../resources/META-INF/bestie/form-spec.json';
import { AutomationInputFields } from './AutomationInputFields';

export type AutomationTaskChoice = { id: string; fields: { inputs?: unknown } & Record<string, unknown> };
type Fields = Record<string, unknown>;
type Variant = '' | 'task' | 'inline' | 'reminder' | 'learn';
const taskField = specs.automations.fields.find(field => field.id === 'action.task')!;
const inlineKeys = new Set([
  ...specs.automations.inlineActionFields.map(field => field.id.split('.')[0]),
  'fallbackModelRefs', 'restrictions', 'knowledge', 'limits', 'continuation', 'reports', 'delivery',
]);
const actionKeys = new Set(['type', 'task', 'inputs', 'text', ...inlineKeys]);
const isObject = (value: unknown): value is Fields => !!value && typeof value === 'object' && !Array.isArray(value);
const unsupported = <p>This action is not supported by the structured editor. Use Advanced automation fields to preserve and edit its JSON.</p>;
const set = (fields: Fields, key: string, value: unknown): Fields => {
  if (value !== undefined) { return { ...fields, [key]: value }; }
  const result = { ...fields };
  delete result[key];
  return result;
};

/** Do not round numbers when a structured edit serializes the shared JSON draft. */
export const hasUnsafeAutomationNumber = (value: unknown): boolean => typeof value === 'number'
  ? !Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value))
  : !!value && typeof value === 'object' && Object.values(value).some(hasUnsafeAutomationNumber);

function actionVariant(action: Fields): Variant | undefined {
  const { type, task, text, inputs } = action;
  const inline = [...inlineKeys].some(key => action[key] != null);
  if (Object.keys(action).some(key => !actionKeys.has(key))) { return undefined; }
  if (type === 'learn' || type === 'reminder') {
    return task != null || inputs != null || inline || (type === 'learn' && text != null) ? undefined : type;
  }
  if ((type != null && type !== 'agent-task') || text != null || (inline && (task != null || inputs != null))) { return undefined; }
  if (inline) { return 'inline'; }
  return type === 'agent-task' || task != null || inputs != null ? 'task' : '';
}

export function AutomationActionFields({ value, change, tasks, invalidate, jsonRevision, createTask }: {
  value: unknown; change: (action: Fields) => void; tasks?: readonly AutomationTaskChoice[];
  invalidate: () => void; jsonRevision?: number; createTask?: (select: (id: string) => void) => void;
}) {
  const listId = useId();
  const action = value === undefined ? {} : value;
  if (!isObject(action) || hasUnsafeAutomationNumber(action)) { return unsupported; }
  const variant = actionVariant(action);
  if (variant === undefined) { return unsupported; }
  const task = typeof action.task === 'string' ? action.task : '';
  const activeTasks = tasks?.filter(row => row.fields.status !== 'removed-by-overlay');
  const selected = activeTasks?.find(row => row.id === task);
  const suggestions = [...new Set(activeTasks?.map(row => row.id))];
  const changeTask = (id: string) => change({ ...action, type: 'agent-task', task: id });
  const changeInline = (key: string, value: unknown) => {
    const updated = set({ ...action, type: 'agent-task' }, key, value);
    change([...inlineKeys].some(item => updated[item] != null) ? updated : { ...updated, prompt: '' });
  };
  const editableTask = action.task == null || typeof action.task === 'string';
  return <fieldset><legend>Automation action</legend>
    <label>Action kind<select aria-label="Action kind" value={variant} onChange={event => {
      const next = event.target.value;
      if (next === 'task') { change({ type: 'agent-task' }); }
      if (next === 'inline') { change({ type: 'agent-task', prompt: '' }); }
      if (next === 'learn' || next === 'reminder') { change({ type: next }); }
    }}>
      <option value="" disabled>Select action kind</option>
      {specs.automations.actionVariants.map(option => <option key={option.id} value={option.id}>{option.label}</option>)}
    </select></label>
    {variant && <small>Changing the action kind replaces the current action fields.</small>}
    {variant === 'learn' && <p>Uses the configured learning behavior. There are no action parameters.</p>}
    {variant === 'reminder' && <ActionText field={specs.automations.reminderText} value={action.text}
      change={text => change({ ...action, text })} />}
    {variant === 'task' && <>
      {editableTask ? <label>{taskField.label}<input aria-label={taskField.label} list={suggestions.length ? listId : undefined}
        value={task} onChange={event => changeTask(event.target.value)} /></label>
        : <p>The existing task identity is not a string. Edit it in Advanced automation fields.</p>}
      {editableTask && createTask && <button type="button" onClick={() => createTask(changeTask)}>Create saved task</button>}
      {suggestions.length > 0 && <datalist id={listId}>{suggestions.map(id => <option key={id} value={id} />)}</datalist>}
      {tasks && task && !selected && <small>Not in the current task choices; this reference has been kept.</small>}
      {editableTask && <AutomationInputFields key={`${jsonRevision ?? 0}/${task}`} value={action.inputs}
        declarations={selected ? selected.fields.inputs ?? {} : undefined}
        change={inputs => change(set({ ...action, type: 'agent-task' }, 'inputs', inputs))} invalidate={invalidate} />}
    </>}
    {variant === 'inline' && <>
      <p>Inline task fields are stored directly in the action. Use Advanced automation fields for additional settings.</p>
      <div className="bestie-management-fields">{specs.automations.inlineActionFields.map(field => {
        if (field.id === 'workspace.path') {
          if (action.workspace != null && !isObject(action.workspace)) {
            return <p key={field.id}>{field.label}: use Advanced automation fields to edit this value.</p>;
          }
          const workspace = action.workspace ?? {};
          return <ActionText key={field.id} field={field} value={workspace.path} change={item => {
            const next = set(workspace, 'path', item);
            changeInline('workspace', Object.keys(next).length ? next : undefined);
          }} />;
        }
        return <ActionText key={field.id} field={field} value={action[field.id]}
          change={item => changeInline(field.id, item)} />;
      })}</div>
    </>}
  </fieldset>;
}

function ActionText({ field, value, change }: {
  field: { label: string; type: string; options?: string[] }; value: unknown; change: (value: string | string[] | undefined) => void;
}) {
  const [lines, setLines] = useState<{ raw: string; normalized: string }>();
  const list = field.type === 'TEXT_LIST';
  if (value != null && (list ? !Array.isArray(value) || !value.every(item => typeof item === 'string' && item && !/[\r\n]/.test(item))
    : typeof value !== 'string')) {
    return <p>{field.label}: use Advanced automation fields to edit this value.</p>;
  }
  const text = Array.isArray(value) ? value.join('\n') : typeof value === 'string' ? value : '';
  if (field.type === 'CHOICE') {
    return <label>{field.label}<select aria-label={field.label} value={text} onChange={event => change(event.target.value || undefined)}>
      <option value="">Not set</option>
      {text && !field.options?.includes(text) && <option value={text} disabled>{text} (unavailable)</option>}
      {field.options?.map(option => <option key={option}>{option}</option>)}
    </select></label>;
  }
  if (list) {
    return <label>{field.label} (one per line)<textarea aria-label={field.label} value={lines?.normalized === text ? lines.raw : text}
      onBlur={() => setLines(undefined)} onChange={event => {
        const raw = event.target.value;
        const items = raw.split('\n').filter(Boolean);
        setLines({ raw, normalized: items.join('\n') });
        change(items.length ? items : undefined);
      }} /></label>;
  }
  return <label>{field.label}{field.type === 'MULTILINE'
    ? <textarea aria-label={field.label} value={text} onChange={event => change(event.target.value)} />
    : <input aria-label={field.label} value={text} onChange={event => change(event.target.value || undefined)} />}</label>;
}
