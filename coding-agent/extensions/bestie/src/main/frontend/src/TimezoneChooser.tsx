import { useId } from 'react';

const availableTimezones = Intl.supportedValuesOf?.('timeZone') ?? [];

export function browserTimezone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
}

/** Suggestions are local to the browser. Always allow literal entry for server-supported IDs. */
export function TimezoneChooser({ label, value, change, help }: {
  label: string; value: string; change: (value: string) => void; help?: string;
}) {
  const id = useId();
  const browserZone = browserTimezone();
  const choices = [...new Set(['UTC', browserZone, ...availableTimezones])];
  return <div>
    <label htmlFor={id}>{label}</label>
    <input id={id} aria-label={label} list={`${id}-zones`} value={value} autoComplete="off" placeholder={`Suggested: ${browserZone}`}
      aria-describedby={help ? `${id}-help` : undefined} onChange={event => change(event.target.value)} />
    <datalist id={`${id}-zones`}>{choices.map(zone => <option key={zone} value={zone} />)}</datalist>
    {help && <small id={`${id}-help`}>{help}</small>}
    <button type="button" onClick={() => change('UTC')}>Use UTC</button>
    {browserZone && browserZone !== 'UTC' && <button type="button" onClick={() => change(browserZone)}>
      Use browser timezone ({browserZone})
    </button>}
  </div>;
}
