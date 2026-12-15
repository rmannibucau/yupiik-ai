import { useEffect, useState, type ReactNode } from 'react';
import { PageShell } from './PageShell';

/** Model-free bounded status view. The owning service supplies freshness, revision and accounting
 * semantics in T; this component never infers termination, scans storage or attaches a runtime.
 * Keep load stable (module function/useCallback). Render untrusted metadata as text, not HTML.
 */
export function SnapshotPage<T>({ title, load, refreshMillis = 2000, children }: {
  title: string;
  load: (signal: AbortSignal) => Promise<T>;
  refreshMillis?: number;
  children: (snapshot: T) => ReactNode;
}) {
  if (refreshMillis < 1000 || refreshMillis > 60000 || !Number.isFinite(refreshMillis)) {
    throw new Error('Snapshot refresh interval must be between 1 and 60 seconds');
  }
  const [state, setState] = useState<{ snapshot?: T; error?: string }>({});
  const [generation, setGeneration] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    let snapshot: T | undefined;
    setState({});
    const refresh = async () => {
      try {
        const next = await load(controller.signal);
        if (controller.signal.aborted) { return; }
        snapshot = next;
        setState({ snapshot });
      } catch (error) {
        if (controller.signal.aborted) { return; }
        setState({ snapshot, error: error instanceof Error ? error.message : 'Refresh failed' });
      }
      if (!controller.signal.aborted) {
        timer = setTimeout(refresh, refreshMillis);
      }
    };
    void refresh();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [load, refreshMillis, generation]);
  return <PageShell title={title}>
    <button onClick={() => setGeneration(value => value + 1)}>Refresh</button>
    {state.error && <p role="alert">Unavailable or stale: {state.error}</p>}
    {state.snapshot === undefined
      ? <p role="status">{state.error ? 'No snapshot available' : 'Loading...'}</p>
      : children(state.snapshot)}
  </PageShell>;
}
