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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public class SecretsBrowserConditionPollingTest {
    private static final int OUTPUT_LIMIT = 65536;

    // Extract helpers without importing the scenario or activating any browser/runner side effects.
    private static final String PRELUDE = """
        import assert from 'node:assert/strict';
        import { readFile } from 'node:fs/promises';
        import { test } from 'node:test';
        import { runInNewContext } from 'node:vm';
        const fixed = await readFile(new URL(process.argv[1]), 'utf8');
        const oldLine = '      const satisfied = await evaluate(expression, end);';
        const newLine = '      const satisfied = await evaluate(`Boolean(await (${expression}))`, end);';
        assert.equal(fixed.split(newLine).length, 2, 'unique canonical fix');
        assert.equal(fixed.includes(oldLine), false);
        // Negative control changes only the approved line in the actual extracted source.
        const original = fixed.replace(newLine, oldLine);
        function unique(text, pattern) {
          const matches = [...text.matchAll(pattern)];
          assert.equal(matches.length, 1, 'strict unique source extraction');
          return matches[0][0];
        }
        const helpers = text => unique(text, /^  const evaluate = async \\(expression, conditionDeadline = deadline\\) => \\{\\n[\\s\\S]*?^  \\};\\n  \\/\\/ Condition polling only, never retries an owner mutation or reflects failure details\\.\\n  const waitFor = async expression => \\{\\n[\\s\\S]*?^  \\};/gm);
        const requireCode = unique(original, /^const require = condition => \\{ if \\(!condition\\) \\{ throw new Error\\('invariant'\\); \\} \\};$/gm);
        const budgetCode = unique(original, /^function commandBudget\\(journeyDeadline, conditionDeadline, now\\) \\{\\n[\\s\\S]*?^\\}/gm);
        const challenge = unique(fixed, /^    await waitFor\\(`document\\.querySelector\\('\\[aria-label="Vault password challenge"\\]'\\)\\?\\.innerText\\.includes\\(\\$\\{JSON\\.stringify\\('Password required: ' \\+ purpose\\)\\}\\)`\\);$/gm);
        const template = challenge.slice(challenge.indexOf('`') + 1, challenge.lastIndexOf('`'));
        const expression = runInNewContext('`' + template + '`', { purpose: 'UNLOCK' });
        assert.equal(helpers(fixed), helpers(original).replace('await evaluate(expression, end)', 'await evaluate(`Boolean(await (${expression}))`, end)'));
        assert.equal(unique(original, /^  const evaluate = async[\\s\\S]*?^  \\};/gm), unique(fixed, /^  const evaluate = async[\\s\\S]*?^  \\};/gm));
        function fixture(text, { present = [false, true], start = 0, deadline = 70000, response, rejectCommand, advance = 0 } = {}) {
          let now = start;
          const calls = [];
          const remotes = [];
          const command = async (method, params, end) => {
            assert.equal(method, 'script.evaluate');
            assert.equal(params.awaitPromise, true);
            assert.equal(params.target.context, 'pure-context');
            const budget = runInNewContext(budgetCode + '\\ncommandBudget', {})(deadline, end, now);
            calls.push({ end, budget, expression: params.expression });
            if (rejectCommand) { throw new Error('protocol'); }
            let value;
            try {
              value = await runInNewContext(params.expression, {
                document: { querySelector(selector) {
                  assert.equal(selector, '[aria-label="Vault password challenge"]');
                  return present[Math.min(calls.length - 1, present.length - 1)] ? { innerText: 'Password required: UNLOCK' } : null;
                } },
                turn: calls.length,
              }, { timeout: 100 });
            } catch {
              const remote = { type: 'exception', exceptionDetails: {} };
              remotes.push(remote);
              return remote;
            }
            const remote = { type: 'success', result: value === undefined ? { type: 'undefined' } : { type: 'string', value } };
            remotes.push(remote);
            now += advance;
            return response ?? remote;
          };
          const api = runInNewContext(`${requireCode}\\n${helpers(text)}\\n({ evaluate, waitFor })`, {
            command, context: 'pure-context', deadline, active: true,
            performance: { now: () => now },
            setImmediate(callback) { now += 1000; callback(); },
          });
          return { ...api, calls, remotes, now: () => now };
        }
        """;

    @Test
    void oldMissingDomRejectsBeforePresent() throws Exception {
        run("""
            test('old actual absent->present throws invariant on FIRST typed undefined, never reaches present', async () => {
              const f = fixture(original);
              await assert.rejects(f.waitFor(expression), { message: 'invariant' });
              assert.equal(f.calls.length, 1);
              assert.deepEqual(f.remotes, [{ type: 'success', result: { type: 'undefined' } }]);
            });
            """);
    }

    @Test
    void canonicalMissingDomPollsFalseThenTrue() throws Exception {
        run("""
            test('fixed actual absent->present polls false then true within same condition deadline', async () => {
              const f = fixture(fixed);
              await f.waitFor(expression);
              assert.equal(f.calls.length, 2);
              assert.deepEqual(f.remotes.map(r => r.result), [{ type: 'string', value: 'false' }, { type: 'string', value: 'true' }]);
              assert.deepEqual(f.calls.map(c => c.end), [8000, 8000]);
              assert.deepEqual(f.calls.map(c => c.budget), [8000, 7000]);
            });
            """);
    }

    @Test
    void protocolValidationAndAwaitedTruthinessStayUnchanged() throws Exception {
        run("""
            for (const [label, text] of [['old', original], ['fixed', fixed]]) {
              for (const [name, predicate, expectedCalls] of [
                ['already true', expression, 1],
                ['false Promise then true', 'Promise.resolve(turn > 1)', 2],
                ['truthy object', '({ value: false })', 1],
              ]) {
                test(`${label}: ${name} retains if(satisfied) semantics`, async () => {
                  const f = fixture(text, { present: [true] });
                  await f.waitFor(predicate);
                  assert.equal(f.calls.length, expectedCalls);
                });
              }
              test(`${label}: explicit false remains unsatisfied until 8s deadline`, async () => {
                const f = fixture(text);
                await assert.rejects(f.waitFor('false'), { message: 'condition' });
                assert.equal(f.calls.length, 8);
                assert.equal(f.now(), 8000);
              });
              for (const [name, options, predicate, error] of [
                ['script exception', {}, '(() => { throw new Error("synthetic"); })()', 'invariant'],
                ['DOM exception', { present: [false] }, `document.querySelector('[aria-label="Vault password challenge"]').innerText.includes("UNLOCK")`, 'invariant'],
                ['command rejection', { rejectCommand: true }, 'true', 'protocol'],
                ['wrong remote type', { response: { type: 'success', result: { type: 'undefined' } } }, 'true', 'invariant'],
                ['malformed remote', { response: { type: 'success' } }, 'true', undefined],
                ['invalid JSON', { response: { type: 'success', result: { type: 'string', value: '{' } } }, 'true', undefined],
              ]) {
                test(`${label}: ${name} rejects without retry`, async () => {
                  const f = fixture(text, options);
                  await assert.rejects(f.waitFor(predicate), error ? { message: error } : undefined);
                  assert.equal(f.calls.length, 1);
                });
              }
              test(`${label}: general evaluate undefined still rejects unchanged`, async () => {
                const f = fixture(text, { present: [false] });
                await assert.rejects(f.evaluate(expression), { message: 'invariant' });
                assert.equal(f.calls.length, 1);
              });
            }
            """);
    }

    @Test
    void conditionAndJourneyDeadlinesFailClosed() throws Exception {
        run("""
            test('fixed always-absent condition fails closed at 8s, no deadline extension', async () => {
              const f = fixture(fixed, { present: [false] });
              await assert.rejects(f.waitFor(expression), { message: 'condition' });
              assert.equal(f.calls.length, 8);
              assert(f.calls.every(c => c.end === 8000));
              assert(f.remotes.every(r => r.result.value === 'false'));
            });
            test('fixed always-absent condition respects remaining global 70s deadline', async () => {
              const f = fixture(fixed, { present: [false], start: 68000 });
              await assert.rejects(f.waitFor(expression), { message: 'condition' });
              assert.equal(f.calls.length, 2);
              assert.deepEqual(f.calls.map(c => c.end), [70000, 70000]);
              assert.deepEqual(f.calls.map(c => c.budget), [2000, 1000]);
            });
            test('fixed late true cannot pass expired deadline', async () => {
              const f = fixture(fixed, { present: [true], advance: 8000 });
              await assert.rejects(f.waitFor(expression), { message: 'condition' });
              assert.equal(f.calls.length, 1);
            });
            """);
    }

    private void run(final String script) throws Exception {
        final var module = module();
        try (final var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            Process process = null;
            try {
                process = new ProcessBuilder(
                                System.getProperty("bestie.browser.node", "node"),
                                "--input-type=module",
                                "-e",
                                PRELUDE + script,
                                module.toUri().toASCIIString())
                        .start();
                process.getOutputStream().close();
                final var stdout = process.getInputStream();
                final var stderr = process.getErrorStream();
                final var output = readers.submit(() -> readOutput(stdout));
                final var errors = readers.submit(() -> readOutput(stderr));
                assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Node polling test exceeded its finite deadline");
                final var out = output.get(2, TimeUnit.SECONDS);
                final var err = errors.get(2, TimeUnit.SECONDS);
                assertTrue(out.length <= OUTPUT_LIMIT && err.length <= OUTPUT_LIMIT, "Node output exceeded its bound");
                assertEquals(
                        0,
                        process.exitValue(),
                        () -> new String(out, StandardCharsets.UTF_8) + new String(err, StandardCharsets.UTF_8));
            } finally {
                if (process != null) {
                    try {
                        if (process.isAlive()) {
                            process.destroyForcibly();
                        }
                        assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Node polling test could not be reaped");
                    } finally {
                        try {
                            process.getInputStream().close();
                        } finally {
                            try {
                                process.getErrorStream().close();
                            } finally {
                                process.getOutputStream().close();
                            }
                        }
                    }
                }
            }
        }
    }

    private byte[] readOutput(final InputStream stream) throws IOException {
        try (stream) {
            return stream.readNBytes(OUTPUT_LIMIT + 1);
        }
    }

    private Path module() {
        for (var directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            for (final var relative : new String[] {
                "src/test/browser/secrets-browser-scenario.mjs",
                "coding-agent/extensions/bestie/src/test/browser/secrets-browser-scenario.mjs"
            }) {
                final var candidate = directory.resolve(relative);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        throw new IllegalStateException("Cannot locate secrets-browser-scenario.mjs");
    }
}
