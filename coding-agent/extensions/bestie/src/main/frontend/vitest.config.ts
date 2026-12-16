import { defineConfig } from 'vitest/config';
import { fileURLToPath } from 'node:url';
import { configurationFieldDefines } from './configuration-fields.ts';
export default defineConfig({
  define: configurationFieldDefines(),
  resolve: {
    alias: { '@shared': fileURLToPath(new URL('../../../../../web/src/main/frontend/src', import.meta.url)) },
    dedupe: ['react', 'react-dom', '@assistant-ui/react', '@assistant-ui/react-markdown', '@assistant-ui/react-syntax-highlighter'],
  },
  test: { environment: 'happy-dom', include: ['src/**/*.test.{ts,tsx}'], maxWorkers: 1 },
});
