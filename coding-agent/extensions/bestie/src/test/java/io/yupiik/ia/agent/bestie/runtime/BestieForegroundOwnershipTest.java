/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieForegroundOwnershipTest {
    @TempDir
    Path home;

    private ArtifactTestSupport support;

    @BeforeEach
    void openMapper() {
        support = new ArtifactTestSupport(home.resolve("mapper"));
    }

    @AfterEach
    void closeMapper() {
        support.close();
    }

    @Test
    void idleOwnerExcludesAnotherRuntimeButNotUnrelatedSessions() {
        final var ownership = ownership();
        try (final var first = ownership.attach("session-one");
                final var independent = ownership.attach("session-two")) {
            assertEquals(1, first.generation());
            assertThrows(IllegalStateException.class, () -> ownership().attach("session-one"));
            assertEquals(1, independent.generation());
            first.closeVerified((id, generation) -> true);
            independent.closeVerified((id, generation) -> true);
        }
        try (final var replacement = ownership().attach("session-one")) {
            assertEquals(2, replacement.generation());
        }
    }

    @Test
    void turnNeedsConfirmedResourceClosureAndCannotBeRunTwice() {
        final var ownership = ownership();
        try (final var owner = ownership.attach("session")) {
            owner.beginTurn();
            assertThrows(IllegalStateException.class, owner::beginTurn);
            assertThrows(IllegalStateException.class, () -> owner.finishTurn((session, generation) -> false));
            assertThrows(
                    IllegalStateException.class,
                    () -> ownership.reconcile("session", owner.generation(), (session, generation) -> true));
            owner.finishTurn((session, generation) -> session.equals("session") && generation == owner.generation());
            owner.beginTurn();
            owner.finishTurn((session, generation) -> true);
            owner.closeVerified((session, generation) -> true);
        }
        assertDoesNotThrow(() -> ownership().attach("session").closeVerified((session, generation) -> true));
    }

    @Test
    void verifiedCloseCanRetryExactGenerationWithoutReleasingUncertainScope() {
        final var ownership = ownership();
        final var owner = ownership.attach("retry");
        final var proven = new AtomicBoolean();
        final var releases = new AtomicInteger();
        final var verifier = new BestieForegroundOwnership.TerminationVerifier() {
            @Override
            public boolean allResourcesTerminated(final String session, final long generation) {
                assertEquals("retry", session);
                assertEquals(1, generation);
                return proven.get();
            }

            @Override
            public void release(final String session, final long generation) {
                assertTrue(proven.get());
                releases.incrementAndGet();
            }
        };
        owner.onDrain(() -> {});
        owner.closeVerified(verifier);
        assertFalse(owner.serviceGate().foregroundGenerationClosed("retry", 1));
        assertEquals(0, releases.get());
        assertThrows(IllegalStateException.class, () -> ownership.attach("retry"));
        assertThrows(IllegalStateException.class, () -> owner.closeVerified(verifier));
        assertThrows(IllegalStateException.class, () -> owner.onDrain(() -> {}));
        proven.set(true);
        owner.closeVerified(verifier);
        owner.closeVerified(verifier);
        assertEquals(1, releases.get());
        assertTrue(owner.serviceGate().foregroundGenerationClosed("retry", 1));
        try (final var replacement = ownership.attach("retry")) {
            assertEquals(2, replacement.generation());
            assertThrows(IllegalStateException.class, () -> ownership.reconcile("retry", 1, verifier));
            replacement.closeVerified((session, generation) -> true);
        }
    }

    @Test
    void unknownDescendantsSurviveOwnerCloseUntilTypedReconciliation() {
        final var ownership = ownership();
        final long generation;
        try (final var owner = ownership.attach("session")) {
            generation = owner.generation();
            owner.beginTurn();
        }
        assertThrows(IllegalStateException.class, () -> ownership().attach("session"));
        assertThrows(
                IllegalStateException.class,
                () -> ownership().reconcile("session", generation, (session, current) -> false));
        assertThrows(
                IllegalStateException.class,
                () -> ownership().reconcile("session", generation + 1, (session, current) -> true));
        ownership().reconcile("session", generation, (session, current) -> true);
        try (final var replacement = ownership().attach("session")) {
            assertEquals(generation + 1, replacement.generation());
        }
    }

    private BestieForegroundOwnership ownership() {
        return new BestieForegroundOwnership(home, new BestieJournal(home.resolve("state/journal")), support.mapper());
    }
}
