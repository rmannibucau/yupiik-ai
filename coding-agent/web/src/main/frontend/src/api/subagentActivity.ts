import { eventsToBlocks } from './eventLog';
import { TAIL_LIMIT, type WebEvent } from './useSessionStream';
import { summarizeArgs } from '../lib/toolOutput';
import { isToolVisuallyFailed } from '../lib/toolPresentation';

export const ACTIVITY_LINE_CHARS = 240;
export const ACTIVITY_LINES = 4;
export type ActivityAgent = { id: string; name: string; model?: string; speakerLabel?: string; output: string; outputWithoutThinking: string };
const lifecycle = new Set(['subagent-started', 'subagent-invocation-changed', 'subagent-completed']);
export const isSubagentLifecycle = (event: WebEvent) => !!event.subagentId && lifecycle.has(event.type);
const rawFeed = new Set(['feedback-started', 'text-delta', 'text-reset', 'thinking-delta', 'tool-started',
  'tool-stream', 'tool-diagnostic', 'tool-finished', 'tool-files-changed', 'turn-done', 'turn-cancelled',
  'error', 'notice', 'status', 'pause']);
export const isSubagentFeedback = (event: WebEvent) => !!event.subagentId && rawFeed.has(event.type);
type OutputKind = { output?: string; outputWithoutThinking?: string };

/** Display-only filtering: never mutate SSE history or remove lifecycle/report cards. */
export function rollingTranscript(events: WebEvent[]): WebEvent[] {
  return events.filter(event => !isSubagentFeedback(event));
}

/** Project replay events through the same invocation guard and bounded tails as live SSE. */
export function activeRecentOutput(events: WebEvent[]): ActivityAgent[] {
  const buffer = new SubagentActivityBuffer();
  for (const event of events) { buffer.accept(event); }
  return buffer.snapshot();
}

function appendRecentOutput(agent: ActivityAgent, event: WebEvent, kinds: Map<string, OutputKind>): void {
  if (event.subagentName) { agent.name = event.subagentName; }
  if (typeof event.data?.model === 'string') { agent.model = event.data.model; }
  if (!agent.speakerLabel && typeof event.data?.speakerLabel === 'string') { agent.speakerLabel = event.data.speakerLabel; }
  if (event.type === 'text-reset') {
    agent.output = ''; agent.outputWithoutThinking = ''; kinds.delete(agent.id); return;
  }
  let output: unknown;
  switch (event.type) {
    case 'text-delta': case 'thinking-delta': case 'notice': case 'status': case 'error':
      output = event.message; break;
    case 'tool-started': {
      const args = event.data?.args;
      const summary = summarizeArgs(typeof args === 'string' ? args : undefined);
      output = [event.message === 'bash' && summary ? '$' : event.message, summary]
        .filter(Boolean).join(' ').replace(/\s+/g, ' ').slice(0, ACTIVITY_LINE_CHARS);
      break;
    }
    // Successful raw output and in-flight diagnostics belong in the full detail view only.
    case 'tool-finished': output = failedToolExcerpt(event); break;
    default: return;
  }
  if (typeof output !== 'string' || !output) { return; }
  const kind = kinds.get(agent.id) ?? {};
  for (const field of ['output', 'outputWithoutThinking'] as const) {
    if (field === 'outputWithoutThinking' && event.type === 'thinking-delta') { continue; }
    const continuation = kind[field] === event.type && (event.type === 'text-delta' || event.type === 'thinking-delta');
    const separator = continuation ? '' : (agent[field] ? '\n' : '');
    // Bound before splitting, even for multi-megabyte single fragments. Preserve actual tail text.
    agent[field] = (agent[field] + separator + output.slice(-ACTIVITY_LINES * ACTIVITY_LINE_CHARS))
      .slice(-ACTIVITY_LINES * ACTIVITY_LINE_CHARS).split('\n').slice(-ACTIVITY_LINES)
      .map(line => line.slice(-ACTIVITY_LINE_CHARS)).join('\n');
    kind[field] = event.type;
  }
  kinds.set(agent.id, kind);
}

function failedToolExcerpt(event: WebEvent): string {
  const data = event.data ?? {};
  const raw = data.output;
  let structured = raw;
  if (typeof raw === 'string' && raw.trimStart().startsWith('{')) {
    try { structured = JSON.parse(raw); } catch { /* Plain results need not be JSON. */ }
  }
  const result = structured && typeof structured === 'object' && !Array.isArray(structured)
    ? structured as Record<string, unknown> : {};
  // BashTool returns ToolResult.ok even for nonzero exits, with this terminal footer.
  const footer = event.message === 'bash' && typeof raw === 'string'
    ? /(?:^|\n)Exit code: (-?\d+)(?:\r?\n)?$/.exec(raw.slice(-128)) : null;
  const exitCode = data.exitCode ?? result.exitCode ?? (footer ? Number(footer[1]) : undefined);
  const failed = isToolVisuallyFailed({ kind: 'tool', name: event.message ?? '', content: '', state: 'done',
    success: data.success !== false, pending: data.pending === true, output: typeof raw === 'string' ? raw : '' })
    || (data.pending !== true && typeof exitCode === 'number' && exitCode !== 0);
  if (!failed) { return ''; }
  const excerpt = [data.stderr, result.stderr, data.result, result.result, raw]
    .find(value => typeof value === 'string' && value.trim());
  const lines = typeof excerpt === 'string' ? diagnosticLines(excerpt) : [];
  const status = typeof exitCode === 'number' ? ` (exit ${exitCode})` : '';
  return [`${(event.message || 'Tool').slice(0, 180)} failed${status}`, ...lines].join('\n');
}

/** Bound work for huge logs, but inspect both ends rather than just setup chatter. */
function diagnosticLines(output: string): string[] {
  const window = 64 * 1024;
  const inspected = output.length <= 2 * window ? output
    : `${output.slice(0, window)}\n${output.slice(-window)}`;
  const lines = inspected.split(/\r?\n/).map(line => line.trim()).filter(line => line
    && !/^Exit code: -?\d+$/.test(line));
  const generic = /BUILD FAILURE|Failed to execute goal|For more information|refer to|re-run|\b\d+ errors?\b|\b\d+ failures?\b/i;
  const error = /\berror\b|\bfatal\b|\bexception\b|\b\w+(?:Error|Exception):|cannot find|not found|permission denied|no such file|assertion|timed out|\bfailed\b/i;
  const useful = lines.filter(line => error.test(line) && !generic.test(line));
  if (useful.length === 1) {
    const context = lines[lines.indexOf(useful[0]) + 1];
    if (context && !generic.test(context)) { useful.push(context); }
  }
  // A failure consumes at most three lines, leaving the fourth for its command.
  return (useful.length ? useful : lines.filter(line => !generic.test(line)))
    .slice(0, ACTIVITY_LINES - 2).map(line => line.slice(0, ACTIVITY_LINE_CHARS));
}

/** Retain each surviving slot; fill holes from the oldest hidden child, without shuffling survivors. */
export function reconcileSlots(previous: string[], active: string[], count: number): string[] {
  const limit = Math.min(count, active.length);
  const slots = previous.slice(0, limit).map(id => active.includes(id) ? id : '');
  while (slots.length < limit) { slots.push(''); }
  const hidden = active.filter(id => !slots.includes(id));
  return slots.map(id => id || hidden.shift()!);
}

export function rotateSlots(current: string[], active: string[], count: number, direction: number): string[] {
  if (!active.length || count <= 0) { return []; }
  const start = active.indexOf(current[0]);
  const offset = (Math.max(0, start) + direction * Math.min(count, active.length) + active.length) % active.length;
  return Array.from({ length: Math.min(count, active.length) }, (_, index) => active[(offset + index) % active.length]);
}

/** Live SSE companion to the paged transcript. Terminal children retain only bounded lifecycle tombstones. */
export class SubagentActivityBuffer {
  private readonly children = new Map<string, { marker: WebEvent; agent: ActivityAgent }>();
  private readonly tombstones = new Map<string, WebEvent>();
  private readonly kinds = new Map<string, OutputKind>();

  accept(event: WebEvent): void {
    const id = event.subagentId;
    if (!id) { return; }
    const previous = this.children.get(id);
    if (lifecycle.has(event.type)) {
      const priorMarker = previous?.marker ?? this.tombstones.get(id);
      const markers = priorMarker ? [priorMarker, event] : [event];
      const card = eventsToBlocks(markers).find(block => block.kind === 'subagent');
      if (card?.kind !== 'subagent') { return; }
      // Canonical markers deliberately retain neither task/report text nor output.
      const marker: WebEvent = { sessionId: event.sessionId, subagentId: id, subagentName: card.name,
        type: card.invocation === undefined ? 'subagent-started' : 'subagent-invocation-changed',
        data: { state: card.state === 'done' ? 'succeeded' : card.state, invocation: card.invocation,
          subagentName: card.name, model: card.model, speakerLabel: card.speakerLabel } };
      if (card.state !== 'running' && card.state !== 'continuing') {
        // Legacy completions need a terminal marker too, not a synthetic start.
        if (card.invocation === undefined) {
          marker.type = 'subagent-completed';
          marker.data = { ...marker.data, success: card.state !== 'failed', cancelled: card.state === 'cancelled' };
        }
        this.children.delete(id); this.kinds.delete(id);
        this.tombstones.set(id, marker);
        while (this.tombstones.size > TAIL_LIMIT) { this.tombstones.delete(this.tombstones.keys().next().value!); }
        return;
      }
      const restarted = card.invocation !== previous?.marker.data?.invocation;
      if (restarted) { this.kinds.delete(id); }
      this.tombstones.delete(id);
      this.children.set(id, { marker, agent: { id, name: card.name, model: card.model, speakerLabel: card.speakerLabel,
        output: restarted ? '' : previous?.agent.output ?? '',
        outputWithoutThinking: restarted ? '' : previous?.agent.outputWithoutThinking ?? '' } });
      return;
    }
    if (!previous) { return; }
    appendRecentOutput(previous.agent, event, this.kinds);
  }

  snapshot(): ActivityAgent[] {
    return [...this.children.values()].map(child => ({ ...child.agent }));
  }
}
