import { useState, type FormEvent } from 'react';
import { isConfigurationDocument as isObject, type ConfigurationDocument } from './configuration';

const idPattern = '[A-Za-z0-9][A-Za-z0-9_\\-]{0,63}';
const exactGav = (gav: string) => {
  const parts = gav.split(':');
  return parts.length === 3 && parts.every(part => part && part !== '.' && part !== '..' && !/[\s\\/%\u0000-\u001f\u007f-\u009f]/.test(part))
    && parts[0].split('.').every(Boolean) && !/^(?:LATEST|RELEASE|SNAPSHOT)$|-SNAPSHOT$|[\[\](),]/i.test(parts[2]);
};
const object = (value: unknown) => isObject(value) ? value : {};
const text = (form: FormData, key: string) => String(form.get(key) ?? '').trim();
const storedText = (value: unknown) => typeof value === 'string' ? value : '';

export function SkillJarConfiguration({ document, readOnly, onChange }: {
  document: ConfigurationDocument; readOnly: boolean; onChange: (value: ConfigurationDocument) => void;
}) {
  const [selected, setSelected] = useState('');
  const [error, setError] = useState('');
  const bestie = object(document.bestie);
  const knowledge = object(bestie.knowledge);
  const catalog = object(knowledge.skillJars);
  const available = (document.bestie === undefined || isObject(document.bestie))
    && (bestie.knowledge === undefined || isObject(bestie.knowledge))
    && (knowledge.skillJars === undefined || isObject(knowledge.skillJars));
  const current = Object.hasOwn(catalog, selected) ? catalog[selected] : undefined;
  const registration = object(current);
  const editable = available && (!selected || (isObject(current) && !JSON.stringify(current).includes('"<redacted>"')));

  function update(skillJars: ConfigurationDocument) {
    onChange({ ...document, bestie: { ...bestie, knowledge: { ...knowledge, skillJars } } });
    setError('');
  }

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (readOnly || !editable) { return; }
    const form = new FormData(event.currentTarget);
    const id = selected || text(form, 'id');
    const gav = text(form, 'gav');
    const entry = text(form, 'entry');
    const tasks = text(form, 'tasks').split(',').map(task => task.trim()).filter(Boolean);
    if (!selected && (!new RegExp(`^${idPattern}$`).test(id) || Object.hasOwn(catalog, id))) {
      setError('Enter an unused Skill ID of up to 64 letters, digits, underscores, or hyphens, starting with a letter or digit.');
      return;
    }
    if (!exactGav(gav)) {
      setError('Enter an exact Maven groupId:artifactId:version, without ranges or aliases.');
      return;
    }
    const segments = entry.split('/');
    if (/[\\:\u0000-\u001f\u007f-\u009f]/.test(entry)
      || segments.some(segment => !segment.trim() || segment === '.' || segment === '..')) {
      setError('Enter the exact relative path to the skill file inside the JAR.');
      return;
    }
    if (new Set(tasks).size !== tasks.length || tasks.some(task => !new RegExp(`^${idPattern}$`).test(task))) {
      setError('Enter distinct task IDs separated by commas.');
      return;
    }
    update({ ...catalog, [id]: { gav, entry, global: form.has('global'), tasks } });
    setSelected(id);
  }

  function remove() {
    if (readOnly || !editable || !selected) { return; }
    const next = { ...catalog };
    delete next[selected];
    update(next);
    setSelected('');
  }

  return <details><summary>SkillsJars</summary>
    <p>Register an exact skill from the local Maven cache. Nothing is downloaded or imported.
      Enable it globally or enter the task IDs that may use it. Leave both unset to keep it disabled.</p>
    <p>A SkillsJars catalog in Bestie settings replaces any catalog in Shared defaults. Apply changes to the draft, then preview and confirm.</p>
    {!available ? <p>This stored catalog cannot be edited in guided mode.</p> : <fieldset disabled={readOnly}>
      <legend>Configure a SkillsJar</legend>
      <label>SkillsJar to configure<select value={selected} onChange={event => {
        setSelected(event.target.value); setError('');
      }}>
        <option value="">Add a SkillsJar</option>
        {Object.keys(catalog).sort().map(id => <option key={id} value={id}>{id}</option>)}
      </select></label>
      {!editable ? <p>This stored registration is hidden and cannot be changed here.</p>
        : <form key={selected} onSubmit={apply}>
          {!selected && <label>Skill ID<input name="id" pattern={idPattern} required autoComplete="off" /></label>}
          <label>Maven GAV<input name="gav" required defaultValue={storedText(registration.gav)} placeholder="com.example:skills:1.0" /></label>
          <label>Skill archive entry<input name="entry" required defaultValue={storedText(registration.entry)} placeholder="skills/example/SKILL.md" /></label>
          <label><input name="global" type="checkbox" defaultChecked={registration.global === true} /> Enable globally</label>
          <label>Enabled task IDs (comma-separated)<input name="tasks" defaultValue={Array.isArray(registration.tasks) ? registration.tasks.join(', ') : ''} /></label>
          {error && <p role="alert">{error}</p>}
          <button type="submit">Apply SkillsJar to draft</button>
          {selected && <button type="button" onClick={remove}>Remove SkillsJar from draft</button>}
        </form>}
    </fieldset>}
  </details>;
}
