import type { WebEvent } from './useSessionStream';

const waitLabels = {
  ADMISSION: 'Waiting for a slot',
  RESPONSE: 'Waiting for first output',
  RETRY: 'Waiting to retry',
  THROTTLE: 'Throttled',
};

type PauseMessage = { subagentId?: string; subagentName?: string; message: string };
export type SessionWait = PauseMessage & { since: number; durationMs: number };
export type SessionPauses = { waits: SessionWait[]; limit?: PauseMessage };

/** Live state, independent of transcript pagination and its rotating display window. */
export class SessionPauseBuffer {
  private readonly waits = new Map<string, SessionWait>();
  private limit?: PauseMessage;

  resetWaits(): void {
    this.waits.clear();
  }

  accept(event: WebEvent): boolean {
    const subagentId = event.subagentId || undefined;
    const key = subagentId ?? '';
    if (event.type === 'pause') {
      const { kind, since, durationMs } = event.data ?? {};
      const subagentName = event.subagentName || this.waits.get(key)?.subagentName;
      if (kind === 'CLEAR') {
        return this.waits.delete(key);
      } else if (kind === 'LIMIT') {
        this.limit = { subagentId, subagentName, message: event.message || 'Learned provider limit' };
        return true;
      } else if (typeof kind === 'string' && Object.hasOwn(waitLabels, kind)) {
        this.waits.set(key, {
          subagentId, subagentName,
          message: event.message || waitLabels[kind as keyof typeof waitLabels],
          since: typeof since === 'number' && Number.isFinite(since) ? since : Date.now(),
          durationMs: typeof durationMs === 'number' && Number.isFinite(durationMs) ? durationMs : 0,
        });
        return true;
      }
    } else if (event.type === 'turn-done' || event.type === 'turn-cancelled' || event.type === 'error') {
      return this.waits.delete(key);
    } else if (subagentId && (event.type === 'subagent-completed' ||
        (event.type === 'subagent-invocation-changed' && event.data?.state !== 'running' && event.data?.state !== 'continuing'))) {
      return this.waits.delete(key);
    }
    return false;
  }

  snapshot(): SessionPauses {
    return { waits: [...this.waits.values()], limit: this.limit };
  }
}
