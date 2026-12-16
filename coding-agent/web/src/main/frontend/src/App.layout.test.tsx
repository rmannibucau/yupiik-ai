// @vitest-environment happy-dom
import React, { act } from 'react';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import postcss from 'postcss';
import tailwindcss from '@tailwindcss/postcss';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { call } from './api/rpc';

const sessions = Array.from({ length: 24 }, (_, index) => ({ id: `s${index}`, title: `Session ${index} ${'long-title-'.repeat(12)}` }));
vi.mock('./api/rpc', () => ({ call: vi.fn(async (method: string) => {
  if (method === 'sessions.restore') { return sessions.map(session => session.id); }
  if (method === 'sessions.list') { return sessions; }
  if (method === 'sessions.create') { return { id: 'created' }; }
  return {};
}) }));
vi.mock('./pages/ChatPage', () => ({ ChatPage: () => <div className="flex h-full flex-col">
  <div className="flex flex-1 overflow-hidden">
    <div data-test-pane className="relative flex-1 overflow-y-auto p-4">
      <div style={{ height: 3000, width: 2000 }}>
        <div className="yca-turn yca-turn-user"><span className="yca-speaker-label">Mixed User</span></div>
        <div className="yca-turn yca-turn-assistant"><div className="yca-speaker-label">Mixed Agent</div></div>
        <div><div className="yca-speaker-label">Mixed Thought</div></div>
        Oversized transcript
      </div>
    </div>
    <aside data-test-sidebar className="relative w-48 overflow-y-auto"><div style={{ height: 3000 }}>
      Sidebar
      <div style={{ marginTop: 2500 }}><span className="sr-only">Accessible todo status</span>Last todo</div>
    </div></aside>
  </div>
  <footer>Composer stays inside the viewport</footer>
</div> }));
vi.mock('./pages/SessionsPage', () => ({ SessionsPage: () => null }));
vi.mock('./pages/MemoryPage', () => ({ MemoryPage: () => null }));
vi.mock('./pages/CodeGraphPage', () => ({ CodeGraphPage: () => null }));
vi.mock('./pages/McpPage', () => ({ McpPage: () => null }));
vi.mock('./pages/ToolsPage', () => ({ ToolsPage: () => null }));

let host: HTMLDivElement;
let root: Root;
beforeEach(async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await act(async () => root.render(<MemoryRouter initialEntries={['/session/s0']}><App /></MemoryRouter>));
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

const chrome = process.env.CHROME_BIN ?? '/usr/bin/google-chrome';
describe('viewport shell', () => {
  it('isolates restored tabs from the menu, creation action and routed pane', () => {
    const tabs = host.querySelector('[aria-label="Open sessions"]')!;
    expect(tabs.children).toHaveLength(24);
    expect(tabs.contains(host.querySelector('[title="Sessions"]'))).toBe(false);
    expect(tabs.contains(host.querySelector('[title="Open a new session"]'))).toBe(false);
    expect(host.querySelector('.yca-app-content [data-test-pane]')).not.toBeNull();
  });

  it('creates a new tab using the selected session as its source', async () => {
    const tabs = host.querySelector('[aria-label="Open sessions"]')!;
    await act(async () => tabs.querySelector<HTMLButtonElement>('[title="' + sessions[1].title + '"]')!.click());
    await act(async () => host.querySelector<HTMLButtonElement>('[title="Open a new session"]')!.click());
    expect(call).toHaveBeenCalledWith('sessions.create', { sourceSessionId: 's1' });
    expect(tabs.querySelector('[title="new session"]')).not.toBeNull();
  });

  it.skipIf(!existsSync(chrome)).each(['1280,800', '640,480'])('keeps oversized content internally scrollable at %s in Chrome', async (size) => {
    const css = await postcss([tailwindcss()]).process(readFileSync('src/index.css', 'utf8'), { from: resolve('src/index.css') });
    const directory = mkdtempSync(join(tmpdir(), 'yca-layout-'));
    try {
      const page = join(directory, 'layout.html');
      writeFileSync(page, `<!doctype html><html><head><style>${css.css}</style></head><body><div id="root">${host.innerHTML}</div>
        <script>
          const pane = document.querySelector('[data-test-pane]');
          const sidebar = document.querySelector('[data-test-sidebar]');
          const tabs = document.querySelector('.yca-session-tabs');
          pane.scrollTop = 100; pane.scrollLeft = 100; sidebar.scrollTop = 100; tabs.scrollLeft = 100;
          const labels = [...document.querySelectorAll('.yca-speaker-label')];
          const typography = label => {
            const style = getComputedStyle(label);
            return [style.fontSize, style.fontWeight, style.lineHeight, style.letterSpacing, style.marginBottom, style.textTransform, style.opacity].join('|');
          };
          const labelTypographyMatches = labels.every(label => typography(label) === typography(labels[0])) && getComputedStyle(labels[0]).textTransform === 'none';
          const labelColorsMatch = ['dark', 'light'].every(theme => {
            document.documentElement.dataset.theme = theme;
            const probe = document.createElement('span'); document.body.append(probe);
            probe.style.color = 'var(--yca-primary)'; const primary = getComputedStyle(probe).color;
            probe.style.color = 'var(--yca-accent)'; const accent = getComputedStyle(probe).color;
            probe.remove();
            return primary !== accent && getComputedStyle(labels[0]).color === primary && labels.slice(1).every(label => getComputedStyle(label).color === accent);
          });
          const result = {
            labelTypographyMatches,
            labelColorsMatch,
            documentFits: document.documentElement.scrollWidth <= innerWidth && document.documentElement.scrollHeight <= innerHeight,
            shellFits: document.querySelector('.yca-app-shell').getBoundingClientRect().height === innerHeight,
            paneScrolls: pane.scrollTop === 100 && pane.scrollLeft === 100,
            sidebarScrolls: sidebar.scrollTop === 100,
            tabsScroll: tabs.scrollLeft === 100,
            composerVisible: document.querySelector('footer').getBoundingClientRect().bottom <= innerHeight,
            menuNotClipped: getComputedStyle(tabs.parentElement).overflow === 'visible'
          };
          const output = document.createElement('pre'); output.id = 'layout-result'; output.textContent = JSON.stringify(result); document.body.append(output);
        </script></body></html>`);
      const output = execFileSync(chrome, ['--headless', '--no-sandbox', '--disable-gpu', '--no-first-run', `--user-data-dir=${join(directory, 'profile')}`, `--window-size=${size}`, '--dump-dom', `file://${page}`], { encoding: 'utf8', timeout: 30000, stdio: ['ignore', 'pipe', 'pipe'] });
      const result = JSON.parse(output.match(/<pre id="layout-result">(.*?)<\/pre>/)![1]);
      expect(result).toEqual({ labelTypographyMatches: true, labelColorsMatch: true, documentFits: true, shellFits: true, paneScrolls: true, sidebarScrolls: true, tabsScroll: true, composerVisible: true, menuNotClipped: true });
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
  }, 40000);
});
