import { useState, type FormEvent, type ReactNode } from 'react';
import type { ConfigurationLayer, GuidedConfigurationDraft, GuidedEdit } from './configuration';

type SetupProps = {
  guided: GuidedConfigurationDraft; layer: ConfigurationLayer; edits: GuidedEdit[];
  onStage: (edit: GuidedEdit) => void;
};

const flavorLabel: Record<string, string> = {
  AUTO: 'Not sure (let Bestie detect it)', COMPLETIONS: 'OpenAI-compatible Chat Completions',
  RESPONSES: 'OpenAI Responses', ANTHROPIC: 'Anthropic Messages',
};
const routeLabel = (route: string) => route.replace(/^\$([^/]+)\//, '$1 / ');
const shortName = '[A-Za-z0-9][A-Za-z0-9_-]{0,63}';
const money = '[0-9]{1,9}([.][0-9]{1,6})?';
const micros = (amount: string) => {
  const [whole, fraction = ''] = amount.split('.');
  return String(BigInt(whole) * 1_000_000n + BigInt(fraction.padEnd(6, '0')));
};

function SetupForm({ title, children, submit }: { title: string; children: ReactNode;
  submit: (value: (name: string) => string) => string | void }) {
  const [message, setMessage] = useState('');
  const [error, setError] = useState(false);
  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const problem = submit(name => String(data.get(name) ?? '').trim());
    setError(!!problem);
    setMessage(problem || 'Added to your changes. Preview to check it before saving.');
    if (!problem) { form.reset(); }
  }
  return <details className="bestie-setup-option"><summary>{title}</summary>
    <form onSubmit={add} onChange={() => { setMessage(''); setError(false); }} autoComplete="off">
      {children}
      <button type="submit">Add to changes: {title}</button>
      {message && <p role={error ? 'alert' : 'status'}>{message}</p>}
    </form>
  </details>;
}

export function GuidedProviderSetup({ guided, layer, edits, onStage }: SetupProps) {
  if (!guided.creation) { return null; }
  const routes = new Set(guided.fields.find(field => field.path.join('.') === 'bestie.learning.modelRef')?.choices
    .flatMap(choice => typeof choice.value === 'string' ? [choice.value] : []) ?? []);
  edits.forEach(edit => {
    if (edit.op === 'create' && edit.path[0] === 'provider') { routes.add(`$${edit.path[2]}/${edit.value.model}`); }
  });
  return <>
    <SetupForm title="Connect an AI provider" submit={get => {
      const id = get('id');
      const baseUrl = get('baseUrl');
      if (guided.fields.some(field => field.path[0] === 'provider' && field.path[1] === 'providers' && field.path[2] === id)
          || edits.some(edit => edit.op === 'create' && edit.path[0] === 'provider' && edit.path[2] === id)) {
        return 'That connection name is already in use. Choose another name.';
      }
      try {
        const address = new URL(baseUrl);
        if (address.protocol !== 'https:' || address.username || address.password || baseUrl.includes('?') || baseUrl.includes('#')) {
          return 'Use an HTTPS address with no login, query, or fragment in it.';
        }
      } catch { return 'Enter the HTTPS address your AI provider gives you.'; }
      onStage({ layer, op: 'create', path: ['provider', 'providers', id], value: {
        model: get('model'), baseUrl, apiFlavor: get('apiFlavor'), ...(get('apiKey') ? { apiKey: get('apiKey') } : {}),
      } });
    }}>
      <p>Have the model name and connection address from your AI provider handy. Bestie will not contact the provider while you preview or save.</p>
      <label>Name for this connection<input name="id" required pattern={shortName} placeholder="my-ai" /></label>
      <p>Use letters, numbers, dashes, or underscores. This name is just for you.</p>
      <label>Model name from your provider<input name="model" required maxLength={256} placeholder="my-model" /></label>
      <label>Provider web address (endpoint)<input name="baseUrl" type="url" required placeholder="https://api.example.com/v1" /></label>
      <p>Use the address shown in your provider's setup instructions, not its home page.</p>
      <label>Connection type<select name="apiFlavor">{guided.creation.apiFlavors.map(flavor =>
        <option key={flavor} value={flavor}>{flavorLabel[flavor] ?? flavor}</option>)}</select></label>
      <label>API key (if required)<input name="apiKey" type="password" autoComplete="new-password" /></label>
      <p>Paste the key from your provider if it gave you one. Your key will not be shown in the review.</p>
    </SetupForm>
    {routes.size > 0 && <SetupForm title="Give a model a shortcut name" submit={get => {
      onStage({ layer, op: 'create', path: ['model', get('id')], value: { modelRef: get('modelRef') } });
    }}>
      <p>A shortcut lets you pick a model by a name you will remember.</p>
      <label>Shortcut name<input name="id" required pattern={shortName} placeholder="everyday" /></label>
      <label>AI provider and model<select name="modelRef" required defaultValue="">
        <option value="" disabled>Choose a model</option>{[...routes].map(route => <option key={route} value={route}>{routeLabel(route)}</option>)}
      </select></label>
    </SetupForm>}
  </>;
}

export function GuidedLearningSetup({ guided, layer, edits, onStage }: SetupProps) {
  const [billing, setBilling] = useState('');
  if (!guided.creation) { return null; }
  const policies = guided.creation.dataPolicies;
  return <>
    {policies.length ? <SetupForm title="Add a file or folder to learn from" submit={get => {
      onStage({ layer, op: 'create', path: ['bestie', 'learning', 'sources', get('id')],
        value: { path: get('path'), dataPolicy: get('dataPolicy') } });
    }}>
      <p>Choose a location on the computer running Bestie, not on the device your browser is on. This does not let Bestie read it yet.</p>
      <label>Name for this source<input name="id" required pattern={shortName} placeholder="project-notes" /></label>
      <label>File or folder path<input name="path" required placeholder="/home/you/project-notes" /></label>
      <label>Data-sharing rules<select name="dataPolicy" required defaultValue="">
        <option value="" disabled>Choose the rules to apply</option>{policies.map(policy => <option key={policy}>{policy}</option>)}
      </select></label>
      <p>These are the existing rules for where this data may go. Choose only rules you recognize. Bestie still needs your permission separately.</p>
    </SetupForm> : <p>To add a file or folder, first set up rules that say where its data is allowed to go. No data-sharing rules are configured yet.</p>}
    <SetupForm title="Set spending limits for learning" submit={get => {
      const selectedRoute = edits.find(edit => edit.path.join('.') === 'bestie.learning.modelRef' && edit.layer === 'overlay')
        ?? edits.find(edit => edit.path.join('.') === 'bestie.learning.modelRef' && edit.layer === 'base');
      const savedRoute = guided.fields.find(field => field.path.join('.') === 'bestie.learning.modelRef')?.effective;
      if (selectedRoute ? selectedRoute.op !== 'set' : savedRoute?.state !== 'value') {
        return 'Choose an AI provider and model for learning above, then come back to this step.';
      }
      const isPaid = get('billing') === 'paid';
      const reservation = isPaid ? micros(get('perRequest')) : '0';
      const batch = isPaid ? micros(get('perBatch')) : '0';
      const daily = isPaid ? micros(get('perDay')) : '0';
      if (isPaid && (BigInt(reservation) <= 0n || BigInt(batch) < BigInt(reservation) || BigInt(daily) < BigInt(batch))) {
        return 'Enter a positive amount per request, then an equal or larger amount per learning run and per day.';
      }
      const expiry = isPaid ? new Date(`${get('validUntil')}T23:59:59Z`) : undefined;
      if (expiry && !(expiry.getTime() > Date.now())) { return 'Choose a future date to review the provider price again.'; }
      onStage({ layer, op: 'configure', path: ['bestie', 'learning', 'requestPolicy'], value: {
        mode: isPaid ? 'PAID_REQUEST_BUDGET' : 'FREE_REQUEST_COUNT', maxRequestBytes: '32768', maxBatchSeconds: '1200',
        ...(expiry ? { requestReservationMicros: reservation, maxBatchMicros: batch, priceRevision: `owner-${get('validUntil')}`,
          priceAssumptions: get('priceAssumptions'), priceValidUntil: expiry.toISOString() } : {}),
      } });
      onStage({ layer, op: 'set', path: ['bestie', 'learning', 'limits', 'maxDailyMicros'], value: daily });
      setBilling('');
    }}>
      <p>Choose the AI provider and model for learning first. This limits requests, not tokens or the provider's actual bill. If you have not set request limits, Bestie starts with up to 16 requests per day.</p>
      <label>How does this provider charge you?<select name="billing" required value={billing} onChange={event => setBilling(event.target.value)}>
        <option value="" disabled>Choose how you pay</option>
        <option value="free">No charge per request - limit how often Bestie asks</option>
        <option value="paid">Charges per use - set amounts Bestie can set aside</option>
      </select></label>
      {billing === 'paid' ? <>
        <p>Use conservative amounts based on your provider's price. Bestie sets this amount aside before each request; it cannot cap your actual bill.</p>
        <label>Amount to set aside per request (USD)<input name="perRequest" inputMode="decimal" pattern={money} required placeholder="0.01" /></label>
        <label>Most to set aside each learning run (USD)<input name="perBatch" inputMode="decimal" pattern={money} required placeholder="0.10" /></label>
        <label>Most to set aside each day (USD)<input name="perDay" inputMode="decimal" pattern={money} required placeholder="0.50" /></label>
        <label>What price did you use to estimate the cost?<input name="priceAssumptions" required maxLength={256} /></label>
        <label>Review that price by (UTC)<input name="validUntil" type="date" required /></label>
      </> : billing === 'free' && <p>Use this only if you know this model has no per-request charge. Bestie will count requests, not check a dollar or token cap.</p>}
    </SetupForm>
  </>;
}
