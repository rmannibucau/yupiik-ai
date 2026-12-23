/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Kind;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Bounded sanitized model-free diagnostic artifacts. Not conversational/learning evidence.
 * Controller must stop affected dispatch on persistence failure, not rewrite the actual task outcome.
 * This service stores no exception, raw log stream, environment, secret-bearing target or host path.
 * Adapters must authorize every inspection/export/purge; the caller owns dependencies.
 */
public final class DiagnosticService {
    public static final String RUN_DIAGNOSTIC_SOURCE = "run-diagnostic-source";
    private static final String KIND = "diagnostic";
    private static final String EXPIRED = "diagnostic-expired";
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final StaticReportSanitizer scanner;
    private final Supplier<Duration> maxAge;
    private final long perRunBytes;
    private final long aggregateBytes;
    // Advisory fairness, not durable eligibility or a substitute for current hold checks.
    private final AtomicLong retentionAfter = new AtomicLong();

    public DiagnosticService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer scanner,
            final Duration maxAge,
            final long perRunBytes,
            final long aggregateBytes) {
        this(journal, mapper, clock, scanner, () -> maxAge, perRunBytes, aggregateBytes);
        new RetentionRules(maxAge);
    }

    /** Current owner policy may shorten a committed expiry, never extend it. */
    public static DiagnosticService withRetentionCeiling(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer scanner,
            final Supplier<Duration> maxAge,
            final long perRunBytes,
            final long aggregateBytes) {
        return new DiagnosticService(journal, mapper, clock, scanner, maxAge, perRunBytes, aggregateBytes);
    }

    private DiagnosticService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer scanner,
            final Supplier<Duration> maxAge,
            final long perRunBytes,
            final long aggregateBytes) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.scanner = Objects.requireNonNull(scanner);
        this.maxAge = Objects.requireNonNull(maxAge);
        if (perRunBytes < 1024 || aggregateBytes < perRunBytes || aggregateBytes > 128L * 1024 * 1024) {
            throw new JournalException("invalid-definition", "Invalid diagnostic storage limits");
        }
        this.perRunBytes = perRunBytes;
        this.aggregateBytes = aggregateBytes;
    }

    public BestieJournal.Entry append(
            final String transactionId,
            final long expectedRevision,
            final String eventId,
            final String runId,
            final String definitionRevision,
            final String phase,
            final String reasonCode,
            final String outcome,
            final String detail,
            final String policyRule) {
        return append(
                journal.snapshot(),
                transactionId,
                expectedRevision,
                eventId,
                runId,
                definitionRevision,
                phase,
                reasonCode,
                outcome,
                detail,
                policyRule,
                Set.of());
    }

    /** Best-effort observation, not a task disposition or an authority to retry a request. */
    public void providerFailure(
            final String runId,
            final String attempt,
            final String definitionRevision,
            final Kind kind,
            final Failure failure) {
        final var phase =
                switch (kind) {
                    case MAIN -> "provider-main";
                    case AUXILIARY -> "provider-auxiliary";
                };
        final var hint =
                switch (failure) {
                    case AUTH_REQUIRED ->
                        "Sign in again using the controller's configured provider profile before starting another run.";
                    case REQUEST_SETUP ->
                        "Check that the configured provider, model and profile are supported by this task.";
                    case TRANSPORT ->
                        "Check connectivity and the controller's network settings for the configured provider.";
                    case HTTP_AUTH -> "Check the configured provider credential and its access to the selected model.";
                    case HTTP_REJECTED ->
                        "Check the selected model and whether it supports the task's request settings.";
                    case HTTP_THROTTLED -> "Check provider quota and rate limits; consider reducing concurrent runs.";
                    case HTTP_SERVER ->
                        "Check the provider's service status before deciding whether to start another run.";
                    case RESPONSE_PROTOCOL ->
                        "Check that the selected model and provider adapter use a compatible response format.";
                    case BUDGET_DENIED ->
                        "Review this run's request budget and deadline before deciding whether to start another run.";
                    case UNKNOWN ->
                        "Check the configured provider profile and the controller's sanitized worker diagnostics.";
                };
        runFailure(runId, attempt, definitionRevision, phase, failure.name(), hint);
    }

    public enum WorkerFailure {
        EXECUTION_FAILED("Worker execution threw before submitting a completion."),
        COMPLETION_FAILED(
                "The worker did not receive a valid completion acknowledgement. Check the recorded disposition."),
        WORKER_ERROR("The worker reported an error. Check other events for this run and its recorded disposition."),
        SESSION_NOT_OBSERVED("The worker observation stream closed before session open. Check worker startup or early"
                + " cancellation; this does not prove that the worker did not run.");

        private final String hint;

        WorkerFailure(final String hint) {
            this.hint = hint;
        }
    }

    /** A bounded observation from an authenticated attempt, not a disposition or closure receipt. */
    public void workerFailure(
            final String runId, final String attempt, final String definitionRevision, final WorkerFailure failure) {
        runFailure(runId, attempt, definitionRevision, "worker", failure.name(), failure.hint);
    }

    public void workerException(
            final String runId,
            final String attempt,
            final String revision,
            final WorkerFailure failure,
            final List<String> excerpt) {
        runFailure(runId, attempt, revision, "worker", failure.name(), failure.hint + trace(excerpt));
    }

    public void turnFailed(
            final String runId,
            final String attempt,
            final String revision,
            final TurnObservation.Failure failure,
            final List<String> excerpt) {
        runFailure(
                runId,
                attempt,
                revision,
                "worker-turn",
                "TURN_" + failure.name(),
                "Agent turn failed: " + failure.name() + trace(excerpt));
    }

    private static String trace(final List<String> lines) {
        final var checked = TurnFailureExcerpt.validated(lines);
        return checked == null ? "" : " | " + String.join(" | ", checked);
    }

    public void workerExited(final String runId, final String attempt, final String revision, final int exit) {
        runFailure(
                runId,
                attempt,
                revision,
                "worker-exit",
                "NONZERO_EXIT",
                "Worker process exited with code " + exit + ".");
    }

    public void controlDenied(
            final String runId,
            final String attempt,
            final String revision,
            final WorkerProtocol.Operation operation,
            final String code) {
        final var reason =
                switch (code) {
                    case "revoked",
                            "expired",
                            "not-ready",
                            "invalid-definition",
                            "stale-revision",
                            "budget-exhausted",
                            "capacity-exhausted",
                            "reconciliation-required",
                            "unsupported-capability" -> code;
                    case null, default -> "unclassified";
                };
        runFailure(
                runId,
                attempt,
                revision,
                "worker-control",
                operation.name() + "_DENIED",
                "Controller denied " + operation.name() + ": " + reason + ".");
    }

    private void runFailure(
            final String runId,
            final String attempt,
            final String definitionRevision,
            final String phase,
            final String reason,
            final String hint) {
        PrivateArtifacts.identifier(runId);
        PrivateArtifacts.identifier(attempt);
        PrivateArtifacts.identifier(definitionRevision);
        final var sourceId = PrivateArtifacts.transactionKey(RUN_DIAGNOSTIC_SOURCE, runId);
        final var eventId =
                PrivateArtifacts.transactionKey(phase + "-" + reason, PrivateArtifacts.transactionKey(attempt, runId));
        for (int retry = 0; retry < 4; retry++) {
            final var state = journal.snapshot();
            if (privacyFenced(state, runId)
                    || state.entries().stream().anyMatch(e -> e.transactionId().equals(eventId))) {
                return;
            }
            final var parent = state.entries().stream()
                    .filter(e -> e.transactionId().equals(sourceId))
                    .findFirst()
                    .orElse(null);
            try {
                if (parent == null) {
                    // Failures often precede any run-content PUT. Use a disposable per-run parent,
                    // never a mixed coordinator/safety record, for the privacy dependency.
                    journal.commit(
                            sourceId,
                            state.revision(),
                            RUN_DIAGNOSTIC_SOURCE,
                            runId,
                            mapper.toBytes(RUN_DIAGNOSTIC_SOURCE + ":" + runId));
                    continue;
                }
                if (state.exclusions().contains(parent.digests().getFirst())) {
                    return;
                }
                append(
                        state,
                        eventId,
                        state.revision(),
                        eventId,
                        runId,
                        definitionRevision,
                        phase,
                        reason,
                        "failed",
                        hint,
                        null,
                        Set.copyOf(parent.digests()));
                return;
            } catch (final JournalException error) {
                if (!"stale-revision".equals(error.code())) {
                    throw error;
                }
                // Retry only the diagnostic CAS, not the request or run.
            }
        }
    }

    private static boolean privacyFenced(final BestieJournal.Snapshot state, final String runId) {
        return state.entries().stream()
                .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("run-privacy-fence")
                        && e.entityId().equals(runId));
    }

    private BestieJournal.Entry append(
            final BestieJournal.Snapshot state,
            final String transactionId,
            final long expectedRevision,
            final String eventId,
            final String runId,
            final String definitionRevision,
            final String phase,
            final String reasonCode,
            final String outcome,
            final String detail,
            final String policyRule,
            final Set<String> parents) {
        PrivateArtifacts.identifier(eventId);
        PrivateArtifacts.identifier(runId);
        PrivateArtifacts.identifier(definitionRevision);
        PrivateArtifacts.identifier(phase);
        PrivateArtifacts.identifier(reasonCode);
        PrivateArtifacts.identifier(outcome);
        if (policyRule != null) {
            PrivateArtifacts.identifier(policyRule);
        }
        final var prior = state.entries().stream()
                .filter(e -> e.transactionId().equals(transactionId))
                .findFirst();
        final var now = clock.instant();
        final var event = new Event(
                eventId,
                runId,
                definitionRevision,
                phase,
                reasonCode,
                outcome,
                safeDetail(detail),
                policyRule,
                now.toEpochMilli(),
                now.plus(new RetentionRules(maxAge.get()).effectiveAge(null)).toEpochMilli());
        if (prior.isPresent()) {
            final var existing = prior.orElseThrow();
            if (existing.operation() != BestieJournal.Operation.PUT
                    || !existing.kind().equals(KIND)
                    || !existing.entityId().equals(eventId)
                    || state.exclusions().contains(existing.digests().getFirst())) {
                throw new JournalException("revoked", "Diagnostic mutation identity is unavailable");
            }
            final var previous = read(existing);
            if (!existing.kind().equals(KIND)
                    || !existing.entityId().equals(eventId)
                    || !new Event(
                                    previous.eventId(),
                                    previous.runId(),
                                    previous.definitionRevision(),
                                    previous.phase(),
                                    previous.reasonCode(),
                                    previous.outcome(),
                                    previous.detail(),
                                    previous.policyRule(),
                                    event.createdAt(),
                                    event.expiresAt())
                            .equals(event)) {
                throw new JournalException("invalid-definition", "Diagnostic mutation identity was reused");
            }
            return existing;
        }
        if (state.entries().stream()
                .anyMatch(e -> e.kind().equals(KIND) && e.entityId().equals(eventId))) {
            throw new JournalException("invalid-definition", "Diagnostic identity is immutable");
        }
        final var encoded = mapper.toBytes(event);
        long allBytes = encoded.length;
        long runBytes = encoded.length;
        int count = 0;
        for (final var entry : state.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals(KIND)) {
                count++;
                if (!state.exclusions().contains(entry.digests().getFirst())) {
                    final var bytes = journal.readBlob(entry.digests().getFirst());
                    allBytes += bytes.length;
                    if (mapper.fromBytes(Event.class, bytes).runId().equals(runId)) {
                        runBytes += bytes.length;
                    }
                }
            }
        }
        if (encoded.length > 16384 || count >= 10000 || allBytes > aggregateBytes || runBytes > perRunBytes) {
            throw new JournalException(
                    "capacity-exhausted", "Diagnostic retention capacity exhausted; affected dispatch must stop");
        }
        return journal.commitDependent(transactionId, expectedRevision, KIND, eventId, encoded, parents);
    }

    /** Bounded raw sanitized event data. No arbitrary filesystem export destination is accepted. */
    public List<Event> list(final String runId, final int limit) {
        PrivateArtifacts.identifier(runId);
        if (limit < 1 || limit > 1000) {
            throw new JournalException("invalid-definition", "Diagnostic page must contain 1 to 1000 events");
        }
        final var state = journal.snapshot();
        if (privacyFenced(state, runId)) {
            return List.of();
        }
        final var result = new ArrayList<Event>();
        for (final var entry : state.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(KIND)
                    && !state.exclusions().contains(entry.digests().getFirst())) {
                final var event = read(entry);
                if (event.runId().equals(runId) && !unavailable(event, state)) {
                    result.add(event);
                    if (result.size() == limit) {
                        break;
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    public int retain(final Predicate<String> pinnedOrUnresolvedRun) {
        return retain(pinnedOrUnresolvedRun, 128);
    }

    /** Bound expired candidates including held evidence; the owner supplies current safety/pin authority. */
    public int retain(final Predicate<String> pinnedOrUnresolvedRun, final int maximumCandidates) {
        Objects.requireNonNull(pinnedOrUnresolvedRun);
        if (maximumCandidates < 1 || maximumCandidates > 128) {
            throw new JournalException(
                    "invalid-definition", "Diagnostic retention batch must contain 1 to 128 candidates");
        }
        int deleted = 0;
        int candidates = 0;
        final var state = journal.snapshot();
        final var after = retentionAfter.get();
        final var entries = state.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(KIND)
                        && !state.exclusions().contains(entry.digests().getFirst()))
                .sorted(Comparator.comparingInt((BestieJournal.Entry entry) -> entry.sequence() > after ? 0 : 1)
                        .thenComparingLong(BestieJournal.Entry::sequence))
                .toList();
        for (final var entry : entries) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(KIND)
                    && !state.exclusions().contains(entry.digests().getFirst())) {
                final var event = read(entry);
                if (clock.instant().toEpochMilli() >= event.createdAt() && unavailable(event, state)) {
                    final var current = journal.snapshot();
                    if (!pinnedOrUnresolvedRun.test(event.runId())) {
                        journal.purge(
                                PrivateArtifacts.transactionKey("diag-expire", event.eventId()),
                                current.revision(),
                                Set.copyOf(entry.digests()));
                        deleted++;
                    }
                    retentionAfter.set(entry.sequence());
                    if (++candidates == maximumCandidates) {
                        break;
                    }
                }
            }
        }
        return deleted;
    }

    /** Privacy purge ignores content holds, retaining only the journal's minimal exclusion receipt. */
    public void purge(final String transactionId, final long expectedRevision, final String eventId) {
        PrivateArtifacts.identifier(eventId);
        final var entry = journal.snapshot().entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(KIND)
                        && e.entityId().equals(eventId))
                .findFirst()
                .orElseThrow(() -> new JournalException("not-found", "Diagnostic event not found"));
        journal.purge(transactionId, expectedRevision, Set.copyOf(entry.digests()));
    }

    private Event read(final BestieJournal.Entry entry) {
        return mapper.fromBytes(Event.class, journal.readBlob(entry.digests().getFirst()));
    }

    private boolean unavailable(final Event event, final BestieJournal.Snapshot observed) {
        if (expired(event.eventId(), observed)) {
            return true;
        }
        final var now = clock.instant().toEpochMilli();
        final var age = new RetentionRules(maxAge.get()).effectiveAge(null);
        final var expiry = Math.min(event.expiresAt(), Math.addExact(event.createdAt(), age.toMillis()));
        if (now >= expiry) {
            final var current = journal.snapshot();
            if (!expired(event.eventId(), current)) {
                // Preserve only the immutable event identity, not its detail or source content.
                // A stale CAS fails closed rather than returning expired data.
                journal.commit(
                        PrivateArtifacts.transactionKey("diagnostic-expired", event.eventId()),
                        current.revision(),
                        EXPIRED,
                        event.eventId(),
                        mapper.toBytes(new Expired(event.eventId())));
            }
            return true;
        }
        return now < event.createdAt();
    }

    private boolean expired(final String eventId, final BestieJournal.Snapshot state) {
        return state.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(EXPIRED)
                        && entry.entityId().equals(eventId)
                        && !state.exclusions().contains(entry.digests().getFirst()));
    }

    @JsonModel
    public record Expired(String eventId) {}

    private String safeDetail(final String detail) {
        try {
            if (detail == null
                    || detail.contains("://")
                    || detail.contains("/home/")
                    || detail.contains("/tmp/")
                    || detail.contains("/etc/")
                    || detail.contains("/opt/")
                    || detail.contains("/Users/")
                    || detail.contains(":\\")) {
                return "[detail withheld: raw target or private path]";
            }
            return scanner.metadata(detail, 4096);
        } catch (final JournalException error) {
            // Do not truncate secret-bearing data, retain a snippet, or echo the scanner's input.
            return "[detail withheld: unsafe, secret-bearing or oversized diagnostic]";
        }
    }

    @JsonModel
    public record Event(
            String eventId,
            String runId,
            String definitionRevision,
            String phase,
            String reasonCode,
            String outcome,
            String detail,
            String policyRule,
            long createdAt,
            long expiresAt) {}
}
