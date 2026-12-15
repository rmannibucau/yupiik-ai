import { defineConfig } from '@rsbuild/core';
import { pluginReact } from '@rsbuild/plugin-react';
import { fileURLToPath } from 'node:url';
import { pluginConfigurationFields } from './configuration-fields';

export default defineConfig({
  plugins: [pluginReact(), pluginConfigurationFields()],
  source: { entry: { index: './src/index.tsx' } },
  resolve: { alias: {
    '@shared': fileURLToPath(new URL('../../../../../web/src/main/frontend/src', import.meta.url)),
    ...Object.fromEntries(['react', 'react-dom', '@assistant-ui/react', '@assistant-ui/react-markdown', '@assistant-ui/react-syntax-highlighter']
      .map(pkg => [pkg, fileURLToPath(new URL(`./node_modules/${pkg}`, import.meta.url))])),
  } },
  html: {
    title: 'Bestie',
    template: './index.html',
    favicon: ({ entryName }) => entryName === 'index' ? './src/bestie.svg' : undefined,
  },
  output: {
    // Clean only this module's generated frontend subtree, never Maven classes or YCA assets.
    distPath: { root: '../../../target/bestie-ui/META-INF/bestie/ui' },
    cleanDistPath: true,
    inlineScripts: true,
    inlineStyles: true,
  },
});
