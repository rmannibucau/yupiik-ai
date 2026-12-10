/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LearningSourceRegistrationViewTest {
    @Test
    void onePreflightForEmptyAndPopulatedRegistriesWithOneAndFourRetainedDocuments(@TempDir final Path directory)
            throws IOException {
        for (final var populated : List.of(false, true)) {
            for (final var size : List.of(1, 4)) {
                try (final var f = new Fixture(directory.resolve("registry-" + populated + "-" + size))) {
                    final var references = new ArrayList<String>();
                    for (var i = 0; i < size; i++) {
                        references.add(f.knowledge
                                .remember(
                                        KnowledgeRecords.transaction(),
                                        f.records.revision(),
                                        new BestieKnowledgeService.HumanInstruction(
                                                "owner-" + i, "Prefer focused tests " + i + ".", "owner-global"),
                                        f.policy,
                                        f.destination,
                                        f.support.clock().instant())
                                .itemId());
                    }
                    if (populated) {
                        final var prior = f.register("root", "prior", f.emptyExposure("prior"));
                        for (var i = 0; i < size; i++) {
                            f.sources.exposure(
                                    KnowledgeRecords.transaction(),
                                    f.records.revision(),
                                    prior,
                                    LearningSources.recordDigest("user", "entry-" + i),
                                    new LearningSources.Exposure(references, List.of(), "prior", "turn-" + i, false),
                                    f.policy);
                        }
                    }
                    final var inherited = new LearningSources.Exposure(references, List.of(), "task", "turn", false);
                    final var revision = f.records.revision();
                    f.reset();
                    final var id = f.register("root", "task", inherited, revision);
                    assertEquals(1, f.preflights, "Old registration required seven-plus recovery boundaries");
                    assertEquals(4, f.preflightSyncs, "Keep every ordinary namespace durability barrier");
                    assertEquals(1, f.provenances, "Provenance is still a separate fresh read");
                    assertEquals(1, f.publications, "Dependent publication still enters the writer boundary");
                    assertEquals(KnowledgeCatalog.claimDigest("root\ntask"), id);
                    final var registration = f.sources.get(id);
                    assertEquals("project", registration.project());
                    assertEquals(LearningSources.Purpose.TASK, registration.purpose());
                    assertEquals("authorization", registration.authorizationRevision());
                    assertEquals(inherited, registration.inherited());
                    assertTrue(registration.eligible());
                    assertFalse(registration.historical());
                    assertTrue(registration.policy().bindings().stream()
                            .anyMatch(b -> b.policyId().equals(LearningSources.SOURCE_BINDING_PREFIX + id)));
                    assertTrue(registration.policy().bindings().stream()
                            .anyMatch(b -> b.policyId().equals("policy")));
                    final var transcript = f.root.resolve("task.jsonl");
                    Files.writeString(
                            transcript,
                            f.support.mapper().toString(SessionEntry.of(0, "user", "Keep tests focused.", null, null))
                                    + "\n");
                    Files.setLastModifiedTime(transcript, FileTime.fromMillis(0));
                    final var discovery = f.sources.discover(f.support.clock().instant(), Duration.ZERO);
                    assertTrue(discovery.issues().isEmpty());
                    assertEquals(1, discovery.snapshots().size());
                    final var snapshot = discovery.snapshots().getFirst();
                    assertEquals(registration, snapshot.registration());
                    assertEquals(1, snapshot.records().size());
                    assertEquals(
                            "Keep tests focused.", snapshot.records().getFirst().text());
                    assertEquals(inherited, snapshot.records().getFirst().exposure());
                }
            }
        }
    }

    @Test
    void trackingIsNotLearningConsentAndNextCallSeesNewRegistration(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var revision = f.records.revision();
            f.reset();
            final var id = f.sources.registerOwnedTaskTrace(
                    "trace", revision, f.root, "trace", "project", f.policy, f.emptyExposure("trace"));
            assertEquals(1, f.preflights);
            final var registration = f.sources.get(id);
            assertFalse(registration.eligible());
            assertEquals("owned-tasks", registration.rootId());
            assertEquals("tracking-only", registration.authorizationRevision());
            assertEquals(LearningSources.Purpose.TASK, registration.purpose());
            f.reject("Source is already registered; change eligibility explicitly", "owned-tasks", "trace");
            final var next = f.register("root", "next", f.emptyExposure("next"));
            assertNotNull(f.sources.get(next));
            f.reject("Source is already registered; change eligibility explicitly", "root", "next");
        }
    }

    @Test
    void expiryFencesTargetAndPhysicalReuseEvenWhenFenceContentIsExcluded(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "session", f.emptyExposure("session"));
            f.sources.expire(f.records.revision(), id, f.support.clock().instant());
            final var expiry = f.records.entries("learning-source-expired").getFirst();
            f.records.purge("exclude-expiry", f.records.revision(), Set.copyOf(expiry.digests()));
            assertTrue(f.sources.expired(id));
            assertFalse(f.sources.get(id).eligible());
            f.reject("Source expired permanently", "root", "session");
            f.reject("Physical source expired permanently", "other-root", "session");
        }
    }

    @Test
    void excludedRevocationIsNotANewPhysicalExpiryRule(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "session", f.emptyExposure("session"));
            f.sources.revoke("revoke", f.records.revision(), id);
            final var revocation =
                    f.records.entries("learning-source-revocation").getFirst();
            f.records.purge("exclude-revocation", f.records.revision(), Set.copyOf(revocation.digests()));
            assertFalse(f.sources.expired(id));
            assertFalse(f.sources.get(id).eligible());
            f.reject("Source is already registered; change eligibility explicitly", "root", "session");
            assertNotNull(f.sources.get(f.register("other-root", "session", f.emptyExposure("session"))));
        }
    }

    @Test
    void latestLiveReplacementControlsPhysicalExpiryRatherThanEveryHistoricalRoot(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = "history";
            f.seed(id, "session", f.root.toString(), "old");
            f.seed(id, "session", f.root.resolve("elsewhere").toString(), "latest");
            f.records.commit("expiry", f.records.revision(), "learning-source-expired", id, Map.of());
            // The latest live registration moved the physical identity away from this root.
            assertNotNull(f.sources.get(f.register("root", "session", f.emptyExposure("session"))));
            final var latest = f.records.entries("learning-source").stream()
                    .filter(e -> e.entityId().equals(id))
                    .toList()
                    .getLast();
            f.records.purge("exclude-latest", f.records.revision(), Set.copyOf(latest.digests()));
            assertEquals("old", f.sources.get(id).authorizationRevision());
            f.reject("Physical source expired permanently", "other-root", "session");
        }
    }

    @Test
    void capacityCountsLatestLiveEntitiesNotHistoryOrExcludedEntries(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            for (var i = 0; i < 511; i++) {
                f.seed("seed-" + i, "seed-" + i, f.root.toString(), "first");
            }
            f.seed("seed-0", "seed-0", f.root.toString(), "replacement");
            final var excluded = f.seed("excluded", "excluded", f.root.toString(), "excluded");
            f.records.purge("exclude-source", f.records.revision(), Set.copyOf(excluded.digests()));
            assertEquals(511, f.sources.all().size());
            assertEquals("replacement", f.sources.get("seed-0").authorizationRevision());
            f.register("root", "last-slot", f.emptyExposure("last-slot"));
            assertEquals(512, f.sources.all().size());
            f.reject("Source registry capacity exhausted", "root", "overflow");
        }
    }

    @Test
    void malformedLiveRegistrationFailsButExcludedMalformedBytesAreNotDecoded(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var malformed = f.journal.commit(
                    "malformed",
                    f.records.revision(),
                    "learning-source",
                    "bad",
                    "not-json".getBytes(StandardCharsets.UTF_8));
            final var before = f.journal.snapshot();
            f.reset();
            assertThrows(
                    RuntimeException.class,
                    () -> f.register("root", "target", f.emptyExposure("target"), before.revision()));
            assertEquals(1, f.preflights);
            assertEquals(0, f.provenances);
            assertEquals(before, f.journal.snapshot(), "Malformed live data must not publish anything");
            f.records.purge("exclude-bad", before.revision(), Set.copyOf(malformed.digests()));
            assertNotNull(f.sources.get(f.register("root", "target", f.emptyExposure("target"))));
        }
    }

    @Test
    void unselectedMalformedDataIsNotDecodedButUnselectedCorruptionStillFailsRecovery(@TempDir final Path directory)
            throws IOException {
        try (final var f = new Fixture(directory)) {
            final var unrelated = f.journal.commit(
                    "unrelated",
                    f.records.revision(),
                    "unselected",
                    "other",
                    "not-json".getBytes(StandardCharsets.UTF_8));
            f.register("root", "first", f.emptyExposure("first"));
            final var before = f.journal.snapshot();
            final var journalBytes = Files.readAllBytes(f.root.resolve("journal/journal.bin"));
            final var blob =
                    f.root.resolve("journal/blobs").resolve(unrelated.digests().getFirst());
            Files.writeString(blob, "corrupt", StandardOpenOption.TRUNCATE_EXISTING);
            final var revision = before.revision();
            f.reset();
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.register("root", "second", f.emptyExposure("second"), revision));
            assertEquals(1, f.preflights);
            assertEquals(0, f.provenances);
            assertArrayEquals(journalBytes, Files.readAllBytes(f.root.resolve("journal/journal.bin")));
            assertEquals("corrupt", Files.readString(blob), "Recovery must not repair or hide corrupt live content");
        }
    }

    @Test
    void staleCallerRevisionRejectsAtTheAuthoritativeWriterWithoutWrites(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var stale = f.records.revision();
            f.records.commit("competing", stale, "unselected", "other", Map.of());
            final var before = f.journal.snapshot();
            f.reset();
            final var failure = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.register("root", "target", f.emptyExposure("target"), stale));
            assertEquals("stale-revision", failure.code());
            assertEquals(1, f.preflights);
            assertEquals(1, f.provenances);
            assertEquals(before, f.journal.snapshot());
        }
    }

    @Test
    void interruptedDependencyPreparationCanResumeAtOriginalRevisionButNotPastAnotherWriter(
            @TempDir final Path directory) {
        for (final var competing : List.of(false, true)) {
            try (final var f = new Fixture(directory.resolve("pending-" + competing))) {
                final var document = f.knowledge
                        .remember(
                                KnowledgeRecords.transaction(),
                                f.records.revision(),
                                new BestieKnowledgeService.HumanInstruction(
                                        "owner", "Prefer focused registration tests.", "owner-global"),
                                f.policy,
                                f.destination,
                                f.support.clock().instant())
                        .itemId();
                final var exposure = new LearningSources.Exposure(List.of(document), List.of(), "task", "turn", false);
                final var setup = new LearningSources.Setup("root", "authorization", f.policy, true, false);
                final var revision = f.records.revision();
                f.failBlobSync = true;
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> f.sources.registerRealSession(
                                "retry-registration",
                                revision,
                                setup,
                                f.root,
                                "task",
                                "project",
                                LearningSources.Purpose.TASK,
                                exposure));
                final var pending = f.journal.snapshot();
                assertEquals(revision + 1, pending.revision());
                assertEquals(
                        BestieJournal.Operation.DEPENDENCIES,
                        pending.entries().getLast().operation());
                assertTrue(pending.entries().stream().noneMatch(e -> e.kind().equals("learning-source")));
                if (competing) {
                    f.records.commit("intervening", pending.revision(), "unrelated", "writer", Map.of());
                }
                final var restarted = new BestieJournal(f.root.resolve("journal"));
                final var sources =
                        new LearningSources(new KnowledgeRecords(restarted, f.support.mapper()), f.support.mapper());
                final var before = restarted.snapshot();
                if (competing) {
                    final var failure = assertThrows(
                            BestieJournal.JournalException.class,
                            () -> sources.registerRealSession(
                                    "retry-registration",
                                    revision,
                                    setup,
                                    f.root,
                                    "task",
                                    "project",
                                    LearningSources.Purpose.TASK,
                                    exposure));
                    assertEquals("stale-revision", failure.code());
                    assertEquals(before, restarted.snapshot());
                } else {
                    final var id = sources.registerRealSession(
                            "retry-registration",
                            revision,
                            setup,
                            f.root,
                            "task",
                            "project",
                            LearningSources.Purpose.TASK,
                            exposure);
                    assertEquals(KnowledgeCatalog.claimDigest("root\ntask"), id);
                    assertEquals(exposure, sources.get(id).inherited());
                    assertEquals(revision + 2, restarted.snapshot().revision());
                }
            }
        }
    }

    @Test
    void competingExpiryAfterPreflightIsRejectedByFreshWriterRevisionCheck(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "prior", f.emptyExposure("prior"));
            final var revision = f.records.revision();
            final var before = f.journal.snapshot();
            f.reset();
            // The first parent-directory sync in commitContent occurs before the OS writer lock.
            // The local lock is reentrant; a second handle can publish here without a thread or sleep.
            f.beforePublication =
                    () -> new KnowledgeRecords(new BestieJournal(f.root.resolve("journal")), f.support.mapper())
                            .commit("competing-expiry", revision, "learning-source-expired", id, Map.of());
            final var failure = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.register("root", "target", f.emptyExposure("target"), revision));
            assertEquals("stale-revision", failure.code());
            assertNull(f.beforePublication, "Competing writer actually ran");
            assertEquals(1, f.preflights);
            assertEquals(1, f.provenances);
            assertEquals(1, f.publications);
            final var after = f.journal.snapshot();
            assertEquals(before.revision() + 1, after.revision());
            assertEquals(
                    before.entries(),
                    after.entries().subList(0, before.entries().size()));
            assertEquals("competing-expiry", after.entries().getLast().transactionId());
            assertNull(f.sources.get(KnowledgeCatalog.claimDigest("root\ntarget")));
            f.reject("Physical source expired permanently", "other-root", "prior");
        }
    }

    @Test
    void excludedRegistrationIsSkippedButItsProvenanceStillPreventsResurrection(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "target", f.emptyExposure("target"));
            final var entry = f.records.entries("learning-source").getFirst();
            f.records.purge("exclude", f.records.revision(), Set.copyOf(entry.digests()));
            assertNull(f.sources.get(id));
            final var before = f.journal.snapshot();
            f.reset();
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.register("root", "target", f.emptyExposure("target"), before.revision()));
            assertEquals(1, f.preflights);
            assertEquals(1, f.provenances, "Excluded registration is not treated as a live duplicate");
            assertEquals(1, f.publications, "Unchanged dependent commit fences excluded parents");
            assertEquals(before, f.journal.snapshot());
        }
    }

    @Test
    void exposureUsesOnePreflightAndRetainsMergingPolicyAndWriterBoundaries(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "task", f.emptyExposure("task"));
            final var digest = LearningSources.recordDigest("user", "Keep tests focused.");
            final var restricted = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "restricted", "1", List.of(f.destination), false, false, Long.MAX_VALUE)));
            for (var i = 0; i < 4; i++) {
                final var revision = f.records.revision();
                f.reset();
                f.sources.exposure(
                        "exposure-" + i,
                        revision,
                        id,
                        digest,
                        new LearningSources.Exposure(List.of(), List.of(), "task", "turn-" + i, true),
                        restricted);
                assertEquals(1, f.preflights, "Old exposure required three preflight recoveries");
                assertEquals(4, f.preflightSyncs, "Keep every ordinary namespace durability barrier");
                assertEquals(1, f.provenances, "Provenance still has its own fresh recovery");
                assertEquals(1, f.publications, "Dependent writer validation is not part of the read view");
                final var registration = f.sources.get(id);
                assertEquals(1, registration.boundaries().size());
                assertEquals("turn-" + i, registration.boundaries().get(digest).turn());
                assertTrue(registration.boundaries().get(digest).independentWitness());
                assertTrue(registration.policy().bindings().stream()
                        .anyMatch(b -> b.policyId().equals("restricted") && !b.learningAllowed() && !b.reusable()));
                assertTrue(registration.policy().bindings().stream()
                        .anyMatch(b -> b.policyId().equals(LearningSources.SOURCE_BINDING_PREFIX + id)));
            }
        }
    }

    @Test
    void exposureRejectsExcludedExpiryButPreservesExcludedRevocationFence(@TempDir final Path directory) {
        for (final var expiry : List.of(false, true)) {
            try (final var f = new Fixture(directory.resolve("fence-" + expiry))) {
                final var id = f.register("root", "task", f.emptyExposure("task"));
                final var kind = expiry ? "learning-source-expired" : "learning-source-revocation";
                final var fence = f.records.commit("fence", f.records.revision(), kind, id, Map.of());
                f.records.purge("exclude-fence", f.records.revision(), Set.copyOf(fence.digests()));
                final var before = f.journal.snapshot();
                f.reset();
                if (expiry) {
                    final var failure = assertThrows(
                            IllegalArgumentException.class,
                            () -> f.sources.exposure(
                                    "exposure", before.revision(), id, "digest", f.emptyExposure("task"), f.policy));
                    assertEquals("Source expired permanently", failure.getMessage());
                    assertEquals(0, f.provenances);
                    assertEquals(0, f.publications);
                    assertEquals(before, f.journal.snapshot());
                } else {
                    f.sources.exposure("exposure", before.revision(), id, "digest", f.emptyExposure("task"), f.policy);
                    assertEquals(1, f.provenances);
                    assertEquals(1, f.publications);
                    assertFalse(f.sources.get(id).eligible(), "Exposure cannot resurrect a revoked source");
                }
                assertEquals(1, f.preflights);
                assertEquals(5, f.preflightSyncs, "Keep the deletion barrier for excluded content");
            }
        }
    }

    @Test
    void historicalMalformedRegistrationStillFailsAllGetAndExposureBeforePublication(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var malformed = f.journal.commit(
                    "malformed",
                    f.records.revision(),
                    "learning-source",
                    "history",
                    "not-json".getBytes(StandardCharsets.UTF_8));
            f.seed("history", "task", f.root.toString(), "valid-replacement");
            assertThrows(RuntimeException.class, f.sources::all);
            assertThrows(RuntimeException.class, () -> f.sources.get("history"));
            final var before = f.journal.snapshot();
            f.reset();
            assertThrows(
                    RuntimeException.class,
                    () -> f.sources.exposure(
                            "exposure", before.revision(), "history", "digest", f.emptyExposure("task"), f.policy));
            assertEquals(1, f.preflights);
            assertEquals(0, f.provenances);
            assertEquals(0, f.publications);
            assertEquals(before, f.journal.snapshot());
            f.records.purge("exclude-malformed", before.revision(), Set.copyOf(malformed.digests()));
            assertEquals("valid-replacement", f.sources.get("history").authorizationRevision());
            final var excluded = f.journal.snapshot();
            f.reset();
            final var failure = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.sources.exposure(
                            "exposure", excluded.revision(), "history", "digest", f.emptyExposure("task"), f.policy));
            assertEquals("revoked", failure.code(), "Skipping excluded bytes must not discard their provenance");
            assertEquals(1, f.preflights);
            assertEquals(1, f.provenances);
            assertEquals(1, f.publications);
            assertEquals(excluded, f.journal.snapshot());
        }
    }

    @Test
    void competingExpiryAfterExposurePreflightStillRejectsAtDependentWriter(@TempDir final Path directory) {
        try (final var f = new Fixture(directory)) {
            final var id = f.register("root", "task", f.emptyExposure("task"));
            final var before = f.journal.snapshot();
            f.reset();
            f.beforePublication =
                    () -> new KnowledgeRecords(new BestieJournal(f.root.resolve("journal")), f.support.mapper())
                            .commit("competing-expiry", before.revision(), "learning-source-expired", id, Map.of());
            final var failure = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> f.sources.exposure(
                            "exposure", before.revision(), id, "digest", f.emptyExposure("task"), f.policy));
            assertEquals("stale-revision", failure.code());
            assertNull(f.beforePublication, "Competing writer actually ran");
            assertEquals(1, f.preflights);
            assertEquals(1, f.provenances);
            assertEquals(1, f.publications);
            final var after = f.journal.snapshot();
            assertEquals(before.revision() + 1, after.revision());
            assertEquals(
                    before.entries(),
                    after.entries().subList(0, before.entries().size()));
            assertTrue(f.sources.get(id).boundaries().isEmpty());
            assertFalse(f.sources.get(id).eligible());
        }
    }

    @Test
    void exposurePendingDependenciesRetryAtOriginalRevisionButNotPastCompetingWriter(@TempDir final Path directory) {
        for (final var competing : List.of(false, true)) {
            try (final var f = new Fixture(directory.resolve("pending-exposure-" + competing))) {
                final var id = f.register("root", "task", f.emptyExposure("task"));
                final var revision = f.records.revision();
                f.failBlobSync = true;
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> f.sources.exposure(
                                "retry-exposure", revision, id, "digest", f.emptyExposure("task"), f.policy));
                final var pending = f.journal.snapshot();
                assertEquals(revision + 1, pending.revision());
                assertEquals(
                        BestieJournal.Operation.DEPENDENCIES,
                        pending.entries().getLast().operation());
                if (competing) {
                    f.records.commit("intervening", pending.revision(), "unrelated", "writer", Map.of());
                }
                final var restarted = new BestieJournal(f.root.resolve("journal"));
                final var sources =
                        new LearningSources(new KnowledgeRecords(restarted, f.support.mapper()), f.support.mapper());
                final var before = restarted.snapshot();
                if (competing) {
                    final var failure = assertThrows(
                            BestieJournal.JournalException.class,
                            () -> sources.exposure(
                                    "retry-exposure", revision, id, "digest", f.emptyExposure("task"), f.policy));
                    assertEquals("stale-revision", failure.code());
                    assertEquals(before, restarted.snapshot());
                    assertTrue(sources.get(id).boundaries().isEmpty());
                } else {
                    sources.exposure("retry-exposure", revision, id, "digest", f.emptyExposure("task"), f.policy);
                    assertEquals(revision + 2, restarted.snapshot().revision());
                    assertEquals(
                            f.emptyExposure("task"),
                            sources.get(id).boundaries().get("digest"));
                }
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Path root;
        private final ArtifactTestSupport support;
        private final BestieJournal journal;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final BestieKnowledgeService knowledge;
        private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
        private final KnowledgePolicy policy = new KnowledgePolicy(List.of(
                new KnowledgePolicy.Binding("policy", "revision", List.of(destination), true, true, Long.MAX_VALUE)));
        private int preflights;
        private int preflightSyncs;
        private int provenances;
        private int publications;
        private Runnable beforePublication;
        private boolean failBlobSync;

        private Fixture(final Path directory) {
            root = directory.toAbsolutePath().normalize();
            support = new ArtifactTestSupport(root.resolve("fixture"));
            journal = new BestieJournal(root.resolve("journal"), path -> {
                final var frames = StackWalker.getInstance().walk(stream -> stream.toList());
                final var registering = frames.stream()
                        .anyMatch(frame -> frame.getClassName().equals(LearningSources.class.getName())
                                && (frame.getMethodName().equals("register")
                                        || frame.getMethodName().equals("exposure")));
                final var committing = frames.stream()
                        .anyMatch(frame -> frame.getClassName().equals(LearningSources.class.getName())
                                && frame.getMethodName().equals("commitRegistration"));
                if (registering && !committing) {
                    preflightSyncs++;
                    if (path.equals(root)) {
                        preflights++;
                    }
                }
                if (registering && committing && path.equals(root)) {
                    final var publishing = frames.stream()
                            .anyMatch(frame -> frame.getClassName().equals(BestieJournal.class.getName())
                                    && frame.getMethodName().equals("commitContent"));
                    if (publishing) {
                        publications++;
                        final var callback = beforePublication;
                        beforePublication = null;
                        if (callback != null) {
                            callback.run();
                        }
                    } else {
                        provenances++;
                    }
                }
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
                if (failBlobSync
                        && path.equals(root.resolve("journal/blobs"))
                        && frames.stream()
                                .anyMatch(frame -> frame.getMethodName().equals("installBlob"))) {
                    failBlobSync = false;
                    throw new IOException("Interrupted after dependency receipt, before registration PUT");
                }
            });
            records = new KnowledgeRecords(journal, support.mapper());
            sources = new LearningSources(records, support.mapper());
            knowledge = new BestieKnowledgeService(records);
            records.revision(); // Initialize namespaces before measuring the normal four barriers.
        }

        private LearningSources.Exposure emptyExposure(final String session) {
            return new LearningSources.Exposure(List.of(), List.of(), session, "turn", true);
        }

        private String register(final String rootId, final String session, final LearningSources.Exposure exposure) {
            return register(rootId, session, exposure, records.revision());
        }

        private String register(
                final String rootId,
                final String session,
                final LearningSources.Exposure exposure,
                final long revision) {
            return sources.registerRealSession(
                    KnowledgeRecords.transaction(),
                    revision,
                    new LearningSources.Setup(rootId, "authorization", policy, true, false),
                    root,
                    session,
                    "project",
                    LearningSources.Purpose.TASK,
                    exposure);
        }

        private BestieJournal.Entry seed(
                final String id, final String session, final String physicalRoot, final String authorization) {
            return records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    "learning-source",
                    id,
                    new LearningSources.Registration(
                            id,
                            "seed-root",
                            physicalRoot,
                            session,
                            "project",
                            LearningSources.Purpose.TASK,
                            authorization,
                            policy,
                            true,
                            false,
                            emptyExposure(session),
                            Map.of()));
        }

        private void reject(final String message, final String rootId, final String session) {
            final var before = journal.snapshot();
            reset();
            final var failure = assertThrows(
                    IllegalArgumentException.class,
                    () -> register(rootId, session, emptyExposure(session), before.revision()));
            assertEquals(message, failure.getMessage());
            assertEquals(1, preflights);
            assertEquals(
                    before.exclusions().isEmpty() ? 4 : 5,
                    preflightSyncs,
                    "Retain the additional deletion barrier when exclusions exist");
            assertEquals(0, provenances);
            assertEquals(0, publications);
            assertEquals(before, journal.snapshot(), "Rejected preflight must not publish anything");
        }

        private void reset() {
            preflights = 0;
            preflightSyncs = 0;
            provenances = 0;
            publications = 0;
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
