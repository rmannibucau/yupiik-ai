/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Trusted local-owner adapter over the shared journal, not another storage authority.
 * No paths, worker inputs, cleanup, publication, scheduling or provider access are accepted.
 * "Active" means the latest PUT for a (kind, entity) whose digest is not excluded; it does
 * not imply that a task is enabled or knowledge is approved. Backup copies confer no authority.
 */
@ApplicationScoped
public class BestieBackupOperations {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final BestieConfigurationService configuration;

    /** Inert constructor for Fusion's delegating application-scope subclass only. */
    protected BestieBackupOperations() {
        journal = null;
        mapper = null;
        clock = null;
        configuration = null;
    }

    public BestieBackupOperations(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final BestieConfigurationService configuration,
            final BestieManagement.Owner owner) {
        // Borrow the existing private-home Owner authority. No caller-selected owner ID.
        Objects.requireNonNull(owner, "Private-home owner is required");
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.configuration = Objects.requireNonNull(configuration);
    }

    /** No expiry, checkpoint or retention action is performed by listing. Journal reads recover normally. */
    public String list() {
        final var state = journal.snapshot();
        return mapper.toString(Map.of(
                "journalRevision", state.revision(),
                "backups",
                        state.entries().stream()
                                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                                        && entry.kind().equals("storage-backup")
                                        && !state.exclusions()
                                                .contains(entry.digests().getFirst()))
                                .map(this::reference)
                                .toList()));
    }

    /** Stable createdAt is an explicit part of the request and must be preserved on retry. */
    public String create(
            final String transactionId,
            final long expectedRevision,
            final String backupId,
            final List<String> sourceTransactions,
            final Instant createdAt) {
        identifier(transactionId);
        identifier(backupId);
        revision(expectedRevision);
        if (sourceTransactions == null
                || sourceTransactions.isEmpty()
                || sourceTransactions.size() > 128
                || new HashSet<>(sourceTransactions).size() != sourceTransactions.size()) {
            throw new IllegalArgumentException("Backup requires 1..128 distinct source transaction IDs");
        }
        sourceTransactions.forEach(BestieBackupOperations::identifier);
        if (createdAt == null || createdAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Backup requires a stable --created-at no later than the current clock");
        }
        final var policy = policy();
        if (!clock.instant().isBefore(createdAt.plus(policy.effectiveAge(null)))) {
            throw new IllegalArgumentException("Backup request has already expired under current retention");
        }
        final var state = journal.snapshot();
        final var selected = selected(state, sourceTransactions);
        final var result =
                journal.createBackup(transactionId, expectedRevision, backupId, selected, createdAt, policy, null);
        return mapper.toString(reference(result));
    }

    /**
     * Deliberately no preflight snapshot: missing committed bytes are precisely what this repairs.
     * The journal enforces current CAS, exclusions and expiry under its writer lock. Retry the same
     * digest/revision after an unknown acknowledgment; never retry with an older journal generation.
     */
    public String repair(final long expectedRevision, final String backupDigest) {
        revision(expectedRevision);
        if (backupDigest == null || !DIGEST.matcher(backupDigest).matches()) {
            throw new IllegalArgumentException("Repair requires a committed --backup-digest, never a path");
        }
        final var state = journal.restoreBackup(expectedRevision, backupDigest, clock.instant(), policy());
        return mapper.toString(Map.of(
                "journalRevision",
                state.revision(),
                "backupDigest",
                backupDigest,
                "status",
                "committed-references-repaired"));
    }

    private RetentionRules policy() {
        // Re-resolve on each explicit operation, not once at container construction.
        final var retention = configuration.resolve().settings().retention();
        final var global = new RetentionRules(
                retention == null ? RetentionRules.DEFAULT_MAX_AGE : Duration.parse(retention.maxAge()));
        final var backups = retention == null ? null : retention.backups();
        return new RetentionRules(global.effectiveAge(
                backups == null || backups.maxAge() == null ? null : Duration.parse(backups.maxAge())));
    }

    private Set<String> selected(final BestieJournal.Snapshot state, final List<String> transactions) {
        final var current = new HashMap<List<String>, BestieJournal.Entry>();
        final var byTransaction = new HashMap<String, BestieJournal.Entry>();
        final var forbidden = new HashSet<String>();
        for (final var entry : state.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT) {
                current.put(List.of(entry.kind(), entry.entityId()), entry);
                byTransaction.put(entry.transactionId(), entry);
                // Even a historical report/backup alias forbids copying the same bytes.
                if (entry.kind().equals("report") || entry.kind().equals("storage-backup")) {
                    forbidden.add(entry.digests().getFirst());
                }
            }
        }
        final var selected = new HashSet<String>();
        for (final var transaction : transactions) {
            final var entry = byTransaction.get(transaction);
            if (entry == null
                    || !entry.equals(current.get(List.of(entry.kind(), entry.entityId())))
                    || state.exclusions().contains(entry.digests().getFirst())
                    || forbidden.contains(entry.digests().getFirst())) {
                throw new IllegalArgumentException(
                        "Source must be a current non-report, non-backup committed reference");
            }
            selected.add(entry.digests().getFirst());
        }
        return Set.copyOf(selected);
    }

    private Map<String, Object> reference(final BestieJournal.Entry entry) {
        return Map.of(
                "backupId",
                entry.entityId(),
                "transactionId",
                entry.transactionId(),
                "journalRevision",
                entry.sequence(),
                "backupDigest",
                entry.digests().getFirst());
    }

    private static void identifier(final String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw new IllegalArgumentException("An opaque ID of 1..64 ASCII letters, digits, '-' or '_' is required");
        }
    }

    private static void revision(final long value) {
        if (value < 0) {
            throw new IllegalArgumentException("An explicit non-negative --expected-revision is required");
        }
    }
}
