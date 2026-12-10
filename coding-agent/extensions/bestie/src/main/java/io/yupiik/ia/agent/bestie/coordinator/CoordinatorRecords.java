/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static java.util.stream.Collectors.toSet;
import static java.util.stream.Collectors.toUnmodifiableSet;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Observation;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunView;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Schedule;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;

/** Standalone journal codec shared by controller and read-only inspection; never owns a runtime. */
public final class CoordinatorRecords {
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public CoordinatorRecords(final BestieJournal journal, final JsonMapper mapper) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public Loaded read() {
        final var view = journal.readView(Set.of("coordinator", "run-retention", "run-content"));
        final var snapshot = view.snapshot();
        // Take the defensive content copy once, then resolve references only within this observation.
        final var blobs = new HashMap<String, byte[]>();
        view.content().forEach((entry, bytes) -> blobs.put(entry.digests().getFirst(), bytes));
        final Function<String, byte[]> content = digest -> {
            if (snapshot.exclusions().contains(digest)) {
                throw new BestieJournal.JournalException("revoked", "Content has been purged");
            }
            final var bytes = blobs.get(digest);
            if (bytes == null) {
                throw new BestieJournal.JournalException("not-ready", "Coordinator content is unavailable");
            }
            return bytes;
        };
        final var retention = retention(snapshot, content);
        final var privacy = privacy(snapshot);
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals("coordinator")) {
                final var state = mapper.fromBytes(
                        SeparatedCommit.class, content.apply(entry.digests().getFirst()));
                requireVersion(state);
                final var runs = new HashMap<>(state.runs());
                state.contents().forEach((id, digest) -> {
                    final var run = Objects.requireNonNull(runs.get(id), "Content has no run");
                    final var fence = retention.get(id);
                    if (privacy.contains(id)) {
                        return;
                    }
                    if (snapshot.exclusions().contains(digest)) {
                        if (fence == null || !fence.redacted()) {
                            throw new BestieJournal.JournalException(
                                    "reconciliation-required", "Run content was excluded without a routine fence");
                        }
                        return;
                    }
                    if (fence != null && fence.redacted()) {
                        return;
                    }
                    final var runContent = mapper.fromBytes(RunContent.class, content.apply(digest));
                    if (!id.equals(runContent.runId()) || run.generation() != runContent.generation()) {
                        throw new BestieJournal.JournalException(
                                "reconciliation-required", "Run content identity changed");
                    }
                    runs.put(
                            id,
                            withContent(run, runContent.summary(), runContent.checkpoints(), runContent.outcomeText()));
                });
                retention.forEach((id, metadata) -> {
                    if (metadata.redacted() && runs.containsKey(id)) {
                        runs.put(id, redact(runs.get(id), metadata));
                    }
                });
                privacy.forEach(id -> {
                    if (runs.containsKey(id)) {
                        runs.put(id, privacyRedact(runs.get(id)));
                    }
                });
                return new Loaded(
                        snapshot.revision(),
                        new State(runs, state.schedules(), state.receipts()),
                        true,
                        state.terminals(),
                        Integer.valueOf(2).equals(state.contentVersion()) ? state.isolatedRuns() : Set.of());
            }
        }
        return new Loaded(snapshot.revision(), new State(Map.of(), Map.of(), Map.of()), false, Map.of(), Set.of());
    }

    /**
     * Controller persistence boundary. Publish disposable bytes first and independent authority last.
     * A conflict/crash may leave an orphan content PUT, never a partially updated coordinator.
     * Such PUTs are included in retention by run identity. No historical mixed blob is deleted or
     * reclassified as disposable. References are deliberately NOT journal dependencies: deleting a
     * summary must never delete the safety state which refers to its former digest.
     */
    public void publish(final long expectedRevision, final Commit next) {
        final var snapshot = journal.snapshot();
        if (snapshot.revision() != expectedRevision) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator changed");
        }
        final var prior = snapshot.entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("coordinator"))
                .findFirst()
                .map(entry -> mapper.fromBytes(
                        SeparatedCommit.class, journal.readBlob(entry.digests().getFirst())))
                .orElse(null);
        if (prior != null) {
            requireVersion(prior);
        }
        // Earlier envelopes still embedded worker-authored reason/qualification text.
        // Rewriting them does not qualify their historical blobs for physical deletion.
        final var isolatedRuns = new HashSet<>(
                prior != null && Integer.valueOf(2).equals(prior.contentVersion())
                        ? prior.isolatedRuns()
                        : Set.<String>of());
        next.runs().keySet().stream()
                .filter(id -> prior == null || !prior.runs().containsKey(id))
                .forEach(isolatedRuns::add);
        final var retention = retention(snapshot);
        final var privacy = privacy(snapshot);
        final var runs = new HashMap<String, Run>();
        final var contents = new HashMap<String, String>();
        long revision = expectedRevision;
        for (final var run : next.runs().values()) {
            if (privacy.contains(run.id())) {
                runs.put(run.id(), privacyRedact(run));
                continue;
            }
            final var fence = retention.get(run.id());
            if (fence != null && fence.redacted()) {
                runs.put(run.id(), redact(run, fence));
                continue;
            }
            final var summary = run.outcome() == null ? null : run.outcome().summary();
            runs.put(run.id(), withoutContent(run));
            if (run.outcome() == null && run.checkpoints().isEmpty()) {
                continue;
            }
            final var outcome = run.outcome();
            final var text = outcome == null
                    ? null
                    : new OutcomeText(
                            outcome.reason(),
                            outcome.evidence() == null
                                    ? null
                                    : outcome.evidence().stream()
                                            .map(TaskOutcome.Evidence::qualification)
                                            .toList());
            final var bytes =
                    mapper.toBytes(new RunContent(run.id(), run.generation(), summary, run.checkpoints(), text));
            final String digest;
            try {
                digest = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (final NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            final var known = snapshot.entries().stream()
                    .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("run-content")
                            && entry.entityId().equals(run.id())
                            && entry.digests().getFirst().equals(digest)
                            && !snapshot.exclusions().contains(digest));
            if (!known) {
                revision = journal.commit(UUID.randomUUID().toString(), revision, "run-content", run.id(), bytes)
                        .sequence();
            }
            contents.put(run.id(), digest);
        }
        journal.commit(
                UUID.randomUUID().toString(),
                revision,
                "coordinator",
                "runtime",
                mapper.toBytes(new SeparatedCommit(
                        runs, next.schedules(), next.receipts(), next.terminals(), contents, isolatedRuns, 2)));
    }

    private void requireVersion(final SeparatedCommit state) {
        if (state.contentVersion() != null && state.contentVersion() != 2) {
            throw new BestieJournal.JournalException("reconciliation-required", "Unknown coordinator content format");
        }
    }

    private Set<String> privacy(final BestieJournal.Snapshot snapshot) {
        return snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("run-privacy-fence"))
                .map(BestieJournal.Entry::entityId)
                .collect(toUnmodifiableSet());
    }

    /**
     * Joins management purge with coordinator-owned output copies. Pins are opaque identities, not
     * journal dependencies of safety authority. Privacy overrides routine holds, but never releases
     * claims or asserts termination. Admitted task configuration is independent of selected knowledge.
     */
    public void purgeExcludedKnowledge(final long expectedRevision, final Set<String> excludedSourceSpecifications) {
        var snapshot = journal.snapshot();
        if (snapshot.revision() != expectedRevision) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator privacy ownership changed");
        }
        if (snapshot.entries().size() > 10000) {
            throw new BestieJournal.JournalException("capacity-exhausted", "Coordinator privacy manifest is held");
        }
        final var initial = snapshot;
        final var excludedPins = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("knowledge-pin")
                        && snapshotExcludes(entry, initial))
                .map(BestieJournal.Entry::entityId)
                .collect(toSet());
        var loaded = read();
        for (final var identity : excludedSourceSpecifications) {
            if (loaded.state().runs().values().stream()
                            .filter(run -> identity.equals(BestieConfigurationFingerprint.digest(mapper, run.spec())))
                            .count()
                    > 1) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Ambiguous source-to-run ownership is held");
            }
        }
        final var affected = new HashSet<>(privacy(snapshot));
        loaded.state().runs().values().stream()
                .filter(run -> run.spec().pins().values().stream().anyMatch(excludedPins::contains)
                        || excludedSourceSpecifications.contains(
                                BestieConfigurationFingerprint.digest(mapper, run.spec())))
                .map(Run::id)
                .forEach(affected::add);
        if (affected.isEmpty()) {
            return;
        }
        if (snapshot.revision() != loaded.revision()) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator privacy selection changed");
        }
        purgeSelectedCopies(affected);
    }

    /** Report owner admission: the selection IS the existing fence, in one CAS publication.
     * There is no crash window between durable intent and operative runtime fencing.
     */
    public void fenceReportRun(final long expectedRevision, final ReportPrivacyService.Intent intent) {
        final var loaded = read();
        final var run = loaded.state().runs().get(intent.runId());
        if (loaded.revision() != expectedRevision) {
            throw new BestieJournal.JournalException("stale-revision", "Report privacy authority changed");
        }
        if (run == null
                || run.generation() != intent.generation()
                || run.invocation() != intent.invocation()
                || !Objects.equals(run.attempt(), intent.publication().context().attemptId())
                || !BestieConfigurationFingerprint.digest(mapper, run.spec()).equals(intent.specification())) {
            throw new BestieJournal.JournalException("reconciliation-required", "Report run binding changed");
        }
        journal.commit(intent.identity(), expectedRevision, "run-privacy-fence", run.id(), mapper.toBytes(intent));
    }

    /** Metadata-only inventory of roots the selected run cleanup can retire. Not purge authority. */
    public List<BestieJournal.Entry> previewReportRunPurge(final long expectedRevision, final String runId) {
        final var snapshot = journal.snapshot();
        if (snapshot.revision() != expectedRevision) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator privacy selection changed");
        }
        if (snapshot.entries().size() > 10000) {
            throw new BestieJournal.JournalException("capacity-exhausted", "Coordinator privacy manifest is held");
        }
        final var roots = new ArrayList<BestieJournal.Entry>();
        snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && (entry.kind().equals("run-content") || entry.kind().equals("coordinator-retention-content"))
                        && entry.entityId().equals(runId))
                .forEach(roots::add);
        // Historical mixed generations are migrated, not blindly purged. Inventory their downstream
        // copies too; the existing migration owner still decides whether retiring them is safe.
        for (final var record : journal.readEntries("coordinator").entrySet()) {
            final var bytes = record.getValue();
            final var decoded = mapper.fromBytes(SeparatedCommit.class, bytes);
            if (!decoded.runs().containsKey(runId)) {
                continue;
            }
            final var known = knownFields(
                    mapper.fromBytes(Object.class, bytes), mapper.fromBytes(Object.class, mapper.toBytes(decoded)));
            if (!known
                    || (decoded.contentVersion() != null && !Integer.valueOf(2).equals(decoded.contentVersion()))
                    || hasContent(decoded.runs().get(runId))) {
                roots.add(record.getKey());
            }
        }
        if (journal.snapshot().revision() != expectedRevision) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator privacy inventory changed");
        }
        return List.copyOf(roots);
    }

    /** Cleanup is strictly selected, not an implicit retry of unrelated home-wide privacy debt. */
    public void purgeReportRun(final long expectedRevision, final String runId) {
        final var snapshot = journal.snapshot();
        if (snapshot.revision() != expectedRevision || !privacy(snapshot).contains(runId)) {
            throw new BestieJournal.JournalException("stale-revision", "Selected run privacy fence required");
        }
        if (snapshot.entries().size() > 10000) {
            throw new BestieJournal.JournalException("capacity-exhausted", "Coordinator privacy manifest is held");
        }
        purgeSelectedCopies(Set.of(runId));
    }

    private void purgeSelectedCopies(final Set<String> affected) {
        var snapshot = journal.snapshot();
        for (final var id : affected.stream().sorted().toList()) {
            if (!privacy(snapshot).contains(id)) {
                journal.commit(
                        UUID.randomUUID().toString(),
                        snapshot.revision(),
                        "run-privacy-fence",
                        id,
                        mapper.toBytes(Map.of("runId", id)));
                snapshot = journal.snapshot();
            }
        }
        // Advance current authority before retiring an older mixed inline generation. Durable
        // per-owner intent above prevents interrupted publication from restoring selected prose.
        final var loaded = read();
        final var currentBytes = journal.readBlob(journal.snapshot().entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("coordinator"))
                .findFirst()
                .orElseThrow()
                .digests()
                .getFirst());
        final var current = mapper.fromBytes(SeparatedCommit.class, currentBytes);
        if (!knownFields(
                mapper.fromBytes(Object.class, currentBytes),
                mapper.fromBytes(Object.class, mapper.toBytes(current)))) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Unknown current coordinator safety schema is held");
        }
        if (current.contents().keySet().stream().anyMatch(affected::contains)
                || current.runs().values().stream()
                        .anyMatch(run -> affected.contains(run.id()) && (hasContent(run) || !run.cancelRequested()))) {
            publish(
                    loaded.revision(),
                    new Commit(
                            loaded.state().runs(),
                            loaded.state().schedules(),
                            loaded.state().receipts(),
                            loaded.terminals()));
        }
        snapshot = journal.snapshot();
        final var copySnapshot = snapshot;
        final var copies = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && (entry.kind().equals("run-content") || entry.kind().equals("coordinator-retention-content"))
                        && affected.contains(entry.entityId())
                        && !snapshotExcludes(entry, copySnapshot))
                .toList();
        for (var offset = 0; offset < copies.size(); offset += 256) {
            journal.purge(
                    UUID.randomUUID().toString(),
                    journal.snapshot().revision(),
                    copies.subList(offset, Math.min(offset + 256, copies.size())).stream()
                            .flatMap(entry -> entry.digests().stream())
                            .collect(toSet()));
        }
        final var historical = journal.readEntries("coordinator");
        final var processed = new HashSet<String>();
        for (final var record : historical.entrySet()) {
            final var entry = record.getKey();
            if (!processed.add(entry.digests().getFirst())) {
                continue;
            }
            final var bytes = record.getValue();
            final var decoded = mapper.fromBytes(SeparatedCommit.class, bytes);
            if (decoded.runs().keySet().stream().noneMatch(affected::contains)) {
                continue;
            }
            final var known = knownFields(
                    mapper.fromBytes(Object.class, bytes), mapper.fromBytes(Object.class, mapper.toBytes(decoded)));
            if (known
                    && (decoded.contentVersion() == null || Integer.valueOf(2).equals(decoded.contentVersion()))
                    && decoded.runs().values().stream()
                            .filter(run -> affected.contains(run.id()))
                            .noneMatch(this::hasContent)) {
                continue;
            }
            final var migration =
                    historicalMigration(bytes, affected, read().state().runs());
            if (migration.safety() == null
                    || journal.migrateHistoricalCoordinator(
                                    journal.snapshot().revision(),
                                    entry,
                                    migration.safety(),
                                    migration.transfers(),
                                    256)
                            .deleted()
                            .isEmpty()) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Coordinator controlled-copy purge is pending");
            }
        }
    }

    private boolean snapshotExcludes(final BestieJournal.Entry entry, final BestieJournal.Snapshot snapshot) {
        return entry.digests().stream().anyMatch(snapshot.exclusions()::contains);
    }

    private Run privacyRedact(final Run run) {
        final var stripped = withoutContent(run);
        return new Run(
                stripped.id(),
                stripped.spec(),
                stripped.source(),
                stripped.intent(),
                stripped.status(),
                stripped.generation(),
                stripped.invocation(),
                stripped.claimsHeld(),
                true,
                stripped.attempt(),
                stripped.boot(),
                stripped.pid(),
                stripped.processStart(),
                stripped.leaseUntil(),
                stripped.invocationDeadline(),
                stripped.nextEligible(),
                stripped.outcome(),
                stripped.checkpoints(),
                stripped.reason());
    }

    /** Trusted non-content owner metadata. Historical fences cannot be undone by index replay. */
    public Map<String, ContentRetention> retention(final BestieJournal.Snapshot snapshot) {
        return retention(snapshot, journal::readBlob);
    }

    private Map<String, ContentRetention> retention(
            final BestieJournal.Snapshot snapshot, final Function<String, byte[]> content) {
        final var result = new HashMap<String, ContentRetention>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals("run-retention")) {
                mapper.fromBytes(
                                ContentRetentions.class,
                                content.apply(entry.digests().getFirst()))
                        .runs()
                        .forEach((id, metadata) -> result.merge(id, metadata, this::merge));
            }
        }
        return Map.copyOf(result);
    }

    private ContentRetention merge(final ContentRetention previous, final ContentRetention next) {
        if (previous.generation() != next.generation() || !previous.terminalAt().equals(next.terminalAt())) {
            throw new BestieJournal.JournalException("reconciliation-required", "Terminal content identity changed");
        }
        return new ContentRetention(
                previous.generation(),
                previous.terminalAt(),
                Instant.parse(previous.expiresAt()).isBefore(Instant.parse(next.expiresAt()))
                        ? previous.expiresAt()
                        : next.expiresAt(),
                previous.redacted() || next.redacted());
    }

    /**
     * Qualifies only fully understood inline historical envelopes. A structural round trip checks
     * every original field (including nested records) before any typed rewrite: opaque legacyState,
     * future record fields and unknown versions are holds, not permission to decode-and-drop.
     * This compatibility entry point requires every owner to be selected. The maintenance entry
     * point can also preserve safety-only survivors. Neither confers v2 isolation on legacy runs.
     */
    public byte[] historicalSafety(final byte[] source, final Map<String, Run> selected) {
        return historicalMigration(source, selected.keySet(), selected).safety();
    }

    /**
     * Ownership is rooted in the current journal, never in the historical envelope itself.
     * Every survivor's disposable bytes are round-trip proven in a separate source/owner-bound copy.
     * All owners' prose is removed from the independent safety archive. Neither that archive nor the
     * transferred content depends on the deleted mixed parent; lineage is a non-content receipt.
     */
    public HistoricalMigration historicalMigration(
            final byte[] source, final Set<String> selected, final Map<String, Run> owners) {
        try {
            final var raw = mapper.fromBytes(Object.class, source);
            final var decoded = mapper.fromBytes(SeparatedCommit.class, source);
            if (decoded.contentVersion() != null
                    || !decoded.contents().isEmpty()
                    || decoded.runs().isEmpty()
                    || decoded.runs().entrySet().stream()
                            .anyMatch(entry ->
                                    !entry.getKey().equals(entry.getValue().id()))
                    || decoded.runs().values().stream().anyMatch(run -> {
                        final var current = owners.get(run.id());
                        return current == null
                                || !run.spec().equals(current.spec())
                                || !Objects.equals(run.source(), current.source())
                                || !Objects.equals(run.intent(), current.intent())
                                || run.generation() > current.generation();
                    })
                    || !knownFields(raw, mapper.fromBytes(Object.class, mapper.toBytes(decoded)))) {
                return new HistoricalMigration(null, "legacy-schema-or-ownership-held", Map.of());
            }
            if (decoded.runs().values().stream().noneMatch(this::hasContent)) {
                return new HistoricalMigration(null, "legacy-safety-only-held", Map.of());
            }
            final var transfers = new HashMap<String, byte[]>();
            for (final var run : decoded.runs().values()) {
                if (hasContent(run) && !selected.contains(run.id())) {
                    final var outcome = run.outcome();
                    final var text = outcome == null
                            ? null
                            : new OutcomeText(
                                    outcome.reason(),
                                    outcome.evidence() == null
                                            ? null
                                            : outcome.evidence().stream()
                                                    .map(TaskOutcome.Evidence::qualification)
                                                    .toList());
                    final var content = new RunContent(
                            run.id(),
                            run.generation(),
                            outcome == null ? null : outcome.summary(),
                            run.checkpoints(),
                            text);
                    final var sourceDigest = HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(source));
                    final var bytes = mapper.toBytes(new HistoricalRunContent(sourceDigest, content));
                    final var restored =
                            mapper.fromBytes(HistoricalRunContent.class, bytes).content();
                    if (!run.equals(withContent(
                            withoutContent(run), restored.summary(), restored.checkpoints(), restored.outcomeText()))) {
                        return new HistoricalMigration(null, "legacy-content-transfer-unproven", Map.of());
                    }
                    transfers.put(run.id(), bytes);
                }
            }
            if (transfers.size() > 128) {
                return new HistoricalMigration(null, "legacy-content-transfer-capacity-held", Map.of());
            }
            final var stripped = new HashMap<String, Run>();
            decoded.runs().forEach((id, run) -> stripped.put(id, withoutContent(run)));
            final var safety = mapper.toBytes(new SeparatedCommit(
                    stripped,
                    decoded.schedules(),
                    decoded.receipts(),
                    decoded.terminals(),
                    decoded.contents(),
                    decoded.isolatedRuns(),
                    decoded.contentVersion()));
            // Independent proof: remove only the enumerated disposable fields from the original
            // generic tree, then require exact equality with the archive. A successful typed decode
            // alone is not proof that safety/accounting or future fields survived the rewrite.
            final var archived = mapper.fromBytes(Object.class, safety);
            if (!knownFields(safetyTree(raw), archived)
                    || !Objects.equals(safetyTree(mapper.fromBytes(Object.class, mapper.toBytes(decoded))), archived)) {
                return new HistoricalMigration(null, "legacy-safety-preservation-unproven", Map.of());
            }
            return new HistoricalMigration(safety, "known-inline-safety-proven", Map.copyOf(transfers));
        } catch (final RuntimeException | NoSuchAlgorithmException unknown) {
            return new HistoricalMigration(null, "legacy-schema-or-ownership-held", Map.of());
        }
    }

    private boolean hasContent(final Run run) {
        return !run.equals(withoutContent(run));
    }

    private Object safetyTree(final Object value) {
        final var envelope = new HashMap<Object, Object>((Map<?, ?>) value);
        final var runs = new HashMap<Object, Object>();
        ((Map<?, ?>) envelope.get("runs")).forEach((id, item) -> {
            final var run = new HashMap<Object, Object>((Map<?, ?>) item);
            run.put("checkpoints", Map.of());
            if (run.get("outcome") instanceof Map<?, ?> outcome) {
                final var retained = new HashMap<Object, Object>(outcome);
                retained.remove("summary");
                retained.remove("reason");
                if (retained.get("evidence") instanceof List<?> evidence) {
                    retained.put(
                            "evidence",
                            evidence.stream()
                                    .map(entry -> {
                                        final var reference = new HashMap<>((Map<?, ?>) entry);
                                        reference.remove("qualification");
                                        return reference;
                                    })
                                    .toList());
                }
                run.put("outcome", retained);
            }
            runs.put(id, run);
        });
        envelope.put("runs", runs);
        return envelope;
    }

    public record HistoricalMigration(byte[] safety, String status, Map<String, byte[]> transfers) {}

    /** Non-authoritative historical copy. Its original source and owner remain inspectable after purge. */
    @JsonModel
    public record HistoricalRunContent(String sourceDigest, RunContent content) {}

    private boolean knownFields(final Object original, final Object encoded) {
        if (original instanceof Map<?, ?> fields && encoded instanceof Map<?, ?> known) {
            return fields.entrySet().stream()
                    .allMatch(entry -> known.containsKey(entry.getKey())
                            && knownFields(entry.getValue(), known.get(entry.getKey())));
        }
        if (original instanceof List<?> items && encoded instanceof List<?> known) {
            return items.size() == known.size()
                    && IntStream.range(0, items.size())
                            .allMatch(index -> knownFields(items.get(index), known.get(index)));
        }
        return Objects.equals(original, encoded);
    }

    private Run redact(final Run run, final ContentRetention metadata) {
        if (!run.status().terminal() || run.claimsHeld() || run.generation() != metadata.generation()) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "A content-fenced run cannot regain execution authority");
        }
        return withoutContent(run);
    }

    private Run withoutContent(final Run run) {
        final var outcome = run.outcome();
        return replaceContent(
                run,
                outcome == null
                        ? null
                        : new TaskOutcome(
                                outcome.status(),
                                null,
                                outcome.artifacts(),
                                outcome.evidence() == null
                                        ? null
                                        : outcome.evidence().stream()
                                                .map(item -> new TaskOutcome.Evidence(item.reference(), null))
                                                .toList(),
                                outcome.checkpoint(),
                                null,
                                outcome.nextEvaluation()),
                Map.of());
    }

    private Run withContent(
            final Run run, final String summary, final Map<String, String> checkpoints, final OutcomeText text) {
        final var outcome = run.outcome();
        if (text != null
                && (outcome == null
                        || (outcome.evidence() == null
                                ? text.qualifications() != null
                                : text.qualifications() == null
                                        || text.qualifications().size()
                                                != outcome.evidence().size()))) {
            throw new BestieJournal.JournalException("reconciliation-required", "Run outcome text identity changed");
        }
        final List<TaskOutcome.Evidence> evidence;
        if (outcome == null || outcome.evidence() == null) {
            evidence = null;
        } else if (text == null) {
            evidence = outcome.evidence();
        } else {
            evidence = IntStream.range(0, outcome.evidence().size())
                    .mapToObj(index -> new TaskOutcome.Evidence(
                            outcome.evidence().get(index).reference(),
                            text.qualifications().get(index)))
                    .toList();
        }
        // Retain references/dispositions, not worker-authored prose masquerading as safety state.
        final var replaced = outcome == null
                ? null
                : new TaskOutcome(
                        outcome.status(),
                        summary,
                        outcome.artifacts(),
                        evidence,
                        outcome.checkpoint(),
                        text == null ? outcome.reason() : text.reason(),
                        outcome.nextEvaluation());
        return replaceContent(run, replaced, checkpoints);
    }

    private Run replaceContent(final Run run, final TaskOutcome replaced, final Map<String, String> checkpoints) {
        return new Run(
                run.id(),
                run.spec(),
                run.source(),
                run.intent(),
                run.status(),
                run.generation(),
                run.invocation(),
                run.claimsHeld(),
                run.cancelRequested(),
                run.attempt(),
                run.boot(),
                run.pid(),
                run.processStart(),
                run.leaseUntil(),
                run.invocationDeadline(),
                run.nextEligible(),
                replaced,
                checkpoints,
                run.reason());
    }

    /** Non-repairing status-only projection; never loads disposable run prose or repairs the journal. */
    public Statuses inspectStatuses() {
        return journal.inspect(inspection -> {
            final var snapshot = inspection.snapshot();
            for (final var entry : snapshot.entries().reversed()) {
                if (entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("coordinator")) {
                    final var state = mapper.fromBytes(
                            SeparatedCommit.class,
                            inspection.readBlob(entry.digests().getFirst()));
                    requireVersion(state);
                    return new Statuses(
                            snapshot.revision(),
                            true,
                            state.runs().values().stream().map(Run::status).toList());
                }
            }
            return new Statuses(snapshot.revision(), false, List.of());
        });
    }

    public record Statuses(long revision, boolean recorded, List<RunStatus> values) {
        public Statuses {
            values = List.copyOf(values);
        }
    }

    public Observation observe() {
        final var loaded = read();
        return new Observation(
                loaded.revision(),
                loaded.recorded(),
                loaded.state().runs().values().stream()
                        .sorted(Comparator.comparing(Run::id))
                        .map(this::view)
                        .toList(),
                loaded.state().schedules().values().stream()
                        .sorted(Comparator.comparing(Schedule::id))
                        .toList());
    }

    public RunView view(final Run run) {
        return new RunView(
                run.id(),
                run.spec().taskId(),
                run.spec().taskRevision(),
                run.source(),
                run.status(),
                run.generation(),
                run.invocation(),
                run.claimsHeld(),
                run.cancelRequested(),
                run.spec().admittedAt(),
                run.spec().budget().expiresAt(),
                run.nextEligible(),
                run.reason());
    }

    /** Trusted controller data; public management responses use observe(), not this raw state. */
    public record Loaded(
            long revision,
            State state,
            boolean recorded,
            Map<String, TerminalTransition> terminals,
            Set<String> isolatedRuns) {
        public Loaded {
            terminals = Map.copyOf(terminals);
            isolatedRuns = Set.copyOf(isolatedRuns);
        }
    }

    /** Independent non-content fence; never a dependency of the content it protects. */
    @JsonModel
    public record ContentRetention(long generation, String terminalAt, String expiresAt, boolean redacted) {}

    @JsonModel
    public record ContentRetentions(Map<String, ContentRetention> runs) {
        public ContentRetentions {
            runs = Map.copyOf(runs);
        }
    }

    @JsonModel
    public record RunContent(
            String runId, long generation, String summary, Map<String, String> checkpoints, OutcomeText outcomeText) {
        public RunContent {
            checkpoints = Map.copyOf(checkpoints);
        }
    }

    /** Worker-authored prose, never an independent controller disposition or safety receipt. */
    @JsonModel
    public record OutcomeText(String reason, List<String> qualifications) {
        public OutcomeText {
            qualifications = qualifications == null ? null : List.copyOf(qualifications);
        }
    }

    /** Missing contents/terminals identifies a legacy envelope, without guessing its safety schema. */
    @JsonModel
    public record SeparatedCommit(
            Map<String, Run> runs,
            Map<String, Schedule> schedules,
            Map<String, CoordinatorModels.Receipt> receipts,
            Map<String, TerminalTransition> terminals,
            Map<String, String> contents,
            Set<String> isolatedRuns,
            Integer contentVersion) {
        public SeparatedCommit {
            runs = Map.copyOf(runs);
            schedules = Map.copyOf(schedules);
            receipts = Map.copyOf(receipts);
            terminals = terminals == null ? Map.of() : Map.copyOf(terminals);
            contents = contents == null ? Map.of() : Map.copyOf(contents);
            isolatedRuns = isolatedRuns == null ? Set.of() : Set.copyOf(isolatedRuns);
        }
    }
}
