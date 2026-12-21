/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieSecretNamesCompletionTest {
    private final BestieManagement.Owner owner = new BestieManagement.Owner("owner");

    @Test
    void lockedCompletionDoesNotResolveStorageOrIncludeAnExistingUnlockChallenge() {
        final var calls = new AtomicInteger();
        try (final var prompts = new BestieVaultPrompts()) {
            prompts.request(VaultUnlock.Purpose.UNLOCK);
            final var page = BestieSecretsPage.standalone(
                    owner,
                    () -> {
                        calls.incrementAndGet();
                        throw new AssertionError("Completion cannot resolve locked storage");
                    },
                    prompts,
                    Runnable::run,
                    ignored -> fail("Completion cannot register values"));
            final var management = new BestieManagement(Map.of("secrets", page));
            for (int i = 0; i < 2; i++) {
                final var names = management
                        .read(owner, "secrets", "names")
                        .toCompletableFuture()
                        .join();
                assertEquals("locked", names.status());
                assertTrue(names.rows().isEmpty());
                assertTrue(names.actions().isEmpty());
                assertFalse(names.json().toString().contains(prompts.challenge().id()));
            }
            assertThrows(
                    SecurityException.class,
                    () -> management.read(new BestieManagement.Owner("foreign"), "secrets", "names"));
            assertEquals(0, calls.get());
            assertEquals(
                    1,
                    page.read(owner, "").toCompletableFuture().join().rows().size(),
                    "Dedicated Secrets management still exposes its pending unlock challenge");
        }
    }

    @Test
    void authenticatedCompletionPayloadContainsOnlyBoundedNamesAndOpaqueMetadata(@TempDir final Path home)
            throws Exception {
        final var unlocks = new AtomicInteger();
        Files.createDirectory(
                home.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var prompts = new BestieVaultPrompts();
                final var support = new UiTestSupport(home);
                final var capabilities =
                        new BestieAccessCapabilities(support.clock(), Set.of("manage"), statefulJwt());
                final var vault = new Pkcs12Vault(
                        home.resolve("vault"),
                        (policy, purpose) -> {
                            unlocks.incrementAndGet();
                            return CompletableFuture.completedFuture("test-password".toCharArray());
                        },
                        new VaultUnlock.Policy(true),
                        () -> {})) {
            final var page = BestieSecretsPage.standalone(
                    owner, () -> vault, prompts, Runnable::run, ignored -> fail("Completion cannot register values"));
            page.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "secrets",
                                    BestieManagement.Action.UNLOCK,
                                    "",
                                    "locked",
                                    "locked",
                                    "unlock",
                                    true,
                                    Map.of()))
                    .toCompletableFuture()
                    .join();
            // Populate via the vault owner surface, then observe the separate management projections.
            for (final var name : List.of("TOKEN", "_" + "A".repeat(127), "ALPHA")) {
                vault.management()
                        .put(
                                name,
                                "ab-private-value-yz".toCharArray(),
                                vault.revisions().revision());
            }
            final var acquired = unlocks.get();
            final var management = new BestieManagement(Map.of("secrets", page));
            final var ordinary =
                    management.read(owner, "secrets", "").toCompletableFuture().join();
            assertEquals("ab****yz", ordinary.rows().getFirst().fields().get("preview"));
            final var names = management
                    .read(owner, "secrets", "names")
                    .toCompletableFuture()
                    .join();
            assertEquals("available", names.status());
            assertEquals(vault.revisions().revision(), names.revision());
            final var expectedNames =
                    new ArrayList<>(vault.revisions().entries().keySet());
            expectedNames.sort(String::compareTo);
            assertEquals(
                    expectedNames,
                    names.rows().stream().map(BestieManagement.Row::id).toList());
            assertTrue(names.rows().size() <= Pkcs12Vault.MAX_ENTRIES);
            assertTrue(names.actions().isEmpty());
            names.rows().forEach(row -> {
                assertEquals(row.id(), row.title());
                assertEquals(vault.revisions().entries().get(row.id()), row.revision());
                assertTrue(row.fields().isEmpty());
                assertTrue(row.actions().isEmpty());
            });
            final var payload = support.mapper().toString(names.json());
            assertFalse(payload.contains("preview"));
            assertFalse(payload.contains("ab****yz"));
            assertFalse(payload.contains("ab-private-value-yz"));
            // Exercise the existing authenticated read routing directly: no listener or service is started.
            final var endpoint = new BestieManagementEndpoints(management, capabilities, owner, support.mapper())
                    .endpoints()
                    .getFirst();
            assertEquals(
                    401,
                    endpoint.handle(request(null)).toCompletableFuture().join().status());
            final var token = "Bearer " + capabilities.pair(capabilities.createPairing());
            final var response =
                    endpoint.handle(request(token)).toCompletableFuture().join();
            assertEquals(200, response.status());
            assertEquals(names.json(), support.mapper().fromString(Object.class, responseText(response)));
            assertEquals(List.of("private, no-store"), response.headers().get("cache-control"));
            assertEquals(ordinary.revision(), names.revision());
            capabilities.revoke(token);
            assertEquals(
                    401,
                    endpoint.handle(request(token)).toCompletableFuture().join().status());
            vault.lock();
            final var locked = management
                    .read(owner, "secrets", "names")
                    .toCompletableFuture()
                    .join();
            assertEquals("locked", locked.status());
            assertTrue(locked.rows().isEmpty());
            assertTrue(locked.actions().isEmpty());
            assertEquals(acquired, unlocks.get(), "Metadata reads, including after lock, never acquire credentials");
        }
    }

    private String responseText(final Response response) throws Exception {
        final var result = new CompletableFuture<String>();
        final var bytes = new ByteArrayOutputStream();
        response.body().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final ByteBuffer buffer) {
                final var chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(final Throwable failure) {
                result.completeExceptionally(failure);
            }

            @Override
            public void onComplete() {
                result.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return result.get(5, TimeUnit.SECONDS);
    }

    private Request request(final String token) {
        return (Request) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Request.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "method" -> "GET";
                    case "path" -> "/api/bestie/secrets/names";
                    case "query" -> "";
                    case "header" -> "authorization".equals(args[0]) ? token : null;
                    default -> throw new AssertionError("Unexpected request operation: " + method.getName());
                });
    }
}
