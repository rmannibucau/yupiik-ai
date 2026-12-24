/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieVaultCredentialsTest {
    private static final String MODEL = "$provider/model";

    @Test
    void entryIncarnationBindsGrantWithoutResolvingOrHashingValue(@TempDir final Path root) throws Exception {
        try (final var container = container();
                final var mapperHandle = container.lookup(JsonMapper.class);
                final var vault = vault(root)) {
            final var mapper = mapperHandle.instance();
            put(vault, "TOKEN", "x");
            final var registry = new SecretRegistry(null, List.of(), null, List.of());
            final var references = new AtomicReference<>(Map.of("token", reference("${secrets.TOKEN}")));
            final var policies = new AtomicReference<>(Map.of("local", Set.of("token")));
            final var credentials =
                    credentials(mapper, references::get, policies::get, registry::registerMandatoryValues, () -> vault);
            final var grants = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertTrue(registry.mandatoryValues().isEmpty(), "Selection must not register or resolve values");
            final var resolver = credentials.bind(MODEL, "local", grants);
            assertEquals("x", resolver.resolve(grants.getFirst()));
            assertEquals(List.of("x"), registry.mandatoryValues());
            assertFalse(mapper.toString(grants).contains("${secrets.TOKEN}"));

            // Same plaintext and owner reference revision still produce a new grant incarnation.
            put(vault, "TOKEN", "x");
            assertThrows(SecurityException.class, () -> credentials.check(MODEL, grants));
            assertThrows(SecurityException.class, () -> resolver.resolve(grants.getFirst()));
            final var rotated = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertNotEquals(grants.getFirst().fingerprint(), rotated.getFirst().fingerprint());
            assertEquals(grants.getFirst().revision(), rotated.getFirst().revision());

            final var current = credentials.bind(MODEL, "local", rotated);
            policies.set(Map.of());
            assertThrows(SecurityException.class, () -> current.resolve(rotated.getFirst()));
            policies.set(Map.of("local", Set.of("token")));
            references.set(Map.of("token", reference("${secrets.OTHER}")));
            assertThrows(SecurityException.class, () -> current.resolve(rotated.getFirst()));
            references.set(Map.of("token", reference("${secrets.TOKEN}")));
            assertThrows(
                    SecurityException.class,
                    () -> credentials.bind("$other/model", "local", rotated).resolve(rotated.getFirst()));
            vault.management().remove("TOKEN", vault.management().list().revision());
            assertThrows(SecurityException.class, () -> current.resolve(rotated.getFirst()));
            put(vault, "TOKEN", "x");
            assertThrows(SecurityException.class, () -> current.resolve(rotated.getFirst()));
        }
    }

    @Test
    void registrationFailsClosedAndChecksPolicyAgainInsideAuthorizedUse(@TempDir final Path root) throws Exception {
        try (final var container = container();
                final var mapperHandle = container.lookup(JsonMapper.class);
                final var vault = vault(root)) {
            put(vault, "TOKEN", " ");
            final var policiesAllowed = new AtomicBoolean(true);
            final var policiesCalls = new AtomicInteger();
            final Supplier<Map<String, Set<String>>> policies =
                    () -> policiesAllowed.get() && policiesCalls.incrementAndGet() < 2
                            ? Map.of("local", Set.of("token"))
                            : Map.of();
            final var registry = new SecretRegistry(null, List.of(), null, List.of());
            final var credentials = credentials(
                    mapperHandle.instance(),
                    () -> Map.of("token", reference("${secrets.TOKEN}")),
                    policies,
                    registry::registerMandatoryValues,
                    () -> vault);
            final var grants = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertThrows(
                    SecurityException.class,
                    () -> credentials.bind(MODEL, "local", grants).resolve(grants.getFirst()));
            assertTrue(registry.mandatoryValues().isEmpty());

            final var failing = credentials(
                    mapperHandle.instance(),
                    () -> Map.of("token", reference("${secrets.TOKEN}")),
                    () -> Map.of("local", Set.of("token")),
                    value -> {
                        throw new IllegalStateException(value);
                    },
                    () -> vault);
            final var failure = assertThrows(
                    SecurityException.class,
                    () -> failing.bind(MODEL, "local", grants).resolve(grants.getFirst()));
            assertNull(failure.getCause());
            final var accepting = credentials(
                    mapperHandle.instance(),
                    () -> Map.of("token", reference("${secrets.TOKEN}")),
                    () -> Map.of("local", Set.of("token")),
                    registry::registerMandatoryValues,
                    () -> vault);
            assertEquals(" ", accepting.bind(MODEL, "local", grants).resolve(grants.getFirst()));
            assertEquals(List.of(" "), registry.mandatoryValues());
        }
    }

    @Test
    void lazyLegacyAndPrivateFileSourcesNeverOpenVault(@TempDir final Path root) throws Exception {
        try (final var container = container();
                final var mapperHandle = container.lookup(JsonMapper.class)) {
            final var mapper = mapperHandle.instance();
            final var references = new AtomicReference<>(Map.of("token", reference("bestie.workerSecrets.token")));
            final var registered = new AtomicReference<String>();
            final var credentials = new BestieWorkerCredentials(
                    references::get,
                    () -> Map.of("local", Set.of("token")),
                    key -> Optional.of("legacy-value"),
                    registered::set,
                    () -> {
                        throw new AssertionError("Vault lookup for an ordinary task");
                    },
                    mapper);
            assertTrue(credentials.select(List.of(), Set.of(), MODEL).isEmpty());
            final var legacy = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertEquals(
                    "legacy-value", credentials.bind(MODEL, "local", legacy).resolve(legacy.getFirst()));
            assertEquals("legacy-value", registered.get());
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
            final var file = Files.writeString(root.resolve("credential"), "private-value");
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            references.set(Map.of("token", reference("private-file:" + file)));
            final var privateFile = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertEquals(
                    "private-value",
                    credentials.bind(MODEL, "local", privateFile).resolve(privateFile.getFirst()));
            assertEquals("private-value", registered.get());
            references.set(
                    Map.of("token", reference("bestie.workerSecrets.token"), "unused", reference("${secrets.UNUSED}")));
            assertEquals(
                    1,
                    credentials.select(List.of("token"), Set.of("token"), MODEL).size());
            assertThrows(SecurityException.class, () -> credentials.select(List.of("unused"), Set.of("token"), MODEL));
            assertThrows(
                    SecurityException.class,
                    () -> credentials.select(List.of("unused"), Set.of("unused"), "$other/model"));
        }
    }

    @Test
    void missingWorkerUnlockSourceFailsWithoutPlaintextFallback(@TempDir final Path root) throws Exception {
        try (final var container = container();
                final var mapperHandle = container.lookup(JsonMapper.class)) {
            try (final var owner = vault(root)) {
                put(owner, "TOKEN", "owner-only-value");
            }
            try (final var worker = new Pkcs12Vault(
                    root,
                    (policy, purpose) -> {
                        assertFalse(policy.interactive());
                        return CompletableFuture.failedFuture(new SecurityException("No encrypted credential source"));
                    },
                    new VaultUnlock.Policy(false),
                    () -> {})) {
                final var credentials = new BestieWorkerCredentials(
                        () -> Map.of("token", reference("${secrets.TOKEN}")),
                        () -> Map.of("local", Set.of("token")),
                        key -> {
                            throw new AssertionError("No plaintext forwarding/fallback");
                        },
                        value -> fail("No credential should resolve"),
                        () -> worker,
                        mapperHandle.instance());
                assertThrows(
                        SecurityException.class, () -> credentials.select(List.of("token"), Set.of("token"), MODEL));
            }
        }
    }

    @Test
    void grammarMatchesVaultNamesWithoutInterpolation() {
        final var longest = "_" + "a".repeat(127);
        assertEquals(longest, TaskSecretReferences.name("${secrets." + longest + "}"));
        assertEquals(
                List.of("${secrets." + longest + "}"), TaskSecretReferences.complete("${secrets._", Set.of(longest)));
        assertThrows(IllegalArgumentException.class, () -> TaskSecretReferences.name("${secrets." + longest + "a}"));
        for (final var invalid :
                List.of("${secrets.NAME}suffix", "prefix${secrets.NAME}", "${secrets.a-b}", "${secrets.0NAME}")) {
            assertThrows(IllegalArgumentException.class, () -> TaskSecretReferences.name(invalid));
        }
    }

    private BestieWorkerCredentials credentials(
            final JsonMapper mapper,
            final Supplier<Map<String, BestieWorkerCredentials.Reference>> references,
            final Supplier<Map<String, Set<String>>> policies,
            final Consumer<String> register,
            final Supplier<Pkcs12Vault> vault) {
        return new BestieWorkerCredentials(
                references,
                policies,
                key -> {
                    throw new AssertionError("Vault values must not come from configuration");
                },
                register,
                vault,
                mapper);
    }

    private RuntimeContainer container() {
        return ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) ->
                                bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == RuntimeContainer.class
                                        || bean.type() == EventSender.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
    }

    private BestieWorkerCredentials.Reference reference(final String key) {
        return new BestieWorkerCredentials.Reference(
                "owner-revision", key, "APP_TOKEN", "local-trust", true, true, List.of(MODEL));
    }

    private Pkcs12Vault vault(final Path root) throws Exception {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        return new Pkcs12Vault(
                root,
                (policy, purpose) -> CompletableFuture.completedFuture("test-vault-password".toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {});
    }

    private void put(final Pkcs12Vault vault, final String name, final String value) {
        vault.management()
                .put(name, value.toCharArray(), vault.management().list().revision());
    }
}
