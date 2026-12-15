import { useState } from 'react';
import { BestieChat as ProjectChat } from './BestieChat';
import { ManagementChat } from './ManagementChat';

export function BestieConversation({ canUseProject }: { canUseProject: boolean }) {
  const [mode, setMode] = useState<'management' | 'project'>('management');
  const [projectOpened, setProjectOpened] = useState(false);
  return <main className="bestie-page bestie-conversation" aria-labelledby="bestie-conversation-title">
    <header className="bestie-conversation-header">
      <h1 id="bestie-conversation-title">Conversation</h1>
      {canUseProject && <div role="group" aria-label="Chat mode" className="bestie-chat-modes">
        <button type="button" aria-pressed={mode === 'management'} onClick={() => setMode('management')}>Management</button>
        <button type="button" aria-pressed={mode === 'project'} onClick={() => {
          setProjectOpened(true); setMode('project');
        }}>Project</button>
      </div>}
    </header>
    {/* Hide rather than unmount: mode changes must not interrupt foreground feedback or lose drafts/receipts. */}
    <div hidden={mode !== 'management'}><ManagementChat canUseProject={canUseProject} /></div>
    {canUseProject && projectOpened && <div hidden={mode !== 'project'}><ProjectChat /></div>}
  </main>;
}
