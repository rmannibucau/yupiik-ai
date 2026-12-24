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
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePublicationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import jdk.jfr.Event;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real sandbox probes, counted synchronously by JFR rather than process polling or sleeps. */
class BestieControlRevalidationTest {
    @TempDir
    private Path root;

    @Test
    void ongoingAuthorityIsFreshButDoesNotLaunchProbes() throws Exception {
        try (final var fixture = new Fixture();
                final var recording = new Recording()) {
            recording.enable("jdk.ProcessStart");
            recording.enable(ProbeWindow.class);
            recording.start();
            final var admission = new ProbeWindow();
            admission.begin();
            final var admitted = fixture.authority.authorize(fixture.catalog.get(), "review", fixture.task, Map.of());
            admission.commit();
            final var spec = fixture.spec(admitted);
            fixture.authority.revalidate(spec);
            fixture.authority.revalidate(spec);
            final var qualification = new ProbeWindow();
            qualification.begin();
            fixture.workers.qualify(spec);
            qualification.commit();
            assertEquals(0, fixture.secretReads.get());

            final var original = fixture.settings.get();
            fixture.settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                    original.taskRoot(),
                    original.projects(),
                    original.agents(),
                    original.executionPolicies(),
                    "changed",
                    original.knowledgePolicy(),
                    original.conflicts()));
            assertThrows(IllegalArgumentException.class, () -> fixture.authority.revalidate(spec));
            fixture.settings.set(original);
            fixture.references.set(Map.of());
            assertThrows(SecurityException.class, () -> fixture.authority.revalidate(spec));
            fixture.references.set(Map.of("publisher", fixture.reference));
            fixture.authority.revalidate(spec);

            for (final var field : List.of("providerDigest", "configurationDigest", "tools")) {
                final var pins = new HashMap<>(admitted.content());
                @SuppressWarnings("unchecked")
                final var pin =
                        (Map<String, Object>) fixture.mapper.fromString(Object.class, pins.get(WorkerSessionPin.KEY));
                pin.put(field, "tools".equals(field) ? List.of("read") : "changed");
                pins.put(WorkerSessionPin.KEY, fixture.mapper.toString(pin));
                assertThrows(
                        RuntimeException.class,
                        () -> fixture.authority.revalidate(fixture.spec(
                                new AdmissionAuthority.Pin(admitted.bindings(), pins, admitted.claims()))));
            }
            fixture.catalog.set(new CoordinatorModels.Catalog("unrelated-edit", Map.of(), Map.of()));
            fixture.authority.revalidate(spec);
            final var selected =
                    fixture.knowledge.loadPin(admitted.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
            fixture.knowledge.forget(
                    "forget",
                    fixture.records.revision(),
                    selected.documents().getFirst().id());
            assertThrows(RuntimeException.class, () -> fixture.authority.revalidate(spec));
            assertOnlyQualificationProbes(recording);
            assertEquals(0, fixture.secretReads.get());
        }
    }

    @Test
    void staleSourceStillBlocksRequiredKnowledgeWithoutRefreshingThePin() throws Exception {
        try (final var fixture = new Fixture()) {
            final var policy = fixture.settings.get().knowledgePolicy();
            final var source = new LearningSources(fixture.records, fixture.mapper)
                    .registerRealSession(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            new LearningSources.Setup("fixture-root", "1", policy, true, false),
                            root,
                            "fixture-session",
                            "project",
                            LearningSources.Purpose.FOREGROUND,
                            new LearningSources.Exposure(List.of(), List.of(), "fixture-session", "turn", true));
            final var original = fixture.knowledge.current().values().iterator().next();
            final var supported = new BestieKnowledgeService.Document(
                    original.id(),
                    original.kind(),
                    original.body(),
                    original.scope(),
                    original.applicability(),
                    original.policy(),
                    original.qualification(),
                    false,
                    BestieKnowledgeService.State.ACTIVE,
                    original.evidence(),
                    Map.of(source + "/record/fragment", "original-context"),
                    "fixture-support");
            KnowledgePublicationTestSupport.publish(
                    fixture.records,
                    "supported-fixture",
                    "supported-fixture",
                    new BestieKnowledgeService.Publication("supported-fixture", List.of(supported)),
                    Set.of());
            final var json = fixture.mapper.toString(fixture.task);
            final var task = fixture.mapper.fromString(
                    TaskDefinition.class,
                    json.substring(0, json.length() - 1)
                            + ",\"knowledge\":{\"references\":[{\"kind\":\"memory\",\"id\":\"" + supported.id()
                            + "\",\"required\":true}]}}");
            final var admitted = fixture.authority.authorize(fixture.catalog.get(), "review", task, Map.of());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    "v1",
                    "v1",
                    task,
                    Map.of(),
                    admitted.content(),
                    admitted.claims(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
            final var retained =
                    fixture.knowledge.loadPin(admitted.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
            fixture.authority.revalidate(spec);
            fixture.knowledge.invalidateContext(source, Map.of());
            assertEquals(
                    BestieKnowledgeService.State.CONTEXT_STALE,
                    fixture.knowledge.current().get(supported.id()).state());
            assertThrows(IllegalArgumentException.class, () -> fixture.authority.revalidate(spec));
            assertEquals(retained, fixture.knowledge.loadPin(retained.id()));
            assertEquals(0, fixture.secretReads.get());
        }
    }

    @Test
    void unavailableBackendRefusesAdmissionRuntimeOpenAndActualLaunch() throws Exception {
        try (final var fixture = new Fixture()) {
            final var admitted = fixture.authority.authorize(fixture.catalog.get(), "review", fixture.task, Map.of());
            final var original = fixture.settings.get();
            final var policy = original.executionPolicies().get("commands");
            final var missing = fixture.mapper.fromString(
                    SandboxConfiguration.class,
                    fixture.mapper
                            .toString(policy.sandbox())
                            .replace(
                                    "\"executable\":\"\"",
                                    "\"executable\":\"" + root.resolve("missing-helper") + "\""));
            assertNotEquals(policy.sandbox(), missing);
            fixture.settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                    original.taskRoot(),
                    original.projects(),
                    original.agents(),
                    Map.of(
                            "commands",
                            new BestieAdmissionAuthority.ExecutionPolicy(
                                    missing, List.of(), Set.of("bash"), false, Set.of("publisher"))),
                    original.systemPrompt(),
                    original.knowledgePolicy(),
                    original.conflicts()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.authority.authorize(fixture.catalog.get(), "review", fixture.task, Map.of()));

            // Construct a matching retained specification to isolate backend failure from stale policy failure.
            final var pins = new HashMap<>(admitted.content());
            @SuppressWarnings("unchecked")
            final var pin =
                    (Map<String, Object>) fixture.mapper.fromString(Object.class, pins.get(WorkerSessionPin.KEY));
            pin.put("sandbox", missing);
            pins.put(WorkerSessionPin.KEY, fixture.mapper.toString(pin));
            final var spec = fixture.spec(new AdmissionAuthority.Pin(admitted.bindings(), pins, admitted.claims()));
            fixture.authority.revalidate(spec);
            assertThrows(IllegalArgumentException.class, () -> fixture.workers.qualify(spec));
            final var sessionPin = fixture.mapper.fromString(WorkerSessionPin.class, pins.get(WorkerSessionPin.KEY));
            final var access = fixture.adapter.bind(
                    fixture.knowledge.loadPin(pins.get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY)),
                    Path.of(sessionPin.workspace()),
                    "test",
                    "turn",
                    original.knowledgePolicy(),
                    null);
            final var factory = new BestieWorkerSessionFactory(
                    fixture.sessions,
                    fixture.client,
                    fixture.configuration,
                    fixture.providers,
                    fixture.scratch,
                    List.of(new BashTool(fixture.emitter, null)),
                    fixture.mapper,
                    access,
                    fixture.qualification,
                    fixture.credentials);
            final var socket = root.resolve("control.sock");
            try (final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                server.bind(UnixDomainSocketAddress.of(socket));
                // No registration or heartbeat is needed: open must reject before constructing a runtime.
                try (final var control = new WorkerControl(
                                fixture.mapper,
                                new WorkerProtocol.Launch(
                                        1, socket.toString(), "ticket", "boot", "run", "attempt", 1, 0),
                                Clock.systemUTC());
                        final var peer = server.accept()) {
                    assertTrue(peer.isConnected());
                    assertTrue(assertThrows(
                                    IllegalArgumentException.class,
                                    () -> factory.openTask(spec, control, fixture.taskSessions))
                            .getMessage()
                            .contains("Linux command backend"));
                }
            }
            final var workspace = Path.of(sessionPin.workspace());
            final var taskPolicy = new TaskSandboxPolicy(
                    "actual-launch",
                    fixture.configuration.mode(),
                    Path.of(sessionPin.taskDirectory()),
                    workspace,
                    fixture.scratch.createScope(),
                    Set.of("bash"),
                    List.of(),
                    List.of(),
                    false);
            final var permissions = new PermissionService(fixture.configuration, workspace);
            try (final var sandbox = new SessionSandbox(missing, permissions, taskPolicy)) {
                assertThrows(
                        IOException.class,
                        () -> sandbox.launch(new ProcessBuilder("/bin/true").directory(workspace.toFile())));
            }
            assertEquals(0, fixture.secretReads.get());
        }
    }

    private static final class ProbeWindow extends Event {}

    private void assertOnlyQualificationProbes(final Recording recording) throws Exception {
        final var file = root.resolve("probes.jfr");
        recording.dump(file);
        final var events = RecordingFile.readAllEvents(file);
        final var windows = events.stream()
                .filter(event ->
                        ProbeWindow.class.getName().equals(event.getEventType().getName()))
                .toList();
        assertEquals(2, windows.size());
        final var probes = events.stream()
                .filter(event -> "jdk.ProcessStart".equals(event.getEventType().getName()))
                .filter(event -> event.getString("command").contains(root.resolve("scratch") + "/"))
                .filter(event -> event.getString("command").contains("/bin/true"))
                .toList();
        assertEquals(2, probes.size(), "ongoing checks must not launch health probes");
        for (final var window : windows) {
            assertEquals(
                    1,
                    probes.stream()
                            .filter(probe -> !probe.getStartTime().isBefore(window.getStartTime())
                                    && !probe.getStartTime().isAfter(window.getEndTime()))
                            .count(),
                    "admission and full qualification must each launch one probe");
        }
    }

    private final class Fixture implements AutoCloseable {
        private final RuntimeContainer container;
        private final JsonMapper mapper;
        private final CodingAgentConfiguration configuration;
        private final ProviderManager providers;
        private final BestieKnowledgeService knowledge;
        private final KnowledgeRecords records;
        private final BestieKnowledgeAdapter adapter;
        private final BestieWorkerComposition workers;
        private final BestieAdmissionAuthority authority;
        private final TaskDefinition task;
        private final BestieTaskSessions taskSessions;
        private final BestieScratch scratch;
        private final ChatClient client = new ChatClient() {};
        private final SubagentDeliveryBus delivery = new SubagentDeliveryBus();
        private final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                // No application listeners or provider transport.
            }
        });
        private final AtomicInteger secretReads = new AtomicInteger();
        private final AtomicReference<CoordinatorModels.Catalog> catalog = new AtomicReference<>();
        private final AtomicReference<BestieAdmissionAuthority.TrustedConfiguration> settings = new AtomicReference<>();
        private final BestieWorkerCredentials.Reference reference = new BestieWorkerCredentials.Reference(
                "r1", "bestie.workerSecrets.publisher", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        private final AtomicReference<Map<String, BestieWorkerCredentials.Reference>> references =
                new AtomicReference<>(Map.of("publisher", reference));
        private final BestieWorkerCredentials credentials;
        private final SessionRuntimeFactory sessions;
        private final WorkerRouteQualification qualification = (provider, request, flavor, body) -> {
            throw new AssertionError("No model dispatch authorized by this test");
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
                                    || bean.type() == EventSender.class
                                    || bean instanceof ProvidedInstanceBean<?>;
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            return (runtime, listener) -> false;
                        }
                    })
                    .start();
            try (final var handle = container.lookup(JsonMapper.class)) {
                mapper = handle.instance();
            }
            configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{"maxIterations":2},"pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{},"httpClient":{},
                 "tools":{"parallelReadonly":false},"storageHome":"%s",
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                 "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(root.resolve("storage")));
            providers = new ProviderManager(configuration, mapper);
            final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                    "p",
                    BestieConfigurationFingerprint.digest(
                            mapper, providers.providers().getFirst()),
                    "m");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "runtime",
                    "1",
                    List.of(destination),
                    false,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            records = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
            knowledge = new BestieKnowledgeService(records);
            knowledge.importMarkdown(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    new BestieKnowledgeService.TrustedImport(
                            "human",
                            "source",
                            BestieKnowledgeService.Kind.MEMORY,
                            "project",
                            "Inspect tests.",
                            "Review workspace."),
                    policy,
                    destination,
                    Instant.now());
            adapter = testAdapter(knowledge, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.OFF);
            final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                 "filesystem":{"allowRead":["/"],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                 "network":{"allowedDomains":[]},"helper":{"executable":""},
                 "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                """);
            Files.createDirectories(root.resolve("tasks"));
            Files.createDirectories(root.resolve("project"));
            settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                    root.resolve("tasks"),
                    Map.of("project", root.resolve("project")),
                    Map.of("reviewer", new AgentConfiguration("reviewer", "Pinned agent.", List.of("bash"))),
                    Map.of(
                            "commands",
                            new BestieAdmissionAuthority.ExecutionPolicy(
                                    sandbox, List.of(), Set.of("bash"), false, Set.of("publisher"))),
                    "Pinned system.",
                    policy,
                    Set.of()));
            task = mapper.fromString(TaskDefinition.class, """
                {"name":"Review","agent":"reviewer","project":"project","prompt":"Inspect tests.",
                 "executionPolicy":"commands","mode":"BUILD","modelRef":"$p/m",
                 "restrictions":{"tools":["bash"],"integrations":[],"credentials":["publisher"]},
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                   "maxRequests":4,"maxInputTokens":128000,"maxOutputTokens":4096,"maxToolCalls":4,
                   "maxResultBytes":65536,"maxArtifactBytes":65536}}
                """);
            catalog.set(new CoordinatorModels.Catalog(
                    "v1", Map.of("review", new CoordinatorModels.Task("v1", task)), Map.of()));
            credentials = new BestieWorkerCredentials(
                    references::get,
                    () -> settings.get().executionPolicies().entrySet().stream()
                            .collect(java.util.stream.Collectors.toMap(
                                    Map.Entry::getKey, entry -> entry.getValue().credentials())),
                    key -> {
                        secretReads.incrementAndGet();
                        return Optional.of("never-resolve-during-qualification");
                    },
                    value -> {},
                    () -> {
                        throw new AssertionError("Unexpected vault access");
                    },
                    mapper);
            sessions = new SessionRuntimeFactory(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    delivery,
                    null,
                    null,
                    null,
                    configuration,
                    null,
                    new InMemorySessionStore(Clock.systemUTC()),
                    null,
                    null,
                    providers,
                    null,
                    null,
                    null,
                    null,
                    mapper,
                    emitter,
                    Clock.systemUTC(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            scratch = new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                    root.resolve("scratch").toString())));
            taskSessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    new LearningSources(records, mapper),
                    new FileSessionStore(configuration, mapper, Clock.systemUTC()),
                    new ServiceAdmissionGate(root, new BestieJournal(root.resolve("knowledge")), mapper),
                    mapper,
                    Clock.systemUTC(),
                    (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
            workers = new BestieWorkerComposition(
                    sessions,
                    client,
                    configuration,
                    providers,
                    scratch,
                    List.of(new BashTool(emitter, null)),
                    mapper,
                    knowledge,
                    adapter,
                    taskSessions,
                    qualification,
                    credentials);
            authority = new BestieAdmissionAuthority(
                    catalog::get,
                    settings::get,
                    configuration,
                    providers,
                    knowledge,
                    workers,
                    mapper,
                    Clock.systemUTC(),
                    credentials);
        }

        private CoordinatorModels.RunSpec spec(final AdmissionAuthority.Pin pin) {
            return new CoordinatorModels.RunSpec(
                    "review",
                    "v1",
                    "v1",
                    task,
                    Map.of(),
                    pin.content(),
                    pin.claims(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
        }

        @Override
        public void close() {
            delivery.close();
            client.close();
            adapter.close();
            container.close();
        }
    }
}
