/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public class BrowserResourceCleanupTest {
    private static final String PRELUDE = """
            import assert from 'node:assert/strict';
            import { EventEmitter } from 'node:events';
            import { spawn } from 'node:child_process';
            import { mkdtemp, writeFile, lstat, rm } from 'node:fs/promises';
            import { tmpdir } from 'node:os';
            import { join } from 'node:path';
            import { performance } from 'node:perf_hooks';
            const { cleanupBrowserResources: cleanup } = await import(process.argv[1]);
            const passed = { status: 'passed', failures: [] };
            const failure = (...failures) => ({ status: 'failed', failures });
            function child(kill) {
                return Object.assign(new EventEmitter(), { exitCode: null, signalCode: null, kill });
            }
            """;

    @Test
    void positiveClosureAndPartialAcquisition() throws Exception {
        run("""
                assert.deepEqual(await cleanup({}), passed);
                for (const timeout of [0, -1, 0.5, NaN, Infinity, -Infinity, 10001, '10', null]) {
                    await assert.rejects(cleanup({}, timeout), RangeError);
                }
                assert.deepEqual(await cleanup({}, 1), passed);
                const profile = await mkdtemp(join(tmpdir(), 'bestie-cleanup-'));
                try {
                    await writeFile(join(profile, 'private.txt'), 'private');
                    const calls = [];
                    const socket = new EventTarget();
                    socket.readyState = 1;
                    socket.close = () => { calls.push('socket'); socket.dispatchEvent(new Event('close')); };
                    const firefox = child(function(signal) {
                        calls.push(signal);
                        assert.equal(this.listenerCount('exit'), 1);
                        this.signalCode = signal;
                        this.emit('exit', null, signal);
                        return true;
                    });
                    const foreign = {
                        closeAllConnections() { calls.push('connections'); },
                        close(done) { calls.push('server'); queueMicrotask(() => done()); }
                    };
                    const lines = { close() { calls.push('input'); } };
                    assert.deepEqual(await cleanup({ socket, firefox, foreign, profile, lines }), passed);
                    assert.deepEqual(calls, ['socket', 'SIGTERM', 'connections', 'server', 'input']);
                    assert.equal(firefox.listenerCount('exit'), 0);
                    assert.equal(firefox.listenerCount('error'), 0);
                    await assert.rejects(lstat(profile), { code: 'ENOENT' });
                    assert.deepEqual(await cleanup({ profile }), passed);
                } finally {
                    await rm(profile, { recursive: true, force: true });
                }
                for (const codes of [{ exitCode: 0, signalCode: null }, { exitCode: null, signalCode: 'SIGTERM' }]) {
                    assert.deepEqual(await cleanup({ firefox: {
                        ...codes, kill() { assert.fail('already dead child must not be signaled'); }
                    } }), passed);
                }
                assert.deepEqual(await cleanup({ socket: {
                    readyState: 3, close() { assert.fail('already closed'); }
                } }), passed);
                assert.deepEqual(await cleanup({ socket: {
                    readyState: 1, close() { this.readyState = 3; }
                } }), passed);
                assert.deepEqual(await cleanup({ foreign: {
                    listening: false, closeAllConnections() {},
                    close(done) { done({ code: 'ERR_SERVER_NOT_RUNNING' }); }
                } }), passed);

                // One harmless real child; readiness is observed, not guessed using a sleep.
                // Its own finite lifetime also bounds it if the test driver is interrupted.
                const actual = spawn(process.execPath, ['-e',
                    "process.stdout.write('ready'); setTimeout(() => process.exit(0), 4000);"
                ], { stdio: ['ignore', 'pipe', 'ignore'] });
                let readyTimer;
                try {
                    await new Promise((resolve, reject) => {
                        readyTimer = setTimeout(() => reject(new Error('child readiness deadline')), 2000);
                        actual.once('error', reject);
                        actual.stdout.once('data', data => {
                            if (data.toString() === 'ready') { resolve(); }
                            else { reject(new Error('unexpected readiness')); }
                        });
                    });
                    clearTimeout(readyTimer);
                    assert.deepEqual(await cleanup({ firefox: actual }, 2000), passed);
                    assert.equal(actual.signalCode, 'SIGTERM');
                    assert.equal(actual.exitCode, null);
                } finally {
                    clearTimeout(readyTimer);
                    try {
                        if (actual.exitCode === null && actual.signalCode === null) {
                            let reapTimer;
                            try {
                                await new Promise((resolve, reject) => {
                                    reapTimer = setTimeout(() => reject(new Error('child reap deadline')), 2000);
                                    actual.once('exit', resolve);
                                    actual.kill('SIGKILL');
                                });
                            } finally {
                                clearTimeout(reapTimer);
                            }
                        }
                    } finally {
                        actual.stdout.destroy();
                    }
                }
                """);
    }

    @Test
    void failuresStaySanitizedAndDoNotPreventIndependentCleanup() throws Exception {
        run("""
                const calls = [];
                const secret = new Error('secret token, pid and path must not escape');
                const socket = Object.assign(new EventEmitter(), {
                    readyState: 1, close() { calls.push('socket'); throw secret; }
                });
                const firefox = child(function(signal) {
                    calls.push(signal);
                    if (signal === 'SIGTERM') { throw secret; }
                    this.signalCode = signal;
                    this.emit('exit', null, signal);
                });
                const resources = {
                    socket, firefox,
                    foreign: {
                        closeAllConnections() { calls.push('connections'); throw secret; },
                        close(done) { calls.push('server'); done(secret); }
                    },
                    profile: 42,
                    lines: { close() { calls.push('input'); throw secret; } }
                };
                // This is the caller's sticky promise path, not a second cleanup implementation.
                let memo;
                const finish = () => memo ??= cleanup(resources);
                const first = finish();
                const result = await first;
                assert.strictEqual(finish(), first);
                assert.strictEqual(await finish(), result);
                assert.deepEqual(result, failure('websocket', 'browser-process', 'http-server', 'profile', 'input'));
                assert.deepEqual(calls, ['socket', 'SIGTERM', 'SIGKILL', 'connections', 'server', 'input']);
                assert.equal(socket.listenerCount('close'), 0);
                assert.equal(socket.listenerCount('error'), 0);
                assert.equal(firefox.listenerCount('exit'), 0);
                for (const listening of [true, undefined]) {
                    assert.deepEqual(await cleanup({ foreign: {
                        listening, closeAllConnections() {},
                        close(done) { done({ code: 'ERR_SERVER_NOT_RUNNING' }); }
                    } }), failure('http-server'));
                }
                assert.deepEqual(await cleanup({ foreign: {
                    listening: false, closeAllConnections() {}, close() { throw secret; }
                } }), failure('http-server'));
                const errored = child(function(signal) {
                    this.emit('error', secret);
                    this.signalCode = signal;
                    this.emit('exit', null, signal);
                });
                assert.deepEqual(await cleanup({ firefox: errored }), failure('browser-process'));
                const brokenSocket = Object.assign(new EventEmitter(), {
                    readyState: 1,
                    close() { this.emit('error', secret); this.readyState = 3; this.emit('close'); }
                });
                assert.deepEqual(await cleanup({ socket: brokenSocket }), failure('websocket'));
                assert.deepEqual(await cleanup({ foreign: {
                    closeAllConnections() { throw secret; }, close(done) { done(); }
                } }), failure('http-server'));
                assert.deepEqual(await cleanup({ lines: {
                    close() { return Promise.reject(secret); }
                } }), failure('input'));
                assert.deepEqual(await cleanup({ socket: {
                    readyState: 1, on() { throw secret; },
                    close() { this.readyState = 3; }
                } }), failure('websocket'));
                assert.deepEqual(await cleanup({ firefox: {
                    exitCode: null, signalCode: null, on() { throw secret; },
                    kill(signal) { this.signalCode = signal; }
                } }), failure('browser-process'));
                assert.deepEqual(await cleanup({ firefox: {
                    kill() { throw secret; }
                } }), failure('browser-process'));
                """);
    }

    @Test
    void oneMonotonicDeadlineClipsGraceAndNeverPreventsForcedKill() throws Exception {
        run("""
                // Deterministic virtual time: only cleanup's timers are scheduled here.
                const originalSet = globalThis.setTimeout;
                const originalClear = globalThis.clearTimeout;
                let now = 0;
                let nextId = 0;
                const timers = new Map();
                Object.defineProperty(performance, 'now', { configurable: true, value: () => now });
                globalThis.setTimeout = (fn, delay) => {
                    const id = ++nextId;
                    timers.set(id, { fn, delay });
                    return id;
                };
                globalThis.clearTimeout = id => timers.delete(id);
                async function pending(expectedDelay) {
                    for (let i = 0; i < 100; i++) {
                        const timer = [...timers.values()].find(candidate =>
                            expectedDelay === undefined || candidate.delay === expectedDelay);
                        if (timer) { return timer; }
                        await Promise.resolve();
                    }
                    assert.fail('expected a bounded wait');
                }
                function expire(timer) { now += timer.delay; timer.fn(); }
                try {
                    const signals = [];
                    const firefox = child(function(signal) {
                        signals.push(signal);
                        if (signal === 'SIGKILL') {
                            queueMicrotask(() => {
                                this.signalCode = signal;
                                this.emit('exit', null, signal);
                            });
                        }
                    });
                    let input = 0;
                    const forced = cleanup({ firefox, lines: { close() { input++; } } });
                    const grace = await pending();
                    assert.equal(grace.delay, 5000);
                    expire(grace);
                    assert.deepEqual(await forced, passed);
                    assert.deepEqual(signals, ['SIGTERM', 'SIGKILL']);
                    assert.equal(input, 1);
                    assert.equal(timers.size, 0);

                    const socket = Object.assign(new EventEmitter(), { readyState: 1, close() {} });
                    const kills = [];
                    const stubborn = child(signal => { kills.push(signal); return true; });
                    let serverClosed = false;
                    const shared = cleanup({ socket, firefox: stubborn, foreign: {
                        closeAllConnections() {}, close(done) { serverClosed = true; }
                    }, lines: { close() { input++; } } }, 10);
                    const socketWait = await pending();
                    assert.equal(socketWait.delay, 10);
                    now += 4;
                    socket.emit('close');
                    const clipped = await pending(6);
                    assert.equal(clipped.delay, 6);
                    expire(clipped);
                    assert.deepEqual(await shared, failure('browser-process', 'http-server', 'input'));
                    assert.deepEqual(kills, ['SIGTERM', 'SIGKILL']);
                    assert.equal(serverClosed, true);
                    assert.equal(input, 2);
                    assert.equal(timers.size, 0);
                    assert.equal(stubborn.listenerCount('exit'), 0);

                    const hung = cleanup({ socket: { readyState: 1, close() {} } }, 1);
                    expire(await pending());
                    assert.deepEqual(await hung, failure('websocket'));
                    const hungServer = cleanup({ foreign: {
                        closeAllConnections() {}, close(done) {}
                    } }, 1);
                    expire(await pending());
                    assert.deepEqual(await hungServer, failure('http-server'));
                    // Even a fulfilled promise cannot rescue a close completed after its deadline.
                    const lateInput = cleanup({ lines: {
                        close() { now += 2; return Promise.resolve(); }
                    } }, 1);
                    assert.deepEqual(await lateInput, failure('input'));
                } finally {
                    globalThis.setTimeout = originalSet;
                    globalThis.clearTimeout = originalClear;
                    delete performance.now;
                }
                """);
    }

    private void run(final String script) throws Exception {
        final var module = module();
        final var output = Files.createTempFile("bestie-cleanup-node-", ".log");
        Process process = null;
        try {
            process = new ProcessBuilder(
                            System.getProperty("bestie.browser.node", "node"),
                            "--input-type=module",
                            "-e",
                            PRELUDE + script,
                            module.toUri().toASCIIString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            process.getOutputStream().close();
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Node cleanup test exceeded its finite deadline");
            assertEquals(0, process.exitValue(), () -> readOutput(output));
        } finally {
            try {
                if (process != null) {
                    try {
                        process.destroyForcibly();
                        assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Node cleanup test could not be reaped");
                    } finally {
                        process.getInputStream().close();
                        process.getErrorStream().close();
                        process.getOutputStream().close();
                    }
                }
            } finally {
                Files.deleteIfExists(output);
            }
        }
    }

    private Path module() {
        for (var directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            for (final var relative : new String[] {
                "src/test/browser/browser-resource-cleanup.mjs",
                "coding-agent/extensions/bestie/src/test/browser/browser-resource-cleanup.mjs"
            }) {
                final var candidate = directory.resolve(relative);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        throw new IllegalStateException("Cannot locate browser-resource-cleanup.mjs");
    }

    private String readOutput(final Path output) {
        try {
            return Files.readString(output);
        } catch (final IOException error) {
            return "Cannot read Node test output: " + error.getClass().getSimpleName();
        }
    }
}
