/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.session;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.shell.SubagentLifecycle;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Display-only history. Never writes protocol messages or creates ambient histories for isolated children. */
@ApplicationScoped
public class SubagentInvocationHistory {
    private static final String EVENT = "subagent-invocation-changed";
    /** Lets the owning session serialize result visibility and marker persistence with its teardown. */
    public static final class Publication {
        private final String sessionId;
        private final String turnId;
        private Consumer<Runnable> owner = Runnable::run;

        public Publication(final String sessionId, final String turnId) {
            this.sessionId = sessionId;
            this.turnId = turnId;
        }

        public String sessionId() {
            return sessionId;
        }

        public String turnId() {
            return turnId;
        }

        public void respond(final Consumer<Runnable> owner) {
            this.owner = Objects.requireNonNull(owner);
        }

        public void publish(final Runnable publication) {
            owner.accept(publication);
        }
    }

    /** Persistence authority travels explicitly from the executing turn, never in display JSON. */
    public static final class Persistence {
        private final AgentEvent.SubagentInvocationChanged event;
        private final String turnId;
        private final String childSession;
        private boolean handled;

        public Persistence(
                final AgentEvent.SubagentInvocationChanged event, final String turnId, final String childSession) {
            this.event = event;
            this.turnId = turnId;
            this.childSession = childSession;
        }

        public AgentEvent.SubagentInvocationChanged event() {
            return event;
        }

        public String turnId() {
            return turnId;
        }

        public String childSession() {
            return childSession;
        }

        public boolean handled() {
            return handled;
        }

        public void handled(final boolean value) {
            handled = value;
        }
    }

    public static void emit(
            final EventSender emitter,
            final AgentEvent.SubagentInvocationChanged event,
            final String turnId,
            final String childSession) {
        final var persistence = new Persistence(event, turnId, childSession);
        emitter.emit(persistence);
        emitter.emit(event);
    }

    public void onPersistence(
            @OnEvent @Order(1000) final Persistence persistence, final SessionStore store, final Clock clock) {
        if (!persistence.handled()) {
            onInvocation(persistence.event(), store, clock);
        }
    }

    public void onInvocation(
            final AgentEvent.SubagentInvocationChanged event, final SessionStore store, final Clock clock) {
        // Evidence/restricted sessions do not grant ambient persistence authority by emitting an event.
        // Only an already existing ambient parent history can receive display metadata.
        if (event.sessionId() != null
                && store.list().stream().anyMatch(session -> event.sessionId().equals(session.id()))) {
            store.append(event.sessionId(), entry(clock.millis(), event));
        }
    }

    /** Explicit map encoding avoids unsupported sealed-event polymorphic JSON serialization. */
    public static SessionEntry entry(final long at, final AgentEvent.SubagentInvocationChanged event) {
        final var payload = new LinkedHashMap<String, Object>();
        payload.put("state", event.state());
        payload.put("invocation", event.invocation());
        payload.put("resumable", event.resumable());
        payload.put("summary", event.summary());
        payload.put("sessionId", event.sessionId());
        payload.put("subagentId", event.subagentId());
        payload.put("subagentName", event.subagentName());
        payload.put("workdir", event.workdir().toString());
        payload.put("occurredAt", event.occurredAt());
        final var identity = event.identity();
        if (identity != null) {
            final var encodedIdentity = new LinkedHashMap<String, Object>();
            encodedIdentity.put("provider", identity.provider());
            encodedIdentity.put("model", identity.model());
            encodedIdentity.put("agent", identity.agent());
            payload.put("identity", encodedIdentity);
        }
        return new SessionEntry(at, null, null, null, null, null, EVENT, payload);
    }

    /** Latest advancing marker per child; malformed or unrelated entries are ignored. */
    public static List<AgentEvent.SubagentInvocationChanged> latest(final Iterable<SessionEntry> entries) {
        final var guard = new SubagentLifecycle();
        final var latest = new LinkedHashMap<List<String>, AgentEvent.SubagentInvocationChanged>();
        for (final var entry : entries) {
            final var event = decode(entry);
            if (event != null && guard.accept(event)) {
                latest.put(List.of(event.sessionId(), event.subagentId()), event);
            }
        }
        return List.copyOf(latest.values());
    }

    private static AgentEvent.SubagentInvocationChanged decode(final SessionEntry entry) {
        if (entry.role() != null || !EVENT.equals(entry.event()) || entry.others() == null) {
            return null;
        }
        final Map<String, Object> payload = entry.others();
        try {
            if (!(payload.get("invocation") instanceof Number invocation)
                    || !(payload.get("resumable") instanceof Boolean resumable)
                    || !(payload.get("sessionId") instanceof String session)
                    || session.isBlank()
                    || !(payload.get("subagentId") instanceof String child)
                    || child.isBlank()) {
                return null;
            }
            final var number = new BigDecimal(invocation.toString()).longValueExact();
            return new AgentEvent.SubagentInvocationChanged(
                    (String) payload.get("state"),
                    number,
                    resumable,
                    (String) payload.get("summary"),
                    session,
                    child,
                    (String) payload.get("subagentName"),
                    Path.of((String) payload.get("workdir")),
                    payload.get("occurredAt") instanceof Number occurredAt
                            ? new BigDecimal(occurredAt.toString()).longValueExact()
                            : null,
                    payload.get("identity") instanceof Map<?, ?> identity
                            ? new Message.Identity(
                                    (String) identity.get("provider"), (String) identity.get("model"), (String)
                                            identity.get("agent"))
                            : null);
        } catch (final RuntimeException invalid) {
            return null;
        }
    }
}
