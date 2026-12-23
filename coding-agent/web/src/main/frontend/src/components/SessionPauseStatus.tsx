import { useEffect, useState } from 'react';
import type { SessionPauses } from '../api/sessionPauses';

export function SessionPauseStatus({ pauses }: { pauses?: SessionPauses }) {
  const [now, setNow] = useState(Date.now);
  const waiting = !!pauses?.waits.length;
  useEffect(() => {
    if (!waiting) { return; }
    const tick = () => setNow(Date.now());
    tick();
    const timer = window.setInterval(tick, 1000);
    return () => window.clearInterval(timer);
  }, [waiting]);
  if (!pauses || (!waiting && !pauses.limit)) { return null; }
  return <section aria-label="Provider activity" className="max-h-[25vh] shrink-0 overflow-y-auto border-t px-4 py-1 text-xs"
    style={{ borderColor: 'var(--yca-border)' }}>
    {pauses.waits.map(wait => {
      const elapsedMs = Math.max(0, now - wait.since);
      return <div key={wait.subagentId ?? ''} style={{ color: 'var(--yca-accent)' }}>
        {wait.subagentId && <strong>{wait.subagentName || wait.subagentId}: </strong>}
        {wait.message}
        <span className="opacity-80"> · {Math.floor(elapsedMs / 1000)}s elapsed
          {wait.durationMs > 0 && ` · ${Math.max(0, Math.ceil((wait.durationMs - elapsedMs) / 1000))}s remaining`}
        </span>
      </div>;
    })}
    {pauses.limit && <div style={{ color: 'var(--yca-muted)' }}>
      {pauses.limit.subagentId && <strong>{pauses.limit.subagentName || pauses.limit.subagentId}: </strong>}
      {pauses.limit.message}
    </div>}
  </section>;
}
