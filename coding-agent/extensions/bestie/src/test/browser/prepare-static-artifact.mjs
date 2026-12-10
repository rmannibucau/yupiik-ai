// Offline development helper ONLY. Uses existing frontend cached HappyDOM, never imported by the runner.
import fs from 'node:fs/promises';
import { inflateRawSync } from 'node:zlib';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { resolve } from 'node:path';
import { CONTRACT, MEMBERS, sha256, validateMetadata } from './static-artifact-binding.mjs';
const localRequire = createRequire(new URL('../../main/frontend/package.json', import.meta.url));
const { Window } = localRequire('happy-dom');
const demand = value => { if (!value) { throw new Error('artifact'); } };

// Exact prototype extraction, generalized to caller-supplied bytes; not a runtime archive parser.
function extract(jar) {
  const entries = new Map();
  let end = jar.length - 22;
  while (end >= Math.max(0, jar.length - 65557) && jar.readUInt32LE(end) !== 0x06054b50) { end--; }
  demand(end >= 0 && jar.readUInt16LE(end + 20) === jar.length - end - 22);
  let offset = jar.readUInt32LE(end + 16);
  for (let i = 0; i < jar.readUInt16LE(end + 10); i++) {
    demand(jar.readUInt32LE(offset) === 0x02014b50);
    const method = jar.readUInt16LE(offset + 10), length = jar.readUInt32LE(offset + 20);
    const nl = jar.readUInt16LE(offset + 28), el = jar.readUInt16LE(offset + 30), cl = jar.readUInt16LE(offset + 32);
    const local = jar.readUInt32LE(offset + 42), name = jar.subarray(offset + 46, offset + 46 + nl).toString('utf8');
    if (MEMBERS.includes(name)) {
      demand(!entries.has(name) && [0, 8].includes(method) && jar.readUInt32LE(local) === 0x04034b50);
      const start = local + 30 + jar.readUInt16LE(local + 26) + jar.readUInt16LE(local + 28);
      const raw = jar.subarray(start, start + length), bytes = method === 8 ? inflateRawSync(raw) : raw;
      demand(bytes.length === jar.readUInt32LE(offset + 24));
      const html = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
      demand(Buffer.from(html, 'utf8').equals(bytes));
      entries.set(name, html);
    }
    offset += 46 + nl + el + cl;
  }
  demand(entries.size === MEMBERS.length);
  return entries;
}

export async function prepareArtifact(jarPath, expectedRoot) {
  const jar = await fs.readFile(jarPath);
  demand(/^[0-9a-f]{64}$/.test(expectedRoot) && sha256(jar) === expectedRoot);
  const html = extract(jar), members = {};
  for (const name of MEMBERS) {
    const text = html.get(name);
    const window = new Window({ settings: { enableJavaScriptEvaluation: false, disableJavaScriptFileLoading: true, enableCSSFileLoading: false } });
    try {
      window.document.write(text);
      const scripts = Array.from(window.document.querySelectorAll('script'));
      demand(scripts.length > 0);
      demand(scripts.every(script => script.namespaceURI === 'http://www.w3.org/1999/xhtml' && !script.hasAttribute('src')));
      members[name] = { htmlSha256: sha256(Buffer.from(text)), scripts: scripts.map(script => ({ sha256: sha256(Buffer.from(script.textContent, 'utf8')) })) };
    } finally { await window.happyDOM.close(); }
  }
  return validateMetadata({ schema: 1, contract: CONTRACT, rootJarSha256: expectedRoot, members }, expectedRoot);
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  if (process.argv.length !== 5) { throw new Error('arguments: jar expected-root-sha256 output'); }
  const metadata = await prepareArtifact(process.argv[2], process.argv[3]);
  await fs.writeFile(process.argv[4], JSON.stringify(metadata) + '\n', { mode: 0o600, flag: 'wx' });
}
