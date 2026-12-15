/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieAdmissionTestDefaults;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.execution.BestieTaskSpending;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.WorkerRequestPolicy;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Production producer/admission/codec path, without qualifier beans, inference, services or sockets. */
class BestieFreeWorkerAdmissionTest {
    @TempDir
    Path root;

    @Test
    void ownerFreeHttpRouteIsAdmittedPinnedAndRevalidatedWithoutTokenQualifier() throws Exception {
        configure();
        try (final var container = container()) {
            priceFingerprint(container);
            try (final var authority = container.lookup(AdmissionAuthority.class);
                    final var catalog = container.lookup(ConfigurationCatalog.class);
                    final var mapper = container.lookup(JsonMapper.class)) {
                final var definitions = catalog.instance().get();
                final var task = definitions.tasks().get("review").definition();
                final var admitted = authority.instance().authorize(definitions, "review", task, Map.of());
                final var pin = mapper.instance()
                        .fromString(WorkerSessionPin.class, admitted.content().get(WorkerSessionPin.KEY));
                assertTrue(pin.countOnly());
                assertEquals("http://example.invalid/v1/chat/completions", pin.endpoint());
                assertEquals("m", pin.model());
                assertTrue(pin.sandbox().enabled(), "count mode never removes the sandbox");
                assertEquals(List.of("read", "glob", "grep"), pin.tools());
                assertEquals("UNQUALIFIED", admitted.content().get(WorkerRequestPolicy.TOKEN_USAGE_PIN));
                final var money = mapper.instance()
                        .fromString(
                                RunBudgetLedger.MonetaryLimits.class,
                                admitted.content().get(BestieTaskSpending.PIN));
                assertEquals(0, money.maximumMicrosPerToken());
                final var spec = new CoordinatorModels.RunSpec(
                        "review",
                        "task",
                        definitions.revision(),
                        task,
                        Map.of(),
                        admitted.content(),
                        admitted.claims(),
                        Instant.now().toString(),
                        null,
                        "agent-task",
                        null);
                assertDoesNotThrow(() -> authority.instance().revalidate(spec));
                assertFalse(Files.exists(root.resolve("bestie/sessions")), "admission creates no inference session");
                // Policy edits cannot revive/rebind a retained pin to a different destination.
                edit("\"maxRequestBytes\":65536", "\"maxRequestBytes\":32768");
                assertThrows(
                        IllegalArgumentException.class,
                        () -> authority.instance().revalidate(spec));
            }
        }
    }

    @Test
    void finiteTaskTokenCeilingFailsClosed() throws Exception {
        configure();
        edit("\"maxRequests\":4,\"maxInputTokens\":9223372036854775807", "\"maxRequests\":4,\"maxInputTokens\":32000");
        assertAdmissionDenied(AdmissionRejection.Reason.REQUEST_LIMITS_UNSUPPORTED);
    }

    @Test
    void finiteDailyTokenCeilingFailsClosed() throws Exception {
        configure();
        edit("\"maxOutputTokens\":9223372036854775807},", "\"maxOutputTokens\":16384},");
        assertAdmissionDenied("hard token policy");
    }

    @Test
    void paidPriceCannotUseOwnerFreePolicy() throws Exception {
        configure();
        edit("\"maximumMicrosPerToken\":0", "\"maximumMicrosPerToken\":1");
        assertAdmissionDenied("paid route");
    }

    @Test
    void freeHttpRequiresSeparateExplicitHttpOptIn() throws Exception {
        configure();
        edit("\"allowHttp\":true", "\"allowHttp\":false");
        assertAdmissionDenied("HTTP requires explicit");
    }

    @Test
    void missingPolicyRetainsHardQualifiedDefaultEvenWithFreeMoney() throws Exception {
        configure();
        edit(",\"requestPolicy\":" + policy(), "");
        assertAdmissionDenied(AdmissionRejection.Reason.WORKER_NOT_QUALIFIED);
    }

    @Test
    void wrongLiteralModelCannotBorrowFreeConsent() throws Exception {
        configure();
        edit("\"model\":\"m\",\"endpoint\"", "\"model\":\"alias\",\"endpoint\"");
        assertAdmissionDenied(AdmissionRejection.Reason.ROUTE_UNAVAILABLE);
    }

    @Test
    void expiredFreeContractFailsClosed() throws Exception {
        configure();
        edit("2099-01-01T00:00:00Z", "2020-01-01T00:00:00Z");
        assertAdmissionDenied("expired");
    }

    private void assertAdmissionDenied(final String reason) throws Exception {
        assertAdmissionDenied(failure -> assertTrue(messages(failure).contains(reason), messages(failure)));
    }

    private void assertAdmissionDenied(final AdmissionRejection.Reason reason) throws Exception {
        assertAdmissionDenied(failure -> assertEquals(
                reason, assertInstanceOf(AdmissionRejection.class, failure).reason()));
    }

    private void assertAdmissionDenied(final Consumer<RuntimeException> assertion) throws Exception {
        try (final var container = container()) {
            priceFingerprint(container);
            try (final var authority = container.lookup(AdmissionAuthority.class);
                    final var catalog = container.lookup(ConfigurationCatalog.class)) {
                final var definitions = catalog.instance().get();
                final var failure = assertThrows(
                        RuntimeException.class,
                        () -> authority
                                .instance()
                                .authorize(
                                        definitions,
                                        "review",
                                        definitions.tasks().get("review").definition(),
                                        Map.of()));
                assertion.accept(failure);
                assertFalse(Files.exists(root.resolve("bestie/sessions")));
            }
        }
    }

    private String messages(final Throwable failure) {
        final var text = new StringBuilder();
        for (var current = failure; current != null; current = current.getCause()) {
            text.append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    private void priceFingerprint(final RuntimeContainer container) throws Exception {
        try (final var providers = container.lookup(ProviderManager.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var provider = providers.instance().providers().stream()
                    .filter(p -> "p".equals(p.id()))
                    .findFirst()
                    .orElseThrow();
            edit("PROVIDER_DIGEST", BestieConfigurationFingerprint.digest(mapper.instance(), provider));
        }
    }

    private String policy() {
        return "{\"mode\":\"FREE_REQUEST_COUNT\",\"providerId\":\"p\",\"model\":\"m\",\"endpoint\":"
                + "\"http://example.invalid/v1/chat/completions\",\"billing\":\"FREE\",\"allowHttp\":true,\"maxRequestBytes\":65536}";
    }

    private void configure() throws Exception {
        Files.createDirectory(root.resolve("project"));
        Files.writeString(root.resolve("agent.txt"), "Expanded owner instructions.");
        Files.writeString(root.resolve("configuration.json"), """
            {"mode":"BUILD","agents":[{"name":"reviewer","prompt":"%s/agent.txt"}],
             "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
             "tools":{"parallelReadonly":false},
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS","apiKey":"",
               "baseUrl":"http://example.invalid/v1/chat/completions","contextWindow":132768,"outputTokens":16384,
               "maxConcurrent":1,"timeoutSeconds":30}]},
             "bestie":{"execution":{"dailyLimits":{"timezone":"UTC","maxRequests":10,
               "maxInputTokens":9223372036854775807,"maxOutputTokens":9223372036854775807},
               "money":{"currency":"EUR","maxRunMicros":0,"maxDailyMicros":0,"routes":{"$p/m":{
                 "providerFingerprint":"PROVIDER_DIGEST","maximumMicrosPerToken":0,
                 "qualification":"owner-free-contract","validUntil":"2099-01-01T00:00:00Z"}}}},
                "projects":{"project":{"path":"%s/project","foreground":true}},
              "knowledge":{"defaultDataPolicy":"private"},"dataPolicies":{"private":{"allowedModelRefs":["$p/m"]}},
              "executionPolicies":{"read-only":{"tools":["read","glob","grep"],"requestPolicy":%s}},
              "tasks":{"review":{"name":"Review","agent":"reviewer","project":"project",
                "workspace":{"path":"%s/project"},"prompt":"Inspect tests.","executionPolicy":"read-only",
                "mode":"BUILD","modelRef":"$p/m","restrictions":{"tools":["read","glob","grep"]},
                "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                  "maxRequests":4,"maxInputTokens":9223372036854775807,"maxOutputTokens":9223372036854775807,
                  "maxToolCalls":4,"maxResultBytes":65536,"maxArtifactBytes":65536}}}}}
            """.formatted(root, root, policy(), root));
    }

    private void edit(final String from, final String to) throws Exception {
        final var file = root.resolve("configuration.json");
        final var before = Files.readString(file);
        assertTrue(before.contains(from), "fixture mutation must match");
        Files.writeString(file, before.replace(from, to));
    }

    private RuntimeContainer container() {
        final var args = new ArrayList<>(List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString()));
        args.addAll(BestieAdmissionTestDefaults.arguments(root, Map.of()));
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new FusionModule() {
                    @Override
                    public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                        return (container, bean) -> bean.type() == ChatClient.class
                                ? new ProvidedInstanceBean<>(
                                        DefaultScoped.class, ChatClient.class, () -> new ChatClient() {
                                            @Override
                                            public ChatClient forTask(final TaskDispatchBudget budget) {
                                                throw new AssertionError(
                                                        "Admission tests must not create a task transport");
                                            }
                                        })
                                : bean;
                    }
                })
                .start();
    }
}
