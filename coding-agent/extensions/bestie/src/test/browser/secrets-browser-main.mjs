/* Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0.
 * Private operational entry: requires separately admitted external containment.
 * Private stdin: config, two OK replies, then raw REOPENED JSON. Private stdout: three allowlisted controls and one fixed result.
 * stderr is unused. No protocol/event/error/raw child output is ever forwarded or written to disk.
 */
import { spawn } from 'node:child_process';
import { mkdtemp, writeFile, rm, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { runSecrets } from './secrets-browser-scenario.mjs';
import { loadBinding } from './static-artifact-binding.mjs';

const CHECKS = Object.freeze(['lazy-locked', 'unlock-empty', 'dialog-cancel-unchanged', 'cancel-save-unchanged',
  'save-long-preview', 'save-short-mask', 'replace-short-mask', 'lock-hidden', 'unlock-persistence',
  'delete-empty', 'dom-storage-clean', 'navigation-pending-add-unchanged',
  'task-environment-reference-completion-unchanged']);
function fixedResult(value) {
  if (!value || Object.keys(value).sort().join(',') !== 'checks,schema,status' || value.schema !== 1 ||
      !['passed', 'failed', 'HOLD'].includes(value.status) || !Array.isArray(value.checks) ||
      CHECKS.some((expected, i) => i < value.checks.length && (!Object.hasOwn(value.checks, i) || value.checks[i] !== expected)) || value.checks.length > CHECKS.length ||
      value.status === 'passed' && value.checks.length !== CHECKS.length) { throw new Error('invariant'); }
  return { schema: 1, status: value.status, checks: [...value.checks] };
}
function endpointFrom(text) {
  const matches = text.split('\n').map(s => s.endsWith('\r') ? s.slice(0, -1) : s)
    .filter(s => s.startsWith('WebDriver BiDi listening on '));
  if (matches.length !== 1) { throw new Error('endpoint'); }
  const found = /^WebDriver BiDi listening on (ws:\/\/127\.0\.0\.1:([1-9][0-9]{0,4})\/?)$/.exec(matches[0]);
  if (!found || Number(found[2]) > 65535) { throw new Error('endpoint'); }
  return found[1].replace(/\/$/, '') + '/session';
}
function bounded(promise, ms) {
  let timer;
  return Promise.race([promise, new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error('deadline')), ms);
  })]).finally(() => clearTimeout(timer));
}
// Byte cap applies BEFORE UTF-8 conversion. One pending read, at most three queued private lines.
function privateLineIterator(stream) {
  let bytes = Buffer.alloc(0), queue = [], waiter, ended = false, failed = false;
  const fail = () => {
    failed = true; bytes = Buffer.alloc(0); queue = [];
    if (waiter) { waiter.reject(new Error('pipe')); waiter = undefined; }
  };
  const deliver = () => {
    if (waiter && (queue.length || ended)) {
      const target = waiter; waiter = undefined;
      target.resolve(queue.length ? { done: false, value: queue.shift() } : { done: true });
    }
  };
  const data = chunk => {
    if (failed || ended || chunk.length + bytes.length > 8192) { fail(); return; }
    bytes = Buffer.concat([bytes, chunk]);
    let at;
    while ((at = bytes.indexOf(10)) !== -1) {
      const line = bytes.subarray(0, at);
      if (line.some(b => b < 32 || b > 126) || queue.length >= 3) { fail(); return; }
      queue.push(line.toString('ascii')); bytes = bytes.subarray(at + 1); deliver();
    }
  };
  const end = () => { ended = true; if (bytes.length) { fail(); } else { deliver(); } };
  stream.on('data', data); stream.on('end', end); stream.on('error', fail);
  return {
    next() {
      if (failed || waiter) { return Promise.reject(new Error('pipe')); }
      return new Promise((resolve, reject) => { waiter = { resolve, reject }; deliver(); });
    },
    close() {
      stream.off('data', data); stream.off('end', end); stream.off('error', fail);
      ended = true; bytes = Buffer.alloc(0); queue = []; deliver(); stream.pause();
    },
  };
}
function writePrivate(stream, text, ms = 5000) {
  return bounded(new Promise((resolve, reject) => {
    stream.write(text, error => { if (error) { reject(new Error('pipe')); } else { resolve(); } });
  }), ms);
}
function privateControl(lines, output) {
  let step = 0;
  return async command => {
    const deadline = performance.now() + 10000;
    if (step >= 3 || command !== ['MARK_CANCEL', 'CHECK_CANCEL', 'REOPEN_SAME_VAULT'][step]) { throw new Error('control'); }
    const reopened = step++ === 2;
    const remaining = () => {
      const ms = deadline - performance.now();
      if (!Number.isFinite(ms) || ms <= 0) { throw new Error('deadline'); }
      return ms;
    };
    await writePrivate(output, command + '\n', reopened ? remaining() : 5000);
    const budget = reopened ? remaining() : 5000;
    const reply = await bounded(lines.next(), budget);
    if (reopened) { remaining(); }
    if (reply.done || typeof reply.value !== 'string' || (!reopened && reply.value !== 'OK')) { throw new Error('control'); }
    return reply.value;
  };
}
function exited(child) {
  return new Promise(resolve => {
    if (child.exitCode !== null || child.signalCode !== null) { resolve(); return; }
    child.once('exit', resolve);
  });
}
async function reap(child) {
  if (!child) { return; }
  const end = exited(child);
  if (child.exitCode === null && child.signalCode === null) {
    child.kill('SIGTERM');
    try { await bounded(end, 5000); }
    catch { child.kill('SIGKILL'); await bounded(end, 3000); }
  }
  await bounded(end, 1000);
}

// Deliberate top-level activation. Tests must extract declarations, never import this module.
let profile, firefox, socket, lines;
let answer = { schema: 1, status: 'HOLD', checks: [] };
let transportFailed = false;
process.stdout.on('error', () => { transportFailed = true; });
process.stdin.on('error', () => { transportFailed = true; });
const hardStop = setTimeout(() => {
  // No success claim if cleanup cannot finish. The later namespace observer remains mandatory.
  firefox?.kill('SIGKILL');
  process.exit(2);
}, 120000);
try {
  if (process.argv.length !== 7) { throw new Error('arguments'); }
  const [, , root, binary, metadataPath, metadataSha256, rootSha256] = process.argv;
  const binding = await bounded(loadBinding(metadataPath, metadataSha256, rootSha256), 1000);
  const info = await bounded(stat(root), 1000);
  if (!info.isDirectory() || (info.mode & 0o777) !== 0o700 || !binary.startsWith('/')) { throw new Error('private'); }
  lines = privateLineIterator(process.stdin);
  profile = await bounded(mkdtemp(join(root, 'secrets-firefox-private-')), 1000);
  // Same unweakened background/startup preferences as the existing Firefox qualification helper.
  const prefs = {
    'browser.startup.page': 0, 'browser.startup.homepage': 'about:blank',
    'browser.startup.homepage_override.mstone': 'ignore', 'browser.aboutwelcome.enabled': false,
    'browser.shell.checkDefaultBrowser': false, 'browser.newtabpage.enabled': false,
    'browser.newtabpage.activity-stream.feeds.telemetry': false,
    'browser.newtabpage.activity-stream.feeds.system.topstories': false,
    'browser.newtabpage.activity-stream.feeds.section.topstories': false,
    'browser.newtabpage.activity-stream.telemetry': false,
    'datareporting.policy.dataSubmissionEnabled': false, 'datareporting.healthreport.uploadEnabled': false,
    'toolkit.telemetry.enabled': false, 'toolkit.telemetry.unified': false,
    'toolkit.telemetry.server': '', 'app.update.auto': false, 'app.update.enabled': false,
    'app.normandy.enabled': false, 'app.shield.optoutstudies.enabled': false,
    'extensions.update.enabled': false, 'extensions.getAddons.cache.enabled': false,
    'extensions.systemAddon.update.enabled': false, 'extensions.systemAddon.update.url': '',
    'browser.discovery.enabled': false, 'browser.search.update': false,
    'browser.safebrowsing.downloads.remote.enabled': false,
    'browser.safebrowsing.provider.google.updateURL': '', 'browser.safebrowsing.provider.google4.updateURL': '',
    'browser.safebrowsing.provider.mozilla.updateURL': '',
    'network.captive-portal-service.enabled': false, 'network.connectivity-service.enabled': false,
    'network.prefetch-next': false, 'network.dns.disablePrefetch': true,
    'network.predictor.enabled': false, 'network.trr.mode': 5,
    'services.settings.server': '', 'signon.rememberSignons': false,
    'browser.formfill.enable': false, 'browser.contentblocking.report.lockwise.enabled': false,
  };
  await bounded(writeFile(join(profile, 'user.js'), Object.entries(prefs).map(([key, value]) =>
    `user_pref(${JSON.stringify(key)}, ${JSON.stringify(value)});`).join('\n'), { mode: 0o600, flag: 'wx' }), 1000);
  firefox = spawn(binary, ['--headless', '--no-remote', '--profile', profile,
    '--remote-debugging-port', '0', 'about:blank'], {
    env: { ...process.env, MOZ_CRASHREPORTER_DISABLE: '1', MOZ_CRASHREPORTER_NO_REPORT: '1' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let total = 0, startup = '', started = false, abort;
  const fatal = new Promise((_, reject) => { abort = () => reject(new Error('transport')); });
  // Attach before any awaits; every lifetime byte is counted, never logged or saved.
  const endpoint = new Promise((resolve, reject) => {
    const inspect = chunk => {
      total += chunk.length;
      if (total > 1048576) { transportFailed = true; abort(); return; }
      if (started) { return; }
      if (Buffer.byteLength(startup) + chunk.length > 65536) { reject(new Error('startup')); return; }
      startup += chunk.toString('utf8');
      if (startup.includes('WebDriver BiDi listening on ') && startup.endsWith('\n')) {
        try { const url = endpointFrom(startup); started = true; startup = ''; resolve(url); }
        catch { reject(new Error('endpoint')); }
      }
    };
    firefox.stdout.on('data', inspect); firefox.stderr.on('data', inspect);
    firefox.on('error', () => { transportFailed = true; reject(new Error('spawn')); abort(); });
    firefox.on('exit', () => { if (!started) { reject(new Error('startup')); } abort(); });
  });
  // Rejection handled even during partial startup/cleanup.
  fatal.catch(() => {});
  const address = await bounded(endpoint, 15000);
  socket = new WebSocket(address);
  await bounded(new Promise((resolve, reject) => {
    socket.addEventListener('open', resolve, { once: true });
    socket.addEventListener('error', () => reject(new Error('socket')), { once: true });
    socket.addEventListener('close', () => reject(new Error('socket')), { once: true });
  }), 10000);
  // runSecrets alone owns session.new, context, navigation and every actual owner mutation.
  answer = fixedResult(await Promise.race([runSecrets(lines, socket, privateControl(lines, process.stdout), binding), fatal]));
} catch {
  answer = { schema: 1, status: 'HOLD', checks: [] };
} finally {
  let clean = true;
  if (socket) {
    try {
      await bounded(new Promise(resolve => {
        if (socket.readyState === WebSocket.CLOSED) { resolve(); return; }
        socket.addEventListener('close', resolve, { once: true }); socket.close();
      }), 2000);
    } catch { clean = false; }
  }
  try { await reap(firefox); } catch { clean = false; }
  if (profile) { try { await bounded(rm(profile, { recursive: true, force: false }), 2000); } catch { clean = false; } }
  // EOF is mandatory after the last reply, or immediately after an early failure.
  if (lines) {
    try { if (!(await bounded(lines.next(), 5000)).done) { clean = false; } } catch { clean = false; }
    lines.close();
  }
  if (!clean || transportFailed) { answer = { schema: 1, status: 'HOLD', checks: [] }; }
  try { await writePrivate(process.stdout, JSON.stringify(fixedResult(answer)) + '\n'); } catch { answer.status = 'HOLD'; }
  clearTimeout(hardStop);
  process.exit(answer.status === 'passed' ? 0 : answer.status === 'failed' ? 1 : 2);
}
