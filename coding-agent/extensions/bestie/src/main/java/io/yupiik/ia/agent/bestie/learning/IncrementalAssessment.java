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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Pure incremental work selection. It neither scans historical sessions nor invokes a learner. */
public final class IncrementalAssessment {
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");

    /**
     * Only completed, unexpired assessments in the EXACT current context suppress work. Negative
     * assessments are reusable too, but any relevant knowledge/policy/authorization change invalidates
     * them. Model names and prompt hashes are intentionally absent from assessment identity.
     */
    public Plan plan(final List<Source> sources, final Context context, final Manifest previous, final Instant now) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(now, "now");
        if (sources.size() > 512) {
            throw new IllegalArgumentException("Too many sources");
        }
        final var known = new HashMap<Key, Receipt>();
        for (final var receipt : previous.receipts()) {
            known.put(receipt.key(), receipt);
        }
        final var seen = new HashSet<String>();
        final var assess = new ArrayList<Key>();
        final var reuse = new ArrayList<Key>();
        final var ineligible = new ArrayList<Key>();
        for (final var source : sources) {
            if (!seen.add(source.id())) {
                throw new IllegalArgumentException("Duplicate source identity");
            }
            final var key = new Key(source, context);
            final var receipt = known.get(key);
            if (!context.policy().permits(context.destination(), KnowledgePolicy.Use.LEARN, now)) {
                ineligible.add(key);
            } else if (receipt != null
                    && receipt.completedAtEpochMilli() <= now.toEpochMilli()
                    && now.toEpochMilli() < receipt.validUntilEpochMilli()) {
                reuse.add(key);
            } else {
                assess.add(key);
            }
        }
        return new Plan(assess, reuse, ineligible);
    }

    @JsonModel
    public record Source(String id, String version, String contentDigest) {
        public Source {
            text(id);
            text(version);
            if (contentDigest == null || !DIGEST.matcher(contentDigest).matches()) {
                throw new IllegalArgumentException("Invalid source content digest");
            }
        }
    }

    /** Revisions are trusted domain versions, not a model-selected cache namespace. */
    @JsonModel
    public record Context(
            String scope,
            String knowledgeRevision,
            String rubricVersion,
            String authorizationRevision,
            KnowledgePolicy policy,
            KnowledgePolicy.Destination destination) {
        public Context {
            text(scope);
            text(knowledgeRevision);
            text(rubricVersion);
            text(authorizationRevision);
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(destination, "destination");
        }
    }

    @JsonModel
    public record Key(Source source, Context context) {
        public Key {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(context, "context");
        }
    }

    @JsonModel
    public enum Outcome {
        CANDIDATE,
        NO_KNOWLEDGE,
        REJECTED
    }

    /** Failures, interrupted work and deferred work must not be written as completed receipts. */
    @JsonModel
    public record Receipt(Key key, Outcome outcome, long completedAtEpochMilli, long validUntilEpochMilli) {
        public Receipt {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(outcome, "outcome");
            if (completedAtEpochMilli < 0
                    || validUntilEpochMilli <= completedAtEpochMilli
                    || validUntilEpochMilli
                            > key.context().policy().retainUntil().toEpochMilli()
                    || !key.context()
                            .policy()
                            .permits(
                                    key.context().destination(),
                                    KnowledgePolicy.Use.LEARN,
                                    Instant.ofEpochMilli(completedAtEpochMilli))) {
                throw new IllegalArgumentException("Invalid assessment validity interval or policy");
            }
        }
    }

    /** Bounded data suitable for a journal blob; this service does not persist manifests. */
    @JsonModel
    public record Manifest(List<Receipt> receipts) {
        public Manifest {
            receipts = List.copyOf(receipts);
            if (receipts.size() > 512
                    || receipts.stream().map(Receipt::key).distinct().count() != receipts.size()) {
                throw new IllegalArgumentException("Excessive or duplicate assessment receipts");
            }
        }
    }

    public record Plan(List<Key> assess, List<Key> reuse, List<Key> ineligible) {
        public Plan {
            assess = List.copyOf(assess);
            reuse = List.copyOf(reuse);
            ineligible = List.copyOf(ineligible);
        }
    }

    private static void text(final String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 512
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid assessment identity");
        }
    }
}
