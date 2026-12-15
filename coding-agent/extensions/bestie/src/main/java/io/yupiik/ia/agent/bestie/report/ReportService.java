/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Reports.Stylesheet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Trusted controller API. Adapters MUST authorize callers and derive Context, transaction identity
 * and Budget from the admitted invocation, never model arguments. No models, listeners or background
 * threads are started here. The journal owns commits/exclusions; files are disposable projections.
 * No report HTML is included in an append-only receipt. Caller owns mapper, clock and journal.
 */
public final class ReportService {
    public static final String MEDIA_TYPE = "text/html; charset=utf-8";
    private static final String KIND = "report";
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final StaticReportSanitizer sanitizer;
    private final Policy policy;
    private final Supplier<Duration> retentionCeiling;
    private final Budget budget;
    private final Path home;
    private final PrivateArtifacts files;
    private static final ReentrantLock[] HOME_LOCKS =
            IntStream.range(0, 64).mapToObj(i -> new ReentrantLock()).toArray(ReentrantLock[]::new);
    private final ReentrantLock lock;
    private volatile Instant highWater = Instant.MIN;
    // Guarded by the home lock. Nested expiry repair must retain the outer OS fence.
    private boolean materializing;

    public ReportService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final Policy policy,
            final Budget budget,
            final Path home) {
        this(
                journal,
                mapper,
                clock,
                sanitizer,
                policy,
                budget,
                home,
                () -> Duration.ofMillis(policy.retentionMillis()));
    }

    public ReportService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final Policy policy,
            final Budget budget,
            final Path home,
            final Supplier<Duration> retentionCeiling) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.sanitizer = Objects.requireNonNull(sanitizer);
        this.policy = Objects.requireNonNull(policy);
        this.retentionCeiling = Objects.requireNonNull(retentionCeiling);
        this.budget = Objects.requireNonNull(budget);
        this.home = Objects.requireNonNull(home);
        this.files = new PrivateArtifacts(home);
        this.lock = HOME_LOCKS[Math.floorMod(home.hashCode(), HOME_LOCKS.length)];
        if (policy.maxReportBytes() < 1024
                || policy.maxReportBytes() > 7 * 1024 * 1024
                || policy.maxReportsPerRun() < 1
                || policy.maxReportsPerRun() > 100
                || policy.maxStoredReports() < 1
                || policy.maxStoredReports() > 1000
                || policy.maxStoredBytes() < policy.maxReportBytes()) {
            throw new JournalException("invalid-definition", "Report policy is outside bounded storage limits");
        }
        new RetentionRules(Duration.ofMillis(policy.retentionMillis()));
        PrivateArtifacts.identifier(policy.revision());
    }

    /** Input is an owned snapshot, NOT a task-selected host path. Budget includes temporary processing. */
    public Reference publish(
            final String transactionId,
            final long expectedRevision,
            final Context context,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] input) {
        return publishDependent(
                transactionId, expectedRevision, context, title, summary, shorterRetention, input, Set.of());
    }

    /** Parents are pinned by trusted runtime code, never selected by the worker or inferred from HTML. */
    public Reference publishDependent(
            final String transactionId,
            final long expectedRevision,
            final Context context,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] input,
            final Set<String> parents) {
        return publishDependent(
                transactionId,
                expectedRevision,
                context,
                title,
                summary,
                shorterRetention,
                input,
                parents,
                Long.MAX_VALUE);
    }

    /** The absolute admission fence is controller-owned, not a relative retry duration. */
    public Reference publishDependent(
            final String transactionId,
            final long expectedRevision,
            final Context context,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] input,
            final Set<String> parents,
            final long expiresNoLaterThan) {
        final var dependencies = Set.copyOf(parents);
        PrivateArtifacts.identifier(transactionId);
        validate(context);
        if (input.length > policy.maxReportBytes()) {
            throw new JournalException("report-too-large", "Report exceeds its admitted byte ceiling");
        }
        final var owned = input.clone();
        final var safeTitle = sanitizer.metadata(title, 256);
        final var safeSummary = sanitizer.metadata(summary, 2048);
        final var age = new RetentionRules(retentionAge()).effectiveAge(shorterRetention);
        final var identity = new ArrayList<>(Arrays.asList(
                context.taskId(),
                context.runId(),
                context.invocationId(),
                context.attemptId(),
                context.definitionRevision(),
                title,
                summary,
                digest(owned),
                shorterRetention == null ? null : shorterRetention.toString()));
        identity.addAll(dependencies.stream().sorted().toList());
        final var fingerprint = requestFingerprint(identity);
        lock.lock();
        try {
            final var state = journal.snapshot();
            final var duplicate = state.entries().stream()
                    .filter(e -> e.transactionId().equals(transactionId))
                    .findFirst();
            if (duplicate.isPresent()) {
                final var entry = duplicate.orElseThrow();
                ReportRevocation.require(entry.kind().equals(KIND), ReportRevocation.Reason.PUBLICATION_UNAVAILABLE);
                ReportRevocation.require(
                        !state.exclusions().contains(entry.digests().getFirst()), ReportRevocation.Reason.INPUT_PURGED);
                final var previous = decode(entry).metadata();
                final var lineageId = digest(("dependencies:" + transactionId).getBytes(StandardCharsets.UTF_8));
                final var previousParents = state.entries().stream()
                        .filter(e -> e.transactionId().equals(lineageId))
                        .flatMap(e -> e.digests().stream())
                        .collect(Collectors.toSet());
                if (!previous.context().equals(context)
                        || !previousParents.equals(dependencies)
                        || !previous.rawDigest().equals(digest(owned))
                        || !previous.title().equals(safeTitle)
                        || !previous.summary().equals(safeSummary)
                        || previous.requestFingerprint() != null
                                && !previous.requestFingerprint().equals(fingerprint)
                        || previous.expiresNoLaterThan() != null && previous.expiresNoLaterThan() != expiresNoLaterThan
                        || previous.expiresAt() > expiresNoLaterThan
                        // Legacy metadata did not retain the caller duration. Do not guess an exact explicit
                        // request identity from its rounded/effective retention; read-only receipts still work.
                        || previous.requestFingerprint() == null && shorterRetention != null) {
                    throw new JournalException(
                            "invalid-definition", "Publication identity was reused with different output");
                }
                // Validate actual retained age, not an implicit default that may be wider than admission.
                // The raw caller duration/null above remains the immutable request identity.
                final var retainedAge = Duration.ofMillis(previous.expiresAt() - previous.publishedAt());
                budget.validatePublication(context, owned.length, age.compareTo(retainedAge) > 0 ? retainedAge : age);
                materialize();
                return receipt(transactionId, context);
            }
            if (state.revision() != expectedRevision) {
                throw new JournalException("stale-revision", "Report state changed; reload before publication");
            }
            // Only a new publication interprets an explicit duration relative to now. Replays compare
            // the original request identity instead; elapsed time must not turn it into a new request.
            final var remaining = Duration.between(now(), Instant.ofEpochMilli(expiresNoLaterThan));
            if (remaining.isNegative() || remaining.isZero()) {
                throw new JournalException("expired", "Report output admission has expired");
            }
            // Staging takes time. An explicit duration is still bounded by the fixed admission fence,
            // but crossing that fence with the requested duration does not make the admission expired.
            budget.validatePublication(context, owned.length, age.compareTo(remaining) > 0 ? remaining : age);
            final var active = listInternal(state);
            if (active.size() >= policy.maxStoredReports()
                    || active.stream()
                                    .filter(r -> r.context() != null
                                            && r.context().runId().equals(context.runId()))
                                    .count()
                            >= policy.maxReportsPerRun()
                    || active.stream()
                                            .mapToLong(
                                                    r -> r.publishedBytes() == 0 ? 0 : 2 * (r.publishedBytes() + 16388))
                                            .sum()
                                    + 2L * (policy.maxReportBytes() + 16388)
                            > policy.maxStoredBytes()) {
                throw new JournalException("capacity-exhausted", "Report retention/count ceiling requires cleanup");
            }
            // Run count includes expired/deleted publications: continuation must not reset logical-run
            // quotas.
            if (state.entries().stream().filter(e -> e.kind().equals(KIND)).count() >= 10000) {
                throw new JournalException(
                        "capacity-exhausted", "Report receipt envelope requires a qualified checkpoint");
            }
            final var reportId = digest((context.runId() + ":" + context.invocationId() + ":" + context.attemptId()
                                    + ":" + transactionId)
                            .getBytes(StandardCharsets.UTF_8))
                    .substring(0, 48);
            try (final var reservation = budget.reservePublication(
                    context, owned.length + (long) policy.maxReportBytes(), reportId, expectedRevision)) {
                final var html = sanitizer.sanitize(owned, policy.maxReportBytes(), budget.stylesheets(context));
                final var instant = now();
                final var expiry = Math.min(instant.plus(age).toEpochMilli(), expiresNoLaterThan);
                if (instant.toEpochMilli() >= expiry) {
                    throw new JournalException("expired", "Report output admission has expired");
                }
                final var metadata = new Metadata(
                        reportId,
                        context,
                        safeTitle,
                        safeSummary,
                        MEDIA_TYPE,
                        owned.length,
                        html.length,
                        digest(owned),
                        digest(html),
                        instant.toEpochMilli(),
                        expiry,
                        age.toMillis(),
                        policy.revision(),
                        List.of("unverified-task-content", "sanitized-static-html-restricted-css-raster"),
                        fingerprint,
                        expiresNoLaterThan);
                final var publicationRevision = reservation.publicationRevision(expectedRevision);
                budget.validate(context); // recheck admission/generation/purge fences immediately before commit
                final var entry = journal.commitDependent(
                        transactionId, publicationRevision, KIND, reportId, encode(metadata, html), dependencies);
                // A failed acknowledgment is NOT permission to replay a task/effect. Publication is
                // committed.
                reservation.committed(reportId, html.length);
                materialize();
                return reference(entry, metadata, instant, journal.snapshot(), age);
            }
        } finally {
            lock.unlock();
        }
    }

    public List<Reference> list() {
        lock.lock();
        try {
            return listInternal(journal.snapshot());
        } finally {
            lock.unlock();
        }
    }

    /** Management order, based on the admitted run rather than the report publication time. */
    public List<Reference> listByRunStart(final String target) {
        return index(target, false).stream().map(IndexedReport::reference).toList();
    }

    /** Latest still-published report for an exact task, ordered by the producing run's admission. */
    public Reference latestPublishedForTask(final String taskId) {
        return index("", true).stream()
                .filter(item -> item.run() != null && taskId.equals(item.run().taskId()))
                .map(IndexedReport::reference)
                .findFirst()
                .orElse(null);
    }

    /** Add attribution only for the authenticated browser index; keep the existing reference fields. */
    public List<BrowserIndexEntry> browserIndex() {
        return index("", true).stream()
                .map(item -> {
                    final var report = item.reference();
                    final var run = item.run();
                    return new BrowserIndexEntry(
                            report.reportId(),
                            report.context(),
                            report.title(),
                            report.summary(),
                            report.publishedAt(),
                            report.expiresAt(),
                            report.publishedBytes(),
                            report.status(),
                            report.warnings(),
                            run == null ? null : run.source(),
                            run == null ? null : run.automationId());
                })
                .toList();
    }

    private List<IndexedReport> index(final String target, final boolean publishedOnly) {
        lock.lock();
        try {
            if (!target.isEmpty()) {
                return listInternal(journal.snapshot(), publishedOnly).stream()
                        .filter(report -> target.equals(report.reportId()))
                        .map(report -> new IndexedReport(report, null))
                        .toList();
            }
            final var view = journal.readView(Set.of(), Set.of("coordinator"));
            final var reports = listInternal(view.snapshot(), publishedOnly);
            final var runIds = reports.stream()
                    .map(Reference::context)
                    .filter(Objects::nonNull)
                    .map(Context::runId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            final var sources = runIds.isEmpty()
                    ? Map.<String, CoordinatorRecords.RunIndexSource>of()
                    : new CoordinatorRecords(journal, mapper).reportIndexSources(view, runIds);
            return reports.stream()
                    .map(report -> {
                        final var context = report.context();
                        final var run =
                                context == null || context.runId() == null ? null : sources.get(context.runId());
                        // Attempts and invocations may have advanced since publication; the admission identity cannot.
                        final var matched = run != null
                                && Objects.equals(context.taskId(), run.taskId())
                                && Objects.equals(context.definitionRevision(), run.taskRevision());
                        return new IndexedReport(report, matched ? run : null);
                    })
                    .sorted(Comparator.comparing(
                                    IndexedReport::admittedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                            .thenComparing(item -> item.reference().reportId()))
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    private record IndexedReport(Reference reference, CoordinatorRecords.RunIndexSource run) {
        private Instant admittedAt() {
            return run == null ? null : run.admittedAt();
        }
    }

    /** Recover only an existing publication, with the same content/metadata/lineage validation as publish. */
    public Reference recoverPublication(
            final String transactionId,
            final Context context,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] input,
            final Set<String> parents) {
        return recoverPublication(
                transactionId, context, title, summary, shorterRetention, input, parents, Long.MAX_VALUE);
    }

    /** Recover against the original absolute admission fence. */
    public Reference recoverPublication(
            final String transactionId,
            final Context context,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] input,
            final Set<String> parents,
            final long expiresNoLaterThan) {
        validate(context);
        PrivateArtifacts.identifier(transactionId);
        lock.lock();
        try {
            if (journal.snapshot().entries().stream()
                    .noneMatch(e -> e.transactionId().equals(transactionId))) {
                return null;
            }
            return publishDependent(
                    transactionId, 0, context, title, summary, shorterRetention, input, parents, expiresNoLaterThan);
        } finally {
            lock.unlock();
        }
    }

    /** Read-only committed receipt lookup; does not claim that disposable projections are ready. */
    public Reference receipt(final String transactionId, final Context context) {
        PrivateArtifacts.identifier(transactionId);
        validate(context);
        lock.lock();
        try {
            final var state = journal.snapshot();
            final var entry = state.entries().stream()
                    .filter(e -> e.operation() == BestieJournal.Operation.PUT
                            && e.kind().equals(KIND)
                            && e.transactionId().equals(transactionId))
                    .findFirst()
                    .orElse(null);
            if (entry == null) {
                return null;
            }
            if (state.exclusions().contains(entry.digests().getFirst())) {
                throw new ReportRevocation(ReportRevocation.Reason.INPUT_PURGED);
            }
            final var metadata = decode(entry).metadata();
            if (!metadata.context().equals(context)) {
                throw new ReportRevocation(ReportRevocation.Reason.PUBLICATION_ATTEMPT_MISMATCH);
            }
            // Apply the same durable expiry fence as listing/content, without repairing projections.
            final var result = reference(entry, metadata, now(), state, retentionAge());
            if (!result.status().equals("published")) {
                journal.purge("expire-" + entry.entityId(), state.revision(), Set.copyOf(entry.digests()));
                throw new JournalException("expired", "Publication has expired");
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /** A fresh authorization check belongs in the adapter before EACH call, even for a cached ID. */
    public byte[] content(final String reportId) {
        return readContent(reportId).html();
    }

    /** Read one immutable envelope for both the HTML and its effective expiry. */
    public Content readContent(final String reportId) {
        PrivateArtifacts.identifier(reportId);
        lock.lock();
        try {
            final var state = journal.snapshot();
            final var entry = find(state, reportId);
            if (state.exclusions().contains(entry.digests().getFirst())) {
                throw new JournalException("expired", "Report content is no longer available");
            }
            final var age = retentionAge();
            final var envelope = readEnvelope(entry);
            final var reference = reference(entry, readMetadata(envelope), now(), state, age);
            if (!reference.status().equals("published")) {
                journal.purge("expire-" + reportId, state.revision(), Set.copyOf(entry.digests()));
                materialize();
                throw new JournalException("expired", "Report content is expired or clock is unsafe");
            }
            final var html = new byte[envelope.remaining()];
            envelope.get(html);
            return new Content(html, reference.expiresAt());
        } finally {
            lock.unlock();
        }
    }

    /** Read only the requested report; preserve the first expiry observation and later tombstone. */
    public Reference status(final String reportId) {
        PrivateArtifacts.identifier(reportId);
        lock.lock();
        try {
            final var state = journal.snapshot();
            final var entry = find(state, reportId);
            if (state.exclusions().contains(entry.digests().getFirst())) {
                return tombstone(state, entry);
            }
            final var age = retentionAge();
            final var reference = reference(entry, readMetadata(readEnvelope(entry)), now(), state, age);
            if (reference.status().equals("expired")) {
                persistExpiry(entry, reference, state.revision());
            }
            return reference;
        } finally {
            lock.unlock();
        }
    }

    public record Content(byte[] html, long expiresAt) {}

    /** Pins/evidence holds NEVER extend report bytes. Independent run/effect receipts are untouched. */
    public int retain() {
        lock.lock();
        try {
            // Materialization takes its baseline after acquiring the projection fence. It also
            // reconciles deletion interrupted after journal exclusion, even without new expiry.
            final var excluded = new int[1];
            withProjectionFence(() -> excluded[0] = materializeProjection(true));
            return excluded[0];
        } finally {
            lock.unlock();
        }
    }

    /** Owner-qualified expiry inspection. Unlike list/content/recover this never materializes or fences.
     * No report lock is acquired inside the journal inspection fence (publication takes the opposite order).
     */
    public RetentionAccounting.OwnerPlan planRetention(final BestieJournal.Inspection inspection, final Instant asOf) {
        final var claims = new ArrayList<RetentionAccounting.Claim>();
        final var state = inspection.snapshot();
        final var age = retentionAge();
        final var time = asOf.isBefore(highWater) ? highWater : asOf;
        long reclaimable = 0;
        long protectedBytes = 0;
        int unknown = 0;
        for (final var entry : state.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !entry.kind().equals(KIND)
                    || state.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            try {
                final var envelope =
                        ByteBuffer.wrap(inspection.readBlob(entry.digests().getFirst()));
                final var length = envelope.getInt();
                if (length < 1 || length > 16384 || length > envelope.remaining()) {
                    throw new IllegalStateException("Invalid report envelope");
                }
                final var json = new byte[length];
                envelope.get(json);
                final var metadata = mapper.fromBytes(Metadata.class, json);
                if (!entry.entityId().equals(metadata.reportId())
                        || metadata.publishedBytes() != envelope.remaining()) {
                    throw new IllegalStateException("Report ownership changed");
                }
                final var reference = reference(entry, metadata, time, state, age);
                final var expired = reference.status().equals("expired");
                claims.add(new RetentionAccounting.Claim(
                        entry.transactionId(),
                        expired
                                ? RetentionAccounting.Disposition.RECLAIMABLE
                                : RetentionAccounting.Disposition.PROTECTED,
                        expired,
                        Instant.ofEpochMilli(reference.expiresAt()).toString(),
                        expired ? "report-expired" : "report-retained"));
                final var projection = home.resolve(reportPath(reference));
                if (Files.exists(projection, LinkOption.NOFOLLOW_LINKS)) {
                    if (!projection.toRealPath().equals(projection)
                            || !Files.isRegularFile(projection, LinkOption.NOFOLLOW_LINKS)
                            || Files.size(projection) != envelope.remaining()) {
                        unknown++;
                    } else {
                        final var expected = new byte[envelope.remaining()];
                        envelope.get(expected);
                        final byte[] actual;
                        try (final var input = Files.newInputStream(projection, LinkOption.NOFOLLOW_LINKS)) {
                            actual = input.readNBytes(expected.length + 1);
                        }
                        if (!Arrays.equals(expected, actual)) {
                            unknown++;
                        } else if (expired) {
                            reclaimable = Math.addExact(reclaimable, actual.length);
                        } else {
                            protectedBytes = Math.addExact(protectedBytes, actual.length);
                        }
                    }
                }
            } catch (final IOException | RuntimeException held) {
                unknown++;
            }
        }
        return new RetentionAccounting.OwnerPlan(
                claims,
                Map.of(
                        "effectiveCeiling",
                        age.toString(),
                        "reclaimableProjectionBytes",
                        reclaimable,
                        "protectedProjectionBytes",
                        protectedBytes,
                        "unknownProjections",
                        unknown));
    }

    /** Exact metadata-only context at the caller's CAS; never expires or materializes report content. */
    public Context publicationContext(final String reportId, final long sequence, final long expectedRevision) {
        lock.lock();
        try {
            final var snapshot = journal.snapshot();
            final var entry = find(snapshot, PrivateArtifacts.identifier(reportId));
            if (snapshot.revision() != expectedRevision || entry.sequence() != sequence) {
                throw new JournalException("stale-revision", "Report publication changed");
            }
            return decode(entry).metadata().context();
        } finally {
            lock.unlock();
        }
    }

    /** Explicit owner purge/delete. Does not assert worker termination or erase external saved copies. */
    public void remove(final String transactionId, final long expectedRevision, final String reportId) {
        lock.lock();
        try {
            final var entry = find(journal.snapshot(), PrivateArtifacts.identifier(reportId));
            journal.purge(transactionId, expectedRevision, Set.copyOf(entry.digests()));
            materialize();
        } finally {
            lock.unlock();
        }
    }

    /** Rebuilds projections ONLY from committed non-excluded journal blobs. Call on controller recovery. */
    public void recover() {
        lock.lock();
        try {
            materialize();
        } finally {
            lock.unlock();
        }
    }

    private List<Reference> listInternal(final BestieJournal.Snapshot state) {
        return listInternal(state, false);
    }

    private List<Reference> listInternal(final BestieJournal.Snapshot state, final boolean publishedOnly) {
        final var now = now();
        final var currentAge = retentionAge();
        final var result = new ArrayList<Reference>();
        for (final var entry : state.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals(KIND)) {
                if (state.exclusions().contains(entry.digests().getFirst())) {
                    if (!publishedOnly) {
                        result.add(tombstone(state, entry));
                    }
                } else {
                    final var reference = reference(entry, readMetadata(readEnvelope(entry)), now, state, currentAge);
                    if (reference.status().equals("expired")) {
                        persistExpiry(entry, reference, journal.snapshot().revision());
                    }
                    if (!publishedOnly || reference.status().equals("published")) {
                        result.add(reference);
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    private Reference tombstone(final BestieJournal.Snapshot state, final BestieJournal.Entry entry) {
        final var transactionId = "expire-" + entry.entityId();
        final var digest = entry.digests().getFirst();
        final var expired = state.entries().stream()
                .anyMatch(e -> e.operation() == BestieJournal.Operation.PURGE_INTENT
                        && e.transactionId().equals(transactionId)
                        && e.digests().contains(digest));
        return new Reference(entry.entityId(), null, null, null, 0, 0, 0, expired ? "expired" : "deleted", List.of());
    }

    private void persistExpiry(final BestieJournal.Entry entry, final Reference reference, final long revision) {
        // A restart with an earlier wall clock must never resurrect bytes observed expired.
        journal.purge("expire-" + entry.entityId(), revision, Set.copyOf(entry.digests()));
        files.delete(reportPath(reference));
    }

    private Reference reference(
            final BestieJournal.Entry entry,
            final Metadata metadata,
            final Instant now,
            final BestieJournal.Snapshot state,
            final Duration currentAge) {
        final var expiresAt = Math.min(
                metadata.expiresAt(),
                Instant.ofEpochMilli(metadata.publishedAt()).plus(currentAge).toEpochMilli());
        final var status = state.exclusions().contains(entry.digests().getFirst())
                ? "deleted"
                : now.toEpochMilli() < metadata.publishedAt() || now.toEpochMilli() >= expiresAt
                        ? "expired"
                        : "published";
        return new Reference(
                metadata.reportId(),
                metadata.context(),
                metadata.title(),
                metadata.summary(),
                metadata.publishedAt(),
                expiresAt,
                metadata.publishedBytes(),
                status,
                metadata.warnings());
    }

    private Duration retentionAge() {
        final var current = Objects.requireNonNull(retentionCeiling.get());
        new RetentionRules(current);
        final var milliseconds = Math.min(policy.retentionMillis(), current.toMillis());
        if (milliseconds < 1) {
            throw new JournalException("invalid-definition", "Report retention must be at least one millisecond");
        }
        return Duration.ofMillis(milliseconds);
    }

    private void materialize() {
        withProjectionFence(() -> materializeProjection(false));
    }

    private void withProjectionFence(final Runnable writer) {
        if (materializing) {
            writer.run();
            return;
        }
        // No journal lock is held here. Canonical writers can purge while this fence is held;
        // their subsequent recovery waits for us, then takes a fresh snapshot of exclusions.
        files.withWriterFence(Path.of("state", "reports.lock"), () -> {
            materializing = true;
            try {
                writer.run();
            } finally {
                materializing = false;
            }
        });
    }

    private int materializeProjection(final boolean countExclusions) {
        final var state = journal.snapshot();
        final var references = listInternal(state);
        // Read models deliberately contain no HTML or title/summary copies. Purgeable metadata lives in
        // blobs.
        files.replace(
                Path.of("state", "reports.json"),
                mapper.toBytes(new Index(
                        state.revision(),
                        references.stream()
                                .map(r -> new IndexEntry(r.reportId(), r.status()))
                                .toList())));
        final var live =
                references.stream().filter(r -> r.status().equals("published")).toList();
        for (final var report : live) {
            files.replace(reportPath(report), content(report.reportId()));
        }
        final var root = home.resolve("reports/tasks");
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            try (final var paths = Files.walk(root, 7)) {
                final var candidates = paths.limit(20001).toList();
                if (candidates.size() > 20000) {
                    throw new JournalException("capacity-exhausted", "Report projection traversal ceiling reached");
                }
                for (final var path : candidates) {
                    if (path.getFileName().toString().equals("index.html")
                            && path.getParent() != null
                            && live.stream()
                                    .noneMatch(r -> home.resolve(reportPath(r)).equals(path))) {
                        files.delete(home.relativize(path));
                    }
                }
            } catch (final IOException error) {
                throw new JournalException("observability-failed", "Report projection cleanup is pending");
            }
        }
        // Expired references with context were still live in our initial snapshot, so listInternal
        // fenced them in this sweep. Read the resulting exclusions afresh, including dependencies.
        // Already-excluded references have no context and require only projection reconciliation.
        if (countExclusions
                && references.stream()
                        .anyMatch(r -> r.context() != null && r.status().equals("expired"))) {
            return (int) journal.snapshot().exclusions().stream()
                    .filter(d -> !state.exclusions().contains(d))
                    .count();
        }
        return 0;
    }

    private Path reportPath(final Reference report) {
        return Path.of(
                "reports",
                "tasks",
                report.context().taskId(),
                "runs",
                report.context().runId(),
                report.reportId(),
                "index.html");
    }

    private BestieJournal.Entry find(final BestieJournal.Snapshot state, final String id) {
        return state.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(KIND)
                        && e.entityId().equals(id))
                .findFirst()
                .orElseThrow(() -> new JournalException("not-found", "Report not found"));
    }

    private byte[] encode(final Metadata metadata, final byte[] html) {
        final var json = mapper.toBytes(metadata);
        if (json.length > 16384) {
            throw new JournalException("invalid-definition", "Report metadata is too large");
        }
        return ByteBuffer.allocate(4 + json.length + html.length)
                .putInt(json.length)
                .put(json)
                .put(html)
                .array();
    }

    private Publication decode(final BestieJournal.Entry entry) {
        final var bytes = readEnvelope(entry);
        final var metadata = readMetadata(bytes);
        final var html = new byte[bytes.remaining()];
        bytes.get(html);
        return new Publication(metadata, html);
    }

    private ByteBuffer readEnvelope(final BestieJournal.Entry entry) {
        // PUT receipts are immutable. Resolve the digest in the snapshot, then recheck its live
        // committed reference and exclusions under the journal fence while reading verified bytes.
        return ByteBuffer.wrap(journal.readBlob(entry.digests().getFirst()));
    }

    private Metadata readMetadata(final ByteBuffer bytes) {
        final var length = bytes.getInt();
        if (length < 1 || length > 16384 || length > bytes.remaining()) {
            throw new JournalException("reconciliation-required", "Invalid committed report envelope");
        }
        final var json = new byte[length];
        bytes.get(json);
        return mapper.fromBytes(Metadata.class, json);
    }

    private Instant now() {
        final var current = clock.instant();
        if (current.isAfter(highWater)) {
            highWater = current;
        }
        return highWater;
    }

    private void validate(final Context context) {
        Objects.requireNonNull(context);
        PrivateArtifacts.identifier(context.taskId());
        PrivateArtifacts.identifier(context.runId());
        PrivateArtifacts.identifier(context.invocationId());
        PrivateArtifacts.identifier(context.attemptId());
        PrivateArtifacts.identifier(context.definitionRevision());
        budget.validate(context);
    }

    private static String digest(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String requestFingerprint(final List<String> values) {
        try {
            final var hash = MessageDigest.getInstance("SHA-256");
            for (final var value : values) {
                final var bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4)
                        .putInt(bytes == null ? -1 : bytes.length)
                        .array());
                if (bytes != null) {
                    hash.update(bytes);
                }
            }
            return "v1:" + HexFormat.of().formatHex(hash.digest());
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    /** Runtime-owned shared artifact ledger. Reservations include staged/rejected/temporary bytes. */
    public interface Budget {
        default Map<String, Stylesheet> stylesheets(final Context context) {
            return Map.of();
        }

        Reservation reserve(Context context, long temporaryByteCeiling, int reports);

        default void validatePublication(final Context context, final long rawBytes, final Duration retention) {
            validate(context);
        }

        default Reservation reservePublication(
                final Context context, final long bytes, final String reportId, final long expectedRevision) {
            return reserve(context, bytes, 1);
        }

        void validate(Context context);
    }

    public interface Reservation extends AutoCloseable {
        /** Durable shared-journal reservations advance the publication CAS fence. */
        default long publicationRevision(final long expectedRevision) {
            return expectedRevision;
        }

        void committed(String reportId, long publishedBytes);

        @Override
        void close();
    }

    @JsonModel
    public record Policy(
            int maxReportBytes,
            int maxReportsPerRun,
            long maxStoredBytes,
            int maxStoredReports,
            long retentionMillis,
            String revision) {
        public static Policy defaults() {
            return new Policy(5242880, 5, 268435456, 1000, Duration.ofDays(7).toMillis(), "v1");
        }
    }

    @JsonModel
    public record Context(
            String taskId, String runId, String invocationId, String attemptId, String definitionRevision) {}

    @JsonModel
    public record Reference(
            String reportId,
            Context context,
            String title,
            String summary,
            long publishedAt,
            long expiresAt,
            long publishedBytes,
            String status,
            List<String> warnings) {
        public Reference {
            warnings = List.copyOf(warnings);
        }
    }

    @JsonModel
    public record BrowserIndexEntry(
            String reportId,
            Context context,
            String title,
            String summary,
            long publishedAt,
            long expiresAt,
            long publishedBytes,
            String status,
            List<String> warnings,
            String source,
            String automationId) {}

    @JsonModel
    public record Metadata(
            String reportId,
            Context context,
            String title,
            String summary,
            String mediaType,
            long rawBytes,
            long publishedBytes,
            String rawDigest,
            String publishedDigest,
            long publishedAt,
            long expiresAt,
            long retentionMillis,
            String policyRevision,
            List<String> warnings,
            String requestFingerprint,
            Long expiresNoLaterThan) {
        public Metadata(
                final String reportId,
                final Context context,
                final String title,
                final String summary,
                final String mediaType,
                final long rawBytes,
                final long publishedBytes,
                final String rawDigest,
                final String publishedDigest,
                final long publishedAt,
                final long expiresAt,
                final long retentionMillis,
                final String policyRevision,
                final List<String> warnings) {
            this(
                    reportId,
                    context,
                    title,
                    summary,
                    mediaType,
                    rawBytes,
                    publishedBytes,
                    rawDigest,
                    publishedDigest,
                    publishedAt,
                    expiresAt,
                    retentionMillis,
                    policyRevision,
                    warnings,
                    null,
                    null);
        }

        public Metadata {
            warnings = List.copyOf(warnings);
        }
    }

    @JsonModel
    public record Index(long revision, List<IndexEntry> reports) {
        public Index {
            reports = List.copyOf(reports);
        }
    }

    @JsonModel
    public record IndexEntry(String reportId, String status) {}

    private record Publication(Metadata metadata, byte[] html) {}
}
