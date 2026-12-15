import { useEffect, useMemo, useState } from 'react';
import type { WebEvent } from '../api/useSessionStream';
import { activeRecentOutput, reconcileSlots, rotateSlots, type ActivityAgent } from '../api/subagentActivity';

export function SubagentRecentOutput({ events, activityAgents, visibleAgents, showThinking = true }: { events: WebEvent[]; activityAgents?: ActivityAgent[]; visibleAgents: number; showThinking?: boolean }) {
  const agents = useMemo(() => activityAgents ?? activeRecentOutput(events), [events, activityAgents]);
  const activeKey = JSON.stringify(agents.map(agent => agent.id));
  const active = useMemo<string[]>(() => JSON.parse(activeKey), [activeKey]);
  const [slots, setSlots] = useState<string[]>([]);
  const [paused, setPaused] = useState(false);
  const [hovering, setHovering] = useState(false);
  const [focused, setFocused] = useState(false);
  const interacting = hovering || focused;
  const overflow = visibleAgents > 0 && active.length > visibleAgents;
  useEffect(() => {
    setSlots(previous => reconcileSlots(previous, active, visibleAgents));
  }, [active, visibleAgents]);
  useEffect(() => {
    if (!overflow || paused || interacting) { return; }
    const timer = window.setInterval(() => {
      setSlots(previous => rotateSlots(reconcileSlots(previous, active, visibleAgents), active, visibleAgents, 1));
    }, 10_000);
    return () => window.clearInterval(timer);
  }, [active, visibleAgents, overflow, paused, interacting]);
  if (!visibleAgents || !agents.length) { return null; }
  const visible = reconcileSlots(slots, active, visibleAgents);
  const move = (direction: number) => {
    setPaused(true);
    setSlots(rotateSlots(visible, active, visibleAgents, direction));
  };
  return <section aria-label="Active subagent recent output" className="shrink-0 border-b px-3 py-2 text-xs"
    style={{ borderColor: 'var(--yca-border)', maxHeight: '35vh', overflow: 'auto', minWidth: 0 }}
    onPointerEnter={() => setHovering(true)} onPointerLeave={() => setHovering(false)}
    onFocusCapture={() => setFocused(true)} onBlurCapture={event => {
      if (!event.currentTarget.contains(event.relatedTarget as Node | null)) { setFocused(false); }
    }}>
    <header className="mb-1 flex flex-wrap items-center gap-2">
      <strong>Active subagents: {active.length} total, {visible.length} shown</strong>
      {overflow && <>
        <button type="button" onClick={() => move(-1)} aria-label="Previous subagent page">Previous</button>
        <button type="button" onClick={() => move(1)} aria-label="Next subagent page">Next</button>
        <button type="button" onClick={() => setPaused(value => !value)} aria-pressed={paused}>{paused ? 'Resume preview rotation' : 'Pause preview rotation'}</button>
        <span>{paused ? 'Preview rotation manually paused' : interacting ? 'Preview rotation paused while interacting' : 'Preview rotates every 10s'} - agents keep running</span>
      </>}
    </header>
    <div style={{ display: 'grid', alignItems: 'start', gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 20rem), 1fr))', gap: '0.5rem' }}>
      {visible.map(id => {
        const agent = agents.find(entry => entry.id === id)!;
        // Keep stream whitespace in the buffer (word boundaries can span deltas), not blank card rows.
        const output = (showThinking ? agent.output : agent.outputWithoutThinking)
          .split('\n').filter(line => line.trim()).join('\n');
        return <article key={id} data-agent-id={id} style={{ minWidth: 0 }}>
          <div className="truncate" title={[agent.name, agent.model, agent.speakerLabel].filter(Boolean).join(' - ')}>
            <strong>{agent.name}</strong>{agent.model && <span> - {agent.model}</span>}
            {agent.speakerLabel && <span> - {agent.speakerLabel}</span>}
          </div>
          {output && <pre style={{ margin: 0, whiteSpace: 'pre', overflow: 'hidden', maxHeight: '5em', lineHeight: '1.25em' }}>{output}</pre>}
        </article>;
      })}
    </div>
  </section>;
}
