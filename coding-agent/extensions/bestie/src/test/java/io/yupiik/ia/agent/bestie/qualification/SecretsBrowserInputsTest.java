/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.bestie.bootstrap.JavaSecretsBrowserJourney;
import io.yupiik.ia.agent.bestie.bootstrap.SecretsBrowserFixture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Input failures only: never starts an application, browser or network listener. */
@Timeout(30)
class SecretsBrowserInputsTest {
    @TempDir
    private Path directory;

    @Test
    void explicitArtifactDigestIsRequiredBeforeAcquisition() throws Exception {
        final var parent = privateParent();
        for (final var digest : List.of("", "0".repeat(63), "0".repeat(65), "A".repeat(64), "g".repeat(64))) {
            assertThrows(
                    IllegalStateException.class,
                    () -> SecretsBrowserFixture.open(parent, directory.resolve("absent.jar"), digest));
            assertEmpty(parent);
        }
    }

    @Test
    void wrongArtifactDigestCannotReachApplicationStartup() throws Exception {
        final var parent = privateParent();
        final var jar = Files.writeString(directory.resolve("not-a-jar"), "not an archive");
        assertThrows(IllegalStateException.class, () -> SecretsBrowserFixture.open(parent, jar, "0".repeat(64)));
        assertEmpty(parent);
    }

    @Test
    void malformedArchiveWithMatchingDigestStillCleansItsAcquisition() throws Exception {
        final var parent = privateParent();
        final var jar = Files.writeString(directory.resolve("not-a-jar"), "not an archive");
        final var digest =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        assertThrows(IOException.class, () -> SecretsBrowserFixture.open(parent, jar, digest));
        assertEmpty(parent);
    }

    @Test
    void successfulFixtureCleanupCanBeRepeatedWithoutStartup() throws Exception {
        final var parent = privateParent();
        final var fixture = unstartedFixture(parent);
        fixture.close();
        fixture.close();
        assertEmpty(parent);
    }

    @Test
    void failedTraversalCannotBecomeSuccessfulOnRepeatedClose() throws Exception {
        final var parent = privateParent();
        final var fixture = unstartedFixture(parent);
        final Path root;
        try (final var children = Files.list(parent)) {
            root = children.findFirst().orElseThrow();
        }
        final var blocked = Files.createDirectory(root.resolve("blocked"));
        Files.writeString(blocked.resolve("retained"), "fixture-only");
        try {
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("---------"));
            assumeTrue(!Files.isReadable(blocked), "Requires an unprivileged POSIX filesystem user");
            assertThrows(IllegalStateException.class, fixture::close);
            assertThrows(IllegalStateException.class, fixture::close);
        } finally {
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rwx------"));
        }
        // Restoring access is test teardown, not proof that the failed close removed its resources.
        assertTrue(Files.isRegularFile(blocked.resolve("retained")));
        assertThrows(IllegalStateException.class, fixture::close);
    }

    @Test
    void missingPrivateJourneyArgumentsFailWithoutLeakingDiagnostics() throws Exception {
        final var output = directory.resolve("journey.out");
        final var errors = directory.resolve("journey.err");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        JavaSecretsBrowserJourney.class.getName())
                .redirectOutput(output.toFile())
                .redirectError(errors.toFile())
                .start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Private journey did not reject missing inputs");
            assertEquals(2, process.exitValue());
            assertEquals("{\"schema\":1,\"status\":\"HOLD\",\"checks\":[]}\n", Files.readString(output));
            assertEquals("", Files.readString(errors));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Owned child termination unconfirmed");
            }
        }
    }

    @Test
    void malformedScenarioInputsCannotIssueBrowserCommandsOrRetainListeners() throws Exception {
        final var script = """
                import assert from 'node:assert/strict';
                import { runSecrets } from './src/test/browser/secrets-browser-scenario.mjs';
                for (const value of ['not-json', '{}', '{"schema":2}', '{"schema":1,"password":"PRIVATE_CANARY"}']) {
                  const listeners = new Map();
                  const socket = {
                    addEventListener(type, handler) { listeners.set(type, handler); },
                    removeEventListener(type, handler) { assert.equal(listeners.get(type), handler); listeners.delete(type); },
                    send() { assert.fail('Malformed input reached browser dispatch'); },
                  };
                  const lines = { async next() { return { done: false, value }; } };
                  const answer = await runSecrets(lines, socket, async () => assert.fail('Unexpected control'));
                  assert.deepEqual(answer, { schema: 1, status: 'failed', checks: [] });
                  assert.equal(JSON.stringify(answer).includes('PRIVATE_CANARY'), false);
                  assert.equal(listeners.size, 0);
                }
                """;
        final var output = directory.resolve("node.out");
        final var process = new ProcessBuilder(
                        System.getProperty("bestie.browser.node", "node"), "--input-type=module", "-e", script)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Scenario input checks exceeded their bound");
            assertEquals(0, process.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Owned Node termination unconfirmed");
            }
        }
    }

    private Path privateParent() throws Exception {
        return Files.createDirectory(
                directory.resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private SecretsBrowserFixture unstartedFixture(final Path parent) throws Exception {
        // Test-fixture construction only: keep application startup unreachable without expanding its public API.
        final var constructor = SecretsBrowserFixture.class.getDeclaredConstructor(Path.class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(parent, "0".repeat(64));
    }

    private void assertEmpty(final Path path) throws Exception {
        try (final var children = Files.list(path)) {
            assertEquals(0, children.count(), "Failed fixture acquisition left private resources");
        }
    }
}
