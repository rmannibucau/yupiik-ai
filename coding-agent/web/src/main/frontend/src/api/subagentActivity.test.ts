import { describe, expect, it } from 'vitest';
import { activeRecentOutput, ACTIVITY_LINE_CHARS, SubagentActivityBuffer } from './subagentActivity';
import { eventsToBlocks } from './eventLog';
import type { WebEvent } from './useSessionStream';

const event = (type: string, message = '', data: Record<string, unknown> = {}): WebEvent =>
  ({ sessionId: 'parent', subagentId: 'a', subagentName: 'Worker', type, message, data });

function project(events: WebEvent[]): string {
  const buffer = new SubagentActivityBuffer();
  events.forEach(entry => buffer.accept(entry));
  expect(buffer.snapshot()).toEqual(activeRecentOutput(events));
  return buffer.snapshot()[0].output;
}

describe('compact subagent activity projection', () => {
  it('keeps assistant messages and useful tool args without successful output or diagnostic noise', () => {
    const events = [event('subagent-started'), event('text-delta', 'Checking files'),
      event('tool-started', 'grep', { ordinal: 1, args: JSON.stringify({ pattern: 'TODO', path: 'src', limit: 50 }) }),
      event('tool-stream', 'grep', { fragment: 'huge raw output' }),
      event('tool-diagnostic', 'grep', { detail: 'internal detail' }),
      event('tool-finished', 'grep', { ordinal: 1, success: true, output: 'huge raw output' }),
      event('tool-started', 'read', { args: JSON.stringify({ path: 'src/main.ts' }) }),
      event('tool-started', 'bash', { args: JSON.stringify({ command: 'npm test\n-- --run', workdir: '/project' }) })];
    expect(project(events)).toBe('Checking files\ngrep TODO src\nread src/main.ts\n$ npm test -- --run /project');
    const detail = eventsToBlocks(events).find(block => block.kind === 'tool');
    expect(detail).toEqual(expect.objectContaining({ output: 'huge raw output', success: true }));
  });

  it.each([
    { success: false, stderr: '\n preferred error\n\n second line\n', output: 'not preferred' },
    { success: false, output: { stderr: 'preferred error\nsecond line', result: 'not preferred' } },
    { success: false, output: JSON.stringify({ stderr: 'preferred error\nsecond line', result: 'not preferred' }) },
    { success: false, stderr: ' ', output: 'preferred error\nsecond line' },
    { success: false, result: 'preferred error\nsecond line', output: 'not preferred' },
  ])('prefers structured stderr, otherwise the result, without blank padding (%j)', data => {
    expect(project([event('subagent-started'), event('tool-finished', 'bash', data)]))
      .toBe('bash failed\npreferred error\nsecond line');
  });

  it('shows shell failures even when execution succeeded and ignores pending results', () => {
    const start = [event('subagent-started'), event('tool-started', 'bash', { args: '{"command":"false"}' })];
    expect(project([...start, event('tool-finished', 'bash', { success: true, output: 'error\nExit code: 1' })]))
      .toBe('$ false\nbash failed (exit 1)\nerror');
    expect(project([...start, event('tool-finished', 'bash', { success: false, pending: true, output: 'waiting' })]))
      .toBe('$ false');
    expect(project([...start, event('tool-finished', 'bash', { success: true, output: { exitCode: 2, stderr: 'bad' } })]))
      .toBe('$ false\nbash failed (exit 2)\nbad');
  });

  it('bounds failure excerpts to three unpadded lines and each line to the existing limit', () => {
    const output = project([event('subagent-started'), event('text-delta', 'old text'),
      event('tool-finished', 'read', { success: false, output: 'first\nsecond\nthird\nfourth\nfifth' })]);
    expect(output).toBe('old text\nread failed\nfirst\nsecond');
    expect(project([event('subagent-started'), event('tool-finished', 'read', { success: false, output: 'x'.repeat(100_000) })]))
      .toBe(`read failed\n${'x'.repeat(ACTIVITY_LINE_CHARS)}`);
    expect(project([event('subagent-started'), event('tool-finished', 'read', { success: false, output: '' })]))
      .toBe('read failed');
  });

  it.each([4_000, 200_000])('finds actual errors after %i chars of setup, keeping the associated command', size => {
    const output = 'Downloading dependencies...\n'.repeat(Math.ceil(size / 28))
      + '[ERROR] src/Main.java:42: error: cannot find symbol\n'
      + '[ERROR] symbol: method missing()\n'
      + '[INFO] BUILD FAILURE\n[ERROR] Failed to execute goal compiler:compile\n'
      + '[ERROR] For more information refer to the help page\nExit code: 1';
    expect(project([event('subagent-started'), event('text-delta', 'old text'),
      event('tool-started', 'bash', { args: JSON.stringify({ command: 'mvn compile', workdir: '/project' }) }),
      event('tool-finished', 'bash', { success: true, output })]))
      .toBe('$ mvn compile /project\nbash failed (exit 1)\n[ERROR] src/Main.java:42: error: cannot find symbol\n[ERROR] symbol: method missing()');
  });

  it('prefers stderr diagnostics over conflicting output and includes the known exit status', () => {
    expect(project([event('subagent-started'),
      event('tool-started', 'bash', { args: '{"command":"npm test"}' }),
      event('tool-finished', 'bash', { success: false, exitCode: 7,
        stderr: 'setup\nError: expected true but received false\nAssertionError: test failed\nBUILD FAILURE',
        output: 'Error: wrong source' })]))
      .toBe('$ npm test\nbash failed (exit 7)\nError: expected true but received false\nAssertionError: test failed');
  });

  it('separates streamed assistant text after a tool, preserving subsequent delta word boundaries', () => {
    const events = [event('subagent-started'), event('text-delta', 'Before'),
      event('tool-started', 'bash', { args: '{"command":"false"}' }),
      event('tool-finished', 'bash', { success: true, output: 'Error: broken\nExit code: 1' }),
      event('text-delta', 'Will'), event('text-delta', ' '), event('text-delta', 'retry')];
    expect(project(events)).toBe('$ false\nbash failed (exit 1)\nError: broken\nWill retry');
    expect(activeRecentOutput(events)[0].outputWithoutThinking).toBe(project(events));
  });

  it('keeps bare names for unknown or malformed arguments, never raw bodies', () => {
    expect(project([event('subagent-started'), event('tool-started', 'custom', { args: 'not json' }),
      event('tool-started', 'other', { args: '{"secretBody":"not useful"}' })])).toBe('custom\nother');
  });
});
