import { advancesInvocation, eventsToBlocks, subagentInvocation, type Block } from './eventLog';
import { isSubagentFeedback, isSubagentLifecycle } from './subagentActivity';
import type { WebEvent } from './useSessionStream';

type IdFor = (event: WebEvent, kind: Block['kind']) => string;
type Child = {
  markers: WebEvent[];
  runs: WebEvent[][];
  invocation?: NonNullable<ReturnType<typeof subagentInvocation>>;
  terminal: boolean;
};

/** Each child has its own reducer lane, and a new invocation cannot finish the old one's tools. */
export function inlineSubagentTranscript(events: WebEvent[], idFor: IdFor): Block[] {
  const clear = events.findLastIndex(event => event.type === 'web-command' && event.data?.command === 'clear');
  const parent: WebEvent[] = [];
  const children = new Map<string, Child>();
  const positions = new Map<WebEvent, number>();
  const ranked: Block[] = [];
  const rank = new Map<string, number>();
  const captureId: IdFor = (event, kind) => {
    const id = idFor(event, kind);
    rank.set(id, positions.get(event)!);
    return id;
  };
  for (let index = clear + 1; index < events.length; index++) {
    const event = events[index];
    positions.set(event, index);
    if (!event.subagentId) {
      parent.push(event);
      continue;
    }
    const lifecycle = isSubagentLifecycle(event);
    if (!lifecycle && (!isSubagentFeedback(event) || event.type === 'status' || event.type === 'pause')) {
      continue; // Telemetry and transient status aren't transcript content.
    }
    const key = JSON.stringify([event.sessionId, event.subagentId]);
    let child = children.get(key);
    const marker = event.type === 'subagent-invocation-changed' ? subagentInvocation(event) : undefined;
    if (event.type === 'subagent-invocation-changed' && (!marker || !advancesInvocation(marker, child?.invocation))) {
      continue;
    }
    if (!child) {
      child = { markers: [], runs: [[]], terminal: false };
      children.set(key, child);
    }
    const run = child.runs[child.runs.length - 1];
    if (!lifecycle) {
      if (!child.terminal) {
        run.push(event);
      }
      continue;
    }
    const boundary = { type: 'turn-cancelled', sessionId: event.sessionId };
    if (marker) {
      if (child.invocation ? marker.invocation !== child.invocation.invocation : child.terminal) {
        if (!child.terminal) {
          run.push(boundary);
        }
        child.runs.push([]);
      }
      child.invocation = marker;
      child.terminal = marker.state !== 'running' && marker.state !== 'continuing';
    } else if (child.invocation || child.terminal) {
      continue; // Unversioned markers cannot supersede authoritative invocation state.
    } else {
      child.terminal = event.type === 'subagent-completed';
    }
    child.markers.push(event);
    if (child.terminal) {
      child.runs[child.runs.length - 1].push(boundary);
    }
  }
  const place = (block: Block) => { ranked[rank.get(block.id!)!] = block; };
  eventsToBlocks(parent, captureId).forEach(place);
  for (const child of children.values()) {
    // A paged window or a clear can omit the start marker. Label surviving output from its actor,
    // without borrowing the parent's speaker identity or inserting anything into the event log.
    if (child.markers.length === 0) {
      const first = child.runs[0][0];
      const start = { ...first, type: 'subagent-started', message: '', data: { subagentName: first.subagentName } };
      positions.set(start, positions.get(first)!);
      child.markers.push(start);
    }
    const [card] = eventsToBlocks(child.markers, captureId);
    if (card?.kind === 'subagent') {
      card.transcript = child.runs.flatMap((run, index) => eventsToBlocks(run, undefined, true).map(block => ({
        ...block, id: `${card.id}:${index}:${block.id}`,
      })));
      place(card);
    }
  }
  return ranked.filter(Boolean);
}
