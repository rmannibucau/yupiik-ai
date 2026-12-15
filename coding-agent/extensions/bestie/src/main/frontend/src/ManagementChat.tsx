import { useEffect, useRef, useState } from 'react';
import { ComposerPrimitive, useAui } from '@assistant-ui/react';
import { Link } from 'react-router';
import { BestieThread, BestieTranscript, type ChatMessage } from './BestieThread';
import { clearManagementConversation, confirmManagementProposal, managementChatAvailability, sendManagementMessage, type ChatReply } from './managementChatApi';

type ProposalStatus = 'confirmed' | 'unknown';
type TurnMessage = ChatMessage & { reply?: ChatReply };

export function ManagementChat({ canUseProject }: { canUseProject: boolean }) {
  const [availability, setAvailability] = useState<Awaited<ReturnType<typeof managementChatAvailability>>>();
  const [availabilityError, setAvailabilityError] = useState(false);
  const [check, setCheck] = useState(0);
  const [messages, setMessages] = useState<TurnMessage[]>([]);
  const [conversationId, setConversationId] = useState<string>();
  const [proposals, setProposals] = useState<Record<string, ProposalStatus>>({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const flight = useRef<AbortController>(undefined);
  const nextId = useRef(0);

  useEffect(() => {
    const controller = new AbortController();
    void managementChatAvailability(controller.signal).then(result => {
      if (!controller.signal.aborted) { setAvailability(result); }
    }).catch(() => {
      if (!controller.signal.aborted) { setAvailabilityError(true); }
    });
    return () => controller.abort();
  }, [check]);
  useEffect(() => () => flight.current?.abort(), []);

  const append = (role: ChatMessage['role'], text: string, reply?: ChatReply) => {
    const id = `management-${++nextId.current}`;
    setMessages(history => [...history, { id, role, texts: [text], reply }]);
  };
  const run = async (send: (signal: AbortSignal) => Promise<ChatReply>, options: { message: string } | { proposalKey: string }) => {
    if (!availability?.available || flight.current) { return; }
    const controller = new AbortController();
    flight.current = controller;
    setBusy(true); setError('');
    if ('message' in options) { append('user', options.message); }
    try {
      const reply = await send(controller.signal);
      if (controller.signal.aborted) { return; }
      setConversationId(reply.conversationId);
      append('assistant', reply.text, reply);
      if ('proposalKey' in options) { setProposals(previous => ({ ...previous, [options.proposalKey]: 'confirmed' })); }
    } catch {
      if (controller.signal.aborted) { return; }
      if ('proposalKey' in options) {
        setProposals(previous => ({ ...previous, [options.proposalKey]: 'unknown' }));
      } else {
        setError('No reply was received. The message may have reached Bestie; it was not resent.');
      }
    } finally {
      if (flight.current === controller) {
        flight.current = undefined;
        if (!controller.signal.aborted) { setBusy(false); }
      }
    }
  };

  const replies = new Map(messages.map(message => [message.id, message.reply]));
  const latestTurn = messages.findLast(message => message.role === 'user');
  return <section aria-label="Management chat" className="bestie-chat-panel">
    <header className="bestie-chat-heading"><div><h2>Management chat</h2>
      <p className="bestie-muted">Ask about Bestie activity, runs, and reports. Proposed actions require confirmation.</p>
      {availability?.available && (availability.provider || availability.model) && <p className="bestie-chat-route">
        {[availability.provider, availability.model].filter(Boolean).join(' / ')}</p>}
    </div></header>
    {!availability && (availabilityError ? <p role="alert">Could not check management chat. <button type="button" onClick={() => {
      setAvailabilityError(false); setCheck(attempt => attempt + 1);
    }}>Retry</button></p> : <p role="status">Checking management chat…</p>)}
    {availability?.available === false && <p>Management chat is not available for this account or instance.
      {canUseProject ? ' You can still use Project chat.' : ''}</p>}
    {availability?.available && <BestieThread messages={messages} busy={busy} onNew={async text => {
      const message = text.trim();
      if (message) { await run(signal => sendManagementMessage(message, conversationId, signal), { message }); }
    }}>
      <BestieTranscript empty="What would you like to know about Bestie?" busy={busy} card={id => {
        const reply = replies.get(id);
        if (!reply) { return null; }
        const { links, proposal } = reply;
        const key = proposal ? JSON.stringify([reply.conversationId, proposal.id]) : '';
        const status = proposals[key];
        return <>
          {links.length > 0 && <ul className="bestie-chat-report-links" aria-label="Reports">
            {links.map(({ label, url }, index) => <li key={`${url}:${index}`}>{url.startsWith('/')
              ? <Link to={url}>{label}</Link>
              : <a href={url} target="_blank" rel="noopener noreferrer">{label}</a>}</li>)}
          </ul>}
          {proposal && <section className="bestie-chat-proposal" aria-label="Proposed action">
            <p className="bestie-chat-route">Proposed action</p>
            <strong>{proposal.label}</strong><p>{proposal.description}</p>
            {status === 'confirmed' ? <p role="status">Confirmation received. See Bestie’s reply for the outcome.</p>
              : status === 'unknown' ? <p role="alert">Confirmation outcome unknown. Check the action’s status before trying again.</p>
              : reply.conversationId !== conversationId || (latestTurn && messages.indexOf(latestTurn) > messages.findIndex(message => message.id === id))
                ? <p>This action is no longer current.</p>
              : <button type="button" disabled={busy} onClick={() => {
                void run(signal => confirmManagementProposal(reply.conversationId, proposal.id, signal), { proposalKey: key });
              }}>Confirm action</button>}
          </section>}
        </>;
      }} />
      {error && <p role="alert">{error}</p>}
      <ManagementComposer busy={busy} hasHistory={messages.length > 0} onReset={() => {
        if (flight.current) { return; }
        setMessages([]); setConversationId(undefined); setProposals({}); setError('');
        if (!conversationId) { return; }
        const controller = new AbortController();
        flight.current = controller;
        setBusy(true);
        void clearManagementConversation(conversationId, controller.signal).catch(() => {
          if (!controller.signal.aborted) { setError('Conversation was cleared here, but Bestie could not confirm server-side removal.'); }
        }).finally(() => {
          if (flight.current === controller) {
            flight.current = undefined;
            if (!controller.signal.aborted) { setBusy(false); }
          }
        });
      }} />
    </BestieThread>}
  </section>;
}

function ManagementComposer({ busy, hasHistory, onReset }: { busy: boolean; hasHistory: boolean; onReset: () => void }) {
  const aui = useAui();
  return <ComposerPrimitive.Root className="bestie-composer bestie-chat-composer" aria-label="Management message">
    <ComposerPrimitive.Input aria-label="Message Bestie management" placeholder="Ask Bestie about a run or report…"
      rows={2} maxRows={8} disabled={busy} addAttachmentOnPaste={false} />
    <div className="bestie-chat-composer-actions">
      {hasHistory && <button type="button" disabled={busy} onClick={() => {
        aui.composer().setText(''); onReset();
      }}>New management conversation</button>}
      <ComposerPrimitive.Send className="bestie-chat-send" disabled={busy || undefined}>Send message</ComposerPrimitive.Send>
    </div>
  </ComposerPrimitive.Root>;
}
