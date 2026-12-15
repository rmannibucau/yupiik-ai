/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.report.ReportOutputService;
import io.yupiik.ia.agent.bestie.report.ReportRevocation;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Optional typed report_submit boundary. This is NOT a listener or a new worker control session.
 * The parent routes a bounded frame here only after registration, using its existing authenticated
 * channel. Each call reauthenticates the envelope, including peer/process, sequence and current
 * control authority; a valid launch credential alone is not registration or continued authority.
 *
 * The parent owns this object's attempt lifetime and must close it before completion/cancellation/
 * privacy purge. The staging root MUST be private, unique and controller-writable only, never mounted
 * writable into a worker. No worker path, publication ID, enable flag or quota is accepted here.
 */
public final class WorkerReportProtocol implements AutoCloseable {
    /** Fits the existing 1 MiB frame even with worst-case JSON escaping; larger reports use another admitted adapter. */
    public static final int MAX_HTML_BYTES = 65536;

    public static final WorkerProtocol.Operation OPERATION = WorkerProtocol.Operation.REPORT_SUBMIT;
    private final WorkerProtocol.Launch launch;
    private final Authenticator authenticator;
    private final LongSupplier revision;
    private final ReportOutputService.Attempt attempt;
    private final Map<String, Pending> submissions = new HashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final int maxSubmissions;
    private final int maxBytes;
    private final String invocation;
    private boolean closed;

    /** All arguments except later Request values come from the trusted admitted runtime boundary. */
    public WorkerReportProtocol(
            final WorkerProtocol.Launch launch,
            final ReportRunBudget budget,
            final ReportOutputService output,
            final Path privateStaging,
            final ReportOutputService.OutputContext limits,
            final Set<String> parents,
            final Authenticator authenticator,
            final LongSupplier revision) {
        this.launch = Objects.requireNonNull(launch);
        this.authenticator = Objects.requireNonNull(authenticator);
        this.revision = Objects.requireNonNull(revision);
        final var context = budget.context(launch.runId(), launch.generation());
        this.invocation = context.invocationId();
        if (launch.version() != WorkerProtocol.VERSION || !context.attemptId().equals(launch.attempt())) {
            throw new ReportRevocation(ReportRevocation.Reason.ATTEMPT_MISMATCH);
        }
        this.maxSubmissions = limits.remainingReports();
        this.maxBytes = Math.min(MAX_HTML_BYTES, limits.maxReportBytes());
        this.attempt = output.admit(context, privateStaging, limits, parents);
    }

    /** No paid dispatch, completion, effect resolution or task outcome is performed by this operation. */
    public Reply submit(final Request request) {
        lock.lock();
        try {
            if (closed) {
                throw new ReportRevocation(ReportRevocation.Reason.OUTPUT_CLOSED);
            }
            authenticate(request == null ? null : request.authority());
            final var submission = request.submission();
            validate(submission);
            final var bytes = submission.html().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maxBytes) {
                throw new JournalException("report-too-large", "Inline report exceeds its byte ceiling");
            }
            final var fingerprint = fingerprint(submission);
            var pending = submissions.get(submission.id());
            if (pending != null && !pending.fingerprint().equals(fingerprint)) {
                throw new JournalException("invalid-definition", "Report submission identity was reused");
            }
            if (pending == null) {
                final var transaction = transaction(submission.id());
                try {
                    final var recovered = attempt.recoverPublication(
                            transaction,
                            submission.title(),
                            submission.summary(),
                            submission.retentionMillis() == null
                                    ? null
                                    : Duration.ofMillis(submission.retentionMillis()),
                            bytes);
                    if (recovered != null) {
                        return new Reply(Status.COMMITTED, null, recovered, true);
                    }
                } catch (final JournalException failure) {
                    return projectionFailure(transaction, failure);
                }
                if (submissions.size() >= maxSubmissions) {
                    throw new JournalException("capacity-exhausted", "Attempt report submission ceiling reached");
                }
                final var stage = attempt.write(UUID.randomUUID() + ".html", bytes);
                pending = new Pending(fingerprint, stage.id(), transaction(submission.id()));
                submissions.put(submission.id(), pending);
            }
            try {
                final var report = attempt.publish(
                        pending.transaction(),
                        revision.getAsLong(),
                        pending.stage(),
                        submission.title(),
                        submission.summary(),
                        submission.retentionMillis() == null ? null : Duration.ofMillis(submission.retentionMillis()));
                return new Reply(Status.COMMITTED, null, report, true);
            } catch (final JournalException failure) {
                return projectionFailure(pending.transaction(), failure);
            }
        } catch (final JournalException failure) {
            final var reply = rejection(failure.code());
            return "revoked".equals(failure.code())
                    ? new Reply(reply.status(), reply.failureCode(), null, false, ReportRevocation.reasonOf(failure))
                    : reply;
        } finally {
            lock.unlock();
        }
    }

    private Reply projectionFailure(final String transaction, final JournalException failure) {
        if (failure.code().equals("observability-failed")) {
            // A projection failure is not permission to replay a worker, model or external effect.
            final var receipt = attempt.receipt(transaction);
            if (receipt != null) {
                return new Reply(Status.COMMITTED, "projection-pending", receipt, false);
            }
        }
        throw failure;
    }

    private void authenticate(final WorkerProtocol.Request request) {
        if (request == null
                || request.version() != WorkerProtocol.VERSION
                || !Objects.equals(launch.boot(), request.boot())
                || !Objects.equals(launch.runId(), request.runId())
                || !Objects.equals(launch.attempt(), request.attempt())
                || launch.generation() != request.generation()
                || request.operation() != OPERATION
                || request.credential() == null
                || launch.credential() == null
                || !MessageDigest.isEqual(
                        launch.credential().getBytes(StandardCharsets.UTF_8),
                        request.credential().getBytes(StandardCharsets.UTF_8))) {
            throw new ReportRevocation(ReportRevocation.Reason.CONTROL_BINDING_MISMATCH);
        }
        authenticator.authenticate(request);
    }

    private void validate(final Submission submission) {
        if (submission == null
                || submission.id() == null
                || submission.id().length() > 64
                || submission.id().isBlank()
                || submission.id().chars().anyMatch(c -> !Character.isLetterOrDigit(c) && c != '-' && c != '_')
                || submission.html() == null
                || submission.html().isEmpty()
                || submission.title() == null
                || submission.title().length() > 256
                || submission.summary() == null
                || submission.summary().length() > 2048
                || submission.retentionMillis() != null && submission.retentionMillis() < 1) {
            throw new JournalException("invalid-definition", "Invalid bounded report submission");
        }
        // Bound before UTF-8 allocation as well as after encoding.
        if (submission.html().length() > maxBytes) {
            throw new JournalException("report-too-large", "Inline report exceeds its byte ceiling");
        }
    }

    private String transaction(final String id) {
        return hash("bestie-report", launch.runId(), launch.attempt(), invocation, id);
    }

    private String fingerprint(final Submission submission) {
        return hash(
                submission.html(),
                submission.title(),
                submission.summary(),
                Objects.toString(submission.retentionMillis(), "default"));
    }

    private String hash(final String... values) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            for (final var value : values) {
                final var bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Convert a controller failure code to a bounded publication diagnostic. */
    public static Reply rejection(final String code) {
        if (code == null) {
            return new Reply(Status.FAILED, "report-publication-failed", null, false);
        }
        return switch (code) {
            case "revoked", "expired", "not-found", "not-ready", "unsupported-capability" ->
                new Reply(Status.UNAVAILABLE, code, null, false);
            case "stale-revision" -> new Reply(Status.CONFLICT, code, null, false);
            case "observability-failed", "reconciliation-required" -> new Reply(Status.FAILED, code, null, false);
            case "invalid-definition",
                    "report-too-large",
                    "unsafe-report",
                    "secret-bearing-content",
                    "invalid-report-metadata",
                    "invalid-report-image",
                    "report-image-too-large",
                    "report-structure-too-large",
                    "capacity-exhausted",
                    "budget-exhausted" -> new Reply(Status.REJECTED, code, null, false);
            default -> new Reply(Status.FAILED, "report-publication-failed", null, false);
        };
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            attempt.close();
            submissions.clear();
        } finally {
            lock.unlock();
        }
    }

    @FunctionalInterface
    public interface Authenticator {
        /** Must fail closed for unregistered peers, stale/replayed envelopes, revocation and lease loss. */
        void authenticate(WorkerProtocol.Request request);
    }

    @JsonModel
    public enum Status {
        COMMITTED,
        REJECTED,
        CONFLICT,
        UNAVAILABLE,
        FAILED
    }

    @JsonModel
    public record Request(WorkerProtocol.Request authority, Submission submission) {}

    /** ID is an attempt-local retry key, not a transaction ID, host filename or report reference. */
    @JsonModel
    public record Submission(String id, String html, String title, String summary, Long retentionMillis) {}

    /** Publication status is independent of execution status; no arbitrary worker artifact strings. */
    @JsonModel
    // ReportResult explicitly maps the wire fields, excluding this controller-only diagnostic.
    public record Reply(
            Status status,
            String failureCode,
            ReportService.Reference report,
            boolean projectionReady,
            ReportRevocation.Reason revocationReason) {
        public Reply(
                final Status status,
                final String failureCode,
                final ReportService.Reference report,
                final boolean projectionReady) {
            this(status, failureCode, report, projectionReady, null);
        }
    }

    private record Pending(String fingerprint, String stage, String transaction) {}
}
