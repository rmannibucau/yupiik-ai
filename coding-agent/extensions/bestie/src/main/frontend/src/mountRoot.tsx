import type { ReactNode } from 'react';
import { createRoot } from 'react-dom/client';

// Production bundles are inlined in the head, where `defer` does not delay them.
export function mountRoot(content: ReactNode): void {
  const mount = () => {
    const container = document.getElementById('root');
    if (!container) {
      throw new Error('Bestie root container is missing');
    }
    createRoot(container).render(content);
  };
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', mount, { once: true });
  } else {
    mount();
  }
}
