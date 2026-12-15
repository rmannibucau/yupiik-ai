/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** Shared journal record access; the caller owns the journal and mapper. No secondary commit authority. */
public final class KnowledgeRecords {
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public KnowledgeRecords(final BestieJournal journal, final JsonMapper mapper) {
        this.journal = journal;
        this.mapper = mapper;
    }

    public long revision() {
        return journal.snapshot().revision();
    }

    /** One fully validated coherent boundary; never retain the result as cross-operation authority. */
    public ReadView readView(final Set<String> kinds) {
        return new ReadView(journal.readView(kinds));
    }

    /** Metadata includes excluded PUT identities; decoding never opens another journal boundary. */
    public final class ReadView {
        private final BestieJournal.Snapshot snapshot;
        private final Map<BestieJournal.Entry, byte[]> content;

        private ReadView(final BestieJournal.ReadView view) {
            snapshot = view.snapshot();
            content = view.content();
        }

        public BestieJournal.Snapshot snapshot() {
            return snapshot;
        }

        public List<BestieJournal.Entry> entries(final String kind) {
            return snapshot.entries().stream()
                    .filter(e -> e.operation() == BestieJournal.Operation.PUT
                            && e.kind().equals(kind))
                    .toList();
        }

        public boolean available(final BestieJournal.Entry entry) {
            return entry.digests().stream().noneMatch(snapshot.exclusions()::contains);
        }

        public <T> T read(final BestieJournal.Entry entry, final Class<T> type) {
            if (!available(entry)) {
                throw new BestieJournal.JournalException("revoked", "Content has been purged");
            }
            final var bytes = content.get(entry);
            require(bytes != null, "Record not selected in coherent read view");
            return mapper.fromString(type, new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /** Current durable content fences, including blobs whose PUT records were removed by purge. */
    public Set<String> exclusions() {
        return Set.copyOf(journal.snapshot().exclusions());
    }

    public boolean available(final BestieJournal.Entry entry) {
        final var exclusions = journal.snapshot().exclusions();
        return entry.digests().stream().noneMatch(exclusions::contains);
    }

    public void purge(final String transaction, final long revision, final Set<String> digests) {
        journal.purge(transaction, revision, digests);
    }

    /** Coordinator safety is independent of purgeable pins; join its owner before acknowledgment. */
    public void purgeExcludedCoordinatorContent() {
        final var snapshot = journal.snapshot();
        final var excludedSources = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("learning-source")
                        && entry.digests().stream().anyMatch(snapshot.exclusions()::contains))
                .map(BestieJournal.Entry::entityId)
                .collect(toSet());
        final var specifications =
                readEntries("task-transcript-owner", BestieTaskTranscriptPurge.Ownership.class).values().stream()
                        .filter(owner -> excludedSources.contains(owner.sourceId()))
                        .map(BestieTaskTranscriptPurge.Ownership::invocation)
                        .collect(toSet());
        new CoordinatorRecords(journal, mapper).purgeExcludedKnowledge(snapshot.revision(), specifications);
    }

    /** Explicit whole-home cleanup participant; unknown names never receive a completed purge receipt. */
    public void purgeUncommittedContent() {
        final var result = journal.purgePreparations(revision(), 256);
        if (!result.blocked().isEmpty()) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Uncommitted controlled-copy cleanup is pending");
        }
    }

    public List<BestieJournal.Entry> entries(final String kind) {
        return entries(Set.of(kind));
    }

    /** One fresh metadata boundary, including excluded PUT identities and digests. */
    public List<BestieJournal.Entry> entries(final Set<String> kinds) {
        return journal.snapshot().entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT && kinds.contains(e.kind()))
                .toList();
    }

    public <T> Optional<T> latest(final String kind, final String id, final Class<T> type) {
        return entries(kind).reversed().stream()
                .filter(e -> e.entityId().equals(id))
                .findFirst()
                .map(e -> read(e, type));
    }

    public <T> T read(final BestieJournal.Entry entry, final Class<T> type) {
        return mapper.fromString(
                type, new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
    }

    /** Fresh, validated live content in journal order; no per-record recovery or cross-call cache. */
    public <T> Map<BestieJournal.Entry, T> readEntries(final String kind, final Class<T> type) {
        return readEntries(kind, type, entry -> true);
    }

    /** Selection controls decoding only; recovery still validates all live blobs of every kind. */
    public <T> Map<BestieJournal.Entry, T> readEntries(
            final String kind, final Class<T> type, final Predicate<BestieJournal.Entry> selected) {
        final var values = new LinkedHashMap<BestieJournal.Entry, T>();
        journal.readEntries(kind).forEach((entry, bytes) -> {
            if (selected.test(entry)) {
                values.put(entry, mapper.fromString(type, new String(bytes, StandardCharsets.UTF_8)));
            }
        });
        return Collections.unmodifiableMap(values);
    }

    public BestieJournal.Entry commit(
            final String transaction, final long revision, final String kind, final String id, final Object value) {
        return journal.commit(
                transaction, revision, kind, id, mapper.toString(value).getBytes(StandardCharsets.UTF_8));
    }

    public BestieJournal.Entry commitDependent(
            final String transaction,
            final long revision,
            final String kind,
            final String id,
            final Object value,
            final Set<String> parents) {
        return journal.commitDependent(
                transaction, revision, kind, id, mapper.toString(value).getBytes(StandardCharsets.UTF_8), parents);
    }

    /** Opaque request fingerprints only; management receipts must not retain request content. */
    public String fingerprint(final Object value) {
        return KnowledgeCatalog.claimDigest(mapper.toString(value));
    }

    /** Canonical admitted specification identity shared across controller and worker JVMs. */
    public String specFingerprint(final RunSpec spec) {
        return BestieConfigurationFingerprint.digest(mapper, spec);
    }

    public static String transaction() {
        return UUID.randomUUID().toString();
    }

    public static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
