/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Conjunctive, baseline data restrictions, not permission grants. Identities must be resolved by trusted
 * code, including account/endpoint identity in destinations. No wildcard, alias or model interpretation
 * is performed. Task-specific exceptions are deliberately not representable as reusable grants.
 */
@JsonModel
public record KnowledgePolicy(List<Binding> bindings) {
    public KnowledgePolicy {
        Objects.requireNonNull(bindings, "bindings");
        if (bindings.isEmpty() || bindings.size() > 256) {
            throw new IllegalArgumentException("Between 1 and 256 policy bindings required");
        }
        bindings = bindings.stream()
                .distinct()
                .sorted(Comparator.comparing(Binding::policyId)
                        .thenComparing(Binding::revision)
                        .thenComparing(Binding::toString))
                .toList();
    }

    /** All actual dependencies participate, even when a model omits their citations. */
    public static KnowledgePolicy compose(
            final Map<String, KnowledgePolicy> actualInputs,
            final KnowledgePolicy runtimeCeiling,
            final Set<String> modelCitations) {
        Objects.requireNonNull(actualInputs, "actualInputs");
        Objects.requireNonNull(runtimeCeiling, "runtimeCeiling");
        if (actualInputs.size() > 256 || !actualInputs.keySet().containsAll(modelCitations)) {
            throw new IllegalArgumentException("Unknown citations or excessive dependencies");
        }
        final var all = new ArrayList<>(runtimeCeiling.bindings());
        actualInputs.forEach((id, policy) -> {
            text(id);
            all.addAll(policy.bindings());
        });
        // Keep distinct bindings, not a union of destinations grouped by data policy. Two observations
        // of the same policy revision can impose different ceilings; BOTH must continue to apply.
        return new KnowledgePolicy(all);
    }

    public boolean permits(final Destination destination, final Use use, final Instant now) {
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(use, "use");
        Objects.requireNonNull(now, "now");
        return bindings.stream()
                .allMatch(binding -> binding.destinations().contains(destination)
                        && now.isBefore(Instant.ofEpochMilli(binding.retainUntilEpochMilli()))
                        && binding.reusable()
                        && (use != Use.LEARN || binding.learningAllowed()));
    }

    /** The effective deadline is an intersection too, never the newest source's retention. */
    public Instant retainUntil() {
        return Instant.ofEpochMilli(bindings.stream()
                .mapToLong(Binding::retainUntilEpochMilli)
                .min()
                .orElseThrow());
    }

    /** Reuse includes publication; passing this check never authorizes an external side effect. */
    public enum Use {
        LEARN,
        REUSE
    }

    @JsonModel
    public record Destination(String kind, String identity) {
        public Destination {
            text(kind);
            text(identity);
        }
    }

    /** A non-reusable binding always denies learning and reuse, including exception-derived output. */
    @JsonModel
    public record Binding(
            String policyId,
            String revision,
            List<Destination> destinations,
            boolean learningAllowed,
            boolean reusable,
            long retainUntilEpochMilli) {
        public Binding {
            text(policyId);
            text(revision);
            Objects.requireNonNull(destinations, "destinations");
            if (destinations.size() > 64 || retainUntilEpochMilli < 0) {
                throw new IllegalArgumentException("Invalid binding bounds");
            }
            destinations = destinations.stream()
                    .distinct()
                    .sorted(Comparator.comparing(Destination::kind).thenComparing(Destination::identity))
                    .toList();
        }
    }

    private static void text(final String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 512
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid policy identity");
        }
    }
}
