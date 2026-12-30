/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestWebJsonMapper.class)
class WebInvocationHistoryTest {
    @Test
    void snapshotAndPaginationNoticeEventOnlyAppends(@TempDir final Path workdir, final JsonMapper mapper) {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var session = store.create();
        store.append(session, SessionEntry.of(1, "user", "question", null, null));
        final var manager = new WebSessionManager(
                null, null, null, null, null, store, null, null, mapper, null, null, null, null, null);
        final var factory =
                new SessionRuntimeFactory(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        new SubagentDeliveryBus(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        store,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        mapper,
                        null,
                        Clock.systemUTC(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null) {
                    @Override
                    public Path resolveWorkdir(final Path explicit, final String sessionId) {
                        return workdir;
                    }
                };
        final var rpc = new WebJsonRpc(
                store,
                null,
                manager,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new WebCommand.WebConf("localhost", 0, false, false, false, null, 100),
                factory);
        final var observer = new SubagentInvocationHistory();
        observer.onInvocation(
                new AgentEvent.SubagentInvocationChanged(
                        "budget_exhausted", 1, true, "partial", session, "child", "Worker", workdir),
                store,
                Clock.systemUTC());
        assertInvocation(manager.snapshotFor(session), 1, "budget_exhausted");
        assertInvocation(rpc.loadEarlier(session, 0).events(), 1, "budget_exhausted");
        observer.onInvocation(
                new AgentEvent.SubagentInvocationChanged(
                        "continuing", 2, false, null, session, "child", "Worker", workdir),
                store,
                Clock.systemUTC());
        assertEquals(1, store.count(session));
        assertInvocation(manager.snapshotFor(session), 2, "continuing");
        final var latest = rpc.loadEarlier(session, 0);
        assertInvocation(latest.events(), 2, "continuing");
        final var total = latest.events().size();
        final var earlier = rpc.loadEarlier(session, 1);
        assertEquals(latest.events().subList(0, total - 1), earlier.events());
        assertEquals(
                mapper.fromString(Object.class, mapper.toString(Map.of("events", earlier.events(), "loaded", total))),
                mapper.fromString(Object.class, mapper.toString(earlier)));
        assertEquals(
                mapper.fromString(Object.class, mapper.toString(Map.of("events", List.of(), "loaded", total))),
                mapper.fromString(Object.class, mapper.toString(rpc.loadEarlier(session, total))));
        observer.onInvocation(
                new AgentEvent.SubagentInvocationChanged(
                        "failed", 1, false, "late", session, "child", "Worker", workdir),
                store,
                Clock.systemUTC());
        assertInvocation(manager.replay(session, store.load(session)), 2, "continuing");
        assertEquals("question", store.tail(session, 1).getFirst().content());
    }

    private void assertInvocation(final List<WebEventDto> events, final long invocation, final String state) {
        final var lifecycle = events.stream()
                .filter(event -> "subagent-invocation-changed".equals(event.type()))
                .toList();
        assertEquals(1, lifecycle.size());
        assertEquals(invocation, ((Number) lifecycle.getFirst().data().get("invocation")).longValue());
        assertEquals(state, lifecycle.getFirst().data().get("state"));
        assertTrue(events.stream().noneMatch(event -> "subagent-completed".equals(event.type())));
    }
}
