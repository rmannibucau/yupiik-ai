import { useId } from 'react';
import { ReferencePicker } from './ReferencePicker';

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
  return <div role="group" aria-describedby={help ? id : undefined}>
    <ReferencePicker label={label} value={value} change={change} suggestions={choices} placeholder={`Suggested: ${browserZone}`} />
    {help && <small id={id}>{help}</small>}
    <button type="button" onClick={() => change('UTC')}>Use UTC</button>
    {browserZone && browserZone !== 'UTC' && <button type="button" onClick={() => change(browserZone)}>
      Use browser timezone ({browserZone})
    </button>}
  </div>;
}
