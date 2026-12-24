/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieWorkerCredentialPreflightTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(strings = {"preflight-extra", "revalidate-extra", "environment-only", "revoked"})
    void structuralCeilingPrecedesSuppliersButEnvironmentSelectionStaysLive(final String scenario) throws Exception {
        final var codecs = new FusionModule() {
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
        };
        final var vaultHome = Files.createDirectory(
                root.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var container = ConfiguringContainer.of().register(codecs).start();
                final var handle = container.lookup(JsonMapper.class);
                final var vault = new Pkcs12Vault(
                        vaultHome,
                        (policy, purpose) -> CompletableFuture.completedFuture("test-password".toCharArray()),
                        new VaultUnlock.Policy(false),
                        () -> {})) {
            final var mapper = handle.instance();
            vault.management()
                    .put(
                            "TOKEN",
                            "test-secret".toCharArray(),
                            vault.management().list().revision());
            final var blockSuppliers = new AtomicBoolean();
            final var revoked = new AtomicBoolean();
            final var metadataReads = new AtomicInteger();
            final var policyReads = new AtomicInteger();
            final var vaultReads = new AtomicInteger();
            final var reference = new BestieWorkerCredentials.Reference(
                    "r1", "${secrets.TOKEN}", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
            final var credentials = new BestieWorkerCredentials(
                    () -> {
                        metadataReads.incrementAndGet();
                        if (blockSuppliers.get()) {
                            fail("Structural rejection must precede credential metadata lookup");
                        }
                        return revoked.get() ? Map.of() : Map.of("publisher", reference);
                    },
                    () -> {
                        policyReads.incrementAndGet();
                        if (blockSuppliers.get()) {
                            fail("Structural rejection must precede policy lookup");
                        }
                        return Map.of("read-only", Set.of("publisher"));
                    },
                    key -> {
                        throw new AssertionError("No secret value lookup during preflight");
                    },
                    value -> fail("No secret registration during preflight"),
                    () -> {
                        vaultReads.incrementAndGet();
                        if (blockSuppliers.get()) {
                            fail("Structural rejection must precede vault lookup");
                        }
                        return vault;
                    },
                    mapper);
            final var grants = credentials.select(
                    List.of(), Map.of("PUBLISH_TOKEN", "${secrets.TOKEN}"), Set.of("publisher"), "$p/m");
            final var config = mapper.fromString(CodingAgentConfiguration.class, """
                {"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{},"tools":{"parallelReadonly":false},
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                   "baseUrl":"https://example.invalid/v1/chat/completions",
                   "contextWindow":32000,"outputTokens":1024}]}}
                """);
            final var records = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
            final var service = new BestieKnowledgeService(records);
            final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                    "p",
                    BestieConfigurationFingerprint.digest(
                            mapper, config.provider().providers().getFirst()),
                    "m");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "test",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            final var knowledgePin =
                    service.pin("knowledge", "worker", "project", "", destination, Set.of(), 24000, Instant.now());
            final var workspace = root.resolve("workspace");
            final var knowledge = testAdapter(
                            service, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.REVIEW)
                    .bind(knowledgePin, workspace, "admission", "0", policy, null);
            final var factory = new BestieWorkerSessionFactory(
                    new SessionRuntimeFactory() {},
                    new ChatClient() {},
                    config,
                    new ProviderManager(config, mapper),
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            root.resolve("scratch").toString()))),
                    List.of(new BashTool(null, null)),
                    mapper,
                    knowledge,
                    (provider, request, flavor, body) -> {
                        throw new AssertionError("No provider qualification");
                    },
                    credentials);
            final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                 "filesystem":{"allowRead":["/"],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                 "network":{"allowedDomains":[]},"unix":{"socketBridges":[]}}
                """);
            final var pin = new WorkerSessionPin(
                    "p",
                    "m",
                    "https://example.invalid/v1/chat/completions",
                    factory.digest(config.provider().providers().getFirst()),
                    factory.digest(config),
                    "system",
                    "agent",
                    root.resolve("task").toString(),
                    workspace.toString(),
                    sandbox,
                    List.of(),
                    List.of(),
                    List.of("bash"),
                    32000,
                    1024,
                    false,
                    grants);
            final var extra = scenario.endsWith("extra");
            final var task = mapper.fromString(TaskDefinition.class, """
                {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m",
                 "executionPolicy":"read-only","restrictions":{"tools":["bash"],"integrations":[],
                 "credentials":%s,"environment":{"PUBLISH_TOKEN":"${secrets.TOKEN}"}},
                 "limits":{"maxToolCalls":2,"maxModelRoundsPerInvocation":2}}
                """.formatted(extra ? "[\"extra\"]" : "[]"));
            final var spec = new RunSpec(
                    "review",
                    "task-v1",
                    "config-v1",
                    task,
                    Map.of(),
                    Map.of(
                            WorkerSessionPin.KEY,
                            mapper.toString(pin),
                            BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                            knowledgePin.id()),
                    List.of(),
                    "2026-11-30T00:00:00Z",
                    null,
                    "agent-task",
                    null);
            metadataReads.set(0);
            policyReads.set(0);
            vaultReads.set(0);
            blockSuppliers.set(extra);
            revoked.set("revoked".equals(scenario));
            if (extra) {
                final var failure = assertThrows(IllegalArgumentException.class, () -> {
                    if ("preflight-extra".equals(scenario)) {
                        factory.preflight(spec);
                    } else {
                        factory.revalidateAuthority(spec);
                    }
                });
                assertEquals("unsupported-capability: exact tool/integration/credential ceiling", failure.getMessage());
                assertEquals(0, metadataReads.get());
                assertEquals(0, policyReads.get());
                assertEquals(0, vaultReads.get());
            } else if (revoked.get()) {
                assertThrows(SecurityException.class, () -> factory.revalidateAuthority(spec));
            } else {
                assertEquals(pin, factory.revalidateAuthority(spec));
                assertEquals(List.of(), task.restrictions().credentials());
                assertEquals(1, metadataReads.get());
                assertEquals(1, policyReads.get());
                assertEquals(1, vaultReads.get());
            }
        }
    }
}
