/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieInvocationPolicy;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieVaultService;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerCredentials;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieSecretsPage;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Generated management/service beans, actual PKCS12 and actual delivered-file backend.
 * The owner identity is supplied by the embedding test, not authenticated over HTTP here.
 * No systemd blob provenance/decryption, native executable, worker launch or provider is simulated as qualified.
 */
class SecretsCredentialJoinedTest {
    private static final String PASSWORD = "synthetic-delivered-password\n";
    private static final String FIRST = "ab-synthetic-delivered-first-yz";
    private static final String NEXT = "cd-synthetic-delivered-next-wx";
    private static final String MODEL = "$synthetic/model";

    @TempDir
    private Path root;

    @Test
    void lazyUnattendedGeneratedManagementReacquiresAndFencesEnvironmentGrants() throws Exception {
        final var home = privateDirectory("home");
        final var delivery = privateDirectory("credentials").resolve("password");
        String retainedRevision;
        try (final var joined = new Joined(home, delivery)) {
            joined.assertLazy();
            assertFalse(Files.exists(home.resolve("secrets")));
            // Construction and navigation succeed even though delivery does not exist yet.
            assertEquals(
                    "unlock-pending",
                    joined.command(BestieManagement.Action.UNLOCK, "", "locked", "locked", Map.of())
                            .status());
            assertEquals("locked", joined.view().status());
            assertNull(joined.prompts.challenge(), "No interactive fallback for unattended failure");
            assertFalse(Files.exists(home.resolve("secrets/vault.p12")));
            deliver(delivery, PASSWORD);
            joined.unlock();
            assertFalse(Files.exists(home.resolve("secrets/vault.p12")), "Unlock alone does not persist a catalog");
            final var empty = joined.view();
            joined.save("TOKEN", FIRST, empty, empty.revision(), "saved");
            final var initial = joined.view();
            assertEquals("ab****yz", joined.row(initial).fields().get("preview"));
            final var credentials = joined.credentials();
            final var grants =
                    credentials.select(List.of(), Map.of("APP_TOKEN", "${secrets.TOKEN}"), Set.of("token"), MODEL);
            final var resolver = credentials.bind(MODEL, "local", grants);
            assertEquals("APP_TOKEN", grants.getFirst().environment());
            assertEquals(FIRST, resolver.resolve(grants.getFirst()));
            joined.assertRedacted(FIRST);
            assertFalse(joined.mapper.toString(grants).contains(FIRST));
            assertFalse(joined.registry.mandatoryValues().contains(PASSWORD));

            final var disk = Files.readAllBytes(home.resolve("secrets/vault.p12"));
            Files.delete(delivery);
            assertEquals(FIRST, resolver.resolve(grants.getFirst()), "Only unlocked keystore state is needed for use");
            joined.save("TOKEN", NEXT, initial, joined.row(initial).revision(), "not-confirmed");
            assertArrayEquals(disk, Files.readAllBytes(home.resolve("secrets/vault.p12")));
            assertEquals(initial.revision(), joined.view().revision());
            assertNull(joined.prompts.challenge());

            deliver(delivery, "wrong-synthetic-password");
            joined.save("TOKEN", NEXT, initial, joined.row(initial).revision(), "not-confirmed");
            assertArrayEquals(disk, Files.readAllBytes(home.resolve("secrets/vault.p12")));
            assertEquals("locked", joined.view().status());
            assertThrows(SecurityException.class, () -> resolver.resolve(grants.getFirst()));
            deliver(delivery, PASSWORD);
            joined.unlock();
            assertEquals(initial.revision(), joined.view().revision());
            // A stale management request cannot become a successful write after credential restoration.
            joined.save("TOKEN", NEXT, empty, empty.revision(), "stale-revision");
            assertArrayEquals(disk, Files.readAllBytes(home.resolve("secrets/vault.p12")));
            joined.save("TOKEN", NEXT, initial, joined.row(initial).revision(), "saved");
            final var rotated = joined.view();
            retainedRevision = rotated.revision();
            assertNotEquals(joined.row(initial).revision(), joined.row(rotated).revision());
            assertThrows(SecurityException.class, () -> resolver.resolve(grants.getFirst()));
            final var fresh =
                    credentials.select(List.of(), Map.of("APP_TOKEN", "${secrets.TOKEN}"), Set.of("token"), MODEL);
            assertNotEquals(grants.getFirst().fingerprint(), fresh.getFirst().fingerprint());
            assertEquals(NEXT, credentials.bind(MODEL, "local", fresh).resolve(fresh.getFirst()));
            joined.assertRedacted(FIRST);
            joined.assertRedacted(NEXT);
            assertFalse(rotated.toString().contains(NEXT));
        }
        try (final var reopened = new Joined(home, delivery)) {
            reopened.assertLazy();
            assertTrue(reopened.registry.mandatoryValues().isEmpty());
            reopened.unlock();
            final var restored = reopened.view();
            assertEquals(retainedRevision, restored.revision());
            assertEquals("cd****wx", reopened.row(restored).fields().get("preview"));
            final var credentials = reopened.credentials();
            final var grants =
                    credentials.select(List.of(), Map.of("APP_TOKEN", "${secrets.TOKEN}"), Set.of("token"), MODEL);
            final var resolver = credentials.bind(MODEL, "local", grants);
            assertEquals(NEXT, resolver.resolve(grants.getFirst()));
            reopened.assertRedacted(NEXT);
            assertEquals(
                    "saved",
                    reopened.command(
                                    BestieManagement.Action.DELETE,
                                    "TOKEN",
                                    restored.revision(),
                                    reopened.row(restored).revision(),
                                    Map.of())
                            .status());
            assertThrows(SecurityException.class, () -> resolver.resolve(grants.getFirst()));
            assertTrue(reopened.view().rows().isEmpty());
            reopened.assertRedacted(NEXT);
            assertNull(reopened.prompts.challenge());
        }
    }

    @Test
    void malformedDeliveredPasswordCannotUnlockOrModifyExistingEncryptedCatalog() throws Exception {
        final var home = privateDirectory("home");
        final var delivery = privateDirectory("credentials").resolve("password");
        deliver(delivery, PASSWORD);
        try (final var joined = new Joined(home, delivery)) {
            joined.unlock();
            final var empty = joined.view();
            joined.save("TOKEN", FIRST, empty, empty.revision(), "saved");
            final var saved = joined.view();
            final var disk = Files.readAllBytes(home.resolve("secrets/vault.p12"));
            for (final var suffix :
                    List.of(new byte[] {(byte) 0xc3}, new byte[] {(byte) 0xc3, 0x28}, new byte[] {(byte) 0xff})) {
                final var prefix = PASSWORD.getBytes(StandardCharsets.UTF_8);
                final var malformed = Arrays.copyOf(prefix, prefix.length + suffix.length);
                System.arraycopy(suffix, 0, malformed, prefix.length, suffix.length);
                try {
                    Files.write(delivery, malformed);
                    joined.save("TOKEN", NEXT, saved, joined.row(saved).revision(), "not-confirmed");
                    assertArrayEquals(disk, Files.readAllBytes(home.resolve("secrets/vault.p12")));
                    joined.command(BestieManagement.Action.LOCK, "", saved.revision(), saved.revision(), Map.of());
                    assertEquals(
                            "unlock-pending",
                            joined.command(BestieManagement.Action.UNLOCK, "", "locked", "locked", Map.of())
                                    .status());
                    assertEquals("locked", joined.view().status());
                    assertNull(joined.prompts.challenge());
                    deliver(delivery, PASSWORD);
                    joined.unlock();
                    assertEquals(saved.revision(), joined.view().revision());
                } finally {
                    Arrays.fill(prefix, (byte) 0);
                    Arrays.fill(malformed, (byte) 0);
                }
            }
        }
    }

    @Test
    void deliveredUtf8IsExactAndBoundedIncludingSupplementaryCharacters() throws Exception {
        final var delivery = privateDirectory("credentials").resolve("password");
        final var backend = new SystemdCredentialUnlock(delivery);
        // Four-byte code points exercise UTF-8 bytes versus UTF-16 output capacity without non-ASCII source.
        for (final var value : List.of("  password\n", "\ud83d\udd10".repeat(1024))) {
            deliver(delivery, value);
            final var acquired = backend.acquire(new VaultUnlock.Policy(false), VaultUnlock.Purpose.PERSIST)
                    .toCompletableFuture()
                    .join();
            try {
                assertArrayEquals(value.toCharArray(), acquired);
            } finally {
                Arrays.fill(acquired, '\0');
            }
        }
        deliver(delivery, "\ud83d\udd10".repeat(1024) + "x");
        assertThrows(
                Exception.class,
                () -> backend.acquire(new VaultUnlock.Policy(false), VaultUnlock.Purpose.UNLOCK)
                        .toCompletableFuture()
                        .join());
    }

    private Path privateDirectory(final String name) throws Exception {
        return Files.createDirectory(
                root.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static void deliver(final Path path, final String password) throws Exception {
        if (!Files.exists(path)) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(path, password);
    }

    private static final class Joined implements AutoCloseable {
        private final Path home;
        private final AtomicInteger profiles = new AtomicInteger();
        private final AtomicInteger configurations = new AtomicInteger();
        private final BestieManagement.Owner owner = new BestieManagement.Owner("joined-owner");
        private final SecretRegistry registry = new SecretRegistry(null, List.of(), null, List.of());
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final List<Instance<?>> handles = new ArrayList<>();
        private final RuntimeContainer container;
        private final BestieSecretsPage page;
        private final BestieVaultService service;
        private final BestieVaultPrompts prompts;
        private final JsonMapper mapper;

        private Joined(final Path home, final Path delivery) {
            this.home = home;
            container = ConfiguringContainer.of()
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieProductProfile.class, () -> {
                        profiles.incrementAndGet();
                        return new BestieProductProfile(
                                home.resolve("ordinary"),
                                home.resolve("ordinary/configuration.json"),
                                home,
                                home.resolve("bestie.json"));
                    }))
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, Configuration.class, () -> key -> {
                        if ("yca.bestie.vault.credentialFile".equals(key)) {
                            configurations.incrementAndGet();
                            return Optional.of(delivery.toString());
                        }
                        return Optional.empty();
                    }))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class,
                            BestieInvocationPolicy.class,
                            () -> BestieInvocationPolicy.resolve(List.of("bestie", "serve", "--interactive", "false"))))
                    .register(
                            new ProvidedInstanceBean<>(DefaultScoped.class, BestieManagement.Owner.class, () -> owner))
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, ExecutorService.class, () -> executor))
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, SecretRegistry.class, () -> registry))
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                    || bean.type() == BestieVaultService.class
                                    || bean.type() == BestieVaultConfiguration.class
                                    || bean.type() == BestieSecretsPage.class
                                    || bean.type() == BestieVaultPrompts.class
                                    || bean.type() == JsonMapper.class
                                    || bean.type()
                                            .getTypeName()
                                            .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<");
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            return (runtime, listener) -> false;
                        }
                    })
                    .start();
            page = bean(BestieSecretsPage.class);
            service = bean(BestieVaultService.class);
            prompts = bean(BestieVaultPrompts.class);
            mapper = bean(JsonMapper.class);
            assertNotEquals(BestieSecretsPage.class, page.getClass());
            assertNotEquals(BestieVaultService.class, service.getClass());
            assertNotEquals(BestieVaultPrompts.class, prompts.getClass());
        }

        private <T> T bean(final Class<T> type) {
            final var handle = container.lookup(type);
            handles.add(handle);
            return handle.instance();
        }

        private void assertLazy() {
            final var fenceExists = Files.exists(home.resolve("secrets/vault.lock"));
            assertEquals("locked", view().status());
            assertThrows(SecurityException.class, () -> page.read(new BestieManagement.Owner("foreign"), ""));
            assertEquals(0, profiles.get());
            assertEquals(0, configurations.get());
            assertEquals(fenceExists, Files.exists(home.resolve("secrets/vault.lock")));
        }

        private BestieManagement.View view() {
            return page.read(owner, "").toCompletableFuture().join();
        }

        private BestieManagement.Row row(final BestieManagement.View view) {
            return view.rows().stream()
                    .filter(row -> "TOKEN".equals(row.id()))
                    .findFirst()
                    .orElseThrow();
        }

        private BestieManagement.Result command(
                final BestieManagement.Action action,
                final String target,
                final String catalog,
                final String entry,
                final Map<String, Object> input) {
            final var result = page.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "secrets", action, target, catalog, entry, "joined-action", true, input))
                    .toCompletableFuture()
                    .join();
            final var encoded = result.toString();
            assertFalse(encoded.contains(PASSWORD));
            assertFalse(encoded.contains(FIRST));
            assertFalse(encoded.contains(NEXT));
            return result;
        }

        private void unlock() {
            assertEquals(
                    "unlocked",
                    command(BestieManagement.Action.UNLOCK, "", "locked", "locked", Map.of())
                            .status());
            assertEquals("available", view().status());
            assertNull(prompts.challenge());
        }

        private void save(
                final String name,
                final String value,
                final BestieManagement.View catalog,
                final String entry,
                final String expected) {
            assertEquals(
                    expected,
                    command(BestieManagement.Action.SAVE, name, catalog.revision(), entry, Map.of("value", value))
                            .status());
        }

        private BestieWorkerCredentials credentials() {
            return new BestieWorkerCredentials(
                    () -> Map.of(
                            "token",
                            new BestieWorkerCredentials.Reference(
                                    "owner-reference",
                                    "${secrets.TOKEN}",
                                    "APP_TOKEN",
                                    "local-trust",
                                    true,
                                    true,
                                    List.of(MODEL))),
                    () -> Map.of("local", Set.of("token")),
                    key -> {
                        throw new AssertionError("No plaintext fallback");
                    },
                    registry::registerMandatoryValues,
                    service::vault,
                    mapper);
        }

        private void assertRedacted(final String value) {
            assertEquals("[REDACTED]", new SecretRedactor(registry, null).redact(value, "joined-owner"));
        }

        @Override
        public void close() {
            for (final var handle : handles.reversed()) {
                handle.close();
            }
            container.close();
            executor.close();
        }
    }
}
