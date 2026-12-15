import { useState } from 'react';
import type { ConfigurationLayer, GuidedConfigurationDraft, GuidedEdit, GuidedField, GuidedValue } from './configuration';
import { GuidedLearningSetup, GuidedProviderSetup } from './GuidedSetup';

export const samePath = (a: string[], b: string[]) => a.length === b.length && a.every((part, i) => part === b[i]);
const keyOf = (path: string[]) => JSON.stringify(path);

export function guidedDisplay(field: GuidedField, value?: GuidedValue) {
  if (!value || value.state === 'unset') { return 'Use the default'; }
  if (value.state !== 'value') { return 'Custom setting'; }
  if (value.value === '9223372036854775807' && ['maxInputTokens', 'maxDailyInputTokens', 'maxDailyOutputTokens'].includes(field.path.at(-1) ?? '')) {
    return 'No verified token cap';
  }
  return field.choices.find(choice => choice.value === value.value)?.label ?? String(value.value);
}

export function LearningDiagnostic({ learning }: { learning: GuidedConfigurationDraft['learning'] }) {
  const reason = learning.reason;
  let next = 'Check the AI provider, model, and spending choices for learning.';
  if (reason === 'disabled') { next = 'Learning is off. Turn it on below if you want to set it up.'; }
  else if (reason === 'publication-off') { next = 'Choose what to do with suggestions. Review first is a good starting point.'; }
  else if (reason.includes('exact configured provider') || reason.includes('literal-model')) { next = 'Choose an AI provider and model for learning.'; }
  else if (reason.includes('monetary') || reason.includes('price') || reason.includes('cost budget')) { next = 'Check the spending settings for this provider. If you skip Bestie spending checks, the provider can still charge you.'; }
  else if (reason.includes('endpoint') || reason.includes('timeout')) { next = "Check the provider's web address and connection settings, or choose another provider."; }
  else if (reason.includes('limits') || reason.includes('ceilings')) { next = 'Check the limits under More learning settings.'; }
  return <div className="bestie-setup-note">
    <p><strong>{learning.eligible ? 'Learning settings pass the check' : next}</strong></p>
    <p>{learning.eligible && reason.includes('UNQUALIFIED') && 'These settings do not guarantee a token or billing cap at your provider. '}
      Saving these settings does not give permission, read files, or run learning. Permission is a separate step.</p>
    {!learning.eligible && reason !== 'disabled' && <details><summary>Technical details</summary><p>{reason}</p></details>}
  </div>;
}

function Field({ field, layer, edit, onStage, onDiscard }: {
  field: GuidedField; layer: ConfigurationLayer; edit?: GuidedEdit; onStage: (edit: GuidedEdit) => void; onDiscard: () => void;
}) {
  const stored = field[layer];
  const local: GuidedValue = edit?.op === 'unset' ? { state: 'unset' } : edit?.op === 'set' ? { state: 'value', value: edit.value } : stored;
  const index = local.state === 'value' ? field.choices.findIndex(choice => choice.value === local.value) : -1;
  const [input, setInput] = useState(local.state === 'value' ? String(local.value) : '');
  const disabled = (layer === 'base' ? field.baseEditable : field.overlayEditable) === false;
  const cost = field.path[1] === 'providerOverrides';
  const draftInput = input.trim();
  const valid = field.kind === 'integer' ? /^(0|[1-9][0-9]{0,18})$/.test(draftInput)
    && (!field.min || BigInt(draftInput) >= BigInt(field.min)) && (!field.max || BigInt(draftInput) <= BigInt(field.max)) : !!draftInput;
  return <div>
    {field.kind && field.kind !== 'choice' ? <>
      <label>{field.label}<input disabled={disabled} value={input} onChange={event => setInput(event.target.value)}
        inputMode={field.kind === 'integer' ? 'numeric' : field.kind === 'decimal' ? 'decimal' : 'text'} /></label>
      <button type="button" disabled={disabled || !valid} onClick={() => onStage({ layer, path: field.path, op: 'set', value: draftInput })}>Add {field.label} to changes</button>
      <button type="button" disabled={disabled || local.state === 'unset'} onClick={() => {
        setInput(''); onStage({ layer, path: field.path, op: 'unset' });
      }}>Inherit {field.label}</button>
    </> : <label>{field.label}<select disabled={disabled} value={index >= 0 ? `choice-${index}` : local.state === 'unset' ? 'unset' : 'opaque'}
      onChange={event => {
        const selected = event.target.value;
        if (selected === 'unset') { onStage({ layer, path: field.path, op: 'unset' }); }
        else if (selected.startsWith('choice-')) {
          const choice = field.choices[Number(selected.substring(7))];
          if (choice) { onStage({ layer, path: field.path, op: 'set', value: choice.value }); }
        }
      }}>
      <option value="unset">Use the default</option>
      {index < 0 && local.state !== 'unset' && <option value="opaque" disabled>{guidedDisplay(field, local)}</option>}
      {field.choices.map(({ label, value }, i) => <option key={i} value={`choice-${i}`}>{cost
        ? value === false ? 'Ignore Bestie spending checks' : 'Enforce Bestie spending checks'
        : field.path.at(-1) === 'modelRef' && typeof value === 'string' ? value.replace(/^\$([^/]+)\//, '$1 / ') : label}</option>)}
    </select></label>}
    {edit && <button type="button" onClick={() => {
      setInput(stored.state === 'value' ? String(stored.value) : ''); onDiscard();
    }}>Undo change to {field.label}</button>}
    <p>{field.description} {field.min && field.max ? `Range: ${field.min} to ${field.max}. ` : ''}
      {edit ? 'Added to your changes. ' : ''}Saved choice: {guidedDisplay(field, field.effective)}.</p>
  </div>;
}

const groupOf = (path: string[]) => path[0] === 'provider' || path[1] === 'providerOverrides' ? 'Providers and spending'
  : path[1] === 'learning' ? 'Learning' : 'General settings';

const plainField = (field: GuidedField): GuidedField => {
  switch (field.path.join('.')) {
    case 'provider.defaultProvider': return { ...field, label: 'Default AI provider', description: 'Bestie uses this for new chats unless you choose another provider.' };
    case 'bestie.learning.enabled': return { ...field, label: 'Allow learning to be set up', description: 'Bestie still needs separate permission before it can read or send data.' };
    case 'bestie.learning.modelRef': return { ...field, label: 'AI provider and model for learning', description: 'This is where Bestie sends learning requests if you give permission.' };
    case 'bestie.learning.publication': return { ...field, label: 'What should Bestie do with suggestions?',
      description: 'Review first lets you check suggestions before they are added. Adding them automatically requires separate permission.',
      choices: field.choices.map(choice => ({ ...choice, label: choice.value === 'review' ? 'Let me review first'
        : choice.value === 'automatic' ? 'Add them automatically' : 'Do not publish suggestions' })) };
    default: return field;
  }
};

export function GuidedDraftFields({ guided, layer, readOnly, baseWritable, onSharedDefaults, edits, onStage, onDiscard }: {
  guided: GuidedConfigurationDraft; layer: ConfigurationLayer; readOnly: boolean; edits: GuidedEdit[];
  baseWritable: boolean; onSharedDefaults: () => void;
  onStage: (edit: GuidedEdit) => void; onDiscard: (layer: ConfigurationLayer, path: string[]) => void;
}) {
  const createdProviders = edits.flatMap(edit => edit.op === 'create' && edit.path[0] === 'provider'
    ? [{ id: edit.path[2], model: edit.value.model }] : []);
  const unset = { state: 'unset' } as const;
  const addChoices = (path: string[], label: string, description: string, values: { value: string; label: string }[]) => {
    const existing = guided.fields.find(field => samePath(field.path, path));
    return { ...(existing ?? { path, label, description, base: unset, overlay: unset, effective: unset }),
      choices: [...(existing?.choices ?? []), ...values] };
  };
  const defaultPath = ['provider', 'defaultProvider'];
  const learningPath = ['bestie', 'learning', 'modelRef'];
  const choices: GuidedField[] = createdProviders.length ? [
    ...guided.fields.filter(field => !samePath(field.path, defaultPath) && !samePath(field.path, learningPath)),
    addChoices(defaultPath, 'Default AI provider', 'Used for new chats unless you choose another provider.',
      createdProviders.map(({ id }) => ({ value: id, label: id }))),
    addChoices(learningPath, 'AI provider and model for learning', 'Choose where Bestie sends learning requests.',
      createdProviders.map(({ id, model }) => ({ value: `$${id}/${model}`, label: `${id} / ${model}` }))),
    ...createdProviders.map(({ id }) => ({ path: ['bestie', 'providerOverrides', id, 'enforceCostBudget'],
      label: `${id}: spending checks`, description: 'Ignoring these checks does not stop the provider from charging you.',
      choices: [{ value: true, label: 'Enforce' }, { value: false, label: 'Ignore' }], base: unset, overlay: unset, effective: unset })),
  ] : guided.fields;
  const setup = { guided, layer, edits, onStage };
  return <>
    {['Providers and spending', 'Learning', 'General settings'].map((group, i) => {
      const fields = choices.filter(field => groupOf(field.path) === group);
      const renderField = (field: GuidedField) => <Field key={`${layer}:${keyOf(field.path)}`} field={plainField(field)} layer={layer}
          edit={edits.find(edit => edit.layer === layer && samePath(edit.path, field.path))} onStage={onStage}
          onDiscard={() => onDiscard(layer, field.path)} />;
      const limits = fields.filter(field => field.path[2] === 'limits');
      return <section className="bestie-setup-section" key={group} aria-label={group}>
        <h2>{i + 1}. {i === 0 ? 'AI provider and spending' : i === 1 ? 'Learning from your files' : 'History and reports'}</h2>
        {i === 0 && <p>Your LLM provider is the service that runs the AI model. If you use a subscription or a provider you already pay for, you can skip Bestie spending checks for that provider. This does not make it free.</p>}
        {i === 1 && <LearningDiagnostic learning={guided.learning} />}
        <fieldset disabled={readOnly} aria-label={group}>
          {fields.filter(field => !limits.includes(field)).map(renderField)}
          {i === 0 && <GuidedProviderSetup {...setup} />}
          {i === 1 && <GuidedLearningSetup {...setup} />}
          {limits.length > 0 && <details><summary>More learning settings</summary>{limits.map(renderField)}</details>}
        </fieldset>
        {i === 0 && layer === 'overlay' && fields.some(field => field.path[0] === 'provider' && field.overlayEditable === false)
          && <p>Some model choices come from shared defaults. {baseWritable
            ? <button type="button" onClick={onSharedDefaults}>Edit shared defaults</button> : 'Those choices can only be changed at their source.'}</p>}
      </section>;
    })}
  </>;
}
