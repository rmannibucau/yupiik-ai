/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.report.ReportReferences;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.event.EventSender;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Explicit model-free controller operation; neither construction, inspection nor coordinator tick delivers.
 * The embedding controller owns authorization and exclusive cross-process home ownership.
 * The inbox commit itself is the durable delivery receipt: a lost response needs no execution replay.
 */
@ApplicationScoped
public class BestieRunDelivery {
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final InboxService inbox;
    private final Clock clock;
    private final EventSender emitter;
    private final ReentrantLock lock = new ReentrantLock();

    /** Required by Fusion's delegating lazy application-scope subclass. */
    protected BestieRunDelivery() {
        journal = null;
        mapper = null;
        inbox = null;
        clock = null;
        emitter = null;
    }

    public BestieRunDelivery(
            final BestieJournal journal,
            final JsonMapper mapper,
            final InboxService inbox,
            final Clock clock,
            final EventSender emitter) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.inbox = Objects.requireNonNull(inbox);
        this.clock = Objects.requireNonNull(clock);
        this.emitter = Objects.requireNonNull(emitter);
    }

    /** Stable controller-derived identity, including before first delivery (for parent purge selection). */
    public String inboxId(final String runId) {
        PrivateArtifacts.identifier(runId);
        return PrivateArtifacts.transactionKey("run-inbox", runId);
    }

    /**
     * One bounded CAS attempt against the latest committed run. No worker, provider, resume or tick calls.
     * FAILED/CONFLICT are delivery observations only; explicitly call again to reconcile a lost response.
     * Existing expired/clock-invalid items are durably purged, not refreshed, even after status changes.
     */
    public Result deliver(final String runId) {
        return deliver(runId, null);
    }

    /** The deadline is a daemon hint, not an availability or expiry fence. */
    public Result deliver(final String runId, final Consumer<Instant> wakeAt) {
        final var id = inboxId(runId);
        final var result = deliverAttempt(runId, id, wakeAt);
        BestieEvents.emit(emitter, new BestieObservation.DeliveryObserved(BestieEvents.id(runId), result.status()));
        return result;
    }

    private Result deliverAttempt(final String runId, final String id, final Consumer<Instant> wakeAt) {
        lock.lock();
        try {
            return attempt(runId, id, wakeAt);
        } catch (final BestieJournal.JournalException failure) {
            return new Result(
                    "stale-revision".equals(failure.code()) ? Status.CONFLICT : Status.FAILED, id, 0, failure.code());
        } catch (final RuntimeException failure) {
            // Never expose parser, filesystem or rejected summary/credential text through errors.
            return new Result(Status.FAILED, id, 0, "delivery-failed");
        } finally {
            lock.unlock();
        }
    }

    /** Shares one validated observation for settled items; every mutation takes the ordinary fresh path. */
    public Map<String, Result> deliverBatch(final List<String> runIds, final Consumer<Instant> wakeAt) {
        return deliverBatch(runIds, wakeAt, runIds.size());
    }

    /** Returns a prefix; only attempts that need the fresh single-item path consume the budget. */
    public Map<String, Result> deliverBatch(
            final List<String> runIds, final Consumer<Instant> wakeAt, final int attemptLimit) {
        if (attemptLimit < 0) {
            throw new IllegalArgumentException("Negative delivery attempt limit");
        }
        final var results = new LinkedHashMap<String, Result>();
        if (runIds.isEmpty()) {
            return results;
        }
        lock.lock();
        try {
            SettledView observed = null;
            int attempts = 0;
            for (final var runId : runIds) {
                final var id = inboxId(runId);
                Result result = null;
                try {
                    if (observed == null) {
                        observed = new SettledView(journal.readView(
                                Set.of(
                                        "run-retention",
                                        "run-content",
                                        "inbox-content",
                                        "inbox-expired",
                                        "run-report-budget"),
                                Set.of("coordinator")));
                    }
                    result = observed.settled(runId, id, wakeAt);
                } catch (final RuntimeException unavailable) {
                    // The single-item path owns failure classification and can suppress an item
                    // without decoding unrelated coordinator or inbox records.
                }
                if (result == null) {
                    if (attempts == attemptLimit) {
                        break;
                    }
                    attempts++;
                    observed = null;
                    result = deliverAttempt(runId, id, wakeAt);
                }
                results.put(runId, result);
            }
        } finally {
            lock.unlock();
        }
        results.forEach((runId, result) -> BestieEvents.emit(
                emitter, new BestieObservation.DeliveryObserved(BestieEvents.id(runId), result.status())));
        return results;
    }

    private final class SettledView {
        private final BestieJournal.Snapshot state;
        private final Map<String, byte[]> blobs = new HashMap<>();
        private final Set<String> revoked = new HashSet<>();
        private final Map<String, String> inboxItems = new HashMap<>();
        private final Map<String, List<String>> expiryFences = new HashMap<>();
        private final Map<String, List<String>> reservations = new HashMap<>();
        private final Set<String> publications = new HashSet<>();
        private final CoordinatorRecords.Loaded coordinator;

        private SettledView(final BestieJournal.ReadView view) {
            state = view.snapshot();
            view.content().forEach((entry, bytes) -> blobs.put(entry.digests().getFirst(), bytes));
            for (final var entry : state.entries()) {
                if (entry.operation() != BestieJournal.Operation.PUT) {
                    continue;
                }
                final var id = entry.entityId();
                final var digest = entry.digests().getFirst();
                switch (entry.kind()) {
                    case "run-privacy-fence" -> revoked.add(id);
                    case "run-content" -> {
                        if (state.exclusions().contains(digest)) {
                            revoked.add(id);
                        }
                    }
                    case "inbox-content" -> inboxItems.put(id, digest);
                    case "inbox-expired" -> {
                        if (!state.exclusions().contains(digest)) {
                            expiryFences
                                    .computeIfAbsent(id, ignored -> new ArrayList<>())
                                    .add(digest);
                        }
                    }
                    case "run-report-budget" ->
                        reservations
                                .computeIfAbsent(id, ignored -> new ArrayList<>())
                                .add(digest);
                    case "report" -> publications.add(id);
                    default -> {}
                }
            }
            final var records = new CoordinatorRecords(journal, mapper);
            records.retention(state, this::content).forEach((id, fence) -> {
                if (fence.redacted()) {
                    revoked.add(id);
                }
            });
            coordinator = records.read(state, this::content);
        }

        private byte[] content(final String digest) {
            return Objects.requireNonNull(blobs.get(digest), "Unavailable delivery content");
        }

        private Result settled(final String runId, final String id, final Consumer<Instant> wakeAt) {
            final var digest = inboxItems.get(id);
            if (revoked.contains(runId) || digest != null && state.exclusions().contains(digest)) {
                return new Result(Status.SUPPRESSED, id, 0, "revoked");
            }
            final var run = coordinator.state().runs().get(runId);
            if (digest == null) {
                return run == null
                        ? new Result(Status.NOT_FOUND, id, 0, "not-found")
                        : eligible(run.status()) ? null : new Result(Status.NOT_READY, id, 0, "not-ready");
            }
            final var previous = mapper.fromBytes(InboxService.Stored.class, content(digest));
            final var now = clock.instant().toEpochMilli();
            if (now < previous.createdAt() || now >= previous.expiresAt()) {
                return null;
            }
            if (expiryFences.getOrDefault(previous.id(), List.of()).stream()
                    .map(fence -> mapper.fromBytes(InboxService.Expired.class, content(fence)))
                    .anyMatch(fence -> fence.revision() == previous.revision())) {
                return new Result(Status.SUPPRESSED, id, previous.revision(), "expired");
            }
            final var expiry = inbox.expiryHint(previous);
            if (now >= expiry.toEpochMilli()) {
                return null;
            }
            if (wakeAt != null) {
                wakeAt.accept(expiry);
            }
            if (run == null) {
                return new Result(Status.NOT_FOUND, id, 0, "not-found");
            }
            if (!eligible(run.status())) {
                return new Result(Status.NOT_READY, id, 0, "not-ready");
            }
            final var reports = reservations.getOrDefault(runId, List.of()).stream()
                    .map(charge -> mapper.fromBytes(ReportRunBudget.Charge.class, content(charge)))
                    .filter(charge -> charge.context().runId().equals(runId))
                    .map(ReportRunBudget.Charge::reportId)
                    .filter(publications::contains)
                    .distinct()
                    .toList();
            return previous.content().equals(BestieRunDelivery.this.content(run, reports))
                    ? new Result(Status.UNCHANGED, id, previous.revision(), null)
                    : null;
        }
    }

    private Result attempt(final String runId, final String id, final Consumer<Instant> wakeAt) {
        // A fresh attempt starts with one coherent observation. The batch hint above never
        // supplies this view; inbox publication and expiry still apply their own fresh checks.
        final var observed = journal.readView(Set.of("run-retention", "run-content"), Set.of("coordinator"));
        final var state = observed.snapshot();
        final var blobs = new HashMap<String, byte[]>();
        observed.content().forEach((entry, bytes) -> blobs.put(entry.digests().getFirst(), bytes));
        final var records = new CoordinatorRecords(journal, mapper);
        // A durable run-content exclusion fences even FIRST delivery. Reconstructing the
        // remaining safety-only run must not mint a new status-only inbox item after purge.
        // Consult all historical content identities, not only the current run generation.
        if (state.entries().stream()
                        .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                                && e.kind().equals("run-privacy-fence")
                                && e.entityId().equals(runId))
                || state.entries().stream()
                        .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                                && e.kind().equals("run-content")
                                && e.entityId().equals(runId)
                                && e.digests().stream().anyMatch(state.exclusions()::contains))
                || Optional.ofNullable(records.retention(state, blobs::get).get(runId))
                        .map(CoordinatorRecords.ContentRetention::redacted)
                        .orElse(false)) {
            return new Result(Status.SUPPRESSED, id, 0, "revoked");
        }
        final var loaded = records.read(state, blobs::get);
        final var entry = state.entries().reversed().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("inbox-content")
                        && e.entityId().equals(id))
                .findFirst()
                .orElse(null);
        InboxService.Stored previous = null;
        if (entry != null) {
            if (state.exclusions().contains(entry.digests().getFirst())) {
                return new Result(Status.SUPPRESSED, id, 0, "revoked");
            }
            previous = mapper.fromBytes(
                    InboxService.Stored.class, journal.readBlob(entry.digests().getFirst()));
            final var now = clock.instant().toEpochMilli();
            if (now < previous.createdAt() || now >= previous.expiresAt()) {
                inbox.purge(PrivateArtifacts.transactionKey("run-inbox-expire", id), state.revision(), id);
                return new Result(Status.SUPPRESSED, id, previous.revision(), "expired");
            }
            if (!inbox.available(id)) {
                // The current owner policy can shorten the original expiry. Never let an
                // unchanged-result shortcut or a changed status bypass its durable fence.
                return new Result(Status.SUPPRESSED, id, previous.revision(), "expired");
            }
            if (wakeAt != null) {
                wakeAt.accept(inbox.expiryHint(previous));
            }
        }
        final var run = loaded.state().runs().get(runId);
        if (run == null) {
            return new Result(Status.NOT_FOUND, id, 0, "not-found");
        }
        if (!eligible(run.status())) {
            return new Result(Status.NOT_READY, id, 0, "not-ready");
        }
        final var content = content(run);
        if (previous != null && previous.content().equals(content)) {
            return new Result(Status.UNCHANGED, id, previous.revision(), null);
        }
        final var revision = previous == null ? 0 : previous.revision();
        // Source journal revision distinguishes racing source updates and target revisions.
        inbox.put(
                PrivateArtifacts.transactionKey("run-inbox-put-" + loaded.revision(), id),
                loaded.revision(),
                id,
                revision,
                content,
                null);
        return new Result(Status.DELIVERED, id, revision + 1, null);
    }

    private boolean eligible(final RunStatus status) {
        return status.terminal()
                || status == RunStatus.WAITING
                || status == RunStatus.BLOCKED
                || status == RunStatus.RECONCILIATION_REQUIRED;
    }

    private InboxService.Content content(final Run run) {
        return content(run, new ReportReferences(journal, mapper).forRun(run.id()));
    }

    private InboxService.Content content(final Run run, final List<String> reports) {
        final var status = run.status();
        // A sanitized worker outcome is still not proof of termination/effect certainty.
        // In particular, do not display its success prose for an uncertain execution.
        final var summary = status == RunStatus.RECONCILIATION_REQUIRED
                        || run.outcome() == null
                        || run.outcome().summary() == null
                        || run.outcome().summary().isBlank()
                        || run.outcome().summary().length() > 4096
                        || run.outcome().summary().codePoints().anyMatch(Character::isISOControl)
                ? "Run status: " + status.toJsonString()
                : run.outcome().summary();
        return new InboxService.Content(
                run.id(),
                summary,
                status.toJsonString(),
                status == RunStatus.WAITING
                        || status == RunStatus.BLOCKED
                        || status == RunStatus.RECONCILIATION_REQUIRED
                        || status == RunStatus.FAILED,
                reports,
                List.of(), // Outcome artifact strings are not trusted publication bindings.
                run.outcome() == null ? null : run.outcome().failure());
    }

    @JsonModel
    public enum Status {
        DELIVERED,
        UNCHANGED,
        SUPPRESSED,
        NOT_FOUND,
        NOT_READY,
        CONFLICT,
        FAILED
    }

    /** contentRevision is the delivered/observed revision, never an automatic acknowledgment. */
    @JsonModel
    public record Result(Status status, String inboxId, long contentRevision, String failureCode) {
        // The daemon retries from committed state, including after a possibly lost commit response.
        boolean retryable() {
            return status == Status.FAILED || status == Status.CONFLICT;
        }
    }
}
