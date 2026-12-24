/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.knowledge.*;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.agent.*;
import io.yupiik.ia.agent.core.agent.SubagentExecution;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.*;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.*;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieChildSessionsTest {
    @TempDir
    Path temporary;

    @Test
    void serviceIsNormallyDiscovered() {
        try (final var container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> listener.eventType() == SubagentSessionOpeningEvent.class;
                    }
                })
                .start()) {
            // The directly scoped service is discovered without a producer.
            assertTrue(container.getBeans().getBeans().containsKey(BestieChildSessions.class));
            assertTrue(new EventSender(container).hasListeners(SubagentSessionOpeningEvent.class));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "root-revoke",
                "child-revoke",
                "root-delete",
                "root-replace",
                "child-delete",
                "child-replace",
                "root-tracking-revoke",
                "child-tracking-revoke"
            })
    void realRunnerPersistsNestedAndParallelEvidenceWithoutExtractorOrIndependentRepetition(final String mutation)
            throws Exception {
        try (final var container = ConfiguringContainer.of()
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
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var root = temporary.toRealPath();
            final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "llm":{"maxIterations":2},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
                 "subagents":{"enabled":true,"maxConcurrent":4},"memory":{"mode":"AUTO"},"skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},"httpClient":{},
                 "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4,"contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(root, root));
            final var clock = Clock.systemUTC();
            final var providers = new ProviderManager(configuration, mapper);
            final var routes = new BestieForegroundRoutes(providers, mapper);
            final var settings = new ChatSettings("p", "m", null, null);
            final var destination = routes.destination(settings);
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "private-parent",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            final var journal = new BestieJournal(root.resolve("state/journal"));
            final var records = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var parent = store.create();
            final var tracking = mutation.contains("-tracking-");
            final var exposure = new LearningSources.Exposure(
                    List.of("selected-memory@1"), List.of("dependent-root"), parent, "human", false);
            final var parentSource = tracking
                    ? sources.registerForegroundTrace(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            store.dir(),
                            parent,
                            root.toString(),
                            LearningSources.Purpose.FOREGROUND,
                            policy,
                            exposure)
                    : sources.registerRealSession(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            new LearningSources.Setup("foreground", "setup-1", policy, true, false),
                            store.dir(),
                            parent,
                            root.toString(),
                            LearningSources.Purpose.FOREGROUND,
                            exposure);
            Files.writeString(
                    root.resolve("configuration.json"),
                    "{\"bestie\":{\"learning\":{\"enabled\":%s}}}".formatted(!tracking));
            final var childProfile = new BestieProductProfile(
                    root.resolve("ordinary"),
                    root.resolve("ordinary/configuration.json"),
                    root,
                    root.resolve("configuration.json"));
            final var hook = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    new BestieConfigurationService(
                            childProfile,
                            mapper,
                            new BestieRuntimeConfiguration(
                                    configuration.storageHome(), configuration.memory(), configuration.skills())),
                    childProfile,
                    new BestieExecutions());
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "root-pin",
                    root.toString(),
                    "",
                    destination,
                    Set.of(),
                    24000,
                    clock.instant());
            final var calls = new AtomicInteger();
            final var observed = new ConcurrentHashMap<String, SubagentSessionHook.Origin>();
            final var authorities = new ConcurrentHashMap<String, BestieChildSessions.ChildState>();
            final var emitter = BestieExecutionTestSupport.forwardTo(event -> {
                if (event instanceof SubagentSessionOpeningEvent opening) {
                    assertTrue(opening.qualified());
                    final var origin = opening.origin();
                    observed.put(origin.session(), origin);
                    final var authority =
                            authorities.get(origin.parentSession()).child(origin.session(), origin.turn());
                    authorities.put(origin.session(), authority);
                    opening.addHistory(hook.open(origin, authority));
                }
            });
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    calls.incrementAndGet();
                    return new Message("assistant", "same repeated claim", null, null, null, null);
                }
            };
            try (final var adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
                    final var deliveryBus = new SubagentDeliveryBus();
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var bound = adapter.bind(
                        pin,
                        root,
                        parent,
                        "human",
                        policy,
                        new BestieKnowledgeService.HumanInstruction("human", "same repeated claim", root.toString()));
                final var selection = BestieChildSessions.child(
                        bound,
                        parent,
                        "delegation",
                        bound::checkActive,
                        routes,
                        new ServiceAdmissionGate(root, journal, mapper));
                authorities.put(parent, selection);
                final var registry = new SubagentRegistry(configuration, providers);
                final var executions = new ToolExecutionService(configuration, emitter, List.of());
                final var runner = new SubagentRunner(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        deliveryBus,
                        List.of(),
                        client,
                        ToolRegistry.isolated(List.of()),
                        executions,
                        configuration,
                        null,
                        new MemoryStore(configuration),
                        emitter,
                        mapper,
                        null,
                        providers,
                        null,
                        new AgentProvider(configuration),
                        new TodoPromptResolver(),
                        null,
                        clock,
                        executor,
                        registry,
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        null,
                        null);
                final var first = registry.start(parent, "real first task").orElseThrow();
                final var sibling = registry.start(parent, "real sibling task").orElseThrow();
                final var context = context(parent, root, settings, selection, client, executions);
                runner.runAsync(first, null, null, null, context, () -> false);
                runner.runAsync(sibling, null, null, null, context, () -> false);
                first.awaitResult();
                sibling.awaitResult();
                assertTrue(first.result().success(), first.result().error());
                assertTrue(sibling.result().success(), sibling.result().error());
                final var firstOrigin = observed.get(first.childSessionId());
                final var nested = registry.start(first.childSessionId(), "real nested task")
                        .orElseThrow();
                runner.runAsync(
                        nested,
                        null,
                        null,
                        null,
                        context(
                                first.childSessionId(),
                                root,
                                settings,
                                authorities.get(firstOrigin.session()),
                                client,
                                executions),
                        () -> false);
                nested.awaitResult();
                assertTrue(nested.result().success(), nested.result().error());
                assertEquals(3, calls.get(), "Exactly one normal response per child; no extractor calls");
                final var children = sources.all().stream()
                        .filter(s -> s.purpose() == LearningSources.Purpose.SUBAGENT)
                        .toList();
                assertEquals(3, children.size());
                for (final var child : children) {
                    assertTrue(Files.isRegularFile(store.path(child.session())));
                    assertEquals(2, store.load(child.session()).size());
                    assertEquals(
                            "same repeated claim",
                            store.load(child.session()).getLast().content());
                    final var digest = LearningSources.recordDigest("assistant", "same repeated claim");
                    assertTrue(child.boundaries().containsKey(digest));
                    assertFalse(child.boundaries().get(digest).independentWitness());
                    assertTrue(child.boundaries().get(digest).catalogVersions().contains("selected-memory@1"));
                    assertTrue(
                            child.boundaries().get(digest).inheritedReferences().contains("dependent-root"));
                    assertTrue(child.policy().bindings().containsAll(policy.bindings()));
                    assertEquals(!tracking, child.eligible());
                    if (tracking) {
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> sources.currentSnapshot(
                                        child.id(), Instant.now().plusSeconds(5), Duration.ZERO));
                    } else {
                        final var snapshot = sources.currentSnapshot(
                                child.id(), Instant.now().plusSeconds(5), Duration.ZERO);
                        assertEquals(2, snapshot.records().size());
                        assertFalse(snapshot.records().getLast().exposure().independentWitness());
                    }
                }
                assertTrue(knowledge.current().isEmpty(), "Delegation cannot inherit protected human remembering");
                // Closing/cancellation must not make an observer reusable or resurrect deleted sessions.
                final var extraAccess = selection.child("extra-child", "extra-turn");
                assertThrows(
                        IllegalArgumentException.class,
                        () -> extraAccess.checkRoute(new ChatSettings("p", "other-model", null, null)));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> hook.open(
                                new SubagentSessionHook.Origin(
                                        parent,
                                        "extra-child",
                                        "extra-turn",
                                        root,
                                        new ChatSettings("p", "other-model", null, null),
                                        null),
                                extraAccess));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> hook.open(
                                new SubagentSessionHook.Origin(parent, "fake", "fake", root, settings, null),
                                extraAccess));
                final var extra =
                        new SubagentSessionHook.Origin(parent, "extra-child", "extra-turn", root, settings, null);
                final var history = hook.open(extra, extraAccess);
                final var durable = sources.all().getLast();
                store.delete(durable.session());
                assertThrows(
                        IllegalArgumentException.class,
                        () -> history.append(
                                SessionEntry.of(clock.millis(), "assistant", "late", null, null, null, null)));
                history.close();
                history.close();
                assertFalse(Files.exists(store.path(durable.session())));
                final var replacedAccess = selection.child("replaced-child", "replaced-turn");
                try (final var replaced = hook.open(
                        new SubagentSessionHook.Origin(parent, "replaced-child", "replaced-turn", root, settings, null),
                        replacedAccess)) {
                    final var own = sources.all().getLast();
                    replaced.append(SessionEntry.of(
                            clock.millis(),
                            "assistant",
                            "untrusted metadata",
                            null,
                            null,
                            null,
                            Map.of("independentWitness", true)));
                    assertFalse(sources.get(own.id())
                            .boundaries()
                            .containsKey(LearningSources.recordDigest("assistant", "untrusted metadata")));
                    if (!tracking) {
                        assertTrue(
                                sources.currentSnapshot(own.id(), Instant.now().plusSeconds(5), Duration.ZERO)
                                        .records()
                                        .isEmpty());
                    }
                    final var ownPath = store.path(own.session());
                    Files.move(ownPath, ownPath.resolveSibling("original.jsonl"));
                    Files.writeString(ownPath, "");
                    final var before = records.revision();
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> replaced.append(SessionEntry.of(
                                    clock.millis(), "assistant", "replacement must stay empty", null, null)));
                    assertThrows(IllegalArgumentException.class, replacedAccess::checkActive);
                    assertEquals(before, records.revision());
                    assertEquals(0, Files.size(ownPath));
                }
                final var liveFirst = authorities.get(firstOrigin.session()).child("live-first", "live-first-turn");
                final var liveNested =
                        authorities.get(nested.childSessionId()).child("live-nested", "live-nested-turn");
                final var liveSibling =
                        authorities.get(sibling.childSessionId()).child("live-sibling", "live-sibling-turn");
                try (final var firstHistory = hook.open(
                                new SubagentSessionHook.Origin(
                                        first.childSessionId(), "live-first", "live-first-turn", root, settings, null),
                                liveFirst);
                        final var nestedHistory = hook.open(
                                new SubagentSessionHook.Origin(
                                        nested.childSessionId(),
                                        "live-nested",
                                        "live-nested-turn",
                                        root,
                                        settings,
                                        null),
                                liveNested);
                        final var siblingHistory = hook.open(
                                new SubagentSessionHook.Origin(
                                        sibling.childSessionId(),
                                        "live-sibling",
                                        "live-sibling-turn",
                                        root,
                                        settings,
                                        null),
                                liveSibling)) {
                    final var target = mutation.startsWith("root")
                            ? sources.get(parentSource)
                            : children.stream()
                                    .filter(s -> store.load(s.session())
                                            .getFirst()
                                            .content()
                                            .equals("real first task"))
                                    .findFirst()
                                    .orElseThrow();
                    final var path = store.path(target.session());
                    final var late = SessionEntry.of(clock.millis(), "assistant", "must not append", null, null);
                    final var revision = records.revision();
                    if (mutation.endsWith("revoke")) {
                        sources.revoke(KnowledgeRecords.transaction(), revision, target.id());
                    } else {
                        // Keep the original inode alive so replacement cannot accidentally reuse its number.
                        Files.move(path, path.resolveSibling("retired.jsonl"));
                        if (mutation.endsWith("replace")) {
                            Files.writeString(path, "");
                        }
                    }
                    final var fencedRevision = records.revision();
                    assertThrows(IllegalArgumentException.class, () -> firstHistory.append(late));
                    assertThrows(IllegalArgumentException.class, () -> nestedHistory.append(late));
                    assertThrows(IllegalArgumentException.class, liveFirst::checkActive);
                    assertThrows(IllegalArgumentException.class, liveNested::checkActive);
                    assertEquals(fencedRevision, records.revision(), "No exposure commit after fencing");
                    if (mutation.startsWith("root")) {
                        assertThrows(IllegalArgumentException.class, () -> siblingHistory.append(late));
                        assertThrows(IllegalArgumentException.class, liveSibling::checkActive);
                    } else {
                        siblingHistory.append(
                                SessionEntry.of(clock.millis(), "assistant", "unaffected sibling", null, null));
                        liveSibling.checkActive();
                    }
                    if (mutation.endsWith("replace")) {
                        assertEquals(0, Files.size(path), "Never append to a replacement transcript");
                    } else if (mutation.endsWith("delete")) {
                        assertFalse(Files.exists(path), "Never resurrect a deleted transcript");
                    }
                }
                Files.writeString(
                        root.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":false}}}");
                if (!tracking || mutation.startsWith("root")) {
                    assertThrows(IllegalArgumentException.class, () -> hook.open(extra, extraAccess));
                }
                assertNotNull(sources.get(parentSource));
            }
        }
    }

    private ToolContext context(
            final String session,
            final Path root,
            final ChatSettings settings,
            final BestieChildSessions.ChildState selection,
            final ChatClient client,
            final ToolExecutionService executions) {
        final var usage = new UsageTracker(null, null, null, Clock.systemUTC());
        final var sandbox = new DisabledSandbox(root);
        final var context = new ToolContext(
                session,
                null,
                null,
                null,
                null,
                null,
                null,
                usage,
                null,
                () -> false,
                settings,
                null,
                root,
                sandbox,
                0,
                null,
                null,
                null,
                null,
                selection.access().turn(),
                null);
        return context.withSubagentExecution(new SubagentExecution(client, executions, usage, sandbox));
    }
}
