/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.connection;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedHttpsPolicyTest {
    @Test
    void requiresPrivateExplicitOwnerSelectionOfTheExactTaskRevision(@TempDir final Path temporary) throws Exception {
        final var home = temporary.toRealPath();
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        final var policy = new ManagedHttpsPolicy(home);
        final var path = home.resolve(ManagedHttpsPolicy.FILE);
        denied(policy);
        final var header = ManagedHttpsInvocation.CONTRACT + "\nowner-1\naudit\nrev-1\n";
        final var endpoint = "https://example.invalid/status";
        Files.writeString(path, header + "monitor health " + endpoint + " 1000 128\n");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
        denied(policy);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        final var pin = policy.pin("audit", "rev-1");
        assertTrue(pin.matches("owner-1\nmonitor health [0-9a-f]{64}"));
        assertFalse(pin.contains(endpoint));
        assertThrows(BestieJournal.JournalException.class, () -> policy.pin("audit", "rev-2"));
        assertThrows(BestieJournal.JournalException.class, () -> policy.pin("another-task", "rev-1"));
        Files.writeString(path, header + "monitor health " + endpoint + " 2000 128\n");
        assertNotEquals(pin, policy.pin("audit", "rev-1"));
        Files.writeString(path, header + "monitor health " + endpoint + "?not=permitted 1000 128\n");
        denied(policy);
        final var moved = Files.move(path, home.resolve("elsewhere"));
        Files.createSymbolicLink(path, moved);
        denied(policy);
    }

    private void denied(final ManagedHttpsPolicy policy) {
        assertThrows(BestieJournal.JournalException.class, () -> policy.pin("audit", "rev-1"));
    }
}
