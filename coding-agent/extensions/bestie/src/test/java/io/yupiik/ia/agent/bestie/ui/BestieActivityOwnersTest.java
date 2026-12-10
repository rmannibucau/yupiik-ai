/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.bestie.worker.WorkerObservations;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BestieActivityOwnersTest {
    @Test
    void pinnedWorkerMetadataAndHeartbeatStayTimestampedAcrossStageUpdatesAndLateGenerations() {
        final var clock = new MutableClock();
        final var owners = new BestieActivityOwners(clock);
        owners.workerOwner(new BestieActivityOwners.WorkerOwner(
                "run",
                "worker",
                2,
                1,
                clock.instant(),
                clock.instant().minusSeconds(31),
                RunStatus.RUNNING,
                false,
                "p",
                "m",
                32000,
                1024,
                4,
                "read"));
        owners.run(new BestieObservation.RunChanged(
                BestieEvents.id("run"), "task", "worker", 2, 1, RunStatus.RUNNING, RunStatus.WAITING, true));
        final var row = records(owners.snapshot()).getFirst();
        assertEquals("p", row.get("provider"));
        assertEquals(32000, row.get("contextTokenLimit"));
        assertEquals("waiting", row.get("stage"));
        assertEquals("stale", row.get("heartbeatStatus"));
        assertEquals(clock.instant().minusSeconds(31).toString(), row.get("heartbeatAt"));
        final var revision = owners.snapshot().get("revision");
        owners.workerOwner(new BestieActivityOwners.WorkerOwner(
                "run",
                "worker",
                1,
                1,
                clock.instant(),
                clock.instant(),
                RunStatus.RUNNING,
                false,
                "other",
                "other",
                1,
                1,
                1,
                null));
        assertEquals(revision, owners.snapshot().get("revision"));
        assertEquals("waiting", records(owners.snapshot()).getFirst().get("stage"));
    }

    @Test
    void boundedOwnerEventsAgeWithoutInventingHeartbeatsReadinessOrTermination() {
        final var clock = new MutableClock();
        final var owners = new BestieActivityOwners(clock);
        assertEquals("unknown-owner-not-attached", owners.snapshot().get("foregroundStatus"));
        assertNull(map(owners.snapshot().get("service")).get("ready"));
        for (int index = 0; index <= BestieActivityOwners.LIMIT; index++) {
            owners.run(new BestieObservation.RunChanged(
                    "run-" + index, "task", "worker", 2, 1, null, RunStatus.RUNNING, true));
        }
        final var first = owners.snapshot();
        assertEquals(BestieActivityOwners.LIMIT, records(first).size());
        assertEquals(1L, first.get("evicted"));
        final var row = records(first).getFirst();
        assertEquals("last-recorded", row.get("quality"));
        assertEquals(true, row.get("cancelRequested"));
        assertNull(row.get("heartbeatAt"));
        assertEquals("unknown", row.get("status"));
        final var observed = row.get("observedAt");
        clock.now = clock.now.plusSeconds(30);
        final var stale = records(owners.snapshot()).getFirst();
        assertEquals("stale", stale.get("quality"));
        assertEquals(observed, stale.get("observedAt"));
        assertEquals(first.get("revision"), owners.snapshot().get("revision"));
        owners.foreground(() -> {
            throw new IllegalStateException("offline");
        });
        assertEquals("unavailable", owners.snapshot().get("foregroundStatus"));
        assertFalse(records(owners.snapshot()).isEmpty());
    }

    @Test
    void sessionClosureAndInstalledEnabledActiveAreNotCoordinatorReadiness() {
        final var owners = new BestieActivityOwners(new MutableClock());
        owners.worker(new WorkerObservations.Received(
                new WorkerObservations.Correlation("run", "worker", 1),
                "session",
                new WorkerObservations.Session("session", WorkerObservations.Kind.CLOSED)));
        assertEquals("closed", records(owners.snapshot()).getFirst().get("stage"));
        assertNull(map(owners.snapshot().get("service")).get("ready"));
        owners.observedService(new ServiceLifecycle.Inspection(
                true, "enabled", "active", new ServiceLifecycle.Health(false, true, "not probed")));
        final var service = map(owners.snapshot().get("service"));
        assertEquals(true, service.get("installed"));
        assertEquals("enabled", service.get("enabled"));
        assertEquals("active", service.get("active"));
        assertNull(service.get("ready"));
        owners.observedService(new ServiceLifecycle.Inspection(
                true, "disabled", "inactive", new ServiceLifecycle.Health(true, true, "owner-ready")));
        assertEquals(true, map(owners.snapshot().get("service")).get("ready"));
        owners.observedService(new ServiceLifecycle.Inspection(
                true, "enabled", "active", new ServiceLifecycle.Health(false, false, "owner-not-ready")));
        assertEquals(false, map(owners.snapshot().get("service")).get("ready"));
    }

    @Test
    void learnerWrapsExactlyOneExistingDispatchAndNeverStoresEvidenceOrClaimsPublication() throws Exception {
        final var owners = new BestieActivityOwners(new MutableClock());
        final var dispatches = new AtomicInteger();
        final var providerCalls = new AtomicInteger();
        final var request = new BestieLearningService.Request(
                "private-instructions",
                "private-evidence",
                "private-catalog",
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                        "policy",
                        "1",
                        List.of(new KnowledgePolicy.Destination("model", "route-fingerprint")),
                        true,
                        true,
                        Long.MAX_VALUE))),
                List.of(),
                new KnowledgePolicy.Destination("model", "route-fingerprint"),
                128,
                null,
                null,
                0);
        final var provider = owners.learner((input, dispatch) -> {
            providerCalls.incrementAndGet();
            assertEquals("preparing", records(owners.snapshot()).getFirst().get("stage"));
            dispatch.run();
            assertEquals(
                    "provider-admitted", records(owners.snapshot()).getFirst().get("stage"));
            return new BestieLearningService.ProviderResponse("private-response", 2, 3);
        });
        assertEquals(0, providerCalls.get());
        provider.extract(request, dispatches::incrementAndGet);
        assertEquals(1, dispatches.get());
        assertEquals(1, providerCalls.get());
        final var snapshot = owners.snapshot();
        assertEquals("response-returned", records(snapshot).getFirst().get("stage"));
        assertEquals(128, records(snapshot).getFirst().get("outputTokenLimit"));
        assertFalse(snapshot.toString().contains("private-"));
        assertNull(map(snapshot.get("service")).get("ready"));
        final var failing = owners.learner((input, dispatch) -> {
            throw new IOException("private-failure");
        });
        assertThrows(IOException.class, () -> failing.extract(request, () -> fail("No dispatch")));
        assertEquals(
                "failed-or-uncertain", records(owners.snapshot()).getFirst().get("stage"));
        assertFalse(owners.snapshot().toString().contains("private-"));
    }

    @Test
    void childRegistryIsRestrictedToAttachedAncestryAndDoesNotReadTaskOrResultText() {
        try (final var registry = new SubagentRegistry(null, null) {
            @Override
            public boolean enabled() {
                return true;
            }

            @Override
            public List<SubagentState> listAll(final String parent) {
                throw new AssertionError("Activity must not scan the registry");
            }
        }) {
            final var root = registry.start("root", "private-task").orElseThrow();
            final var foreign = registry.start("ordinary-yca", "foreign-task").orElseThrow();
            final var owners = new BestieActivityOwners(new MutableClock());
            owners.foreground(() -> List.of(Map.of("sessionId", "root")));
            owners.children(registry);
            owners.child(invocation(root));
            owners.child(invocation(foreign));
            final var children = (List<?>) owners.snapshot().get("children");
            assertEquals(1, children.size());
            assertEquals(root.id(), map(children.getFirst()).get("id"));
            assertEquals("running", map(children.getFirst()).get("stage"));
            assertFalse(children.toString().contains("private-task"));
            assertFalse(children.toString().contains(foreign.id()));
            root.cancel();
            owners.child(invocation(root));
            assertEquals(
                    true,
                    map(((List<?>) owners.snapshot().get("children")).getFirst())
                            .get("cancelRequested"));
            assertTrue(map(((List<?>) owners.snapshot().get("children")).getFirst())
                    .get("termination")
                    .toString()
                    .startsWith("unknown"));
        }
    }

    @Test
    void toolAndTurnHooksRejectForeignSessionsAndDoNotReadArgumentsOrOutput() {
        final var clock = new MutableClock();
        final var owners = new BestieActivityOwners(clock);
        owners.foreground(() -> List.of(Map.of("sessionId", "root")));
        owners.turn(new TurnObservation(
                "foreign", null, "turn", false, TurnObservation.Phase.STARTED, null, 0, clock.instant()));
        owners.tool(new AgentEvent.ToolStarted("read", "private-arguments", "foreign", Path.of("/fixture")));
        assertTrue(records(owners.snapshot()).isEmpty());
        owners.turn(new TurnObservation(
                "root", null, "turn", false, TurnObservation.Phase.STARTED, null, 0, clock.instant()));
        owners.tool(new AgentEvent.ToolStarted("read", "private-arguments", "root", Path.of("/fixture")));
        owners.tool(new AgentEvent.ToolFinished("read", "private-output", true, "root", Path.of("/fixture")));
        assertEquals(2, records(owners.snapshot()).size());
        assertFalse(owners.snapshot().toString().contains("private-"));
        assertTrue(records(owners.snapshot()).stream().anyMatch(row -> "turn".equals(row.get("turnId"))));
        assertTrue(records(owners.snapshot()).stream().anyMatch(row -> "read".equals(row.get("tool"))));
    }

    private static AgentEvent.SubagentInvocationChanged invocation(final SubagentRegistry.SubagentState child) {
        return new AgentEvent.SubagentInvocationChanged(
                child.isCancelled() ? "cancelled" : "running",
                child.invocation(),
                false,
                "private-summary",
                child.parentSessionId(),
                child.id(),
                "private-name",
                Path.of("/fixture"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> records(final Map<String, Object> value) {
        return (List<Map<String, Object>>) value.get("records");
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-29T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
