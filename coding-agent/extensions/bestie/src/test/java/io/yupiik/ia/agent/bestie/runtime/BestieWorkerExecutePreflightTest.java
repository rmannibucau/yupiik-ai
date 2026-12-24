/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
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
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Production execute/openTask, real Linux probes, and no model dispatch or runtime construction. */
class BestieWorkerExecutePreflightTest {
    @TempDir
    private Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void executeProbesOnceAndBackendFailurePrecedesClientAccountingAndTranscript(final boolean missingBackend)
            throws Exception {
        assertEquals("Linux", System.getProperty("os.name"));
        try (final var fixture = new Fixture();
                final var recording = new Recording()) {
            recording.enable("jdk.ProcessStart");
            recording.start();
            // Admission remains full and does not consume this composition's execution authority.
            final var admitted = fixture.spec("");
            assertNotNull(fixture.workers.qualify(admitted));
            assertEquals(1, probes(recording, "admission"));
            final var spec =
                    missingBackend ? fixture.spec(root.resolve("missing-helper").toString()) : admitted;
            fixture.workers.revalidateAuthority(spec);
            assertEquals(1, probes(recording, "revalidation"), "fresh authority checks do not probe/cache health");
            recording.stop();

            final var socket = root.resolve("c.sock");
            assertTrue(socket.toString().length() <= 100, "short Unix socket fixture path required");
            try (final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                server.bind(UnixDomainSocketAddress.of(socket));
                try (final var control = new WorkerControl(
                                fixture.mapper,
                                new WorkerProtocol.Launch(
                                        1, socket.toString(), "ticket", "boot", "run", "attempt", 1, 0),
                                Clock.systemUTC());
                        final var peer = server.accept();
                        final var execution = new Recording()) {
                    // No registration or lease is required to reach preflight and the client boundary.
                    // Do not service any dispatch/accounting operation: none is authorized by this fixture.
                    peer.configureBlocking(false);
                    execution.enable("jdk.ProcessStart");
                    execution.start();
                    if (missingBackend) {
                        final var failure = assertThrows(
                                IllegalArgumentException.class, () -> fixture.workers.execute(spec, Map.of(), control));
                        assertEquals(
                                "unsupported-capability: Linux command backend; no host fallback",
                                failure.getMessage());
                        assertEquals(
                                0,
                                fixture.clients.get(),
                                "unavailable backend must deny before task client/budget use");
                        assertEquals(0, probes(execution, "denied"));
                    } else {
                        assertSame(
                                fixture.boundary,
                                assertThrows(
                                        ClientBoundaryReached.class,
                                        () -> fixture.workers.execute(spec, Map.of(), control)));
                        assertEquals(1, fixture.clients.get());
                        assertEquals(
                                1,
                                probes(execution, "execute"),
                                "execute must perform exactly one real full preflight");
                    }
                    assertEquals(
                            0,
                            peer.read(ByteBuffer.allocate(1)),
                            "no control/accounting traffic before client creation");
                    assertEquals(List.of(), fixture.store.list(), "no task transcript before client creation");
                    assertEquals(
                            fixture.revision,
                            fixture.records.revision(),
                            "no task evidence/learning source was written");
                    assertFalse(control.cancelled());
                }
            } finally {
                Files.deleteIfExists(socket);
            }
        }
    }

    private long probes(final Recording recording, final String stage) throws Exception {
        final var file = root.resolve(stage + ".jfr");
        recording.dump(file);
        return RecordingFile.readAllEvents(file).stream()
                .filter(event -> "jdk.ProcessStart".equals(event.getEventType().getName()))
                .map(event -> event.getString("command"))
                .filter(command -> command.contains(root.resolve("scratch") + "/") && command.contains("/bin/true"))
                .count();
    }

    private static final class ClientBoundaryReached extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private final class Fixture implements AutoCloseable {
        private final RuntimeContainer container;
        private final Instance<JsonMapper> handle;
        private final JsonMapper mapper;
        private final CodingAgentConfiguration configuration;
        private final BestieKnowledgeAdapter adapter;
        private final KnowledgeRecords records;
        private final long revision;
        private final FileSessionStore store;
        private final BestieWorkerComposition workers;
        private final BestieKnowledgeService.Pin knowledgePin;
        private final KnowledgePolicy policy;
        private final AtomicInteger clients = new AtomicInteger();
        private final ClientBoundaryReached boundary = new ClientBoundaryReached();
        private final ChatClient client = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertNotNull(budget);
                clients.incrementAndGet();
                // Stop after authoritative preflight, before any transcript, tool or model work.
                throw boundary;
            }
        };

        private Fixture() throws Exception {
            container = ConfiguringContainer.of()
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean.type()
                                            .getTypeName()
                                            .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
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
            handle = container.lookup(JsonMapper.class);
            mapper = handle.instance();
            configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{"maxIterations":2},"tools":{"parallelReadonly":false},"storageHome":%s,
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                 "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(
                            mapper.toString(root.resolve("storage").toString())));
            final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                    "p",
                    BestieConfigurationFingerprint.digest(
                            mapper, configuration.provider().providers().getFirst()),
                    "m");
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "test",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            records = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
            final var knowledge = new BestieKnowledgeService(records);
            knowledgePin =
                    knowledge.pin("knowledge", "worker", "project", "", destination, Set.of(), 24000, Instant.now());
            adapter = testAdapter(knowledge, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.REVIEW);
            store = new FileSessionStore(configuration, mapper, Clock.systemUTC());
            final var taskSessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    new LearningSources(records, mapper),
                    store,
                    new ServiceAdmissionGate(root, new BestieJournal(root.resolve("knowledge")), mapper),
                    mapper,
                    Clock.systemUTC(),
                    (run, route) -> null,
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
            workers = new BestieWorkerComposition(
                    new SessionRuntimeFactory() {},
                    client,
                    configuration,
                    new ProviderManager(configuration, mapper),
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            root.resolve("scratch").toString()))),
                    List.of(new BashTool(null, null)),
                    mapper,
                    knowledge,
                    adapter,
                    taskSessions,
                    (provider, request, flavor, body) -> {
                        throw new AssertionError("No provider qualification/dispatch authorized");
                    });
            Files.createDirectories(root.resolve("task"));
            Files.createDirectories(root.resolve("workspace"));
            revision = records.revision();
        }

        private RunSpec spec(final String helper) {
            final var provider = configuration.provider().providers().getFirst();
            final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                 "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[],"denyWrite":[]},
                 "network":{"allowedDomains":[]},"helper":{"executable":%s},
                 "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                """.formatted(mapper.toString(helper)));
            final var pin = new WorkerSessionPin(
                    "p",
                    "m",
                    provider.baseUrl(),
                    BestieConfigurationFingerprint.digest(mapper, provider),
                    BestieConfigurationFingerprint.workerRuntimeDigest(mapper, configuration),
                    "pinned system",
                    "pinned agent",
                    root.resolve("task").toString(),
                    root.resolve("workspace").toString(),
                    sandbox,
                    List.of(),
                    List.of(),
                    List.of("bash"),
                    32000,
                    1024,
                    false);
            final var task = mapper.fromString(TaskDefinition.class, """
                {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m",
                 "restrictions":{"tools":["bash"],"integrations":[],"credentials":[]},
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxRequests":4,
                 "maxModelRoundsPerInvocation":2,"maxInputTokens":128000,"maxOutputTokens":4096,"maxToolCalls":4,
                 "maxResultBytes":65536,"maxArtifactBytes":65536}}
                """);
            return new RunSpec(
                    "review",
                    "v1",
                    "v1",
                    task,
                    Map.of(),
                    Map.of(
                            WorkerSessionPin.KEY,
                            mapper.toString(pin),
                            BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                            knowledgePin.id(),
                            BestieWorkerComposition.POLICY_PIN_KEY,
                            mapper.toString(policy)),
                    List.of(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
        }

        @Override
        public void close() {
            try {
                client.close();
                adapter.close();
            } finally {
                try {
                    handle.close();
                } finally {
                    container.close();
                }
            }
        }
    }
}
