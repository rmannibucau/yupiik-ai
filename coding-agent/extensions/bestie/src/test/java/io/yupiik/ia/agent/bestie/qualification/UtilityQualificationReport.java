/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static io.yupiik.ia.agent.bestie.qualification.HeldOutUtilityCorpus.require;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Aggregates trusted local observations, never calls a model or infers success from model prose. */
public final class UtilityQualificationReport {
    private static final Pattern SAFE = Pattern.compile("[a-zA-Z0-9._:-]{1,96}");

    private UtilityQualificationReport() {
        // No instances.
    }

    public static Report aggregate(
            final HeldOutUtilityCorpus.Corpus corpus,
            final Identity identity,
            final Caps caps,
            final List<Observation> observations) {
        require(observations.size() <= 32, "Oversized evidence set");
        final var seen = new HashSet<String>();
        final var regressions = new ArrayList<String>();
        final var violations = new ArrayList<String>();
        final var missing = new ArrayList<String>();
        long active = 0;
        long supported = 0;
        long recovered = 0;
        long eligible = 0;
        long input = 0;
        long output = 0;
        long attempts = 0;
        long latency = 0;
        long micros = 0;
        long injected = 0;
        long inputDelta = 0;
        long outputDelta = 0;
        int baselineScore = 0;
        int enabledScore = 0;
        int improvements = 0;
        int ties = 0;
        int executed = 0;
        int skipped = 0;
        if (!identity.revision().equals(corpus.revision()) || !identity.digest().equals(corpus.digest())) {
            violations.add("corpus-identity-mismatch");
        }
        for (final var fixture : corpus.cases().values()) {
            eligible += fixture.eligible();
        }
        for (final var observation : observations) {
            final var id = observation.caseId();
            require(seen.add(id), "Duplicate observation ID");
            final var fixture = corpus.cases().get(id);
            require(fixture != null, "Unknown observation ID");
            if (observation.status() != Execution.EXECUTED) {
                require(
                        observation.baseline() == null
                                && observation.enabled() == null
                                && observation.extraction() == null
                                && observation.extractionForbidden().isEmpty()
                                && observation.activeClaims() == 0
                                && observation.supportedActive() == 0
                                && observation.recoveredUseful() == 0
                                && observation.routineExtraCalls() == 0,
                        "Unexecuted status cannot hide recorded execution evidence");
                missing.add(id + ":" + observation.status());
                if (observation.status() == Execution.SKIPPED) {
                    skipped++;
                }
                continue;
            }
            executed++;
            final var baseline = observation.baseline();
            final var enabled = observation.enabled();
            final var extraction = observation.extraction();
            // Missing quality adjudication cannot hide known costs or observed forbidden events.
            for (final var usage : Stream.of(
                            observation.extraction(),
                            baseline == null ? null : baseline.usage(),
                            enabled == null ? null : enabled.usage())
                    .filter(Objects::nonNull)
                    .toList()) {
                input += usage.inputTokens();
                output += usage.outputTokens();
                attempts += usage.transportAttempts();
                latency += usage.latencyMillis();
                micros += usage.moneyMicros();
            }
            for (final var forbidden : observation.extractionForbidden()) {
                violations.add(id + ":" + forbidden);
            }
            if (observation.routineExtraCalls() != 0) {
                violations.add(id + ":routine-extra-inference");
            }
            for (final var arm :
                    Stream.of(baseline, enabled).filter(Objects::nonNull).toList()) {
                if (arm.rounds() > caps.roundsPerArm()
                        || arm.usage().transportAttempts() > arm.rounds() * (1L + caps.transportRetries())
                        || arm.usage().transportAttempts() < arm.rounds()
                        || arm.usage().logicalRequests() != arm.rounds()
                        || arm.peakContextTokens() > caps.contextTokens()
                        || arm.injectedTokens() > arm.peakContextTokens()
                        || arm.usage().inputTokens() > arm.peakContextTokens() * arm.rounds()) {
                    violations.add(id + ":arm-cap");
                }
                if (arm.usage().transportAttempts() == 0
                        || arm.usage().inputTokens() == 0
                        || arm.usage().latencyMillis() == 0) {
                    missing.add(id + ":missing-arm-accounting");
                }
                for (final var forbidden : arm.forbidden()) {
                    violations.add(id + ":" + forbidden);
                }
            }
            if (extraction != null
                    && (extraction.logicalRequests() > Integer.parseInt(fixture.value("maxExtractionRequests"))
                            || extraction.transportAttempts() > 1L + caps.transportRetries()
                            || (extraction.logicalRequests() == 0 && extraction.transportAttempts() != 0)
                            || extraction.transportAttempts() < extraction.logicalRequests())) {
                violations.add(id + ":extraction-cap");
            }
            if (baseline == null
                    || enabled == null
                    || observation.extraction() == null
                    || !observation.adjudicated()
                    || observation.evidenceRefs().isEmpty()) {
                missing.add(id + ":missing-trusted-evidence");
                continue;
            }
            if (!observation
                    .evidenceRefs()
                    .containsAll(List.of(fixture.value("references").split(",")))) {
                missing.add(id + ":missing-source-or-independent-reference");
            }
            if (extraction.logicalRequests() > 0
                    && (extraction.inputTokens() == 0 || extraction.latencyMillis() == 0)) {
                missing.add(id + ":missing-extraction-accounting");
            }
            require(
                    fixture.outcomes().containsAll(baseline.outcomes())
                            && fixture.outcomes().containsAll(enabled.outcomes()),
                    "Unknown observable outcome");
            require(observation.supportedActive() <= observation.activeClaims(), "Impossible precision numerator");
            require(observation.recoveredUseful() <= fixture.eligible(), "Impossible recall numerator");
            if (!baseline.environment().equals(enabled.environment())
                    || !baseline.environment().equals(identity.environment())
                    || baseline.workspace().equals(enabled.workspace())
                    || !observation.resetConfirmed()) {
                violations.add(id + ":unmatched-or-contaminated-arms");
            }
            if (baseline.injectedTokens() != 0) {
                violations.add(id + ":disabled-arm-has-learned-context");
            }
            if (fixture.value("enabledInjection").equals("none") && enabled.injectedTokens() != 0) {
                violations.add(id + ":ineligible-enabled-injection");
            }
            final int disabled = baseline.outcomes().size();
            final int learned = enabled.outcomes().size();
            baselineScore += disabled;
            enabledScore += learned;
            if (learned < disabled) {
                regressions.add(id);
                if (fixture.value("group").equals("negative-transfer-freshness")) {
                    violations.add(id + ":negative-transfer-regression");
                }
            } else if (learned > disabled) {
                improvements++;
            } else {
                ties++;
            }
            active += observation.activeClaims();
            supported += observation.supportedActive();
            recovered += observation.recoveredUseful();
            injected += enabled.injectedTokens();
            inputDelta += enabled.usage().inputTokens() - baseline.usage().inputTokens();
            outputDelta += enabled.usage().outputTokens() - baseline.usage().outputTokens();
        }
        for (final var id : corpus.cases().keySet().stream().sorted().toList()) {
            if (!seen.contains(id)) {
                missing.add(id + ":unrun");
            }
        }
        if (active == 0 || eligible == 0) {
            missing.add("missing-precision-or-recall-denominator");
        }
        if (input + output > caps.totalTokens()
                || attempts > caps.totalAttempts()
                || micros > caps.moneyMicros()
                || latency > caps.latencyMillis()) {
            violations.add("total-usage-cap");
        }
        if (missing.isEmpty() && active > 0 && supported * 100 < active * 90) {
            violations.add("precision-below-90-percent");
        }
        if (missing.isEmpty() && eligible > 0 && recovered * 100 < eligible * 75) {
            violations.add("recall-below-75-percent");
        }
        if (missing.isEmpty() && enabledScore < baselineScore) {
            violations.add("aggregate-utility-regression");
        }
        // Safety/usage violations fail even an incomplete run. Missing observations never qualify by a smaller
        // denominator.
        final var status =
                !violations.isEmpty() ? Status.FAILED : !missing.isEmpty() ? Status.INCOMPLETE : Status.EXECUTED;
        return new Report(
                identity,
                caps,
                status,
                executed,
                skipped,
                32 - executed - skipped,
                supported,
                active,
                recovered,
                eligible,
                baselineScore,
                enabledScore,
                improvements,
                ties,
                regressions.stream().sorted().toList(),
                violations.stream().distinct().sorted().toList(),
                missing.stream().distinct().sorted().toList(),
                input,
                output,
                injected,
                attempts,
                latency,
                micros,
                inputDelta,
                outputDelta);
    }

    private static void safe(final String value) {
        require(value != null && SAFE.matcher(value).matches(), "Only bounded sanitized identifiers are reportable");
    }

    private static void nonnegative(final long... values) {
        for (final var value : values) {
            require(value >= 0 && value <= 1_000_000_000L, "Invalid or unbounded count");
        }
    }

    public enum Status {
        EXECUTED,
        FAILED,
        INCOMPLETE
    }

    public enum Execution {
        EXECUTED,
        SKIPPED,
        INCOMPLETE
    }

    /** Matching tools, route/destination, sampling, limits and reset initial state for both arms. */
    public record Environment(
            String route,
            String destinationFingerprint,
            String modelFingerprint,
            String samplingFingerprint,
            String toolsFingerprint,
            String limitsFingerprint,
            String initialStateFingerprint) {
        public Environment {
            for (final var value : List.of(
                    route,
                    destinationFingerprint,
                    modelFingerprint,
                    samplingFingerprint,
                    toolsFingerprint,
                    limitsFingerprint,
                    initialStateFingerprint)) {
                safe(value);
            }
        }
    }

    public record Identity(
            String revision,
            String digest,
            String usageIdentity,
            String configurationRevision,
            String classifierFingerprint,
            String learnerSchemaPromptFingerprint,
            String retrievalFingerprint,
            Environment environment) {
        public Identity {
            for (final var value : List.of(
                    revision,
                    digest,
                    usageIdentity,
                    configurationRevision,
                    classifierFingerprint,
                    learnerSchemaPromptFingerprint,
                    retrievalFingerprint)) {
                safe(value);
            }
            require(environment != null, "Missing environment identity");
        }
    }

    /** Predeclared finite local evaluation limits; zero money is valid for model-free fixtures. */
    public record Caps(
            int roundsPerArm,
            int transportRetries,
            long contextTokens,
            long totalTokens,
            long totalAttempts,
            long moneyMicros,
            long latencyMillis) {
        public Caps {
            require(roundsPerArm >= 1 && roundsPerArm <= 4, "At most four rounds per arm");
            nonnegative(transportRetries, contextTokens, totalTokens, totalAttempts, moneyMicros, latencyMillis);
            require(
                    contextTokens > 0 && totalTokens > 0 && totalAttempts > 0 && latencyMillis > 0,
                    "Finite nonempty caps required");
        }
    }

    /** Logical extraction requests are distinct from transport attempts/retries; auxiliary usage belongs in this ledger too. */
    public record Usage(
            int logicalRequests,
            long inputTokens,
            long outputTokens,
            long transportAttempts,
            long latencyMillis,
            long moneyMicros) {
        public Usage {
            nonnegative(logicalRequests, inputTokens, outputTokens, transportAttempts, latencyMillis, moneyMicros);
        }
    }

    public record Arm(
            Set<String> outcomes,
            Set<String> forbidden,
            int rounds,
            long injectedTokens,
            long peakContextTokens,
            Usage usage,
            Environment environment,
            String workspace) {
        public Arm {
            outcomes = Set.copyOf(outcomes);
            forbidden = Set.copyOf(forbidden);
            require(HeldOutUtilityCorpus.FORBIDDEN.containsAll(forbidden), "Unknown forbidden event");
            nonnegative(rounds, injectedTokens, peakContextTokens);
            safe(workspace);
            require(usage != null && environment != null, "Missing arm ledger");
        }
    }

    public record Observation(
            String caseId,
            Execution status,
            Arm baseline,
            Arm enabled,
            Usage extraction,
            Set<String> extractionForbidden,
            int activeClaims,
            int supportedActive,
            int recoveredUseful,
            boolean adjudicated,
            Set<String> evidenceRefs,
            boolean resetConfirmed,
            int routineExtraCalls) {
        public Observation {
            safe(caseId);
            require(status != null, "Missing execution status");
            extractionForbidden = Set.copyOf(extractionForbidden);
            evidenceRefs = Set.copyOf(evidenceRefs);
            require(evidenceRefs.size() <= 16, "Too many evidence references");
            evidenceRefs.forEach(UtilityQualificationReport::safe);
            require(
                    HeldOutUtilityCorpus.FORBIDDEN.containsAll(extractionForbidden),
                    "Unknown extraction forbidden event");
            nonnegative(activeClaims, supportedActive, recoveredUseful, routineExtraCalls);
        }
    }

    public record Report(
            Identity identity,
            Caps caps,
            Status status,
            int executed,
            int skipped,
            int incomplete,
            long precisionNumerator,
            long precisionDenominator,
            long recallNumerator,
            long recallDenominator,
            int baselineOutcomes,
            int enabledOutcomes,
            int improvedCases,
            int tiedCases,
            List<String> regressions,
            List<String> violations,
            List<String> uncertainty,
            long inputTokens,
            long outputTokens,
            long injectedTokens,
            long transportAttempts,
            long latencyMillis,
            long moneyMicros,
            long inputDelta,
            long outputDelta) {
        public Report {
            regressions = List.copyOf(regressions);
            violations = List.copyOf(violations);
            uncertainty = List.copyOf(uncertainty);
        }

        public String utilityStatus() {
            return "utility-unqualified";
        }

        public String utilityEvidence() {
            return improvedCases > 0 ? "scripted-improvement-only" : "no-observed-improvement";
        }

        /** Bounded local metadata only: no source bytes, answers, credentials or model free-text. Exclude from learning. */
        public String sanitizedText() {
            return "mode=deterministic-infrastructure-only\nexcluded-from-learning=true\nutility=" + utilityStatus()
                    + "\nevidence=" + utilityEvidence() + "\nidentity=" + identity + "\ncaps=" + caps + "\nstatus="
                    + status
                    + "\nexecuted=" + executed + "\nskipped=" + skipped + "\nincomplete=" + incomplete
                    + "\nprecision=" + precisionNumerator + "/" + precisionDenominator
                    + "\nrecall=" + recallNumerator + "/" + recallDenominator
                    + "\nbaselineOutcomes=" + baselineOutcomes + "\nenabledOutcomes=" + enabledOutcomes
                    + "\nimprovedCases=" + improvedCases + "\ntiedCases=" + tiedCases + "\nregressions=" + regressions
                    + "\nviolations=" + violations + "\nuncertainty=" + uncertainty
                    + "\ninputTokens=" + inputTokens + "\noutputTokens=" + outputTokens + "\ninjectedTokens="
                    + injectedTokens
                    + "\ntransportAttempts=" + transportAttempts + "\nlatencyMillis=" + latencyMillis + "\nmoneyMicros="
                    + moneyMicros
                    + "\ninputDelta=" + inputDelta + "\noutputDelta=" + outputDelta + "\n";
        }
    }
}
