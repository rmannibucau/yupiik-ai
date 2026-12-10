/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Conservative deterministic rubric. A result is advice, not publication or execution authority. */
public final class EvidenceRubric {
    public Assessment assess(final Risk risk, final List<Evidence> evidence, final Instant now) {
        Objects.requireNonNull(risk, "risk");
        Objects.requireNonNull(now, "now");
        if (evidence.size() > 256) {
            throw new IllegalArgumentException("Too much evidence");
        }
        final var identities = new HashSet<String>();
        final var groups = new ArrayList<HashSet<String>>();
        var contradiction = false;
        var unverifiedSupport = false;
        String claim = null;
        String scope = null;
        for (final var item : evidence) {
            if (claim != null && (!claim.equals(item.claimDigest()) || !scope.equals(item.scope()))) {
                throw new IllegalArgumentException("Cannot combine different claims or scopes");
            }
            claim = item.claimDigest();
            scope = item.scope();
            if (!identities.add(item.observationId())) {
                throw new IllegalArgumentException("Duplicate evidence observation");
            }
            if (now.toEpochMilli() < item.observedAtEpochMilli()
                    || !now.isBefore(item.policy().retainUntil())
                    || item.policy().bindings().stream()
                            .anyMatch(binding -> !binding.learningAllowed() || !binding.reusable())) {
                continue;
            }
            // A model restatement is never an independent observation or a trusted contradiction.
            if (item.kind() == Kind.MODEL_CLAIM) {
                continue;
            }
            if (item.polarity() == Polarity.CONTRADICTS) {
                contradiction = true;
                continue;
            }
            if (item.kind() != Kind.VERIFIED_OBSERVATION) {
                unverifiedSupport = true;
                continue;
            }
            // Merge connected provenance components, including transitive overlap. Counting receipts,
            // citations, model votes or retries would inflate confidence in one underlying event.
            final var roots = new HashSet<>(item.independenceRoots());
            for (int i = groups.size() - 1; i >= 0; i--) {
                if (groups.get(i).stream().anyMatch(roots::contains)) {
                    roots.addAll(groups.remove(i));
                    // Revisit all components after expanding roots (transitive overlap).
                    i = groups.size();
                }
            }
            groups.add(roots);
        }
        // Counts describe independent evidence, not a vote threshold or permission to widen scope.
        // Unverified low-risk source guidance is eligible without inventing a universal verification gate.
        final var decision = contradiction || risk != Risk.LOW
                ? Decision.REVIEW
                : !groups.isEmpty()
                        ? Decision.SUPPORTED
                        : unverifiedSupport ? Decision.UNVERIFIED : Decision.INSUFFICIENT;
        return new Assessment(decision, groups.size(), contradiction);
    }

    @JsonModel
    public enum Risk {
        LOW,
        ELEVATED,
        SENSITIVE
    }

    @JsonModel
    public enum Kind {
        VERIFIED_OBSERVATION,
        SOURCE_OBSERVATION,
        USER_STATEMENT,
        MODEL_CLAIM
    }

    @JsonModel
    public enum Polarity {
        SUPPORTS,
        CONTRADICTS
    }

    public enum Decision {
        SUPPORTED,
        UNVERIFIED,
        INSUFFICIENT,
        REVIEW
    }

    public record Assessment(Decision decision, int independentSupport, boolean contradiction) {}

    /**
     * Supplied by trusted provenance code, not directly by model output. Roots identify underlying
     * events/sources, not their summaries or retry IDs. claimDigest and scope bind support to one claim.
     */
    @JsonModel
    public record Evidence(
            String observationId,
            String claimDigest,
            String scope,
            List<String> independenceRoots,
            Kind kind,
            Polarity polarity,
            long observedAtEpochMilli,
            KnowledgePolicy policy) {
        public Evidence {
            text(observationId);
            text(scope);
            if (claimDigest == null
                    || claimDigest.length() != 64
                    || !claimDigest.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                throw new IllegalArgumentException("Invalid claim digest");
            }
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(polarity, "polarity");
            Objects.requireNonNull(policy, "policy");
            if (independenceRoots.isEmpty()
                    || independenceRoots.size() > 64
                    || observedAtEpochMilli < 0
                    || observedAtEpochMilli >= policy.retainUntil().toEpochMilli()) {
                throw new IllegalArgumentException("Invalid evidence bounds");
            }
            independenceRoots.forEach(EvidenceRubric::text);
            independenceRoots = independenceRoots.stream().distinct().sorted().toList();
        }
    }

    private static void text(final String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 512
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid evidence identity");
        }
    }
}
