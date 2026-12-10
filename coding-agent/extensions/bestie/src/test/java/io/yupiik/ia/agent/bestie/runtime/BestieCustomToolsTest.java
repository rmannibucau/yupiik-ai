/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.tools.custom.CustomToolExecutor;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCustomToolsTest {
    private static final String RUNTIME = """
            {"tools":{"custom":[{"name":"mail","description":"Read mail","jsonSchema":"{\"type\":\"object\"}",
              "binary":"/private/controller-only-reader","args":["--private-argument"],
              "environment":{"inherit":[],"set":{"API_KEY":"private-environment-value"}},
              "enabled":true,"readonly":true,"timeoutSeconds":60,"maxInputBytes":1024,"maxOutputBytes":1024}]},
             "sandbox":{"enabled":true,"trustedIntegrations":["custom:mail"]}}
            """.replace("\"{\"type\":\"object\"}\"", "\"{\\\"type\\\":\\\"object\\\"}\"");

    @TempDir
    Path directory;

    @Test
    void controllerRejectsMutatingPlanToolsIndependentlyOfWorkerPermissions() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var plan = mapper.fromString(
                    TaskDefinition.class, "{\"mode\":\"PLAN\",\"restrictions\":{\"tools\":[\"mail\"]}}");
            final var settings = "{\"customTools\":{\"enabled\":true}}";
            final var readonly = mapper.fromString(CodingAgentConfiguration.class, RUNTIME);
            assertEquals(
                    1,
                    service(mapper, readonly, new AtomicReference<>(resolved(mapper, RUNTIME, settings)))
                            .select(plan)
                            .descriptors()
                            .size());
            final var mutableJson = RUNTIME.replace("\"readonly\":true", "\"readonly\":false");
            final var mutable = mapper.fromString(CodingAgentConfiguration.class, mutableJson);
            assertThrows(
                    SecurityException.class,
                    () -> service(mapper, mutable, new AtomicReference<>(resolved(mapper, mutableJson, settings)))
                            .select(plan));
        }
    }

    @Test
    void switchDefaultsOffAndSelectedToolsRequireExplicitSandboxTrust() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, RUNTIME);
            final var live = new AtomicReference<>(resolved(mapper, RUNTIME, "{}"));
            final var service = service(mapper, runtime, live);
            assertThrows(SecurityException.class, () -> service.select(task(mapper)));
            live.set(resolved(mapper, RUNTIME, "{\"customTools\":{\"enabled\":true}}"));
            assertEquals(1, service.select(task(mapper)).descriptors().size());
            final var untrusted =
                    mapper.fromString(CodingAgentConfiguration.class, RUNTIME.replace("[\"custom:mail\"]", "[]"));
            assertThrows(
                    SecurityException.class,
                    () -> service(mapper, untrusted, live).select(task(mapper)));
        }
    }

    @Test
    void descriptorPinAndWorkerFingerprintExcludeExecutableConfiguration() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, RUNTIME);
            final var live = new AtomicReference<>(resolved(mapper, RUNTIME, "{\"customTools\":{\"enabled\":true}}"));
            final var pin = service(mapper, runtime, live).select(task(mapper));
            final var publicJson = mapper.toString(pin);
            assertTrue(publicJson.contains("Read mail"));
            for (final var privateValue : new String[] {
                "controller-only-reader",
                "private-argument",
                "API_KEY",
                "private-environment-value",
                "binary",
                "environment"
            }) {
                assertFalse(publicJson.contains(privateValue), privateValue);
            }
            final var worker = mapper.fromString(
                    CodingAgentConfiguration.class,
                    RUNTIME.substring(0, RUNTIME.indexOf("\"tools\"")) + "\"tools\":{\"custom\":[]},"
                            + "\"sandbox\":{\"enabled\":true,\"trustedIntegrations\":[\"custom:mail\"]}}");
            assertEquals(
                    BestieConfigurationFingerprint.workerRuntimeDigest(mapper, runtime),
                    BestieConfigurationFingerprint.workerRuntimeDigest(mapper, worker));
        }
    }

    @Test
    void liveDisablePrivateDefinitionEditAndDescriptorRevisionChangeRevokeOriginalPin() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, RUNTIME);
            final var enabled = "{\"customTools\":{\"enabled\":true}}";
            final var live = new AtomicReference<>(resolved(mapper, RUNTIME, enabled));
            final var service = service(mapper, runtime, live);
            final var pin = service.select(task(mapper));
            final var spec = mapper.fromString(
                    RunSpec.class,
                    mapper.toString(Map.of(
                            "task",
                            task(mapper),
                            "inputs",
                            Map.of(),
                            "claims",
                            List.of(),
                            "pins",
                            Map.of(BestieCustomTools.PIN, mapper.toString(pin)))));
            assertDoesNotThrow(() -> service.revalidate(spec));
            live.set(resolved(mapper, RUNTIME, "{\"customTools\":{\"enabled\":false}}"));
            assertThrows(SecurityException.class, () -> service.revalidate(spec));
            live.set(resolved(mapper, RUNTIME.replace("controller-only-reader", "changed-reader"), enabled));
            assertThrows(SecurityException.class, () -> service.revalidate(spec));
            // No fresh admission may silently use the stale immutable executable catalog either.
            assertThrows(SecurityException.class, () -> service.select(task(mapper)));
            assertThrows(
                    SecurityException.class,
                    () -> service(mapper, runtime, live).select(task(mapper)),
                    "A late first service lookup must not admit a stale startup executable catalog");
            live.set(resolved(mapper, RUNTIME.replace("Read mail", "Changed metadata"), enabled));
            assertThrows(SecurityException.class, () -> service.revalidate(spec));
        }
    }

    @Test
    void controllerRejectsOversizedArgumentsBeforeAnyExecutableOrWorkerContextConstruction() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, RUNTIME);
            final var live = new AtomicReference<>(resolved(mapper, RUNTIME, "{\"customTools\":{\"enabled\":true}}"));
            final var service = service(mapper, runtime, live);
            final var pin = service.select(task(mapper));
            final var spec = mapper.fromString(
                    RunSpec.class,
                    mapper.toString(Map.of(
                            "task",
                            task(mapper),
                            "inputs",
                            Map.of(),
                            "claims",
                            List.of(),
                            "pins",
                            Map.of(BestieCustomTools.PIN, mapper.toString(pin)))));
            final var result = service.invoke(
                    spec,
                    new WorkerCustomToolProtocol.Invocation(
                            "oversize",
                            "mail",
                            pin.descriptors().getFirst().revision(),
                            Map.of("value", "x".repeat(WorkerCustomToolProtocol.MAX_ARGUMENT_BYTES))),
                    () -> {});
            assertEquals("INPUT_LIMIT", result.code());
            assertNull(result.output());
        }
    }

    @Test
    void controllerConfigurationSourceEncodesCustomEnvironmentAsPropertiesWithoutWorkerMetadata() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var resolved = resolved(mapper, RUNTIME, "{}");
            final var source = resolved.configurationSource(mapper);
            final var properties = new Properties();
            properties.load(new StringReader(source.get("yca.tools.custom.0.environment.set")));
            assertEquals("private-environment-value", properties.getProperty("API_KEY"));
            assertEquals(
                    "--private-argument",
                    source.get("yca.tools.custom.0.args")
                            .lines()
                            .skip(1)
                            .findFirst()
                            .orElseThrow());
        }
    }

    private BestieCustomTools service(
            final JsonMapper mapper,
            final CodingAgentConfiguration runtime,
            final AtomicReference<BestieConfigurationService.Resolved> live) {
        return new BestieCustomTools(
                live::get,
                runtime,
                new CustomToolCatalog(runtime, mapper, new CustomToolExecutor(mapper, null)),
                mapper);
    }

    @SuppressWarnings("unchecked")
    private BestieConfigurationService.Resolved resolved(
            final JsonMapper mapper, final String runtime, final String bestie) {
        return new BestieConfigurationService.Resolved(
                (Map<String, Object>) mapper.fromString(
                        Object.class,
                        runtime.strip().substring(0, runtime.strip().length() - 1) + ",\"bestie\":" + bestie + "}"),
                Map.of(),
                null,
                null,
                mapper.fromString(BestieConfiguration.class, bestie));
    }

    private TaskDefinition task(final JsonMapper mapper) {
        return mapper.fromString(TaskDefinition.class, "{\"restrictions\":{\"tools\":[\"mail\"]}}");
    }
}
