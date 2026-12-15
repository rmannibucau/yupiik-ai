/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportUsersPageTest {
    @TempDir
    Path home;

    private final BestieManagement.Owner owner = new BestieManagement.Owner("owner");

    @Test
    void showsUsernameAndRoleWithoutExposingPasswordsOrImplicitlyUnlocking() throws Exception {
        final var unlocks = new AtomicInteger();
        final var protectedValues = new ArrayList<String>();
        final var directory = Files.createDirectory(
                home.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var vault = new Pkcs12Vault(
                directory,
                (policy, purpose) -> {
                    unlocks.incrementAndGet();
                    return CompletableFuture.completedFuture("vault-password".toCharArray());
                },
                new VaultUnlock.Policy(true),
                () -> {})) {
            final var page = BestieReportUsersPage.standalone(owner, () -> vault, Runnable::run, protectedValues::add);
            assertEquals(
                    "locked", page.read(owner, "").toCompletableFuture().join().status());
            assertEquals(0, unlocks.get());
            assertThrows(SecurityException.class, () -> page.read(new BestieManagement.Owner("foreign"), ""));
            assertThrows(IllegalArgumentException.class, () -> page.read(owner, "user"));
            vault.unlock().toCompletableFuture().join();
            final var create = command(BestieManagement.Action.SAVE, Map.of("password", "report-password"));
            assertFalse(create.toString().contains("report-password"));
            final var result = page.mutate(owner, create).toCompletableFuture().join();
            assertEquals(Map.of(), result.data());
            assertFalse(result.toString().contains("report-password"));
            assertEquals(List.of("report-password"), protectedValues);
            final var view = page.read(owner, "").toCompletableFuture().join();
            assertEquals(
                    List.of("reader@example.com"),
                    view.rows().stream().map(BestieManagement.Row::id).toList());
            assertEquals(Map.of("role", "VIEWER"), view.rows().getFirst().fields());
            assertEquals(
                    List.of(BestieManagement.Action.DELETE, BestieManagement.Action.CHANGE_ROLE),
                    view.rows().getFirst().actions());
            assertFalse(view.toString().contains("report-password"));
            assertThrows(
                    RuntimeException.class,
                    () -> page.mutate(owner, create).toCompletableFuture().join());
            // The vault fences further reads/writes after a failed persistence operation.
            vault.unlock().toCompletableFuture().join();
            page.mutate(owner, command(BestieManagement.Action.DELETE, Map.of()))
                    .toCompletableFuture()
                    .join();
            assertTrue(page.read(owner, "").toCompletableFuture().join().rows().isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> page.mutate(owner, command(BestieManagement.Action.DELETE, Map.of("password", "invalid"))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> page.mutate(
                            owner, command(BestieManagement.Action.SAVE, Map.of("password", "", "extra", "no"))));
            assertThrows(
                    SecurityException.class,
                    () -> new BestieManagement.Command(
                            "report-users",
                            BestieManagement.Action.SAVE,
                            "reader",
                            "accounts",
                            "account",
                            "request",
                            false,
                            Map.of("password", "report-password")));
        }
    }

    private BestieManagement.Command command(final BestieManagement.Action action, final Map<String, Object> input) {
        return new BestieManagement.Command(
                "report-users", action, "reader@example.com", "accounts", "account", "request", true, input);
    }
}
