/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static io.yupiik.ia.agent.bestie.service.DiagnosticService.RUN_DIAGNOSTIC_SOURCE;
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
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory;
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory.Receipt;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.ControllerBudgetDenial;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Standalone journal codec shared by controller and read-only inspection; never owns a runtime. */
public final class CoordinatorRecords {
    private static final Pattern LOG_CORRELATION_ID = Pattern.compile("[0-9a-f]{64}");
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public CoordinatorRecords(final BestieJournal journal, final JsonMapper mapper) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public Loaded read() {
        return readForPublish().loaded();
    }

    Publication readForPublish() {
        // Only the committed envelope can select disposable run content. Historical checkpoints
        // and orphan PUTs remain visible to retention and explicit integrity verification.
        return journal.readSelected(Set.of("run-retention", "run-content", "coordinator"), this::prepare);
    }

    /** Decode coordinator state from the caller's single coherent journal observation. */
    public Loaded read(final BestieJournal.Snapshot snapshot, final Function<String, byte[]> observed) {
        return prepare(snapshot, observed).loaded();
    }

    /** Index attribution comes only from the latest committed admission, without loading run content. */
    public Map<String, RunIndexSource> reportIndexSources(final BestieJournal.ReadView view, final Set<String> runIds) {
        final var state = indexState(view);
        if (state == null) {
            return Map.of();
        }
        final var fenced = privacy(view.snapshot());
        final var sources = new HashMap<String, RunIndexSource>();
        for (final var id : runIds) {
            final var run = state.runs().get(id);
            if (run == null || !id.equals(run.id()) || fenced.contains(id) || run.spec() == null) {
                continue;
            }
            final var spec = run.spec();
            String source = null;
            String automationId = null;
            if ("manual".equals(run.source())) {
                source = "manual";
            } else if ("scheduled".equals(run.source())) {
                // Only the immutable admission pin identifies the historical automation.
                final var pin = spec.pins().get("bestie.automation.id");
                try {
                    TaskValidationService.identifier(pin, "automationId");
                    source = "scheduled";
                    automationId = pin;
                } catch (final TaskValidationService.ValidationException invalidPin) {
                    // The run date still applies when automation attribution is unknown.
                }
            }
            sources.put(
                    id,
                    new RunIndexSource(
                            spec.taskId(),
                            spec.taskRevision(),
                            source,
                            automationId,
                            admissionTime(spec.admittedAt())));
        }
        return Map.copyOf(sources);
    }

    private SeparatedCommit indexState(final BestieJournal.ReadView view) {
        for (final var entry : view.content().entrySet()) {
            if (entry.getKey().kind().equals("coordinator")) {
                final var state = mapper.fromBytes(SeparatedCommit.class, entry.getValue());
                requireVersion(state);
                return state;
            }
        }
        return null;
    }

    public record RunIndexSource(
            String taskId, String taskRevision, String source, String automationId, Instant admittedAt) {}

    private Publication prepare(final BestieJournal.Snapshot snapshot, final Function<String, byte[]> observed) {
        final Function<String, byte[]> content = digest -> {
            if (snapshot.exclusions().contains(digest)) {
                throw new BestieJournal.JournalException("revoked", "Content has been purged");
            }
            final var bytes = observed.apply(digest);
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
                final var loaded = new Loaded(
                        snapshot.revision(),
                        new State(runs, state.schedules(), state.receipts()),
                        true,
                        state.terminals(),
                        Integer.valueOf(2).equals(state.contentVersion()) ? state.isolatedRuns() : Set.of());
                return new Publication(loaded, snapshot, state, retention, privacy);
            }
        }
        final var loaded =
                new Loaded(snapshot.revision(), new State(Map.of(), Map.of(), Map.of()), false, Map.of(), Set.of());
        return new Publication(loaded, snapshot, null, retention, privacy);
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
        publish(snapshot, prior, retention(snapshot), privacy(snapshot), Map.of(), next);
    }

    /** Reuse one validated update read; journal commits still recover and compare revisions under the writer lock. */
    void publish(final Publication observed, final Commit next) {
        publish(
                observed.snapshot(),
                observed.prior(),
                observed.retention(),
                observed.privacy(),
                observed.loaded().state().runs(),
                next);
    }

    private void publish(
            final BestieJournal.Snapshot snapshot,
            final SeparatedCommit prior,
            final Map<String, ContentRetention> retention,
            final Set<String> privacy,
            final Map<String, Run> validated,
            final Commit next) {
        // Earlier envelopes still embedded worker-authored reason/qualification text.
        // Rewriting them does not qualify their historical blobs for physical deletion.
        final var isolatedRuns = new HashSet<>(
                prior != null && Integer.valueOf(2).equals(prior.contentVersion())
                        ? prior.isolatedRuns()
                        : Set.<String>of());
        // Historical isolation stays in the original journal receipts, not in the hot envelope.
        isolatedRuns.retainAll(next.runs().keySet());
        next.runs().keySet().stream()
                .filter(id -> prior == null || !prior.runs().containsKey(id))
                .forEach(isolatedRuns::add);
        final var runs = new HashMap<String, Run>();
        final var contents = new HashMap<String, String>();
        record Reference(String id, String digest) {}
        final var known = new HashSet<Reference>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals("run-content")) {
                final var digest = entry.digests().getFirst();
                if (!snapshot.exclusions().contains(digest)) {
                    known.add(new Reference(entry.entityId(), digest));
                }
            }
        }
        long revision = snapshot.revision();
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
            if (prior != null && Integer.valueOf(2).equals(prior.contentVersion()) && run == validated.get(run.id())) {
                final var previous = prior.contents().get(run.id());
                if (previous != null && known.contains(new Reference(run.id(), previous))) {
                    contents.put(run.id(), previous);
                    continue;
                }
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
                                            .toList(),
                            outcome.failureExcerpt());
            final var bytes =
                    mapper.toBytes(new RunContent(run.id(), run.generation(), summary, run.checkpoints(), text));
            final String digest;
            try {
                digest = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (final NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            if (!known.contains(new Reference(run.id(), digest))) {
                revision = journal.commit(UUID.randomUUID().toString(), revision, "run-content", run.id(), bytes)
                        .sequence();
            }
            contents.put(run.id(), digest);
        }
        final var transaction = UUID.randomUUID().toString();
        if (prior != null) {
            final var admissions = new HashMap<String, Instant>();
            next.runs().forEach((id, run) -> {
                if (!prior.runs().containsKey(id)) {
                    admissions.merge(
                            run.spec().taskId(),
                            Instant.parse(run.spec().admittedAt()),
                            (a, b) -> a.isAfter(b) ? a : b);
                }
            });
            if (!admissions.isEmpty()) {
                final var candidates = new TreeMap<String, String>();
                prior.terminals().forEach((id, terminal) -> {
                    final var run = next.runs().get(id);
                    if (run != null && admissions.containsKey(run.spec().taskId())) {
                        candidates.put(id, admissions.get(run.spec().taskId()).toString());
                    }
                });
                revision = TaskRunCleanup.prepare(journal, mapper, revision, transaction, candidates, false);
            }
        }
        journal.commit(
                transaction,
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

    private static boolean runPrivacyRoot(final BestieJournal.Entry entry) {
        return entry.kind().equals("run-content")
                || entry.kind().equals("coordinator-retention-content")
                || entry.kind().equals(RUN_DIAGNOSTIC_SOURCE);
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
                        && runPrivacyRoot(entry)
                        && entry.entityId().equals(runId))
                .forEach(roots::add);
        // Historical mixed generations are migrated, not blindly purged. Inventory their downstream
        // copies too; the existing migration owner still decides whether retiring them is safe.
        final var selected = new HashSet<String>();
        journal.visitDistinctEntries("coordinator", expectedRevision, (entry, bytes) -> {
            final var decoded = mapper.fromBytes(SeparatedCommit.class, bytes);
            final var run = decoded.runs().get(runId);
            if (run != null && (!knownHistoricalSchema(bytes, decoded) || hasContent(run))) {
                selected.add(entry.digests().getFirst());
            }
        });
        // All matching receipts (including aliases) remain visible in the original journal order.
        snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("coordinator")
                        && selected.contains(entry.digests().getFirst()))
                .forEach(roots::add);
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
                        && runPrivacyRoot(entry)
                        && affected.contains(entry.entityId())
                        && !snapshotExcludes(entry, copySnapshot))
                .toList();
        long revision = snapshot.revision();
        for (var offset = 0; offset < copies.size(); offset += 256) {
            revision = journal.purge(
                            UUID.randomUUID().toString(),
                            revision,
                            copies.subList(offset, Math.min(offset + 256, copies.size())).stream()
                                    .flatMap(entry -> entry.digests().stream())
                                    .collect(toSet()))
                    .sequence();
        }
        // Verify the live history before migrating anything. Keep only the matching receipts,
        // then reread one verified payload at a time outside the scan's writer lock.
        final var historical = new ArrayList<BestieJournal.Entry>();
        journal.visitDistinctEntries("coordinator", revision, (entry, bytes) -> {
            final var decoded = mapper.fromBytes(SeparatedCommit.class, bytes);
            if (decoded.runs().keySet().stream().anyMatch(affected::contains)
                    && (!knownHistoricalSchema(bytes, decoded)
                            || decoded.runs().values().stream()
                                    .filter(run -> affected.contains(run.id()))
                                    .anyMatch(this::hasContent))) {
                historical.add(entry);
            }
        });
        for (final var entry : historical) {
            revision = migrateSelectedCopy(revision, entry, affected);
        }
    }

    private boolean knownHistoricalSchema(final byte[] bytes, final SeparatedCommit decoded) {
        return knownFields(
                        mapper.fromBytes(Object.class, bytes), mapper.fromBytes(Object.class, mapper.toBytes(decoded)))
                && (decoded.contentVersion() == null || Integer.valueOf(2).equals(decoded.contentVersion()));
    }

    private long migrateSelectedCopy(final long revision, final BestieJournal.Entry entry, final Set<String> affected) {
        final var owners = read();
        if (owners.revision() != revision) {
            throw new BestieJournal.JournalException("stale-revision", "Coordinator privacy ownership changed");
        }
        final var migration = historicalMigration(
                journal.readBlob(entry.digests().getFirst()),
                affected,
                owners.state().runs());
        if (migration.safety() != null) {
            final var result = journal.migrateHistoricalCoordinator(
                    revision, entry, migration.safety(), migration.transfers(), 256);
            if (!result.deleted().isEmpty()) {
                return result.revision();
            }
        }
        throw new BestieJournal.JournalException(
                "reconciliation-required", "Coordinator controlled-copy purge is pending");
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

    public Map<String, ContentRetention> retention(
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
                                                    .toList(),
                                    outcome.failureExcerpt());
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
                    decoded.contentVersion(),
                    decoded.legacyOrphanDisposition()));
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

    /**
     * Trusted retirement maintenance. The advisory cursor starts at zero. Each call qualifies at
     * most one configured page of sources and purges at most one with its controlled backups. A held page
     * is not an erasure acknowledgment, even if the scan has reached the end.
     */
    public HistoricalCleanup reclaimRetiredSnapshots(
            final long expectedRevision, final String owner, final long afterSequence, final RetentionRules rules) {
        Objects.requireNonNull(owner);
        if (afterSequence < 0) {
            throw new IllegalArgumentException("Negative coordinator history cursor");
        }
        final var kind = BestieJournal.TERMINAL_ARCHIVE_KIND;
        final var page = journal.readSelected(Set.of("coordinator", "run-retention", kind), (snapshot, read) -> {
            if (snapshot.revision() != expectedRevision) {
                throw new BestieJournal.JournalException("stale-revision", "Coordinator history changed");
            }
            if (snapshot.entries().size() > 10_000) {
                return HistoryPage.held(afterSequence);
            }
            final var latest = latestPut(snapshot, "coordinator", null);
            final var anchor = latestPut(snapshot, kind, owner);
            if (latest == null
                    || !latest.entityId().equals("runtime")
                    || anchor == null
                    || snapshotExcludes(latest, snapshot)
                    || snapshotExcludes(anchor, snapshot)) {
                return HistoryPage.held(afterSequence);
            }
            final var hot = exactV2(read.apply(latest.digests().getFirst()));
            if (hot == null
                    || hot.runs().containsKey(owner)
                    || hot.contents().containsKey(owner)
                    || hot.terminals().containsKey(owner)
                    || hot.isolatedRuns().contains(owner)
                    || hot.receipts().values().stream().anyMatch(receipt -> owner.equals(receipt.runId()))) {
                return HistoryPage.held(afterSequence);
            }
            final var fence = historicalFence(snapshot, read, owner);
            if (fence == null || !fence.redacted()) {
                return HistoryPage.held(afterSequence);
            }
            final var anchorBytes = read.apply(anchor.digests().getFirst());
            final var tombstone = terminalReplayTombstone(owner, anchorBytes);
            final var archive = tombstone == null ? qualifiedTerminalArchive(owner, anchorBytes) : null;
            final var retirement = tombstone == null
                    ? anchor
                    : snapshot.entries().reversed().stream()
                            .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                                    && entry.kind().equals(kind)
                                    && entry.entityId().equals(owner)
                                    && entry.sequence() < anchor.sequence()
                                    && entry.digests().contains(tombstone.sourceDigest()))
                            .findFirst()
                            .orElse(null);
            if (retirement == null
                    || retirement.sequence() >= latest.sequence()
                    || (tombstone == null
                            && (archive == null
                                    || !archive.terminals()
                                            .get(owner)
                                            .equals(new TerminalTransition(fence.generation(), fence.terminalAt()))))) {
                return HistoryPage.held(afterSequence);
            }
            var cursor = afterSequence;
            var held = false;
            var remaining = rules.maxSnapshotsInspectedPerRunPerCycle();
            final var seen = new HashSet<String>();
            for (final var source : snapshot.entries()) {
                if (source.sequence() >= latest.sequence()) {
                    break;
                }
                if (source.operation() != BestieJournal.Operation.PUT
                        || !source.kind().equals("coordinator")
                        || snapshotExcludes(source, snapshot)
                        || !seen.add(source.digests().getFirst())
                        || source.sequence() <= afterSequence) {
                    continue;
                }
                if (remaining-- == 0) {
                    return new HistoryPage(latest, null, null, cursor, false, held);
                }
                cursor = source.sequence();
                final var bytes = read.apply(source.digests().getFirst());
                final var raw = readTree(bytes);
                if (raw instanceof Map<?, ?> envelope
                        && envelope.get("runs") instanceof Map<?, ?> runs
                        && !runs.containsKey(owner)) {
                    continue;
                }
                final var historical = exactV2(bytes);
                final var safety = source.entityId().equals("runtime")
                                && historical != null
                                && source.sequence() < retirement.sequence()
                        ? retiredSnapshotSafety(raw, historical, hot, owner, fence, archive, tombstone, peer -> {
                            final var entry = latestPut(snapshot, kind, peer);
                            if (entry == null
                                    || snapshotExcludes(entry, snapshot)
                                    || entry.sequence() >= latest.sequence()) {
                                return null;
                            }
                            final var retained = qualifiedTerminalArchive(
                                    peer, read.apply(entry.digests().getFirst()));
                            return retained == null ? null : retained.runs().get(peer);
                        })
                        : null;
                if (safety != null) {
                    // A safety-only frame has no removable prose. Never revoke its own replacement.
                    if (Arrays.equals(bytes, safety)) {
                        continue;
                    }
                    return new HistoryPage(latest, source, safety, cursor, false, held);
                }
                held = true;
            }
            return new HistoryPage(latest, null, null, cursor, true, held);
        });
        if (page.source() == null) {
            return new HistoricalCleanup(expectedRevision, page.cursor(), page.complete(), page.held(), 0);
        }
        final var cleanup = journal.reclaimRetiredCoordinatorSnapshot(
                expectedRevision, page.source(), page.latest(), page.safety());
        return new HistoricalCleanup(
                cleanup.revision(),
                page.cursor(),
                false,
                page.held() || !cleanup.blocked().isEmpty(),
                cleanup.deletedBytes());
    }

    private BestieJournal.Entry latestPut(
            final BestieJournal.Snapshot snapshot, final String kind, final String owner) {
        return snapshot.entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(kind)
                        && (owner == null || owner.equals(entry.entityId())))
                .findFirst()
                .orElse(null);
    }

    private ContentRetention historicalFence(
            final BestieJournal.Snapshot snapshot, final Function<String, byte[]> read, final String owner) {
        // Full merge, not a newest-fence fallback. Bound verification I/O independently of source pages.
        var budget = 32L * 1024 * 1024;
        var remaining = 128;
        ContentRetention result = null;
        final var seen = new HashSet<String>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !entry.kind().equals("run-retention")
                    || !seen.add(entry.digests().getFirst())) {
                continue;
            }
            if (remaining-- == 0) {
                return null;
            }
            final var bytes = read.apply(entry.digests().getFirst());
            if (bytes == null || (budget -= bytes.length) < 0) {
                return null;
            }
            final var fence =
                    mapper.fromBytes(ContentRetentions.class, bytes).runs().get(owner);
            if (fence != null) {
                result = result == null ? fence : merge(result, fence);
            }
        }
        return result;
    }

    private Object readTree(final byte[] bytes) {
        try {
            return mapper.fromBytes(Object.class, bytes);
        } catch (final RuntimeException unknown) {
            return null;
        }
    }

    private SeparatedCommit exactV2(final byte[] bytes) {
        try {
            final var decoded = mapper.fromBytes(SeparatedCommit.class, bytes);
            // Legacy-orphan disposition readers verify the original frame, not an archive.
            return Integer.valueOf(2).equals(decoded.contentVersion())
                            && decoded.legacyOrphanDisposition() == null
                            && canonicalV2(mapper.fromBytes(Object.class, bytes))
                                    .equals(canonicalV2(mapper.fromBytes(Object.class, mapper.toBytes(decoded))))
                    ? decoded
                    : null;
        } catch (final RuntimeException unknown) {
            return null;
        }
    }

    private Map<Object, Object> canonicalV2(final Object tree) {
        final var result = new HashMap<Object, Object>((Map<?, ?>) tree);
        if (result.get("isolatedRuns") instanceof List<?> ids) {
            result.put(
                    "isolatedRuns",
                    ids.stream().map(String.class::cast).sorted().toList());
        }
        return result;
    }

    private byte[] retiredSnapshotSafety(
            final Object raw,
            final SeparatedCommit historical,
            final SeparatedCommit hot,
            final String owner,
            final ContentRetention fence,
            final Commit archive,
            final TerminalReplayTombstone tombstone,
            final Function<String, Run> archivedPeer) {
        final var retired = historical.runs().get(owner);
        final var admission = historical.receipts().get(owner);
        if (retired == null
                || !historical.isolatedRuns().contains(owner)
                || retired.generation() > fence.generation()
                || admission == null
                || !owner.equals(admission.runId())
                || (archive != null && !sameAdmission(retired, archive.runs().get(owner)))) {
            return null;
        }
        for (final var receipt : historical.receipts().entrySet()) {
            if (owner.equals(receipt.getValue().runId())
                    && (archive != null
                            ? !receipt.getValue().equals(archive.receipts().get(receipt.getKey()))
                            : !tombstone.receiptKeys().contains(receipt.getKey()))) {
                return null;
            }
        }
        for (final var run : historical.runs().entrySet()) {
            if (!run.getKey().equals(run.getValue().id()) || run.getValue().spec() == null) {
                return null;
            }
            // Do not strand an unselected owner's unique inline content in a safety archive. Their
            // admitted prose is removable here only if the identical spec is still authoritative.
            if (!owner.equals(run.getKey())
                    && (hasContent(run.getValue())
                            || !sameAdmission(
                                    run.getValue(),
                                    hot.runs().containsKey(run.getKey())
                                            ? hot.runs().get(run.getKey())
                                            : archivedPeer.apply(run.getKey())))) {
                return null;
            }
        }
        // Work from the exact source tree, not the re-encoded model. Edit only enumerated prose
        // fields; execution state, policy, budget, references, receipts and schedules remain intact.
        final var safety = sortedObject(raw);
        final var runs = sortedObject(safety.get("runs"));
        runs.replaceAll((id, value) -> {
            final var run = sortedObject(value);
            final var spec = sortedObject(run.get("spec"));
            spec.remove("text");
            if (spec.get("task") instanceof Map<?, ?> task) {
                final var definition = sortedObject(task);
                definition.remove("prompt");
                spec.put("task", definition);
            }
            run.put("spec", spec);
            if (owner.equals(id)) {
                run.put("checkpoints", Map.of());
                if (run.get("outcome") instanceof Map<?, ?> outcome) {
                    final var sanitized = sortedObject(outcome);
                    sanitized.keySet().removeAll(Set.of("summary", "reason", "failureExcerpt"));
                    if (sanitized.get("evidence") instanceof List<?> evidence) {
                        sanitized.put(
                                "evidence",
                                evidence.stream()
                                        .map(item -> {
                                            final var reference = sortedObject(item);
                                            reference.remove("qualification");
                                            return reference;
                                        })
                                        .toList());
                    }
                    run.put("outcome", sanitized);
                }
            }
            return run;
        });
        safety.put("runs", runs);
        return mapper.toBytes(safety);
    }

    private TreeMap<String, Object> sortedObject(final Object tree) {
        final var result = new TreeMap<String, Object>();
        ((Map<?, ?>) tree).forEach((key, value) -> result.put((String) key, value));
        return result;
    }

    private boolean sameAdmission(final Run original, final Run current) {
        return current != null
                && original.id().equals(current.id())
                && original.spec() != null
                && original.spec().equals(current.spec())
                && Objects.equals(original.source(), current.source())
                && Objects.equals(original.intent(), current.intent())
                && original.generation() <= current.generation();
    }

    public record HistoricalCleanup(long revision, long cursor, boolean complete, boolean held, long reclaimedBytes) {}

    private record HistoryPage(
            BestieJournal.Entry latest,
            BestieJournal.Entry source,
            byte[] safety,
            long cursor,
            boolean complete,
            boolean held) {
        private static HistoryPage held(final long cursor) {
            return new HistoryPage(null, null, null, cursor, true, true);
        }
    }

    private static final Pattern TERMINAL_SOURCE_DIGEST = Pattern.compile("[0-9a-f]{64}");

    /** A non-replay successor. Owner is the journal entity ID; source identifies an interrupted purge. */
    @JsonModel
    public record TerminalReplayTombstone(int replayTombstoneVersion, String sourceDigest, List<String> receiptKeys) {
        public TerminalReplayTombstone {
            receiptKeys = List.copyOf(receiptKeys);
        }
    }

    BestieJournal.Entry prepareTerminalArchive(final long revision, final String owner, final Commit archive) {
        final var bytes = mapper.toBytes(archive);
        if (archive.receipts().keySet().stream().anyMatch(String::isBlank)
                || qualifiedTerminalArchive(owner, bytes) == null) {
            throw new BestieJournal.JournalException("reconciliation-required", "Invalid terminal retirement archive");
        }
        return journal.commit(
                UUID.randomUUID().toString(), revision, BestieJournal.TERMINAL_ARCHIVE_KIND, owner, bytes);
    }

    long publishRetirement(
            final Publication observed,
            final BestieJournal.Entry archive,
            final Map<String, CoordinatorModels.Receipt> receipts,
            final Map<String, TerminalTransition> terminals) {
        // The caller qualified this exact envelope through rollover. Remove only this owner;
        // publishing the redacted projection would unnecessarily rewrite other runs' content links.
        final var prior = observed.prior();
        final var owner = archive.entityId();
        final var runs = new HashMap<>(prior.runs());
        runs.remove(owner);
        final var contents = new HashMap<>(prior.contents());
        contents.remove(owner);
        final var isolated = new HashSet<>(prior.isolatedRuns());
        isolated.remove(owner);
        return journal.commit(
                        UUID.randomUUID().toString(),
                        archive.sequence(),
                        "coordinator",
                        "runtime",
                        mapper.toBytes(new SeparatedCommit(
                                runs,
                                prior.schedules(),
                                receipts,
                                terminals,
                                contents,
                                isolated,
                                prior.contentVersion(),
                                prior.legacyOrphanDisposition())))
                .sequence();
    }

    void expireRetiredArchive(final long revision, final BestieJournal.Entry source, final Set<String> receiptKeys) {
        final var tombstone = new TerminalReplayTombstone(
                1, source.digests().getFirst(), receiptKeys.stream().sorted().toList());
        journal.expireTerminalReplay(revision, source, mapper.toBytes(tombstone));
    }

    public TerminalReplayTombstone terminalReplayTombstone(final String owner, final byte[] bytes) {
        final var tree = mapper.fromBytes(Object.class, bytes);
        if (!(tree instanceof Map<?, ?> fields) || !fields.containsKey("replayTombstoneVersion")) {
            return null;
        }
        final var tombstone = mapper.fromBytes(TerminalReplayTombstone.class, bytes);
        if (tombstone.replayTombstoneVersion() != 1
                || tombstone.sourceDigest() == null
                || !TERMINAL_SOURCE_DIGEST.matcher(tombstone.sourceDigest()).matches()
                || !tombstone.receiptKeys().contains(owner)
                || tombstone.receiptKeys().stream().anyMatch(String::isBlank)
                || !tombstone
                        .receiptKeys()
                        .equals(tombstone.receiptKeys().stream()
                                .distinct()
                                .sorted()
                                .toList())
                || !tree.equals(mapper.fromBytes(Object.class, mapper.toBytes(tombstone)))) {
            throw new BestieJournal.JournalException("reconciliation-required", "Invalid terminal replay tombstone");
        }
        return tombstone;
    }

    /** A cleanup proof, not a compatibility decoder. Unknown archive fields must survive untouched. */
    public Commit qualifiedTerminalArchive(final String owner, final byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            final var archive = mapper.fromBytes(Commit.class, bytes);
            final var run = archive.runs().get(owner);
            final var terminal = archive.terminals().get(owner);
            if (archive.runs().size() != 1
                    || run == null
                    || !owner.equals(run.id())
                    || !run.status().terminal()
                    || run.claimsHeld()
                    || hasContent(run)
                    || archive.terminals().size() != 1
                    || terminal == null
                    || terminal.generation() != run.generation()
                    || !archive.schedules().isEmpty()
                    || !archive.receipts().containsKey(owner)
                    || archive.receipts().values().stream().anyMatch(receipt -> !owner.equals(receipt.runId()))
                    || !Objects.equals(
                            mapper.fromBytes(Object.class, bytes),
                            mapper.fromBytes(Object.class, mapper.toBytes(archive)))) {
                return null;
            }
            return archive;
        } catch (final RuntimeException unknown) {
            return null;
        }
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
                                outcome.nextEvaluation(),
                                outcome.failure()),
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
                        outcome.nextEvaluation(),
                        outcome.failure(),
                        text == null ? outcome.failureExcerpt() : text.failureExcerpt());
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
        return observe(read());
    }

    public Observation inspectRuns() {
        return observe(inspect());
    }

    /** A non-repairing read for definition inspection and previews. */
    public Loaded inspect() {
        return journal.inspect(inspection -> read(inspection.snapshot(), inspection::readBlob));
    }

    private Observation observe(final Loaded loaded) {
        final var claims = heldClaims(loaded.state().runs());
        return new Observation(
                loaded.revision(),
                loaded.recorded(),
                loaded.state().runs().values().stream()
                        .sorted(Comparator.comparing(Run::id))
                        .map(run -> view(run, false, null, claimHolders(claims, run)))
                        .toList(),
                loaded.state().schedules().values().stream()
                        .sorted(Comparator.comparing(Schedule::id))
                        .toList());
    }

    /** Bounded management projection; only an explicitly selected run loads optional detail evidence. */
    public Observation observeRuns(final String target, final int limit) {
        return observeRuns(target, "", "", limit);
    }

    public static boolean isLogCorrelationId(final String value) {
        return LOG_CORRELATION_ID.matcher(value).matches();
    }

    /** Match the exact emitted identifier over all retained run metadata, not just the recent list. */
    public Observation runsByLogCorrelation(final String correlationId) {
        if (!isLogCorrelationId(correlationId)) {
            throw new IllegalArgumentException("Exact log correlation ID required");
        }
        return observeRuns("", "", correlationId, 1);
    }

    /** Select by task before applying the admission-time order and limit. */
    public Observation latestRunForTask(final String taskId) {
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("Task identity required");
        }
        return observeRuns("", taskId, "", 1);
    }

    private Observation observeRuns(
            final String target, final String taskId, final String correlationId, final int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("Run limit must be positive");
        }
        final var view = journal.readView(Set.of(), Set.of("coordinator"));
        final var revision = view.snapshot().revision();
        final var state = indexState(view);
        if (state == null) {
            // The latest-only view omits purged bytes. Distinguish revoked state from no state at all.
            final var latest = view.snapshot().entries().reversed().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("coordinator"))
                    .findFirst();
            if (latest.isPresent()
                    && latest.get().digests().stream().anyMatch(view.snapshot().exclusions()::contains)) {
                throw new BestieJournal.JournalException("revoked", "Content has been purged");
            }
            return new Observation(revision, false, List.of(), List.of());
        }
        final var fenced = privacy(view.snapshot());
        final var claims = heldClaims(state.runs());
        if (!target.isEmpty()) {
            final var run = state.runs().get(target);
            final var privacyFenced = fenced.contains(target);
            return new Observation(
                    revision,
                    true,
                    run == null || !target.equals(run.id())
                            ? List.of()
                            : List.of(view(
                                    run,
                                    privacyFenced,
                                    privacyFenced ? null : detail(state, run, revision),
                                    claimHolders(claims, run))),
                    List.of());
        }
        if (!correlationId.isEmpty()) {
            return new Observation(
                    revision,
                    true,
                    state.runs().values().stream()
                            .filter(run -> correlationId.equals(BestieEvents.id(run.id())))
                            .sorted(Comparator.comparing(Run::id))
                            .map(run -> view(run, fenced.contains(run.id()), null, claimHolders(claims, run)))
                            .toList(),
                    List.of());
        }
        final var order = Comparator.comparing(RunOrder::admittedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(item -> item.run().id());
        final var newest = new PriorityQueue<>(order.reversed());
        for (final var run : state.runs().values()) {
            if (!taskId.isEmpty() && !taskId.equals(run.spec().taskId())) {
                continue;
            }
            final var item = new RunOrder(run, admissionTime(run.spec().admittedAt()));
            if (newest.size() < limit) {
                newest.add(item);
            } else if (order.compare(item, newest.element()) < 0) {
                newest.remove();
                newest.add(item);
            }
        }
        return new Observation(
                revision,
                true,
                newest.stream()
                        .sorted(order)
                        .map(item -> view(
                                item.run(), fenced.contains(item.run().id()), null, claimHolders(claims, item.run())))
                        .toList(),
                List.of());
    }

    private RunDetail detail(final SeparatedCommit state, final Run run, final long revision) {
        try {
            return journal.inspect(inspection -> {
                if (inspection.snapshot().revision() != revision) {
                    return null;
                }
                final var outcome = retainedOutcome(inspection, state, run);
                return new RunDetail(
                        outcome == null
                                ? null
                                : new CoordinatorModels.WorkerOutcome(
                                        outcome.status(), outcome.summary(), outcome.reason()),
                        outcome == null ? null : outcome.failureExcerpt(),
                        reportPublicationStatus(inspection, run),
                        budgetDenials(inspection, run.id()));
            });
        } catch (final BestieJournal.JournalException unavailable) {
            // Optional evidence must not hide the independently committed run state.
            return null;
        }
    }

    private List<Receipt> budgetDenials(final BestieJournal.Inspection inspection, final String runId) {
        try {
            return new BudgetDenialHistory(journal, mapper).read(inspection, runId);
        } catch (final RuntimeException unavailable) {
            return null;
        }
    }

    private TaskOutcome retainedOutcome(
            final BestieJournal.Inspection inspection, final SeparatedCommit state, final Run run) {
        final var digest = state.contents().get(run.id());
        if (digest == null || run.outcome() == null || !Integer.valueOf(2).equals(state.contentVersion())) {
            return null; // Never fall back to inline legacy or historical worker text.
        }
        final var snapshot = inspection.snapshot();
        final var committed = snapshot.entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("coordinator"))
                .findFirst()
                .orElseThrow();
        if (snapshot.exclusions().contains(digest)
                || snapshot.entries().stream()
                        .noneMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                                && entry.kind().equals("run-content")
                                && entry.entityId().equals(run.id())
                                && entry.sequence() < committed.sequence()
                                && digest.equals(entry.digests().getFirst())
                                && entry.digests().stream().noneMatch(snapshot.exclusions()::contains))) {
            return null;
        }
        try {
            final var fence = retention(snapshot, inspection::readBlob).get(run.id());
            if (fence != null && (fence.redacted() || fence.generation() != run.generation())) {
                return null;
            }
            final var content = mapper.fromBytes(RunContent.class, inspection.readBlob(digest));
            if (!run.id().equals(content.runId()) || run.generation() != content.generation()) {
                return null;
            }
            return withContent(run, content.summary(), Map.of(), content.outcomeText())
                    .outcome();
        } catch (final RuntimeException unavailable) {
            // Missing, malformed or fenced content cannot supply any detail text.
            return null;
        }
    }

    /** The report PUT immediately follows the exact controller reservation in the journal CAS chain. */
    private String reportPublicationStatus(final BestieJournal.Inspection inspection, final Run run) {
        if (run.attempt() == null || run.invocation() < 1) {
            return null;
        }
        final var entries = inspection.snapshot().entries();
        for (int i = 1; i < entries.size(); i++) {
            final var publication = entries.get(i);
            final var reservation = entries.get(i - 1);
            if (publication.operation() != BestieJournal.Operation.PUT
                    || !publication.kind().equals("report")
                    || reservation.operation() != BestieJournal.Operation.PUT
                    || !reservation.kind().equals("run-report-budget")
                    || !reservation.entityId().equals(run.id())
                    || reservation.sequence() + 1 != publication.sequence()) {
                continue;
            }
            try {
                final var charge = mapper.fromBytes(
                        ReportRunBudget.Charge.class,
                        inspection.readBlob(reservation.digests().getFirst()));
                final var context = charge.context();
                if (charge.reports() == 1
                        && charge.bytes() > 0
                        && publication.entityId().equals(charge.reportId())
                        && context != null
                        && run.id().equals(context.runId())
                        && run.spec().taskId().equals(context.taskId())
                        && run.spec().taskRevision().equals(context.definitionRevision())
                        && run.attempt().equals(context.attemptId())
                        && ("g" + run.generation() + "-i" + run.invocation()).equals(context.invocationId())) {
                    return "publication-recorded";
                }
            } catch (final RuntimeException unavailable) {
                // A missing reservation is not publication evidence. Another publication may qualify.
            }
        }
        return null;
    }

    private record RunDetail(
            CoordinatorModels.WorkerOutcome workerOutcome,
            List<String> failureExcerpt,
            String reportPublicationStatus,
            List<Receipt> budgetDenials) {}

    private record RunOrder(Run run, Instant admittedAt) {}

    private static Instant admissionTime(final String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (final DateTimeParseException unknown) {
            return null;
        }
    }

    public RunView view(final Run run) {
        return view(run, false);
    }

    /** Claim holders for admitted, queued occurrences, from the same commit as the schedule watermark. */
    public Map<String, List<CoordinatorModels.ClaimHolder>> scheduledBlockers(final Loaded loaded) {
        final var state = loaded.state();
        final var claims = heldClaims(state.runs());
        final var holders = new HashMap<String, Map<String, CoordinatorModels.ClaimHolder>>();
        for (final var run : state.runs().values()) {
            if (run.status() != RunStatus.QUEUED || !"scheduled".equals(run.source())) {
                continue;
            }
            final var id = run.spec().pins().get("bestie.automation.id");
            final var schedule = id == null ? null : state.schedules().get(id);
            if (schedule == null
                    || !schedule.revision().equals(run.spec().pins().get("bestie.automation.revision"))) {
                continue;
            }
            for (final var holder : claimHolders(claims, run)) {
                holders.computeIfAbsent(id, ignored -> new TreeMap<>()).put(holder.runId(), holder);
            }
        }
        final var result = new HashMap<String, List<CoordinatorModels.ClaimHolder>>();
        holders.forEach((id, block) -> result.put(id, List.copyOf(block.values())));
        return Map.copyOf(result);
    }

    private RunView view(final Run run, final boolean privacyFenced) {
        return view(run, privacyFenced, null);
    }

    private RunView view(final Run run, final boolean privacyFenced, final RunDetail detail) {
        return view(run, privacyFenced, detail, List.of());
    }

    static Map<String, List<Run>> heldClaims(final Map<String, Run> runs) {
        final var claims = new HashMap<String, List<Run>>();
        runs.values().stream()
                .filter(Run::claimsHeld)
                .forEach(holder -> holder.spec()
                        .claims()
                        .forEach(claim -> claims.computeIfAbsent(claim, ignored -> new ArrayList<>())
                                .add(holder)));
        return claims;
    }

    static List<CoordinatorModels.ClaimHolder> claimHolders(final Map<String, List<Run>> claims, final Run run) {
        if (run.status() != RunStatus.QUEUED) {
            return List.of();
        }
        return run.spec().claims().stream()
                .flatMap(claim -> claims.getOrDefault(claim, List.of()).stream())
                .filter(holder -> !holder.id().equals(run.id()))
                .map(holder -> new CoordinatorModels.ClaimHolder(
                        holder.id(), holder.generation(), holder.status(), holder.reason()))
                .distinct()
                .sorted(Comparator.comparing(CoordinatorModels.ClaimHolder::runId))
                .toList();
    }

    private RunView view(
            final Run run,
            final boolean privacyFenced,
            final RunDetail detail,
            final List<CoordinatorModels.ClaimHolder> blockedBy) {
        final var denial = ControllerBudgetDenial.fromCode(run.reason());
        final var invocationLimit = denial == ControllerBudgetDenial.INVOCATION_LIMIT;
        return new RunView(
                run.id(),
                run.spec().taskId(),
                run.spec().taskRevision(),
                run.source(),
                run.status(),
                run.generation(),
                run.invocation(),
                run.claimsHeld(),
                privacyFenced || run.cancelRequested(),
                run.spec().admittedAt(),
                run.spec().budget().expiresAt(),
                run.nextEligible(),
                run.reason(),
                run.outcome() == null ? null : run.outcome().failure(),
                detail == null ? null : detail.failureExcerpt(),
                detail == null ? null : detail.workerOutcome(),
                detail == null ? null : detail.reportPublicationStatus(),
                denial == null
                        ? null
                        : new CoordinatorModels.BudgetDenial(
                                denial.code(),
                                denial.detail(),
                                invocationLimit ? (long) run.invocation() : null,
                                invocationLimit ? (long) run.spec().budget().maxInvocations() : null),
                detail == null ? null : detail.budgetDenials(),
                blockedBy,
                run.spec().permitsIndependentRuns(),
                CoordinatorModels.settlement(run));
    }

    /** Operation-local inputs to publication, never a cache or a substitute for journal CAS. */
    record Publication(
            Loaded loaded,
            BestieJournal.Snapshot snapshot,
            SeparatedCommit prior,
            Map<String, ContentRetention> retention,
            Set<String> privacy) {}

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

    /** Retention-controlled worker output, never a controller disposition or safety receipt. */
    @JsonModel
    public record OutcomeText(String reason, List<String> qualifications, List<String> failureExcerpt) {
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
            Integer contentVersion,
            LegacyOrphanAbandonment.Disposition legacyOrphanDisposition) {
        public SeparatedCommit(
                final Map<String, Run> runs,
                final Map<String, Schedule> schedules,
                final Map<String, CoordinatorModels.Receipt> receipts,
                final Map<String, TerminalTransition> terminals,
                final Map<String, String> contents,
                final Set<String> isolatedRuns,
                final Integer contentVersion) {
            this(runs, schedules, receipts, terminals, contents, isolatedRuns, contentVersion, null);
        }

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
