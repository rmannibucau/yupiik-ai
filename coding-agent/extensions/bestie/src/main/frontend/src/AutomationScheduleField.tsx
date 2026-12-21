import type { ReactNode } from 'react';
import { browserTimezone, TimezoneChooser } from './TimezoneChooser';
import specs from '../../resources/META-INF/bestie/form-spec.json';

export const TRIGGER_KINDS = ['once', 'interval', 'daily', 'cron'] as const;
export type TriggerKind = typeof TRIGGER_KINDS[number];

export function isTriggerKind(value: unknown): value is TriggerKind {
  return TRIGGER_KINDS.some(kind => kind === value);
}

const calendarTrigger = (type: unknown) => type === 'daily' || type === 'cron';

/** Fill a zone only when explicitly creating a calendar trigger, never on load or on Daily/Cron edits. */
export function changeAutomationTrigger(trigger: Record<string, unknown>, type: TriggerKind | ''): Record<string, unknown> {
  const previous = trigger.type;
  const next = { ...trigger };
  for (const field of specs.automations.fields) {
    if (field.id.startsWith('trigger.') && field.when?.some(item => item === previous) && !field.when.includes(type)) {
      delete next[field.id.substring('trigger.'.length)];
    }
  }
  if (calendarTrigger(type) && !calendarTrigger(previous) && next.timezone == null) {
    next.timezone = browserTimezone();
  }
  return { ...next, type };
}

export function AutomationScheduleField({ field, value, timezone, change, children }: {
  field: { label: string; type: string; help?: string }; value: unknown; timezone: unknown;
  change: (value: string) => void; children: ReactNode;
}) {
  const text = typeof value === 'string' ? value : '';
  if (field.type === 'TIMEZONE') {
    return <TimezoneChooser label={field.label} value={text} help={field.help} change={change} />;
  }
  if (!['FUTURE_INSTANT', 'ANCHOR_INSTANT', 'LOCAL_TIME'].includes(field.type)) { return children; }
  const local = field.type === 'LOCAL_TIME';
  const future = field.type === 'FUTURE_INSTANT';
  const formatter = local ? wallClock(timezone) : undefined;
  return <div>
    <label>{field.label}<input aria-label={field.label} value={text} onChange={event => change(event.target.value)} />
      {field.help && <small>{field.help}</small>}
    </label>
    <button type="button" disabled={local && !formatter} onClick={() => {
      const now = new Date();
      if (!local) { change(future ? new Date(now.getTime() + 300_000).toISOString() : now.toISOString()); }
      else if (formatter) { change(formatter.format(now)); }
    }}>{future ? 'Use now + 5 minutes' : local ? 'Use current time in selected timezone' : 'Use now (UTC)'}</button>
    {local && !formatter && <small>Select a timezone recognized by this browser to use the current-time shortcut.</small>}
  </div>;
}

function wallClock(timezone: unknown): Intl.DateTimeFormat | undefined {
  if (typeof timezone !== 'string' || !timezone) { return undefined; }
  try {
    return new Intl.DateTimeFormat('en-GB', { timeZone: timezone, hourCycle: 'h23', hour: '2-digit', minute: '2-digit' });
  } catch (error) {
    if (!(error instanceof RangeError)) { throw error; }
    return undefined;
  }
}
