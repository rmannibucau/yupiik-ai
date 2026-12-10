/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Policy-only fixtures: no proxy, network, Git subprocess, provider or owner credential. */
class BestieGitPolicyTest {
    private static final String UPSTREAM = "https://example.invalid/repo.git";

    @TempDir
    Path root;

    @Test
    void explicitWritesRejectInConstructionDecodingSelectionAndRetainedPins() {
        try (final var mapper = mapper()) {
            for (final var permission : List.of("coarse-receive-pack", "write", "branch-restricted-write", "unknown")) {
                assertThrows(
                        SecurityException.class,
                        () -> new BestieGitPolicy.Grant(
                                "v1", true, "origin", UPSTREAM, permission, true, null, null, null));
                final var grant = grant(permission, true, "v1");
                assertThrows(
                        RuntimeException.class,
                        () -> mapper.fromString(BestieGitPolicy.Grant.class, mapper.toString(grant)));
                final var policy = new BestieGitPolicy(
                        () -> resolved(grant),
                        () -> {
                            throw new AssertionError("Rejected writes must not acquire the vault");
                        },
                        mapper);
                assertThrows(RuntimeException.class, () -> policy.select(task()));
                final var encoded = mapper.toString(Map.of("grants", Map.of("origin", Map.of("grant", grant))));
                assertThrows(RuntimeException.class, () -> policy.retained(spec(encoded)));
            }
        }
    }

    @Test
    void lockedNonanonymousAdmissionNeverPromptsOrListsMetadata() throws Exception {
        final var prompts = new AtomicInteger();
        final var managementChecks = new AtomicInteger();
        try (final var mapper = mapper();
                final var vault = new Pkcs12Vault(
                        Files.createDirectory(
                                root.resolve("locked"),
                                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))),
                        (policy, purpose) -> {
                            prompts.incrementAndGet();
                            return CompletableFuture.failedFuture(
                                    new AssertionError("No hidden input during admission"));
                        },
                        new VaultUnlock.Policy(true),
                        managementChecks::incrementAndGet)) {
            final var policy = new BestieGitPolicy(() -> resolved(grant("read", false, "v1")), () -> vault, mapper);
            assertFalse(vault.isUnlocked());
            assertThrows(SecurityException.class, () -> policy.select(task()));
            final var pin = new BestieGitPolicy.Pin(Map.of(
                    "origin",
                    new BestieGitPolicy.Selected(
                            new BestieGitPolicy.Grant(
                                    "v1",
                                    true,
                                    "origin",
                                    UPSTREAM,
                                    "read",
                                    false,
                                    "GIT_AUTH",
                                    "authorization-header",
                                    null),
                            "old-incarnation")));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec(mapper.toString(pin))));
            assertEquals(0, prompts.get());
            assertEquals(0, managementChecks.get(), "Do not call management.list() on a locked vault");
        }
    }

    @Test
    void anonymousReadSelectionRevalidationAndAuthorizationNeverAcquireVault() {
        try (final var mapper = mapper()) {
            final var configuration = new AtomicReference<>(resolved(grant("read", true, "v1")));
            final var policy = new BestieGitPolicy(
                    configuration::get,
                    () -> {
                        throw new AssertionError("Anonymous grants must never access the vault");
                    },
                    mapper);
            final var pin = policy.select(task());
            assertEquals("read", pin.grants().get("origin").grant().permission());
            assertNull(pin.grants().get("origin").credentialRevision());
            final var spec = spec(mapper.toString(pin));
            assertEquals(pin, policy.retained(spec));
            assertDoesNotThrow(() -> policy.revalidate(spec));
            assertNull(policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            assertThrows(SecurityException.class, () -> policy.authorization(spec, "other", URI.create(UPSTREAM)));
            assertThrows(
                    SecurityException.class,
                    () -> policy.authorization(spec, "origin", URI.create("https://example.invalid/other.git")));
            configuration.set(resolved(grant("read", true, "v2")));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
        }
    }

    @Test
    void authenticatedReadPinsExactGrantAndCredentialIncarnationWithoutSerializingValues() throws Exception {
        final var prompts = new AtomicInteger();
        try (final var mapper = mapper();
                final var vault = new Pkcs12Vault(
                        Files.createDirectory(
                                root.resolve("read"),
                                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))),
                        (policy, purpose) -> {
                            prompts.incrementAndGet();
                            return CompletableFuture.completedFuture("fixture-password".toCharArray());
                        },
                        new VaultUnlock.Policy(true),
                        () -> {})) {
            final var management = vault.management();
            final var value = "Bearer fixture-host-only-credential";
            management.put("GIT_AUTH", value.toCharArray(), management.list().revision());
            final var configuration = new AtomicReference<>(resolved(grant("read", false, "v1")));
            final var policy = new BestieGitPolicy(configuration::get, () -> vault, mapper);
            final var before = prompts.get();
            final var pin = policy.select(task());
            final var selected = pin.grants().get("origin");
            assertEquals(management.list().entries().getFirst().revision(), selected.credentialRevision());
            final var encoded = mapper.toString(pin);
            assertFalse(encoded.contains(value));
            assertFalse(encoded.contains("fixture-password"));
            final var spec = spec(encoded);
            assertEquals(pin, policy.retained(spec));
            assertDoesNotThrow(() -> policy.revalidate(spec));
            assertEquals(value, policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            assertEquals(before, prompts.get(), "Read admission/use must not acquire hidden input");

            configuration.set(resolved(grant("read", false, "v2")));
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            configuration.set(resolved(grant("read", false, "v1")));
            assertDoesNotThrow(() -> policy.revalidate(spec));

            // Even identical bytes at the same name are a new incarnation, not the pinned credential.
            management.remove("GIT_AUTH", management.list().revision());
            management.put("GIT_AUTH", value.toCharArray(), management.list().revision());
            assertNotEquals(
                    selected.credentialRevision(),
                    policy.select(task()).grants().get("origin").credentialRevision());
            assertThrows(SecurityException.class, () -> policy.revalidate(spec));
            assertThrows(SecurityException.class, () -> policy.authorization(spec, "origin", URI.create(UPSTREAM)));
            vault.lock();
            final var lockedPrompts = prompts.get();
            assertThrows(SecurityException.class, () -> policy.select(task()));
            assertEquals(lockedPrompts, prompts.get());
        }
    }

    private JsonMapper mapper() {
        return FixtureJsonMappers.forRecords(BestieGitPolicy.Pin.class, BestieGitPolicy.Settings.class);
    }

    private Map<String, Object> grant(final String permission, final boolean anonymous, final String revision) {
        final var grant = new HashMap<String, Object>(Map.of(
                "revision",
                revision,
                "enabled",
                true,
                "alias",
                "origin",
                "upstream",
                UPSTREAM,
                "permission",
                permission,
                "anonymous",
                anonymous));
        if (!anonymous) {
            grant.put("secret", "GIT_AUTH");
            grant.put("authentication", "authorization-header");
        }
        return Map.copyOf(grant);
    }

    private BestieConfigurationService.Resolved resolved(final Map<String, Object> grant) {
        return new BestieConfigurationService.Resolved(
                Map.of(
                        "bestie",
                        Map.of(
                                "git", Map.of("privateBridge", true, "grants", Map.of("origin", grant)),
                                "executionPolicies", Map.of("policy", Map.of("gitGrants", List.of("origin"))))),
                Map.of(),
                null,
                null,
                null);
    }

    private TaskDefinition task() {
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

    private RunSpec spec(final String pin) {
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
