/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Small journal-backed catalog, not a publication adapter. All APIs are for trusted runtime code.
 * Evidence kinds, provenance, risk and dependency completeness must not be supplied by a model.
 * The journal is the ONLY durable authority; no cache, side files or direct blob writes are used.
 * The caller owns the mapper and journal. Reads return internal data, not an authorized API response.
 */
public final class KnowledgeCatalog {
    private static final String ITEM = "knowledge-item";
    private static final String SUPPORT = "knowledge-support";
    private static final int MAX_BYTES = 256 * 1024;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final EvidenceRubric rubric = new EvidenceRubric();

    public KnowledgeCatalog(final BestieJournal journal, final JsonMapper mapper) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    public BestieJournal.Entry commitSupport(
            final String transactionId,
            final long expectedRevision,
            final String evidenceId,
            final EvidenceRubric.Evidence evidence) {
        final var sources = evidence.policy().bindings().stream()
                .map(KnowledgePolicy.Binding::policyId)
                .filter(id -> id.startsWith(LearningSources.SOURCE_BINDING_PREFIX))
                .map(id -> id.substring(LearningSources.SOURCE_BINDING_PREFIX.length()))
                .collect(Collectors.toSet());
        final var parents = new BestieKnowledgeService(new KnowledgeRecords(journal, mapper))
                .provenance(Set.copyOf(evidence.independenceRoots()), sources);
        return journal.commitDependent(
                transactionId,
                expectedRevision,
                SUPPORT,
                evidenceId,
                encode(Objects.requireNonNull(evidence, "evidence")),
                parents);
    }

    /**
     * Creates an internally active item, invalidates it, or restores a stale item. Restoration requires
     * a NEW committed positive observation after the stale barrier, not a cached assessment, model
     * restatement, old receipt, or a new transaction wrapping a previously used observation identity.
     * Existing dependencies cannot be dropped, nor claim/scope/risk rewritten under the same identity.
     * This method never publishes to the ordinary coding-agent memory/skills stores.
     */
    public BestieJournal.Entry put(
            final String transactionId,
            final long expectedRevision,
            final String itemId,
            final Item proposed,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        identifier(itemId);
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(now, "now");
        final var snapshot = journal.snapshot();
        final var previousEntry = latest(snapshot, itemId);
        final var previous = previousEntry == null ? null : read(previousEntry, Item.class);
        final var supports = supports(snapshot, proposed.supportTransactions());
        validateSupports(proposed, supports, destination, now);
        final var policies = new LinkedHashMap<String, KnowledgePolicy>();
        for (int i = 0; i < supports.size(); i++) {
            policies.put(proposed.supportTransactions().get(i), supports.get(i).policy());
        }
        if (previous != null) {
            policies.put("previous-item", previous.policy());
        }
        final var effective = new Item(
                proposed.schemaVersion(),
                proposed.claim(),
                proposed.scope(),
                proposed.risk(),
                KnowledgePolicy.compose(policies, proposed.policy(), Set.of()),
                proposed.supportTransactions(),
                proposed.state());
        final var bytes = encode(effective);
        final var parents = proposed.supportTransactions().stream()
                .map(transaction -> supportEntry(snapshot, transaction))
                .flatMap(entry -> entry.digests().stream())
                .collect(Collectors.toSet());
        // Let the journal enforce exact idempotency (including kind/entity/content), even after later writes.
        if (snapshot.entries().stream().anyMatch(entry -> entry.transactionId().equals(transactionId))) {
            return journal.commitDependent(transactionId, expectedRevision, ITEM, itemId, bytes, parents);
        }
        if (snapshot.revision() != expectedRevision) {
            throw new IllegalStateException("Stale catalog revision");
        }
        if (previous == null) {
            require(effective.state() == State.ACTIVE, "New item must have supported active state");
        } else {
            require(
                    previous.claim().equals(effective.claim())
                            && previous.scope().equals(effective.scope())
                            && previous.risk() == effective.risk(),
                    "Claim, scope and risk are immutable");
            require(
                    effective.supportTransactions().containsAll(previous.supportTransactions()),
                    "Cannot drop dependencies");
            if (effective.state() == State.STALE) {
                require(
                        previous.state() == State.ACTIVE
                                && effective.supportTransactions().equals(previous.supportTransactions())
                                && effective.policy().equals(previous.policy()),
                        "Invalid stale transition");
            } else {
                require(previous.state() == State.STALE, "Active updates require invalidation first");
                final var previousObservations = supports(snapshot, previous.supportTransactions()).stream()
                        .map(EvidenceRubric.Evidence::observationId)
                        .toList();
                final var previousRoots = supports(snapshot, previous.supportTransactions()).stream()
                        .flatMap(evidence -> evidence.independenceRoots().stream())
                        .collect(Collectors.toSet());
                var fresh = false;
                for (int i = 0; i < supports.size(); i++) {
                    final var support = supports.get(i);
                    final var receipt = supportEntry(
                            snapshot, effective.supportTransactions().get(i));
                    if (receipt.sequence() > previousEntry.sequence()
                            && support.kind() != EvidenceRubric.Kind.MODEL_CLAIM
                            && support.polarity() == EvidenceRubric.Polarity.SUPPORTS
                            && !previousObservations.contains(support.observationId())
                            && support.independenceRoots().stream().noneMatch(previousRoots::contains)) {
                        fresh = true;
                    }
                }
                require(fresh, "Restoration requires newly committed support");
            }
        }
        if (effective.state() == State.ACTIVE) {
            require(effective.policy().permits(destination, KnowledgePolicy.Use.LEARN, now), "Policy denies learning");
            require(effective.policy().permits(destination, KnowledgePolicy.Use.REUSE, now), "Policy denies reuse");
            require(
                    eligibleAssessment(rubric.assess(effective.risk(), supports, now)),
                    "Evidence requires review or has no eligible source support");
        }
        return journal.commitDependent(transactionId, expectedRevision, ITEM, itemId, bytes, parents);
    }

    public Optional<Version> get(final String itemId) {
        identifier(itemId);
        final var entry = latest(journal.snapshot(), itemId);
        return entry == null ? Optional.empty() : Optional.of(new Version(entry.sequence(), read(entry, Item.class)));
    }

    /** Rechecks exclusions and evidence on every access; a stored ACTIVE flag alone is not eligibility. */
    public boolean eligible(final String itemId, final KnowledgePolicy.Destination destination, final Instant now) {
        identifier(itemId);
        final var snapshot = journal.snapshot();
        final var entry = latest(snapshot, itemId);
        if (entry == null) {
            return false;
        }
        final var item = read(entry, Item.class);
        if (item.state() != State.ACTIVE || !item.policy().permits(destination, KnowledgePolicy.Use.REUSE, now)) {
            return false;
        }
        final var evidence = supports(snapshot, item.supportTransactions());
        validateSupports(item, evidence, destination, now);
        return eligibleAssessment(rubric.assess(item.risk(), evidence, now));
    }

    /** Exposes honest qualification independently of activation and independent-source count. */
    public Optional<EvidenceRubric.Assessment> qualification(final String itemId, final Instant now) {
        identifier(itemId);
        final var snapshot = journal.snapshot();
        final var entry = latest(snapshot, itemId);
        if (entry == null) {
            return Optional.empty();
        }
        final var item = read(entry, Item.class);
        return Optional.of(rubric.assess(item.risk(), supports(snapshot, item.supportTransactions()), now));
    }

    private boolean eligibleAssessment(final EvidenceRubric.Assessment assessment) {
        return assessment.decision() == EvidenceRubric.Decision.SUPPORTED
                || assessment.decision() == EvidenceRubric.Decision.UNVERIFIED;
    }

    public static String claimDigest(final String claim) {
        Objects.requireNonNull(claim, "claim");
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(claim.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void validateSupports(
            final Item item,
            final List<EvidenceRubric.Evidence> supports,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        final var digest = claimDigest(item.claim());
        for (final var evidence : supports) {
            require(
                    digest.equals(evidence.claimDigest()) && item.scope().equals(evidence.scope()),
                    "Evidence claim/scope mismatch");
            // Invalidations must remain possible after expiry. Active admission/restoration cannot use
            // expired, exception-only or destination-incompatible support.
            if (item.state() == State.ACTIVE) {
                require(
                        evidence.observedAtEpochMilli() <= now.toEpochMilli()
                                && evidence.policy().permits(destination, KnowledgePolicy.Use.LEARN, now),
                        "Evidence policy/time invalid");
            }
        }
    }

    private List<EvidenceRubric.Evidence> supports(
            final BestieJournal.Snapshot snapshot, final List<String> transactions) {
        final var values = new ArrayList<EvidenceRubric.Evidence>();
        for (final var transaction : transactions) {
            values.add(read(supportEntry(snapshot, transaction), EvidenceRubric.Evidence.class));
        }
        return List.copyOf(values);
    }

    private BestieJournal.Entry supportEntry(final BestieJournal.Snapshot snapshot, final String transaction) {
        return snapshot.entries().stream()
                .filter(entry -> entry.transactionId().equals(transaction)
                        && entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(SUPPORT))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Support has no committed receipt"));
    }

    private BestieJournal.Entry latest(final BestieJournal.Snapshot snapshot, final String itemId) {
        return snapshot.entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(ITEM)
                        && entry.entityId().equals(itemId))
                .findFirst()
                .orElse(null);
    }

    private <T> T read(final BestieJournal.Entry entry, final Class<T> type) {
        final var bytes = journal.readBlob(entry.digests().getFirst());
        require(bytes.length <= MAX_BYTES, "Catalog record exceeds limit");
        return mapper.fromString(type, new String(bytes, StandardCharsets.UTF_8));
    }

    private byte[] encode(final Object value) {
        final var bytes = mapper.toString(value).getBytes(StandardCharsets.UTF_8);
        require(bytes.length <= MAX_BYTES, "Catalog record exceeds limit");
        return bytes;
    }

    private static void identifier(final String value) {
        require(value != null && ID.matcher(value).matches(), "Invalid catalog identity");
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    @JsonModel
    public enum State {
        ACTIVE,
        STALE
    }

    @JsonModel
    public record Item(
            int schemaVersion,
            String claim,
            String scope,
            EvidenceRubric.Risk risk,
            KnowledgePolicy policy,
            List<String> supportTransactions,
            State state) {
        public Item {
            require(schemaVersion == 1, "Unsupported catalog schema");
            require(claim != null && !claim.isBlank() && claim.length() <= 16384, "Invalid claim");
            require(scope != null && !scope.isBlank() && scope.length() <= 512, "Invalid scope");
            Objects.requireNonNull(risk, "risk");
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(state, "state");
            supportTransactions = List.copyOf(supportTransactions);
            require(
                    !supportTransactions.isEmpty()
                            && supportTransactions.size() <= 64
                            && supportTransactions.stream().distinct().count() == supportTransactions.size(),
                    "Invalid support references");
            supportTransactions.forEach(KnowledgeCatalog::identifier);
            supportTransactions = supportTransactions.stream().sorted().toList();
        }
    }

    public record Version(long revision, Item item) {}
}
