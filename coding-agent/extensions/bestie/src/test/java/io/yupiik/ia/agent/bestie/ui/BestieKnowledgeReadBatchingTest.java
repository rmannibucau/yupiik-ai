/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonException;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieRememberAuthority;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePublicationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieKnowledgeReadBatchingTest {
    @TempDir
    private Path home;

    @Test
    void sourceHistoryAndRowCountDoNotMultiplyRecoveryBoundaries() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var syncs = new AtomicInteger();
            final var journal = countedJournal(syncs);
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var page = page(support, configurations, journal);
            records.commit("first", 0, "learning-source", "a", registration("a", "initial"));
            syncs.set(0);
            assertEquals(1, read(page).rows().size());
            final var oneSource = syncs.get();
            assertTrue(oneSource > 0);
            for (var i = 0; i < 8; i++) {
                records.commit("history-" + i, records.revision(), "learning-source", "a", registration("a", "v" + i));
                records.commit(
                        "source-" + i, records.revision(), "learning-source", "s" + i, registration("s" + i, "1"));
            }
            records.commit("revoke", records.revision(), "learning-source-revocation", "s0", Map.of("sourceId", "s0"));
            syncs.set(0);
            final var view = read(page);
            assertEquals("ready", view.status());
            assertEquals(9, view.rows().size());
            assertEquals(oneSource, syncs.get(), "Each poll must have constant fresh recovery boundaries");
            final var choices = page.taskChoices();
            assertEquals(Map.of(), choices.entriesByKind());
            assertEquals(Set.of("a", "s1", "s2", "s3", "s4", "s5", "s6", "s7"), Set.copyOf(choices.sources()));
            assertEquals(
                    true,
                    view.rows().stream()
                            .filter(row -> row.id().equals("source-s0"))
                            .findFirst()
                            .orElseThrow()
                            .fields()
                            .get("revoked"));
            assertEquals(
                    false,
                    view.rows().stream()
                            .filter(row -> row.id().equals("source-a"))
                            .findFirst()
                            .orElseThrow()
                            .fields()
                            .get("revoked"));
        }
    }

    @Test
    void taskChoicesUseOnlyActiveUnexpiredCanonicalIdsOfTheRequestedKind() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            support.clock().set(2000);
            final var journal = new BestieJournal(home.resolve("observed"));
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var page = page(support, configurations, journal);
            final var bestieHome = home.resolve("bestie-home");
            final var profile = new BestieProductProfile(
                    home, home.resolve("base.json"), bestieHome, bestieHome.resolve("configuration.json"));
            final var owner = new BestieManagement.Owner("owner");
            final var skill =
                    document("skill", BestieKnowledgeService.Kind.SKILL, BestieKnowledgeService.State.ACTIVE, 5000);
            final var memory =
                    document("memory", BestieKnowledgeService.Kind.MEMORY, BestieKnowledgeService.State.ACTIVE, 5000);
            final var proposed = document(
                    "proposed", BestieKnowledgeService.Kind.SKILL, BestieKnowledgeService.State.PROPOSED, 5000);
            final var expired =
                    document("expired", BestieKnowledgeService.Kind.MEMORY, BestieKnowledgeService.State.ACTIVE, 2000);
            KnowledgePublicationTestSupport.publish(
                    records,
                    "choice-fixture",
                    "choice-fixture",
                    new BestieKnowledgeService.Publication("assessment", List.of(skill, memory, proposed, expired)),
                    Set.of());
            final var port = new BestieTaskChoices(owner, configurations.service(profile)::resolve, page);
            final var before = journal.snapshot();

            final var view = port.read(owner, "").toCompletableFuture().join();

            assertEquals(
                    Map.of(
                            "knowledge.references.id",
                                    Stream.of(skill.id(), memory.id()).sorted().toList(),
                            "knowledge.references.skill", List.of(skill.id()),
                            "knowledge.references.instruction", List.of(),
                            "knowledge.references.memory", List.of(memory.id())),
                    view.rows().stream()
                            .filter(row -> row.id().startsWith("knowledge.references."))
                            .collect(Collectors.toMap(
                                    BestieManagement.Row::id,
                                    row -> row.fields().get("values"))));
            assertFalse(view.json().toString().contains("private canonical body"));
            assertFalse(view.rows().stream()
                    .anyMatch(row ->
                            Set.of("integrations", "restrictions.integrations").contains(row.id())));
            assertThrows(SecurityException.class, () -> port.read(new BestieManagement.Owner("other"), ""));
            assertEquals(before, journal.snapshot());
        }
    }

    private BestieKnowledgeService.Document document(
            final String name,
            final BestieKnowledgeService.Kind kind,
            final BestieKnowledgeService.State state,
            final long retainUntil) {
        return new BestieKnowledgeService.Document(
                KnowledgeCatalog.claimDigest(name),
                kind,
                "private canonical body",
                "owner-global",
                "testing",
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                        "policy",
                        "1",
                        List.of(new KnowledgePolicy.Destination("provider", "account")),
                        true,
                        true,
                        retainUntil))),
                BestieKnowledgeService.Qualification.UNVERIFIED,
                false,
                state,
                List.of(),
                Map.of(),
                "fixture");
    }

    @Test
    void laterPollSeesExternalPurgeAndRevocationWithoutResurrectingOldRegistration() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var journal = new BestieJournal(home.resolve("observed"));
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var page = page(support, configurations, journal);
            records.commit("old", 0, "learning-source", "a", registration("a", "old"));
            final var latest =
                    records.commit("latest", records.revision(), "learning-source", "a", registration("a", "latest"));
            records.commit("b", records.revision(), "learning-source", "b", registration("b", "1"));
            assertEquals(2, read(page).rows().size());
            final var writerJournal = new BestieJournal(home.resolve("observed"));
            final var writer = new KnowledgeRecords(writerJournal, support.mapper());
            writerJournal.purge("purge", writer.revision(), Set.copyOf(latest.digests()));
            final var marker = writer.commit(
                    "revoke", writer.revision(), "learning-source-revocation", "b", Map.of("sourceId", "b"));
            writerJournal.purge("purge-marker", writer.revision(), Set.copyOf(marker.digests()));
            writerJournal.checkpoint();
            final var view = read(page);
            assertEquals(
                    List.of("source-b"),
                    view.rows().stream().map(BestieManagement.Row::id).toList());
            assertEquals(
                    true,
                    view.rows().getFirst().fields().get("revoked"),
                    "Excluded marker metadata still fences revocation");
            assertEquals(view, read(page(support, configurations, new BestieJournal(home.resolve("observed")))));
        }
    }

    @Test
    void pollingDoesNotValidateUnselectedLiveContent() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var journal = new BestieJournal(home.resolve("observed"));
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var page = page(support, configurations, journal);
            records.commit("source", 0, "learning-source", "a", registration("a", "1"));
            final var other =
                    records.commit("other", records.revision(), "unknown-kind", "other", Map.of("payload", "original"));
            assertEquals(1, read(page).rows().size());
            Files.writeString(
                    home.resolve("observed/blobs").resolve(other.digests().getFirst()), "corrupt");
            assertEquals(1, read(page).rows().size());
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity)
                            .code());
        }
    }

    @Test
    void malformedLiveHistoricalRegistrationIsNotHiddenByANewerVersion() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var journal = new BestieJournal(home.resolve("observed"));
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var page = page(support, configurations, journal);
            journal.commit("invalid-history", 0, "learning-source", "a", "{invalid".getBytes(StandardCharsets.UTF_8));
            records.commit("valid-latest", records.revision(), "learning-source", "a", registration("a", "1"));
            assertThrows(JsonException.class, () -> read(page));
        }
    }

    private BestieManagement.View read(final BestieKnowledgePage page) {
        return page.read(new BestieManagement.Owner("owner"), "")
                .toCompletableFuture()
                .join();
    }

    private BestieKnowledgePage page(
            final ArtifactTestSupport support,
            final BestieConfigurationTestSupport configurations,
            final BestieJournal journal)
            throws Exception {
        final var base = home.resolve("base.json");
        Files.writeString(base, "{}");
        final var bestieHome = Files.createDirectories(home.resolve("bestie-home"));
        final var profile = new BestieProductProfile(home, base, bestieHome, bestieHome.resolve("configuration.json"));
        final var authority = new BestieRememberAuthority(
                configurations.service(profile),
                support.mapper().fromString(CodingAgentConfiguration.class, "{}"),
                support.mapper(),
                value -> true);
        final var records = new KnowledgeRecords(journal, support.mapper());
        final var knowledge = new BestieKnowledgeService(records);
        final var management = new BestieKnowledgeManagementService(
                records,
                knowledge,
                new LearningSources(records, support.mapper()),
                () -> {},
                new BestieOwnedSessionPurge(records, new ServiceAdmissionGate(home, journal, support.mapper())));
        return new BestieKnowledgePage(knowledge, records, support.clock(), authority, management);
    }

    private BestieJournal countedJournal(final AtomicInteger syncs) {
        return new BestieJournal(home.resolve("observed"), path -> {
            syncs.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
    }

    private LearningSources.Registration registration(final String id, final String revision) {
        return new LearningSources.Registration(
                id,
                "root",
                home.toString(),
                id,
                "project",
                LearningSources.Purpose.FOREGROUND,
                revision,
                new KnowledgePolicy(
                        List.of(new KnowledgePolicy.Binding("policy", "1", List.of(), true, true, Long.MAX_VALUE))),
                true,
                false,
                new LearningSources.Exposure(List.of(), List.of(), id, "turn", true),
                Map.of());
    }
}
