// Pure regression entry imported only by JUnit's Node VM test, never by operational main.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import { createRequire } from 'node:module';
import { webcrypto } from 'node:crypto';
import { runInNewContext } from 'node:vm';
import { join } from 'node:path';
import { pageClean } from './static-page-clean.mjs';
import { prepareArtifact } from './prepare-static-artifact.mjs';
import { MEMBERS, sha256, loadBinding, validateMetadata } from './static-artifact-binding.mjs';
const { Window } = createRequire(new URL('../../main/frontend/package.json', import.meta.url))('happy-dom');
const secrets = ['fixture-password-123', 'ab-fixture-long-value-yz', '!a3~', 'fixture-pairing-123', 'fixture-reopened-123'];
const previews = ['ab****yz', '********'];
const opaqueRefresh = 'R'.repeat(43);
const jwt = claims => `eyJhbGciOiJSUzI1NiJ9.${Buffer.from(JSON.stringify(claims)).toString('base64url')}.signature`;
const signedRefresh = jwt({ purpose: 'refresh', jti: 'fixture-refresh-id' });

export async function regression(jar, root, temporary) {
  const metadata = await prepareArtifact(jar, root);
  const raw = Buffer.from(JSON.stringify(metadata) + '\n');
  const path = join(temporary, 'metadata.json');
  await fs.writeFile(path, raw);
  const pin = sha256(raw);
  assert.deepEqual(await loadBinding(path, pin, root), metadata.members[MEMBERS[0]]);
  await assert.rejects(loadBinding(path, undefined, root));
  await assert.rejects(loadBinding(path, '0'.repeat(64), root));
  await assert.rejects(loadBinding(path, pin, '0'.repeat(64)));
  await assert.rejects(prepareArtifact(jar, '0'.repeat(64)));
  // Real synthetic archives, each with one unsafe canonical member and a matching root pin.
  for (let member = 0; member < MEMBERS.length; member++) {
    for (let slot = 0; slot < 7; slot++) {
      const unsafe = join(temporary, `unsafe-${member}-${slot}.jar`);
      await assert.rejects(prepareArtifact(unsafe, sha256(await fs.readFile(unsafe))),
        `generator must reject unsafe slot ${slot} in member ${member}`);
    }
  }
  await fs.writeFile(path, Buffer.concat([raw, Buffer.from(' ')]));
  await assert.rejects(loadBinding(path, pin, root));
  for (const change of [m => { m.extra = true; }, m => { delete m.members[MEMBERS[0]]; },
    m => { m.members[MEMBERS[0]].scripts[0].sha256 = 'bad'; },
    m => { m.members[MEMBERS[0]].scripts[0].extra = true; },
    m => { m.members[MEMBERS[0]].htmlSha256 = 'bad'; },
    m => { m.members[MEMBERS[0]].scripts = []; }]) {
    const value = structuredClone(metadata); change(value);
    assert.throws(() => validateMetadata(value, root));
    const bytes = Buffer.from(JSON.stringify(value)); await fs.writeFile(path, bytes);
    await assert.rejects(loadBinding(path, sha256(bytes), root));
  }
  const source = await fs.readFile(new URL('./secrets-browser-scenario.mjs', import.meta.url), 'utf8');
  const helpers = source.slice(source.indexOf('  let config;'), source.indexOf('  const challenge ='));
  assert.ok(helpers.includes('const bodyClean'));
  for (const member of MEMBERS) {
    const html = await fs.readFile(join(temporary, member.split('/').at(-1)), 'utf8');
    assert.equal(sha256(Buffer.from(html)), metadata.members[member].htmlSha256);
    async function fixture(action = () => {}, kind = 'clean', forbidden = secrets, digest = webcrypto) {
      const window = new Window({ settings: { enableJavaScriptEvaluation: false, disableJavaScriptFileLoading: true, enableCSSFileLoading: false } });
      try {
        window.document.write(html);
        const document = window.document;
        const storage = (entries = {}) => Object.assign(Object.create(null, {
          length: { get() { return Object.keys(this).length; } },
        }), entries);
        const page = { document, location: { href: 'http://127.0.0.1/manage' }, sessionStorage: storage(),
          localStorage: storage({ 'bestie.refresh': signedRefresh }),
          indexedDB: { databases: async () => [] }, caches: { keys: async () => [] },
          navigator: { serviceWorker: { getRegistrations: async () => [] } }, crypto: digest, atob, TextEncoder, ArrayBuffer, Uint8Array };
        action(document, page);
        const before = document.documentElement.outerHTML;
        const evaluate = expression => runInNewContext(expression, page, { timeout: 2000 });
        const config = { password: forbidden[0], longValue: forbidden[1], shortValue: forbidden[2], pairing: forbidden[3] };
        const api = runInNewContext(`${helpers}\nconfig = supplied; reopened = {pairing: fifth}; ({clean,bodyClean});`,
          { supplied: config, fifth: forbidden[4], binding: metadata.members[member], pageClean, evaluate,
            require(value) { assert.equal(value, true); } });
        let answer = true;
        try { await api[kind](previews); } catch { answer = false; }
        assert.equal(document.documentElement.outerHTML, before, 'live DOM must remain untouched');
        return answer;
      } finally { await window.happyDOM.close(); }
    }
    assert.equal(await fixture(), true);
    assert.equal(await fixture(() => {}, 'bodyClean'), true);
    for (const kind of ['clean', 'bodyClean']) {
      assert.equal(await fixture((_, p) => { p.localStorage['bestie.refresh'] = opaqueRefresh; }, kind), true);
      assert.equal(await fixture((_, p) => { delete p.localStorage['bestie.refresh']; }, kind), false);
      assert.equal(await fixture((_, p) => { p.localStorage['bestie.refresh'] = 'header.payload.signature'; }, kind), false);
      assert.equal(await fixture((_, p) => { p.localStorage['bestie.refresh'] = jwt({ purpose: 'access', jti: 'access-id' }); }, kind), false);
      assert.equal(await fixture((_, p) => { p.localStorage['bestie.refresh'] = jwt({ purpose: 'refresh' }); }, kind), false);
      assert.equal(await fixture((_, p) => { p.localStorage.extra = 'X'.repeat(43); }, kind), false);
      assert.equal(await fixture((d) => { d.body.dataset.leak = signedRefresh; }, kind), false);
      for (const src of ['/unknown.js', 'https://unknown.invalid/script.js', '', 'data:text/javascript,void 0']) {
        assert.equal(await fixture(d => d.querySelector('script').setAttribute('src', src), kind), false,
          'authenticated inline script must reject an added src attribute');
      }
      for (const attribute of [null, 'href', 'xlink:href']) {
        assert.equal(await fixture(d => {
          const original = d.querySelector('script');
          const svg = d.createElementNS('http://www.w3.org/2000/svg', 'script');
          svg.textContent = original.textContent;
          if (attribute === 'xlink:href') {
            svg.setAttributeNS('http://www.w3.org/1999/xlink', attribute, 'https://unknown.invalid/script.js');
          } else if (attribute) {
            svg.setAttribute(attribute, 'https://unknown.invalid/script.js');
          }
          original.replaceWith(svg);
          assert.equal(svg.namespaceURI, 'http://www.w3.org/2000/svg');
          assert.equal(svg.textContent, original.textContent);
          assert.equal(svg.hasAttribute('src'), false);
        }, kind), false, `authenticated inline HTML slot must reject SVG ${attribute ?? 'without href'}`);
      }
    }
    for (const value of [...secrets, ...previews]) {
      for (const family of ['HTML', 'TEXT', 'LOCATION', 'COOKIE', 'ATTRIBUTES', 'INPUTS', 'LOCAL', 'SESSION']) {
        assert.equal(await fixture((d, p) => {
          switch (family) {
            case 'HTML': { const e = d.createElement('template'); e.innerHTML = value; d.body.append(e); break; }
            case 'TEXT': { const e = d.createElement('p'); e.textContent = value; d.body.append(e); break; }
            case 'LOCATION': p.location.href += value; break;
            case 'COOKIE': d.cookie = 'probe=' + value; break;
            case 'ATTRIBUTES': d.querySelector('script').setAttribute('data-probe', value); break;
            case 'INPUTS': { const e = d.createElement('input'); d.body.append(e); e.value = value; break; }
            case 'LOCAL': p.localStorage.probe = value; break;
            case 'SESSION': p.sessionStorage.probe = value; break;
          }
        }), false, family);
      }
      for (const kind of ['clean', 'bodyClean']) {
        for (const mode of ['modified', 'added', 'duplicate', 'missing', 'reordered', 'nested', 'mirror', 'style', 'textarea']) {
          assert.equal(await fixture(d => {
            const scripts = [...d.querySelectorAll('script')], s = scripts[0];
            switch (mode) {
              case 'modified': s.textContent += value; break;
              case 'added': { const e = d.createElement('script'); e.textContent = 'void 0'; d.body.append(e); break; }
              case 'duplicate': d.body.append(s.cloneNode(true)); break;
              case 'missing': s.remove(); break;
              case 'reordered': s.before(scripts[1]); break;
              case 'nested': { const e = d.createElement('span'); e.textContent = s.textContent; s.textContent = ''; s.append(e); break; }
              default: { const e = d.createElement(mode === 'mirror' ? 'p' : mode); e.textContent = value; d.body.append(e); }
            }
          }, kind), false, mode);
        }
      }
    }
    for (const kind of ['clean', 'bodyClean']) {
      assert.equal(await fixture(() => {}, kind, [previews[0], ...secrets.slice(1)]), false, 'SECRET in authentic code');
      for (const crypto of [{}, { subtle: { digest: async () => { throw new Error('synthetic'); } } },
        { subtle: { digest: async () => 'bad' } }, { subtle: { digest: async () => new ArrayBuffer(32) } }]) {
        assert.equal(await fixture(() => {}, kind, secrets, crypto), false);
      }
    }
    for (const flag of ['LOCAL', 'SESSION', 'COOKIE', 'DB', 'CACHE', 'SW']) {
      assert.equal(await fixture((d, p) => {
        switch (flag) {
        case 'LOCAL': p.localStorage.other = 'other'; break;
        case 'SESSION': p.sessionStorage.other = 'other'; break;
          case 'COOKIE': d.cookie = 'other=value'; break;
          case 'DB': p.indexedDB.databases = async () => [{}]; break;
          case 'CACHE': p.caches.keys = async () => ['other']; break;
          case 'SW': p.navigator.serviceWorker.getRegistrations = async () => [{}]; break;
        }
      }), false);
    }
  }
}
