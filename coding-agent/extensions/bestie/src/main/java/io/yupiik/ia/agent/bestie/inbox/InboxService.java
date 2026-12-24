/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.inbox;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Model-free delivery/attention store, independent of execution/effect/learning state.
 * Trusted controller API: adapters authorize owner and derive identities before calling.
 * There is deliberately no implicit acknowledgment in listing, fetching, preloading or SSE delivery.
 */
public final class InboxService {
    private static final String CONTENT = "inbox-content";
    private static final String READ = "inbox-read";
    private static final String EXPIRED = "inbox-expired";
    private static final int MAX_ITEMS = 1000;
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final StaticReportSanitizer sanitizer;
    private final Supplier<Duration> retention;
    // Advisory fairness only. Restart may repeat a batch; this cursor never grants deletion authority.
    private final AtomicLong retentionAfter = new AtomicLong();

    public InboxService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final Duration maxAge) {
        this(journal, mapper, clock, sanitizer, () -> maxAge);
        new RetentionRules(maxAge);
    }

    /** Current trusted owner policy may shorten an admitted expiry, never extend it. */
    public static InboxService withRetentionCeiling(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final Supplier<Duration> maxAge) {
        return new InboxService(journal, mapper, clock, sanitizer, maxAge);
    }

    public InboxService forMaintenance(final BestieJournal maintenance) {
        return new InboxService(maintenance, mapper, clock, sanitizer, retention);
    }

    private InboxService(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final Supplier<Duration> maxAge) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.sanitizer = Objects.requireNonNull(sanitizer);
        this.retention = Objects.requireNonNull(maxAge);
    }

    /** expectedContentRevision is independent of the journal CAS revision. Material changes alone create revisions. */
    public BestieJournal.Entry put(
            final String transactionId,
            final long expectedJournalRevision,
            final String id,
            final long expectedContentRevision,
            final Content content,
            final Duration shorterAge) {
        PrivateArtifacts.identifier(id);
        PrivateArtifacts.identifier(content.runId());
        PrivateArtifacts.identifier(content.outcome());
        sanitizer.metadata(content.summary(), 4096);
        if (content.reportIds().size() > 100 || content.diagnosticIds().size() > 100) {
            throw new JournalException("invalid-definition", "Too many inbox references");
        }
        content.reportIds().forEach(PrivateArtifacts::identifier);
        content.diagnosticIds().forEach(PrivateArtifacts::identifier);
        final var state = journal.snapshot();
        if (state.entries().stream()
                .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("run-privacy-fence")
                        && e.entityId().equals(content.runId()))) {
            throw new JournalException("revoked", "Run privacy fence suppresses delivery");
        }
        final var current = latest(state, id);
        final var versions = state.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && (e.kind().equals(CONTENT) || e.kind().equals(READ))
                        && e.entityId().equals(id))
                .toList();
        if (versions.size() >= 250) {
            throw new JournalException("capacity-exhausted", "Inbox item revision/attention envelope reached");
        }
        if (current == null && !versions.isEmpty()) {
            throw new JournalException("revoked", "Purged inbox identities cannot be reused");
        }
        if (state.entries().stream().anyMatch(e -> e.transactionId().equals(transactionId))) {
            final var committed = state.entries().stream()
                    .filter(e -> e.transactionId().equals(transactionId))
                    .findFirst()
                    .orElseThrow();
            if (!committed.kind().equals(CONTENT)
                    || !committed.entityId().equals(id)
                    || state.exclusions().contains(committed.digests().getFirst())
                    || !read(committed).content().equals(content)) {
                throw new JournalException("invalid-definition", "Inbox mutation identity was reused");
            }
            return committed;
        }
        if (current != null && unavailable(read(current), state)) {
            throw new JournalException("revoked", "Expired inbox content cannot be refreshed");
        }
        if (current == null ? expectedContentRevision != 0 : read(current).revision() != expectedContentRevision) {
            throw new JournalException("stale-revision", "Inbox content changed; reload before writing");
        }
        if (current != null && read(current).content().equals(content)) {
            throw new JournalException("invalid-definition", "Unchanged inbox content must retain its revision");
        }
        if (state.entries().stream().filter(e -> e.kind().equals(CONTENT)).count() >= 10000
                || current == null && list(null, false, false).size() >= MAX_ITEMS) {
            throw new JournalException("capacity-exhausted", "Inbox retention/checkpoint envelope reached");
        }
        final var now = clock.instant();
        final var value = new Stored(
                id,
                expectedContentRevision + 1,
                now.toEpochMilli(),
                now.plus(new RetentionRules(retention.get()).effectiveAge(shorterAge))
                        .toEpochMilli(),
                content);
        return journal.commit(transactionId, expectedJournalRevision, CONTENT, id, mapper.toBytes(value));
    }

    /** Acknowledge exactly what was presented; a delayed revision N action never acknowledges N+1. */
    public BestieJournal.Entry acknowledge(
            final String transactionId,
            final long expectedJournalRevision,
            final String ownerId,
            final String id,
            final long presentedRevision) {
        PrivateArtifacts.identifier(ownerId);
        PrivateArtifacts.identifier(id);
        final var state = journal.snapshot();
        final var current = latest(state, id);
        if (state.entries().stream()
                        .filter(e -> e.operation() == BestieJournal.Operation.PUT
                                && (e.kind().equals(CONTENT) || e.kind().equals(READ))
                                && e.entityId().equals(id))
                        .count()
                >= 250) {
            throw new JournalException("capacity-exhausted", "Inbox attention envelope reached");
        }
        if (current == null || unavailable(read(current), state)) {
            throw new JournalException("not-found", "Inbox item is unavailable");
        }
        if (presentedRevision < 1
                || presentedRevision > read(current).revision()
                || state.entries().stream()
                        .filter(e -> e.kind().equals(CONTENT)
                                && e.entityId().equals(id)
                                && !state.exclusions().contains(e.digests().getFirst()))
                        .noneMatch(e -> read(e).revision() == presentedRevision)) {
            throw new JournalException("stale-revision", "Presented inbox revision is unavailable");
        }
        final var marker = new Acknowledgment(id, ownerId, presentedRevision);
        return journal.commit(transactionId, expectedJournalRevision, READ, id, mapper.toBytes(marker));
    }

    /** Controller availability check; does not expose or acknowledge content, but fences observed expiry. */
    public boolean available(final String id) {
        PrivateArtifacts.identifier(id);
        final var state = journal.snapshot();
        final var entry = latest(state, id);
        return entry != null && !unavailable(read(entry), state);
    }

    public View get(final String ownerId, final String id) {
        PrivateArtifacts.identifier(id);
        return list(ownerId, false, false).stream()
                .filter(v -> v.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new JournalException("not-found", "Inbox item is unavailable"));
    }

    public List<View> list(final String ownerId, final boolean unreadOnly, final boolean attentionOnly) {
        if (ownerId != null) {
            PrivateArtifacts.identifier(ownerId);
        }
        final var state = journal.snapshot();
        final var latest = new LinkedHashMap<String, BestieJournal.Entry>();
        state.entries().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals(CONTENT))
                .forEach(e -> latest.put(e.entityId(), e));
        final var result = new ArrayList<View>();
        for (final var entry : latest.values()) {
            if (state.exclusions().contains(entry.digests().getFirst())) {
                continue; // never fall back to a previous content version after purge
            }
            final var stored = read(entry);
            if (unavailable(stored, state)) {
                continue;
            }
            long readThrough = 0;
            for (final var readEntry : state.entries()) {
                if (readEntry.operation() == BestieJournal.Operation.PUT
                        && readEntry.kind().equals(READ)
                        && readEntry.entityId().equals(entry.entityId())
                        && !state.exclusions().contains(readEntry.digests().getFirst())) {
                    final var marker = mapper.fromBytes(
                            Acknowledgment.class,
                            journal.readBlob(readEntry.digests().getFirst()));
                    if (marker.ownerId().equals(ownerId)) {
                        readThrough = Math.max(readThrough, marker.readThroughRevision());
                    }
                }
            }
            final var unread = readThrough < stored.revision();
            if ((!unreadOnly || unread) && (!attentionOnly || stored.content().needsAttention())) {
                // Credentials can become known after this content was committed. Do not disclose an
                // old summary merely because it passed the publication-time inventory.
                sanitizer.metadata(stored.content().summary(), 4096);
                result.add(new View(
                        entry.entityId(), stored.revision(), readThrough, unread, expiry(stored), stored.content()));
            }
        }
        return List.copyOf(result);
    }

    /** Observation-only counterpart to list(): no expiry fence, recovery, acknowledgment or cleanup. */
    public List<View> inspectList(final String ownerId, final boolean unreadOnly, final boolean attentionOnly) {
        if (ownerId != null) {
            PrivateArtifacts.identifier(ownerId);
        }
        return journal.inspect(view -> {
            final var state = view.snapshot();
            final var latest = new LinkedHashMap<String, BestieJournal.Entry>();
            state.entries().stream()
                    .filter(e -> e.operation() == BestieJournal.Operation.PUT
                            && e.kind().equals(CONTENT))
                    .forEach(e -> latest.put(e.entityId(), e));
            final var result = new ArrayList<View>();
            for (final var entry : latest.values()) {
                if (state.exclusions().contains(entry.digests().getFirst())) {
                    continue;
                }
                final var stored = mapper.fromBytes(
                        Stored.class, view.readBlob(entry.digests().getFirst()));
                final var now = clock.millis();
                final var fenced = state.entries().stream()
                        .filter(e -> e.operation() == BestieJournal.Operation.PUT
                                && e.kind().equals(EXPIRED)
                                && e.entityId().equals(stored.id())
                                && !state.exclusions().contains(e.digests().getFirst()))
                        .map(e -> mapper.fromBytes(
                                Expired.class, view.readBlob(e.digests().getFirst())))
                        .anyMatch(e -> e.revision() == stored.revision());
                if (fenced || now < stored.createdAt() || now >= expiry(stored)) {
                    continue;
                }
                long readThrough = 0;
                for (final var markerEntry : state.entries()) {
                    if (markerEntry.operation() == BestieJournal.Operation.PUT
                            && markerEntry.kind().equals(READ)
                            && markerEntry.entityId().equals(stored.id())
                            && !state.exclusions()
                                    .contains(markerEntry.digests().getFirst())) {
                        final var marker = mapper.fromBytes(
                                Acknowledgment.class,
                                view.readBlob(markerEntry.digests().getFirst()));
                        if (marker.ownerId().equals(ownerId)) {
                            readThrough = Math.max(readThrough, marker.readThroughRevision());
                        }
                    }
                }
                final var unread = readThrough < stored.revision();
                if ((!unreadOnly || unread)
                        && (!attentionOnly || stored.content().needsAttention())) {
                    sanitizer.metadata(stored.content().summary(), 4096);
                    result.add(new View(
                            stored.id(), stored.revision(), readThrough, unread, expiry(stored), stored.content()));
                }
            }
            return List.copyOf(result);
        });
    }

    /** Expired content is cleanup debt, not authority to release unknown runtime pins or safety holds. */
    public RetentionAccounting.OwnerPlan planRetention(final BestieJournal.Inspection inspection, final Instant asOf) {
        final var claims = new ArrayList<RetentionAccounting.Claim>();
        for (final var entry : inspection.snapshot().entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !entry.kind().equals(CONTENT)
                    || inspection
                            .snapshot()
                            .exclusions()
                            .contains(entry.digests().getFirst())) {
                continue;
            }
            final var stored = mapper.fromBytes(
                    Stored.class, inspection.readBlob(entry.digests().getFirst()));
            final var deadline = expiry(stored);
            final var due = asOf.toEpochMilli() >= deadline;
            claims.add(new RetentionAccounting.Claim(
                    entry.transactionId(),
                    RetentionAccounting.Disposition.PROTECTED,
                    due,
                    Instant.ofEpochMilli(deadline).toString(),
                    due ? "inbox-expired-owner-holds-unjoined" : "inbox-retained"));
        }
        return new RetentionAccounting.OwnerPlan(
                claims,
                Map.of(
                        "effectiveCeiling",
                        retention.get().toString(),
                        "holds",
                        "runtime-pin-and-safety-owner-join-required"));
    }

    /** Routine history retention respects runtime pins/safety holds; does not extend report retention. */
    public int retain(final Holds holds) {
        return retain(holds, 128);
    }

    /** Bound expired candidates, including held candidates whose expiry needs a durable fence. */
    public int retain(final Holds holds, final int maximumCandidates) {
        Objects.requireNonNull(holds);
        if (maximumCandidates < 1 || maximumCandidates > 128) {
            throw new JournalException("invalid-definition", "Inbox retention batch must contain 1 to 128 candidates");
        }
        int removed = 0;
        int candidates = 0;
        final var state = journal.snapshot();
        final var latest = new LinkedHashMap<String, BestieJournal.Entry>();
        state.entries().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals(CONTENT))
                .forEach(e -> latest.put(e.entityId(), e));
        final var after = retentionAfter.get();
        final var entries = latest.values().stream()
                .sorted(Comparator.comparingInt((BestieJournal.Entry entry) -> entry.sequence() > after ? 0 : 1)
                        .thenComparingLong(BestieJournal.Entry::sequence))
                .toList();
        for (final var entry : entries) {
            if (state.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var id = entry.entityId();
            final var stored = read(entry);
            if (clock.instant().toEpochMilli() < stored.createdAt() || !unavailable(stored, state)) {
                continue;
            }
            final var current = journal.snapshot();
            // Availability can persist an expiry fence. Never rebase deletion onto a concurrently
            // published content revision, or a hold acquired after this owner observation.
            if (entry.equals(latest(current, id)) && !holds.pinned(id) && !holds.unresolvedSafety(id)) {
                purge(PrivateArtifacts.transactionKey("inbox-expire", id), current.revision(), id);
                removed++;
            }
            retentionAfter.set(entry.sequence());
            if (++candidates == maximumCandidates) {
                break;
            }
        }
        return removed;
    }

    /** Metadata-only roots for this exact inbox identity, including unavailable revisions. Not purge authority. */
    public List<BestieJournal.Entry> previewPurge(final long expectedRevision, final String id) {
        PrivateArtifacts.identifier(id);
        final var state = journal.snapshot();
        if (state.revision() != expectedRevision) {
            throw new JournalException("stale-revision", "Inbox privacy inventory changed");
        }
        return state.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && (e.kind().equals(CONTENT) || e.kind().equals(READ))
                        && e.entityId().equals(id))
                .toList();
    }

    /** Explicit privacy purge overrides all content holds. Independent coordinator safety receipts remain. */
    public void purge(final String transactionId, final long expectedRevision, final String id) {
        PrivateArtifacts.identifier(id);
        final var state = journal.snapshot();
        final var digests = state.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && (e.kind().equals(CONTENT) || e.kind().equals(READ))
                        && e.entityId().equals(id))
                .flatMap(e -> e.digests().stream())
                .collect(Collectors.toSet());
        if (!digests.isEmpty()) {
            journal.purge(transactionId, expectedRevision, digests);
        }
    }

    private BestieJournal.Entry latest(final BestieJournal.Snapshot state, final String id) {
        final var entry = state.entries().reversed().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(CONTENT)
                        && e.entityId().equals(id))
                .findFirst()
                .orElse(null);
        return entry != null && !state.exclusions().contains(entry.digests().getFirst()) ? entry : null;
    }

    private Stored read(final BestieJournal.Entry entry) {
        return mapper.fromBytes(Stored.class, journal.readBlob(entry.digests().getFirst()));
    }

    private boolean unavailable(final Stored stored, final BestieJournal.Snapshot observed) {
        if (expired(stored, observed)) {
            return true;
        }
        final var now = clock.instant().toEpochMilli();
        if (now >= expiry(stored)) {
            final var state = journal.snapshot();
            if (!expired(stored, state)) {
                // No text or acknowledgment is copied into this permanent, revision-specific fence.
                // A competing writer can make the CAS fail; callers must not expose expired content then.
                journal.commit(
                        PrivateArtifacts.transactionKey("inbox-expired-" + stored.revision(), stored.id()),
                        state.revision(),
                        EXPIRED,
                        stored.id(),
                        mapper.toBytes(new Expired(stored.id(), stored.revision())));
            }
            return true;
        }
        return now < stored.createdAt();
    }

    /** Time-based availability hint only; never use it in place of an expiry fence check. */
    public Instant expiryHint(final Stored stored) {
        return Instant.ofEpochMilli(expiry(stored));
    }

    private long expiry(final Stored stored) {
        final var maximum = new RetentionRules(retention.get()).effectiveAge(null);
        return Math.min(stored.expiresAt(), Math.addExact(stored.createdAt(), maximum.toMillis()));
    }

    private boolean expired(final Stored stored, final BestieJournal.Snapshot state) {
        return state.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(EXPIRED)
                        && entry.entityId().equals(stored.id())
                        && !state.exclusions().contains(entry.digests().getFirst()))
                .map(entry -> mapper.fromBytes(
                        Expired.class, journal.readBlob(entry.digests().getFirst())))
                .anyMatch(fence -> fence.revision() == stored.revision());
    }

    @JsonModel
    public record Expired(String id, long revision) {}

    public interface Holds {
        boolean pinned(String inboxId);

        boolean unresolvedSafety(String inboxId);
    }

    @JsonModel
    public record Content(
            String runId,
            String summary,
            String outcome,
            boolean needsAttention,
            List<String> reportIds,
            List<String> diagnosticIds,
            TaskFailure failure) {
        public Content(
                final String runId,
                final String summary,
                final String outcome,
                final boolean needsAttention,
                final List<String> reportIds,
                final List<String> diagnosticIds) {
            this(runId, summary, outcome, needsAttention, reportIds, diagnosticIds, null);
        }

        public Content {
            reportIds = List.copyOf(reportIds);
            diagnosticIds = List.copyOf(diagnosticIds);
        }
    }

    @JsonModel
    public record Stored(String id, long revision, long createdAt, long expiresAt, Content content) {}

    @JsonModel
    public record Acknowledgment(String inboxId, String ownerId, long readThroughRevision) {}

    @JsonModel
    public record View(
            String id,
            long contentRevision,
            long readThroughRevision,
            boolean unread,
            long expiresAt,
            Content content) {}
}
