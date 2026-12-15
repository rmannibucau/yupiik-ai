/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeOriginValidationTest {
    @ParameterizedTest
    @CsvSource({"review,1", "review,2", "revert,1", "revert,2", "invalidate,1", "invalidate,2", "forget,1", "forget,2"})
    void existingDocumentWriterRecoversExactPrefix(final String operation, final int prefix, @TempDir final Path home) {
        try (final var reference = new ArtifactTestSupport(home.resolve("reference"))) {
            final var expectedRecords = new KnowledgeRecords(reference.journal(), reference.mapper());
            seedExistingWriter(expectedRecords, operation);
            final var boundary = expectedRecords.revision();
            runExistingWriter(expectedRecords, operation);
            final var publicationEntry = expectedRecords.entries("canonical-publication").stream()
                    .filter(e -> e.sequence() > boundary)
                    .findFirst()
                    .orElseThrow();
            final var expected = expectedRecords.read(publicationEntry, BestieKnowledgeService.Publication.class);
            final var digest = expectedRecords.fingerprint(expected);
            for (final var restart : List.of(false, true)) {
                final var directory = home.resolve("retry-" + restart);
                try (final var support = new ArtifactTestSupport(directory)) {
                    final var prepared = new KnowledgeRecords(support.journal(), support.mapper());
                    seedExistingWriter(prepared, operation);
                    final var origin = expectedRecords.entries("canonical-origin").stream()
                            .filter(e -> e.sequence() > boundary)
                            .findFirst()
                            .orElseThrow();
                    prepared.commit(
                            origin.transactionId(), prepared.revision(), origin.kind(), origin.entityId(), digest);
                    if (prefix == 2) {
                        final var manifest = expectedRecords.entries("canonical-publication-manifest").stream()
                                .filter(e -> e.entityId().equals(digest))
                                .findFirst()
                                .orElseThrow();
                        prepared.commit(
                                manifest.transactionId(),
                                prepared.revision(),
                                manifest.kind(),
                                manifest.entityId(),
                                expectedRecords.read(manifest, BestieKnowledgeService.PublicationManifest.class));
                    }
                    support.journal().checkpoint();
                    final var records = restart
                            ? new KnowledgeRecords(new BestieJournal(directory.resolve("journal")), support.mapper())
                            : prepared;
                    final var knowledge = new BestieKnowledgeService(records);
                    final var revision = records.revision();
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> knowledge.provenance(Set.of(origin.entityId()), Set.of()));
                    assertEquals(revision, records.revision());
                    runExistingWriter(records, operation);
                    assertEquals(expected, knowledge.publication(expected.assessment()));
                    assertEquals(
                            1,
                            records.entries("canonical-origin").stream()
                                    .filter(e -> e.transactionId().equals(origin.transactionId()))
                                    .count());
                    assertEquals(
                            1,
                            records.entries("canonical-publication").stream()
                                    .filter(e -> e.digests().contains(digest))
                                    .count());
                }
            }
        }
    }

    private void seedExistingWriter(final KnowledgeRecords records, final String operation) {
        final var base = document("Existing writer document.");
        final var document = new BestieKnowledgeService.Document(
                base.id(),
                base.kind(),
                base.body(),
                base.scope(),
                base.applicability(),
                base.policy(),
                base.qualification(),
                false,
                operation.equals("review")
                        ? BestieKnowledgeService.State.PROPOSED
                        : BestieKnowledgeService.State.ACTIVE,
                List.of(),
                operation.equals("invalidate") ? Map.of("source/record", "old") : Map.of(),
                "fixture");
        KnowledgePublicationTestSupport.publish(
                records,
                "seed",
                "seed",
                new BestieKnowledgeService.Publication(
                        "seed",
                        operation.equals("forget") ? List.of(document, document("Forget target.")) : List.of(document)),
                Set.of());
    }

    private void runExistingWriter(final KnowledgeRecords records, final String operation) {
        final var knowledge = new BestieKnowledgeService(records);
        switch (operation) {
            case "review" ->
                knowledge.review(
                        "recover",
                        records.revision(),
                        document("Existing writer document.").id(),
                        true,
                        destination,
                        now);
            case "revert" -> knowledge.revertPublication("recover", records.revision(), "seed");
            case "invalidate" -> knowledge.invalidateContext("source", Map.of());
            case "forget" ->
                knowledge.forget(
                        "recover",
                        records.revision(),
                        document("Forget target.").id());
            default -> throw new IllegalArgumentException(operation);
        }
    }

    private final Instant now = Instant.ofEpochMilli(100);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("fixture", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, Long.MAX_VALUE)));

    @ParameterizedTest
    @CsvSource({
        "remember,1",
        "remember,2",
        "import,1",
        "import,2",
        "publish,1",
        "publish,2",
        "publish,3",
        "publish,4",
        "update,1",
        "update,2"
    })
    void exactWriterRecoversOnlyItsPreparationPrefix(final String writer, final int prefix, @TempDir final Path home) {
        try (final var reference = new ArtifactTestSupport(home.resolve("reference"))) {
            final var expectedRecords = new KnowledgeRecords(reference.journal(), reference.mapper());
            seedUpdate(writer, expectedRecords);
            final var expected = write(writer, expectedRecords, "exact");
            final var digest = expectedRecords.fingerprint(expected);
            final var origins = expectedRecords.entries("canonical-origin").stream()
                    .filter(e -> expectedRecords.read(e, String.class).equals(digest))
                    .toList();
            final var manifest =
                    expectedRecords.entries("canonical-publication-manifest").getLast();
            for (final var restart : List.of(false, true)) {
                final var directory = home.resolve("retry-" + restart);
                try (final var support = new ArtifactTestSupport(directory)) {
                    final var prepared = new KnowledgeRecords(support.journal(), support.mapper());
                    seedUpdate(writer, prepared);
                    for (final var origin : origins.subList(0, Math.min(prefix, origins.size()))) {
                        prepared.commit(
                                origin.transactionId(), prepared.revision(), origin.kind(), origin.entityId(), digest);
                    }
                    if (prefix > origins.size()) {
                        prepared.commit(
                                manifest.transactionId(),
                                prepared.revision(),
                                manifest.kind(),
                                manifest.entityId(),
                                expectedRecords.read(manifest, BestieKnowledgeService.PublicationManifest.class));
                    }
                    if (restart) {
                        support.journal().checkpoint();
                    }
                    final var records = restart
                            ? new KnowledgeRecords(new BestieJournal(directory.resolve("journal")), support.mapper())
                            : prepared;
                    final var knowledge = new BestieKnowledgeService(records);
                    final var id = origins.getFirst().entityId();
                    final var revision = records.revision();
                    assertThrows(IllegalArgumentException.class, () -> knowledge.provenance(Set.of(id), Set.of()));
                    assertThrows(IllegalArgumentException.class, () -> derive(knowledge, records, id));
                    assertEquals(revision, records.revision(), "Preparation cannot authorize derivation");
                    assertThrows(
                            BestieJournal.JournalException.class, () -> write(writer, records, "exact", revision - 1));
                    assertEquals(revision, records.revision(), "Stale retry must not complete preparation");
                    assertEquals(expected, write(writer, records, "exact"));
                    assertEquals(expected, knowledge.publication(expected.assessment()));
                    final var completed = records.entries("canonical-origin").stream()
                            .filter(e -> records.read(e, String.class).equals(digest))
                            .toList();
                    assertEquals(
                            origins.stream()
                                    .map(BestieJournal.Entry::transactionId)
                                    .toList(),
                            completed.stream()
                                    .map(BestieJournal.Entry::transactionId)
                                    .toList());
                    final var completedManifest =
                            records.entries("canonical-publication-manifest").getLast();
                    assertTrue(completed.stream().allMatch(e -> e.sequence() < completedManifest.sequence()));
                    assertEquals(
                            expectedRecords.read(manifest, BestieKnowledgeService.PublicationManifest.class),
                            records.read(completedManifest, BestieKnowledgeService.PublicationManifest.class));
                    assertEquals(
                            1,
                            records.entries("canonical-publication").stream()
                                    .filter(e -> e.digests().contains(digest))
                                    .count());
                    assertEquals(
                            Set.of(digest),
                            knowledge.provenance(Set.of(id), Set.of()).stream()
                                    .filter(digest::equals)
                                    .collect(Collectors.toSet()));
                    final var committedRevision = records.revision();
                    assertEquals(expected, write(writer, records, "exact"));
                    assertEquals(committedRevision, records.revision(), "Lost acknowledgment retry is read-only");
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"remember", "import", "publish", "update"})
    void anotherPublicationCannotRecoverAnOrphan(final String writer, @TempDir final Path home) {
        try (final var reference = new ArtifactTestSupport(home.resolve("reference"));
                final var support = new ArtifactTestSupport(home.resolve("retry"))) {
            final var expectedRecords = new KnowledgeRecords(reference.journal(), reference.mapper());
            seedUpdate(writer, expectedRecords);
            final var expected = write(writer, expectedRecords, "exact");
            final var digest = expectedRecords.fingerprint(expected);
            final var origin = expectedRecords.entries("canonical-origin").getLast();
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            seedUpdate(writer, records);
            records.commit(origin.transactionId(), records.revision(), origin.kind(), origin.entityId(), digest);
            final var revision = records.revision();
            assertThrows(IllegalArgumentException.class, () -> write(writer, records, "different-action"));
            assertEquals(revision, records.revision());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "origin-transaction",
                "origin-entity",
                "origin-digest",
                "origin-kind",
                "origin-excluded",
                "origin-order",
                "origin-gap",
                "extra-origin",
                "manifest-transaction",
                "manifest-entity",
                "manifest-digest",
                "manifest-members",
                "manifest-order",
                "manifest-early",
                "manifest-malformed",
                "manifest-excluded"
            })
    void invalidDeterministicPreparationIsRejectedBeforeAnyWrite(final String corruption, @TempDir final Path home) {
        try (final var reference = new ArtifactTestSupport(home.resolve("reference"));
                final var support = new ArtifactTestSupport(home.resolve("retry"))) {
            final var expectedRecords = new KnowledgeRecords(reference.journal(), reference.mapper());
            final var expected = write("publish", expectedRecords, "exact");
            final var digest = expectedRecords.fingerprint(expected);
            final var origins = expectedRecords.entries("canonical-origin");
            final var manifest =
                    expectedRecords.entries("canonical-publication-manifest").getFirst();
            final var value = expectedRecords.read(manifest, BestieKnowledgeService.PublicationManifest.class);
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            if (corruption.equals("manifest-early")) {
                records.commit(
                        manifest.transactionId(), records.revision(), manifest.kind(), manifest.entityId(), value);
            }
            final var ordered = new ArrayList<>(origins);
            if (corruption.equals("origin-order")) {
                Collections.reverse(ordered);
            }
            for (final var origin : ordered) {
                if (corruption.equals("origin-gap") && origin.equals(origins.getFirst())) {
                    continue;
                }
                final var first = origin.equals(origins.getFirst());
                records.commit(
                        first && corruption.equals("origin-transaction") ? "wrong" : origin.transactionId(),
                        records.revision(),
                        first && corruption.equals("origin-kind") ? "other-kind" : origin.kind(),
                        first && corruption.equals("origin-entity")
                                ? KnowledgeCatalog.claimDigest("other")
                                : origin.entityId(),
                        first && corruption.equals("origin-digest") ? KnowledgeCatalog.claimDigest("other") : digest);
            }
            if (corruption.equals("origin-excluded")) {
                records.purge(
                        "exclude",
                        records.revision(),
                        Set.copyOf(
                                records.entries("canonical-origin").getFirst().digests()));
            }
            if (corruption.equals("extra-origin")) {
                records.commit(
                        "extra", records.revision(), "canonical-origin", KnowledgeCatalog.claimDigest("extra"), digest);
            }
            if (corruption.startsWith("manifest-") && !corruption.equals("manifest-early")) {
                final var ids = new ArrayList<>(value.documentIds());
                if (corruption.equals("manifest-members")) {
                    ids.removeLast();
                } else if (corruption.equals("manifest-order")) {
                    Collections.reverse(ids);
                }
                final var entry = records.commit(
                        corruption.equals("manifest-transaction") ? "wrong" : manifest.transactionId(),
                        records.revision(),
                        manifest.kind(),
                        corruption.equals("manifest-entity") ? KnowledgeCatalog.claimDigest("other") : digest,
                        corruption.equals("manifest-malformed")
                                ? Map.of("documentIds", "invalid")
                                : new BestieKnowledgeService.PublicationManifest(
                                        corruption.equals("manifest-digest")
                                                ? KnowledgeCatalog.claimDigest("other")
                                                : digest,
                                        ids));
                if (corruption.equals("manifest-excluded")) {
                    records.purge("exclude", records.revision(), Set.copyOf(entry.digests()));
                }
            }
            support.journal().checkpoint();
            final var restored =
                    new KnowledgeRecords(new BestieJournal(home.resolve("retry/journal")), support.mapper());
            final var revision = restored.revision();
            assertThrows(RuntimeException.class, () -> write("publish", restored, "exact"));
            assertEquals(revision, restored.revision(), "Invalid preparation must not append missing witnesses");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"policy", "import-metadata", "document-set"})
    void changedPayloadCannotReuseExactPreparation(final String change, @TempDir final Path home) {
        final var writer =
                change.equals("policy") ? "remember" : change.equals("import-metadata") ? "import" : "publish";
        try (final var reference = new ArtifactTestSupport(home.resolve("reference"));
                final var support = new ArtifactTestSupport(home.resolve("retry"))) {
            final var expectedRecords = new KnowledgeRecords(reference.journal(), reference.mapper());
            final var expected = write(writer, expectedRecords, "exact");
            final var digest = expectedRecords.fingerprint(expected);
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            for (final var entry : expectedRecords.entries("canonical-origin")) {
                records.commit(entry.transactionId(), records.revision(), entry.kind(), entry.entityId(), digest);
            }
            final var manifest =
                    expectedRecords.entries("canonical-publication-manifest").getFirst();
            records.commit(
                    manifest.transactionId(),
                    records.revision(),
                    manifest.kind(),
                    manifest.entityId(),
                    expectedRecords.read(manifest, BestieKnowledgeService.PublicationManifest.class));
            support.journal().checkpoint();
            final var restored =
                    new KnowledgeRecords(new BestieJournal(home.resolve("retry/journal")), support.mapper());
            final var knowledge = new BestieKnowledgeService(restored);
            final var revision = restored.revision();
            assertThrows(IllegalArgumentException.class, () -> {
                if (change.equals("policy")) {
                    knowledge.remember(
                            "write-exact",
                            revision,
                            new BestieKnowledgeService.HumanInstruction(
                                    "exact", "Prefer focused checks.", "owner-global"),
                            new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                    "private", "changed", List.of(destination), true, true, Long.MAX_VALUE))),
                            destination,
                            now);
                } else if (change.equals("import-metadata")) {
                    knowledge.importMarkdown(
                            "write-exact",
                            revision,
                            new BestieKnowledgeService.TrustedImport(
                                    "exact",
                                    "different-selection",
                                    BestieKnowledgeService.Kind.MEMORY,
                                    "owner-global",
                                    "Prefer focused checks.",
                                    "Different applicability"),
                            policy,
                            destination,
                            now);
                } else {
                    final var document = expected.documents().getFirst();
                    knowledge.publish(
                            "write-exact",
                            revision,
                            "exact",
                            List.of(new BestieKnowledgeService.Candidate(
                                    document.kind(),
                                    document.body(),
                                    document.scope(),
                                    document.applicability(),
                                    policy,
                                    document.evidence(),
                                    document.dependencies(),
                                    EvidenceRubric.Risk.LOW,
                                    false)),
                            BestieKnowledgeService.Mode.REVIEW,
                            destination,
                            now);
                }
            });
            assertEquals(revision, restored.revision(), "Changed publication must not write preparation");
            assertEquals(expected, write(writer, restored, "exact"), "Failed mismatch must not poison exact recovery");
        }
    }

    private void seedUpdate(final String writer, final KnowledgeRecords records) {
        if (writer.equals("update")) {
            write("update", records, "initial");
        }
    }

    private BestieKnowledgeService.Publication write(
            final String writer, final KnowledgeRecords records, final String action) {
        return write(writer, records, action, records.revision());
    }

    private BestieKnowledgeService.Publication write(
            final String writer, final KnowledgeRecords records, final String action, final long revision) {
        final var knowledge = new BestieKnowledgeService(records);
        if (writer.equals("remember")) {
            knowledge.remember(
                    "write-" + action,
                    revision,
                    new BestieKnowledgeService.HumanInstruction(action, "Prefer focused checks.", "owner-global"),
                    policy,
                    destination,
                    now);
            return knowledge.publication("human-" + action);
        }
        if (writer.equals("import")) {
            knowledge.importMarkdown(
                    "write-" + action,
                    revision,
                    new BestieKnowledgeService.TrustedImport(
                            action,
                            "selected",
                            BestieKnowledgeService.Kind.MEMORY,
                            "owner-global",
                            "Prefer focused checks.",
                            "Tests"),
                    policy,
                    destination,
                    now);
            return knowledge.publication("import-" + action);
        }
        final var candidates = new ArrayList<BestieKnowledgeService.Candidate>();
        for (var i = 0; i < (writer.equals("update") ? 1 : 3); i++) {
            final var body = "Prefer focused checks " + i + ".";
            candidates.add(new BestieKnowledgeService.Candidate(
                    BestieKnowledgeService.Kind.MEMORY,
                    body,
                    "owner-global",
                    "Tests",
                    policy,
                    List.of(new EvidenceRubric.Evidence(
                            "observation-" + i,
                            KnowledgeCatalog.claimDigest(body),
                            "owner-global",
                            List.of("external-" + i),
                            EvidenceRubric.Kind.USER_STATEMENT,
                            EvidenceRubric.Polarity.SUPPORTS,
                            0,
                            policy)),
                    Map.of(),
                    EvidenceRubric.Risk.LOW,
                    false));
        }
        return knowledge.publish(
                "write-" + action, revision, action, candidates, BestieKnowledgeService.Mode.REVIEW, destination, now);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "late", "late-retry", "other-document", "other-digest", "partial"})
    void unsupportedPublicationsCannotBeReadPinnedPermittedOrDerived(final String format, @TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var parent = document("Prefer focused parent checks.");
            final var publication = new BestieKnowledgeService.Publication(
                    "unsupported",
                    format.equals("partial") ? List.of(parent, document("Prefer another check.")) : List.of(parent));
            final var digest = records.fingerprint(publication);
            if (Set.of("other-document", "other-digest", "partial").contains(format)) {
                records.commit(
                        "origin",
                        records.revision(),
                        "canonical-origin",
                        format.equals("other-document") ? KnowledgeCatalog.claimDigest("other") : parent.id(),
                        format.equals("other-digest") ? KnowledgeCatalog.claimDigest("other") : digest);
            }
            KnowledgePublicationTestSupport.manifest(
                    records,
                    "unsupported",
                    digest,
                    publication.documents().stream()
                            .map(BestieKnowledgeService.Document::id)
                            .sorted()
                            .toList());
            records.commit("unsupported", records.revision(), "canonical-publication", "unsupported", publication);
            if (format.startsWith("late")) {
                records.commit("origin", records.revision(), "canonical-origin", parent.id(), digest);
            }
            if (format.equals("late-retry")) {
                records.commit("retry", records.revision(), "canonical-publication", "unsupported", publication);
            }
            final var knowledge = new BestieKnowledgeService(records);
            assertRejected(knowledge, records, parent);
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            assertRejected(new BestieKnowledgeService(restored), restored, parent);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing",
                "malformed",
                "late",
                "late-retry",
                "partial",
                "extra",
                "wrong-digest",
                "before-witness"
            })
    void incompleteOrInvalidManifestsNeverAuthorizeLiveOrPurgedProvenance(
            final String format, @TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var parent = document("Prefer focused parent checks.");
            final var sibling = document("Prefer another check.");
            final var publication = new BestieKnowledgeService.Publication("unsupported", List.of(parent, sibling));
            final var digest = records.fingerprint(publication);
            final var ids = List.of(parent.id(), sibling.id());
            if (format.equals("before-witness")) {
                KnowledgePublicationTestSupport.manifest(records, "early", digest, ids);
            }
            for (final var id : ids) {
                records.commit(
                        KnowledgeCatalog.claimDigest("origin-" + id),
                        records.revision(),
                        "canonical-origin",
                        id,
                        digest);
            }
            if (Set.of("partial", "extra", "wrong-digest").contains(format)) {
                final var manifestIds = format.equals("partial")
                        ? List.of(parent.id())
                        : format.equals("extra")
                                ? List.of(parent.id(), sibling.id(), KnowledgeCatalog.claimDigest("extra"))
                                : ids;
                records.commit(
                        "manifest",
                        records.revision(),
                        "canonical-publication-manifest",
                        digest,
                        new BestieKnowledgeService.PublicationManifest(
                                format.equals("wrong-digest") ? KnowledgeCatalog.claimDigest("wrong") : digest,
                                manifestIds));
            } else if (format.equals("malformed")) {
                records.commit(
                        "manifest",
                        records.revision(),
                        "canonical-publication-manifest",
                        digest,
                        Map.of("publicationDigest", digest, "documentIds", "not-a-list"));
            }
            final var entry = records.commit(
                    "unsupported", records.revision(), "canonical-publication", "unsupported", publication);
            if (format.startsWith("late")) {
                KnowledgePublicationTestSupport.manifest(records, "late", digest, ids);
            }
            if (format.equals("late-retry")) {
                records.commit("retry", records.revision(), "canonical-publication", "unsupported", publication);
            }
            final var knowledge = new BestieKnowledgeService(records);
            assertThrows(RuntimeException.class, knowledge::current);
            assertThrows(RuntimeException.class, () -> knowledge.provenance(Set.of(parent.id()), Set.of()));
            records.purge("purge", records.revision(), Set.copyOf(entry.digests()));
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var restarted = new BestieKnowledgeService(restored);
            final var revision = restored.revision();
            assertThrows(RuntimeException.class, () -> restarted.provenance(Set.of(parent.id()), Set.of()));
            assertThrows(
                    RuntimeException.class,
                    () -> restarted.remember(
                            "fresh",
                            restored.revision(),
                            new BestieKnowledgeService.HumanInstruction("fresh", "Prefer fresh cases.", "owner-global"),
                            policy,
                            destination,
                            now));
            assertEquals(revision, restored.revision());
        }
    }

    @Test
    void partialWitnessCannotAuthorizeUnwitnessedPurgedIdentityOrFreshReplay(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var witnessed = document("Prefer focused parent checks.");
            final var hidden = document("Prefer hidden cases.");
            final var publication =
                    new BestieKnowledgeService.Publication("partial-witness", List.of(witnessed, hidden));
            final var digest = records.fingerprint(publication);
            records.commit("only-origin", records.revision(), "canonical-origin", witnessed.id(), digest);
            final var entry =
                    records.commit("partial", records.revision(), "canonical-publication", "partial", publication);
            records.purge("purge", records.revision(), Set.copyOf(entry.digests()));
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var knowledge = new BestieKnowledgeService(restored);
            final var revision = restored.revision();
            for (final var id : List.of(witnessed.id(), hidden.id())) {
                assertThrows(IllegalArgumentException.class, () -> knowledge.provenance(Set.of(id), Set.of()));
                assertThrows(IllegalArgumentException.class, () -> derive(knowledge, restored, id));
            }
            for (final var body : List.of(hidden.body(), "Prefer fresh cases.")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> knowledge.remember(
                                "replay",
                                restored.revision(),
                                new BestieKnowledgeService.HumanInstruction("owner", body, "owner-global"),
                                policy,
                                destination,
                                now));
            }
            assertEquals(revision, restored.revision());
        }
    }

    @Test
    void currentWriteManifestsSurviveForgetAndRestartWithExactMembership(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var parent = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "owner", "Prefer focused checks.", "owner-global"),
                            policy,
                            destination,
                            now)
                    .itemId();
            final var original = records.entries("canonical-publication").getLast();
            final var originalDigest = original.digests().getFirst();
            knowledge.forget("forget", records.revision(), parent);
            final var tombstone = records.entries("canonical-publication").getLast();
            assertTrue(records.exclusions().contains(originalDigest));
            for (final var entry : records.entries("canonical-publication")) {
                final var digest = entry.digests().getFirst();
                final var manifestEntry = records.entries("canonical-publication-manifest").stream()
                        .filter(e -> e.entityId().equals(digest))
                        .findFirst()
                        .orElseThrow();
                final var manifest = records.read(manifestEntry, BestieKnowledgeService.PublicationManifest.class);
                assertEquals(digest, manifest.publicationDigest());
                assertEquals(List.of(parent), manifest.documentIds());
                assertTrue(manifestEntry.sequence() < entry.sequence());
                assertTrue(records.entries("canonical-origin").stream()
                        .anyMatch(e -> e.entityId().equals(parent)
                                && e.sequence() < manifestEntry.sequence()
                                && records.read(e, String.class).equals(digest)));
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> manifest.documentIds().clear());
                assertFalse(
                        records.exclusions().contains(manifestEntry.digests().getFirst()));
            }
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var restarted = new BestieKnowledgeService(restored);
            assertEquals(Set.copyOf(tombstone.digests()), restarted.provenance(Set.of(parent), Set.of()));
            assertEquals(
                    BestieKnowledgeService.State.FORGOTTEN,
                    restarted.current().get(parent).state());
            assertEquals(
                    BestieKnowledgeService.Outcome.REJECTED,
                    restarted
                            .remember(
                                    "replay",
                                    restored.revision(),
                                    new BestieKnowledgeService.HumanInstruction(
                                            "owner", "Prefer focused checks.", "owner-global"),
                                    policy,
                                    destination,
                                    now)
                            .outcome());
            assertEquals(
                    BestieKnowledgeService.Outcome.SAVED,
                    restarted
                            .remember(
                                    "fresh",
                                    restored.revision(),
                                    new BestieKnowledgeService.HumanInstruction(
                                            "fresh", "Prefer fresh cases.", "owner-global"),
                                    policy,
                                    destination,
                                    now)
                            .outcome());
        }
    }

    @Test
    void manifestOwnsItsIdentityListAndRejectsInvalidOrDuplicateIds() {
        final var digest = KnowledgeCatalog.claimDigest("publication");
        final var id = KnowledgeCatalog.claimDigest("document");
        final var ids = new ArrayList<>(List.of(id));
        final var manifest = new BestieKnowledgeService.PublicationManifest(digest, ids);
        ids.clear();
        assertEquals(List.of(id), manifest.documentIds());
        assertThrows(
                UnsupportedOperationException.class,
                () -> manifest.documentIds().clear());
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieKnowledgeService.PublicationManifest(digest, List.of(id, id)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieKnowledgeService.PublicationManifest(digest, List.of("plain-document-id")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieKnowledgeService.PublicationManifest("plain-digest", List.of(id)));
    }

    @Test
    void emptyCurrentPublicationStillHasAnExplicitCompleteManifest(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var publication = knowledge.publish(
                    "empty",
                    records.revision(),
                    "empty",
                    List.of(),
                    BestieKnowledgeService.Mode.REVIEW,
                    destination,
                    now);
            final var entry = records.entries("canonical-publication").getLast();
            final var manifestEntry =
                    records.entries("canonical-publication-manifest").getLast();
            final var manifest = records.read(manifestEntry, BestieKnowledgeService.PublicationManifest.class);
            assertEquals(entry.digests().getFirst(), manifest.publicationDigest());
            assertTrue(manifest.documentIds().isEmpty());
            assertTrue(manifestEntry.sequence() < entry.sequence());
            assertEquals(publication, knowledge.publication("empty"));
            assertTrue(records.entries("canonical-origin").isEmpty());
        }
    }

    @Test
    void livePublicationMustExactlyMatchAnOtherwiseCompleteManifest(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var parent = document("Prefer focused parent checks.");
            final var sibling = document("Prefer another check.");
            final var publication = new BestieKnowledgeService.Publication("unsupported", List.of(parent, sibling));
            final var digest = records.fingerprint(publication);
            // Both the witness and manifest agree on a partial set, but the live content does not.
            records.commit("origin", records.revision(), "canonical-origin", parent.id(), digest);
            KnowledgePublicationTestSupport.manifest(records, "partial", digest, List.of(parent.id()));
            records.commit("unsupported", records.revision(), "canonical-publication", "unsupported", publication);
            assertRejected(new BestieKnowledgeService(records), records, parent);
        }
    }

    @Test
    void unknownCanonicalParentsCannotProduceAuthorityFreeDerivedKnowledge(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var missing = KnowledgeCatalog.claimDigest("missing-parent");
            assertThrows(IllegalArgumentException.class, () -> derive(knowledge, records, missing));
            assertEquals(0, records.revision(), "Failed derivation must not write even an origin witness");
            assertTrue(knowledge.current().isEmpty());
        }
    }

    @Test
    void purgedPreWitnessPublicationCannotBeMistakenForFreshKnowledge(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var body = "Prefer focused parent checks.";
            final var parent = document(body);
            final var entry = records.commit(
                    "unsupported",
                    records.revision(),
                    "canonical-publication",
                    "unsupported",
                    new BestieKnowledgeService.Publication("unsupported", List.of(parent)));
            records.purge("purge", records.revision(), Set.copyOf(entry.digests()));
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var knowledge = new BestieKnowledgeService(restored);
            final var revision = restored.revision();
            assertThrows(IllegalArgumentException.class, () -> derive(knowledge, restored, parent.id()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> knowledge.remember(
                            "remember",
                            restored.revision(),
                            new BestieKnowledgeService.HumanInstruction("owner", body, "owner-global"),
                            policy,
                            destination,
                            now));
            assertEquals(revision, restored.revision());
        }
    }

    @Test
    void freshDocumentsAndProperlyWitnessedDerivationsRemainUsable(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var parent = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "owner", "Prefer focused checks.", "owner-global"),
                            policy,
                            destination,
                            now)
                    .itemId();
            assertTrue(knowledge.permits(knowledge.current().get(parent), destination, now));
            final var derived = derive(knowledge, records, parent);
            final var child = derived.documents().getFirst().id();
            knowledge.review("review", records.revision(), child, true, destination, now);
            final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(child), 24000, now);
            assertTrue(knowledge.usable(pin, destination, now).stream().anyMatch(d -> d.id().equals(child)));
            assertEquals(pin, knowledge.loadPin("pin"));
            assertEquals(2, knowledge.current().size());
        }
    }

    @Test
    void aWitnessForAnEarlierPublicationDoesNotAuthorizeAnUnwitnessedRevision(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var parent = document("Prefer focused parent checks.");
            KnowledgePublicationTestSupport.publish(
                    records,
                    "first",
                    "first",
                    new BestieKnowledgeService.Publication("first", List.of(parent)),
                    Set.of());
            records.commit(
                    "unsupported",
                    records.revision(),
                    "canonical-publication",
                    "unsupported",
                    new BestieKnowledgeService.Publication("unsupported", List.of(parent)));
            assertRejected(new BestieKnowledgeService(records), records, parent);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"orphan", "late", "excluded-witness"})
    void liveReplacementDoesNotHideInvalidHistoricalOrigin(final String history, @TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var parent = document("Prefer focused parent checks.");
            final var old = new BestieKnowledgeService.Publication("old", List.of(parent));
            final var digest = records.fingerprint(old);
            if (history.equals("orphan")) {
                records.commit("orphan", records.revision(), "canonical-origin", parent.id(), digest);
            } else {
                final var entry = history.equals("late")
                        ? records.commit("old", records.revision(), "canonical-publication", "old", old)
                        : KnowledgePublicationTestSupport.publish(records, "old", "old", old, Set.of());
                if (history.equals("late")) {
                    records.commit("late", records.revision(), "canonical-origin", parent.id(), digest);
                    KnowledgePublicationTestSupport.manifest(records, "late", digest, List.of(parent.id()));
                }
                records.purge("purge-old", records.revision(), Set.copyOf(entry.digests()));
                if (history.equals("excluded-witness")) {
                    records.purge(
                            "purge-witness",
                            records.revision(),
                            Set.copyOf(records.entries("canonical-origin")
                                    .getFirst()
                                    .digests()));
                }
            }
            KnowledgePublicationTestSupport.publish(
                    records,
                    "replacement",
                    "replacement",
                    new BestieKnowledgeService.Publication("replacement", List.of(parent)),
                    Set.of());
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var knowledge = new BestieKnowledgeService(restored);
            if (history.equals("excluded-witness")) {
                assertThrows(RuntimeException.class, knowledge::current);
            } else {
                assertEquals(parent, knowledge.current().get(parent.id()));
            }
            final var revision = restored.revision();
            assertThrows(RuntimeException.class, () -> knowledge.provenance(Set.of(parent.id()), Set.of()));
            assertThrows(
                    RuntimeException.class,
                    () -> knowledge.pin("pin", "pin", "project", "", destination, Set.of(parent.id()), 24000, now));
            assertThrows(RuntimeException.class, () -> derive(knowledge, restored, parent.id()));
            assertEquals(revision, restored.revision());
            assertTrue(restored.entries("knowledge-pin").isEmpty());
        }
    }

    private void assertRejected(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final BestieKnowledgeService.Document parent) {
        final var revision = records.revision();
        assertThrows(IllegalArgumentException.class, knowledge::current);
        assertThrows(IllegalArgumentException.class, () -> knowledge.publication("unsupported"));
        assertThrows(IllegalArgumentException.class, () -> knowledge.permits(parent, destination, now));
        assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.pin("pin", "pin", "project", "", destination, Set.of(parent.id()), 24000, now));
        assertThrows(IllegalArgumentException.class, () -> derive(knowledge, records, parent.id()));
        assertThrows(IllegalArgumentException.class, () -> knowledge.provenance(Set.of(parent.id()), Set.of()));
        assertEquals(revision, records.revision());
        assertTrue(records.entries("knowledge-pin").isEmpty());
    }

    private BestieKnowledgeService.Publication derive(
            final BestieKnowledgeService knowledge, final KnowledgeRecords records, final String parent) {
        final var body = "Prefer neighboring derived cases.";
        return knowledge.publish(
                "derived",
                records.revision(),
                "derived",
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.MEMORY,
                        body,
                        "owner-global",
                        "Tests",
                        policy,
                        List.of(new EvidenceRubric.Evidence(
                                "derived-observation",
                                KnowledgeCatalog.claimDigest(body),
                                "owner-global",
                                List.of(parent),
                                EvidenceRubric.Kind.USER_STATEMENT,
                                EvidenceRubric.Polarity.SUPPORTS,
                                0,
                                policy)),
                        Map.of(parent, "version"),
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.REVIEW,
                destination,
                now);
    }

    private BestieKnowledgeService.Document document(final String body) {
        return new BestieKnowledgeService.Document(
                BestieKnowledgeService.identity(BestieKnowledgeService.Kind.MEMORY, "owner-global", body),
                BestieKnowledgeService.Kind.MEMORY,
                body,
                "owner-global",
                "Tests",
                policy,
                BestieKnowledgeService.Qualification.EXPLICIT,
                true,
                BestieKnowledgeService.State.ACTIVE,
                List.of(),
                Map.of(),
                "explicitly-saved");
    }
}
