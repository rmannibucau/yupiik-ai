/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskOutcomeValidator;
import io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.session.BeforeTurnEvent;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.TurnEvidenceEvent;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic completion transport, real AgentLoop and the coordinator's intent validator. No provider IO. */
class BestieTaskCheckpointTest {
    private static final Instant NOW = Instant.parse("2026-11-28T00:00:00Z");
    private static final String NEXT = "2026-11-28T00:01:00Z";
    private static final String EXPIRY = "2026-11-29T00:00:00Z";
    private static final long RESULT_CAP = 131072;
    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;

    @TempDir
    Path root;

    @BeforeEach
    void setup() {
        container = ConfiguringContainer.of()
                .register(new FusionModule() {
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
                })
                .start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
    }

    @AfterEach
    void close() {
        mapperHandle.close();
        container.close();
    }

    @Test
    void plainTaskOutcomeRemainsCompatible() {
        final var outcome = completed();
        final var decoded = decode(mapper.toString(outcome));
        assertEquals(outcome, decoded.outcome());
        assertEquals(Map.of(), decoded.checkpoints());
    }

    @Test
    void inlineCheckpointMatchesCoordinatorOwnershipAndWaitingContract() {
        final var decoded = decode(envelope(waiting("checkpoint_1"), Map.of("checkpoint_1", "resume from step 2")));
        assertEquals(Map.of("checkpoint_1", "resume from step 2"), decoded.checkpoints());
        assertEquals(NEXT, validate(decoded, 1).nextEligible());
        assertThrows(
                UnsupportedOperationException.class, () -> decoded.checkpoints().put("other", "text"));
        assertThrows(RuntimeException.class, () -> validate(decoded, 3));
    }

    @Test
    void entryAndAggregateLimitsAreUtf8BytesIncludingExactBoundary() {
        final var text = "\u00e9".repeat(32768);
        assertEquals(65536, text.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(
                text,
                decode(envelope(waiting("cp"), Map.of("cp", text)))
                        .checkpoints()
                        .get("cp"));
        assertThrows(RuntimeException.class, () -> decode(envelope(waiting("cp"), Map.of("cp", text + "x"))));
        assertThrows(RuntimeException.class, () -> decode(envelope(waiting("cp"), Map.of("cp", "x", "other", "y"))));
        assertThrows(RuntimeException.class, () -> decode(envelope(waiting("cp"), Map.of("cp", ""))));
    }

    @Test
    void escapedEnvelopeSharesResultCeilingAndRuntimeCheckpointCapacity() {
        final var answer = envelope(waiting("cp"), Map.of("cp", "\n\"\\".repeat(500)));
        final var bytes = answer.getBytes(StandardCharsets.UTF_8).length;
        assertNotNull(BestieTaskCompletion.decode(mapper, answer, bytes, Map.of()));
        assertThrows(RuntimeException.class, () -> BestieTaskCompletion.decode(mapper, answer, bytes - 1, Map.of()));
        assertThrows(
                RuntimeException.class,
                () -> BestieTaskCompletion.decode(mapper, answer, RESULT_CAP, Map.of("cp", "collision")));
        assertThrows(
                RuntimeException.class,
                () -> BestieTaskCompletion.decode(mapper, answer, RESULT_CAP, Map.of("other", "overflow")));
        assertEquals(
                Map.of("cp", "trusted runtime data"),
                BestieTaskCompletion.decode(
                                mapper,
                                mapper.toString(waiting("cp")),
                                RESULT_CAP,
                                Map.of("cp", "trusted runtime data"))
                        .checkpoints());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "../cp",
                "/tmp/cp",
                "a.b",
                "a/b",
                "a:b",
                "-cp",
                "",
                "cp space",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            })
    void invalidCoordinatorIdsAreRejected(final String id) {
        assertThrows(RuntimeException.class, () -> decode(envelope(waiting(id), Map.of(id, "data"))));
        assertThrows(RuntimeException.class, () -> BestieTaskCompletion.boundedCheckpoints(Map.of(id, "data")));
    }

    @Test
    void danglingAndUnreferencedCheckpointsAreRejected() {
        assertThrows(RuntimeException.class, () -> decode(envelope(waiting("missing"), Map.of("cp", "data"))));
        assertThrows(RuntimeException.class, () -> decode(mapper.toString(waiting("missing"))));
        assertThrows(RuntimeException.class, () -> decode(envelope(completed(), Map.of("cp", "hidden replay"))));
        assertThrows(RuntimeException.class, () -> decode(mapper.toString(waiting(null))));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "[]",
                "\"text\"",
                "{",
                "{\"outcome\":null,\"checkpoints\":{}}",
                "{\"outcome\":{},\"checkpoints\":null}",
                "{\"outcome\":{},\"checkpoints\":[]}",
                "{\"outcome\":{},\"checkpoints\":{\"cp\":42}}",
                "{\"outcome\":{},\"checkpoints\":{\"cp\":null}}",
                "{\"outcome\":{},\"checkpoints\":{\"cp\":{\"path\":\"/tmp/data\"}}}",
                "{\"outcome\":{},\"checkpoints\":{},\"terminationQualified\":true}"
            })
    void malformedEnvelopesAreRejected(final String json) {
        assertThrows(RuntimeException.class, () -> decode(json));
    }

    @Test
    void modelCannotReturnTrustedEvidenceOrAuthority() {
        assertThrows(
                RuntimeException.class,
                () -> decode(mapper.toString(new TaskOutcome(
                        TaskOutcome.Status.COMPLETED, "claim", List.of("artifact"), List.of(), null, null, null))));
        assertThrows(
                RuntimeException.class,
                () -> decode(mapper.toString(new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        "claim",
                        List.of(),
                        List.of(new TaskOutcome.Evidence("artifact", "trusted")),
                        null,
                        null,
                        null))));
        final var ordinary = mapper.toString(completed());
        assertThrows(RuntimeException.class, () -> decode("{\"effectsResolved\":true," + ordinary.substring(1)));
        assertThrows(RuntimeException.class, () -> decode("{\"trustedEvidence\":[]," + ordinary.substring(1)));
    }

    @Test
    void realLoopReturnsWaitingAndFreshInvocationResumesOnlyInlineData() throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
            {"storageHome":%s,"home":%s,"workingDir":%s,"mode":"BUILD",
             "agents":[{"name":"reviewer","prompt":"Review the task."}],
             "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},"llm":{"maxIterations":2},
             "memory":{},"todos":{},"tools":{},"httpClient":{},"optimize":{},"pruning":{},"compression":{},
             "sandbox":{"enabled":false,"helper":{"executable":""},"macOs":{"experimental":false},
               "environment":{"inherit":[],"set":{}},"unix":{"socketBridges":[]},
               "filesystem":{"allowRead":[],"allowWrite":[],"denyRead":[],"denyWrite":[]},
               "network":{"allowedDomains":[]}},
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
               "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
            """.formatted(
                        mapper.toString(root.resolve("storage").toString()),
                        mapper.toString(root.resolve("home").toString()),
                        mapper.toString(root.toString())));
        final var providers = new ProviderManager(configuration, mapper);
        final var calls = new AtomicInteger();
        final var closed = new AtomicInteger();
        final var traces = new ArrayList<Trace>();
        final var events = new ArrayList<>();
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                events.add(event);
                final String sessionId =
                        switch (event) {
                            case BeforeTurnEvent turn -> turn.sessionId();
                            case TurnEvidenceEvent turn -> turn.sessionId();
                            default -> null;
                        };
                traces.stream()
                        .filter(trace -> trace.session.equals(sessionId))
                        .findFirst()
                        .ifPresent(trace -> trace.observe(event));
            }
        });
        final var client = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                final var invocation = calls.getAndIncrement();
                final var user = request.messages().stream()
                        .filter(it -> "user".equals(it.role())
                                && it.content().toString().startsWith("Continue using data only:"))
                        .toList();
                assertEquals(1, user.size(), "Resume must not import previous evidence/history");
                final var prompt = user.getFirst().content().toString();
                assertEquals(invocation == 1, prompt.contains("resume from step 2"));
                return new Message(
                        "assistant",
                        invocation == 0
                                ? envelope(waiting("cp"), Map.of("cp", "resume from step 2"))
                                : mapper.toString(completed()),
                        null,
                        null,
                        null,
                        null);
            }
        };
        final var socket = root.resolve("control.sock");
        try (final var bus = new SubagentDeliveryBus();
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            final var serving = executor.submit(() -> {
                final var operations = new ArrayList<WorkerProtocol.Operation>();
                for (int invocation = 0; invocation < 2; invocation++) {
                    boolean registered = false;
                    try (final var channel = server.accept();
                            final var input = new DataInputStream(Channels.newInputStream(channel));
                            final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                        while (true) {
                            final WorkerProtocol.Request request;
                            try {
                                request = WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
                            } catch (final EOFException end) {
                                break;
                            }
                            assertEquals("attempt-" + invocation, request.attempt());
                            assertEquals(invocation + 1, request.generation());
                            operations.add(request.operation());
                            switch (request.operation()) {
                                case REGISTER -> {
                                    assertFalse(registered);
                                    registered = true;
                                }
                                case RESOURCES_CLOSED -> {
                                    assertTrue(registered);
                                    assertEquals("invocation-" + invocation, request.operationId());
                                    assertEquals(invocation + 1, closed.get());
                                }
                                default -> assertEquals(WorkerProtocol.Operation.HEARTBEAT, request.operation());
                            }
                            final var closure = request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED;
                            WorkerProtocol.write(
                                    mapper,
                                    new WorkerProtocol.Reply(
                                            1,
                                            true,
                                            closure ? "resources-closed" : "ok",
                                            request.revision() + 1,
                                            closure
                                                    ? null
                                                    : Instant.now()
                                                            .plusSeconds(10)
                                                            .toString(),
                                            null,
                                            Map.of(),
                                            null,
                                            null),
                                    output);
                        }
                    }
                }
                return List.copyOf(operations);
            });
            final var core = new SessionRuntimeFactory(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    bus,
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    null,
                    new InMemorySessionStore(Clock.systemUTC()),
                    new MemoryStore(configuration),
                    new AgentProvider(configuration),
                    providers,
                    new TodoPromptResolver(),
                    null,
                    null,
                    null,
                    mapper,
                    emitter,
                    Clock.systemUTC(),
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    executor,
                    null,
                    null,
                    null,
                    null,
                    null);
            final AgentWorkerRuntime.QualifiedSessionFactory sessions = (spec, control) -> {
                final var id = "invocation-" + traces.size();
                final var trace = new Trace(id);
                traces.add(trace);
                final var runtime = core.create(id, id, root, false);
                runtime.updateChatSettings(new ChatSettings("p", "m", null, null));
                return new AgentWorkerRuntime.Scope() {
                    @Override
                    public SessionRuntime runtime() {
                        return runtime;
                    }

                    @Override
                    public String sessionId() {
                        return id;
                    }

                    @Override
                    public String prompt(final Map<String, String> previous) {
                        return "Continue using data only: " + mapper.toString(previous);
                    }

                    @Override
                    public Map<String, String> checkpoints() {
                        return Map.of();
                    }

                    @Override
                    public void cancel() {
                        runtime.close();
                    }

                    @Override
                    public boolean terminationQualified() {
                        return closed.get() > traces.indexOf(trace);
                    }

                    @Override
                    public boolean effectsResolved() {
                        return false;
                    }

                    @Override
                    public void close() {
                        runtime.close();
                        closed.incrementAndGet();
                    }
                };
            };
            final var worker = new BestieTaskWorkerRuntime(sessions, mapper);
            final var task = mapper.fromString(TaskDefinition.class, """
                {"agent":"reviewer","prompt":"inspect","continuation":{"minDelay":"PT1M","maxInvocations":3},
                 "limits":{"maxResultBytes":131072}}
                """);
            final var spec = new RunSpec(
                    "task",
                    "revision",
                    "configuration",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    NOW.toString(),
                    null,
                    "agent-task",
                    null);
            Map<String, String> checkpoints = Map.of();
            for (int invocation = 0; invocation < 2; invocation++) {
                try (final var control = new WorkerControl(
                        mapper,
                        new WorkerProtocol.Launch(
                                1,
                                socket.toString(),
                                "credential",
                                "boot",
                                "run",
                                "attempt-" + invocation,
                                invocation + 1,
                                0),
                        Clock.systemUTC())) {
                    control.register();
                    final var previous = checkpoints;
                    final var completion =
                            assertDoesNotThrow(() -> worker.execute(spec, previous, control), events::toString);
                    assertEquals(
                            invocation == 0 ? TaskOutcome.Status.WAITING : TaskOutcome.Status.COMPLETED,
                            completion.outcome().status());
                    assertTrue(completion.terminationQualified());
                    assertFalse(completion.effectsResolved(), "Model output must not qualify runtime effects");
                    if (invocation == 0) {
                        assertEquals(
                                NEXT,
                                validate(new BestieTaskCompletion(completion.outcome(), completion.checkpoints()), 1)
                                        .nextEligible());
                    } else {
                        assertEquals(Map.of(), completion.checkpoints());
                    }
                    checkpoints = completion.checkpoints();
                }
            }
            assertEquals(2, calls.get());
            assertEquals(2, closed.get());
            for (final var trace : traces) {
                assertEquals(List.of("invocation"), trace.turns);
                assertEquals(
                        List.of("user", "assistant"),
                        trace.entries.stream().map(SessionEntry::role).toList());
            }
            assertEquals(
                    List.of(
                            WorkerProtocol.Operation.REGISTER,
                            WorkerProtocol.Operation.RESOURCES_CLOSED,
                            WorkerProtocol.Operation.REGISTER,
                            WorkerProtocol.Operation.RESOURCES_CLOSED),
                    serving.get(5, TimeUnit.SECONDS).stream()
                            .filter(operation -> operation != WorkerProtocol.Operation.HEARTBEAT)
                            .toList());
        }
    }

    private TaskOutcomeValidator.ValidatedOutcome validate(final BestieTaskCompletion completion, final long reserved) {
        final var blobs = new LinkedHashMap<String, TaskOutcomeValidator.Blob>();
        completion
                .checkpoints()
                .forEach((id, content) -> blobs.put(
                        id,
                        new TaskOutcomeValidator.Blob(
                                "run", "checkpoint", content.getBytes(StandardCharsets.UTF_8).length, 0, 0)));
        return new TaskOutcomeValidator()
                .validate(
                        completion.outcome(),
                        new TaskOutcomeValidator.Context(
                                "run",
                                true,
                                NOW,
                                Instant.parse(EXPIRY),
                                new TaskDefinition.Continuation(3L, "PT1M", "PT1M"),
                                reserved,
                                true,
                                mapper.toBytes(completion.outcome()).length,
                                RESULT_CAP,
                                blobs));
    }

    private BestieTaskCompletion decode(final String json) {
        return BestieTaskCompletion.decode(mapper, json, RESULT_CAP, Map.of());
    }

    private String envelope(final TaskOutcome outcome, final Map<String, String> checkpoints) {
        return mapper.toString(Map.of("outcome", outcome, "checkpoints", checkpoints));
    }

    private TaskOutcome waiting(final String checkpoint) {
        return new TaskOutcome(
                TaskOutcome.Status.WAITING,
                "step 1 done",
                List.of(),
                List.of(),
                checkpoint,
                "wait for next check",
                NEXT);
    }

    private TaskOutcome completed() {
        return new TaskOutcome(TaskOutcome.Status.COMPLETED, "done", List.of(), List.of(), null, null, null);
    }

    private static final class Trace implements SessionEvidence {
        private final String session;
        private final List<String> turns = new ArrayList<>();
        private final List<SessionEntry> entries = new ArrayList<>();
        private final TurnToolResources resources = new TurnToolResources();

        private Trace(final String session) {
            this.session = session;
        }

        private void observe(final Object event) {
            if (event instanceof BeforeTurnEvent turn) {
                assertEquals(session, turn.sessionId());
                assertEquals("invocation", turn.turnId());
                turns.add(turn.turnId());
            } else if (event instanceof TurnEvidenceEvent turn) {
                assertEquals(session, turn.sessionId());
                assertEquals("invocation", turn.turnId());
                turn.respond(this);
            }
        }

        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            assertEquals(this.session, session);
            return entry -> entries.add(SessionEvidence.protocolEntry(entry));
        }

        @Override
        public TurnToolResources toolResources() {
            return resources;
        }
    }
}
