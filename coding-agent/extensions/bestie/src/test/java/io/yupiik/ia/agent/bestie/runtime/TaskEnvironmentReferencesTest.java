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
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskEnvironmentReferencesTest {
    @Test
    void canonicalCodecRetainsExpressionsAndDefensivelyCopiesBoundedMap() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var mutable = new HashMap<>(Map.of("APP_TOKEN", "${secrets.TOKEN}"));
            final var restrictions = new TaskDefinition.Restrictions(null, null, null, null, null, mutable, null);
            mutable.clear();
            assertEquals(Map.of("APP_TOKEN", "${secrets.TOKEN}"), restrictions.environment());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> restrictions.environment().clear());
            assertEquals(
                    restrictions, mapper.fromString(TaskDefinition.Restrictions.class, mapper.toString(restrictions)));
            assertNull(
                    mapper.fromString(TaskDefinition.Restrictions.class, "{}").environment());
            for (int i = 0; i < 33; i++) {
                mutable.put("TOKEN_" + i, "${secrets.TOKEN}");
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new TaskDefinition.Restrictions(null, null, null, null, null, mutable, null));
        }
    }

    @Test
    void definitionValidationChecksWholeExpressionAndTrustedDestinationWithoutUnlock() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var bindings = new TaskValidationService.Bindings(
                    Set.of("agent"),
                    Set.of("project"),
                    Set.of("local"),
                    Set.of("$p/m"),
                    Set.of(),
                    Set.of(),
                    Map.of(),
                    Map.of(),
                    "definition");
            final var validation = new TaskValidationService();
            for (final var value : List.of(
                    "literal",
                    "prefix${secrets.TOKEN}",
                    "${secrets.TOKEN}suffix",
                    "${secrets.TOKEN}${secrets.OTHER}",
                    "${secrets.TOKEN:-fallback}",
                    "${secrets.}")) {
                final var task = task(mapper, "APP_TOKEN", value);
                assertThrows(
                        IllegalArgumentException.class, () -> validation.validate("task", task, Map.of(), bindings));
            }
            for (final var key :
                    List.of("PATH", "BASH_ENV", "LD_PRELOAD", "NODE_OPTIONS", "GIT_CONFIG_GLOBAL", "bad-key")) {
                final var task = task(mapper, key, "${secrets.TOKEN}");
                assertThrows(
                        IllegalArgumentException.class, () -> validation.validate("task", task, Map.of(), bindings));
            }
            final var valid = task(mapper, "APP_TOKEN", "${secrets.TOKEN}");
            assertDoesNotThrow(() -> validation.validate("task", valid, Map.of(), bindings));
        }
    }

    @Test
    void explicitEnvironmentUnionsLegacyIdsAndBindsVaultIncarnation(@TempDir final Path home) throws Exception {
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class);
                final var vault = new Pkcs12Vault(
                        home,
                        (policy, purpose) -> CompletableFuture.completedFuture("test-password".toCharArray()),
                        new VaultUnlock.Policy(false),
                        () -> {})) {
            vault.management()
                    .put(
                            "TOKEN",
                            "fixture-value".toCharArray(),
                            vault.management().list().revision());
            final var registered = new AtomicInteger();
            final var credentials = new BestieWorkerCredentials(
                    () -> Map.of(
                            "token",
                            reference("${secrets.TOKEN}", "APP_TOKEN", "$p/m"),
                            "legacy",
                            reference("bestie.workerSecrets.legacy", "LEGACY_TOKEN", "$p/m")),
                    () -> Map.of("local", Set.of("token", "legacy")),
                    key -> {
                        throw new AssertionError("Selection must not resolve values");
                    },
                    value -> registered.incrementAndGet(),
                    () -> vault,
                    handle.instance());
            final var environment = Map.of("APP_TOKEN", "${secrets.TOKEN}");
            final var grant = credentials
                    .select(null, environment, Set.of("token"), "$p/m")
                    .getFirst();
            assertEquals("token", grant.reference());
            assertEquals(List.of(grant), credentials.select(List.of("token"), environment, Set.of("token"), "$p/m"));
            assertEquals(
                    List.of("legacy", "token"),
                    credentials.select(List.of("legacy"), environment, Set.of("legacy", "token"), "$p/m").stream()
                            .map(item -> item.reference())
                            .toList());
            assertEquals(0, registered.get());
            final var encoded = handle.instance().toString(grant);
            assertFalse(encoded.contains("fixture-value"));
            assertFalse(encoded.contains("${secrets.TOKEN}"));
            vault.management()
                    .put(
                            "TOKEN",
                            "fixture-value".toCharArray(),
                            vault.management().list().revision());
            assertThrows(SecurityException.class, () -> credentials.check("$p/m", List.of(grant)));
            assertNotEquals(
                    grant.fingerprint(),
                    credentials
                            .select(null, environment, Set.of("token"), "$p/m")
                            .getFirst()
                            .fingerprint());
        }
    }

    @Test
    void duplicateMissingAmbiguousAndUnapprovedReferencesFailBeforeUnlock() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var reference = reference("${secrets.TOKEN}", "APP_TOKEN", "$p/m");
            final var environment = Map.of("APP_TOKEN", "${secrets.TOKEN}");
            for (final var references : List.of(
                    Map.<String, BestieWorkerCredentials.Reference>of(),
                    Map.of("outside", reference),
                    Map.of("a", reference, "b", reference),
                    Map.of("a", reference("${secrets.OTHER}", "APP_TOKEN", "$p/m")),
                    Map.of("a", reference("${secrets.TOKEN}", "OTHER_TOKEN", "$p/m")),
                    Map.of("a", reference("${secrets.TOKEN}", "APP_TOKEN", "$p/other")))) {
                final var credentials = new BestieWorkerCredentials(
                        () -> references,
                        Map::of,
                        key -> {
                            throw new AssertionError("No values");
                        },
                        value -> fail("No registration"),
                        () -> {
                            throw new AssertionError("No unlock before metadata checks");
                        },
                        handle.instance());
                assertThrows(
                        SecurityException.class, () -> credentials.select(null, environment, Set.of("a", "b"), "$p/m"));
                assertThrows(
                        SecurityException.class,
                        () -> credentials.select(List.of("a", "a"), environment, Set.of("a", "b"), "$p/m"));
            }
            final var credentials = new BestieWorkerCredentials(
                    () -> Map.of("a", reference, "b", reference("bestie.workerSecrets.other", "APP_TOKEN", "$p/m")),
                    Map::of,
                    key -> {
                        throw new AssertionError("No values");
                    },
                    value -> fail("No registration"),
                    () -> {
                        throw new AssertionError("Duplicate destination must fail before unlock");
                    },
                    handle.instance());
            assertThrows(
                    SecurityException.class,
                    () -> credentials.select(List.of("b"), environment, Set.of("a", "b"), "$p/m"));
        }
    }

    @Test
    void completionUsesExplicitPolicyModelAndDestinationMetadataOnly() {
        final var references = Map.of(
                "a",
                reference("${secrets.TOKEN}", "APP_TOKEN", "$p/m"),
                "b",
                reference("${secrets.HIDDEN}", "APP_TOKEN", "$p/m"),
                "c",
                reference("${secrets.OTHER_MODEL}", "APP_TOKEN", "$p/other"),
                "d",
                reference("${secrets.OTHER_ENV}", "OTHER_TOKEN", "$p/m"));
        final var names = TaskSecretReferences.authorizedNames(references, Set.of("a", "c", "d"), "$p/m", "APP_TOKEN");
        assertEquals(Set.of("TOKEN"), names);
        assertEquals(List.of("${secrets.TOKEN}"), TaskSecretReferences.complete("${secrets.", names));
        assertTrue(TaskSecretReferences.authorizedNames(references, Set.of(), "$p/m", "APP_TOKEN")
                .isEmpty());
        assertTrue(TaskSecretReferences.authorizedNames(
                        Map.of("a", references.get("a"), "alias", references.get("a")),
                        Set.of("a", "alias"),
                        "$p/m",
                        "APP_TOKEN")
                .isEmpty());
    }

    private TaskDefinition task(final JsonMapper mapper, final String key, final String expression) {
        return mapper.fromString(TaskDefinition.class, """
            {"name":"Task","agent":"agent","project":"project","prompt":"Run",
             "executionPolicy":"local","mode":"BUILD","modelRef":"$p/m",
             "restrictions":{"environment":%s},
             "limits":{"maxDuration":"PT1H","maxRequests":4,"maxInputTokens":100,"maxOutputTokens":100,
                       "maxToolCalls":4,"maxResultBytes":1024,"maxArtifactBytes":1024}}
            """.formatted(mapper.toString(Map.of(key, expression))));
    }

    private BestieWorkerCredentials.Reference reference(
            final String key, final String environment, final String model) {
        return new BestieWorkerCredentials.Reference(
                "revision", key, environment, "local-trust", true, true, List.of(model));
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
}
