import { useEffect, useRef, useState, type RefObject } from 'react';

export type TranscriptHistory = {
  loadEarlier: () => void | Promise<void>;
  canLoadEarlier: () => boolean;
  cancelAnchor: () => void;
};

/** Viewport-relative prompt navigation. Never scroll ancestors of the transcript. */
export function UserMessageNavigation({ viewportRef, historyRef, onNavigate, disabled, revision }: {
  viewportRef: RefObject<HTMLDivElement | null>;
  historyRef: RefObject<TranscriptHistory | null>;
  onNavigate: () => void;
  disabled: boolean;
  revision: unknown;
}) {
  const [available, setAvailable] = useState({ previous: false, next: false });
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const loadingRef = useRef(false);
  const activeRef = useRef(false);
  // The last prompt may be too close to the tail to reach the top. Remember that jump only while
  // the viewport stays put, so Next does not repeatedly select the same bottom-clamped prompt.
  const selectedRef = useRef<{ node: HTMLElement; top: number } | null>(null);

  const targets = () => {
    const viewport = viewportRef.current;
    if (!viewport) {
      return { previous: undefined, next: undefined };
    }
    const nodes = [...viewport.querySelectorAll<HTMLElement>('[data-yca-kind="user"]')];
    const selected = selectedRef.current;
    const selectedIndex = selected?.node.isConnected && Math.abs(selected.top - viewport.scrollTop) <= 1
      ? nodes.indexOf(selected.node) : -1;
    if (selectedIndex >= 0) {
      return { previous: nodes[selectedIndex - 1], next: nodes[selectedIndex + 1] };
    }
    const top = viewport.getBoundingClientRect().top + viewport.clientTop + (parseFloat(getComputedStyle(viewport).paddingTop) || 0);
    return {
      previous: nodes.filter((node) => node.getBoundingClientRect().top < top - 1).at(-1),
      next: nodes.find((node) => node.getBoundingClientRect().top > top + 1),
    };
  };
  const refresh = () => {
    const { previous, next } = targets();
    const value = { previous: !!previous || !!historyRef.current?.canLoadEarlier(), next: !!next };
    setAvailable((old) => old.previous === value.previous && old.next === value.next ? old : value);
  };

  useEffect(() => {
    activeRef.current = true;
    const viewport = viewportRef.current;
    if (!viewport) {
      return () => { activeRef.current = false; };
    }
    const resetSelection = () => { selectedRef.current = null; refresh(); };
    const observer = new MutationObserver(refresh);
    observer.observe(viewport, { childList: true, subtree: true, characterData: true });
    const resize = new ResizeObserver(refresh);
    resize.observe(viewport);
    if (viewport.firstElementChild) {
      resize.observe(viewport.firstElementChild);
    }
    viewport.addEventListener('scroll', refresh);
    for (const event of ['wheel', 'touchmove', 'pointerdown', 'keydown']) {
      viewport.addEventListener(event, resetSelection);
    }
    refresh();
    return () => {
      activeRef.current = false;
      observer.disconnect();
      resize.disconnect();
      viewport.removeEventListener('scroll', refresh);
      for (const event of ['wheel', 'touchmove', 'pointerdown', 'keydown']) {
        viewport.removeEventListener(event, resetSelection);
      }
    };
  }, [viewportRef, historyRef]);
  useEffect(refresh, [revision, disabled]);

  const navigate = async (direction: 'previous' | 'next') => {
    if (loadingRef.current || disabled) {
      return;
    }
    onNavigate();
    setError('');
    loadingRef.current = true;
    try {
      let target = targets()[direction];
      while (!target && direction === 'previous' && historyRef.current?.canLoadEarlier()) {
        setLoading(true);
        const viewport = viewportRef.current;
        // A failed/empty server page must stop rather than spin or repeatedly issue RPCs.
        const progress = () => [...(viewport?.querySelectorAll<HTMLElement>('[data-yca-message-id]') ?? [])]
          .map((node) => node.dataset.ycaMessageId).join('\n');
        const before = progress();
        await historyRef.current.loadEarlier();
        // History publication and React commits can follow the RPC by a frame. Measure only after
        // the new DOM has been laid out (also lets EventLog restore its pagination anchor first).
        await new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
        if (!activeRef.current) {
          return;
        }
        target = targets()[direction];
        if (!target && before === progress()) {
          if (historyRef.current?.canLoadEarlier()) {
            setError('Unable to load an earlier user message. Try again.');
          }
          break;
        }
      }
      const viewport = viewportRef.current;
      if (target && viewport && activeRef.current) {
        historyRef.current?.cancelAnchor();
        const padding = parseFloat(getComputedStyle(viewport).paddingTop) || 0;
        viewport.scrollTop += target.getBoundingClientRect().top - viewport.getBoundingClientRect().top - viewport.clientTop - padding;
        selectedRef.current = { node: target, top: viewport.scrollTop };
      }
    } catch {
      if (activeRef.current) {
        setError('Unable to load an earlier user message. Try again.');
      }
    } finally {
      loadingRef.current = false;
      if (activeRef.current) {
        setLoading(false);
        refresh();
      }
    }
  };

  return <span className="inline-flex items-center gap-0.5" role="group" aria-label="User message navigation" aria-busy={loading}>
    <button type="button" aria-label="Previous user message" title="Previous user message"
      disabled={disabled || loading || !available.previous} onClick={() => { void navigate('previous'); }}
      className="rounded px-1.5 hover:bg-white/5 disabled:opacity-40">{loading ? '...' : '\u2191'}</button>
    <button type="button" aria-label="Next user message" title="Next user message"
      disabled={disabled || loading || !available.next} onClick={() => { void navigate('next'); }}
      className="rounded px-1.5 hover:bg-white/5 disabled:opacity-40">{'\u2193'}</button>
    {error && <span role="status" className="text-xs" style={{ color: 'var(--yca-warning)' }}>{error}</span>}
  </span>;
}
