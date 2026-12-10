/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Narrow report_write/report_publish tool backend. No general filesystem or shell authority. Staging
 * MUST stay controller-writable only: tools submit bounded bytes, not arbitrary host paths. Direct
 * worker/shell-written HTML is intentionally unsupported until a qualified safe-open adapter exists.
 * Coordinator owns attempt lifetime, fences, shared reservations and crash cleanup of abandoned roots.
 */
public final class ReportOutputService {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,55}\\.html");
    private final ReportService reports;
    private final ReportService.Budget budget;
    private final Clock clock;

    public ReportOutputService(final ReportService reports, final ReportService.Budget budget, final Clock clock) {
        this.reports = Objects.requireNonNull(reports);
        this.budget = Objects.requireNonNull(budget);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Trusted admission API, never exposed as model tool. Caller grants a unique controller-owned root. */
    public Attempt admit(
            final ReportService.Context context, final Path privateStaging, final OutputContext outputContext) {
        return admit(context, privateStaging, outputContext, Set.of());
    }

    /** Pin the complete privacy lineage of the admitted turn, including private knowledge inputs. */
    public Attempt admit(
            final ReportService.Context context,
            final Path privateStaging,
            final OutputContext outputContext,
            final Set<String> parents) {
        budget.validate(context);
        if (!outputContext.enabled()
                || outputContext.maxReportBytes() < 1
                || outputContext.maxReportBytes() > 7340032
                || outputContext.remainingReports() < 1
                || outputContext.remainingReports() > 100
                || outputContext.remainingArtifactBytes() < 1
                || outputContext.sandboxOutputPath() == null
                || !outputContext.sandboxOutputPath().startsWith("/")
                || !ReportService.MEDIA_TYPE.equals(outputContext.mediaType())) {
            throw new JournalException("not-ready", "Narrow report output capability is unavailable");
        }
        if (clock.millis() >= outputContext.expiresNoLaterThan()) {
            throw new JournalException("expired", "Report output admission has expired");
        }
        return new Attempt(context, new PrivateArtifacts(privateStaging), outputContext, Set.copyOf(parents));
    }

    /** An unforgeable in-process capability; only controller-issued opaque staging references cross tools. */
    public final class Attempt implements AutoCloseable {
        private final ReportService.Context context;
        private final PrivateArtifacts files;
        private final OutputContext outputContext;
        private final Set<String> parents;
        private final long admittedAt;
        private final ReentrantLock lock = new ReentrantLock();
        private final Map<String, Stage> stages = new HashMap<>();
        private boolean closed;

        private Attempt(
                final ReportService.Context context,
                final PrivateArtifacts files,
                final OutputContext outputContext,
                final Set<String> parents) {
            this.context = context;
            this.files = files;
            this.outputContext = outputContext;
            this.parents = parents;
            this.admittedAt = clock.millis();
        }

        public OutputContext context() {
            return outputContext;
        }

        /** Replacement is bounded and reserved before writing; old storage remains charged until deletion. */
        public StagingReference write(final String name, final byte[] input) {
            lock.lock();
            try {
                check();
                if (name == null || !NAME.matcher(name).matches()) {
                    throw new JournalException(
                            "invalid-definition", "Report output name must be a safe .html basename");
                }
                if (input == null || input.length == 0) {
                    throw new JournalException("invalid-definition", "Report output must not be empty");
                }
                if (input.length > outputContext.maxReportBytes()) {
                    throw new JournalException("report-too-large", "Report staging exceeds its byte ceiling");
                }
                final var old = stages.values().stream()
                        .filter(s -> s.name().equals(name))
                        .findFirst()
                        .orElse(null);
                if (old == null && stages.size() >= outputContext.remainingReports()
                        || stages.values().stream().mapToLong(Stage::bytes).sum() + input.length
                                > outputContext.remainingArtifactBytes()) {
                    throw new JournalException("capacity-exhausted", "Attempt staging capacity exhausted");
                }
                final var reservation = budget.reserve(context, input.length, 0);
                final var id = UUID.randomUUID().toString();
                try {
                    files.replace(Path.of(id + ".html"), input);
                    if (old != null) {
                        discard(old.id());
                    }
                    stages.put(id, new Stage(id, name, input.length, reservation));
                } catch (final RuntimeException error) {
                    files.delete(Path.of(id + ".html"));
                    reservation.close();
                    throw error;
                }
                return new StagingReference(id, name, input.length);
            } finally {
                lock.unlock();
            }
        }

        /** Title, summary and narrower expiry are the only model-selected publication metadata. */
        public ReportService.Reference publish(
                final String transactionId,
                final long expectedJournalRevision,
                final String stagingId,
                final String title,
                final String summary,
                final Duration shorterRetention) {
            lock.lock();
            try {
                check();
                final var stage = stages.get(stagingId);
                if (stage == null) {
                    throw new JournalException("not-ready", "Staging reference does not belong to this attempt");
                }
                final var bytes = files.read(Path.of(stage.id() + ".html"), outputContext.maxReportBytes());
                final var result = reports.publishDependent(
                        transactionId,
                        expectedJournalRevision,
                        context,
                        title,
                        summary,
                        shorterRetention,
                        bytes,
                        parents,
                        outputContext.expiresNoLaterThan());
                // Keep the bounded stage until explicit replacement/close so lost tool responses can
                // retry the same publication key and recover the immutable committed reference.
                return result;
            } finally {
                lock.unlock();
            }
        }

        /** Recover an existing receipt without allocating or charging another staging copy. */
        public ReportService.Reference recoverPublication(
                final String transactionId,
                final String title,
                final String summary,
                final Duration shorterRetention,
                final byte[] input) {
            lock.lock();
            try {
                check();
                if (input == null || input.length == 0 || input.length > outputContext.maxReportBytes()) {
                    throw new JournalException("report-too-large", "Report recovery exceeds its byte ceiling");
                }
                return reports.recoverPublication(
                        transactionId,
                        context,
                        title,
                        summary,
                        shorterRetention,
                        input,
                        parents,
                        outputContext.expiresNoLaterThan());
            } finally {
                lock.unlock();
            }
        }

        /** Only for resolving a lost publication acknowledgment; never grants execution authority. */
        public ReportService.Reference receipt(final String transactionId) {
            lock.lock();
            try {
                check();
                return reports.receipt(transactionId, context);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                closed = true; // revoke first, including when cleanup fails
                for (final var id : java.util.List.copyOf(stages.keySet())) {
                    discard(id);
                }
            } finally {
                lock.unlock();
            }
        }

        private void discard(final String id) {
            final var stage = stages.get(id);
            if (stage != null) {
                files.delete(Path.of(stage.id() + ".html"));
                stage.reservation().close();
                stages.remove(id);
            }
        }

        private void check() {
            if (closed) {
                throw new JournalException("revoked", "Report output capability is closed");
            }
            if (clock.millis() < admittedAt || clock.millis() >= outputContext.expiresNoLaterThan()) {
                closed = true;
                throw new JournalException("expired", "Report output admission has expired");
            }
            budget.validate(context);
        }
    }

    @JsonModel
    public record OutputContext(
            boolean enabled,
            String sandboxOutputPath,
            String mediaType,
            int maxReportBytes,
            long remainingArtifactBytes,
            int remainingReports,
            long expiresNoLaterThan,
            String viewerBaseUrl,
            String servingStatus) {}

    @JsonModel
    public record StagingReference(String id, String name, long bytes) {}

    private record Stage(String id, String name, long bytes, ReportService.Reservation reservation) {}
}
