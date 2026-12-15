/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/** Bounded report-origin owner join. The existing run fence also stores the immutable non-content
 * intent, atomically: a crash can never leave an admitted intent invisible to runtime authority.
 * Cancellation is invoked OUTSIDE home exclusion, through the existing coordinator owner only.
 */
public final class ReportPrivacyService {
    private static final String FENCE = "run-privacy-fence";
    private static final String PROGRESS = "report-purge-progress";
    private static final String COMPLETION = "report-purge-complete";

    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final ReportService reports;
    private final InboxService inbox;
    private final BestieOwnedSessionPurge transcripts;
    private final CancellationHook cancellation;

    public ReportPrivacyService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final ReportService reports,
            final InboxService inbox,
            final BestieOwnedSessionPurge transcripts,
            final CancellationHook cancellation) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.reports = Objects.requireNonNull(reports);
        this.inbox = Objects.requireNonNull(inbox);
        this.transcripts = Objects.requireNonNull(transcripts);
        this.cancellation = Objects.requireNonNull(cancellation);
    }

    public Progress purge(
            final String owner,
            final String request,
            final String reportId,
            final long originalRevision,
            final long publicationSequence) {
        final var identity = identity(owner, request);
        final var arguments = arguments(reportId, originalRevision, publicationSequence);
        final var intent = transcripts.exclusive(() -> {
            final var admitted = intent(identity);
            final var prior = admitted != null ? admitted : intent(request);
            if (prior != null) {
                if (!prior.ownerDigest().equals(claimDigest(owner))) {
                    throw new SecurityException("Report purge owner changed");
                }
                if (!prior.arguments().equals(arguments)) {
                    throw new BestieJournal.JournalException(
                            "invalid-definition", "Report purge request arguments changed");
                }
                return prior;
            }
            // DELETE and PURGE share owner/request identity; neither can silently change the other.
            if (journal.snapshot().entries().stream()
                    .anyMatch(e -> e.kind().equals("report-owner-receipt")
                            && e.entityId().equals(identity))) {
                throw new BestieJournal.JournalException(
                        "invalid-definition", "Report request already authorizes DELETE");
            }
            final var publication = new ReportReferences(journal, mapper)
                    .publication(reports, reportId, publicationSequence, originalRevision);
            if (publication.digests().stream().anyMatch(journal.snapshot().exclusions()::contains)) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Removed report requires its previously captured privacy selection");
            }
            final var records = new CoordinatorRecords(journal, mapper);
            final var loaded = records.read();
            final var run = loaded.state().runs().get(publication.context().runId());
            if (run == null
                    || !run.spec().taskId().equals(publication.context().taskId())
                    || !run.spec().taskRevision().equals(publication.context().definitionRevision())
                    || !("g" + run.generation() + "-i" + run.invocation())
                            .equals(publication.context().invocationId())
                    || !Objects.equals(run.attempt(), publication.context().attemptId())) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Exact report producing attempt is unavailable");
            }
            final var preview = journal.previewPurge(originalRevision, Set.copyOf(publication.digests()));
            final var specification = BestieConfigurationFingerprint.digest(mapper, run.spec());
            if (loaded.state().runs().values().stream()
                            .filter(r -> specification.equals(BestieConfigurationFingerprint.digest(mapper, r.spec())))
                            .count()
                    != 1) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Ambiguous task transcript run ownership");
            }
            final var selection = transcripts.selectTask(specification);
            final var selected = new Intent(
                    1,
                    identity,
                    claimDigest(owner),
                    arguments,
                    originalRevision,
                    reportId,
                    publication,
                    preview.digests().stream().sorted().toList(),
                    run.id(),
                    run.generation(),
                    run.invocation(),
                    specification,
                    selection);
            records.fenceReportRun(originalRevision, selected);
            return selected;
        });
        return resume(intent);
    }

    /** Read/status never dispatches, cancels or activates an owner. */
    public List<Progress> status(final String reportId) {
        return intents().stream()
                .filter(i -> reportId.isEmpty() || i.reportId().equals(reportId))
                .map(this::progress)
                .toList();
    }

    public boolean ownsRequest(final String owner, final String request) {
        return intent(identity(owner, request)) != null || intent(request) != null;
    }

    /** JSON-only retry projection includes immutable original CAS, never a silently rebased command. */
    public List<Map<String, Object>> requests(final String reportId) {
        return intents().stream()
                .filter(i -> i.reportId().equals(reportId))
                .map(i -> {
                    final var progress = progress(i);
                    final var dependents = latest(
                            i.identity(),
                            "report-purge-dependent-manifest",
                            DependentManifest.class,
                            new DependentManifest(List.of(), i.dependentDigests(), List.of()));
                    return Map.<String, Object>of(
                            "requestIdentity",
                            i.identity(),
                            "originalRevision",
                            Long.toString(i.originalRevision()),
                            "publicationRevision",
                            Long.toString(i.publication().sequence()),
                            "scopeDigest",
                            claimDigest(mapper.toString(i)),
                            "status",
                            progress.status(),
                            "unjoinedDependentKinds",
                            dependents.unsupportedKinds(),
                            "participants",
                            progress.participants());
                })
                .toList();
    }

    /** Explicit bounded controller recovery, not a read-side effect. Selection survives metadata deletion. */
    public List<Progress> recover(final int maximum) {
        if (maximum < 1 || maximum > 64) {
            throw new IllegalArgumentException("Report purge recovery bound must be 1..64");
        }
        final var selection = recoverySelection();
        var metadata = selection.metadata();
        final var recovered = new ArrayList<Progress>();
        for (final var intent : selection.intents()) {
            if (metadata == null) {
                final var view = journal.readView(Set.of(PROGRESS, COMPLETION));
                metadata = recoveryMetadata(view.snapshot(), view.content());
            }
            if (needsRecovery(metadata, intent)) {
                recovered.add(resume(intent));
                if (recovered.size() == maximum) {
                    break;
                }
                // Resume can commit or invoke an owner that changes later candidates. Keep the
                // original ordered intent list, but never select across that boundary on old metadata.
                metadata = null;
            }
        }
        return List.copyOf(recovered);
    }

    private RecoverySelection recoverySelection() {
        final var view = journal.readView(Set.of(FENCE, PROGRESS, COMPLETION));
        final var snapshot = view.snapshot();
        requireIntentBound(snapshot);
        final var content = view.content();
        return new RecoverySelection(
                intents(snapshot, entry -> requireProjectedBlob(content.get(entry)), entry -> content.get(entry)),
                recoveryMetadata(snapshot, content));
    }

    private Map<MetadataKey, MetadataValue> recoveryMetadata(
            final BestieJournal.Snapshot snapshot, final Map<BestieJournal.Entry, byte[]> content) {
        final var latest = new HashMap<MetadataKey, MetadataValue>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && (entry.kind().equals(PROGRESS) || entry.kind().equals(COMPLETION))) {
                // Index the latest PUT even if its bytes are excluded. Never fall back to an older PUT.
                latest.put(new MetadataKey(entry.kind(), entry.entityId()), new MetadataValue(content.get(entry)));
            }
        }
        return latest;
    }

    private boolean needsRecovery(final Map<MetadataKey, MetadataValue> metadata, final Intent intent) {
        final var progress = metadata.get(new MetadataKey(PROGRESS, intent.identity()));
        if (progress == null
                || !decode(Progress.class, requireProjectedBlob(progress.bytes()))
                        .status()
                        .equals("complete")) {
            return true;
        }
        final var completion = metadata.get(new MetadataKey(COMPLETION, intent.identity()));
        return completion == null || decode(Map.class, requireProjectedBlob(completion.bytes())) == null;
    }

    private byte[] requireProjectedBlob(final byte[] bytes) {
        if (bytes == null) {
            // In a validated readView, a selected PUT has no bytes only when it was excluded.
            throw new BestieJournal.JournalException("revoked", "Content has been purged");
        }
        return bytes;
    }

    private Progress progress(final Intent intent) {
        final var value = latest(
                intent.identity(),
                "report-purge-progress",
                Progress.class,
                new Progress(intent.identity(), intent.reportId(), "pending", Map.of("fence", "complete"), 0));
        if (value.status().equals("complete")
                && latest(intent.identity(), "report-purge-complete", Map.class, null) == null) {
            final var participants = new LinkedHashMap<>(value.participants());
            participants.put("completion", "receipt-pending");
            return new Progress(value.requestIdentity(), value.reportId(), "pending", participants, value.revision());
        }
        return value;
    }

    private Progress resume(final Intent intent) {
        // The cancellation/staging owner may itself retire controlled copies. Freeze every journal
        // participant's roots and downstream debt durably before invoking any destructive owner.
        transcripts.exclusive(() -> dependentManifest(intent));
        final var outcomes = new LinkedHashMap<String, String>();
        outcomes.put("fence", "complete");
        // A receipt alone is NOT evidence that a post-commit cancellation callback was delivered.
        // The hook must reconcile delivery and close/recover this exact attempt's staging on EVERY retry.
        try {
            final var result = Objects.requireNonNull(cancellation.reconcile(new CancellationRequest(
                    claimDigest("report-purge-cancel:" + intent.identity()),
                    intent.runId(),
                    intent.generation(),
                    intent.publication().context().attemptId(),
                    intent.specification())));
            outcomes.put(
                    "cancellation",
                    result.requested() ? "requested" : result.reason().name());
            outcomes.put(
                    "staging",
                    result.stagingComplete() ? "complete" : result.reason().name());
        } catch (final RuntimeException unavailable) {
            outcomes.put("cancellation", "owner-unavailable");
            outcomes.put("staging", "attempt-close-unconfirmed");
        }
        return transcripts.exclusive(() -> {
            // Inventory survives exclusions: a journal preview need not enumerate already-excluded descendants.
            // Capture before ANY selected cleanup, including run-content parents of a report.
            final var dependents = dependentManifest(intent);
            outcomes.put(
                    "dependentProjections",
                    dependents.unsupportedKinds().isEmpty() ? "complete" : "dependent-owner-unqualified");
            participant(
                    outcomes,
                    "runCopies",
                    () -> new CoordinatorRecords(journal, mapper)
                            .purgeReportRun(journal.snapshot().revision(), intent.runId()));
            participant(outcomes, "reportContent", () -> {
                // Preserve the frozen roots; downstream closure remains journal-owned and atomic.
                journal.purge(
                        claimDigest("report-purge-content:" + intent.identity()),
                        journal.snapshot().revision(),
                        Set.copyOf(intent.publication().digests()));
            });
            participant(outcomes, "reportProjections", reports::recover);
            participant(
                    outcomes,
                    "inbox",
                    () -> inbox.purge(
                            claimDigest("report-purge-inbox:" + intent.identity()),
                            journal.snapshot().revision(),
                            PrivateArtifacts.transactionKey("run-inbox", intent.runId())));
            participant(
                    outcomes,
                    "transcripts",
                    () -> transcripts.requireTaskComplete(intent.identity(), intent.transcripts()));
            final var complete = outcomes.entrySet().stream()
                    .allMatch(e -> e.getKey().equals("cancellation")
                            ? e.getValue().equals("requested")
                            : e.getValue().equals("complete"));
            final var status = complete ? "complete" : "pending";
            final var prior = latest(intent.identity(), "report-purge-progress", Progress.class, null);
            if (prior != null
                    && prior.status().equals(status)
                    && prior.participants().equals(outcomes)) {
                if (complete) {
                    complete(intent);
                }
                return prior;
            }
            final var progress = new Progress(
                    intent.identity(),
                    intent.reportId(),
                    status,
                    outcomes,
                    journal.snapshot().revision() + 1);
            journal.commit(
                    PrivateArtifacts.transactionKey(
                            "report-purge-progress-" + journal.snapshot().revision(), intent.identity()),
                    journal.snapshot().revision(),
                    "report-purge-progress",
                    intent.identity(),
                    mapper.toBytes(progress));
            if (complete) {
                complete(intent);
            }
            return progress;
        });
    }

    private DependentManifest dependentManifest(final Intent intent) {
        final var kind = "report-purge-dependent-manifest";
        final var prior = latest(intent.identity(), kind, DependentManifest.class, null);
        final var snapshot = journal.snapshot();
        final var roots = new ArrayList<ParticipantRoot>();
        if (prior != null) {
            roots.addAll(prior.roots());
        }
        snapshot.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("report")
                        && e.entityId().equals(intent.reportId())
                        && e.sequence() == intent.publication().sequence())
                .map(e -> root("reportContent", e))
                .filter(r -> !roots.contains(r))
                .forEach(roots::add);
        new CoordinatorRecords(journal, mapper)
                .previewReportRunPurge(snapshot.revision(), intent.runId()).stream()
                        .map(e -> root("runCopies", e))
                        .filter(r -> !roots.contains(r))
                        .forEach(roots::add);
        inbox.previewPurge(snapshot.revision(), PrivateArtifacts.transactionKey("run-inbox", intent.runId())).stream()
                .map(e -> root("inbox", e))
                .filter(r -> !roots.contains(r))
                .forEach(roots::add);
        final var digests = new TreeSet<>(intent.dependentDigests());
        final var selected = new TreeSet<>(intent.publication().digests());
        roots.forEach(r -> selected.addAll(r.digests()));
        if (roots.size() > 256 || selected.size() > 256) {
            throw new BestieJournal.JournalException(
                    "capacity-exhausted", "Selected participant inventory exceeds bound");
        }
        final var plan = journal.previewPurge(snapshot.revision(), selected);
        final var unsupported = new TreeSet<String>();
        if (prior != null) {
            digests.addAll(prior.digests());
            unsupported.addAll(prior.unsupportedKinds());
        }
        digests.addAll(plan.digests());
        if (digests.size() > 256) {
            throw new BestieJournal.JournalException(
                    "capacity-exhausted", "Selected dependent inventory exceeds bound");
        }
        snapshot.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.digests().stream().anyMatch(digests::contains)
                        && !e.kind().equals("storage-backup")
                        // Diagnostic bodies have no projection outside the journal's dependent closure.
                        && !e.kind().equals("diagnostic")
                        && roots.stream()
                                .noneMatch(r -> r.sequence() == e.sequence()
                                        && r.kind().equals(e.kind())
                                        && r.entityId().equals(e.entityId())
                                        && r.digests().equals(e.digests())))
                .map(BestieJournal.Entry::kind)
                .forEach(unsupported::add);
        final var manifest = new DependentManifest(List.copyOf(roots), List.copyOf(digests), List.copyOf(unsupported));
        if (!manifest.equals(prior)) {
            journal.commit(
                    PrivateArtifacts.transactionKey(
                            "report-purge-dependents", claimDigest(intent.identity() + mapper.toString(manifest))),
                    snapshot.revision(),
                    kind,
                    intent.identity(),
                    mapper.toBytes(manifest));
        }
        return manifest;
    }

    private ParticipantRoot root(final String participant, final BestieJournal.Entry entry) {
        return new ParticipantRoot(participant, entry.sequence(), entry.kind(), entry.entityId(), entry.digests());
    }

    private void complete(final Intent intent) {
        journal.commit(
                claimDigest("report-purge-complete:" + intent.identity()),
                journal.snapshot().revision(),
                "report-purge-complete",
                intent.identity(),
                mapper.toBytes(Map.of("scope", claimDigest(mapper.toString(intent)))));
    }

    private void participant(final Map<String, String> outcomes, final String participant, final Runnable action) {
        try {
            action.run();
            outcomes.put(participant, "complete");
        } catch (final BestieOwnedSessionPurge.Pending pending) {
            outcomes.put(participant, pending.getMessage()); // Owner's fixed non-content reasons only.
        } catch (final BestieJournal.JournalException pending) {
            outcomes.put(participant, pending.code());
        } catch (final RuntimeException pending) {
            outcomes.put(participant, "controlled-representation-unresolved");
        }
    }

    private List<Intent> intents() {
        final var state = journal.snapshot();
        requireIntentBound(state);
        final Function<BestieJournal.Entry, byte[]> blob =
                e -> journal.readBlob(e.digests().getFirst());
        return intents(state, blob, blob);
    }

    private void requireIntentBound(final BestieJournal.Snapshot state) {
        if (state.entries().size() > 10000) {
            throw new BestieJournal.JournalException("capacity-exhausted", "Report privacy manifest exceeds bound");
        }
    }

    private List<Intent> intents(
            final BestieJournal.Snapshot state,
            final Function<BestieJournal.Entry, byte[]> probe,
            final Function<BestieJournal.Entry, byte[]> blob) {
        return state.entries().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals(FENCE))
                .filter(e -> mapper.fromBytes(Map.class, probe.apply(e)).containsKey("publication"))
                .map(e -> decode(Intent.class, blob.apply(e)))
                .peek(i -> {
                    if (i.version() != 1) {
                        throw new BestieJournal.JournalException(
                                "reconciliation-required", "Unknown report privacy intent schema");
                    }
                })
                .toList();
    }

    private Intent intent(final String identity) {
        return intents().stream()
                .filter(i -> i.identity().equals(identity))
                .findFirst()
                .orElse(null);
    }

    private <T> T latest(final String identity, final String kind, final Class<T> type, final T fallback) {
        return journal.snapshot().entries().reversed().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(kind)
                        && e.entityId().equals(identity))
                .findFirst()
                .map(e -> decode(type, journal.readBlob(e.digests().getFirst())))
                .orElse(fallback);
    }

    private <T> T decode(final Class<T> type, final byte[] bytes) {
        final var value = mapper.fromBytes(type, bytes);
        if (!mapper.fromBytes(Object.class, bytes).equals(mapper.fromBytes(Object.class, mapper.toBytes(value)))) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Unknown report privacy metadata fields");
        }
        return value;
    }

    private String identity(final String owner, final String request) {
        return claimDigest(owner + "\n" + request);
    }

    private String arguments(final String report, final long revision, final long publication) {
        return claimDigest("PURGE\n" + report + "\n" + revision + "\n" + publication);
    }

    private record RecoverySelection(List<Intent> intents, Map<MetadataKey, MetadataValue> metadata) {}

    private record MetadataValue(byte[] bytes) {}

    private record MetadataKey(String kind, String identity) {}

    /** Must be implemented by the EXISTING coordinator: exact generation, no dispatch/replay,
     * cancellation callback reconciliation (not receipt short-circuit), attempt output close/recovery.
     * Called with no management home/transcript exclusion held; never wait for runtime closure here.
     */
    @FunctionalInterface
    public interface CancellationHook {
        Cancellation reconcile(CancellationRequest request);
    }

    public record CancellationRequest(
            String requestId, String runId, long generation, String attemptId, String specification) {}

    public record Cancellation(boolean requested, boolean stagingComplete, PendingReason reason) {
        public Cancellation {
            Objects.requireNonNull(reason);
            if ((!requested || !stagingComplete) && reason == PendingReason.NONE) {
                throw new IllegalArgumentException("Incomplete cancellation join requires an actual reason");
            }
        }
    }

    public enum PendingReason {
        NONE,
        OWNER_UNAVAILABLE,
        GENERATION_CHANGED,
        CALLBACK_UNCONFIRMED,
        STAGING_UNRESOLVED
    }

    @JsonModel
    public record Intent(
            int version,
            String identity,
            String ownerDigest,
            String arguments,
            long originalRevision,
            String reportId,
            ReportReferences.Publication publication,
            List<String> dependentDigests,
            String runId,
            long generation,
            long invocation,
            String specification,
            BestieOwnedSessionPurge.TaskSelection transcripts) {
        public Intent {
            dependentDigests = List.copyOf(dependentDigests);
        }
    }

    @JsonModel
    public record ParticipantRoot(
            String participant, long sequence, String kind, String entityId, List<String> digests) {
        public ParticipantRoot {
            digests = List.copyOf(digests);
        }
    }

    @JsonModel
    public record DependentManifest(List<ParticipantRoot> roots, List<String> digests, List<String> unsupportedKinds) {
        public DependentManifest {
            roots = List.copyOf(roots);
            digests = List.copyOf(digests);
            unsupportedKinds = List.copyOf(unsupportedKinds);
        }
    }

    @JsonModel
    public record Progress(
            String requestIdentity, String reportId, String status, Map<String, String> participants, long revision) {
        public Progress {
            if (!Set.of("pending", "complete").contains(status)) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Unknown report purge progress state");
            }
            participants = Map.copyOf(participants);
        }
    }
}
