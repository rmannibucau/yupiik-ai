/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieDomainProducer;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitResourceReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportOutputService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.CancellationRequest;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.PendingReason;
import io.yupiik.ia.agent.bestie.report.ReportReferences;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Kind;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real journal/codec tests; no model, worker launch, listener, network or Git writes. */
class CoordinatorReportPrivacyCancellationTest {
    @TempDir
    private Path directory;

    @Test
    void requestAloneAndGenericPrivacyFenceDoNotConferCancellationAuthority() {
        try (final var h = new Harness(directory)) {
            final var request = h.request();
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator.reportPrivacyCancellation(request).reason());
            h.support
                    .journal()
                    .commit(
                            h.intent.identity(),
                            h.support.journal().snapshot().revision(),
                            "run-privacy-fence",
                            "run",
                            h.support.mapper().toBytes(Map.of("runId", "run")));
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator.reportPrivacyCancellation(request).reason());
            assertEquals(0, h.workers.callbacks);
        }
    }

    @Test
    void retriesReissueCallbackDespitePersistedControlReceiptWithoutChangingSafetyOrAccounting() {
        try (final var h = new Harness(directory)) {
            h.fence();
            final var before = h.records.read();
            final var spending = new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run");
            for (int retry = 0; retry < 2; retry++) {
                final var result = h.coordinator.reportPrivacyCancellation(h.request());
                assertTrue(result.requested());
                assertFalse(result.stagingComplete()); // No live staging owner: absence is not deletion proof.
                assertEquals(PendingReason.STAGING_UNRESOLVED, result.reason());
            }
            assertEquals(2, h.workers.callbacks);
            assertEquals(before, h.records.read());
            assertEquals(spending, new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run"));
            final var run = h.records.read().state().runs().get("run");
            assertTrue(run.claimsHeld());
            assertTrue(run.cancelRequested());
            assertEquals(RunStatus.RECONCILIATION_REQUIRED, run.status());
            assertEquals("effects-unconfirmed", run.reason());
            assertFalse(h.coordinator.serviceGate().workerKnownClosed("attempt", 1));
        }
    }

    @Test
    void mismatchedGenerationAttemptSpecificationAndRequestIdentityNeverCallOwner() {
        try (final var h = new Harness(directory)) {
            h.fence();
            final var request = h.request();
            for (final var changed : List.of(
                    new CancellationRequest(request.requestId(), "run", 2, "attempt", request.specification()),
                    new CancellationRequest(request.requestId(), "run", 1, "other", request.specification()),
                    new CancellationRequest(request.requestId(), "run", 1, "attempt", "other-specification"))) {
                assertEquals(
                        PendingReason.GENERATION_CHANGED,
                        h.coordinator.reportPrivacyCancellation(changed).reason());
            }
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator
                            .reportPrivacyCancellation(new CancellationRequest(
                                    "other-request", "run", 1, "attempt", request.specification()))
                            .reason());
            assertEquals(0, h.workers.callbacks);
        }
    }

    @Test
    void changedCanonicalSpecificationCannotReuseTaskAndRevisionLabels() {
        try (final var h = new Harness(directory)) {
            h.fence();
            final var old = h.run;
            final var spec = old.spec();
            final var changed = new RunSpec(
                    spec.taskId(),
                    spec.taskRevision(),
                    spec.configurationRevision(),
                    spec.task(),
                    spec.inputs(),
                    Map.of("policy", "different-pin"),
                    spec.claims(),
                    spec.admittedAt(),
                    spec.budget(),
                    spec.action(),
                    spec.text());
            h.publish(new Run(
                    old.id(),
                    changed,
                    old.source(),
                    old.intent(),
                    old.status(),
                    old.generation(),
                    old.invocation(),
                    old.claimsHeld(),
                    old.cancelRequested(),
                    old.attempt(),
                    old.boot(),
                    old.pid(),
                    old.processStart(),
                    old.leaseUntil(),
                    old.invocationDeadline(),
                    old.nextEligible(),
                    old.outcome(),
                    old.checkpoints(),
                    old.reason()));
            assertEquals(
                    PendingReason.GENERATION_CHANGED,
                    h.coordinator.reportPrivacyCancellation(h.request()).reason());
            assertEquals(0, h.workers.callbacks);
        }
    }

    @Test
    void lostOwnerAndMissingRunAreTypedHoldsRatherThanNoopSuccess() {
        try (final var h = new Harness(directory)) {
            h.fence();
            h.workers.currentBoot = "replacement-owner";
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator.reportPrivacyCancellation(h.request()).reason());
            h.records.publish(
                    h.support.journal().snapshot().revision(), new Commit(Map.of(), Map.of(), Map.of(), Map.of()));
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator.reportPrivacyCancellation(h.request()).reason());
            assertEquals(0, h.workers.callbacks);
        }
    }

    @Test
    void callbackFailureIsRetryableAndDoesNotProveTermination() {
        try (final var h = new Harness(directory)) {
            h.fence();
            h.workers.failCallback = true;
            final var before = h.records.read();
            final var first = h.coordinator.reportPrivacyCancellation(h.request());
            assertFalse(first.requested());
            assertFalse(first.stagingComplete());
            assertEquals(PendingReason.CALLBACK_UNCONFIRMED, first.reason());
            h.workers.failCallback = false;
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).requested());
            assertEquals(2, h.workers.callbacks);
            assertEquals(before, h.records.read());
        }
    }

    @Test
    void unknownIntentFieldsAreHeldBeforeSideEffects() {
        try (final var h = new Harness(directory)) {
            final var json = h.support.mapper().toString(h.intent);
            h.support
                    .journal()
                    .commit(
                            h.intent.identity(),
                            h.support.journal().snapshot().revision(),
                            "run-privacy-fence",
                            "run",
                            ("{\"futureAuthority\":true," + json.substring(1)).getBytes(StandardCharsets.UTF_8));
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    h.coordinator.reportPrivacyCancellation(h.request()).reason());
            assertEquals(0, h.workers.callbacks);
        }
    }

    @Test
    void productionPrivacyConstructionAndStatusDoNotLookupOrActivateCoordinator() {
        try (final var h = new Harness(directory)) {
            final var lookups = new AtomicInteger();
            final var container = (RuntimeContainer) Proxy.newProxyInstance(
                    RuntimeContainer.class.getClassLoader(),
                    new Class<?>[] {RuntimeContainer.class},
                    (proxy, method, arguments) -> {
                        lookups.incrementAndGet();
                        throw new AssertionError("Read/construction must not resolve the coordinator");
                    });
            final var inbox = new InboxService(
                    h.support.journal(),
                    h.support.mapper(),
                    h.support.clock(),
                    h.support.scanner(),
                    Duration.ofSeconds(20));
            final var transcripts = new BestieOwnedSessionPurge(
                    new KnowledgeRecords(h.support.journal(), h.support.mapper()), h.coordinator.serviceGate());
            final var before = h.support.journal().snapshot().revision();
            final var privacy = new BestieDomainProducer()
                    .reportPrivacy(
                            h.support.journal(),
                            h.support.mapper(),
                            h.support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                            inbox,
                            transcripts,
                            container);
            assertTrue(privacy.status("").isEmpty());
            assertEquals(0, lookups.get());
            assertEquals(before, h.support.journal().snapshot().revision());
        }
    }

    @Test
    void unknownTamperedAndMismatchedCleanupReceiptsFailClosed() throws Exception {
        for (final var mode : List.of("unknown", "version", "binding", "entity")) {
            try (final var h = new Harness(Files.createDirectory(directory.resolve(mode)))) {
                final var binding = claimDigest(h.support
                        .mapper()
                        .toString(List.of(
                                "report-staging-cleanup-v1", "run", 1, 1, "attempt", h.intent.specification())));
                final var payload = new LinkedHashMap<String, Object>();
                payload.put("version", mode.equals("version") ? 2 : 1);
                payload.put("binding", mode.equals("binding") ? "wrong" : binding);
                payload.put("deleted", true);
                if (mode.equals("unknown")) {
                    payload.put("futureProof", true);
                }
                h.support
                        .journal()
                        .commit(
                                claimDigest("report-staging-cleanup:" + binding),
                                h.support.journal().snapshot().revision(),
                                "report-staging-cleanup",
                                mode.equals("entity") ? "wrong" : binding,
                                h.support.mapper().toBytes(payload));
                h.fence();
                final var result = h.coordinator.reportPrivacyCancellation(h.request());
                assertFalse(result.stagingComplete(), mode);
                assertEquals(PendingReason.STAGING_UNRESOLVED, result.reason(), mode);
            }
        }
    }

    @Test
    void realPurgeJoinAfterNormalCompletionKeepsStagingCompleteAcrossRestart() {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            final var diagnostics = new DiagnosticService(
                    h.journal,
                    h.support.mapper(),
                    h.support.clock(),
                    h.support.scanner(),
                    Duration.ofDays(1),
                    8192,
                    16384);
            diagnostics.providerFailure(
                    h.run.id(), h.run.attempt(), h.run.spec().taskRevision(), Kind.MAIN, Failure.TRANSPORT);
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            final var snapshot = h.support.journal().snapshot();
            final var diagnostic = snapshot.entries().stream()
                    .filter(e -> e.kind().equals("diagnostic"))
                    .findFirst()
                    .orElseThrow();
            final var reportId = h.reports.list().getFirst().reportId();
            final var publication = snapshot.entries().stream()
                    .filter(entry ->
                            entry.kind().equals("report") && entry.entityId().equals(reportId))
                    .findFirst()
                    .orElseThrow();
            final var first =
                    h.privacy().purge("owner", "purge", reportId, snapshot.revision(), publication.sequence());
            assertEquals("complete", first.participants().get("dependentProjections"));
            assertTrue(h.journal.snapshot().exclusions().containsAll(diagnostic.digests()));
            assertEquals("complete", first.participants().get("staging"));
            assertEquals("requested", first.participants().get("cancellation"));
            h.coordinator.close();
            h.coordinator = h.coordinator();
            final var recovered =
                    h.privacy().purge("owner", "purge", reportId, snapshot.revision(), publication.sequence());
            assertEquals("complete", recovered.participants().get("staging"));
            assertEquals("requested", recovered.participants().get("cancellation"));
            assertEquals(1, h.receipts());
            assertFalse(h.coordinator.serviceGate().workerKnownClosed("attempt", 1));
        }
    }

    @Test
    void normalCompletionCleanupSurvivesPurgeFenceAndCoordinatorRestart() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            assertTrue(Files.size(h.stage()) > 0);
            final var completed = h.exchange(WorkerProtocol.Operation.COMPLETE);
            assertTrue(completed.allowed(), completed.code());
            assertEquals("closing", completed.code());
            assertEquals(RunStatus.FINISHING, h.coordinator.task("run").status());
            assertTrue(h.coordinator.task("run").claimsHeld());
            assertFalse(h.coordinator.serviceGate().workerKnownClosed("attempt", 1));
            assertFalse(Files.exists(h.stagePath));
            assertEquals(1, h.receipts());
            h.fence();
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            h.coordinator.close();
            h.coordinator = h.coordinator();
            final var before = h.records.read();
            final var spending = new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run");
            final var result = h.coordinator.reportPrivacyCancellation(h.request());
            assertTrue(result.requested());
            assertTrue(result.stagingComplete());
            assertEquals(PendingReason.NONE, result.reason());
            assertEquals(1, h.receipts());
            assertEquals(before, h.records.read());
            assertEquals(spending, new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run"));
        }
    }

    @Test
    void failedDeletionRetainsCommonCloseHandleUntilRetryActuallyDeletes() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            final var stage = h.stage();
            Files.delete(stage);
            Files.createDirectory(stage);
            Files.writeString(stage.resolve("obstruction"), "not deleted");
            h.fence();
            assertFalse(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertEquals(0, h.receipts());
            Files.delete(stage.resolve("obstruction"));
            Files.delete(stage);
            Files.writeString(stage, "retained stage");
            Files.setPosixFilePermissions(stage, PosixFilePermissions.fromString("rw-------"));
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertFalse(Files.exists(stage));
            assertEquals(1, h.receipts());
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertEquals(1, h.receipts());
        }
    }

    @Test
    void failedNormalCompletionCloseRetainsHandleForTheNextCompletion() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            final var stage = h.stage();
            Files.delete(stage);
            Files.createDirectory(stage);
            Files.writeString(stage.resolve("obstruction"), "not deleted");
            assertThrows(BestieJournal.JournalException.class, () -> h.exchange(WorkerProtocol.Operation.COMPLETE));
            assertEquals(0, h.receipts());
            assertTrue(Files.exists(stage.resolve("obstruction")));
            Files.delete(stage.resolve("obstruction"));
            Files.delete(stage);
            Files.writeString(stage, "retained stage");
            Files.setPosixFilePermissions(stage, PosixFilePermissions.fromString("rw-------"));
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            assertFalse(Files.exists(stage));
            h.fence();
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertEquals(1, h.receipts());
        }
    }

    @Test
    void competingJournalCommitRetriesCleanupReceiptWithoutReopeningStaging() {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            h.raceReceipt = true;
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            assertEquals(1, h.casRaces);
            assertEquals(1, h.receipts());
            h.fence();
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertEquals(1, h.receipts());
        }
    }

    @Test
    void receiptWriteFailureRetainsDeletedHandleForIdempotentPublicationRetry() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            h.stage();
            h.fence();
            h.failWrites = true;
            assertFalse(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertTrue(h.receiptSyncFailures > 0);
            assertFalse(Files.exists(h.stagePath));
            assertEquals(0, h.receipts());
            h.failWrites = false;
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertEquals(1, h.receipts());
        }
    }

    @Test
    void oldBootReceiptIsOnlyDeletionProofAndNeverSignalsReplacementWorker() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            h.fence();
            h.workers.currentBoot = "replacement-owner";
            final var result = h.coordinator.reportPrivacyCancellation(h.request());
            assertTrue(result.stagingComplete());
            assertFalse(result.requested());
            assertEquals(PendingReason.OWNER_UNAVAILABLE, result.reason());
            assertEquals(0, h.workers.callbacks);
            final var wrong = h.request();
            assertFalse(h.coordinator
                    .reportPrivacyCancellation(
                            new CancellationRequest(wrong.requestId(), "run", 2, "attempt", wrong.specification()))
                    .stagingComplete());
            assertFalse(h.coordinator.serviceGate().workerKnownClosed("attempt", 1));
        }
    }

    @Test
    void shutdownDeletionFailureRetainsHandleAndFenceUntilExplicitCloseRetry() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            final var stage = h.stage();
            Files.delete(stage);
            Files.createDirectory(stage);
            Files.writeString(stage.resolve("obstruction"), "not deleted");
            h.fence();
            for (int retry = 0; retry < 2; retry++) {
                assertThrows(BestieJournal.JournalException.class, h.coordinator::close);
                assertEquals(retry + 1, h.workers.closes);
                assertEquals(0, h.receipts());
                assertTrue(Files.exists(stage.resolve("obstruction")));
                h.assertShutdownFenced();
            }
            final var debt = h.records.read();
            try (final var recovered = h.coordinator()) {
                final var pending = recovered.reportPrivacyCancellation(h.request());
                assertTrue(pending.requested());
                assertFalse(pending.stagingComplete());
                assertEquals(PendingReason.STAGING_UNRESOLVED, pending.reason());
            }
            Files.delete(stage.resolve("obstruction"));
            Files.delete(stage);
            Files.writeString(stage, "retained stage");
            Files.setPosixFilePermissions(stage, PosixFilePermissions.fromString("rw-------"));
            h.coordinator.close();
            assertTrue(h.coordinator.snapshot().closed());
            assertFalse(Files.exists(stage));
            assertEquals(1, h.receipts());
            assertEquals(debt.state(), h.records.read().state());
            final var closes = h.workers.closes;
            h.coordinator.close();
            assertEquals(closes, h.workers.closes);
            h.coordinator = h.coordinator();
            final var result = h.coordinator.reportPrivacyCancellation(h.request());
            assertTrue(result.requested());
            assertTrue(result.stagingComplete());
            assertEquals(PendingReason.NONE, result.reason());
            assertFalse(h.coordinator.serviceWorkersKnownEmpty());
        }
    }

    @Test
    void shutdownReceiptFailureAfterDeletionRetriesPublicationWithoutInventingClosure() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            h.stage();
            h.fence();
            h.failWrites = true;
            assertThrows(BestieJournal.JournalException.class, h.coordinator::close);
            assertTrue(h.receiptSyncFailures > 0);
            assertFalse(Files.exists(h.stagePath));
            assertEquals(0, h.receipts());
            assertEquals(1, h.workers.closes);
            h.assertShutdownFenced();
            final var debt = h.records.read();
            final var spending = new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run");
            h.failWrites = false;
            h.coordinator.close();
            assertEquals(2, h.workers.closes);
            assertEquals(1, h.receipts());
            assertEquals(debt.state(), h.records.read().state());
            assertEquals(spending, new RunBudgetLedger(h.support.journal(), h.support.clock()).state("run"));
            h.coordinator = h.coordinator();
            assertTrue(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
            assertFalse(h.coordinator.serviceWorkersKnownEmpty());
        }
    }

    @Test
    void shutdownPreservesCleanupExceptionAndSuppressesWorkerCloseFailureThenRetries() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            h.stage();
            h.fence();
            h.failWrites = true;
            h.workers.failClose = true;
            final var failure = assertThrows(BestieJournal.JournalException.class, h.coordinator::close);
            assertTrue(h.receiptSyncFailures > 0);
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("worker teardown unavailable", failure.getSuppressed()[0].getMessage());
            h.assertShutdownFenced();
            h.failWrites = false;
            // Worker teardown alone must also leave close retryable, even after common close succeeds.
            assertThrows(IllegalStateException.class, h.coordinator::close);
            assertEquals(1, h.receipts());
            h.assertShutdownFenced();
            h.workers.failClose = false;
            h.coordinator.close();
            assertTrue(h.coordinator.snapshot().closed());
            assertEquals(3, h.workers.closes);
            assertEquals(1, h.receipts());
        }
    }

    @Test
    void terminalRetainedAttemptWithActualCleanupReceiptStillRequiresOwnerCancellation() {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            h.terminal();
            h.fence();
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.task("run").status());
            assertEquals(1, h.receipts());
            final var before = h.records.read();
            h.workers.failCallback = true;
            final var failed = h.coordinator.reportPrivacyCancellation(h.request());
            assertFalse(failed.requested());
            assertTrue(failed.stagingComplete());
            assertEquals(PendingReason.CALLBACK_UNCONFIRMED, failed.reason());
            assertEquals(1, h.workers.callbacks);
            h.workers.failCallback = false;
            h.coordinator.close();
            h.workers.currentBoot = "replacement-owner";
            h.coordinator = h.coordinator();
            final var callbacks = h.workers.callbacks;
            final var result = h.coordinator.reportPrivacyCancellation(h.request());
            assertFalse(result.requested());
            assertTrue(result.stagingComplete());
            assertEquals(PendingReason.OWNER_UNAVAILABLE, result.reason());
            assertEquals(callbacks, h.workers.callbacks);
            assertEquals(before, h.records.read());
            assertFalse(h.coordinator.serviceGate().workerKnownClosed("attempt", 1));
            assertFalse(h.coordinator.serviceGate().workerEffectsResolved("attempt", 1));
            assertFalse(h.coordinator.serviceWorkersKnownEmpty());
        }
    }

    @Test
    void terminalReportCleanupReceiptDoesNotSettleIndependentGitResourceDebt() {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            h.terminal();
            h.fence();
            h.coordinator.close();
            final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
            final var debt = new BestieGitResourceReceipt(
                    1,
                    new BestieGitSessionBinding.InvocationIdentity(
                            "run", "attempt", 1, "owner-boot", 123, "process-start"),
                    false);
            knowledge.commit("git-resource-debt", knowledge.revision(), BestieGitResourceReceipt.KIND, "attempt", debt);
            try (final var git = new BestieGitService(
                    directory,
                    null,
                    new SecretRegistry() {},
                    h.support.clock(),
                    null,
                    knowledge,
                    new ServiceAdmissionGate(directory, h.support.journal(), h.support.mapper()),
                    new BestieGitPublicationLedger(h.support.journal(), h.support.mapper(), h.support.clock()),
                    () -> {
                        throw new AssertionError("No Git publisher in privacy cleanup fixture");
                    })) {
                h.coordinator = h.coordinator(git);
                final var before = knowledge.readView(Set.of(BestieGitResourceReceipt.KIND));
                final var result = h.coordinator.reportPrivacyCancellation(h.request());
                assertTrue(result.requested());
                assertFalse(result.stagingComplete());
                assertEquals(PendingReason.STAGING_UNRESOLVED, result.reason());
                assertFalse(git.attemptResourcesDrained(
                        h.records.read().state().runs().get("run")));
                assertFalse(git.attemptEffectsResolved(
                        h.records.read().state().runs().get("run")));
                assertEquals(
                        before.entries(BestieGitResourceReceipt.KIND),
                        knowledge
                                .readView(Set.of(BestieGitResourceReceipt.KIND))
                                .entries(BestieGitResourceReceipt.KIND));
                h.workers.currentBoot = "replacement-owner";
                final var callbacks = h.workers.callbacks;
                final var replaced = h.coordinator.reportPrivacyCancellation(h.request());
                assertFalse(replaced.requested());
                assertFalse(replaced.stagingComplete());
                assertEquals(PendingReason.OWNER_UNAVAILABLE, replaced.reason());
                assertEquals(callbacks, h.workers.callbacks);
                assertFalse(h.coordinator.serviceWorkersKnownEmpty());
                h.coordinator.close();
            }
        }
    }

    @Test
    void excludedCleanupReceiptDoesNotProveDeletion() throws Exception {
        try (final var h = new LiveHarness(directory)) {
            h.submit();
            assertTrue(h.exchange(WorkerProtocol.Operation.COMPLETE).allowed());
            h.fence();
            final var snapshot = h.support.journal().snapshot();
            final var receipt = snapshot.entries().stream()
                    .filter(entry -> entry.kind().equals("report-staging-cleanup"))
                    .findFirst()
                    .orElseThrow();
            h.support.journal().purge("exclude-cleanup-proof", snapshot.revision(), Set.copyOf(receipt.digests()));
            assertFalse(h.coordinator.reportPrivacyCancellation(h.request()).stagingComplete());
        }
    }

    private static final class LiveHarness implements AutoCloseable {
        private final Path directory;
        private final ArtifactTestSupport support;
        private final CoordinatorRecords records;
        private final CountingWorkers workers;
        private final AdmissionAuthority authority;
        private final ReportRunBudget budget;
        private final ReportService reports;
        private final BestieJournal journal;
        private final Run run;
        private BestieCoordinator coordinator;
        private ReportPrivacyService.Intent intent;
        private Path stagePath;
        private boolean failWrites;
        private int receiptSyncFailures;
        private boolean raceReceipt;
        private int casRaces;

        private LiveHarness(final Path directory) {
            this.directory = directory;
            support = new ArtifactTestSupport(directory);
            records = new CoordinatorRecords(support.journal(), support.mapper());
            workers = new CountingWorkers(directory);
            journal = new BestieJournal(directory.resolve("journal"), path -> {
                if (failWrites
                        && path.equals(directory.resolve("journal/blobs"))
                        && Files.exists(path.resolve(cleanupBlob()))) {
                    receiptSyncFailures++;
                    throw new IOException("injected receipt durability failure");
                }
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            final var task = support.mapper().fromString(TaskDefinition.class, """
                {"name":"Read","agent":"reader","project":"project","prompt":"Read",
                 "executionPolicy":"read","mode":"PLAN","modelRef":"$p/m",
                 "limits":{"maxArtifactBytes":100000,"maxResultBytes":4096},
                 "reports":{"enabled":true,"maxReportBytes":4096,"retention":"PT1S"}}
                """);
            final var limits = new RunBudgetLedger.Limits("2100-01-01T00:00:00Z", 3, 10, 1000, 1000, 10);
            final var spec = new RunSpec(
                    "task",
                    "task-v1",
                    "configuration-v1",
                    task,
                    Map.of(),
                    Map.of("policy", "pin"),
                    List.of("exclusive-resource"),
                    "1970-01-01T00:00:00Z",
                    limits,
                    "task",
                    "owner task");
            run = new Run(
                    "run",
                    spec,
                    "manual",
                    "admission",
                    RunStatus.PREPARING,
                    1,
                    1,
                    true,
                    false,
                    "attempt",
                    "owner-boot",
                    0,
                    null,
                    "2100-01-01T00:00:00Z",
                    "2100-01-01T00:00:00Z",
                    null,
                    null,
                    Map.of(),
                    null);
            records.publish(
                    support.journal().snapshot().revision(),
                    new Commit(Map.of("run", run), Map.of(), Map.of(), Map.of()));
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open("budget", "run", limits);
            ledger.beginInvocation("invocation", "run");
            authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    throw new AssertionError("No admission in cleanup fixture");
                }

                @Override
                public void revalidate(final RunSpec admitted) {
                    assertEquals(spec, admitted);
                }
            };
            budget = new ReportRunBudget(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    authority,
                    () -> true,
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"));
            reports = support.reports(directory.resolve("reports"), budget);
            coordinator = coordinator();
            coordinator.acquireServingOwnership();
            assertTrue(exchange(WorkerProtocol.Operation.REGISTER).allowed());
        }

        private BestieCoordinator coordinator() {
            return coordinator(null);
        }

        private BestieCoordinator coordinator(final BestieGitService git) {
            final var mapper = (JsonMapper) Proxy.newProxyInstance(
                    JsonMapper.class.getClassLoader(),
                    new Class<?>[] {JsonMapper.class},
                    (proxy, method, arguments) -> {
                        if (raceReceipt
                                && method.getName().equals("toBytes")
                                && arguments != null
                                && arguments[0] instanceof Map<?, ?> payload
                                && Boolean.TRUE.equals(payload.get("deleted"))) {
                            raceReceipt = false;
                            casRaces++;
                            support.journal()
                                    .commit(
                                            "competing-cleanup-write",
                                            support.journal().snapshot().revision(),
                                            "unrelated-safety",
                                            "other",
                                            support.mapper().toBytes(Map.of("version", 1)));
                        }
                        try {
                            return method.invoke(support.mapper(), arguments);
                        } catch (final InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            return new BestieCoordinator(
                    journal,
                    mapper,
                    support.clock(),
                    () -> {
                        throw new AssertionError("No scheduler in cleanup fixture");
                    },
                    authority,
                    workers,
                    new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry() {})),
                    1,
                    16,
                    (admitted, registration, authenticator, revision) -> new WorkerReportProtocol(
                            new WorkerProtocol.Launch(1, "unused", "credential", "owner-boot", "run", "attempt", 1, 0),
                            budget,
                            new ReportOutputService(reports, budget, support.clock()),
                            directory.resolve("stage"),
                            new ReportOutputService.OutputContext(
                                    true,
                                    "/reports",
                                    ReportService.MEDIA_TYPE,
                                    4096,
                                    100000,
                                    5,
                                    2000,
                                    null,
                                    "http-disabled"),
                            Set.of(),
                            authenticator,
                            revision),
                    git,
                    TestBestieEmitter.DISCARD);
        }

        private void assertShutdownFenced() {
            assertFalse(coordinator.snapshot().closed());
            assertThrows(BestieJournal.JournalException.class, coordinator::acquireServingOwnership);
            try {
                assertFalse(exchange(WorkerProtocol.Operation.REPORT_SUBMIT).allowed());
            } catch (final BestieJournal.JournalException cleanupUnresolved) {
                // Denied dispatch also retries common close; failed cleanup must still remain pending.
                assertEquals(0, receipts());
            }
            assertEquals(
                    PendingReason.OWNER_UNAVAILABLE,
                    coordinator.reportPrivacyCancellation(request()).reason());
            final var retained = records.read().state().runs().get("run");
            assertTrue(retained.claimsHeld());
            assertTrue(retained.cancelRequested());
            assertFalse(coordinator.serviceGate().workerKnownClosed("attempt", 1));
        }

        private void terminal() {
            // Authoritative retained terminal fixture, NOT a worker/Git resource-closure receipt.
            final var retained = records.read().state().runs().get("run");
            records.publish(
                    support.journal().snapshot().revision(),
                    new Commit(
                            Map.of(
                                    "run",
                                    new Run(
                                            retained.id(),
                                            retained.spec(),
                                            retained.source(),
                                            retained.intent(),
                                            RunStatus.SUCCEEDED,
                                            retained.generation(),
                                            retained.invocation(),
                                            false,
                                            retained.cancelRequested(),
                                            retained.attempt(),
                                            retained.boot(),
                                            retained.pid(),
                                            retained.processStart(),
                                            retained.leaseUntil(),
                                            retained.invocationDeadline(),
                                            retained.nextEligible(),
                                            retained.outcome(),
                                            retained.checkpoints(),
                                            retained.reason())),
                            Map.of(),
                            Map.of(),
                            Map.of()));
        }

        private WorkerProtocol.Reply exchange(final WorkerProtocol.Operation operation) {
            final var completion = operation == WorkerProtocol.Operation.COMPLETE
                    ? new WorkerProtocol.Completion(
                            new TaskOutcome(
                                    TaskOutcome.Status.COMPLETED, "Done", List.of(), List.of(), null, null, null),
                            Map.of(),
                            true,
                            true)
                    : null;
            final var submission = operation == WorkerProtocol.Operation.REPORT_SUBMIT
                    ? new WorkerReportProtocol.Submission("result", "<p>Result</p>", "Title", "Summary", null)
                    : null;
            return workers.handler.apply(new WorkerProtocol.Request(
                    1,
                    "credential",
                    "owner-boot",
                    "run",
                    "attempt",
                    1,
                    support.journal().snapshot().revision(),
                    1,
                    operation.name(),
                    operation,
                    123,
                    "process-start",
                    null,
                    0,
                    0,
                    completion,
                    submission));
        }

        private void submit() {
            final var reply = exchange(WorkerProtocol.Operation.REPORT_SUBMIT);
            assertTrue(reply.allowed(), reply.code());
            assertEquals(WorkerReportProtocol.Status.COMMITTED, reply.report().status());
        }

        private Path stage() throws Exception {
            try (final var files = Files.list(directory.resolve("stage"))) {
                stagePath = files.findFirst().orElseThrow();
                return stagePath;
            }
        }

        private long receipts() {
            return support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("report-staging-cleanup"))
                    .count();
        }

        private String cleanupBlob() {
            final var binding = claimDigest(support.mapper()
                    .toString(List.of(
                            "report-staging-cleanup-v1",
                            "run",
                            1,
                            1,
                            "attempt",
                            BestieConfigurationFingerprint.digest(support.mapper(), run.spec()))));
            return claimDigest(support.mapper().toString(Map.of("version", 1, "binding", binding, "deleted", true)));
        }

        private void fence() {
            final var snapshot = support.journal().snapshot();
            final var reportId = reports.list().getFirst().reportId();
            final var sequence = snapshot.entries().stream()
                    .filter(entry ->
                            entry.kind().equals("report") && entry.entityId().equals(reportId))
                    .findFirst()
                    .orElseThrow()
                    .sequence();
            final var publication = new ReportReferences(support.journal(), support.mapper())
                    .publication(reports, reportId, sequence, snapshot.revision());
            final var specification = BestieConfigurationFingerprint.digest(support.mapper(), run.spec());
            intent = new ReportPrivacyService.Intent(
                    1,
                    "live-report-intent",
                    "owner-digest",
                    "arguments-digest",
                    support.journal().snapshot().revision(),
                    reports.list().getFirst().reportId(),
                    publication,
                    List.of(),
                    "run",
                    1,
                    1,
                    specification,
                    new BestieOwnedSessionPurge.TaskSelection(specification, List.of(), true));
            records.fenceReportRun(support.journal().snapshot().revision(), intent);
        }

        private CancellationRequest request() {
            return new CancellationRequest(
                    claimDigest("report-purge-cancel:" + intent.identity()),
                    "run",
                    1,
                    "attempt",
                    intent.specification());
        }

        private ReportPrivacyService privacy() {
            return new ReportPrivacyService(
                    support.journal(),
                    support.mapper(),
                    reports,
                    new InboxService(
                            support.journal(),
                            support.mapper(),
                            support.clock(),
                            support.scanner(),
                            Duration.ofSeconds(20)),
                    new BestieOwnedSessionPurge(
                            new KnowledgeRecords(support.journal(), support.mapper()), coordinator.serviceGate()),
                    coordinator::reportPrivacyCancellation);
        }

        @Override
        public void close() {
            failWrites = false;
            try (support;
                    final var owned = coordinator) {
                // No worker, network listener or service was started by the captured handler.
                assertFalse(owned.serviceGate().workerKnownClosed("attempt", 1));
            }
        }
    }

    private static final class Harness implements AutoCloseable {
        private final ArtifactTestSupport support;
        private final CoordinatorRecords records;
        private final CountingWorkers workers;
        private final BestieCoordinator coordinator;
        private final Run run;
        private final ReportPrivacyService.Intent intent;

        private Harness(final Path directory) {
            support = new ArtifactTestSupport(directory);
            records = new CoordinatorRecords(support.journal(), support.mapper());
            workers = new CountingWorkers(directory);
            final var limits = new RunBudgetLedger.Limits("2100-01-01T00:00:00Z", 3, 10, 1000, 1000, 10);
            final var spec = new RunSpec(
                    "task",
                    "task-v1",
                    "configuration-v1",
                    null,
                    Map.of(),
                    Map.of("policy", "pin"),
                    List.of("exclusive-resource"),
                    "1970-01-01T00:00:00Z",
                    limits,
                    "task",
                    "owner task");
            run = new Run(
                    "run",
                    spec,
                    "manual",
                    "admission",
                    RunStatus.RECONCILIATION_REQUIRED,
                    1,
                    1,
                    true,
                    false,
                    "attempt",
                    "owner-boot",
                    123,
                    "process-start",
                    "2100-01-01T00:00:00Z",
                    "2100-01-01T00:00:00Z",
                    null,
                    new TaskOutcome(TaskOutcome.Status.FAILED, null, List.of(), List.of(), null, null, null),
                    Map.of(),
                    "effects-unconfirmed");
            publish(run);
            new RunBudgetLedger(support.journal(), support.clock()).open("budget", "run", limits);
            final var specification = BestieConfigurationFingerprint.digest(support.mapper(), spec);
            intent = new ReportPrivacyService.Intent(
                    1,
                    "report-owner-intent",
                    "owner-digest",
                    "arguments-digest",
                    support.journal().snapshot().revision(),
                    "report",
                    new ReportReferences.Publication(
                            1,
                            "publication",
                            List.of("report-digest"),
                            new ReportService.Context("task", "run", "g1-i1", "attempt", "task-v1")),
                    List.of(),
                    "run",
                    1,
                    1,
                    specification,
                    new BestieOwnedSessionPurge.TaskSelection(specification, List.of(), true));
            coordinator = new BestieCoordinator(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    () -> {
                        throw new AssertionError("Privacy reconciliation must not load a catalog");
                    },
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final CoordinatorModels.Catalog catalog,
                                final String taskId,
                                final TaskDefinition task,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Privacy reconciliation must not admit execution");
                        }

                        @Override
                        public void revalidate(final RunSpec admitted) {
                            throw new AssertionError("Privacy reconciliation must not grant execution authority");
                        }
                    },
                    workers,
                    new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry() {})),
                    1,
                    16,
                    null,
                    TestBestieEmitter.DISCARD);
        }

        private void publish(final Run value) {
            records.publish(
                    support.journal().snapshot().revision(),
                    new Commit(
                            Map.of("run", value),
                            Map.of(),
                            Map.of("existing-control-receipt", new CoordinatorModels.Receipt("cancel-binding", "run")),
                            Map.of()));
        }

        private void fence() {
            records.fenceReportRun(support.journal().snapshot().revision(), intent);
        }

        private CancellationRequest request() {
            return new CancellationRequest(
                    claimDigest("report-purge-cancel:" + intent.identity()),
                    "run",
                    1,
                    "attempt",
                    intent.specification());
        }

        @Override
        public void close() {
            try (support;
                    coordinator) {
                // The coordinator owns only the callback fixture, never a worker or listener.
            }
        }
    }

    private static final class CountingWorkers extends WorkerLauncher {
        private final Path home;
        private String currentBoot = "owner-boot";
        private int callbacks;
        private boolean failCallback;
        private boolean failClose;
        private int closes;
        private Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler;

        private CountingWorkers(final Path home) {
            super(null, null, null, null);
            this.home = home;
        }

        @Override
        public Path home() {
            return home;
        }

        @Override
        public void start(
                final Function<WorkerProtocol.Request, WorkerProtocol.Reply> callback,
                final Consumer<String> disconnected) {
            handler = callback;
        }

        @Override
        public void verifyOwnership() {
            // Captured trusted parent callback, no socket or worker process.
        }

        @Override
        public String boot() {
            return currentBoot;
        }

        @Override
        public void cancel(final String attempt) {
            assertEquals("attempt", attempt);
            callbacks++;
            if (failCallback) {
                throw new IllegalStateException("callback unavailable");
            }
        }

        @Override
        public void reconcileClosures() {
            // No launched process; deliberately no positive closure proof.
        }

        @Override
        public CompletableFuture<Void> onExit() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            // No resources allocated by the null-dependency launcher delegation constructor.
            closes++;
            if (failClose) {
                throw new IllegalStateException("worker teardown unavailable");
            }
        }
    }
}
