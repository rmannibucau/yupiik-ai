/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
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
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerCredentials;
import io.yupiik.ia.agent.bestie.runtime.TaskSecretReferences;
import io.yupiik.ia.agent.bestie.secrets.BestieVaultConfiguration;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieSecretsPage;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * MODEL-FREE owner journey through generated Fusion beans and authenticated management HTTP.
 * Only the trusted embedding inputs (private home, invocation argv, owner and executor) are supplied.
 * No provider, worker factory, browser, PTY or native encrypted-credential qualification is claimed.
 */
@Timeout(60)
class BestieSecretsJoinedJourneyTest {
    private static final String PASSWORD = "synthetic-joined-password";
    private static final String FIRST = "ab-synthetic-first-yz";
    private static final String ROTATED = "cd-synthetic-rotated-wx";
    private static final String MODEL = "$synthetic/model";

    @TempDir
    private Path directory;

    @Test
    void pairedOwnerSavesRotatesRevokesAndReopensTheSameEncryptedCatalog() throws Exception {
        final var home = privateHome();
        String savedRevision;
        try (final var journey = new Journey(home, true)) {
            journey.assertLazyNavigation();
            journey.pair();
            assertEquals(
                    403,
                    journey.send("UNLOCK", "", "locked", "locked", Map.of(), false)
                            .statusCode());
            assertFalse(Files.exists(home.resolve("secrets")));
            journey.unlock(PASSWORD);
            final var empty = journey.view();
            assertEquals("available", empty.get("status"));
            assertTrue(journey.rows(empty).isEmpty());

            journey.persist("SAVE", "TOKEN", empty, revision(empty), Map.of("value", FIRST), PASSWORD, "saved");
            final var first = journey.view();
            final var firstRow = journey.row(first, "TOKEN");
            assertEquals("ab****yz", fields(firstRow).get("preview"));
            assertNotEquals(revision(empty), revision(first));
            assertFalse(first.toString().contains(FIRST));
            assertEquals(List.of("${secrets.TOKEN}"), TaskSecretReferences.complete("${secrets.T", Set.of("TOKEN")));
            final var redactor = new SecretRedactor(journey.registry, null);
            assertEquals("[REDACTED]", redactor.redact(FIRST, "joined-owner"));
            assertFalse(journey.registry.mandatoryValues().contains(PASSWORD));

            final var references = new AtomicReference<>(Map.of(
                    "token",
                    new BestieWorkerCredentials.Reference(
                            "explicit-owner-reference",
                            "${secrets.TOKEN}",
                            "APP_TOKEN",
                            "local-trust",
                            true,
                            true,
                            List.of(MODEL))));
            final var policies = new AtomicReference<>(Map.of("local", Set.of("token")));
            final var credentials = new BestieWorkerCredentials(
                    references::get,
                    policies::get,
                    key -> {
                        throw new AssertionError("No plaintext configuration fallback");
                    },
                    journey.registry::registerMandatoryValues,
                    journey.service::vault,
                    journey.mapper);
            assertThrows(SecurityException.class, () -> credentials.select(List.of("token"), Set.of(), MODEL));
            final var grants =
                    credentials.select(List.of(), Map.of("APP_TOKEN", "${secrets.TOKEN}"), Set.of("token"), MODEL);
            final var retained = credentials.bind(MODEL, "local", grants);
            assertTrue(FIRST.equals(retained.resolve(grants.getFirst())), "Explicit grant resolves the UI-saved value");
            assertFalse(journey.mapper.toString(grants).contains(FIRST));
            assertNull(journey.prompts.challenge(), "Retained unlocked state needs no password for use");
            policies.set(Map.of());
            assertThrows(SecurityException.class, () -> retained.resolve(grants.getFirst()));
            policies.set(Map.of("local", Set.of("token")));
            final var admittedReferences = references.get();
            references.set(Map.of());
            assertThrows(SecurityException.class, () -> retained.resolve(grants.getFirst()));
            references.set(admittedReferences);

            journey.status(
                    journey.send("SAVE", "TOKEN", revision(empty), revision(firstRow), Map.of("value", ROTATED), true),
                    "stale-revision");
            journey.status(
                    journey.send("DELETE", "TOKEN", revision(first), "wrong-entry", Map.of(), true), "stale-revision");
            assertNull(journey.prompts.challenge(), "Stale writes must not acquire persistence credentials");
            assertEquals(revision(first), revision(journey.view()));
            journey.persist("SAVE", "TOKEN", first, revision(firstRow), Map.of("value", ROTATED), PASSWORD, "saved");
            final var rotated = journey.view();
            assertNotEquals(revision(firstRow), revision(journey.row(rotated, "TOKEN")));
            assertThrows(SecurityException.class, () -> retained.resolve(grants.getFirst()));
            final var fresh = credentials.select(List.of("token"), Set.of("token"), MODEL);
            assertNotEquals(grants.getFirst().fingerprint(), fresh.getFirst().fingerprint());
            final var current = credentials.bind(MODEL, "local", fresh);
            assertTrue(ROTATED.equals(current.resolve(fresh.getFirst())));
            assertEquals("[REDACTED] [REDACTED]", redactor.redact(FIRST + " " + ROTATED, "joined-owner"));

            // Cancellation is a rejected write, not an invented success receipt.
            final var disk = Files.readAllBytes(home.resolve("secrets/vault.p12"));
            journey.persist(
                    "SAVE", "SHORT", rotated, revision(rotated), Map.of("value", "tiny"), null, "not-confirmed");
            assertArrayEquals(disk, Files.readAllBytes(home.resolve("secrets/vault.p12")));
            assertEquals(revision(rotated), revision(journey.view()));
            journey.persist("SAVE", "SHORT", rotated, revision(rotated), Map.of("value", "tiny"), PASSWORD, "saved");
            final var withShort = journey.view();
            assertEquals("********", fields(journey.row(withShort, "SHORT")).get("preview"));
            assertFalse(withShort.toString().contains("tiny"));
            assertEquals("[REDACTED]", redactor.redact("tiny", "joined-owner"));
            journey.persist(
                    "DELETE",
                    "TOKEN",
                    withShort,
                    revision(journey.row(withShort, "TOKEN")),
                    Map.of(),
                    PASSWORD,
                    "saved");
            assertThrows(SecurityException.class, () -> current.resolve(fresh.getFirst()));
            savedRevision = revision(journey.view());
            journey.status(journey.send("LOCK", "", savedRevision, savedRevision, Map.of(), true), "locked");
            assertEquals("locked", journey.view().get("status"));
            assertNull(journey.prompts.challenge());
            assertEquals(
                    403,
                    journey.send("SAVE", "TOKEN", savedRevision, savedRevision, Map.of("value", FIRST), true)
                            .statusCode());
            journey.capabilities.revoke("Bearer " + journey.token);
            assertEquals(401, journey.get("/api/bestie/secrets").statusCode());
        }
        // A fresh generated container must read the real encrypted file, not retained Java state.
        try (final var reopened = new Journey(home, true)) {
            reopened.pair();
            assertEquals("locked", reopened.view().get("status"));
            assertEquals(0, reopened.resolutions.get());
            reopened.unlock("synthetic-wrong-password");
            assertEquals("locked", reopened.view().get("status"));
            reopened.unlock(PASSWORD);
            final var restored = reopened.view();
            assertEquals("available", restored.get("status"));
            assertEquals(savedRevision, revision(restored));
            assertEquals(1, reopened.rows(restored).size());
            assertEquals("SHORT", reopened.rows(restored).getFirst().get("id"));
            assertEquals("********", fields(reopened.row(restored, "SHORT")).get("preview"));
            assertFalse(Files.readString(home.resolve("bestie.json")).contains(PASSWORD));
        }
    }

    @Test
    void cancellationAndLockFenceChallengeAnswersWithoutCreatingAnEncryptedCatalog() throws Exception {
        final var home = privateHome();
        try (final var journey = new Journey(home, true)) {
            journey.pair();
            journey.status(journey.send("UNLOCK", "", "locked", "locked", Map.of(), true), "unlock-pending");
            final var cancelled = journey.challenge("UNLOCK");
            assertEquals(
                    403,
                    journey.send(
                                    "UNLOCK",
                                    "",
                                    "locked",
                                    "locked",
                                    Map.of("challengeId", "foreign", "password", PASSWORD),
                                    true)
                            .statusCode());
            assertEquals(cancelled, journey.challenge("UNLOCK"));
            journey.answer(cancelled, null);
            assertEquals("locked", journey.view().get("status"));
            assertEquals(403, journey.answerResponse(cancelled, PASSWORD).statusCode());
            journey.send("UNLOCK", "", "locked", "locked", Map.of(), true);
            final var fenced = journey.challenge("UNLOCK");
            assertNotEquals(cancelled, fenced);
            journey.status(journey.send("LOCK", "", "locked", "locked", Map.of(), true), "locked");
            assertEquals(403, journey.answerResponse(fenced, PASSWORD).statusCode());
            assertNull(journey.prompts.challenge());
            assertEquals("locked", journey.view().get("status"));
            assertFalse(Files.exists(home.resolve("secrets/vault.p12")));
            journey.unlock(PASSWORD);
            assertEquals("available", journey.view().get("status"));
        }
    }

    @Test
    void unattendedInvocationRejectsUnlockWithoutPromptOrPlaintextFallback() throws Exception {
        final var home = privateHome();
        try (final var journey = new Journey(home, false)) {
            journey.assertLazyNavigation();
            journey.pair();
            final var response = journey.send("UNLOCK", "", "locked", "locked", Map.of(), true);
            journey.status(response, "unlock-pending");
            assertEquals("locked", journey.view().get("status"));
            assertNull(journey.prompts.challenge());
            assertFalse(journey.service.vault().isUnlocked());
            assertEquals(
                    403,
                    journey.send("SAVE", "TOKEN", "locked", "locked", Map.of("value", FIRST), true)
                            .statusCode());
            assertFalse(Files.exists(home.resolve("secrets/vault.p12")));
            assertTrue(journey.registry.mandatoryValues().isEmpty());
        }
    }

    private Path privateHome() throws Exception {
        final var home = Files.createDirectory(
                directory.resolve("home"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(home.resolve("bestie.json"), "{}\n");
        return home;
    }

    private static String revision(final Map<String, Object> value) {
        return (String) value.get("revision");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fields(final Map<String, Object> row) {
        return (Map<String, Object>) row.get("fields");
    }

    private static final class Journey implements AutoCloseable {
        private final Path home;
        private final BestieManagement.Owner owner = new BestieManagement.Owner("private-home-owner");
        private final AtomicInteger resolutions = new AtomicInteger();
        private final AtomicInteger policyResolutions = new AtomicInteger();
        private final SecretRegistry registry = new SecretRegistry(null, List.of(), null, List.of());
        private final ExecutorService executor = Executors.newFixedThreadPool(4);
        private final List<Instance<?>> handles = new ArrayList<>();
        private final RuntimeContainer container;
        private final BestieSecretsPage page;
        private final BestieVaultService service;
        private final BestieVaultPrompts prompts;
        private final JsonMapper mapper;
        private final BestieAccessCapabilities capabilities =
                new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"), statefulJwt());
        private final BestieManagementHttpServer server;
        private final HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private final String base;
        private String token;

        private Journey(final Path home, final boolean interactive) {
            this.home = home;
            container = ConfiguringContainer.of()
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieProductProfile.class, () -> {
                        resolutions.incrementAndGet();
                        return new BestieProductProfile(
                                home.resolve("ordinary"),
                                home.resolve("ordinary/configuration.json"),
                                home,
                                home.resolve("bestie.json"));
                    }))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class, Configuration.class, () -> key -> Optional.empty()))
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieInvocationPolicy.class, () -> {
                        policyResolutions.incrementAndGet();
                        return BestieInvocationPolicy.resolve(
                                List.of("bestie", "serve", "--interactive", Boolean.toString(interactive)));
                    }))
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
            service = bean(BestieVaultService.class);
            page = bean(BestieSecretsPage.class);
            prompts = bean(BestieVaultPrompts.class);
            mapper = bean(JsonMapper.class);
            assertNotEquals(BestieVaultService.class, service.getClass());
            assertNotEquals(BestieSecretsPage.class, page.getClass());
            assertNotEquals(BestieVaultPrompts.class, prompts.getClass());
            assertEquals(0, resolutions.get());
            assertEquals(0, policyResolutions.get());
            server = new BestieManagementHttpServer(
                    "127.0.0.1",
                    0,
                    new BestieManagement(Map.of("secrets", page)),
                    owner,
                    capabilities,
                    new BestieUiResources(Thread.currentThread().getContextClassLoader()),
                    mapper);
            server.start();
            base = "http://127.0.0.1:" + server.port();
        }

        private <T> T bean(final Class<T> type) {
            final var handle = container.lookup(type);
            handles.add(handle);
            return handle.instance();
        }

        private void assertLazyNavigation() throws Exception {
            assertEquals(401, get("/api/bestie/secrets").statusCode());
            assertEquals(
                    401, send("UNLOCK", "", "locked", "locked", Map.of(), true).statusCode());
            assertEquals(200, get("/manage/secrets").statusCode());
            assertThrows(SecurityException.class, () -> page.read(new BestieManagement.Owner("foreign"), ""));
            assertEquals(0, resolutions.get());
            assertEquals(0, policyResolutions.get());
            assertFalse(Files.exists(home.resolve("secrets")));
        }

        private void pair() throws Exception {
            final var response = client.send(
                    request("/api/pair", mapper.toString(Map.of("credential", capabilities.createPairing()))),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            token = (String) parse(mapper, response.body()).get("accessCapability");
            assertTrue(capabilities.permits("Bearer " + token, "manage"));
            final var foreignOrigin = HttpRequest.newBuilder(URI.create(base + "/api/bestie/secrets"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + token)
                    .header("Origin", "http://foreign.invalid")
                    .GET()
                    .build();
            assertEquals(
                    403,
                    client.send(foreignOrigin, HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        }

        private HttpRequest request(final String path, final String body) {
            final var builder = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Origin", base);
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
            if (body == null) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            }
            return builder.build();
        }

        private HttpResponse<String> get(final String path) throws Exception {
            return client.send(request(path, null), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest command(
                final String action,
                final String target,
                final String catalog,
                final String entry,
                final Map<String, Object> input,
                final boolean consent) {
            return request(
                    "/api/bestie/secrets/actions/" + action,
                    mapper.toString(Map.of(
                            "target",
                            target,
                            "expectedRevision",
                            catalog,
                            "targetRevision",
                            entry,
                            "requestId",
                            "joined-owner-action",
                            "consent",
                            consent,
                            "input",
                            input)));
        }

        private HttpResponse<String> send(
                final String action,
                final String target,
                final String catalog,
                final String entry,
                final Map<String, Object> input,
                final boolean consent)
                throws Exception {
            return client.send(
                    command(action, target, catalog, entry, input, consent), HttpResponse.BodyHandlers.ofString());
        }

        private Map<String, Object> view() throws Exception {
            final var response = get("/api/bestie/secrets");
            assertEquals(200, response.statusCode());
            assertEquals(
                    "private, no-store",
                    response.headers().firstValue("cache-control").orElseThrow());
            assertFalse(response.body().contains(PASSWORD), "Password must never appear in owner metadata");
            return parse(mapper, response.body());
        }

        @SuppressWarnings("unchecked")
        private List<Map<String, Object>> rows(final Map<String, Object> view) {
            return (List<Map<String, Object>>) view.get("rows");
        }

        private Map<String, Object> row(final Map<String, Object> view, final String id) {
            return rows(view).stream()
                    .filter(row -> id.equals(row.get("id")))
                    .findFirst()
                    .orElseThrow();
        }

        private String challenge(final String purpose) throws Exception {
            final var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                for (final var row : rows(view())) {
                    if (purpose.equals(fields(row).get("purpose"))) {
                        return (String) fields(row).get("challengeId");
                    }
                }
                Thread.sleep(10);
            } while (System.nanoTime() < end);
            throw new AssertionError("Expected owner password challenge did not arrive");
        }

        private HttpResponse<String> answerResponse(final String challenge, final String password) throws Exception {
            return send(
                    "UNLOCK",
                    "",
                    "locked",
                    "locked",
                    password == null
                            ? Map.of("challengeId", challenge, "cancel", true)
                            : Map.of("challengeId", challenge, "password", password),
                    true);
        }

        private void answer(final String challenge, final String password) throws Exception {
            final var response = answerResponse(challenge, password);
            assertEquals(200, response.statusCode());
            assertFalse(response.body().contains(PASSWORD));
            assertFalse(response.body().contains(FIRST));
            assertFalse(response.body().contains(ROTATED));
        }

        private void unlock(final String password) throws Exception {
            status(send("UNLOCK", "", "locked", "locked", Map.of(), true), "unlock-pending");
            answer(challenge("UNLOCK"), password);
            assertEquals(1, policyResolutions.get());
            assertEquals(1, resolutions.get());
            assertNull(prompts.challenge());
        }

        private void persist(
                final String action,
                final String name,
                final Map<String, Object> catalog,
                final String entry,
                final Map<String, Object> input,
                final String password,
                final String expected)
                throws Exception {
            final var pending = client.sendAsync(
                    command(action, name, revision(catalog), entry, input, true), HttpResponse.BodyHandlers.ofString());
            answer(challenge("PERSIST"), password);
            status(pending.get(10, TimeUnit.SECONDS), expected);
        }

        private void status(final HttpResponse<String> response, final String expected) {
            assertEquals(200, response.statusCode());
            assertFalse(response.body().contains(PASSWORD));
            assertFalse(response.body().contains(FIRST));
            assertFalse(response.body().contains(ROTATED));
            assertEquals(expected, parse(mapper, response.body()).get("status"));
        }

        @Override
        public void close() {
            server.close();
            client.close();
            capabilities.close();
            for (final var handle : handles.reversed()) {
                handle.close();
            }
            container.close();
            executor.close();
        }
    }
}
