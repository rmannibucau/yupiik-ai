/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.ia.agent.bestie.bootstrap.BestieWorkerReportProducer;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorWorkerReportTest {
    @TempDir
    private Path directory;

    @Test
    void realWorkerCommandPublishesRetriesAndCompletesWithoutPaidDispatch() throws Exception {
        try (final var h = new Harness(directory, "publish")) {
            final var run = h.execute("one");
            assertEquals(RunStatus.SUCCEEDED, run.status());
            assertFalse(run.claimsHeld());
            final var report = h.reports.list().getFirst();
            final var html = new String(h.reports.content(report.reportId()), StandardCharsets.UTF_8);
            assertTrue(html.contains("Private result"));
            assertFalse(html.contains("unsafe()"));
            assertEquals(List.of(report.reportId()), h.budget.references(run.id()));
            final var spending = new RunBudgetLedger(h.support.journal(), h.clock).state(run.id());
            assertTrue(spending.requests().isEmpty());
            assertEquals(1, spending.toolCalls());
            assertEquals(
                    2,
                    h.support.journal().snapshot().entries().stream()
                            .filter(e -> e.kind().equals("run-report-budget"))
                            .count());
            assertStageEmpty(h.root);
        }
    }

    @Test
    void acceptedReportCompletionWithoutAuthenticatedCleanupRetainsClaims() throws Exception {
        try (final var h = new Harness(directory, "missing-cleanup")) {
            final var run = h.execute("one", RunStatus.FINISHING);
            assertTrue(run.claimsHeld());
            assertEquals(
                    TaskOutcome.Status.COMPLETED,
                    h.coordinator.outcome(run.id()).status());
            assertEquals(1, h.reports.list().size());
            assertEquals(List.of(h.reports.list().getFirst().reportId()), h.budget.references(run.id()));
            h.coordinator.tick();
            assertEquals(RunStatus.FINISHING, h.coordinator.task(run.id()).status());
            assertTrue(h.coordinator.task(run.id()).claimsHeld());
            assertEquals(
                    1,
                    new RunBudgetLedger(h.support.journal(), h.clock)
                            .state(run.id())
                            .invocations());
            assertStageEmpty(h.root);
        }
    }

    @Test
    void startupDoesNotConsumeAnExecutionLeaseBeforePermissionExists() throws Exception {
        final var offset = new AtomicLong();
        final var clock = new MutableClock(offset, ZoneOffset.UTC);
        try (final var h = new Harness(directory, "registration-gate", false, clock)) {
            final var run = h.coordinator.runNow("owner", "cold-start", "audit", "v1", Map.of());
            h.coordinator.tick();
            offset.set(12000);
            h.coordinator.tick();
            assertEquals(RunStatus.PREPARING, h.coordinator.task(run.id()).status());
            assertTrue(h.coordinator.task(run.id()).claimsHeld());
            assertTrue(new RunBudgetLedger(h.support.journal(), clock)
                    .state(run.id())
                    .requests()
                    .isEmpty());
            Files.createFile(directory.resolve("allow-registration"));
            h.workers.onExit().get(20, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
        }
    }

    @Test
    void startupCannotOutliveItsAdmittedInvocationDeadline() throws Exception {
        final var offset = new AtomicLong();
        final var clock = new MutableClock(offset, ZoneOffset.UTC);
        try (final var h = new Harness(directory, "registration-gate", false, clock)) {
            final var run = h.coordinator.runNow("owner", "expired-start", "audit", "v1", Map.of());
            h.coordinator.tick();
            offset.set(301000);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.RECONCILIATION_REQUIRED,
                    h.coordinator.task(run.id()).status());
            assertTrue(h.coordinator.task(run.id()).claimsHeld());
            assertTrue(h.reports.list().isEmpty());
            assertTrue(new RunBudgetLedger(h.support.journal(), clock)
                    .state(run.id())
                    .requests()
                    .isEmpty());
        }
    }

    @Test
    void missingOptionalTransportDeniesOnlyReportOutputAndNeverFallsBack() throws Exception {
        try (final var h = new Harness(directory, "missing")) {
            assertEquals(RunStatus.SUCCEEDED, h.execute("one").status());
            assertTrue(h.reports.list().isEmpty());
            assertFalse(Files.exists(directory.resolve("staging")));
        }
    }

    @Test
    void requiredReportUsesDurableCurrentInvocationReceiptsNotWorkerSuccessClaims() throws Exception {
        try (final var missing = new Harness(Files.createDirectory(directory.resolve("missing")), "missing", true)) {
            final var before = missing.support.journal().snapshot().revision();
            final var rejected = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> missing.coordinator.runNow("owner", "required", "audit", "v1", Map.of()));
            assertEquals("unsupported-capability", rejected.code());
            assertEquals(before, missing.support.journal().snapshot().revision());
            assertTrue(missing.coordinator.list().isEmpty());
            assertTrue(missing.reports.list().isEmpty());
        }
        try (final var unsubmitted =
                new Harness(Files.createDirectory(directory.resolve("unsubmitted")), "no-report", true)) {
            final var run = unsubmitted.execute("required", RunStatus.FAILED);
            assertEquals(
                    "required-report-unavailable",
                    unsubmitted.coordinator.outcome(run.id()).reason());
            assertTrue(unsubmitted.reports.list().isEmpty());
            assertFalse(run.claimsHeld());
        }
        try (final var published =
                new Harness(Files.createDirectory(directory.resolve("published")), "publish", true)) {
            published.execute("required");
        }
        try (final var pending = new Harness(Files.createDirectory(directory.resolve("pending")), "projection", true)) {
            final var obstruction = pending.root.resolve("home/state/reports.json");
            Files.createDirectories(obstruction);
            Files.setPosixFilePermissions(pending.root.resolve("home"), PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(obstruction.getParent(), PosixFilePermissions.fromString("rwx------"));
            final var run = pending.execute("required");
            assertEquals(1, pending.budget.references(run.id()).size());
        }
    }

    @Test
    void committedProjectionFailureDoesNotReplayExecutionOrLoseReceipt() throws Exception {
        try (final var h = new Harness(directory, "projection")) {
            final var obstruction = directory.resolve("home/state/reports.json");
            Files.createDirectories(obstruction);
            Files.setPosixFilePermissions(directory.resolve("home"), PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(obstruction.getParent(), PosixFilePermissions.fromString("rwx------"));
            final var run = h.execute("one");
            assertEquals(RunStatus.SUCCEEDED, run.status());
            final var references = h.budget.references(run.id());
            assertEquals(1, references.size());
            Files.delete(obstruction);
            h.reports.recover();
            assertTrue(new String(h.reports.content(references.getFirst()), StandardCharsets.UTF_8)
                    .contains("Private result"));
            assertEquals(
                    1,
                    new RunBudgetLedger(h.support.journal(), h.clock)
                            .state(run.id())
                            .invocations());
            assertStageEmpty(h.root);
        }
    }

    @Test
    void sourcePurgeRemovesOnlyItsReportAndRetainsIndependentReferencesAndCharges() throws Exception {
        try (final var h = new Harness(directory, "publish")) {
            final var first = h.execute("one");
            final var second = h.execute("two");
            final var firstId = h.budget.references(first.id()).getFirst();
            final var secondId = h.budget.references(second.id()).getFirst();
            final var snapshot = h.support.journal().snapshot();
            final var source = snapshot.entries().stream()
                    .filter(e -> e.kind().equals("source") && e.entityId().equals("one"))
                    .findFirst()
                    .orElseThrow();
            h.support.journal().purge("forget-one", snapshot.revision(), Set.copyOf(source.digests()));
            h.reports.recover();
            assertThrows(BestieJournal.JournalException.class, () -> h.reports.content(firstId));
            assertNotNull(h.reports.content(secondId));
            assertEquals(List.of(firstId), h.budget.references(first.id()));
            assertEquals(List.of(secondId), h.budget.references(second.id()));
            assertEquals(
                    4,
                    h.support.journal().snapshot().entries().stream()
                            .filter(e -> e.kind().equals("run-report-budget"))
                            .count());
        }
    }

    @Test
    void cancellationRevocationPurgeAndControllerCloseClearStagingBeforeFurtherAuthority() throws Exception {
        for (final var fence : List.of("cancel", "revoke", "purge", "close")) {
            final var root = Files.createDirectory(directory.resolve(fence));
            try (final var h = new Harness(root, "hold")) {
                final var run = h.coordinator.runNow("owner", "one", "audit", "v1", Map.of());
                h.coordinator.tick();
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (h.reports.list().isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(1, h.reports.list().size());
                switch (fence) {
                    case "cancel" -> h.coordinator.cancel("owner", "cancel", run.id(), 1);
                    case "close" -> h.coordinator.close();
                    case "revoke" -> h.denied.set(true);
                    case "purge" -> {
                        final var state = h.support.journal().snapshot();
                        final var source = state.entries().stream()
                                .filter(e -> e.kind().equals("source"))
                                .findFirst()
                                .orElseThrow();
                        h.support.journal().purge("purge", state.revision(), Set.copyOf(source.digests()));
                    }
                    default -> throw new AssertionError(fence);
                }
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                assertStageEmpty(root);
                assertTrue(new RunBudgetLedger(h.support.journal(), h.clock)
                        .state(run.id())
                        .requests()
                        .isEmpty());
                assertEquals(
                        2,
                        h.support.journal().snapshot().entries().stream()
                                .filter(e -> e.kind().equals("run-report-budget"))
                                .count());
            }
        }
    }

    @Test
    void realControlChannelRejectsUnregisteredPeersCredentialsSequenceRevisionGenerationAndProcessForgery()
            throws Exception {
        for (final var mode : List.of("unregistered", "credential", "replay", "revision", "generation", "pid")) {
            try (final var h = new Harness(Files.createDirectory(directory.resolve(mode)), "raw-" + mode)) {
                final var run = h.coordinator.runNow("owner", "one", "audit", "v1", Map.of());
                h.coordinator.tick();
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                assertEquals(
                        mode,
                        Files.readString(h.root.resolve("child-failure.denial-observed")),
                        "The child must execute the forged exchange and observe its rejection");
                assertFalse(Files.exists(h.root.resolve("child-failure")), "The child fixture must not crash");
                h.coordinator.tick();
                final var denied = h.coordinator.task(run.id());
                if (mode.equals("unregistered")) {
                    // No ticket was claimed and no runtime opened. The exact child exited zero,
                    // so this is terminal startup failure, not nonzero-startup retry or scope debt.
                    assertEquals(RunStatus.FAILED, denied.status());
                    assertEquals("worker-failed", denied.reason());
                    assertFalse(denied.claimsHeld());
                    assertEquals(1, denied.generation());
                } else {
                    assertEquals(RunStatus.RECONCILIATION_REQUIRED, denied.status());
                    assertTrue(denied.claimsHeld());
                }
                assertTrue(h.reports.list().isEmpty());
                assertTrue(h.budget.references(run.id()).isEmpty());
                assertFalse(h.support.journal().snapshot().entries().stream()
                        .anyMatch(e -> e.kind().equals("run-report-budget")));
                assertStageEmpty(h.root);
            }
        }
    }

    private static void assertStageEmpty(final Path root) throws Exception {
        final var staging = root.resolve("staging");
        if (!Files.exists(staging)) {
            return;
        }
        try (final var files = Files.walk(staging)) {
            assertFalse(files.anyMatch(p -> p.toString().endsWith(".html")));
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong offset;
        private final ZoneId zone;

        private MutableClock(final AtomicLong offset, final ZoneId zone) {
            this.offset = offset;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(final ZoneId value) {
            return new MutableClock(offset, value);
        }

        @Override
        public Instant instant() {
            return Instant.now().plusMillis(offset.get());
        }
    }

    private static final class Harness implements AutoCloseable {
        private final Path root;
        private final ArtifactTestSupport support;
        private final Clock clock;
        private final java.util.concurrent.atomic.AtomicBoolean denied =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final ReportRunBudget budget;
        private final ReportService reports;
        private final WorkerLauncher workers;
        private final BestieCoordinator coordinator;

        private Harness(final Path root, final String mode) throws Exception {
            this(root, mode, false);
        }

        private Harness(final Path root, final String mode, final boolean required) throws Exception {
            this(root, mode, required, Clock.systemUTC());
        }

        private Harness(final Path root, final String mode, final boolean required, final Clock clock)
                throws Exception {
            this.root = root;
            this.clock = clock;
            support = new ArtifactTestSupport(root);
            final var mapper = support.mapper();
            final var journal = support.journal();
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Report","agent":"auditor","project":"project","prompt":"Private report task",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                           "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                           "maxResultBytes":65536,"maxArtifactBytes":100000},
                 "reports":{"enabled":true,"required":%s,"maxReportBytes":4096,"retention":"PT1H"}}
                """.formatted(required));
            final var catalog = new CoordinatorModels.Catalog(
                    "v1", Map.of("audit", new CoordinatorModels.Task("v1", task)), Map.of());
            final var authority = new AdmissionAuthority() {
                private int admissions;

                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog definitions,
                        final String taskId,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    final var source = ++admissions == 1 ? "one" : "two";
                    final var entry = journal.commit(
                            UUID.randomUUID().toString(),
                            journal.snapshot().revision(),
                            "source",
                            source,
                            source.getBytes(StandardCharsets.UTF_8));
                    final var pin = "pin-" + source;
                    journal.commitDependent(
                            UUID.randomUUID().toString(),
                            journal.snapshot().revision(),
                            "knowledge-pin",
                            pin,
                            ("knowledge-" + source).getBytes(StandardCharsets.UTF_8),
                            Set.copyOf(entry.digests()));
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("model"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            Map.of("fixture", mode, BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY, pin),
                            List.of("workspace:project"));
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    if (denied.get()) {
                        throw new BestieJournal.JournalException("revoked", "Fixture authority revoked");
                    }
                }
            };
            final var policy = new ReportService.Policy(4096, 5, 1048576, 20, 3600000, "v1");
            budget = new ReportRunBudget(journal, mapper, clock, authority, () -> true, policy);
            reports =
                    new ReportService(journal, mapper, clock, support.scanner(), policy, budget, root.resolve("home"));
            final var service = root.resolve("spi/META-INF/services/" + FusionModule.class.getName());
            Files.createDirectories(service.getParent());
            Files.writeString(service, WorkerReportFixtureModule.class.getName());
            workers = WorkerLauncher.create(
                    root.resolve("control"),
                    mapper,
                    List.of(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:TieredStopAtLevel=1",
                            mode.startsWith("raw-")
                                    ? "-Dbestie.report.adversary=" + mode.substring(4)
                                    : "-Dbestie.report.fixture=true",
                            "-Dbestie.report.fixture.diagnostic=" + root.resolve("child-failure"),
                            "-Dbestie.report.registration-gate="
                                    + (mode.equals("registration-gate") ? root.resolve("allow-registration") : ""),
                            "-cp",
                            root.resolve("spi") + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                            "io.yupiik.fusion.framework.api.main.Launcher"),
                    TestBestieEmitter.DISCARD);
            coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    clock,
                    () -> catalog,
                    authority,
                    workers,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    20,
                    mode.equals("missing")
                            ? null
                            : new BestieWorkerReportProducer()
                                    .factory(journal, budget, reports, policy, clock, root.resolve("staging")),
                    null,
                    TestBestieEmitter.DISCARD);
        }

        private CoordinatorModels.RunView execute(final String id) throws Exception {
            return execute(id, RunStatus.SUCCEEDED);
        }

        private CoordinatorModels.RunView execute(final String id, final RunStatus expected) throws Exception {
            final var run = coordinator.runNow("owner", id, "audit", "v1", Map.of());
            coordinator.tick();
            workers.onExit().get(20, TimeUnit.SECONDS);
            coordinator.tick();
            final var result = coordinator.task(run.id());
            assertEquals(expected, result.status(), () -> {
                try {
                    return "Child result: " + result + "\n"
                            + (Files.exists(root.resolve("child-failure"))
                                    ? Files.readString(root.resolve("child-failure"))
                                    : "No child exception diagnostic");
                } catch (final java.io.IOException unavailable) {
                    return "Child result: " + result + "; child diagnostic unavailable";
                }
            });
            return result;
        }

        @Override
        public void close() {
            try {
                coordinator.close();
                workers.onExit().get(15, TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            } catch (final java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new IllegalStateException(failure);
            } finally {
                support.close();
            }
        }
    }
}
