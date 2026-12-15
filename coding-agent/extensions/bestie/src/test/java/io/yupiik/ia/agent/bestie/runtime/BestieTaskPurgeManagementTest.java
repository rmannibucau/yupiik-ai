/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskPurgeManagementTest {
    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(strings = {"forget", "revoke-source", "forget-interrupted", "revoke-source-interrupted"})
    void managementJoinsTaskReportAndBackupCleanupBeforeAcknowledgment(final String scenario) throws Exception {
        try (final var fixture = new Fixture()) {
            final var nestedCopies = fixture.createNestedChildCopies();
            fixture.session.close();
            final var originalTranscript = Files.readString(fixture.file);
            final var orphan = home.resolve("journal/blobs").resolve(claimDigest(originalTranscript));
            Files.writeString(orphan, originalTranscript);
            Files.setPosixFilePermissions(orphan, PosixFilePermissions.fromString("rw-------"));
            final var operation = scenario.replace("-interrupted", "");
            final var journal = fixture.support.journal();
            final var coordinator = new CoordinatorRecords(journal, fixture.support.mapper());
            final var run = new CoordinatorModels.Run(
                    "privacy-run",
                    fixture.spec,
                    "manual",
                    "intent",
                    RunStatus.RUNNING,
                    1,
                    1,
                    true,
                    false,
                    "attempt",
                    "boot",
                    123,
                    "start",
                    "lease",
                    "deadline",
                    null,
                    new TaskOutcome(
                            TaskOutcome.Status.COMPLETED,
                            "Derived task advice",
                            List.of(),
                            List.of(),
                            null,
                            "Private reasoning",
                            null),
                    Map.of("checkpoint", "Derived task advice"),
                    "running");
            coordinator.publish(
                    fixture.records.revision(),
                    new CoordinatorModels.Commit(
                            Map.of(run.id(), run),
                            Map.of(),
                            Map.of("request", new CoordinatorModels.Receipt("binding", run.id())),
                            Map.of()));
            final var runCopy = fixture.records.entries("run-content").getLast();
            final var runBackup = journal.createBackup(
                    "run-backup",
                    fixture.records.revision(),
                    "run-backup",
                    Set.copyOf(runCopy.digests()),
                    fixture.support.clock().instant(),
                    RetentionRules.defaults(),
                    null);
            final var parents = new HashSet<String>(
                    fixture.records.entries("knowledge-pin").getLast().digests());
            fixture.records.entries("learning-source").stream()
                    .filter(entry -> entry.entityId().equals(fixture.session.sourceId()))
                    .forEach(entry -> parents.addAll(entry.digests()));
            final var artifactHome = home.resolve("artifacts");
            final var reports = fixture.support.reports(artifactHome, ArtifactTestSupport.budget());
            final var report = reports.publishDependent(
                    "derived-report",
                    fixture.records.revision(),
                    new ReportService.Context("task", "run", "invocation", "attempt", "1"),
                    "Derived report",
                    "Task evidence",
                    null,
                    "<html><body><p>Derived task advice</p></body></html>".getBytes(StandardCharsets.UTF_8),
                    parents);
            final var projection =
                    artifactHome.resolve("reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            assertTrue(Files.isRegularFile(projection));
            final var backup = journal.createBackup(
                    "before-purge",
                    fixture.records.revision(),
                    "before-purge",
                    parents,
                    fixture.support.clock().instant(),
                    RetentionRules.defaults(),
                    null);
            final var backupDigest = backup.digests().getFirst();
            final var copiedBlob = home.resolve("journal/blobs").resolve(backupDigest);
            assertTrue(Files.isRegularFile(copiedBlob));
            final var interrupt = new AtomicBoolean(scenario.endsWith("-interrupted"));
            fixture.reconcile = () -> {
                if (interrupt.getAndSet(false)) {
                    throw new IllegalStateException("Projection participant interrupted");
                }
                reports.recover();
            };
            if (scenario.endsWith("-interrupted")) {
                assertThrows(IllegalStateException.class, () -> fixture.apply(operation));
                assertTrue(
                        fixture.records.entries("knowledge-management-receipt").isEmpty());
                assertTrue(Files.exists(projection), "No completion before the projection participant runs");
                assertThrows(BestieJournal.JournalException.class, () -> reports.content(report.reportId()));
            }
            final var receipt = fixture.apply(operation);
            assertEquals(operation, receipt.operation());
            assertEquals("", Files.readString(fixture.file));
            assertEquals("", Files.readString(fixture.backup));
            for (final var copy : nestedCopies) {
                assertEquals("", Files.readString(copy), "Nested child controlled copy: " + copy);
            }
            assertFalse(Files.exists(projection));
            assertFalse(Files.exists(copiedBlob));
            assertFalse(Files.exists(orphan), "Uncommitted final-name copies must be gone before acknowledgment");
            assertFalse(Files.exists(
                    home.resolve("journal/blobs").resolve(runCopy.digests().getFirst())));
            assertFalse(Files.exists(
                    home.resolve("journal/blobs").resolve(runBackup.digests().getFirst())));
            final var privacyRun = coordinator.read().state().runs().get(run.id());
            assertTrue(privacyRun.claimsHeld(), "Privacy does not prove termination or release safety claims");
            assertTrue(privacyRun.cancelRequested());
            assertEquals(RunStatus.RUNNING, privacyRun.status());
            assertNull(privacyRun.outcome().summary());
            assertNull(privacyRun.outcome().reason());
            assertTrue(privacyRun.checkpoints().isEmpty());
            assertThrows(BestieJournal.JournalException.class, () -> reports.content(report.reportId()));

            journal.checkpoint();
            final var recovered = new BestieJournal(home.resolve("journal"));
            final var restarted = new KnowledgeRecords(recovered, fixture.support.mapper());
            final var restartedReports = fixture.support.reports(artifactHome, ArtifactTestSupport.budget());
            fixture.reconcile = restartedReports::recover;
            final var management = fixture.management(restarted);
            // Closed transcript copies are rechecked by their owner on an identical retry.
            Files.writeString(fixture.file, originalTranscript);
            Files.writeString(fixture.backup, originalTranscript);
            assertEquals(
                    receipt,
                    "forget".equals(operation)
                            ? management.forget(fixture.intent, 0, fixture.item)
                            : management.revokeSource(fixture.intent, 0, fixture.session.sourceId(), true));
            final var restoredRun = new CoordinatorRecords(recovered, fixture.support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get(run.id());
            assertTrue(restoredRun.claimsHeld());
            assertTrue(restoredRun.cancelRequested());
            assertNull(restoredRun.outcome().summary());
            assertFalse(Files.exists(projection));
            assertEquals("", Files.readString(fixture.file));
            assertEquals("", Files.readString(fixture.backup));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> recovered.restoreBackup(
                            recovered.snapshot().revision(),
                            backupDigest,
                            fixture.support.clock().instant(),
                            RetentionRules.defaults()));
            restartedReports.recover();
            assertFalse(Files.exists(projection));
            assertFalse(Files.exists(copiedBlob));
            assertFalse(Files.exists(orphan), "Uncommitted final-name copies must be gone before acknowledgment");
            assertEquals("", Files.readString(fixture.file));
            assertEquals("", Files.readString(fixture.backup));
            for (final var copy : nestedCopies) {
                assertEquals("", Files.readString(copy), "Restart cannot restore a nested child copy: " + copy);
            }
            assertEquals(1, restarted.entries("knowledge-management-receipt").size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"forget", "revoke-source"})
    void unknownJournalCopyKeepsManagementPendingInsteadOfAcknowledgingErasure(final String operation)
            throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.session.close();
            final var unknown = home.resolve("journal/blobs/pending-unknown.blob");
            Files.writeString(unknown, "Unqualified controlled representation");
            Files.setPosixFilePermissions(unknown, PosixFilePermissions.fromString("rw-------"));
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, () -> fixture.apply(operation))
                            .code());
            assertTrue(fixture.records.entries("knowledge-management-receipt").isEmpty());
            assertEquals("Unqualified controlled representation", Files.readString(unknown));
            assertFalse(fixture.records.exclusions().isEmpty());
            Files.delete(unknown); // Simulate a separately qualified owner resolution, not automatic deletion.
            assertEquals(operation, fixture.apply(operation).operation());
            assertEquals("", Files.readString(fixture.file));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"forget", "revoke-source"})
    void managementRewritesRealClosedTaskAndBackupButPreservesUnrelatedAndImportedText(final String operation)
            throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.session.close();
            // This record has no dependency on the selected source or canonical item.
            fixture.store.append(fixture.session.id(), SessionEntry.of(2, "user", "unrelated", null, null));
            final var raw = Files.readString(fixture.file);
            final var unrelated = raw.lines()
                            .filter(line -> line.contains("unrelated"))
                            .findFirst()
                            .orElseThrow() + "\n";
            Files.writeString(fixture.backup, raw);
            final var imported = fixture.store.dir().resolve("ordinary-import.jsonl");
            Files.writeString(imported, raw);
            fixture.sources.importHistorical(
                    "import",
                    fixture.records.revision(),
                    new LearningSources.Setup("import", "1", fixture.policy, true, true),
                    fixture.store.dir(),
                    "ordinary-import",
                    home.toString());

            final var receipt = fixture.apply(operation);
            assertEquals(operation, receipt.operation());
            assertEquals(unrelated, Files.readString(fixture.file));
            assertEquals(unrelated, Files.readString(fixture.backup));
            assertEquals(raw, Files.readString(imported));
            assertEquals(receipt, fixture.apply(operation));
            assertEquals(
                    1, fixture.records.entries("knowledge-management-receipt").size());
            final var restored =
                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), fixture.support.mapper());
            final var restarted = fixture.management(restored);
            assertEquals(
                    receipt,
                    "forget".equals(operation)
                            ? restarted.forget(fixture.intent, 0, fixture.item)
                            : restarted.revokeSource(fixture.intent, 0, fixture.session.sourceId(), true));
            assertEquals(unrelated, Files.readString(fixture.file));
            assertEquals(unrelated, Files.readString(fixture.backup));
            assertEquals(raw, Files.readString(imported));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "resource-debt", "wrong-closure", "missing-owner", "import-alias", "unknown-copy"})
    void managementDoesNotAcknowledgeUnqualifiedTaskCleanup(final String reason) throws Exception {
        try (final var fixture = new Fixture()) {
            if ("resource-debt".equals(reason)) {
                fixture.unresolvedResources = true;
                fixture.session.toolResources().own(new TurnToolResources.Resource() {
                    @Override
                    public boolean terminated() {
                        return false;
                    }

                    @Override
                    public void close() {
                        throw new IllegalStateException("No positive resource receipt");
                    }
                });
                assertThrows(IllegalArgumentException.class, fixture.session::close);
            } else if (!"live".equals(reason)) {
                fixture.session.close();
            }
            switch (reason) {
                case "wrong-closure" -> {
                    final var proof = fixture.records
                            .latest(
                                    "task-transcript-owner",
                                    fixture.session.id(),
                                    BestieTaskTranscriptPurge.Ownership.class)
                            .orElseThrow();
                    fixture.records.commit(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            "task-transcript-closed",
                            fixture.session.id(),
                            new BestieTaskTranscriptPurge.Ownership(
                                    proof.rootDigest(),
                                    proof.sourceId(),
                                    proof.directoryKey(),
                                    "different",
                                    proof.fileKey()));
                }
                case "missing-owner" ->
                    fixture.records.purge(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            Set.copyOf(fixture.records
                                    .entries("task-transcript-owner")
                                    .getLast()
                                    .digests()));
                case "import-alias" ->
                    fixture.sources.importHistorical(
                            "alias",
                            fixture.records.revision(),
                            new LearningSources.Setup("alias", "1", fixture.policy, true, true),
                            fixture.store.dir(),
                            fixture.session.id(),
                            home.toString());
                case "unknown-copy" -> Files.writeString(Path.of(fixture.file + ".unknown"), "unknown copy");
                default -> {
                    // Live writer or failed resource closure above.
                }
            }
            final var raw = Files.readString(fixture.file);
            assertThrows(BestieOwnedSessionPurge.Pending.class, () -> fixture.apply("forget"));
            assertEquals(raw, Files.readString(fixture.file));
            assertEquals(raw, Files.readString(fixture.backup));
            assertTrue(fixture.records.entries("knowledge-management-receipt").isEmpty());
            assertFalse(
                    fixture.records.exclusions().isEmpty(), "Privacy exclusions must survive physical cleanup refusal");
            if ("live".equals(reason) || "unknown-copy".equals(reason)) {
                fixture.session.close();
                Files.deleteIfExists(Path.of(fixture.file + ".unknown"));
                final var restored =
                        new KnowledgeRecords(new BestieJournal(home.resolve("journal")), fixture.support.mapper());
                assertEquals(
                        "forget",
                        fixture.management(restored)
                                .forget(fixture.intent, restored.revision(), fixture.item)
                                .operation());
                assertEquals("", Files.readString(fixture.file));
                assertEquals("", Files.readString(fixture.backup));
                assertEquals(1, restored.entries("owned-session-purge-manifest").size());
            }
        }
    }

    private final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support = new ArtifactTestSupport(home);
        private final KnowledgeRecords records = new KnowledgeRecords(support.journal(), support.mapper());
        private final BestieKnowledgeService knowledge = new BestieKnowledgeService(records);
        private final LearningSources sources = new LearningSources(records, support.mapper());
        private final ServiceAdmissionGate gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
        private final KnowledgePolicy.Destination destination =
                new KnowledgePolicy.Destination("test", "exact-provider");
        private final KnowledgePolicy policy = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("owner", "1", List.of(destination), true, true, Long.MAX_VALUE)));
        private final BestieKnowledgeManagementService.OwnerIntent intent =
                new BestieKnowledgeManagementService.OwnerIntent("task-purge", "owner-purge");
        private final FileSessionStore store;
        private final BestieKnowledgeAdapter adapter;
        private final BestieTaskSessions.Session session;
        private final String item;
        private final Path file;
        private final Path backup;
        private boolean unresolvedResources;
        private Runnable reconcile = () -> {};
        private final RunSpec spec;
        private final CodingAgentConfiguration configuration;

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
            item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "human", "Prefer focused checks.", home.toString()),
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
            adapter = new BestieKnowledgeAdapter(
                    configuration, knowledge, records, support.clock(), () -> BestieKnowledgeService.Mode.OFF);
            final var bound = adapter.bind(pin, home, "admitted", "invocation", policy, null);
            final var task = support.mapper()
                    .fromString(
                            TaskDefinition.class,
                            support.mapper().toString(Map.of("project", home.toString(), "modelRef", "$p/m")));
            spec = new RunSpec(
                    "task",
                    "1",
                    "1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    support.clock().instant().toString(),
                    null,
                    "agent-task",
                    "");
            final var sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    support.mapper(),
                    support.clock(),
                    (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()));
            session = sessions.open(spec, bound, new ChatSettings("p", "m", null, null), () -> true);
            Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
            session.evidenceAppender(session.id())
                    .accept(SessionEntry.of(1, "assistant", "Derived task advice", null, null));
            file = store.path(session.id());
            backup = Path.of(file + ".bak");
            Files.copy(file, backup);
            assertEquals(
                    LearningSources.Purpose.TASK,
                    sources.get(session.sourceId()).purpose());
            assertTrue(sources.get(session.sourceId())
                    .boundaries()
                    .containsKey(LearningSources.recordDigest("assistant", "Derived task advice")));
        }

        private List<Path> createNestedChildCopies() throws Exception {
            Files.writeString(home.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
            final var childProfile = new BestieProductProfile(
                    home.resolve("ordinary"),
                    home.resolve("ordinary/configuration.json"),
                    home,
                    home.resolve("configuration.json"));
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    support.mapper(),
                    support.clock(),
                    new BestieConfigurationService(
                            childProfile,
                            support.mapper(),
                            new BestieRuntimeConfiguration(
                                    configuration.storageHome(), configuration.memory(), configuration.skills())),
                    childProfile);
            final var settings = new ChatSettings("p", "m", null, null);
            final var child = session.child("runtime-child", "child-turn", "untrusted-policy");
            try (final var history = children.open(new SubagentSessionHook.Origin(
                    session.id(),
                    "runtime-child",
                    "child-turn",
                    home,
                    settings,
                    CanonicalKnowledgeAccess.Selection.canonicalRequired(child)))) {
                history.append(SessionEntry.of(2, "assistant", "Derived child advice", null, null, null));
                final var grandchild = child.child("runtime-grandchild", "grandchild-turn", "untrusted-policy");
                try (final var nested = children.open(new SubagentSessionHook.Origin(
                        "runtime-child",
                        "runtime-grandchild",
                        "grandchild-turn",
                        home,
                        settings,
                        CanonicalKnowledgeAccess.Selection.canonicalRequired(grandchild)))) {
                    nested.append(SessionEntry.of(3, "assistant", "Derived grandchild advice", null, null, null));
                }
            }
            final var registered = sources.all().stream()
                    .filter(source -> source.purpose() == LearningSources.Purpose.SUBAGENT)
                    .toList();
            assertEquals(2, registered.size());
            final var result = new ArrayList<Path>();
            for (final var source : registered) {
                final var transcript = store.path(source.session());
                final var controlledBackup = Path.of(transcript + ".bak");
                assertTrue(Files.readString(transcript).contains("Derived"));
                Files.copy(transcript, controlledBackup);
                result.add(transcript);
                result.add(controlledBackup);
            }
            return List.copyOf(result);
        }

        private BestieKnowledgeManagementService management(final KnowledgeRecords selected) {
            return new BestieKnowledgeManagementService(
                    selected,
                    new BestieKnowledgeService(selected),
                    new LearningSources(selected, support.mapper()),
                    () -> reconcile.run(),
                    BestieOwnedSessionPurge.forFileStore(selected, gate, store));
        }

        private BestieKnowledgeManagementService.Receipt apply(final String operation) {
            final var management = management(records);
            return "forget".equals(operation)
                    ? management.forget(intent, records.revision(), item)
                    : management.revokeSource(intent, records.revision(), session.sourceId(), true);
        }

        @Override
        public void close() {
            try (support;
                    adapter) {
                // Failed resource closure intentionally has no positive receipt; its descriptor is already closed.
                if (unresolvedResources) {
                    assertThrows(IllegalArgumentException.class, session::close);
                } else {
                    session.close();
                }
            }
        }
    }
}
