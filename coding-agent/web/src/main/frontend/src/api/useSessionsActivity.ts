import { useEffect, useState } from 'react';
import { call } from './rpc';

export type SessionActivity = { id: string; state: 'APPROVAL' | 'QUESTION' | 'WAITING' | 'WORKING'; message: string };
export type SessionsActivity = ReadonlyMap<string, SessionActivity>;

const empty: SessionsActivity = new Map();
const pollMs = 5_000;

/** One lightweight feed for visible off-stream indicators, not an SSE connection per tab. */
export function useSessionsActivity(enabled: boolean): SessionsActivity {
  const [activity, setActivity] = useState(empty);
  useEffect(() => {
    if (!enabled) {
      setActivity(empty);
      return;
    }
    let disposed = false;
    let inFlight = false;
    let timer: number | undefined;
    const poll = async () => {
      if (disposed || document.hidden || inFlight) { return; }
      inFlight = true;
      try {
        const result = await call<SessionActivity[]>('sessions.activity', {});
        if (!disposed && Array.isArray(result)) {
          setActivity(new Map(result.map(entry => [entry.id, entry])));
        }
      } catch {
        // Informational only: a transient failure must not break session navigation.
      } finally {
        inFlight = false;
        if (!disposed && !document.hidden) {
          timer = window.setTimeout(() => { void poll(); }, pollMs);
        }
      }
    };
    const refresh = () => {
      window.clearTimeout(timer);
      void poll();
    };
    document.addEventListener('visibilitychange', refresh);
    refresh();
    return () => {
      disposed = true;
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [enabled]);
  return enabled ? activity : empty;
}
