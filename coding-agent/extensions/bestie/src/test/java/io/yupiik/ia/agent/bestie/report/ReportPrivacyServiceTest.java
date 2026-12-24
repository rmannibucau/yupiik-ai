/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieReportPage;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReportPrivacyServiceTest {
    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(strings = {"journal-cas", "publication-cas", "reservation", "context", "attempt", "ambiguous-spec"})
    void refusalPrecedesAnyFenceOrDestruction(final String forgery) throws Exception {
        try (final var f = new Fixture()) {
            var revision = f.revision;
            var publication = f.publication;
            if (forgery.equals("journal-cas")) {
                revision--;
            } else if (forgery.equals("publication-cas")) {
                publication++;
            } else if (forgery.equals("reservation")) {
                f.records.commit(
                        "extra-charge",
                        f.records.revision(),
                        "run-report-budget",
                        "run",
                        new ReportRunBudget.Charge(f.context, 8192, 1, f.report.reportId()));
                revision = f.records.revision();
            } else if (forgery.equals("context")) {
                // A different report context is not authority to redirect the reserved producing run.
                final var other = new ReportService.Context("task", "run", "g1-i1", "wrong-attempt", "v1");
                final var id =
                        claimDigest("run:g1-i1:wrong-attempt:wrong-context").substring(0, 48);
                f.records.commit(
                        "wrong-charge",
                        f.records.revision(),
                        "run-report-budget",
                        "run",
                        new ReportRunBudget.Charge(other, 8192, 1, id));
                f.report = f.reports.publish(
                        "wrong-context",
                        f.records.revision(),
                        f.context,
                        "Report",
                        "Summary",
                        null,
                        "<html><body>Wrong context</body></html>".getBytes(UTF_8));
                // No matching charge for the actual publication; that absence must not be inferred away.
                publication = f.records.entries("report").getLast().sequence();
                revision = f.records.revision();
            } else if (forgery.equals("ambiguous-spec")) {
                final var original = f.coordinator.read().state().runs().get("run");
                final var duplicate = new CoordinatorModels.Run(
                        "ambiguous",
                        original.spec(),
                        original.source(),
                        original.intent(),
                        original.status(),
                        original.generation(),
                        original.invocation(),
                        original.claimsHeld(),
                        false,
                        original.attempt(),
                        original.boot(),
                        original.pid(),
                        original.processStart(),
                        original.leaseUntil(),
                        original.invocationDeadline(),
                        null,
                        original.outcome(),
                        original.checkpoints(),
                        original.reason());
                f.coordinator.publish(
                        f.records.revision(),
                        new CoordinatorModels.Commit(
                                Map.of("run", original, "ambiguous", duplicate), Map.of(), Map.of(), Map.of()));
                revision = f.records.revision();
            } else {
                final var original = f.coordinator.read().state().runs().get("run");
                final var changed = new CoordinatorModels.Run(
                        original.id(),
                        original.spec(),
                        original.source(),
                        original.intent(),
                        original.status(),
                        2,
                        original.invocation(),
                        original.claimsHeld(),
                        false,
                        "new-attempt",
                        original.boot(),
                        original.pid(),
                        original.processStart(),
                        original.leaseUntil(),
                        original.invocationDeadline(),
                        null,
                        original.outcome(),
                        original.checkpoints(),
                        original.reason());
                f.coordinator.publish(
                        f.records.revision(),
                        new CoordinatorModels.Commit(Map.of("run", changed), Map.of(), Map.of(), Map.of()));
                revision = f.records.revision();
            }
            final var before = f.records.revision();
            final var expected = revision;
            final var selected = publication;
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.service.purge("owner", "request", f.report.reportId(), expected, selected));
            assertEquals(before, f.records.revision());
            assertTrue(f.records.entries("run-privacy-fence").isEmpty());
            assertEquals(0, f.callbacks.get());
            assertTrue(new String(f.reports.content(f.report.reportId()), UTF_8).contains("body"));
            assertTrue(Files.readString(f.file).contains("private task output"));
        }
    }

    @Test
    void liveTranscriptAndInterruptedCallbackRemainPendingThenClosedCopiesCompleteAfterRestart() throws Exception {
        try (final var f = new Fixture()) {
            final var initialRaw = Files.readString(f.file);
            f.callbackAvailable = false;
            final var pending = f.purge();
            assertEquals("pending", pending.status());
            assertEquals("owner-unavailable", pending.participants().get("cancellation"));
            assertTrue(pending.participants().get("transcripts").contains("task creation or closure"));
            assertEquals(initialRaw, Files.readString(f.file));
            assertThrows(BestieJournal.JournalException.class, () -> f.reports.content(f.report.reportId()));
            assertTrue(f.records.entries("report-purge-complete").isEmpty());
            final var fenced = f.coordinator.read().state().runs().get("run");
            assertTrue(fenced.cancelRequested());
            assertTrue(fenced.claimsHeld());
            assertEquals(RunStatus.RUNNING, fenced.status());
            assertTrue(fenced.checkpoints().isEmpty());
            // Live writers may finish an already-owned append: final boundaries must not be frozen early.
            f.session
                    .evidenceAppender(f.session.id())
                    .accept(SessionEntry.of(2, "assistant", "late private output", null, null));
            f.session.close();
            Files.copy(f.file, Path.of(f.file + ".bak"));
            final var raw = Files.readString(f.file);
            f.callbackAvailable = true;
            final var restartedJournal = new BestieJournal(home.resolve("journal"));
            final var restartedRecords = new KnowledgeRecords(restartedJournal, f.support.mapper());
            final var restartedTranscripts = BestieOwnedSessionPurge.forFileStore(restartedRecords, f.gate, f.store);
            final var restarted = new ReportPrivacyService(
                    restartedJournal, f.support.mapper(), f.reports, f.inbox, restartedTranscripts, f::cancel);
            final var complete = restarted.purge("owner", "request", f.report.reportId(), f.revision, f.publication);
            assertEquals("complete", complete.status(), complete.toString());
            assertEquals("", Files.readString(f.file));
            assertEquals("", Files.readString(Path.of(f.file + ".bak")));
            assertEquals(1, restartedRecords.entries("report-purge-complete").size());
            assertTrue(f.inbox.list("owner", false, false).isEmpty());
            Files.writeString(f.file, raw);
            assertEquals(complete, restarted.purge("owner", "request", f.report.reportId(), f.revision, f.publication));
            assertEquals("", Files.readString(f.file), "Completed retries positively recheck controlled copies");
            assertTrue(f.callbacks.get() >= 3, "A cancel receipt must never skip callback reconciliation on retry");
            assertEquals(1, f.records.entries("run-report-budget").size(), "Purge never refunds consumption");
            assertTrue(
                    f.records.entries("learning-source").stream().allMatch(f.records::available),
                    "Report-origin cleanup does not revoke canonical source/knowledge authority");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "unknown-copy", "staging", "scope-change", "import-alias", "dependent-copy"})
    void realParticipantDebtCannotBecomeCompletion(final String reason) throws Exception {
        try (final var f = new Fixture()) {
            if (!reason.equals("live") && !reason.equals("scope-change")) {
                f.session.close();
            }
            if (reason.equals("unknown-copy")) {
                Files.writeString(Path.of(f.file + ".unknown"), "unknown controlled representation");
            }
            f.stagingComplete = !reason.equals("staging");
            if (reason.equals("dependent-copy")) {
                f.support
                        .journal()
                        .commitDependent(
                                "dependent-copy",
                                f.records.revision(),
                                "unknown-projection",
                                "dependent",
                                "dependent controlled bytes".getBytes(UTF_8),
                                Set.copyOf(
                                        f.records.entries("report").getFirst().digests()));
            }
            if (reason.equals("import-alias")) {
                final var registration = new LearningSources(f.records, f.support.mapper()).get(f.session.sourceId());
                f.records.commit(
                        "alias",
                        f.records.revision(),
                        "learning-source",
                        "imported-alias",
                        new LearningSources.Registration(
                                "imported-alias",
                                registration.rootId(),
                                registration.root(),
                                registration.session(),
                                registration.project(),
                                LearningSources.Purpose.HISTORICAL,
                                registration.authorizationRevision(),
                                registration.policy(),
                                false,
                                true,
                                registration.inherited(),
                                registration.boundaries()));
            }
            f.revision = f.records.revision();
            if (reason.equals("scope-change")) {
                // Freeze a live selection first, then introduce an unqualified new root identity.
                assertEquals("pending", f.purge().status());
                f.session.close();
                final var proof = f.records
                        .latest("task-transcript-owner", f.session.id(), BestieTaskTranscriptPurge.Ownership.class)
                        .orElseThrow();
                f.records.commit("unqualified-root", f.records.revision(), "task-transcript-owner", "new-root", proof);
            }

            final var pending = f.purge();
            assertEquals("pending", pending.status());
            assertTrue(f.records.entries("report-purge-complete").isEmpty());
            if (reason.equals("staging")) {
                assertEquals("STAGING_UNRESOLVED", pending.participants().get("staging"));
                assertEquals("complete", pending.participants().get("transcripts"));
            } else if (reason.equals("dependent-copy")) {
                assertEquals(
                        "dependent-owner-unqualified", pending.participants().get("dependentProjections"));
                assertEquals("complete", pending.participants().get("transcripts"));
            } else {
                assertNotEquals("complete", pending.participants().get("transcripts"));
            }
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.service.purge("owner", "request", f.report.reportId(), f.revision + 1, f.publication));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.service.purge("owner", "request", "other-report", f.revision, f.publication));
        }
    }

    @Test
    void participantInventoryIsDurableBeforeCancellationAndKnownRootsAreNotUnknownDebt() throws Exception {
        try (final var f = new Fixture()) {
            f.session.close();
            f.revision = f.records.revision();
            final var service = new ReportPrivacyService(
                    f.support.journal(), f.support.mapper(), f.reports, f.inbox, f.transcripts, request -> {
                        final var entries = f.records.entries("report-purge-dependent-manifest");
                        assertEquals(1, entries.size(), "Inventory must precede even cancellation/staging cleanup");
                        final var manifest =
                                f.records.read(entries.getFirst(), ReportPrivacyService.DependentManifest.class);
                        assertEquals(
                                Set.of("runCopies", "reportContent", "inbox"),
                                manifest.roots().stream()
                                        .map(ReportPrivacyService.ParticipantRoot::participant)
                                        .collect(toSet()));
                        assertTrue(manifest.unsupportedKinds().isEmpty());
                        assertTrue(f.support.journal().snapshot().entries().stream()
                                .noneMatch(e -> e.operation() == BestieJournal.Operation.PURGE_INTENT));
                        return f.cancel(request);
                    });
            final var result = service.purge("owner", "request", f.report.reportId(), f.revision, f.publication);
            assertEquals("complete", result.status(), result.toString());
            assertEquals(1, f.callbacks.get());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "run-content, unknown-projection",
        "coordinator-retention-content, unknown-projection",
        "inbox-content, unknown-projection",
        "run-content, inbox-content",
        "inbox-content, run-content",
        "run-content, report"
    })
    void participantRootDependentDebtSurvivesExclusionRetryAndRestart(final String rootKind, final String dependentKind)
            throws Exception {
        try (final var f = new Fixture()) {
            f.session.close();
            ReportPrivacyTestSupport.run(f.support, home, "unrelated");
            if (rootKind.equals("coordinator-retention-content")) {
                f.records.commit(
                        "retained-selected-copy", f.records.revision(), rootKind, "run", Map.of("selected", "prose"));
            }
            final var parent = f.records.entries(rootKind).stream()
                    .filter(e -> e.entityId()
                            .equals(
                                    rootKind.equals("inbox-content")
                                            ? PrivateArtifacts.transactionKey("run-inbox", "run")
                                            : "run"))
                    .findFirst()
                    .orElseThrow();
            final var dependent = f.support
                    .journal()
                    .commitDependent(
                            "unknown-selected-" + rootKind,
                            f.records.revision(),
                            dependentKind,
                            "selected-dependent",
                            ("selected dependent " + rootKind).getBytes(UTF_8),
                            Set.copyOf(parent.digests()));
            final var physicalProjection = home.resolve("unknown-" + rootKind + ".projection");
            Files.writeString(physicalProjection, "unjoined physical selected copy");
            final var unrelated = f.records.entries("run-content").stream()
                    .filter(e -> e.entityId().equals("unrelated"))
                    .findFirst()
                    .orElseThrow();
            final var unrelatedDependent = f.support
                    .journal()
                    .commitDependent(
                            "unknown-unrelated",
                            f.records.revision(),
                            "unrelated-projection",
                            "unrelated",
                            "unrelated controlled bytes".getBytes(UTF_8),
                            Set.copyOf(unrelated.digests()));
            f.revision = f.records.revision();
            final var initial = f.purge();
            assertEquals("pending", initial.status(), initial.toString());
            assertEquals("dependent-owner-unqualified", initial.participants().get("dependentProjections"));
            assertEquals(
                    List.of(dependentKind),
                    f.service.requests(f.report.reportId()).getFirst().get("unjoinedDependentKinds"));
            for (final var participant :
                    List.of("runCopies", "reportContent", "reportProjections", "inbox", "transcripts")) {
                assertEquals("complete", initial.participants().get(participant), participant);
            }
            assertTrue(f.support.journal().snapshot().exclusions().containsAll(dependent.digests()));
            assertThrows(BestieJournal.JournalException.class, () -> f.reports.content(f.report.reportId()));
            assertTrue(f.records.entries("report-purge-complete").isEmpty());
            assertEquals("unjoined physical selected copy", Files.readString(physicalProjection));

            final var manifestEntry =
                    f.records.entries("report-purge-dependent-manifest").getFirst();
            assertTrue(
                    manifestEntry.sequence()
                            < f.support.journal().snapshot().entries().stream()
                                    .filter(e -> e.operation() == BestieJournal.Operation.PURGE_INTENT)
                                    .mapToLong(BestieJournal.Entry::sequence)
                                    .min()
                                    .orElseThrow(),
                    "The inventory must be durable before the first destructive purge");
            final var manifest = f.support
                    .mapper()
                    .fromBytes(
                            ReportPrivacyService.DependentManifest.class,
                            f.support.journal().readBlob(manifestEntry.digests().getFirst()));
            assertTrue(manifest.roots().stream()
                    .anyMatch(r -> r.sequence() == parent.sequence()
                            && r.participant().equals(rootKind.equals("inbox-content") ? "inbox" : "runCopies")));
            assertTrue(manifest.digests().containsAll(dependent.digests()));
            assertFalse(manifest.digests().stream().anyMatch(unrelatedDependent.digests()::contains));
            assertEquals(List.of(dependentKind), manifest.unsupportedKinds());
            assertEquals(initial, f.purge());
            assertEquals(
                    List.of(dependentKind),
                    f.service.requests(f.report.reportId()).getFirst().get("unjoinedDependentKinds"));

            // A new current run is not an implicit new participant in the immutable report selection.
            ReportPrivacyTestSupport.run(f.support, home, "new-current");
            final var restartedJournal = new BestieJournal(home.resolve("journal"));
            final var restartedRecords = new KnowledgeRecords(restartedJournal, f.support.mapper());
            final var restarted = new ReportPrivacyService(
                    restartedJournal,
                    f.support.mapper(),
                    f.reports,
                    new InboxService(
                            restartedJournal,
                            f.support.mapper(),
                            f.support.clock(),
                            f.support.scanner(),
                            Duration.ofDays(1)),
                    BestieOwnedSessionPurge.forFileStore(restartedRecords, f.gate, f.store),
                    f::cancel);
            final var retried = restarted.purge("owner", "request", f.report.reportId(), f.revision, f.publication);
            assertEquals("pending", retried.status());
            assertEquals("dependent-owner-unqualified", retried.participants().get("dependentProjections"));
            assertEquals(
                    List.of(dependentKind),
                    restarted.requests(f.report.reportId()).getFirst().get("unjoinedDependentKinds"));
            assertTrue(restartedRecords.entries("report-purge-complete").isEmpty());
            assertEquals("unjoined physical selected copy", Files.readString(physicalProjection));
            final var current = new CoordinatorRecords(restartedJournal, f.support.mapper())
                    .read()
                    .state();
            assertEquals(
                    "private checkpoint",
                    current.runs().get("unrelated").checkpoints().get("checkpoint"));
            assertEquals(
                    "private checkpoint",
                    current.runs().get("new-current").checkpoints().get("checkpoint"));
            assertTrue(restartedRecords.available(unrelated));
            assertTrue(restartedRecords.available(unrelatedDependent));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"fence", "progress-before-receipt"})
    void atomicIntentFenceRecoveryAndFirstDeliverySuppressionPreserveUnrelatedRun(final String boundary)
            throws Exception {
        try (final var f = new Fixture()) {
            f.session.close();
            final var unrelated = ReportPrivacyTestSupport.run(f.support, home, "unrelated");
            final var selected = f.coordinator.read().state().runs().get("run");
            final var revision = f.records.revision();
            final var publication = new ReportReferences(f.support.journal(), f.support.mapper())
                    .publication(f.reports, f.report.reportId(), f.publication, revision);
            final var spec = BestieConfigurationFingerprint.digest(f.support.mapper(), selected.spec());
            final var intent = new ReportPrivacyService.Intent(
                    1,
                    claimDigest("owner\nrequest"),
                    claimDigest("owner"),
                    claimDigest("PURGE\n" + f.report.reportId() + "\n" + revision + "\n" + f.publication),
                    revision,
                    f.report.reportId(),
                    publication,
                    publication.digests(),
                    "run",
                    1,
                    1,
                    spec,
                    f.transcripts.selectTask(spec));
            f.coordinator.fenceReportRun(revision, intent); // Simulate process loss immediately after this one commit.
            if (boundary.equals("progress-before-receipt")) {
                f.records.commit(
                        "interrupted-progress",
                        f.records.revision(),
                        "report-purge-progress",
                        intent.identity(),
                        new ReportPrivacyService.Progress(
                                intent.identity(),
                                intent.reportId(),
                                "complete",
                                Map.of(
                                        "fence",
                                        "complete",
                                        "runCopies",
                                        "complete",
                                        "reportContent",
                                        "complete",
                                        "inbox",
                                        "complete",
                                        "transcripts",
                                        "complete",
                                        "cancellation",
                                        "requested",
                                        "staging",
                                        "complete"),
                                f.records.revision() + 1));
                assertTrue(f.records.entries("report-purge-complete").isEmpty());
            }
            assertTrue(f.coordinator.read().state().runs().get("run").cancelRequested());
            final var beforeRead = f.records.revision();
            assertEquals(
                    "pending", f.service.status(f.report.reportId()).getFirst().status());
            assertEquals(beforeRead, f.records.revision(), "Reading an incomplete operation cannot run recovery");
            try (final var emitter = f.support.container().lookup(EventSender.class)) {
                final var delivery = new BestieRunDelivery(
                        f.support.journal(), f.support.mapper(), f.inbox, f.support.clock(), emitter.instance());
                assertEquals(
                        BestieRunDelivery.Status.SUPPRESSED,
                        delivery.deliver("run").status());
            }
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.inbox.put(
                            "forged-delivery",
                            f.records.revision(),
                            "new-inbox",
                            0,
                            new InboxService.Content("run", "status", "running", false, List.of(), List.of()),
                            null));
            assertEquals("complete", f.service.recover(1).getFirst().status());
            final var retained = f.coordinator.read().state().runs().get("unrelated");
            assertFalse(retained.cancelRequested());
            assertEquals(unrelated.checkpoints(), retained.checkpoints());
            assertEquals("", Files.readString(f.file));
        }
    }

    @Test
    void selectedClosedTaskChildCopiesAreRedactedWithoutRevokingInputs() throws Exception {
        try (final var f = new Fixture()) {
            Files.writeString(home.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
            final var profile = new BestieProductProfile(
                    home.resolve("ordinary"),
                    home.resolve("ordinary/configuration.json"),
                    home,
                    home.resolve("configuration.json"));
            final var children = new BestieChildSessions(
                    f.records,
                    new BestieKnowledgeService(f.records),
                    new LearningSources(f.records, f.support.mapper()),
                    f.store,
                    f.support.mapper(),
                    f.support.clock(),
                    new BestieConfigurationService(
                            profile,
                            f.support.mapper(),
                            new BestieRuntimeConfiguration(
                                    f.configuration.storageHome(), f.configuration.memory(), f.configuration.skills())),
                    profile,
                    new BestieExecutions());
            final var childScope = f.session.child("runtime-child", "child-turn");
            try (final var history = children.open(
                    new SubagentSessionHook.Origin(
                            f.session.id(),
                            "runtime-child",
                            "child-turn",
                            home,
                            new ChatSettings("p", "m", null, null),
                            "invocation"),
                    childScope)) {
                history.append(SessionEntry.of(2, "assistant", "private child output", null, null, null));
            }
            final var source = new LearningSources(f.records, f.support.mapper())
                    .all().stream()
                            .filter(s -> s.purpose() == LearningSources.Purpose.SUBAGENT)
                            .findFirst()
                            .orElseThrow();
            final var child = f.store.path(source.session());
            final var backup = Path.of(child + ".bak");
            Files.copy(child, backup);
            f.session.close();
            final var unrelated = f.store.create();
            f.store.append(unrelated, SessionEntry.of(3, "user", "unrelated owner text", null, null));
            final var raw = Files.readString(f.store.path(unrelated));
            f.revision = f.records.revision();
            final var complete = f.purge();
            assertEquals("complete", complete.status(), complete.toString());
            assertEquals("", Files.readString(child));
            assertEquals("", Files.readString(backup));
            assertEquals(raw, Files.readString(f.store.path(unrelated)));
            final var scope = f.service.requests(f.report.reportId()).getFirst();
            assertEquals(
                    complete,
                    f.service.purge(
                            "owner",
                            (String) scope.get("requestIdentity"),
                            f.report.reportId(),
                            Long.parseLong((String) scope.get("originalRevision")),
                            Long.parseLong((String) scope.get("publicationRevision"))));
            assertThrows(
                    SecurityException.class,
                    () -> f.service.purge(
                            "forged-owner",
                            complete.requestIdentity(),
                            f.report.reportId(),
                            f.revision,
                            f.publication));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "unknown-field", "progress-state"})
    void unknownIntentSchemaIsHeldInsteadOfBeingReinterpreted(final String schema) throws Exception {
        try (final var f = new Fixture()) {
            assertEquals("pending", f.purge().status());
            final var kind = schema.equals("progress-state") ? "report-purge-progress" : "run-privacy-fence";
            final var fence = f.records.entries(kind).getFirst();
            final var original = (Map<?, ?>) f.support
                    .mapper()
                    .fromBytes(
                            Object.class,
                            f.support.journal().readBlob(fence.digests().getFirst()));
            final var unknown = new LinkedHashMap<String, Object>();
            original.forEach((key, value) -> unknown.put((String) key, value));
            if (schema.equals("version")) {
                unknown.put("version", 2);
            } else if (schema.equals("progress-state")) {
                unknown.put("status", "future-state");
            } else {
                unknown.put("newParticipant", "unqualified");
            }
            f.records.commit("unknown-schema", f.records.revision(), kind, fence.entityId(), unknown);
            final var revision = f.records.revision();
            final var callbacks = f.callbacks.get();
            assertThrows(BestieJournal.JournalException.class, () -> f.service.recover(1));
            assertEquals(callbacks, f.callbacks.get());
            assertEquals(revision, f.records.revision());
            assertTrue(f.records.entries("report-purge-complete").isEmpty());
        }
    }

    @Test
    void recoveryUsesFenceOrderAndLatestMetadataWithinTheLimit() throws Exception {
        try (final var f = new Fixture()) {
            final var first = f.purge();
            assertEquals("pending", first.status());
            final var firstFence = f.records.entries("run-privacy-fence").getFirst();
            final var intent = f.support
                    .mapper()
                    .fromBytes(
                            ReportPrivacyService.Intent.class,
                            f.support.journal().readBlob(firstFence.digests().getFirst()));
            final var second = claimDigest("second-intent");
            f.records.commit(
                    "other-fence", f.records.revision(), "run-privacy-fence", "other", Map.of("generation", 1));
            f.records.commit(
                    "second-fence",
                    f.records.revision(),
                    "run-privacy-fence",
                    intent.runId(),
                    new ReportPrivacyService.Intent(
                            intent.version(),
                            second,
                            intent.ownerDigest(),
                            intent.arguments(),
                            intent.originalRevision(),
                            intent.reportId(),
                            intent.publication(),
                            intent.dependentDigests(),
                            intent.runId(),
                            intent.generation(),
                            intent.invocation(),
                            intent.specification(),
                            intent.transcripts()));
            f.records.commit("bad-second-progress", f.records.revision(), "report-purge-progress", second, Map.of());
            // A complete progress PUT without a completion receipt still needs recovery.
            writeCompleteProgress(f, first.requestIdentity());
            final var callbacks = f.callbacks.get();
            assertThrows(IllegalArgumentException.class, () -> f.service.recover(0));
            assertThrows(IllegalArgumentException.class, () -> f.service.recover(65));
            assertEquals(
                    List.of(first.requestIdentity()),
                    f.service.recover(1).stream()
                            .map(ReportPrivacyService.Progress::requestIdentity)
                            .toList());
            assertEquals(callbacks + 1, f.callbacks.get());

            writeCompleteProgress(f, first.requestIdentity());
            f.records.commit(
                    "first-completion",
                    f.records.revision(),
                    "report-purge-complete",
                    first.requestIdentity(),
                    Map.of("scope", "fixture"));
            // Latest PUT wins, and a pending progress PUT does not read its completion payload.
            f.records.commit(
                    "second-progress",
                    f.records.revision(),
                    "report-purge-progress",
                    second,
                    new ReportPrivacyService.Progress(second, f.report.reportId(), "pending", Map.of(), 0));
            f.records.commit(
                    "bad-second-completion", f.records.revision(), "report-purge-complete", second, List.of(1));
            assertEquals(
                    List.of(second),
                    f.service.recover(1).stream()
                            .map(ReportPrivacyService.Progress::requestIdentity)
                            .toList());
            assertEquals(callbacks + 2, f.callbacks.get());

            f.records.commit(
                    "first-pending-again",
                    f.records.revision(),
                    "report-purge-progress",
                    first.requestIdentity(),
                    first);
            final var recovery = new ReportPrivacyService(
                    f.support.journal(), f.support.mapper(), f.reports, f.inbox, f.transcripts, request -> {
                        final var result = f.cancel(request);
                        writeCompleteProgress(f, second);
                        f.records.commit(
                                "second-completion",
                                f.records.revision(),
                                "report-purge-complete",
                                second,
                                Map.of("scope", "fixture"));
                        return result;
                    });
            assertEquals(
                    List.of(first.requestIdentity()),
                    recovery.recover(64).stream()
                            .map(ReportPrivacyService.Progress::requestIdentity)
                            .toList(),
                    "Selection after a resume must see the callback's newer metadata");
            assertEquals(callbacks + 3, f.callbacks.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"run-privacy-fence", "report-purge-progress", "report-purge-complete"})
    void recoveryRejectsExcludedMetadataInsteadOfTreatingItAsMissing(final String kind) throws Exception {
        try (final var f = new Fixture()) {
            final var pending = f.purge();
            assertEquals("pending", pending.status());
            writeCompleteProgress(f, pending.requestIdentity());
            f.records.commit(
                    "completion",
                    f.records.revision(),
                    "report-purge-complete",
                    pending.requestIdentity(),
                    Map.of("scope", "fixture"));
            final var entry = f.records.entries(kind).getLast();
            f.support.journal().purge("exclude-metadata", f.records.revision(), Set.copyOf(entry.digests()));
            final var callbacks = f.callbacks.get();
            final var revision = f.records.revision();
            final var failure = assertThrows(BestieJournal.JournalException.class, () -> f.service.recover(1));
            assertEquals("revoked", failure.code());
            assertEquals(callbacks, f.callbacks.get());
            assertEquals(revision, f.records.revision());
        }
    }

    @Test
    void recoveryDoesNotReadUnselectedJournalBlobs() throws Exception {
        try (final var f = new Fixture()) {
            final var entry = f.records.commit("unrelated", f.records.revision(), "unrelated", "fixture", Map.of());
            final var path =
                    home.resolve("journal/blobs").resolve(entry.digests().getFirst());
            final var original = Files.readAllBytes(path);
            try {
                Files.writeString(path, "corrupt");
                final var revision = f.records.revision();
                f.service.recover(1);
                assertEquals(0, f.callbacks.get());
                assertEquals(revision, f.records.revision());
                assertThrows(BestieJournal.JournalException.class, f.support.journal()::verifyIntegrity);
            } finally {
                Files.write(path, original); // Fixture shutdown legitimately revalidates the journal.
            }
        }
    }

    private void writeCompleteProgress(final Fixture f, final String identity) {
        final var revision = f.records.revision();
        f.records.commit(
                "fixture-progress-" + revision,
                revision,
                "report-purge-progress",
                identity,
                new ReportPrivacyService.Progress(identity, f.report.reportId(), "complete", Map.of(), revision + 1));
    }

    @Test
    void ordinaryDeleteDoesNotFenceOrCancelTheProducingRun() throws Exception {
        try (final var f = new Fixture()) {
            final var owner = new BestieManagement.Owner("owner");
            final var page = new BestieReportPage(
                    owner,
                    f.support.journal(),
                    f.reports,
                    f.service,
                    id -> new ReportHttpService.Location(id, null, "offline", true));
            final var result = page.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "reports",
                                    BestieManagement.Action.DELETE,
                                    f.report.reportId(),
                                    Long.toString(f.revision),
                                    Long.toString(f.publication),
                                    "delete",
                                    true,
                                    Map.of()))
                    .toCompletableFuture()
                    .join();
            assertEquals("deleted", result.status());
            assertEquals(0, f.callbacks.get());
            assertTrue(f.records.entries("run-privacy-fence").isEmpty());
            assertFalse(f.coordinator.read().state().runs().get("run").cancelRequested());
            assertEquals(
                    "private checkpoint",
                    f.coordinator.read().state().runs().get("run").checkpoints().get("checkpoint"));
            assertTrue(Files.readString(f.file).contains("private task output"));
            assertFalse(f.inbox.list("owner", false, false).isEmpty());
        }
    }

    @Test
    void failedReportProjectionRepairStaysPendingAfterBytesAreExcluded() throws Exception {
        try (final var f = new Fixture()) {
            f.session.close();
            final var index = home.resolve("state/reports.json");
            Files.delete(index);
            Files.createDirectory(index);
            final var blocker = index.resolve("blocker");
            Files.writeString(blocker, "fixture-owned projection blocker");
            f.revision = f.records.revision();
            final var pending = f.purge();
            assertEquals("pending", pending.status());
            assertEquals("complete", pending.participants().get("reportContent"));
            assertNotEquals("complete", pending.participants().get("reportProjections"));
            assertTrue(f.records.entries("report-purge-complete").isEmpty());
            assertThrows(BestieJournal.JournalException.class, () -> f.reports.content(f.report.reportId()));
            Files.delete(blocker);
            Files.delete(index);
            final var complete = f.purge();
            assertEquals("complete", complete.status(), complete.toString());
            assertFalse(
                    Files.exists(home.resolve("reports/tasks/task/runs/run/" + f.report.reportId() + "/index.html")));
        }
    }

    private final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support = new ArtifactTestSupport(home);
        private final KnowledgeRecords records = new KnowledgeRecords(support.journal(), support.mapper());
        private final CoordinatorRecords coordinator = new CoordinatorRecords(support.journal(), support.mapper());
        private final ServiceAdmissionGate gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
        private final InboxService inbox = ReportPrivacyTestSupport.inbox(support);
        private final ReportService reports = support.reports(home, ArtifactTestSupport.budget());
        private final AtomicInteger callbacks = new AtomicInteger();
        private final BestieTaskSessions.Session session;
        private final BestieKnowledgeAdapter adapter;
        private final FileSessionStore store;
        private final CodingAgentConfiguration configuration;
        private final BestieOwnedSessionPurge transcripts;
        private final ReportPrivacyService service;
        private final Path file;
        private final ReportService.Context context =
                new ReportService.Context("task", "run", "g1-i1", "attempt", "v1");
        private ReportService.Reference report;
        private long revision;
        private final long publication;
        private boolean callbackAvailable = true;
        private boolean stagingComplete = true;

        private Fixture() throws Exception {
            configuration = support.mapper()
                    .fromString(
                            CodingAgentConfiguration.class,
                            support.mapper()
                                    .toString(Map.of(
                                            "storageHome",
                                            home.toString(),
                                            "workingDir",
                                            home.toString(),
                                            "memory",
                                            Map.of("mode", "AUTO"),
                                            "skills",
                                            Map.of("enabled", false))));
            store = new FileSessionStore(configuration, support.mapper(), support.clock());
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, support.mapper());
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var policy = new KnowledgePolicy(List.of(
                    new KnowledgePolicy.Binding("owner", "1", List.of(destination), true, true, Long.MAX_VALUE)));
            final var item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "human", "Input knowledge remains usable", home.toString()),
                            policy,
                            destination,
                            support.clock().instant())
                    .itemId();
            final var pin = knowledge.pin(
                    "pin",
                    "task-pin",
                    home.toString(),
                    "",
                    destination,
                    Set.of(item),
                    24000,
                    support.clock().instant());
            adapter = testAdapter(knowledge, records, support.clock(), () -> BestieKnowledgeService.Mode.OFF);
            final var bound = adapter.bind(pin, home, "admitted", "invocation", policy, null);
            final var run = ReportPrivacyTestSupport.run(support, home, "run");
            final var sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    support.mapper(),
                    support.clock(),
                    (spec, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
            session = sessions.open(run.spec(), bound, new ChatSettings("p", "m", null, null), () -> true);
            Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
            session.evidenceAppender(session.id())
                    .accept(SessionEntry.of(1, "assistant", "private task output", null, null));
            file = store.path(session.id());
            ReportPrivacyTestSupport.reserve(support, context, "publish");
            report = reports.publish(
                    "publish",
                    records.revision(),
                    context,
                    "Report",
                    "Summary",
                    null,
                    "<html><body>private report output</body></html>".getBytes(UTF_8));
            inbox.put(
                    "delivery",
                    records.revision(),
                    PrivateArtifacts.transactionKey("run-inbox", "run"),
                    0,
                    new InboxService.Content(
                            "run", "private delivery", "running", false, List.of(report.reportId()), List.of()),
                    null);
            publication = records.entries("report").getFirst().sequence();
            revision = records.revision();
            transcripts = BestieOwnedSessionPurge.forFileStore(records, gate, store);
            service = new ReportPrivacyService(
                    support.journal(), support.mapper(), reports, inbox, transcripts, this::cancel);
        }

        private ReportPrivacyService.Cancellation cancel(final ReportPrivacyService.CancellationRequest request) {
            callbacks.incrementAndGet();
            assertEquals("run", request.runId());
            assertEquals(1, request.generation());
            assertEquals("attempt", request.attemptId());
            // A different thread must acquire home exclusion: cancellation is not invoked under that lock.
            try (final var executor = Executors.newSingleThreadExecutor()) {
                assertEquals(
                        Boolean.TRUE,
                        executor.submit(() -> transcripts.exclusive(() -> true)).get(5, TimeUnit.SECONDS));
            } catch (final Exception failure) {
                throw new AssertionError("Cancellation lock order inverted", failure);
            }
            if (!callbackAvailable) {
                throw new IllegalStateException("simulated owner loss after receipt");
            }
            return new ReportPrivacyService.Cancellation(
                    true,
                    stagingComplete,
                    stagingComplete
                            ? ReportPrivacyService.PendingReason.NONE
                            : ReportPrivacyService.PendingReason.STAGING_UNRESOLVED);
        }

        private ReportPrivacyService.Progress purge() {
            return service.purge("owner", "request", report.reportId(), revision, publication);
        }

        @Override
        public void close() {
            try (support;
                    adapter) {
                session.close();
            }
        }
    }
}
