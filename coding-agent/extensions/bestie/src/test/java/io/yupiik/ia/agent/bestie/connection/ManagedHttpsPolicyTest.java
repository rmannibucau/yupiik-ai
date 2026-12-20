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

import io.yupiik.ia.agent.bestie.configuration.BestieHttpsConfiguration;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.atomic.AtomicBoolean;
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

    @Test
    void enforcesDeploymentCeilingsAndLiveConfiguration(@TempDir final Path temporary) throws Exception {
        final var home = temporary.toRealPath();
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        final var changed = new AtomicBoolean();
        final var policy = new ManagedHttpsPolicy(home, null, new BestieHttpsConfiguration(2, 128), () -> {
            if (changed.get()) {
                throw new SecurityException("Configuration changed");
            }
        });
        final var path = home.resolve(ManagedHttpsPolicy.FILE);
        final var operation = ManagedHttpsInvocation.CONTRACT
                + "\nowner-1\naudit\nrev-1\nmonitor health https://example.invalid/status ";
        Files.writeString(path, operation + "2001 128\n");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        denied(policy);
        Files.writeString(path, operation + "2000 129\n");
        denied(policy);
        Files.writeString(path, operation + "2000 128\n");
        assertTrue(policy.pin("audit", "rev-1").startsWith("owner-1\n"));
        changed.set(true);
        denied(policy);

        final var defaults = new ManagedHttpsPolicy(home);
        Files.writeString(path, operation + "10000 65536\n");
        assertTrue(defaults.pin("audit", "rev-1").startsWith("owner-1\n"));
        Files.writeString(path, operation + "10001 65536\n");
        denied(defaults);
        Files.writeString(path, operation + "10000 65537\n");
        denied(defaults);

        final var raised = new ManagedHttpsPolicy(home, null, new BestieHttpsConfiguration(20, 131_072), () -> {});
        Files.writeString(path, operation + "20000 131072\n");
        assertTrue(raised.pin("audit", "rev-1").startsWith("owner-1\n"));
        Files.writeString(path, operation + "20001 131072\n");
        denied(raised);
        Files.writeString(path, operation + "20000 131073\n");
        denied(raised);
    }

    @Test
    void policyLimitsFitTheDeadlineAndRejectUnrepresentableNumbers(@TempDir final Path temporary) throws Exception {
        final var home = temporary.toRealPath();
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        final var policy = new ManagedHttpsPolicy(
                home, null, new BestieHttpsConfiguration(Integer.MAX_VALUE, Integer.MAX_VALUE), () -> {});
        final var path = home.resolve(ManagedHttpsPolicy.FILE);
        final var operation = ManagedHttpsInvocation.CONTRACT
                + "\nowner-1\naudit\nrev-1\nmonitor health https://example.invalid/status ";
        Files.writeString(path, operation + "2147483647000 2147483647\n");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        assertTrue(policy.pin("audit", "rev-1").startsWith("owner-1\n"));
        Files.writeString(path, operation + "2147483647000 2147483648\n");
        denied(policy);
        Files.writeString(path, operation + Long.MAX_VALUE + " 1\n");
        denied(policy);
        Files.writeString(path, operation + "9223372036854775808 1\n");
        denied(policy);
    }

    private void denied(final ManagedHttpsPolicy policy) {
        assertThrows(BestieJournal.JournalException.class, () -> policy.pin("audit", "rev-1"));
    }
}
