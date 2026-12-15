/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class BrowserQualificationResultTest {
    @Test
    void reportsOnlyAfterCleanupAndFinalizesOnce() throws Exception {
        run("""
                let release;
                let cleanups = 0;
                const writes = [];
                const finish = browserQualificationFinalizer({
                  snapshot: () => ({ functionalPassed: true, browser: '161.0', checks: ['actual assertion'] }),
                  cleanup: () => { cleanups++; return new Promise(resolve => { release = resolve; }); },
                  writeResult: async result => { writes.push(result); },
                });
                const pending = finish();
                assert.equal(finish(), pending);
                assert.equal(writes.length, 0);
                release({ status: 'passed', failures: [] });
                const result = await pending;
                assert.equal(result.status, 'passed');
                assert.equal(result.schema, 2);
                assert.equal(result.functionality, 'passed');
                assert.deepEqual(result.cleanup, { status: 'passed', failures: [] });
                assert.equal(result.containment, 'not-attested-by-browser-harness');
                assert.equal(await finish(), result);
                assert.equal(cleanups, 1);
                assert.equal(writes.length, 1);
                """);
    }

    @Test
    void functionalSuccessCannotHideCleanupFailure() throws Exception {
        run("""
                for (const cleanup of [
                  async () => ({ status: 'failed', failures: ['profile'] }),
                  async () => { throw new Error('PRIVATE_CANARY'); },
                  async () => undefined,
                  async () => ({ status: 'passed', failures: ['browser-process'] }),
                  async () => ({ status: 'failed', failures: ['PRIVATE_CANARY'] }),
                ]) {
                  const finish = browserQualificationFinalizer({
                    snapshot: () => ({ functionalPassed: true, browser: '161.0', checks: [] }),
                    cleanup, writeResult: async () => {},
                  });
                  const result = await finish();
                  assert.equal(result.status, 'failed');
                  assert.equal(result.functionality, 'passed');
                  assert.equal(result.cleanup.status, 'failed');
                  assert.ok(result.cleanup.failures.length > 0);
                  assert.equal(JSON.stringify(result).includes('PRIVATE_CANARY'), false);
                }
                """);
    }

    @Test
    void functionalFailureRemainsDistinctFromSuccessfulCleanup() throws Exception {
        run("""
                for (const functionalPassed of [false, undefined, 'true', 1]) {
                  const finish = browserQualificationFinalizer({
                    snapshot: () => ({ functionalPassed, checks: ['only a partial assertion'] }),
                    cleanup: async () => ({ status: 'passed', failures: [] }),
                    writeResult: async () => {},
                  });
                  const result = await finish();
                  assert.equal(result.functionality, 'failed');
                  assert.equal(result.cleanup.status, 'passed');
                  assert.equal(result.status, 'failed');
                  assert.equal(result.failure, 'browser-checks-incomplete');
                }
                """);
    }

    @Test
    void watchdogFailureCannotBeOverwrittenByLateFunctionalCompletion() throws Exception {
        run("""
                const state = { functionalPassed: false, timedOut: true, checks: [] };
                const finish = browserQualificationFinalizer({
                  snapshot: () => state,
                  cleanup: async () => {
                    state.functionalPassed = true;
                    return { status: 'passed', failures: [] };
                  },
                  writeResult: async () => {},
                });
                const result = await finish();
                assert.equal(result.functionality, 'failed');
                assert.equal(result.cleanup.status, 'passed');
                assert.equal(result.status, 'failed');
                """);
    }

    @Test
    void failedResultPublicationIsNotRetried() throws Exception {
        run("""
                let writes = 0;
                let cleanups = 0;
                const finish = browserQualificationFinalizer({
                  snapshot: () => ({ functionalPassed: true, checks: [] }),
                  cleanup: async () => { cleanups++; return { status: 'passed', failures: [] }; },
                  writeResult: async () => { writes++; throw new Error('write rejected'); },
                });
                const first = finish();
                await assert.rejects(first, /write rejected/);
                assert.equal(finish(), first);
                await assert.rejects(finish(), /write rejected/);
                assert.equal(cleanups, 1);
                assert.equal(writes, 1);
                """);
    }

    private void run(final String assertions) throws Exception {
        final var module = Path.of("src/test/browser/browser-qualification-result.mjs")
                .toAbsolutePath()
                .toUri()
                .toString();
        final var script = """
                import assert from 'node:assert/strict';
                const { browserQualificationFinalizer } = await import(process.argv[1]);
                """ + assertions + "\nconsole.log('RESULT_TEST_PASS');\n";
        final var process = new ProcessBuilder(
                        System.getProperty("bestie.browser.node", "node"), "--input-type=module", "-e", script, module)
                .redirectErrorStream(true)
                .start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Result-helper test deadline exceeded");
            final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            assertEquals("RESULT_TEST_PASS", output.strip());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Result-helper test child remains alive");
            }
            process.getInputStream().close();
            process.getOutputStream().close();
        }
    }
}
