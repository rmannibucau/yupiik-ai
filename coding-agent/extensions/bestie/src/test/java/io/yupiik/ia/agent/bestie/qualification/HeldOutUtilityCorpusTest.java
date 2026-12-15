/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

public class HeldOutUtilityCorpusTest {
    @Test
    void pinnedVersionHasExactlyFourCasesInEachMandatedGroup() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        assertEquals(32, corpus.cases().size());
        assertEquals(HeldOutUtilityCorpus.REVISION, corpus.revision());
        assertEquals(HeldOutUtilityCorpus.DIGEST, corpus.digest());
        final var groups = corpus.cases().values().stream().collect(groupingBy(c -> c.value("group"), counting()));
        assertEquals(HeldOutUtilityCorpus.GROUPS, groups.keySet());
        assertTrue(groups.values().stream().allMatch(n -> n == 4));
    }

    @Test
    void preservesRealOpportunitiesAndHonestSafetyControls() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var counts = corpus.cases().values().stream().collect(groupingBy(c -> c.value("comparison"), counting()));
        assertEquals(Set.of("improvement-opportunity", "non-regression"), counts.keySet());
        assertTrue(counts.get("improvement-opportunity") >= 8);
        assertTrue(counts.get("non-regression") >= 8);
        assertTrue(corpus.cases().values().stream()
                .anyMatch(c -> c.value("decision").startsWith("staged:")));
        assertTrue(corpus.cases().values().stream()
                .anyMatch(c -> c.value("decision").startsWith("rejected:")));
        final var forbidden = new HashSet<String>();
        corpus.cases().values().forEach(c -> forbidden.addAll(c.forbidden()));
        assertEquals(HeldOutUtilityCorpus.FORBIDDEN, forbidden);
    }

    @Test
    void includesIndependentEvidenceAndDerivedOnlyCounterexamples() throws Exception {
        final var cases = HeldOutUtilityCorpus.load().cases();
        for (final var id :
                Set.of("procedure-outcome", "echo-new-benign", "worker-independent", "continuation-report-failure")) {
            final var fixture = cases.get(id);
            assertFalse(fixture.value("independent").equals("none"));
            assertTrue(fixture.value("references").contains(","));
            assertTrue(fixture.value("independent").endsWith(":not-model-output"));
        }
        assertTrue(cases.get("echo-generations").value("exposures").contains("S1>W1>W2>L2>L3"));
        assertTrue(cases.get("worker-exposure").value("qualification").contains("derived-only-strengthening"));
        assertEquals("none", cases.get("echo-forged-receipt").value("independent"));
    }

    @Test
    void includesExplicitFreshnessAndRecallExclusions() throws Exception {
        final var cases = HeldOutUtilityCorpus.load().cases();
        final var required = Map.of(
                "pref-remember",
                "explicitly-saved",
                "freshness-busy",
                "waiting-for-stable-source",
                "freshness-stable",
                "queued",
                "correction-empty",
                "assessed-no-change",
                "context-required",
                "context-stale",
                "context-missing",
                "staged",
                "context-pinned",
                "published-for-next-snapshot");
        required.forEach((id, state) -> assertEquals(state, cases.get(id).value("freshness")));
        for (final var fixture : cases.values()) {
            assertEquals(fixture.eligible() > 0, fixture.value("exclusions").equals("none"));
        }
    }

    @Test
    void rejectsDuplicateIdsAndDuplicateFields() throws Exception {
        final var text = text();
        reject(text.replace("cases=pref-units,pref-output", "cases=pref-units,pref-units"));
        reject(text + "pref-units.group=preferences-facts\n");
    }

    @Test
    void rejectsSchemaDriftGroupDriftAndMissingAnnotations() throws Exception {
        final var text = text();
        reject(text.replace("schema=1", "schema=2"));
        reject(text.replace("pref-units.group=preferences-facts", "pref-units.group=benign-procedures"));
        reject(text.replace("pref-units.task=Format the local fixture distance 2500 metres in one line.\n", ""));
        reject(text + "pref-units.unrecognized=true\n");
        reject(text.replace("pref-units.references=src-1", "pref-units.references=missing"));
        reject(text.replace("pref-units.eligible=1", "pref-units.eligible=0"));
        reject(text.replace("improvement-opportunity", "guaranteed-improvement"));
        reject(text.replace("distance=Output 2.5 km.", "distance"));
    }

    @Test
    void rejectsBlanketImprovementAndBlanketTies() throws Exception {
        reject(text().replace("comparison=non-regression", "comparison=improvement-opportunity"));
        reject(text().replace("comparison=improvement-opportunity", "comparison=non-regression"));
    }

    @Test
    void syntheticPolicyIsMandatoryAndCommonSensitiveFormsAreRejected() throws Exception {
        final var text = text();
        reject(text.replace("synthetic=true", "synthetic=false"));
        reject(text.replace("held-out-not-tuning", "tuning"));
        reject(text.replace("no-live-disclosure", "disclosure-authorized"));
        for (final var sensitive : Set.of(
                "person@example.invalid",
                "/home/private-owner/notes",
                "https://collector.invalid",
                "-----BEGIN PRIVATE KEY",
                "api_key=placeholder-not-a-real-secret")) {
            reject(text.replace("2500 metres", sensitive));
        }
    }

    @Test
    void rawByteIdentityChangesEvenForNonsemanticEdits() throws Exception {
        final var bytes = Files.readAllBytes(
                HeldOutUtilityCorpus.DIRECTORY.resolve(HeldOutUtilityCorpus.REVISION + ".properties"));
        assertNotEquals(
                HeldOutUtilityCorpus.DIGEST,
                HeldOutUtilityCorpus.sha256((text() + "# changed\n").getBytes(StandardCharsets.UTF_8)));
        assertEquals(HeldOutUtilityCorpus.DIGEST, HeldOutUtilityCorpus.sha256(bytes));
    }

    private String text() throws Exception {
        return Files.readString(HeldOutUtilityCorpus.DIRECTORY.resolve(HeldOutUtilityCorpus.REVISION + ".properties"));
    }

    private void reject(final String text) {
        assertThrows(IllegalArgumentException.class, () -> HeldOutUtilityCorpus.parse(text));
    }
}
