/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieVaultServiceTest {
    @TempDir
    Path home;

    @Test
    void constructionAndUnusedShutdownDoNotCreateStorageOrAcquireCredentials() {
        final var acquisitions = new AtomicInteger();
        final var authority = new AtomicInteger();
        try (final var prompts = new BestieVaultPrompts();
                final var service = BestieVaultService.standalone(
                        home.resolve("secrets"),
                        (policy, purpose) -> {
                            acquisitions.incrementAndGet();
                            return CompletableFuture.failedFuture(new AssertionError("Unexpected acquisition"));
                        },
                        new BestieInvocationPolicy(false),
                        authority::incrementAndGet,
                        prompts)) {
            assertNotNull(service);
            assertFalse(Files.exists(home.resolve("secrets")));
            assertEquals(0, authority.get());
        }
        assertFalse(Files.exists(home.resolve("secrets")));
        assertEquals(0, acquisitions.get());
    }

    @Test
    void shutdownFencesPendingUnlockAndFutureLookups() {
        final var password = new CompletableFuture<char[]>();
        try (final var prompts = new BestieVaultPrompts();
                final var service = BestieVaultService.standalone(
                        home.resolve("secrets"),
                        (policy, purpose) -> password,
                        new BestieInvocationPolicy(true),
                        () -> {},
                        prompts)) {
            final var vault = service.vault();
            final var unlocking = vault.unlock().toCompletableFuture();
            assertFalse(unlocking.isDone());
            assertDoesNotThrow(service::close);
            assertTrue(unlocking.isCompletedExceptionally());
            assertThrows(IllegalStateException.class, service::vault);
            final var late = "not-retained".toCharArray();
            password.complete(late);
            assertArrayEquals(new char[late.length], late);
            assertFalse(vault.isUnlocked());
        }
    }
}
