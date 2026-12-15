import { expect, it } from 'vitest';
import { compactTimestampFormatter } from './LocalTimestamp';

it('uses locale date conventions and converts to the requested time zone', () => {
  const date = new Date('2026-12-14T09:16:34.094Z');
  expect(compactTimestampFormatter('nl-NL', 'Europe/Amsterdam')(date)).toBe('14-12-2026 10:16:34');
  expect(compactTimestampFormatter('en-GB', 'Europe/Paris')(date)).toBe('14/12/2026 10:16:34');
  expect(compactTimestampFormatter('en-US', 'America/New_York')(date).replace(/\s/g, ' ')).toBe('12/14/2026 04:16:34 AM');
});

it('uses the daylight-saving offset at the given instant', () => {
  const date = new Date('2026-07-14T23:16:34Z');
  expect(compactTimestampFormatter('nl-NL', 'Europe/Amsterdam')(date)).toBe('15-07-2026 01:16:34');
});
