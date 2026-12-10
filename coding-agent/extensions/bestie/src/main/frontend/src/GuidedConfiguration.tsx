import { isConfigurationDocument, type ConfigurationDocument } from './configuration';
import { configurationField } from './ConfigurationFieldReference';

const fields = [
  { section: 'monitoring', key: 'refreshInterval', label: 'Activity refresh interval',
    help: 'How often Activity refreshes while monitoring. Defaults to 2 seconds. This does not start monitoring.',
    choices: [['PT1S', '1 second'], ['PT2S', '2 seconds'], ['PT5S', '5 seconds'], ['PT15S', '15 seconds'], ['PT60S', '1 minute']] },
  { section: 'retention', key: 'maxAge', label: 'Maximum history age',
    help: 'Overall age limit for routine history and reports. Defaults to 7 days; category limits may be shorter.',
    choices: [['P1D', '1 day'], ['P7D', '7 days'], ['P14D', '14 days'], ['P30D', '30 days']] },
  { section: 'reports', key: 'enabled', label: 'Report generation',
    help: 'Off by default. Enabling generation does not start a report viewer or run a task.',
    choices: [[false, 'Disabled'], [true, 'Enabled']] },
  { section: 'learning', key: 'enabled', label: 'Learning eligibility',
    help: 'Off by default. Enabling eligibility does not grant consent to read, send, or publish data, or start a run.',
    choices: [[false, 'Disabled'], [true, 'Enabled']] },
] as const;

export function GuidedConfiguration({ document, layer, readOnly, onChange }: {
  document: ConfigurationDocument; layer: 'base' | 'overlay'; readOnly: boolean; onChange: (value: ConfigurationDocument) => void;
}) {
  const bestie = isConfigurationDocument(document.bestie) ? document.bestie : undefined;
  const bestieEditable = bestie !== undefined || !Object.hasOwn(document, 'bestie');
  return <fieldset disabled={readOnly}>
    <legend>Guided settings</legend>
    <p>These controls change only the selected source document. Use JSON mode for other settings or custom values.</p>
    {fields.map(({ section, key, label, help, choices }) => {
      const currentSection = bestie?.[section];
      const sectionObject = isConfigurationDocument(currentSection) ? currentSection : undefined;
      const current = sectionObject?.[key];
      const representable = bestieEditable && (sectionObject !== undefined || !bestie || !Object.hasOwn(bestie, section))
        && (current === undefined || typeof current === typeof choices[0][0]);
      const missing = layer === 'base' ? 'Not set (use runtime default)' : 'Not set (inherit from base or runtime default)';
      return <div key={section}>
        <label>{label}<select aria-describedby={`configuration-${section}-help`} disabled={!representable}
          value={!representable ? 'unsupported' : current === undefined ? 'unset' : String(current)} onChange={event => {
            const next = event.target.value;
            const value = choices.find(([choice]) => String(choice) === next)?.[0];
            if (next !== 'unset' && value === undefined) { return; }
            const updatedSection = { ...sectionObject };
            const updatedBestie = { ...bestie };
            const updatedDocument = { ...document };
            if (next === 'unset') { delete updatedSection[key]; }
            else { updatedSection[key] = value; }
            if (Object.keys(updatedSection).length) { updatedBestie[section] = updatedSection; }
            else { delete updatedBestie[section]; }
            if (Object.keys(updatedBestie).length) { updatedDocument.bestie = updatedBestie; }
            else { delete updatedDocument.bestie; }
            onChange(updatedDocument);
          }}>
          <option value="unset">{missing}</option>
          {!representable && <option value="unsupported">Edit this value in JSON mode</option>}
          {representable && typeof current === 'string' && !choices.some(([choice]) => choice === current)
            && <option value={current}>Custom: {current}</option>}
          {choices.map(([choice, name]) => <option key={String(choice)} value={String(choice)}>{name}</option>)}
        </select></label>
        <p id={`configuration-${section}-help`}>{configurationField(`bestie.${section}.${key}`)?.description ?? help}</p>
      </div>;
    })}
  </fieldset>;
}
