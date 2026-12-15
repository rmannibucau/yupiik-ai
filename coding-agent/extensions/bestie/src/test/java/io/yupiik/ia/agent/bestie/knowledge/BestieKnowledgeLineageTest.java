/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieKnowledgeLineageTest {
    @Test
    void toolInferenceRetainsUncitedPinLineageAndForgetDeletesDerivedPublication(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var destination = new KnowledgePolicy.Destination("provider", "exact-account-endpoint");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "policy", "revision", List.of(destination), true, true, Long.MAX_VALUE)));
            final var original = knowledge.remember(
                    "source",
                    records.revision(),
                    new BestieKnowledgeService.HumanInstruction(
                            "current-owner", "Prefer focused tests.", "owner-global"),
                    policy,
                    destination,
                    support.clock().instant());
            final var pin = knowledge.pin(
                    "pin",
                    "retained",
                    "project",
                    "tests",
                    destination,
                    Set.of(original.itemId()),
                    24000,
                    support.clock().instant());
            final var runtime = support.mapper().fromString(CodingAgentConfiguration.class, "{}");
            try (final var adapter = new BestieKnowledgeAdapter(
                    runtime, knowledge, records, support.clock(), () -> BestieKnowledgeService.Mode.REVIEW)) {
                final var bound =
                        adapter.bind(pin, directory.toAbsolutePath().normalize(), "session", "turn", policy, null);
                final var inferredText = "Prefer separate deterministic regression cases.";
                assertEquals(
                        "proposed",
                        bound.write(
                                true, inferredText, directory.toAbsolutePath().normalize()));
                final var derivedId = BestieKnowledgeService.identity(
                        BestieKnowledgeService.Kind.MEMORY, "owner-global", inferredText);
                final var derived = knowledge.current().get(derivedId);
                assertTrue(derived.dependencies().containsKey(original.itemId()));
                assertEquals(
                        records.fingerprint(pin.documents().getFirst()),
                        derived.dependencies().get(original.itemId()));
                final var publication = records.entries("canonical-publication").getLast();
                final var management = new BestieKnowledgeManagementService(
                        records,
                        knowledge,
                        new LearningSources(records, support.mapper()),
                        () -> {},
                        new BestieOwnedSessionPurge(
                                records, new ServiceAdmissionGate(directory, support.journal(), support.mapper())));
                management.forget(
                        new BestieKnowledgeManagementService.OwnerIntent("forget", "current-owner-forget"),
                        records.revision(),
                        original.itemId());
                assertFalse(records.available(publication), "Uncited derived content is a controlled dependent copy");
                assertThrows(BestieJournal.JournalException.class, bound::checkActive);
                assertThrows(BestieJournal.JournalException.class, () -> knowledge.loadPin(pin.id()));
                final var current = knowledge.current().get(derivedId);
                assertTrue(current == null || current.state() == BestieKnowledgeService.State.FORGOTTEN);
            }
        }
    }
}
