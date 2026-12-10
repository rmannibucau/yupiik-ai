/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.api.event.Emitter;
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
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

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
    private final Emitter emitter;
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
            final Emitter emitter) {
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
        final var id = inboxId(runId);
        final var result = deliverAttempt(runId, id);
        BestieEvents.emit(emitter, new BestieObservation.DeliveryObserved(BestieEvents.id(runId), result.status()));
        return result;
    }

    private Result deliverAttempt(final String runId, final String id) {
        lock.lock();
        try {
            return attempt(runId, id);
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

    private Result attempt(final String runId, final String id) {
        final var state = journal.snapshot();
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
                || records.retention(state).containsKey(runId)
                        && records.retention(state).get(runId).redacted()) {
            return new Result(Status.SUPPRESSED, id, 0, "revoked");
        }
        final var loaded = records.read();
        if (state.revision() != loaded.revision()) {
            return new Result(Status.CONFLICT, id, 0, "stale-revision");
        }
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
                new ReportReferences(journal, mapper).forRun(run.id()),
                List.of()); // Outcome artifact strings are not trusted publication bindings.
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
    public record Result(Status status, String inboxId, long contentRevision, String failureCode) {}
}
