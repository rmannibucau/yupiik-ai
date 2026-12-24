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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieSecretsPageTest {
    @TempDir
    Path home;

    private final BestieManagement.Owner owner = new BestieManagement.Owner("owner");

    @Test
    void navigationAndForeignOwnersCannotOpenOrUnlockStorage() {
        final var calls = new AtomicInteger();
        try (final var prompts = new BestieVaultPrompts()) {
            final var page = BestieSecretsPage.standalone(
                    owner,
                    () -> {
                        calls.incrementAndGet();
                        throw new AssertionError("Navigation must not resolve vault");
                    },
                    prompts,
                    Runnable::run,
                    ignored -> {});
            assertEquals(
                    "locked", page.read(owner, "").toCompletableFuture().join().status());
            assertThrows(SecurityException.class, () -> page.read(new BestieManagement.Owner("foreign"), ""));
            assertThrows(
                    SecurityException.class,
                    () -> page.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "secrets",
                                    BestieManagement.Action.UNLOCK,
                                    "",
                                    "locked",
                                    "locked",
                                    "request",
                                    false,
                                    Map.of())));
            assertEquals(0, calls.get());
        }
    }

    @Test
    void writeOnlyOperationsBindBothRevisionsAndProtectBeforePersistence() throws Exception {
        final var unlocks = new AtomicInteger();
        final List<String> protectedValues = new ArrayList<>();
        Files.createDirectory(
                home.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var prompts = new BestieVaultPrompts();
                final var vault = new Pkcs12Vault(
                        home.resolve("vault"),
                        (policy, purpose) -> {
                            unlocks.incrementAndGet();
                            return CompletableFuture.completedFuture("test-password".toCharArray());
                        },
                        new VaultUnlock.Policy(true),
                        () -> {})) {
            final var page =
                    BestieSecretsPage.standalone(owner, () -> vault, prompts, Runnable::run, protectedValues::add);
            page.mutate(owner, command(BestieManagement.Action.UNLOCK, "", "locked", "locked", Map.of()))
                    .toCompletableFuture()
                    .join();
            final var initial = page.read(owner, "").toCompletableFuture().join();
            assertEquals("available", initial.status());
            final var saved = page.mutate(
                            owner,
                            command(
                                    BestieManagement.Action.SAVE,
                                    "_TOKEN",
                                    initial.revision(),
                                    initial.revision(),
                                    Map.of("value", "tiny")))
                    .toCompletableFuture()
                    .join();
            assertEquals("saved", saved.status());
            assertEquals(List.of("tiny"), protectedValues);
            final var current = page.read(owner, "").toCompletableFuture().join();
            assertEquals(1, current.rows().size());
            assertFalse(current.toString().contains("tiny"));
            final var row = current.rows().getFirst();
            assertEquals(
                    "stale-revision",
                    page.mutate(
                                    owner,
                                    command(
                                            BestieManagement.Action.DELETE,
                                            "_TOKEN",
                                            current.revision(),
                                            "wrong-entry-revision",
                                            Map.of()))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(
                    "saved",
                    page.mutate(
                                    owner,
                                    command(
                                            BestieManagement.Action.DELETE,
                                            "_TOKEN",
                                            current.revision(),
                                            row.revision(),
                                            Map.of()))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertTrue(page.read(owner, "").toCompletableFuture().join().rows().isEmpty());
            final var acquired = unlocks.get();
            vault.lock();
            assertEquals(
                    "locked", page.read(owner, "").toCompletableFuture().join().status());
            assertEquals(acquired, unlocks.get(), "Polling must not initiate credential acquisition");
        }
    }

    @Test
    void terminalAndUnicodeControlsNeverAppearInMaskedPreviews() throws Exception {
        Files.createDirectory(
                home.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var vault = new Pkcs12Vault(
                home.resolve("vault"),
                (policy, purpose) -> CompletableFuture.completedFuture("test-password".toCharArray()),
                new VaultUnlock.Policy(true),
                () -> {})) {
            for (final var value :
                    List.of("\u001b]52;c;private-data\u0007", "\u202eprivate-data", "line\nsecret-data")) {
                final var catalog = vault.management().list();
                vault.management().put("TOKEN", value.toCharArray(), catalog.revision());
                assertEquals(
                        "********",
                        vault.management().list().entries().getFirst().preview());
            }
        }
    }

    @Test
    void challengeIdentityCancellationTimeoutAndCloseFenceLateAnswers() throws Exception {
        try (final var prompts = BestieVaultPrompts.expiring(Duration.ofSeconds(1))) {
            final var pending = prompts.request(VaultUnlock.Purpose.UNLOCK).toCompletableFuture();
            final var old = prompts.challenge();
            assertNotNull(old);
            final var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
            assertNull(prompts.challenge());
            final var password = "not-retained".toCharArray();
            assertThrows(SecurityException.class, () -> prompts.answer(old.id(), password));
            assertArrayEquals(new char[password.length], password);
        }
        try (final var prompts = new BestieVaultPrompts()) {
            final var pending = prompts.request(VaultUnlock.Purpose.PERSIST).toCompletableFuture();
            final var challenge = prompts.challenge();
            prompts.cancel();
            assertTrue(pending.isCompletedExceptionally());
            final var late = "late".toCharArray();
            assertThrows(SecurityException.class, () -> prompts.answer(challenge.id(), late));
            assertTrue(Arrays.equals(new char[late.length], late));
            assertDoesNotThrow(prompts::close);
            assertTrue(prompts.request(VaultUnlock.Purpose.UNLOCK)
                    .toCompletableFuture()
                    .isCompletedExceptionally());
        }
    }

    private BestieManagement.Command command(
            final BestieManagement.Action action,
            final String name,
            final String catalog,
            final String entry,
            final Map<String, Object> input) {
        return new BestieManagement.Command("secrets", action, name, catalog, entry, "request", true, input);
    }
}
