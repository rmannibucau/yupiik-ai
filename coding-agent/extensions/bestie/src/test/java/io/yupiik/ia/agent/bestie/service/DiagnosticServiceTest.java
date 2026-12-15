/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Kind;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiagnosticServiceTest {
    @Test
    void providerIdentitySurvivesReplayAndRunPrivacyPurge(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(1),
                    8192,
                    16384);
            diagnostics.providerFailure("selected", "attempt1", "v1", Kind.MAIN, Failure.HTTP_AUTH);
            diagnostics.providerFailure("selected", "attempt2", "v1", Kind.MAIN, Failure.HTTP_AUTH);
            diagnostics.providerFailure("other", "attempt1", "v1", Kind.MAIN, Failure.HTTP_AUTH);
            final var before = support.journal().snapshot();
            diagnostics.providerFailure("selected", "attempt1", "v1", Kind.MAIN, Failure.HTTP_AUTH);
            assertEquals(before, support.journal().snapshot());
            assertEquals(2, diagnostics.list("selected", 10).size());

            final var parent = before.entries().stream()
                    .filter(e -> e.kind().equals(DiagnosticService.RUN_DIAGNOSTIC_SOURCE)
                            && e.entityId().equals("selected"))
                    .findFirst()
                    .orElseThrow();
            final var children = diagnostics.list("selected", 10).stream()
                    .map(DiagnosticService.Event::eventId)
                    .toList();
            support.journal().commit("privacy", before.revision(), "run-privacy-fence", "selected", new byte[] {42});
            assertTrue(diagnostics.list("selected", 10).isEmpty(), "The fence hides bodies even before deletion");
            support.journal()
                    .purge("privacy-delete", support.journal().snapshot().revision(), Set.copyOf(parent.digests()));
            final var purged = support.journal().snapshot();
            assertTrue(purged.entries().stream()
                    .filter(e -> e.kind().equals("diagnostic") && children.contains(e.entityId()))
                    .allMatch(e -> purged.exclusions().containsAll(e.digests())));
            diagnostics.providerFailure("selected", "attempt3", "v1", Kind.MAIN, Failure.TRANSPORT);
            assertEquals(purged, support.journal().snapshot(), "Late observations cannot restore purged diagnostics");
            assertEquals(1, diagnostics.list("other", 10).size());
        }
    }

    @Test
    void currentPolicyExpirySurvivesRollbackRestartAndHolds(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var age = new AtomicReference<>(Duration.ofDays(7));
            final var diagnostics = DiagnosticService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get, 8192, 16384);
            final var entry = diagnostics.append(
                    "event1", 0, "e1", "run", "v1", "tool", "denied", "blocked", "private detail", null);
            support.clock().set(1100);
            assertEquals(1, diagnostics.list("run", 10).size());
            age.set(Duration.ofMillis(100));
            assertTrue(diagnostics.list("run", 10).isEmpty());
            final var fenced = support.journal().snapshot();
            assertEquals(2, fenced.revision());
            assertEquals("diagnostic-expired", fenced.entries().getLast().kind());
            assertFalse(new String(
                            support.journal()
                                    .readBlob(
                                            fenced.entries().getLast().digests().getFirst()),
                            UTF_8)
                    .contains("private detail"));
            assertEquals(0, diagnostics.retain(run -> true));
            assertNotNull(
                    support.journal().readBlob(entry.digests().getFirst()), "A hold preserves the required bytes");
            age.set(Duration.ofDays(7));
            support.clock().set(1001);
            final var restarted = DiagnosticService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get, 8192, 16384);
            assertTrue(restarted.list("run", 10).isEmpty());
            assertEquals(
                    fenced, support.journal().snapshot(), "Reading an existing fence does not append another receipt");
            assertEquals(1, restarted.retain(run -> false));
            assertThrows(
                    JournalException.class,
                    () -> support.journal().readBlob(entry.digests().getFirst()));
            assertEquals(0, restarted.retain(run -> false));
        }
    }

    @Test
    void policyIncreaseCannotExtendAdmittedExpiryAndRollbackDoesNotDeleteFutureEvents(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var age = new AtomicReference<>(Duration.ofMillis(100));
            final var diagnostics = DiagnosticService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get, 8192, 16384);
            diagnostics.append("event1", 0, "e1", "run", "v1", "tool", "denied", "blocked", "detail", null);
            support.clock().set(999);
            assertTrue(diagnostics.list("run", 10).isEmpty());
            assertEquals(0, diagnostics.retain(run -> false));
            assertEquals(1, support.journal().snapshot().revision());
            age.set(Duration.ofDays(7));
            support.clock().set(1100);
            assertTrue(diagnostics.list("run", 10).isEmpty());
            support.clock().set(1001);
            assertTrue(diagnostics.list("run", 10).isEmpty());
        }
    }

    @Test
    void sanitizedImmutableDiagnosticsRespectHoldsButPrivacyWins(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofMillis(100),
                    8192,
                    16384);
            diagnostics.append(
                    "event1",
                    0,
                    "e1",
                    "run",
                    "v1",
                    "tool",
                    "sandbox-denied",
                    "blocked",
                    "Bearer owner-secret-value",
                    "project-read-only");
            final var event = diagnostics.list("run", 10).getFirst();
            assertTrue(event.detail().contains("withheld"));
            assertFalse(support.mapper().toString(event).contains("owner-secret-value"));
            assertEquals("blocked", event.outcome());
            assertEquals("sandbox-denied", event.reasonCode());
            diagnostics.append(
                    "event1",
                    0,
                    "e1",
                    "run",
                    "v1",
                    "tool",
                    "sandbox-denied",
                    "blocked",
                    "Bearer owner-secret-value",
                    "project-read-only");
            assertEquals(1, support.journal().snapshot().revision());
            assertThrows(
                    JournalException.class,
                    () -> diagnostics.append(
                            "event2", 1, "e1", "run", "v1", "tool", "sandbox-denied", "blocked", "different", null));
            support.clock().set(1100);
            assertTrue(diagnostics.list("run", 10).isEmpty());
            assertEquals(0, diagnostics.retain(run -> true));
            diagnostics.purge("forget", support.journal().snapshot().revision(), "e1");
            support.clock().set(1001);
            assertTrue(diagnostics.list("run", 10).isEmpty());
        }
    }

    @Test
    void capacityFailureIsExplicitAndDoesNotDiscardIndependentReceipts(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(7),
                    1024,
                    2048);
            support.journal().commit("effect", 0, "effect-receipt", "effect", new byte[] {42});
            final var error = assertThrows(
                    JournalException.class,
                    () -> diagnostics.append(
                            "log", 1, "event", "run", "v1", "tool", "denied", "blocked", "a".repeat(2000), null));
            assertEquals("capacity-exhausted", error.code());
            assertEquals(1, support.journal().snapshot().revision());
            assertArrayEquals(
                    new byte[] {42},
                    support.journal()
                            .readBlob(support.journal()
                                    .snapshot()
                                    .entries()
                                    .getFirst()
                                    .digests()
                                    .getFirst()));
        }
    }
}
