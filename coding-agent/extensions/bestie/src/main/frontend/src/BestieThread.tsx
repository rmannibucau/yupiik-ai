import type { ReactNode } from 'react';
import { AssistantRuntimeProvider, MessagePrimitive, ThreadPrimitive, useAuiState, useExternalStoreRuntime,
  type AppendMessage, type ThreadMessageLike } from '@assistant-ui/react';
import { MarkdownContent } from '@shared/components/MarkdownContent';

export type ChatMessage = {
  id: string;
  role: 'user' | 'assistant';
  texts: readonly string[];
};

const convertMessage = (message: ChatMessage): ThreadMessageLike => ({
  id: message.id, role: message.role, content: message.texts.map(text => ({ type: 'text', text })),
});

// Rendering only: Bestie's two HTTP workflows remain the owners of their respective messages.
export function BestieThread({ messages, busy, onNew, children }: {
  messages: ChatMessage[]; busy: boolean; onNew?: (text: string) => Promise<void>; children: ReactNode;
}) {
  const runtime = useExternalStoreRuntime({
    messages, convertMessage, isRunning: busy,
    onNew: async (message: AppendMessage) => {
      await onNew?.(message.content.filter(part => part.type === 'text').map(part => part.text).join('\n'));
    },
  });
  return <AssistantRuntimeProvider runtime={runtime}><ThreadPrimitive.Root className="bestie-thread">
    {children}
  </ThreadPrimitive.Root></AssistantRuntimeProvider>;
}

function ChatBubble({ card }: { card?: (id: string) => ReactNode }) {
  const { id, role, content } = useAuiState(state => state.message);
  return <MessagePrimitive.Root className={role === 'user' ? 'bestie-chat-user' : 'bestie-chat-reply'}>
    <strong>{role === 'user' ? 'You' : 'Bestie'}</strong>
    {content.map((part, index) => part.type === 'text' && (role === 'user'
      ? <p key={index}>{part.text}</p>
      : <MarkdownContent key={index} content={part.text} variant="assistant" />))}
    {card?.(id)}
  </MessagePrimitive.Root>;
}

export function BestieTranscript({ empty, busy, card }: {
  empty: string; busy: boolean; card?: (id: string) => ReactNode;
}) {
  return <ThreadPrimitive.Viewport className="bestie-chat-transcript" role="log" aria-label="Conversation transcript" tabIndex={0}>
    <ThreadPrimitive.Empty><p className="bestie-chat-empty">{empty}</p></ThreadPrimitive.Empty>
    <ThreadPrimitive.Messages>{() => <ChatBubble card={card} />}</ThreadPrimitive.Messages>
    {busy && <p className="bestie-chat-waiting" role="status">Waiting for Bestie…</p>}
  </ThreadPrimitive.Viewport>;
}
