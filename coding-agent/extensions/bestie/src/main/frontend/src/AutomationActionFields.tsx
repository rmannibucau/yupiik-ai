import specs from '../../resources/META-INF/bestie/form-spec.json';
import { AutomationInputFields } from './AutomationInputFields';
import { ReferenceMultiPicker, ReferencePicker } from './ReferencePicker';

export type AutomationTaskChoice = { id: string; fields: { inputs?: unknown } & Record<string, unknown> };
type Fields = Record<string, unknown>;
type Variant = '' | 'task' | 'inline' | 'reminder' | 'learn';
type ChoiceStatus = 'loading' | 'unavailable';
const taskField = specs.automations.fields.find(field => field.id === 'action.task')!;
const inlineChoiceKeys: Partial<Record<string, string>> = {
  project: 'project', executionPolicy: 'executionPolicy', agent: 'agent', modelRef: 'modelRef',
  skills: 'knowledge.references.skill', instructions: 'knowledge.references.instruction', conflicts: 'conflicts',
};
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

export function AutomationActionFields({ value, change, tasks, choices, choiceStatus, taskChoiceStatus, invalidate, jsonRevision, createTask }: {
  value: unknown; change: (action: Fields) => void; tasks?: readonly AutomationTaskChoice[];
  choices?: Record<string, string[]>; choiceStatus?: ChoiceStatus; taskChoiceStatus?: ChoiceStatus;
  invalidate: () => void; jsonRevision?: number; createTask?: (select: (id: string) => void, trigger: HTMLButtonElement) => void;
}) {
  const action = value === undefined ? {} : value;
  if (!isObject(action) || hasUnsafeAutomationNumber(action)) { return unsupported; }
  const variant = actionVariant(action);
  if (variant === undefined) { return unsupported; }
  const task = typeof action.task === 'string' ? action.task : '';
  const activeTasks = tasks?.filter(row => row.fields.status !== 'removed-by-overlay');
  const selected = activeTasks?.find(row => row.id === task);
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
      {editableTask ? <ReferencePicker label={taskField.label} value={task} change={changeTask}
        suggestions={activeTasks?.map(row => row.id)} status={taskChoiceStatus} />
        : <p>The existing task identity is not a string. Edit it in Advanced automation fields.</p>}
      {editableTask && createTask && <button type="button" onClick={event => createTask(changeTask, event.currentTarget)}>Create saved task</button>}
      {editableTask && <AutomationInputFields key={`${jsonRevision ?? 0}/${task}`} value={action.inputs}
        declarations={selected ? selected.fields.inputs ?? {} : undefined}
        change={inputs => change(set({ ...action, type: 'agent-task' }, 'inputs', inputs))} invalidate={invalidate} />}
    </>}
    {variant === 'inline' && <>
      <p>Inline task fields are stored directly in the action. Use Advanced automation fields for additional settings.</p>
      <div className="bestie-form-fields">{specs.automations.inlineActionFields.map(field => {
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
        const value = action[field.id];
        const change = (item: string | string[] | undefined) => changeInline(field.id, item);
        const choiceKey = inlineChoiceKeys[field.id];
        const suggestions = choiceKey === undefined ? undefined : choices?.[choiceKey];
        if (field.type === 'TEXT_LIST') {
          return <ReferenceMultiPicker key={`${jsonRevision ?? 0}/${field.id}`} label={field.label} value={value}
            change={change} suggestions={suggestions} status={choiceStatus} />;
        }
        if (choiceKey !== undefined && (value == null || typeof value === 'string')) {
          return <ReferencePicker key={field.id} label={field.label} value={value ?? ''}
            change={item => change(item || undefined)} suggestions={suggestions} status={choiceStatus} />;
        }
        return <ActionText key={field.id} field={field} value={value} change={change} />;
      })}</div>
    </>}
  </fieldset>;
}

function ActionText({ field, value, change }: {
  field: { label: string; type: string; options?: string[] }; value: unknown; change: (value: string | undefined) => void;
}) {
  if (value != null && typeof value !== 'string') {
    return <p>{field.label}: use Advanced automation fields to edit this value.</p>;
  }
  const text = value ?? '';
  if (field.type === 'CHOICE') {
    return <label>{field.label}<select aria-label={field.label} value={text} onChange={event => change(event.target.value || undefined)}>
      <option value="">Not set</option>
      {text && !field.options?.includes(text) && <option value={text} disabled>{text} (unavailable)</option>}
      {field.options?.map(option => <option key={option}>{option}</option>)}
    </select></label>;
  }
  return <label>{field.label}{field.type === 'MULTILINE'
    ? <textarea aria-label={field.label} value={text} onChange={event => change(event.target.value)} />
    : <input aria-label={field.label} value={text} onChange={event => change(event.target.value || undefined)} />}</label>;
}
