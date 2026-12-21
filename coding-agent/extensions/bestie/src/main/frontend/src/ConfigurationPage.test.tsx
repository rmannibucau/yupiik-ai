import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ConfigurationPage } from './ConfigurationPage';
import { definitionCatalogs, type DefinitionCatalog } from './ConfigurationDefinitions';
import type { ConfigurationDraft } from './configuration';

const capability = 'b'.repeat(43);
const initial: ConfigurationDraft = {
  revision: 'r1', baseWritable: true, basePath: '/private/base.json', overlayPath: '/private/overlay.json',
  base: { bestie: { monitoring: { refreshInterval: 'PT8S' } } },
  overlay: { bestie: { reports: { maxStoredReports: 5 } }, other: { futureField: ['keep', 1] } },
};
let container: HTMLDivElement;
let root: Root;
let calls: { path: string; method: string; body: unknown }[];

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  calls = [];
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
});

afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
  vi.unstubAllGlobals();
});

async function render(backend: (path: string) => Response, catalog?: DefinitionCatalog) {
  vi.stubGlobal('fetch', vi.fn(async (url: URL, init: RequestInit) => {
    expect(url.origin).toBe(window.location.origin);
    expect(url.search + url.hash).toBe('');
    expect(url.href).not.toContain(capability);
    expect(init).toMatchObject({ cache: 'no-store', credentials: 'omit', redirect: 'error' });
    expect(new Headers(init.headers).get('authorization')).toBe(`Bearer ${capability}`);
    if (init.method === 'POST') { expect(new Headers(init.headers).get('content-type')).toBe('application/json'); }
    const path = url.pathname.substring('/api/bestie'.length);
    calls.push({ path, method: init.method!, body: init.body ? JSON.parse(String(init.body)) : undefined });
    return backend(path);
  }));
  await act(async () => root.render(<ConfigurationPage capability={capability} onAccessLost={vi.fn()} catalog={catalog} />));
}

const button = (text: string) => [...container.querySelectorAll('button')].find(item => item.textContent === text)!;
const click = async (text: string) => act(async () => button(text).click());
const select = (name: string) => [...container.querySelectorAll('select')].find(field => field.labels?.[0]?.firstChild?.textContent === name)!;
async function choose(name: string, value: string) {
  await act(async () => {
    const field = select(name);
    field.value = value;
    field.dispatchEvent(new Event('change', { bubbles: true }));
  });
}
const textarea = () => container.querySelector('textarea')!;
async function editJson(value: string) {
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(textarea(), value);
    textarea().dispatchEvent(new Event('input', { bubbles: true }));
  });
}

it('round-trips Guided and JSON across both layers, then previews and explicitly confirms the exact draft', async () => {
  const overlay = { ...initial.overlay, bestie: { reports: { maxStoredReports: 5, enabled: true } }, custom: { flag: true } };
  const base = { bestie: { monitoring: { refreshInterval: 'PT5S' } } };
  await render(path => {
    if (path === '/configuration/preview') { return Response.json({ ...initial, base, overlay, restartNotice: 'Restart to apply.' }); }
    if (path === '/configuration/save') { return Response.json({ ...initial, base, overlay, revision: 'r2', restartNotice: 'Restart to apply.' }); }
    return Response.json(initial);
  });
  expect(container.textContent).toContain(initial.basePath);
  expect(container.textContent).toContain(initial.overlayPath);
  expect(calls).toEqual([{ path: '/configuration', method: 'GET', body: undefined }]);

  await click('JSON');
  await editJson(JSON.stringify({ ...initial.overlay, custom: { flag: true } }));
  await click('Guided');
  await choose('Report generation', 'true');
  await click('JSON');
  expect(JSON.parse(textarea().value)).toEqual(overlay);

  await choose('Document', 'base');
  await click('Guided');
  expect(select('Activity refresh interval').selectedOptions[0].textContent).toBe('Custom: PT8S');
  await choose('Activity refresh interval', 'PT5S');
  expect(button('Confirm and save configuration')).toBeUndefined();
  await click('Preview changes');
  const change = { revision: 'r1', base, overlay };
  expect(calls[1]).toEqual({ path: '/configuration/preview', method: 'POST', body: change });
  expect(calls).toHaveLength(2);
  expect(container.textContent).toContain('Restart to apply.');
  expect(container.textContent).toContain('"refreshInterval": "PT5S"');
  await click('Confirm and save configuration');
  expect(calls[2]).toEqual({ path: '/configuration/save', method: 'POST', body: { ...change, confirm: true } });
  expect(container.textContent).toContain('Configuration saved. Restart to apply.');
  await click('Preview changes');
  expect(calls[3].body).toMatchObject({ revision: 'r2' });
});

it('keeps an inherited base read-only and preserves invalid JSON while preventing preview', async () => {
  await render(() => Response.json({ ...initial, baseWritable: false }));
  await choose('Document', 'base');
  expect(select('Activity refresh interval').closest('fieldset')?.disabled).toBe(true);
  await click('JSON');
  expect(textarea().readOnly).toBe(true);
  await choose('Document', 'overlay');
  expect(textarea().readOnly).toBe(false);
  await editJson('[]');
  await click('Guided');
  expect(container.textContent).toContain('Your draft has been kept');
  await click('Preview changes');
  expect(container.querySelector('[role="alert"]')?.textContent).toBe('Overlay must be a valid JSON object.');
  expect(calls).toHaveLength(1);
  await click('JSON');
  expect(textarea().value).toBe('[]');
  await editJson('{}');
  await click('Preview changes');
  expect(calls[1].body).toEqual({ revision: 'r1', base: initial.base, overlay: {} });
});
it('keeps Guided usable for a valid layer but rejects invalid JSON in the other writable layer', async () => {
  await render(() => Response.json(initial));
  await choose('Document', 'base');
  await click('JSON');
  const invalid = '{"private draft":';
  await editJson(invalid);
  await choose('Document', 'overlay');
  await click('Guided');
  await choose('Report generation', 'true');
  await click('Preview changes');
  expect(container.querySelector('[role="alert"]')?.textContent).toBe('Base must be a valid JSON object.');
  expect(calls).toHaveLength(1);

  await choose('Document', 'base');
  await click('JSON');
  expect(textarea().value).toBe(invalid);
  await editJson('{}');
  await click('Preview changes');
  expect(calls.at(-1)?.body).toEqual({ revision: 'r1', base: {}, overlay: {
    ...initial.overlay, bestie: { reports: { maxStoredReports: 5, enabled: true } },
  } });
});


it('invalidates preview on edit and requires a read after a stale save without retrying it', async () => {
  let revision = 'r1';
  await render(path => {
    if (path === '/configuration/save') { revision = 'r2'; return new Response(null, { status: 409 }); }
    return Response.json({ ...initial, revision });
  });
  await click('Preview changes');
  await choose('Report generation', 'false');
  expect(button('Confirm and save configuration')).toBeUndefined();
  await click('Preview changes');
  await click('Confirm and save configuration');
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('Configuration changed on disk');
  expect(button('Preview changes').disabled).toBe(true);
  expect(calls.map(call => call.path)).toEqual(['/configuration', '/configuration/preview', '/configuration/preview', '/configuration/save']);
  await click('Reload and discard draft');
  await click('Preview changes');
  expect(calls.at(-1)?.body).toMatchObject({ revision: 'r2' });
});

it('looks up provider field help from the published schema without another request', async () => {
  await render(() => Response.json(initial));
  const query = container.querySelector<HTMLInputElement>('input[type=search]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(query, 'provider.providers[].contextWindow');
    query.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(container.querySelector('dt')?.textContent).toBe('provider.providers[].contextWindow');
  expect(calls).toHaveLength(1);
});

it('previews staged provider and learning changes across layers without reading JSON or granting consent', async () => {
  const provider = ['provider', 'defaultProvider'];
  const cost = ['bestie', 'providerOverrides', 'custom', 'enforceCostBudget'];
  const route = ['bestie', 'learning', 'modelRef'];
  const unset = { state: 'unset' } as const;
  const choices = (path: string[], label: string, value: string | boolean, option: string) => ({
    path, label, description: 'Draft setting', choices: [{ value, label: option }], base: unset, overlay: unset, effective: unset,
  });

  const fields = [choices(provider, 'Default provider', 'custom', 'Custom'),
    choices(cost, 'Custom cost budget', false, 'Ignore'), choices(route, 'Learning route', '$custom/test', 'custom / test')];
  const stored = { ...initial, guided: { fields, learning: { eligible: false, reason: 'disabled' } } };
  const withValue = (value: string | boolean) => ({ state: 'value', value } as const);
  const result = { ...stored, guided: { learning: { eligible: true, reason: 'ready' }, fields: [
    { ...fields[0], base: withValue('custom'), effective: withValue('custom') },
    { ...fields[1], overlay: withValue(false), effective: withValue(false) },
    { ...fields[2], overlay: withValue('$custom/test'), effective: withValue('$custom/test') },
  ] }, restartNotice: 'Restart to apply.' };
  await render(path => Response.json(path.endsWith('/preview') ? result : path.endsWith('/save') ? { ...result, revision: 'r2' } : stored));
  await choose('Document', 'base');
  await choose('Default AI provider', 'choice-0');
  await choose('Document', 'overlay');
  await choose('Custom cost budget', 'choice-0');
  await choose('AI provider and model for learning', 'choice-0');
  expect(calls).toHaveLength(1);
  await click('Preview changes');
  const change = { revision: 'r1', edits: [
    { layer: 'base', path: provider, op: 'set', value: 'custom' },
    { layer: 'overlay', path: cost, op: 'set', value: false },
    { layer: 'overlay', path: route, op: 'set', value: '$custom/test' },
  ] };
  expect(calls.at(-1)?.body).toEqual(change);
  const review = container.querySelector('[aria-label="Configuration preview"]')!;
  expect(review.textContent).toContain('Shared defaults');
  expect(review.textContent).toContain('Bestie settings');
  expect(review.textContent).toContain('Bestie will use: Ignore');
  expect(review.textContent).toContain('Learning settings pass the check');
  expect(review.textContent).toContain('Permission is a separate step.');
  expect(review.querySelectorAll('details[open]')).toHaveLength(0);
  await click('Cancel preview');
  expect(calls).toHaveLength(2);

  await click('JSON');
  await editJson(JSON.stringify(stored.overlay));
  await click('Preview changes');
  expect(calls.at(-1)?.body).toEqual({ ...change, base: stored.base, overlay: stored.overlay });
  await click('Cancel preview');
  await editJson(JSON.stringify(stored.overlay, null, 2));
  await click('Guided');
  await click('Preview changes');
  await click('Confirm and save configuration');
  expect(calls.at(-1)).toMatchObject({ path: '/configuration/save', body: { ...change, confirm: true } });
  expect(container.textContent).toContain('Configuration saved. Restart to apply.');
});

it('connects a provider and selects it for learning in one draft without revealing its key', async () => {
  const stored = { ...initial, guided: { fields: [], learning: { eligible: false, reason: 'disabled' },
    creation: { apiFlavors: ['COMPLETIONS'], dataPolicies: ['approved'] } } };
  await render(() => Response.json(stored));
  const form = container.querySelector('form')!;
  const input = (name: string) => form.querySelector<HTMLInputElement>(`input[name=${name}]`)!;
  input('id').value = 'my-ai';
  input('model').value = 'my-model';
  input('baseUrl').value = 'https://api.example.com/v1';
  input('apiKey').value = 'private-test-key';
  await act(async () => { form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); });
  expect(calls).toHaveLength(1);
  expect(container.textContent).toContain('Connect my-ai using model my-model.');
  expect(container.textContent).not.toContain('private-test-key');
  await choose('AI provider and model for learning', 'choice-0');
  await click('Preview changes');
  expect(calls.at(-1)?.body).toEqual({ revision: 'r1', edits: [
    { layer: 'overlay', op: 'create', path: ['provider', 'providers', 'my-ai'], value: {
      model: 'my-model', baseUrl: 'https://api.example.com/v1', apiFlavor: 'COMPLETIONS', apiKey: 'private-test-key',
    } },
    { layer: 'overlay', op: 'set', path: ['bestie', 'learning', 'modelRef'], value: '$my-ai/my-model' },
  ] });
  expect(container.textContent).not.toContain('private-test-key');
  expect(calls.some(call => call.path.endsWith('/save'))).toBe(false);
});

const definitionForm = (section: string) => [...container.querySelectorAll('details')]
  .find(item => item.firstElementChild?.textContent === section)?.querySelector('form');

async function applyDefinition(section: string, values: Record<string, string | boolean>) {
  await submitDefinition(definitionForm(section)!, values);
}

const creationForm = (kind: string) => container.querySelector<HTMLFormElement>(`section[aria-label="Create ${kind}"] form`);

async function searchReference(form: HTMLFormElement, label: string, value: string) {
  const field = form.querySelector<HTMLInputElement>(`[role="combobox"][aria-label="${label}"]`)!;
  await act(async () => {
    field.focus();
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
  return [...form.querySelectorAll<HTMLElement>('[role="option"]')];
}

async function clickIn(form: HTMLFormElement, label: string) {
  await act(async () => [...form.querySelectorAll('button')].find(item => item.textContent === label)!.click());
}

async function submitDefinition(form: HTMLFormElement, values: Record<string, string | boolean>) {
  for (const [name, value] of Object.entries(values)) {
    const field = form.elements.namedItem(name) as HTMLInputElement;
    if (typeof value === 'boolean') { field.checked = value; } else { field.value = value; }
  }
  await act(async () => { form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); });
}

it('offers explicit creation in Guided and stages agent, project, and policy forms in the same revisioned JSON draft', async () => {
  const overlay = { ...initial.overlay, agents: [{ name: 'reviewer', prompt: 'Review the proposed changes.', description: 'Reviews changes' }],
    bestie: { ...initial.overlay.bestie as object, projects: { work: { path: '/private/work', foreground: true } },
      executionPolicies: { limited: { tools: ['read', 'search'] } }, dataPolicies: { local: { allowedModelRefs: ['$local/model'] } } } };
  const redactedOverlay = { ...overlay, agents: '<redacted>', bestie: { ...overlay.bestie,
    projects: { work: { path: '<redacted>', foreground: true } } } };
  await render(path => Response.json(path === '/configuration' ? initial : { ...initial, overlay: redactedOverlay }));
  for (const kind of ['agent', 'project', 'execution policy', 'data policy']) {
    expect(button(`Create ${kind}`).closest('details')).toBeNull();
  }
  await click('Create project');
  await click('Cancel creation');
  expect(creationForm('project')).toBeNull();
  expect(document.activeElement).toBe(button('Create project'));

  await click('Preview changes');
  await click('Create agent');
  await submitDefinition(creationForm('agent')!, { id: 'reviewer', prompt: 'Review the proposed changes.', description: 'Reviews changes' });
  expect(button('Confirm and save configuration')).toBeUndefined();
  await click('Create project');
  await submitDefinition(creationForm('project')!, { id: 'work', path: '/private/work', foreground: true });
  await click('Create execution policy');
  const policy = creationForm('execution policy')!;
  for (const id of ['read', 'search']) {
    await searchReference(policy, 'Allowed tool IDs', id);
    await clickIn(policy, 'Add exact value');
  }
  await submitDefinition(policy, { id: 'limited' });
  await click('Create data policy');
  const data = creationForm('data policy')!;
  await searchReference(data, 'Allowed model destinations', 'not-an-exact-route');
  await clickIn(data, 'Add exact value');
  await submitDefinition(data, { id: 'local' });
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('exact $provider/model');
  await clickIn(data, 'Remove');
  await searchReference(data, 'Allowed model destinations', '$local/model');
  await clickIn(data, 'Add exact value');
  await submitDefinition(data, { id: 'local' });
  expect(container.textContent).toContain('Staged data policy local in Bestie settings');
  expect(calls.map(call => call.path)).toEqual(['/configuration', '/configuration/preview']);
  await click('JSON');
  expect(JSON.parse(textarea().value)).toEqual(overlay);
  await click('Guided');
  await click('Preview changes');
  const change = { revision: 'r1', base: initial.base, overlay };
  expect(calls.at(-1)).toMatchObject({ path: '/configuration/preview', body: change });
  const review = container.querySelector('[aria-label="Configuration preview"]')!;
  expect(review.textContent).toContain('Bestie settings: Agents');
  expect(review.textContent).toContain('Bestie settings: Projects');
  expect(review.textContent).toContain('Bestie settings: Execution policies');
  expect(review.textContent).toContain('Bestie settings: Data policies');
  expect(review.textContent).not.toContain('/private/work');
  await click('Confirm and save configuration');
  expect(calls.at(-1)).toMatchObject({ path: '/configuration/save', body: { ...change, confirm: true } });
});

it('requires an explicit switch before appending an inherited agent in writable shared defaults', async () => {
  const stored = { ...initial, base: { ...initial.base, agents: [{ name: 'shared', prompt: 'Keep me' }] } };
  await render(() => Response.json(stored));
  await click('Create agent');
  expect(creationForm('agent')).toBeNull();
  await click('Create in shared defaults instead');
  await submitDefinition(creationForm('agent')!, { id: 'shared', prompt: 'Do not replace' });
  expect(container.querySelector('[role="alert"]')?.textContent).toContain('already exists');
  await submitDefinition(creationForm('agent')!, { id: 'new-agent', prompt: 'New instructions' });
  await click('Preview changes');
  expect(calls.at(-1)?.body).toEqual({ revision: 'r1', base: {
    ...stored.base, agents: [...stored.base.agents, { name: 'new-agent', prompt: 'New instructions' }],
  }, overlay: stored.overlay });
});

it('suggests the report tool without granting it and stages each list independently', async () => {
  const agents = [{ name: 'reviewer', prompt: 'Review changes', tools: ['read', 'site_tool'] }];
  const bestie = { executionPolicies: { review: { tools: ['glob'] } } };
  const stored = { ...initial, overlay: { agents, bestie } };
  await render(() => Response.json(stored));
  await choose('Agent to configure', 'reviewer');
  await choose('Execution policies in this file', 'review');
  const [agentOption, ...otherAgentOptions] = await searchReference(definitionForm('Agents')!, 'Configured tools', 'ARTIFACT');
  expect(agentOption.textContent).toBe('artifact_output');
  expect(otherAgentOptions).toHaveLength(0);
  expect((await searchReference(definitionForm('Execution policies')!, 'Allowed tool IDs', 'ARTIFACT'))
    .map(option => option.textContent)).toEqual(['artifact_output']);
  await applyDefinition('Agents', {});
  await applyDefinition('Execution policies', {});
  await click('Preview changes');
  expect(calls.at(-1)?.body).toMatchObject({ overlay: stored.overlay });

  const [explicitAgentOption] = await searchReference(definitionForm('Agents')!, 'Configured tools', 'output');
  await act(async () => explicitAgentOption.click());
  await applyDefinition('Agents', {});
  await click('Preview changes');
  const updatedAgents = [{ ...agents[0], tools: ['read', 'site_tool', 'artifact_output'] }];
  expect(calls.at(-1)?.body).toMatchObject({ overlay: { agents: updatedAgents, bestie } });

  const [policyOption] = await searchReference(definitionForm('Execution policies')!, 'Allowed tool IDs', 'artifact');
  await act(async () => policyOption.click());
  await applyDefinition('Execution policies', {});
  await click('Preview changes');
  expect(calls.at(-1)?.body).toMatchObject({ overlay: { agents: updatedAgents,
    bestie: { executionPolicies: { review: { tools: ['glob', 'artifact_output'] } } } } });
  expect(calls.some(call => call.path.endsWith('/save'))).toBe(false);
});

it('searches model destinations from shared provider settings without losing existing exact values', async () => {
  const base = { provider: { providers: [{ id: 'local', model: 'writer', models: [{ model: 'reviewer' }, { model: '<redacted>' }] }] } };
  const overlay = { bestie: { dataPolicies: { internal: { allowedModelRefs: ['$legacy/model'] } } } };
  await render(() => Response.json({ ...initial, base, overlay }));
  await choose('Data policies in this file', 'internal');
  const [option] = await searchReference(definitionForm('Data policies')!, 'Allowed model destinations', 'VIEWER');
  expect(option.textContent).toBe('$local/reviewer');
  await act(async () => option.click());
  await applyDefinition('Data policies', {});
  await click('Preview changes');
  expect(calls.at(-1)?.body).toMatchObject({ overlay: { bestie: {
    dataPolicies: { internal: { allowedModelRefs: ['$legacy/model', '$local/reviewer'] } },
  } } });
});

it('keeps hidden values in place, protects inherited agents, and invalidates preview when a definition is applied', async () => {
  const stored = { ...initial, baseWritable: false, base: { ...initial.base, agents: '<redacted>' },
    overlay: { bestie: { projects: { work: { path: '<redacted>' } },
      executionPolicies: { limited: { tools: '<redacted>', requestPolicy: { model: '<redacted>' } } } } } };
  await render(() => Response.json(stored));
  expect(definitionForm('Agents')).toBeNull();
  expect(container.textContent).toContain('inherits an agent list');
  await click('Create agent');
  expect(creationForm('agent')).toBeNull();
  expect(button('Create in shared defaults instead')).toBeUndefined();
  await click('Cancel creation');
  await choose('Document', 'base');
  expect(definitionForm('Projects')?.closest('fieldset')?.disabled).toBe(true);
  expect(container.textContent).toContain('stored agent list is hidden');
  await choose('Document', 'overlay');
  await choose('Projects in this file', 'work');
  await click('Preview changes');
  await applyDefinition('Projects', { foreground: true });
  expect(button('Confirm and save configuration')).toBeUndefined();
  await choose('Execution policies in this file', 'limited');
  await clickIn(definitionForm('Execution policies')!, 'Set allowed tool ids to empty');
  await applyDefinition('Execution policies', {});
  await click('Preview changes');
  expect(calls.at(-1)?.body).toEqual({ revision: 'r1', base: stored.base, overlay: { bestie: {
    projects: { work: { path: '<redacted>', foreground: true } },
    executionPolicies: { limited: { tools: [], requestPolicy: { model: '<redacted>' } } },
  } } });
});

const catalogForm = (label: string) => container.querySelector<HTMLFormElement>(`section[aria-label="${label}"] form`)!;
const entryButton = (label: string) => container.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!;

it('filters projects per file and previews only the inline edit before confirming the exact request', async () => {
  const project = { path: '<redacted>', futureField: 'keep' };
  const base = { bestie: { projects: { shared: { path: '<redacted>' } } } };
  const overlay = { ...initial.overlay, bestie: { projects: { work: project, home: { path: '<redacted>' } } } };
  const stored = { ...initial, base, overlay };
  const updated = { ...overlay, bestie: { projects: { ...overlay.bestie.projects, work: { ...project, foreground: true } } } };
  await render(path => Response.json(path === '/configuration' ? stored : { ...stored, overlay: updated,
    ...(path.endsWith('/save') ? { revision: 'r2', restartNotice: 'Restart to apply.' } : {}) }), definitionCatalogs[1]);

  expect(container.querySelector('h1')?.textContent).toBe('Projects');
  expect(container.querySelector('[aria-label="Configuration draft"]')).toBeNull();
  expect(container.querySelector('form')).toBeNull();
  expect(entryButton('Edit work')).not.toBeNull();
  expect(entryButton('Edit shared')).toBeNull();
  await choose('Configuration layer', 'base');
  expect(entryButton('Edit work')).toBeNull();
  expect(entryButton('Edit shared')).not.toBeNull();
  await choose('Configuration layer', 'overlay');
  const search = container.querySelector<HTMLInputElement>('input[type=search]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search, 'WOR');
    search.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(entryButton('Edit home')).toBeNull();
  await act(async () => entryButton('Edit work').click());
  const form = catalogForm('Edit project');
  expect(form.elements.namedItem('id')).toBeNull();
  expect(document.activeElement?.textContent).toBe('Edit project');
  await submitDefinition(form, { foreground: true });
  const change = { revision: 'r1', base, overlay: updated };
  expect(calls.map(call => call.path)).toEqual(['/configuration', '/configuration/preview']);
  expect(calls[1].body).toEqual(change);
  expect(document.activeElement?.getAttribute('aria-label')).toBe('Configuration preview');
  expect(container.querySelector('[aria-label="Configuration preview"]')?.textContent).toContain('Bestie settings: Projects');
  await click('Cancel preview');
  expect(document.activeElement?.textContent).toBe('Edit project');
  expect((form.elements.namedItem('foreground') as HTMLInputElement).checked).toBe(true);
  expect(button('Confirm and save configuration')).toBeUndefined();
  await click('Cancel edit');
  expect(document.activeElement).toBe(entryButton('Edit work'));
  await act(async () => entryButton('Edit work').click());
  await submitDefinition(catalogForm('Edit project'), { foreground: true });
  await click('Confirm and save configuration');
  expect(calls.at(-1)).toMatchObject({ path: '/configuration/save', body: { ...change, confirm: true } });
  expect(container.querySelector('form')).toBeNull();
  expect(container.textContent).toContain('Configuration saved. Restart to apply.');
});

it.each([true, false])('uses the defining layer for inherited agents (baseWritable=%s)', async baseWritable => {
  const base = { ...initial.base, agents: [{ name: 'reviewer', prompt: 'Review the draft', tools: ['read'] }] };
  const stored = { ...initial, base, baseWritable };
  await render(() => Response.json(stored), definitionCatalogs[0]);
  expect(container.textContent).toContain('inherits its agent list');
  expect(button('New agent')).toBeUndefined();
  await click('View shared defaults');
  expect(select('Configuration layer').value).toBe('base');
  expect(button('New agent').disabled).toBe(!baseWritable);
  const edit = baseWritable ? 'Edit' : 'View';
  await act(async () => entryButton(`${edit} reviewer`).click());
  const form = catalogForm(`${edit} agent`);
  expect((form.elements.namedItem('prompt') as HTMLTextAreaElement).value).toBe('Review the draft');
  expect(form.closest('fieldset')?.disabled).toBe(!baseWritable);
  await submitDefinition(form, { prompt: 'Review the updated draft' });
  if (!baseWritable) { expect(calls).toHaveLength(1); return; }
  expect(calls.at(-1)?.body).toEqual({ revision: 'r1', overlay: stored.overlay,
    base: { ...base, agents: [{ ...base.agents[0], prompt: 'Review the updated draft' }] } });
});

it('creates an execution policy using the shared tool picker and requires a reload after a stale preview', async () => {
  await render(path => path.endsWith('/preview') ? new Response(null, { status: 409 }) : Response.json(initial), definitionCatalogs[2]);
  await click('New execution policy');
  const form = catalogForm('Create execution policy');
  const [option] = await searchReference(form, 'Allowed tool IDs', 'glob');
  await act(async () => option.click());
  await submitDefinition(form, { id: 'limited' });
  expect(calls.at(-1)).toMatchObject({ path: '/configuration/preview', body: { revision: 'r1', base: initial.base,
    overlay: { ...initial.overlay, bestie: { ...initial.overlay.bestie as object, executionPolicies: { limited: { tools: ['glob'] } } } } } });
  expect(container.textContent).toContain('Configuration changed on disk');
  expect(form.closest('fieldset')?.disabled).toBe(true);
  expect(button('Confirm and save configuration')).toBeUndefined();
  await click('Reload and discard draft');
  expect(container.querySelector('form')).toBeNull();
  expect(calls.map(call => call.path)).toEqual(['/configuration', '/configuration/preview', '/configuration']);
});
