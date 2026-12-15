/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.connection;

import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.CONTRACT;
import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Route.QUALIFIED_STATUS_V1;
import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Route.UNQUALIFIED;
import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.admit;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Binding;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Name;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.OwnerPolicy;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Selection;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedHttpsInvocationTest {
    private static final Name HEALTH = new Name("monitor", "health");
    private static final Name READY = new Name("monitor", "ready");
    private static final URI TARGET = URI.create("https://localhost:1/owner-health");
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final NamedHttpsReads.Operation OPERATION = new NamedHttpsReads.Operation(TARGET, TIMEOUT, 1);
    private static final OwnerPolicy OWNER = new OwnerPolicy("owner-1", Map.of(HEALTH, OPERATION, READY, OPERATION));
    private static final Selection SELECTED = select(HEALTH);
    private static final Binding BINDING = new Binding("run", "attempt", 1, "process", "session");

    @Test
    void durableSlotSurvivesContentPurgeAndRecoveryWithNoOutcome(@TempDir final Path temporary) throws Exception {
        final var directory = temporary.toRealPath().resolve("evidence");
        final var journal = new BestieJournal(directory);
        final var grant =
                admit("run", SELECTED, OWNER, QUALIFIED_STATUS_V1).grants().get(HEALTH);
        final var otherBinding = new Binding("run", "attempt", 1, "other-process", "other-session");
        final var start = new CountDownLatch(1);
        try (final var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            final var one = threads.submit(() -> {
                assertTrue(start.await(5, SECONDS));
                return new ManagedHttpsEvidence(journal).begin(BINDING, grant).isPresent();
            });
            final var two = threads.submit(() -> {
                assertTrue(start.await(5, SECONDS));
                return new ManagedHttpsEvidence(new BestieJournal(directory))
                        .begin(otherBinding, grant)
                        .isPresent();
            });
            start.countDown();
            assertTrue(one.get(5, SECONDS) ^ two.get(5, SECONDS));
        }
        final var snapshot = journal.snapshot();
        assertEquals(1, snapshot.entries().size());
        assertTrue(journal.readEntries(ManagedHttpsEvidence.OBSERVED).isEmpty());
        journal.purge(
                "synthetic-purge",
                snapshot.revision(),
                Set.copyOf(snapshot.entries().getFirst().digests()));
        journal.checkpoint();

        final var recoveredJournal = new BestieJournal(directory);
        final var recovered = new ManagedHttpsEvidence(recoveredJournal);
        assertTrue(recoveredJournal.readEntries(ManagedHttpsEvidence.PENDING).isEmpty());
        assertTrue(recovered.hasUnresolvedDrainage("run", "attempt", 1));
        assertFalse(recovered.hasUnresolvedDrainage("run", "attempt", 2));
        assertTrue(recovered.begin(otherBinding, grant).isEmpty());
    }

    @Test
    void omissionGrantsNothingAndExplicitRequestsRequireVersionOwnerAndRoute() {
        assertTrue(admit("run", null, OWNER, QUALIFIED_STATUS_V1).grants().isEmpty());
        assertTrue(admit("run", select(), null, null).grants().isEmpty());
        assertThrows(
                IllegalArgumentException.class, () -> new Selection("bestie.managed-https.status.v2", Set.of(HEALTH)));
        assertThrows(IllegalArgumentException.class, () -> new Selection(null, Set.of(HEALTH)));
        assertThrows(IllegalArgumentException.class, () -> admit("run", SELECTED, OWNER, UNQUALIFIED));
        assertThrows(IllegalArgumentException.class, () -> admit("run", SELECTED, OWNER, null));
        assertThrows(IllegalArgumentException.class, () -> admit("run", SELECTED, null, QUALIFIED_STATUS_V1));
        assertThrows(
                IllegalArgumentException.class,
                () -> admit(
                        "run",
                        select(HEALTH, READY),
                        new OwnerPolicy("owner-1", Map.of(HEALTH, OPERATION)),
                        QUALIFIED_STATUS_V1));
    }

    @Test
    void grantsAreImmutableMetadataAndChildrenRetainOnlyExactParentPins() {
        final var operations = new HashMap<>(OWNER.operations());
        final var owner = new OwnerPolicy("owner-1", operations);
        final var names = new HashSet<>(Set.of(HEALTH, READY));
        final var task = new Selection(CONTRACT, names);
        operations.clear();
        names.clear();

        final var parent = admit("run", task, owner, QUALIFIED_STATUS_V1);
        final var child = parent.narrow(SELECTED);
        final var grant = parent.grants().get(HEALTH);
        assertEquals(Set.of(HEALTH, READY), parent.grants().keySet());
        assertEquals(Map.of(HEALTH, grant), child.grants());
        assertEquals(CONTRACT, grant.contract());
        assertEquals("owner-1", grant.ownerRevision());
        assertTrue(grant.fingerprint().matches("[0-9a-f]{64}"));
        assertFalse(grant.toString().contains(TARGET.toASCIIString()));
        assertEquals(
                grant,
                admit("run", SELECTED, OWNER, QUALIFIED_STATUS_V1).grants().get(HEALTH));
        assertThrows(UnsupportedOperationException.class, () -> child.grants().clear());
        assertThrows(IllegalArgumentException.class, () -> child.narrow(select(READY)));
        assertThrows(IllegalArgumentException.class, () -> child.narrow(null).narrow(SELECTED));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ManagedHttpsInvocation(child, new Binding("other-run", "attempt", 1, "process", "session")));
    }

    @Test
    void refusesWrongInvocationOrNameAndMissingStaleOrChangedPolicy() {
        final var scope = admit("run", SELECTED, OWNER, QUALIFIED_STATUS_V1);
        try (final var invocation = new ManagedHttpsInvocation(scope, BINDING)) {
            for (final var other : new Binding[] {
                null,
                new Binding("other-run", "attempt", 1, "process", "session"),
                new Binding("run", "other-attempt", 1, "process", "session"),
                new Binding("run", "attempt", 2, "process", "session"),
                new Binding("run", "attempt", 1, "other-process", "session"),
                new Binding("run", "attempt", 1, "process", "other-session")
            }) {
                assertTrue(invocation
                        .dispatch(other, OWNER, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
            }
            for (final var current : new OwnerPolicy[] {
                null,
                new OwnerPolicy("owner-1", Map.of()),
                new OwnerPolicy("owner-2", OWNER.operations()),
                changed(new NamedHttpsReads.Operation(URI.create("https://localhost:1/elsewhere"), TIMEOUT, 1)),
                changed(new NamedHttpsReads.Operation(TARGET, TIMEOUT.plusNanos(1), 1)),
                changed(new NamedHttpsReads.Operation(TARGET, TIMEOUT, 0))
            }) {
                assertTrue(invocation
                        .dispatch(BINDING, current, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
            }
            assertTrue(invocation
                    .dispatch(BINDING, OWNER, UNQUALIFIED, "monitor", "health")
                    .isEmpty());
            assertTrue(invocation
                    .dispatch(BINDING, OWNER, QUALIFIED_STATUS_V1, "monitor", "ready")
                    .isEmpty());
            assertTrue(invocation
                    .dispatch(BINDING, OWNER, QUALIFIED_STATUS_V1, "other", "health")
                    .isEmpty());
            assertTrue(invocation
                    .dispatch(BINDING, OWNER, QUALIFIED_STATUS_V1, "monitor", "health?x=y")
                    .isEmpty());
            assertTrue(invocation
                    .dispatch(BINDING, OWNER, QUALIFIED_STATUS_V1, null, "health")
                    .isEmpty());
        }
    }

    private static Selection select(final Name... operations) {
        return new Selection(CONTRACT, Set.of(operations));
    }

    private static OwnerPolicy changed(final NamedHttpsReads.Operation operation) {
        return new OwnerPolicy("owner-1", Map.of(HEALTH, operation));
    }
}
