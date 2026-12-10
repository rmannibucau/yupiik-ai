/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** No Git process, proxy, network or provider: exact credential and current policy checks only. */
public class BestieGitRevisionsTest {
    private static final String UPSTREAM = "https://example.invalid/repo.git";

    @Test
    void repeatedSelectionUsesMetadataButStillPinsOnlyTheSelectedIncarnation(@TempDir final Path root)
            throws Exception {
        final var calls = new AtomicInteger();
        final var allowed = new AtomicBoolean(true);
        try (final var mapper =
                        FixtureJsonMappers.forRecords(BestieGitPolicy.Pin.class, BestieGitPolicy.Settings.class);
                final var vault = new Pkcs12Vault(
                        Files.createDirectory(
                                root.resolve("vault"),
                                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))),
                        (policy, purpose) -> {
                            calls.incrementAndGet();
                            return CompletableFuture.completedFuture("synthetic".toCharArray());
                        },
                        new VaultUnlock.Policy(true),
                        () -> {
                            if (!allowed.get()) {
                                throw new SecurityException();
                            }
                        })) {
            final var configuration = new AtomicReference<>(resolved("v1", true));
            final var policy = new BestieGitPolicy(configuration::get, () -> vault, mapper);
            assertThrows(SecurityException.class, () -> policy.select(task()));
            assertEquals(0, calls.get());
            vault.unlock().toCompletableFuture().join();
            vault.management()
                    .put(
                            "TOKEN",
                            "Bearer synthetic-value".toCharArray(),
                            vault.revisions().revision());
            final var pin = policy.select(task());
            final var spec = spec(mapper.toString(pin));
            final int before = calls.get();
            for (int i = 0; i < 32; i++) {
                assertEquals(pin, policy.select(task()));
                policy.revalidate(spec);
            }
            assertEquals(before, calls.get());
            vault.management()
                    .put("OTHER", "unrelated".toCharArray(), vault.revisions().revision());
            assertEquals(pin, policy.select(task()), "No whole-catalog revision pin");
            policy.revalidate(spec);
            assertEquals("Bearer synthetic-value", policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            allowed.set(false);
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            allowed.set(true);
            configuration.set(resolved("v2", true));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            assertThrows(SecurityException.class, () -> policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            configuration.set(resolved("v1", false));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            configuration.set(resolved("v1", true));
            policy.revalidate(spec);
            vault.management()
                    .put(
                            "TOKEN",
                            "Bearer synthetic-value".toCharArray(),
                            vault.revisions().revision());
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            assertThrows(SecurityException.class, () -> policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            final var rotated = spec(mapper.toString(policy.select(task())));
            vault.management().remove("TOKEN", vault.revisions().revision());
            assertThrows(SecurityException.class, () -> policy.select(task()));
            vault.management()
                    .put(
                            "TOKEN",
                            "Bearer synthetic-value".toCharArray(),
                            vault.revisions().revision());
            assertThrows(SecurityException.class, () -> policy.revalidate(rotated));
            vault.lock();
            final int locked = calls.get();
            assertThrows(SecurityException.class, () -> policy.select(task()));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            assertEquals(locked, calls.get());
        }
    }

    private static BestieConfigurationService.Resolved resolved(final String revision, final boolean enabled) {
        return new BestieConfigurationService.Resolved(
                Map.of(
                        "bestie",
                        Map.of(
                                "git",
                                        Map.of(
                                                "privateBridge",
                                                true,
                                                "grants",
                                                Map.of(
                                                        "origin",
                                                        Map.of(
                                                                "revision",
                                                                revision,
                                                                "enabled",
                                                                enabled,
                                                                "alias",
                                                                "origin",
                                                                "upstream",
                                                                UPSTREAM,
                                                                "permission",
                                                                "read",
                                                                "anonymous",
                                                                false,
                                                                "secret",
                                                                "TOKEN",
                                                                "authentication",
                                                                "authorization-header"))),
                                "executionPolicies", Map.of("policy", Map.of("gitGrants", List.of("origin"))))),
                Map.of(),
                null,
                null,
                null);
    }

    private static TaskDefinition task() {
        return new TaskDefinition(
                "fixture",
                "agent",
                List.of(),
                List.of(),
                "project",
                null,
                "read git",
                "policy",
                "build",
                Map.of(),
                new TaskDefinition.Restrictions(
                        List.of("bash"), List.of(), List.of(), null, null, Map.of(), List.of("origin")),
                "$fixture/model",
                List.of(),
                null,
                new TaskDefinition.Limits("PT5M", "PT1M", 1L, 1L, 1L, 1L, 1L, 1024L, 1024L),
                null,
                null,
                List.of(),
                null);
    }

    private static RunSpec spec(final String pin) {
        return new RunSpec(
                "definition",
                "t1",
                "c1",
                task(),
                Map.of(),
                Map.of(BestieGitPolicy.PIN, pin),
                List.of(),
                "2026-12-01T00:00:00Z",
                null,
                "agent-task",
                null);
    }
}
