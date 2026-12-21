import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ManagementForm } from './ManagementForm';
import { changeAutomationTrigger } from './AutomationScheduleField';
import specs from '../../resources/META-INF/bestie/form-spec.json';

let container: HTMLDivElement;
let root: Root;

function Draft({ trigger }: { trigger: Record<string, unknown> }) {
  const [text, setText] = useState(JSON.stringify({ definition: { enabled: false, trigger, delivery: { notify: true } } }));
  return <ManagementForm page="automations" action="SAVE" text={text} setText={setText} />;
}

const button = (label: string) => [...container.querySelectorAll('button')].find(item => item.textContent === label)!;
const click = (node: HTMLElement) => act(async () => { node.click(); });
const draft = () => JSON.parse(container.querySelector<HTMLTextAreaElement>('[aria-label="JSON input"]')!.value);
const zoneInput = () => container.querySelector<HTMLInputElement>('[aria-label="IANA timezone"]')!;

beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
  vi.setSystemTime(new Date('2026-07-01T22:04:59.123Z'));
});

afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
  vi.restoreAllMocks();
  vi.useRealTimers();
});

it('matches the form spec choices and leaves unknown JSON drafts intact until an explicit selection', async () => {
  const trigger = { type: 'future-trigger', timezone: 'Server/Only', extension: 7 };
  await act(async () => root.render(<Draft trigger={trigger} />));
  const picker = container.querySelector<HTMLSelectElement>('[aria-label="Trigger"]')!;
  const field = specs.automations.fields.find(item => item.id === 'trigger.type')!;
  expect([...picker.options].map(option => option.value)).toEqual(['', ...field.options!]);
  expect(draft().definition.trigger).toEqual(trigger);

  const choose = (type: string) => act(async () => {
    picker.value = type;
    picker.dispatchEvent(new Event('change', { bubbles: true }));
  });
  await choose('daily');
  expect(draft().definition.trigger).toEqual({ ...trigger, type: 'daily' });
  await choose('');
  expect(draft().definition.trigger).toEqual({ type: '', extension: 7 });
});

it.each(['daily', 'cron'] as const)('defaults a new %s trigger to the browser timezone on selection', type => {
  const resolved = Intl.DateTimeFormat().resolvedOptions();
  vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions').mockReturnValue({ ...resolved, timeZone: 'Asia/Tokyo' });
  const original = { type: 'interval', anchor: '2026-07-01T22:04:59.123Z', interval: 'PT1H', extension: 7 };
  expect(changeAutomationTrigger({}, type)).toEqual({ type, timezone: 'Asia/Tokyo' });
  expect(changeAutomationTrigger(original, type)).toEqual({ type, timezone: 'Asia/Tokyo', extension: 7 });
  expect(original).toHaveProperty('interval', 'PT1H');
});

it('falls back to UTC for new calendar triggers and keeps existing calendar timezone values', () => {
  const resolved = Intl.DateTimeFormat().resolvedOptions();
  vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions').mockReturnValue({ ...resolved, timeZone: '' });
  expect(changeAutomationTrigger({}, 'cron')).toEqual({ type: 'cron', timezone: 'UTC' });
  const daily = { type: 'daily', time: '08:30', timezone: 'Server/Only', weekdays: ['MON'] };
  expect(changeAutomationTrigger(daily, 'cron')).toEqual({ type: 'cron', timezone: 'Server/Only' });
  expect(changeAutomationTrigger(daily, 'once')).toEqual({ type: 'once' });
  expect(changeAutomationTrigger({ type: 'daily' }, 'cron')).toEqual({ type: 'cron' });
});

it.each([
  ['interval', 'anchor', 'Use now (UTC)', '2026-07-01T22:04:59.123Z'],
  ['once', 'instant', 'Use now + 5 minutes', '2026-07-01T22:09:59.123Z'],
])('writes only a literal %s draft value', async (type, key, label, expected) => {
  await act(async () => root.render(<Draft trigger={{ type }} />));
  expect(button(label).type).toBe('button');
  await click(button(label));
  expect(draft()).toEqual({ definition: { enabled: false, trigger: { type, [key]: expected }, delivery: { notify: true } } });
});

it('uses the selected timezone across midnight and removes an empty weekday restriction', async () => {
  await act(async () => root.render(<Draft trigger={{ type: 'daily', timezone: 'Europe/Paris', weekdays: ['MON'] }} />));
  await click(button('Use current time in selected timezone'));
  expect(draft().definition.trigger).toEqual({ type: 'daily', timezone: 'Europe/Paris', weekdays: ['MON'], time: '00:04' });
  const monday = [...container.querySelectorAll('label')].find(label => label.textContent === 'MON')!;
  await click(monday.querySelector('input')!);
  await click(button('Use UTC'));
  await click(button('Use current time in selected timezone'));
  expect(draft().definition.trigger).toEqual({ type: 'daily', timezone: 'UTC', time: '22:04' });
});

it('allows literal timezone IDs outside suggestions and disables only the unsupported shortcut', async () => {
  await act(async () => root.render(<Draft trigger={{ type: 'daily' }} />));
  expect(button('Use current time in selected timezone').disabled).toBe(true);
  await click(container.querySelector<HTMLButtonElement>('[aria-label="Browse IANA timezone choices"]')!);
  const options = [...container.querySelectorAll<HTMLElement>('[aria-label="IANA timezone choices"] [role="option"]')];
  await click(options.find(option => option.textContent === 'UTC')!);
  expect(draft().definition.trigger.timezone).toBe('UTC');
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(zoneInput(), 'Server/Only');
    zoneInput().dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(draft().definition.trigger.timezone).toBe('Server/Only');
  expect(button('Use current time in selected timezone').disabled).toBe(true);
});

it('keeps budget timezones omitted until chosen and preserves unrelated settings', async () => {
  const overlay = { bestie: { learning: { budgetTimezone: 'Europe/Paris' }, execution: { dailyLimits: { requests: 10 } } } };
  function SettingsDraft() {
    const [text, setText] = useState(JSON.stringify({ overlay }));
    return <ManagementForm page="settings" action="SAVE" text={text} setText={setText} />;
  }
  await act(async () => root.render(<SettingsDraft />));
  const taskZone = container.querySelector<HTMLInputElement>('[aria-label="Daily task budget timezone"]')!;
  expect(taskZone.placeholder).toMatch(/^Suggested: /);
  expect(taskZone.value).toBe('');
  expect(draft()).toEqual({ overlay });
  const taskUtc = [...taskZone.closest('[role="group"]')!.querySelectorAll('button')].find(item => item.textContent === 'Use UTC')!;
  await click(taskUtc);
  expect(draft().overlay.bestie).toEqual({
    learning: { budgetTimezone: 'Europe/Paris' }, execution: { dailyLimits: { requests: 10, timezone: 'UTC' } },
  });
});
