/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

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
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Tampered ceilings fail during authority preflight, before a client, command or secret value is used. */
class BestieEnvironmentCredentialCeilingTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "extra",
                "revision",
                "fingerprint",
                "destination",
                "rotation",
                "model",
                "policy",
                "tools",
                "integration",
                "legacy-missing",
                "legacy-extra"
            })
    void rejectsMismatchedGrantsBeforeSecretAccess(final String mutation) throws Exception {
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
        final var unlocks = new AtomicInteger();
        final var vaultHome = Files.createDirectory(
                root.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var container = ConfiguringContainer.of().register(codecs).start();
                final var handle = container.lookup(JsonMapper.class);
                final var vault = new Pkcs12Vault(
                        vaultHome,
                        (policy, purpose) -> {
                            unlocks.incrementAndGet();
                            return CompletableFuture.completedFuture("test-password".toCharArray());
                        },
                        new VaultUnlock.Policy(false),
                        () -> {})) {
            final var mapper = handle.instance();
            vault.management()
                    .put(
                            "TOKEN",
                            "test-secret-value".toCharArray(),
                            vault.management().list().revision());
            final var references = Map.of(
                    "publisher",
                            new BestieWorkerCredentials.Reference(
                                    "r1",
                                    "${secrets.TOKEN}",
                                    "PUBLISH_TOKEN",
                                    "local-trust",
                                    true,
                                    true,
                                    List.of("$p/m")),
                    "legacy",
                            new BestieWorkerCredentials.Reference(
                                    "r1",
                                    "bestie.workerSecrets.legacy",
                                    "LEGACY_TOKEN",
                                    "local-trust",
                                    true,
                                    true,
                                    List.of("$p/m")));
            final var credentials = new BestieWorkerCredentials(
                    () -> references,
                    () -> Map.of("read-only", "policy".equals(mutation) ? Set.of() : references.keySet()),
                    key -> {
                        throw new AssertionError("Preflight must not resolve a secret value");
                    },
                    value -> fail("Preflight must not register a secret value"),
                    () -> vault,
                    mapper);
            final var grants = credentials.select(
                    List.of(), Map.of("PUBLISH_TOKEN", "${secrets.TOKEN}"), references.keySet(), "$p/m");
            final var original = grants.getFirst();
            final var retained =
                    switch (mutation) {
                        case "missing", "legacy-missing" -> List.<SandboxCredentialGrant>of();
                        case "extra", "legacy-extra" ->
                            List.of(
                                    original,
                                    credentials
                                            .select(List.of("legacy"), references.keySet(), "$p/m")
                                            .getFirst());
                        case "revision" ->
                            List.of(new SandboxCredentialGrant(
                                    original.reference(), "r2", original.fingerprint(), original.environment()));
                        case "fingerprint" ->
                            List.of(new SandboxCredentialGrant(
                                    original.reference(), original.revision(), "0".repeat(64), original.environment()));
                        case "destination" ->
                            List.of(new SandboxCredentialGrant(
                                    original.reference(), original.revision(), original.fingerprint(), "OTHER_TOKEN"));
                        default -> grants;
                    };
            if ("rotation".equals(mutation)) {
                vault.management()
                        .put(
                                "TOKEN",
                                "test-secret-value".toCharArray(),
                                vault.management().list().revision());
            }
            final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{},"tools":{"parallelReadonly":false},
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                   "baseUrl":"https://example.invalid/v1/chat/completions",
                   "contextWindow":32000,"outputTokens":1024}]}}
                """);
            final var factory = new BestieWorkerSessionFactory(
                    new SessionRuntimeFactory() {},
                    new ChatClient() {},
                    configuration,
                    new ProviderManager(configuration, mapper),
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            root.resolve("scratch").toString()))),
                    List.of(),
                    mapper,
                    null,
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
                    factory.digest(configuration.provider().providers().getFirst()),
                    factory.digest(configuration),
                    "system",
                    "agent",
                    root.resolve("task").toString(),
                    root.resolve("workspace").toString(),
                    sandbox,
                    List.of(),
                    List.of(),
                    List.of("bash"),
                    32000,
                    1024,
                    false,
                    retained);
            final var legacy = mutation.startsWith("legacy-");
            final var task = mapper.fromString(TaskDefinition.class, """
                {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m",
                 "executionPolicy":"read-only","restrictions":{"tools":%s,"integrations":%s,
                 "credentials":%s,"environment":%s},"limits":{"maxToolCalls":2}}
                """.formatted(
                            "tools".equals(mutation) ? "[]" : "[\"bash\"]",
                            "integration".equals(mutation) ? "[\"docker\"]" : "[]",
                            "legacy-missing".equals(mutation) ? "[\"legacy\"]" : "[]",
                            legacy ? "{}" : "{\"PUBLISH_TOKEN\":\"${secrets.TOKEN}\"}"));
            final var selectedTask = "model".equals(mutation)
                    ? mapper.fromString(
                            TaskDefinition.class, mapper.toString(task).replace("$p/m", "$p/other"))
                    : task;
            final var spec = new RunSpec(
                    "review",
                    "task-v1",
                    "configuration-v1",
                    selectedTask,
                    Map.of(),
                    Map.of(WorkerSessionPin.KEY, mapper.toString(pin)),
                    List.of(),
                    "2026-11-30T00:00:00Z",
                    null,
                    "agent-task",
                    null);
            final var before = unlocks.get();
            if (Set.of("missing", "policy").contains(mutation)) {
                assertThrows(SecurityException.class, () -> factory.preflight(spec));
            } else {
                final var failure = assertThrows(IllegalArgumentException.class, () -> factory.preflight(spec));
                assertEquals(
                        "unsupported-capability: "
                                + ("model".equals(mutation)
                                        ? "task model pin"
                                        : "exact tool/integration/credential ceiling"),
                        failure.getMessage());
            }
            assertEquals(before, unlocks.get(), "Preflight must reuse unlocked metadata without prompting");
        }
    }
}
