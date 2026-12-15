/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static io.yupiik.ia.agent.bestie.bootstrap.BestieWorkerReportProducer.emptyLegacyStaging;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacyReportStagingTest {
    @TempDir
    Path home;

    @Test
    void qualifiesOnlyAnExistingPrivateTreeWithoutStagedArtifacts() throws IOException {
        assertFalse(emptyLegacyStaging(home, false));
        final var root = privateDirectory(home.resolve("report-staging"));
        final var attempt = privateDirectory(root.resolve(UUID.randomUUID().toString()));
        assertTrue(emptyLegacyStaging(home, false));
        assertTrue(emptyLegacyStaging(home, true));
        assertTrue(Files.isDirectory(attempt));

        final var staged = Files.writeString(attempt.resolve("pending-write.tmp"), "report");
        assertFalse(emptyLegacyStaging(home, true));
        assertTrue(Files.isRegularFile(staged));
        Files.delete(staged);

        Files.setPosixFilePermissions(attempt, PosixFilePermissions.fromString("rwxr-x---"));
        assertFalse(emptyLegacyStaging(home, false));
        Files.delete(attempt);
        Files.createSymbolicLink(attempt, privateDirectory(home.resolve("other")));
        assertFalse(emptyLegacyStaging(home, false));
        Files.delete(attempt);
        privateDirectory(root.resolve("unexpected"));
        assertFalse(emptyLegacyStaging(home, false));
    }

    private Path privateDirectory(final Path directory) throws IOException {
        return Files.createDirectory(
                directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }
}
