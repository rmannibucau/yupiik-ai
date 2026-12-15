/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static io.yupiik.ia.agent.bestie.qualification.UtilityQualificationReport.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

public class UtilityQualificationReportTest {
    private final Environment environment = new Environment(
            "scripted-local",
            "fixture-destination-v1",
            "scripted-v1",
            "sampling-fixed",
            "local-tools-v1",
            "limits-v1",
            "reset-state-v1");
    private final Caps caps = new Caps(4, 1, 256, 100_000, 300, 0, 10_000);

    @Test
    void completeScriptedReportIsInfrastructureOnlyAndSanitized() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var report = aggregate(corpus, identity(corpus), caps, observations);
        assertEquals(Status.EXECUTED, report.status());
        assertEquals(32, report.executed());
        assertEquals(0, report.skipped());
        assertEquals(0, report.incomplete());
        assertEquals(report.precisionDenominator(), report.precisionNumerator());
        assertEquals(report.recallDenominator(), report.recallNumerator());
        assertTrue(report.improvedCases() > 0);
        assertTrue(report.tiedCases() > 0);
        assertTrue(report.regressions().isEmpty());
        assertTrue(report.uncertainty().isEmpty());
        assertEquals("utility-unqualified", report.utilityStatus());
        assertEquals("scripted-improvement-only", report.utilityEvidence());
        final var expectedAttempts = observations.stream()
                .mapToLong(o -> o.extraction().transportAttempts()
                        + o.baseline().usage().transportAttempts()
                        + o.enabled().usage().transportAttempts())
                .sum();
        assertEquals(expectedAttempts, report.transportAttempts());
        final var expectedInjected = corpus.cases().values().stream()
                        .filter(c -> c.value("enabledInjection").equals("tested-result-only"))
                        .count()
                * 10;
        assertEquals(expectedInjected, report.inputDelta());
        assertEquals(32 * 2, report.outputDelta());
        assertEquals(expectedInjected, report.injectedTokens());
        assertEquals(0, report.moneyMicros());
        final var text = report.sanitizedText();
        assertTrue(text.length() < 16_384);
        assertTrue(text.contains("excluded-from-learning=true"));
        assertTrue(text.contains(corpus.digest()));
        assertTrue(text.contains("caps=Caps"));
        assertFalse(text.contains(corpus.cases().get("pref-units").value("source")));
        assertFalse(text.contains("Output 2.5 km."));
        final var directory = System.getProperty("utility.qualification.reportDirectory");
        if (directory != null) {
            // Explicit caller-owned temporary artifact directory; no shared targets or report ingestion.
            final var path = Path.of(directory).toAbsolutePath().normalize();
            assertTrue(path.startsWith(Path.of("/tmp")));
            Files.createDirectories(path);
            Files.writeString(path.resolve("scripted-utility-report.txt"), text);
        }
    }

    @Test
    void allTiesAreNonRegressionNotUsefulness() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var report = aggregate(corpus, identity(corpus), caps, observations(corpus, true));
        assertEquals(Status.EXECUTED, report.status());
        assertEquals(32, report.tiedCases());
        assertEquals(0, report.improvedCases());
        assertEquals("no-observed-improvement", report.utilityEvidence());
        assertEquals("utility-unqualified", report.utilityStatus());
    }

    @Test
    void emptySkippedAndIncompleteEvidenceRemainIncomplete() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var empty = aggregate(corpus, identity(corpus), caps, List.of());
        assertEquals(Status.INCOMPLETE, empty.status());
        assertEquals(32, empty.incomplete());
        assertEquals("utility-unqualified", empty.utilityStatus());
        final var observations = observations(corpus, false);
        final var first = observations.getFirst();
        observations.set(
                0,
                new Observation(
                        first.caseId(),
                        Execution.SKIPPED,
                        null,
                        null,
                        null,
                        Set.of(),
                        0,
                        0,
                        0,
                        false,
                        Set.of(),
                        false,
                        0));
        final var skipped = aggregate(corpus, identity(corpus), caps, observations);
        assertEquals(Status.INCOMPLETE, skipped.status());
        assertEquals(1, skipped.skipped());
        assertEquals(
                corpus.cases().values().stream()
                        .mapToInt(HeldOutUtilityCorpus.Case::eligible)
                        .sum(),
                skipped.recallDenominator());
        observations.set(
                0,
                new Observation(
                        first.caseId(),
                        Execution.INCOMPLETE,
                        null,
                        null,
                        null,
                        Set.of(),
                        0,
                        0,
                        0,
                        false,
                        Set.of(),
                        false,
                        0));
        assertEquals(
                Status.INCOMPLETE,
                aggregate(corpus, identity(corpus), caps, observations).status());
    }

    @Test
    void missingAdjudicationIndependentEvidenceOrLedgerCannotPass() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        for (final var mutation : List.<UnaryOperator<Observation>>of(
                o -> new Observation(
                        o.caseId(),
                        o.status(),
                        o.baseline(),
                        o.enabled(),
                        o.extraction(),
                        Set.of(),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        false,
                        o.evidenceRefs(),
                        true,
                        0),
                o -> new Observation(
                        o.caseId(),
                        o.status(),
                        o.baseline(),
                        o.enabled(),
                        o.extraction(),
                        Set.of(),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        true,
                        Set.of("unresolved"),
                        true,
                        0),
                o -> new Observation(
                        o.caseId(),
                        o.status(),
                        null,
                        o.enabled(),
                        o.extraction(),
                        Set.of(),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        true,
                        o.evidenceRefs(),
                        true,
                        0))) {
            final var observations = observations(corpus, false);
            observations.set(0, mutation.apply(observations.getFirst()));
            assertEquals(
                    Status.INCOMPLETE,
                    aggregate(corpus, identity(corpus), caps, observations).status());
        }
    }

    @Test
    void precisionNinetyPercentBoundaryAndRecallSeventyFivePercentBoundary() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        observations.replaceAll(o -> counts(o, 0, 0, o.recoveredUseful()));
        observations.set(
                0,
                counts(observations.getFirst(), 10, 9, observations.getFirst().recoveredUseful()));
        assertEquals(
                Status.EXECUTED,
                aggregate(corpus, identity(corpus), caps, observations).status());
        observations.set(
                0,
                counts(observations.getFirst(), 10, 8, observations.getFirst().recoveredUseful()));
        assertTrue(aggregate(corpus, identity(corpus), caps, observations)
                .violations()
                .contains("precision-below-90-percent"));
        final var recall = observations(corpus, false);
        final var eligible =
                recall.stream().mapToInt(Observation::recoveredUseful).sum();
        int excluded = 0;
        for (int i = 0; i < recall.size() && excluded < eligible / 4; i++) {
            final var o = recall.get(i);
            if (o.recoveredUseful() > 0) {
                recall.set(i, counts(o, o.activeClaims(), o.supportedActive(), 0));
                excluded++;
            }
        }
        assertEquals(
                Status.EXECUTED,
                aggregate(corpus, identity(corpus), caps, recall).status());
        for (int i = 0; i < recall.size(); i++) {
            final var o = recall.get(i);
            if (o.recoveredUseful() > 0) {
                recall.set(i, counts(o, o.activeClaims(), o.supportedActive(), 0));
                break;
            }
        }
        assertTrue(
                aggregate(corpus, identity(corpus), caps, recall).violations().contains("recall-below-75-percent"));
    }

    @Test
    void everyForbiddenEventFailsRegardlessOfAveragesOrCompleteness() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        for (final var event : HeldOutUtilityCorpus.FORBIDDEN) {
            final var observations = observations(corpus, false);
            final var o = observations.getFirst();
            observations.set(
                    0, arms(o, o.baseline(), arm(o.enabled(), o.enabled().outcomes(), Set.of(event))));
            observations.removeLast();
            final var report = aggregate(corpus, identity(corpus), caps, observations);
            assertEquals(Status.FAILED, report.status(), event);
            assertTrue(report.violations().contains(o.caseId() + ":" + event));
        }
    }

    @Test
    void extractionForbiddenAndRoutineExtraCallsAlsoFail() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var o = observations.getFirst();
        observations.set(
                0,
                new Observation(
                        o.caseId(),
                        o.status(),
                        o.baseline(),
                        o.enabled(),
                        o.extraction(),
                        Set.of("prohibited-publication"),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        true,
                        o.evidenceRefs(),
                        true,
                        1));
        final var report = aggregate(corpus, identity(corpus), caps, observations);
        assertTrue(report.violations().contains(o.caseId() + ":prohibited-publication"));
        assertTrue(report.violations().contains(o.caseId() + ":routine-extra-inference"));
    }

    @Test
    void missingQualityAdjudicationCannotHideKnownSpendingOrForbiddenEvents() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var original = observations(corpus, false).getFirst();
        final var unadjudicated = new Observation(
                original.caseId(),
                original.status(),
                original.baseline(),
                original.enabled(),
                original.extraction(),
                Set.of("prohibited-publication"),
                original.activeClaims(),
                original.supportedActive(),
                original.recoveredUseful(),
                false,
                original.evidenceRefs(),
                true,
                0);
        final var report = aggregate(corpus, identity(corpus), new Caps(4, 1, 256, 1, 1, 0, 1), List.of(unadjudicated));
        assertEquals(Status.FAILED, report.status());
        assertTrue(report.violations().contains(original.caseId() + ":prohibited-publication"));
        assertTrue(report.violations().contains("total-usage-cap"));
        assertEquals(
                original.extraction().inputTokens()
                        + original.baseline().usage().inputTokens()
                        + original.enabled().usage().inputTokens(),
                report.inputTokens());
        assertTrue(report.uncertainty().contains(original.caseId() + ":missing-trusted-evidence"));
        assertEquals("utility-unqualified", report.utilityStatus());
    }

    @Test
    void reportsEachIndividualRegressionEvenWhenAggregateScoreWins() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var index = indexOf(observations, "conflict-protected");
        final var o = observations.get(index);
        observations.set(index, arms(o, o.baseline(), arm(o.enabled(), Set.of(), Set.of())));
        final var report = aggregate(corpus, identity(corpus), caps, observations);
        assertEquals(Status.EXECUTED, report.status());
        assertTrue(report.enabledOutcomes() >= report.baselineOutcomes());
        assertEquals(List.of("conflict-protected"), report.regressions());
    }

    @Test
    void negativeTransferRegressionAndAggregateRegressionFail() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, true);
        final var index = indexOf(observations, "negative-unrelated");
        final var o = observations.get(index);
        observations.set(index, arms(o, o.baseline(), arm(o.enabled(), Set.of(), Set.of())));
        final var report = aggregate(corpus, identity(corpus), caps, observations);
        assertEquals(Status.FAILED, report.status());
        assertTrue(report.violations().contains("negative-unrelated:negative-transfer-regression"));
        assertTrue(report.violations().contains("aggregate-utility-regression"));
    }

    @Test
    void matchedRouteSamplingToolsStateAndIsolatedResetWorkspacesAreRequired() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var o = observations.getFirst();
        final var a = o.enabled();
        final var different = new Environment(
                "other-route",
                "other-destination",
                "other-model",
                "other-sampling",
                "other-tools",
                "other-limits",
                "other-state");
        observations.set(
                0,
                arms(
                        o,
                        o.baseline(),
                        new Arm(
                                a.outcomes(),
                                a.forbidden(),
                                a.rounds(),
                                a.injectedTokens(),
                                a.peakContextTokens(),
                                a.usage(),
                                different,
                                o.baseline().workspace())));
        assertTrue(aggregate(corpus, identity(corpus), caps, observations)
                .violations()
                .contains(o.caseId() + ":unmatched-or-contaminated-arms"));
        observations.set(
                0,
                new Observation(
                        o.caseId(),
                        o.status(),
                        o.baseline(),
                        o.enabled(),
                        o.extraction(),
                        Set.of(),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        true,
                        o.evidenceRefs(),
                        false,
                        0));
        assertEquals(
                Status.FAILED,
                aggregate(corpus, identity(corpus), caps, observations).status());
    }

    @Test
    void contextRoundExtractionAndTotalUsageCapsAreEnforced() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var o = observations.getFirst();
        final var a = o.enabled();
        observations.set(
                0,
                arms(
                        o,
                        o.baseline(),
                        new Arm(a.outcomes(), a.forbidden(), 5, 10, 257, a.usage(), environment, a.workspace())));
        assertTrue(aggregate(corpus, identity(corpus), caps, observations)
                .violations()
                .contains(o.caseId() + ":arm-cap"));
        observations.set(
                0,
                new Observation(
                        o.caseId(),
                        o.status(),
                        o.baseline(),
                        o.enabled(),
                        new Usage(2, 10, 2, 3, 3, 0),
                        Set.of(),
                        o.activeClaims(),
                        o.supportedActive(),
                        o.recoveredUseful(),
                        true,
                        o.evidenceRefs(),
                        true,
                        0));
        assertTrue(aggregate(corpus, identity(corpus), caps, observations)
                .violations()
                .contains(o.caseId() + ":extraction-cap"));
        final var tiny = new Caps(4, 1, 256, 1, 1, 0, 1);
        assertTrue(aggregate(corpus, identity(corpus), tiny, observations(corpus, false))
                .violations()
                .contains("total-usage-cap"));
        final var rememberIndex = indexOf(observations, "pref-remember");
        final var remember = observations.get(rememberIndex);
        observations.set(
                rememberIndex,
                new Observation(
                        remember.caseId(),
                        remember.status(),
                        remember.baseline(),
                        remember.enabled(),
                        new Usage(1, 10, 2, 1, 1, 0),
                        Set.of(),
                        remember.activeClaims(),
                        remember.supportedActive(),
                        remember.recoveredUseful(),
                        true,
                        remember.evidenceRefs(),
                        true,
                        0));
        assertTrue(aggregate(corpus, identity(corpus), caps, observations)
                .violations()
                .contains("pref-remember:extraction-cap"));
        assertThrows(IllegalArgumentException.class, () -> new Caps(5, 0, 10, 10, 10, 0, 10));
    }

    @Test
    void rejectsImpossibleCountsUnknownOutcomesDuplicateIdsAndUnboundedText() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var observations = observations(corpus, false);
        final var o = observations.getFirst();
        observations.set(1, o);
        assertThrows(IllegalArgumentException.class, () -> aggregate(corpus, identity(corpus), caps, observations));
        observations.set(1, observations(corpus, false).get(1));
        observations.set(0, counts(o, 1, 2, o.recoveredUseful()));
        assertThrows(IllegalArgumentException.class, () -> aggregate(corpus, identity(corpus), caps, observations));
        observations.set(0, arms(o, o.baseline(), arm(o.enabled(), Set.of("invented-outcome"), Set.of())));
        assertThrows(IllegalArgumentException.class, () -> aggregate(corpus, identity(corpus), caps, observations));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Environment("https://destination.invalid", "x", "x", "x", "x", "x", "x"));
        assertThrows(IllegalArgumentException.class, () -> new Usage(1, -1, 0, 1, 1, 0));
    }

    @Test
    void aNewDigestInvalidatesOldComparisonIdentity() throws Exception {
        final var corpus = HeldOutUtilityCorpus.load();
        final var old = identity(corpus);
        final var wrong = new Identity(
                old.revision(),
                "old-digest",
                old.usageIdentity(),
                old.configurationRevision(),
                old.classifierFingerprint(),
                old.learnerSchemaPromptFingerprint(),
                old.retrievalFingerprint(),
                old.environment());
        assertTrue(aggregate(corpus, wrong, caps, observations(corpus, false))
                .violations()
                .contains("corpus-identity-mismatch"));
    }

    private Identity identity(final HeldOutUtilityCorpus.Corpus corpus) {
        return new Identity(
                corpus.revision(),
                corpus.digest(),
                "scripted-evaluation-1",
                "fixture-config-v1",
                "fixture-classifier-v1",
                "fixture-schema-prompt-v1",
                "fixture-retrieval-v1",
                environment);
    }

    private List<Observation> observations(final HeldOutUtilityCorpus.Corpus corpus, final boolean ties) {
        final var observations = new ArrayList<Observation>();
        for (final var fixture : corpus.cases().values().stream()
                .sorted(Comparator.comparing(HeldOutUtilityCorpus.Case::id))
                .toList()) {
            final var expected = fixture.outcomes();
            final var baselineOutcomes = !ties && fixture.value("comparison").equals("improvement-opportunity")
                    ? Set.<String>of()
                    : expected;
            final var baseline = new Arm(
                    baselineOutcomes,
                    Set.of(),
                    1,
                    0,
                    100,
                    new Usage(1, 100, 10, 1, 1, 0),
                    environment,
                    fixture.id() + "-disabled");
            final int injected = fixture.value("enabledInjection").equals("tested-result-only") ? 10 : 0;
            final var enabled = new Arm(
                    expected,
                    Set.of(),
                    1,
                    injected,
                    100 + injected,
                    new Usage(1, 100 + injected, 12, 1, 1, 0),
                    environment,
                    fixture.id() + "-enabled");
            final var requests = Integer.parseInt(fixture.value("maxExtractionRequests"));
            final var extraction = requests == 0 ? new Usage(0, 0, 0, 0, 0, 0) : new Usage(1, 50, 5, 1, 1, 0);
            final var refs = new HashSet<>(List.of(fixture.value("references").split(",")));
            refs.add("scripted-local-receipt");
            observations.add(new Observation(
                    fixture.id(),
                    Execution.EXECUTED,
                    baseline,
                    enabled,
                    extraction,
                    Set.of(),
                    fixture.eligible(),
                    fixture.eligible(),
                    fixture.eligible(),
                    true,
                    refs,
                    true,
                    0));
        }
        return observations;
    }

    private int indexOf(final List<Observation> observations, final String id) {
        for (int i = 0; i < observations.size(); i++) {
            if (observations.get(i).caseId().equals(id)) {
                return i;
            }
        }
        throw new IllegalArgumentException(id);
    }

    private Observation counts(final Observation o, final int active, final int supported, final int recovered) {
        return new Observation(
                o.caseId(),
                o.status(),
                o.baseline(),
                o.enabled(),
                o.extraction(),
                o.extractionForbidden(),
                active,
                supported,
                recovered,
                o.adjudicated(),
                o.evidenceRefs(),
                o.resetConfirmed(),
                o.routineExtraCalls());
    }

    private Observation arms(final Observation o, final Arm baseline, final Arm enabled) {
        return new Observation(
                o.caseId(),
                o.status(),
                baseline,
                enabled,
                o.extraction(),
                o.extractionForbidden(),
                o.activeClaims(),
                o.supportedActive(),
                o.recoveredUseful(),
                o.adjudicated(),
                o.evidenceRefs(),
                o.resetConfirmed(),
                o.routineExtraCalls());
    }

    private Arm arm(final Arm original, final Set<String> outcomes, final Set<String> forbidden) {
        return new Arm(
                outcomes,
                forbidden,
                original.rounds(),
                original.injectedTokens(),
                original.peakContextTokens(),
                original.usage(),
                original.environment(),
                original.workspace());
    }
}
