import React, { createContext, useCallback, useContext, useId, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import type { Element } from 'hast';
import { call } from '../api/rpc';

export type LocalFilePreview = {
  path: string;
  offset: number;
  lines: string[];
  startLine: number | null;
  endLine: number | null;
  hasPrevious: boolean;
  hasNext: boolean;
  error: string | null;
};
type OpenPreview = (target: string) => void;
const PreviewContext = createContext<OpenPreview | null>(null);

export function LocalFileLink({ node, children, ...props }: React.ComponentProps<'a'> & { node?: Element }) {
  const open = useContext(PreviewContext);
  const target = node?.properties?.['data-local-file-target'] ?? node?.properties?.dataLocalFileTarget;
  if (typeof target === 'string') {
    if (!open) {
      return <span className="yca-local-file-inert">{children}</span>;
    }
    return <button type="button" className="yca-local-file-link" title={target} onClick={() => open(target)}>{children}</button>;
  }
  return <a {...props} target="_blank" rel="noopener noreferrer">{children}</a>;
}

export function LocalFilePreviewProvider({ sessionId, suspended = false, children }: { sessionId?: string; suspended?: boolean; children: React.ReactNode }) {
  // A new session gets a new owner: pending promises can never populate another session's dialog.
  return <SessionPreview key={sessionId ?? ''} sessionId={sessionId} suspended={suspended}>{children}</SessionPreview>;
}

function SessionPreview({ sessionId, suspended, children }: { sessionId?: string; suspended: boolean; children: React.ReactNode }) {
  const generation = useRef(0);
  const [state, setState] = useState<{ target: string; loading: boolean; preview?: LocalFilePreview; error?: string }>();
  useLayoutEffect(() => () => { generation.current++; }, []);
  const close = useCallback(() => {
    generation.current++;
    setState(undefined);
  }, []);
  const load = useCallback((target: string, offset?: number) => {
    if (!sessionId) {
      return;
    }
    const request = ++generation.current;
    setState({ target, loading: true });
    void call<LocalFilePreview>('session.filePreview', { id: sessionId, target, offset: offset ?? null }).then(preview => {
      if (request === generation.current) {
        setState({ target, loading: false, preview });
      }
    }, () => {
      if (request === generation.current) {
        setState({ target, loading: false, error: 'Unable to load file preview.' });
      }
    });
  }, [sessionId]);
  return <PreviewContext.Provider value={sessionId ? load : null}>
    <div style={{ display: 'contents' }} inert={!!state && !suspended}>{children}</div>
    {/* Sandbox approvals must remain usable while the preview RPC waits for permission. */}
    {state && !suspended && <PreviewDialog target={state.target} loading={state.loading} preview={state.preview} error={state.error}
      close={close} page={offset => load(state.target, offset)} />}
  </PreviewContext.Provider>;
}

function PreviewDialog({ target, loading, preview, error, close, page }: {
  target: string; loading: boolean; preview?: LocalFilePreview; error?: string;
  close: () => void; page: (offset: number) => void;
}) {
  const titleId = useId();
  const dialog = useRef<HTMLDivElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => {
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    closeButton.current?.focus();
    const focusable = () => Array.from(dialog.current?.querySelectorAll<HTMLElement>('button:not(:disabled), [tabindex="0"]') ?? []);
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopImmediatePropagation();
        close();
      } else if (event.key === 'Tab') {
        const elements = focusable();
        const index = elements.indexOf(document.activeElement as HTMLElement);
        if (event.shiftKey && index <= 0 || !event.shiftKey && (index < 0 || index === elements.length - 1)) {
          event.preventDefault();
          (event.shiftKey ? elements.at(-1) : elements[0])?.focus();
        }
      }
    };
    const onFocus = (event: FocusEvent) => {
      if (!dialog.current?.contains(event.target as Node)) {
        closeButton.current?.focus();
      }
    };
    document.addEventListener('keydown', onKey, true);
    document.addEventListener('focusin', onFocus);
    return () => {
      document.removeEventListener('keydown', onKey, true);
      document.removeEventListener('focusin', onFocus);
      // Wait until React has removed the background's inert attribute and the portal.
      queueMicrotask(() => {
        if (previous?.isConnected && !document.querySelector('[aria-modal="true"]')) {
          previous.focus();
        }
      });
    };
  }, [close]);
  return createPortal(<div className="yca-file-preview-backdrop" onClick={event => {
    if (event.target === event.currentTarget) {
      close();
    }
  }}>
    <div ref={dialog} role="dialog" aria-modal="true" aria-labelledby={titleId} className="yca-file-preview">
      <header><h2 id={titleId}>{preview?.path ?? target}</h2><button type="button" ref={closeButton} onClick={close}>Close</button></header>
      {loading && <p role="status">Loading file preview...</p>}
      {(error || preview?.error) && <p role="alert">{error ?? `File preview unavailable: ${preview?.error}`}</p>}
      {!loading && preview && !preview.error && <>
        <pre className="yca-file-preview-source" tabIndex={0} aria-label="File source"><code>{preview.lines.map((line, index) => {
          const number = preview.offset + index + 1;
          const selected = preview.startLine != null && number >= preview.startLine && number <= (preview.endLine ?? preview.startLine);
          return <span className="yca-file-preview-line" data-selected={selected || undefined} key={number}>
            <span className="yca-file-preview-number" aria-hidden="true">{number}</span><span>{line}{'\n'}</span>
          </span>;
        })}</code></pre>
        {preview.lines.length === 0 && <p>Empty file.</p>}
        <nav aria-label="File preview pages">
          <button type="button" disabled={!preview.hasPrevious} onClick={() => page(Math.max(0, preview.offset - 400))}>Previous</button>
          <span>{preview.lines.length ? `${preview.offset + 1}-${preview.offset + preview.lines.length}` : '0'} lines</span>
          <button type="button" disabled={!preview.hasNext} onClick={() => page(preview.offset + preview.lines.length)}>Next</button>
        </nav>
      </>}
    </div>
  </div>, document.body);
}
