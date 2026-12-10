/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class SubagentInvocationHistoryTest {
    @TempDir
    Path home;

    @Test
    void roundTripsAuthoritativeMetadataInsteadOfPersistenceTime(final JsonMapper mapper) {
        final var identity = new Message.Identity("child-provider", "child-model", "reviewer");
        final var marker = new AgentEvent.SubagentInvocationChanged(
                "succeeded", 1, false, "done", "parent", "child", "Worker", home, 123L, identity);
        final var entry = SubagentInvocationHistory.entry(999, marker);
        final var restored = mapper.fromString(SessionEntry.class, mapper.toString(entry));
        assertEquals(List.of(marker), SubagentInvocationHistory.latest(List.of(restored)));
        final var configuration = mapper.fromString(
                CodingAgentConfiguration.class,
                mapper.toString(Map.of("storageHome", home.toString(), "workingDir", home.toString())));
        final var store = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        final var session = store.create();
        final var fileMarker = new AgentEvent.SubagentInvocationChanged(
                "succeeded", 1, false, "done", session, "child", "Worker", home, 123L, identity);
        store.append(session, SubagentInvocationHistory.entry(999, fileMarker));
        final var restarted = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        assertEquals(List.of(fileMarker), restarted.subagentInvocations(session));
        final var legacyPayload = new LinkedHashMap<>(entry.others());
        legacyPayload.remove("occurredAt");
        legacyPayload.remove("identity");
        final var legacy = SubagentInvocationHistory.latest(List.of(withPayload(entry, legacyPayload)))
                .getFirst();
        assertNull(legacy.occurredAt(), "entry.at is not lifecycle occurrence time");
        assertNull(legacy.identity());
    }

    @Test
    void legacyConstructorsNeverInventMetadata() {
        final var marker = event("parent", 1, "running");
        assertNull(marker.occurredAt());
        assertNull(marker.identity());
        for (final var completed : List.of(
                new AgentEvent.SubagentCompleted("done", true, "parent", "child", "Worker", home),
                new AgentEvent.SubagentCompleted("done", true, false, "parent", "child", "Worker", home),
                new AgentEvent.SubagentCompleted("done", true, false, "parent", "child", "Worker", "m", home))) {
            assertNull(completed.occurredAt());
            assertNull(completed.identity());
        }
    }

    @Test
    void explicitRuntimeEmissionPersistsButDisplayFieldsAloneDoNot() {
        final var clock = Clock.systemUTC();
        final var store = new InMemorySessionStore(clock);
        final var session = store.create();
        final var marker = event(session, 1, "budget_exhausted");
        try (final var container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public Stream<FusionBean<?>> beans() {
                        return Stream.of(
                                new ProvidedInstanceBean<>(DefaultScoped.class, SessionStore.class, () -> store),
                                new ProvidedInstanceBean<>(DefaultScoped.class, Clock.class, () -> clock));
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                || bean.type() == SubagentInvocationHistory.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) ->
                                listener.eventType() == SubagentInvocationHistory.Persistence.class;
                    }
                })
                .start()) {
            container.emit(marker);
            assertTrue(
                    store.subagentInvocations(session).isEmpty(),
                    "Display fields alone grant no persistence authority");
            SubagentInvocationHistory.emit(
                    container, marker, CanonicalKnowledgeAccess.Selection.legacy(), "runtime-child");
        }
        assertEquals(List.of(marker), store.subagentInvocations(session));
        assertTrue(store.load(session).isEmpty());
        assertEquals(0, store.count(session));
    }

    @Test
    void memoryHistorySurvivesCompactionWithoutProtocolLeakage() {
        verify(new InMemorySessionStore(Clock.systemUTC()));
    }

    @Test
    void fileHistorySurvivesRestartCompressionAndCompaction(final JsonMapper mapper) throws Exception {
        final var configuration = mapper.fromString(
                CodingAgentConfiguration.class,
                mapper.toString(Map.of("storageHome", home.toString(), "workingDir", home.toString())));
        final var store = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        final var id = verify(store);
        final var restarted = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        assertEquals(store.subagentInvocations(id), restarted.subagentInvocations(id));
        try (final var out = new GZIPOutputStream(Files.newOutputStream(Path.of(store.path(id) + ".gz")))) {
            Files.copy(store.path(id), out);
        }
        Files.delete(store.path(id));
        assertEquals(store.subagentInvocations(id), restarted.subagentInvocations(id));
        assertEquals(2, restarted.count(id));
        assertEquals("compacted", restarted.tail(id, 1).getFirst().content());
        restarted.replace(id, restarted.load(id));
        assertEquals(List.of(event(id, 2, "continuing")), restarted.subagentInvocations(id));
        assertEquals(2, restarted.count(id));
    }

    @Test
    void observerDoesNotCreateAmbientHistoryForIsolatedSessions() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        new SubagentInvocationHistory().onInvocation(event("evidence-only", 1, "running"), store, Clock.systemUTC());
        assertTrue(store.list().isEmpty());
    }

    @Test
    void rejectsMalformedWorkdirAndFractionalInvocation() {
        final var event = event("parent", 2, "continuing");
        final var valid = SubagentInvocationHistory.entry(1, event);
        final var payload = new LinkedHashMap<>(valid.others());
        payload.put("workdir", "relative");
        assertTrue(SubagentInvocationHistory.latest(List.of(withPayload(valid, payload)))
                .isEmpty());
        payload.put("workdir", home.resolve("a/../b").toString());
        assertTrue(SubagentInvocationHistory.latest(List.of(withPayload(valid, payload)))
                .isEmpty());
        payload.put("workdir", home.toString());
        payload.put("invocation", 1.5);
        assertTrue(SubagentInvocationHistory.latest(List.of(withPayload(valid, payload)))
                .isEmpty());
        payload.put("invocation", 2);
        payload.put("state", "unknown");
        assertTrue(SubagentInvocationHistory.latest(List.of(withPayload(valid, payload)))
                .isEmpty());
    }

    private String verify(final SessionStore store) {
        final var eventOnly = store.create();
        store.append(eventOnly, SubagentInvocationHistory.entry(1, event(eventOnly, 1, "running")));
        store.replace(eventOnly, store.load(eventOnly));
        assertEquals(List.of(event(eventOnly, 1, "running")), store.subagentInvocations(eventOnly));
        assertEquals(0, store.count(eventOnly));
        assertTrue(store.tail(eventOnly, 1).isEmpty());
        final var id = store.create();
        final var observer = new SubagentInvocationHistory();
        store.markProject(id, home.toString());
        store.append(id, SessionEntry.of(1, "user", "question", null, null));
        observer.onInvocation(event(id, 1, "budget_exhausted"), store, Clock.systemUTC());
        observer.onInvocation(event(id, 2, "continuing"), store, Clock.systemUTC());
        observer.onInvocation(event(id, 1, "failed"), store, Clock.systemUTC());
        assertEquals(List.of(event(id, 2, "continuing")), store.subagentInvocations(id));
        assertEquals(2, store.count(id));
        assertEquals("question", store.tail(id, 1).getFirst().content());
        assertEquals("question", store.summary(id));
        assertTrue(store.load(id).stream().noneMatch(message -> message.role() == null));
        store.replace(id, List.of(Message.user("compacted")));
        store.replace(id, store.load(id));
        assertEquals(List.of(event(id, 2, "continuing")), store.subagentInvocations(id));
        assertEquals(2, store.count(id));
        assertEquals(home.toString(), store.projectDirOf(id));
        return id;
    }

    private AgentEvent.SubagentInvocationChanged event(
            final String session, final long invocation, final String state) {
        return new AgentEvent.SubagentInvocationChanged(
                state, invocation, "budget_exhausted".equals(state), "summary", session, "child", "Worker", home);
    }

    private SessionEntry withPayload(final SessionEntry entry, final Map<String, Object> payload) {
        return new SessionEntry(entry.at(), null, null, null, null, null, entry.event(), payload);
    }
}
