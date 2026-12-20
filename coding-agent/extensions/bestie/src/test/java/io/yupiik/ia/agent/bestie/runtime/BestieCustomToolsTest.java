/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieHttpsConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.tools.custom.CustomToolExecutor;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.io.StringReader;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Assumptions;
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
    void httpsConfigurationChecksStartupTrustAndLiveLimitsWithoutPinningUnrelatedSettings() throws Exception {
        final var store = KeyStore.getInstance("PKCS12");
        try (final var in = HttpsReadTest.class.getResourceAsStream("budget-provider.p12")) {
            assertNotNull(in);
            store.load(in, "changeit".toCharArray());
        }
        try (final var support = new BestieConfigurationTestSupport()) {
            final var mapper = support.mapper();
            final var http = mapper.toString(Map.of(
                    "certificates",
                    Map.of(
                            "importGlobalCertificate",
                            false,
                            "custom",
                            List.of(Map.of("pem", HttpsReadTest.pem(store))))));
            final var httpsRuntime = RUNTIME.replace("/private/controller-only-reader", HttpsRead.BINARY);
            final var runtimeJson = "{\"httpClient\":" + http + "," + httpsRuntime.substring(1);
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, runtimeJson);
            final var settings = """
                    {"customTools":{"enabled":true},"execution":{
                      "https":{"maxTimeoutSeconds":20,"maxResponseBytes":131072}}}
                    """;
            final var base = directory.resolve("configuration.json");
            final var home = directory.resolve("bestie");
            final var configuration = support.service(
                    new BestieProductProfile(directory, base, home, home.resolve("configuration.json")));
            final var document = configurationDocument(runtimeJson, settings);
            Files.writeString(base, document);
            final var limits = new BestieHttpsConfiguration(20, 131_072);
            assertEquals(limits, configuration.resolve().settings().execution().https());
            final var service = new BestieCustomTools(
                    configuration::resolve,
                    runtime,
                    new CustomToolCatalog(runtime, mapper, new CustomToolExecutor(mapper, null)),
                    mapper);
            final RestrictedHttps transport;
            final HttpClient client;
            try (service) {
                assertEquals(limits, service.httpsLimits());
                assertFalse(service.restrictedHttps().trustId().isEmpty());
                transport = service.restrictedHttps();
                client = transport.shared();
                assertEquals(Duration.ofSeconds(20), client.connectTimeout().orElseThrow());
                assertSame(client, service.restrictedHttps().shared());
                assertDoesNotThrow(service::checkHttpsConfiguration);
                final var task = task(mapper);
                assertTrue(service.hasHttpsRead(service.select(task)));
                Files.writeString(base, document.replace("Read mail", "Changed description"));
                assertDoesNotThrow(service::checkHttpsConfiguration);
                Files.writeString(base, document.replace("\"maxResponseBytes\":131072", "\"maxResponseBytes\":2048"));
                assertThrows(SecurityException.class, service::checkHttpsConfiguration);
                assertThrows(SecurityException.class, () -> service.select(task));
                Files.writeString(base, document.replace("\"maxTimeoutSeconds\":20", "\"maxTimeoutSeconds\":2"));
                assertThrows(SecurityException.class, service::checkHttpsConfiguration);
                assertThrows(SecurityException.class, () -> service.select(task));
                Files.writeString(base, configurationDocument(httpsRuntime, settings));
                assertThrows(SecurityException.class, service::checkHttpsConfiguration);
                assertThrows(SecurityException.class, () -> service.select(task));
                Files.writeString(base, document);
                assertDoesNotThrow(service::checkHttpsConfiguration);
            }
            assertTrue(client.isTerminated());
            assertThrows(IllegalStateException.class, transport::shared);
            assertThrows(SecurityException.class, service::checkHttpsConfiguration);
        }
    }

    @Test
    void httpsReadDoesNotGrantExecutableAccessOrRecoverWithCurrentToken() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var reference = new BestieWorkerCredentials.Reference(
                    "r1",
                    "bestie.workerSecrets.reader",
                    "READER_TOKEN",
                    HttpsRead.CONTRACT,
                    true,
                    false,
                    List.of("$p/m"),
                    null,
                    "https://forge.example/issues?state=open");
            final var current = new AtomicReference<>(Map.of("reader", reference));
            final var reads = new AtomicInteger();
            final var credentials = new BestieWorkerCredentials(
                    current::get,
                    () -> Map.of("strict", Set.of("reader")),
                    key -> {
                        reads.incrementAndGet();
                        return Optional.of("synthetic-fixture");
                    },
                    value -> {},
                    () -> {
                        throw new AssertionError();
                    },
                    mapper);
            final var grants = credentials.select(List.of("reader"), Set.of("reader"), "$p/m");
            final var url = reference.readUrl();
            final var json = RUNTIME.replace("{\"tools\"", "{\"mode\":\"BUILD\",\"tools\"")
                    .replace("/private/controller-only-reader", HttpsRead.BINARY)
                    .replace("--private-argument", url)
                    .replace("\"set\":{\"API_KEY\":\"private-environment-value\"}", "\"set\":{}")
                    .replace("\"trustedIntegrations\"", "\"unix\":{\"socketBridges\":[]},\"trustedIntegrations\"");
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, json);
            final var live = resolved(mapper, json, "{\"customTools\":{\"enabled\":true}}");
            final var service = new BestieCustomTools(
                    () -> live,
                    runtime,
                    new CustomToolCatalog(runtime, mapper, new CustomToolExecutor(mapper, null)),
                    mapper,
                    UnaryOperator.identity(),
                    credentials,
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            directory.resolve("scratch").toString()))));
            final var task = mapper.fromString(TaskDefinition.class, """
                    {"mode":"BUILD","modelRef":"$p/m","executionPolicy":"strict","restrictions":{"tools":["mail"]}}
                    """);
            final var pin = new WorkerSessionPin(
                    "p",
                    "m",
                    "",
                    "",
                    "",
                    "",
                    "",
                    directory.toString(),
                    directory.toString(),
                    runtime.sandbox(),
                    List.of(),
                    List.of("forge.example:443"),
                    List.of("mail"),
                    0,
                    0,
                    false);
            final var selection = service.select(task);
            assertTrue(service.hasHttpsRead(selection));
            for (final var selected : List.of(grants, List.<SandboxCredentialGrant>of())) {
                final var command = service.selectCommand(task, pin, selection, selected);
                assertEquals(url, command.readUrl());
                assertEquals(selected, command.grants());
                assertEquals(HttpsRead.CONTRACT, command.operation());
            }
            assertEquals("https://forge.example/issues?state=open", credentials.readUrl("$p/m", grants));
            assertThrows(
                    SecurityException.class,
                    () -> credentials.bind("$p/m", "strict", grants).resolve(grants.getFirst()));
            assertThrows(SecurityException.class, () -> credentials.bearerToken("$p/m", "wrong", grants.getFirst()));
            assertEquals(0, reads.get());
            assertEquals("synthetic-fixture", credentials.bearerToken("$p/m", "strict", grants.getFirst()));
            current.set(Map.of());
            assertThrows(SecurityException.class, () -> credentials.bearerToken("$p/m", "strict", grants.getFirst()));
            assertEquals(1, reads.get());
            final var domains = List.of("shop.example:443");
            assertTrue(HttpsRead.allowed("https://shop.example/products?sku=42", domains));
            for (final var invalid : List.of(
                    "http://shop.example",
                    "https://shop.example:444",
                    "https://shop.example@other.example",
                    "https://user@shop.example",
                    "https://shop.example/#fragment",
                    "https://other.example",
                    "invalid")) {
                assertFalse(HttpsRead.allowed(invalid, domains), invalid);
            }
        }
    }

    @Test
    void exactCommandHasNoInputOrWorkerCredentialAndReturnsOnlyAfterDrain() throws Exception {
        Assumptions.assumeTrue("Linux".equals(System.getProperty("os.name")));
        final var root = directory.toRealPath();
        final var workspace = Files.createDirectory(root.resolve("workspace"));
        final var taskDirectory = Files.createDirectory(root.resolve("task"));
        final var binary = Files.writeString(workspace.resolve("reader"), """
                #!/bin/sh
                test "$READER_TOKEN" = synthetic-fixture || exit 11
                test "${CUSTOM_TOOL_INPUT+x}" != x || exit 12
                test "$PWD" = '%s' || exit 13
                if (echo unsafe > workspace-write) 2>/dev/null; then exit 14; fi
                printf '%%s' '{"success":true,"result":"Read only"}'
                """.formatted(workspace));
        assertTrue(binary.toFile().setExecutable(true, true));
        try (final var support = new ArtifactTestSupport(root)) {
            final var mapper = support.mapper();
            final var json = RUNTIME.replace("{\"tools\"", "{\"mode\":\"BUILD\",\"tools\"")
                    .replace("/private/controller-only-reader", binary.toString())
                    .replace("\"set\":{\"API_KEY\":\"private-environment-value\"}", "\"set\":{}")
                    .replace(
                            "\"trustedIntegrations\"", """
                            "helper":{"executable":""},"macOs":{"experimental":false},
                            "environment":{"inherit":[],"set":{}},"unix":{"socketBridges":[]},
                            "network":{"allowedDomains":[]},
                            "filesystem":{"allowRead":["%s"],"allowWrite":["%s"],"denyRead":[],"denyWrite":[]},
                            """.formatted(workspace, workspace) + "\"trustedIntegrations\"");
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, json);
            final var live = resolved(mapper, json, "{\"customTools\":{\"enabled\":true}}");
            final var reference = new BestieWorkerCredentials.Reference(
                    "v1",
                    "bestie.workerSecrets.reader",
                    "READER_TOKEN",
                    "local-trust",
                    true,
                    true,
                    List.of("$p/m"),
                    List.of(binary.toString(), "--private-argument"));
            final var current = new AtomicReference<>(Map.of("reader", reference));
            final var reads = new AtomicInteger();
            final var creds = new BestieWorkerCredentials(
                    current::get,
                    () -> Map.of("strict", Set.of("reader")),
                    key -> {
                        reads.incrementAndGet();
                        return Optional.of("synthetic-fixture");
                    },
                    value -> {},
                    () -> {
                        throw new AssertionError("No vault access");
                    },
                    mapper);
            final var scratch = root.resolve("scopes");
            final var service = new BestieCustomTools(
                    () -> live,
                    runtime,
                    new CustomToolCatalog(runtime, mapper, new CustomToolExecutor(mapper, null)),
                    mapper,
                    UnaryOperator.identity(),
                    creds,
                    new BestieScratch(
                            new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(scratch.toString()))));
            final var task = mapper.fromString(TaskDefinition.class, """
                    {"mode":"BUILD","modelRef":"$p/m","executionPolicy":"strict",
                     "restrictions":{"tools":["mail"],"credentials":["reader"]}}
                    """);
            final var pin = new WorkerSessionPin(
                    "p",
                    "m",
                    "",
                    "",
                    "",
                    "",
                    "",
                    taskDirectory.toString(),
                    workspace.toString(),
                    runtime.sandbox(),
                    List.of(),
                    List.of(),
                    List.of("mail"),
                    0,
                    0,
                    false);
            final var selection = service.select(task);
            final var grants = creds.select(List.of("reader"), Set.of("reader"), "$p/m");
            assertThrows(
                    SecurityException.class,
                    () -> service.selectCommand(
                            task,
                            pin,
                            selection,
                            List.of(new SandboxCredentialGrant(
                                    "reader", "v1", "0".repeat(64), "READER_TOKEN", List.of(binary.toString())))));
            assertThrows(
                    SecurityException.class,
                    () -> service.selectCommand(
                            task,
                            pin,
                            new BestieCustomTools.Selection(
                                    List.of(
                                            selection.descriptors().getFirst(),
                                            selection.descriptors().getFirst()),
                                    selection.configurationRevision()),
                            grants));
            final var command = service.selectCommand(task, pin, selection, grants);
            final var spec = mapper.fromString(
                    RunSpec.class,
                    mapper.toString(Map.of(
                            "task",
                            task,
                            "inputs",
                            Map.of(),
                            "claims",
                            List.of(),
                            "pins",
                            Map.of(
                                    WorkerSessionPin.KEY, mapper.toString(pin),
                                    BestieCustomTools.PIN, mapper.toString(selection),
                                    BestieCustomTools.COMMAND_PIN, mapper.toString(command)))));
            assertTrue(pin.credentials().isEmpty());
            assertFalse(pin.tools().contains("bash"));
            final var revision = selection.descriptors().getFirst().revision();
            assertEquals(
                    "INPUT_LIMIT",
                    service.invoke(
                                    spec,
                                    new WorkerCustomToolProtocol.Invocation(
                                            "extra", "mail", revision, Map.of("extra", "denied")),
                                    () -> {})
                            .code());
            assertEquals(0, reads.get());

            Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")));
            final var probe =
                    new ProcessBuilder("/usr/bin/bwrap", "--unshare-all", "--ro-bind", "/", "/", "/bin/true").start();
            Assumptions.assumeTrue(probe.waitFor() == 0, "Linux user namespaces unavailable");
            final var invocation = new WorkerCustomToolProtocol.Invocation("exact", "mail", revision, Map.of());
            final var result = service.invoke(spec, invocation, () -> {});
            assertTrue(result.success(), () -> "Unexpected result: " + result.code() + " / " + result.exitCode());
            assertEquals("Read only", result.output());
            assertEquals("exact", result.invocationId());
            assertFalse(Files.exists(workspace.resolve("workspace-write")));
            try (final var scopes = Files.list(scratch)) {
                assertEquals(0, scopes.count(), "Private scratch and launch control must be drained");
            }
            current.set(Map.of());
            assertEquals("REVOKED", service.invoke(spec, invocation, () -> {}).code());
            assertEquals(1, reads.get());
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
                (Map<String, Object>) mapper.fromString(Object.class, configurationDocument(runtime, bestie)),
                Map.of(),
                null,
                null,
                mapper.fromString(BestieConfiguration.class, bestie));
    }

    private static String configurationDocument(final String runtime, final String bestie) {
        final var trimmed = runtime.strip();
        return trimmed.substring(0, trimmed.length() - 1) + ",\"bestie\":" + bestie + "}";
    }

    private TaskDefinition task(final JsonMapper mapper) {
        return mapper.fromString(TaskDefinition.class, "{\"restrictions\":{\"tools\":[\"mail\"]}}");
    }
}
