/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.connection;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Binding;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Grant;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Controller-local receipts only, not a worker endpoint or a resource-drainage authority. */
public final class ManagedHttpsEvidence {
    static final String PENDING = "managed-https-pending-v1";
    static final String RUN_PENDING = "managed-https-run-pending-v1";
    static final String OBSERVED = "managed-https-observed-v1";
    static final String DRAINED = "managed-https-drained-v1";
    private static final int MAX_CAS_ATTEMPTS = 4;

    private final BestieJournal journal;

    public ManagedHttpsEvidence(final BestieJournal journal) {
        this.journal = Objects.requireNonNull(journal);
    }

    // At most one dispatch slot per run attempt/generation, even across sessions, processes and controller instances.
    // The slot is not reusable after an outcome, restart, or purge of its content. Counting only live blobs is unsafe.
    Optional<Pending> begin(final Binding binding, final Grant grant) {
        return begin(binding, grant, false);
    }

    Optional<Pending> begin(final Binding binding, final Grant grant, final boolean runWide) {
        final var attempt = attemptKey(binding.runId(), binding.attempt(), binding.generation());
        final var kind = runWide ? RUN_PENDING : PENDING;
        final var entity = runWide ? runKey(binding.runId()) : attempt;
        final var exact = digest(String.join(
                "\n",
                attempt,
                binding.process(),
                binding.session(),
                grant.contract(),
                grant.name().connection(),
                grant.name().operation(),
                grant.ownerRevision(),
                grant.fingerprint()));
        // Unique per contender: the journal's idempotent-commit path must not let two callers win the same slot.
        final var id = UUID.randomUUID().toString();
        for (int retry = 0; retry < MAX_CAS_ATTEMPTS; retry++) {
            final var snapshot = journal.snapshot();
            if (snapshot.entries().stream().anyMatch(entry -> pending(entry, kind, entity))) {
                return Optional.empty();
            }
            try {
                final var entry = journal.commit(id, snapshot.revision(), kind, entity, exact.getBytes(UTF_8));
                return Optional.of(new Pending(entry, exact));
            } catch (final BestieJournal.JournalException failure) {
                requireConflict(failure);
            }
        }
        throw contended();
    }

    void observe(final Pending pending, final NamedHttpsReads.Outcome outcome) {
        final var pendingId = pending.entry.transactionId();
        final var id = digest(OBSERVED + "\n" + pendingId);
        final var bytes =
                String.join("\n", pendingId, pending.exact, outcome.name()).getBytes(UTF_8);
        for (int retry = 0; retry < MAX_CAS_ATTEMPTS; retry++) {
            final var snapshot = journal.snapshot();
            if (!snapshot.entries().contains(pending.entry)) {
                throw new IllegalStateException("Managed HTTPS pending evidence unavailable");
            }
            try {
                journal.commit(id, snapshot.revision(), OBSERVED, pending.entry.entityId(), bytes);
                return;
            } catch (final BestieJournal.JournalException failure) {
                requireConflict(failure);
            }
        }
        throw contended();
    }

    /** Only the owner of the actual terminated client can publish this separate exact receipt. */
    void drained(final Pending pending) {
        final var id = drainageId(pending.entry);
        for (int retry = 0; retry < MAX_CAS_ATTEMPTS; retry++) {
            final var snapshot = journal.snapshot();
            if (!snapshot.entries().contains(pending.entry)) {
                throw new IllegalStateException("Managed HTTPS pending evidence unavailable");
            }
            try {
                journal.commit(
                        id, snapshot.revision(), DRAINED, pending.entry.entityId(), pending.exact.getBytes(UTF_8));
                return;
            } catch (final BestieJournal.JournalException failure) {
                requireConflict(failure);
            }
        }
        throw contended();
    }

    private static String drainageId(final BestieJournal.Entry pending) {
        return digest(DRAINED + "\n" + pending.transactionId());
    }

    /** Observation, exit, and restart are not drainage evidence. Read failure propagates. */
    public boolean hasUnresolvedDrainage(final String run, final String attempt, final long generation) {
        final var key = attemptKey(run, attempt, generation);
        final var runKey = runKey(run);
        final var view = journal.readView(Set.of(PENDING, RUN_PENDING, DRAINED));
        final var content = view.content();
        return view.snapshot().entries().stream()
                .filter(entry -> pending(entry, PENDING, key) || pending(entry, RUN_PENDING, runKey))
                .anyMatch(pending -> !content.containsKey(pending)
                        || content.entrySet().stream()
                                .noneMatch(
                                        entry -> DRAINED.equals(entry.getKey().kind())
                                                && pending.entityId()
                                                        .equals(entry.getKey().entityId())
                                                && drainageId(pending)
                                                        .equals(entry.getKey().transactionId())
                                                && Arrays.equals(content.get(pending), entry.getValue())));
    }

    private static boolean pending(final BestieJournal.Entry entry, final String kind, final String entity) {
        return entry.operation() == BestieJournal.Operation.PUT
                && kind.equals(entry.kind())
                && entity.equals(entry.entityId());
    }

    private static String runKey(final String run) {
        return digest(RUN_PENDING + "\n" + run);
    }

    private static String attemptKey(final String run, final String attempt, final long generation) {
        if (!ManagedHttpsInvocation.validBindingId(run)
                || !ManagedHttpsInvocation.validBindingId(attempt)
                || generation < 1) {
            throw new IllegalArgumentException("Invalid managed HTTPS attempt");
        }
        return digest(PENDING + "\n" + run + "\n" + attempt + "\n" + generation);
    }

    private static void requireConflict(final BestieJournal.JournalException failure) {
        if (!"stale-revision".equals(failure.code())) {
            throw failure;
        }
    }

    private static BestieJournal.JournalException contended() {
        return new BestieJournal.JournalException("stale-revision", "Managed HTTPS evidence publication contended");
    }

    private static String digest(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot bind managed HTTPS evidence", e);
        }
    }

    static final class Pending {
        private final BestieJournal.Entry entry;
        private final String exact;

        private Pending(final BestieJournal.Entry entry, final String exact) {
            this.entry = entry;
            this.exact = exact;
        }
    }
}
