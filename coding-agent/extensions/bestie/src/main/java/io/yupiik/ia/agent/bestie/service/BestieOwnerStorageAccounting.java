/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Inventory;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Quality;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Storage;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Fresh owner decisions joined to a separately timestamped one-minute physical inventory cache.
 * Physical totals are never presumed disposable. Committed payloads are deduplicated under state;
 * report projections and controlled session file deltas are additional, separate physical copies.
 */
public final class BestieOwnerStorageAccounting implements Supplier<Inventory> {
    private static final Set<String> SAFETY = Set.of(
            "coordinator-retention-lineage",
            "coordinator-safety",
            "run-retention",
            "run-budget",
            "run-budget-daily",
            "run-budget-money",
            "service-state",
            "service-worker",
            "service-worker-closure",
            "service-worker-process",
            "service-worker-proof",
            "foreground-closure",
            "foreground-transcript-owner",
            "foreground-transcript-time",
            "task-transcript-owner",
            "task-transcript-time",
            "child-transcript-owner",
            "child-transcript-closed",
            "learning-source-expired",
            "learning-source-revocation",
            "knowledge-pin",
            "knowledge-tombstone");
    private final BestieStorageAccounting physical;
    private final Clock clock;
    private final BestieJournal journal;
    private final BestieRunRetention runs;
    private final ReportService reports;
    private final InboxService inbox;
    private final BestieSessionAccounting sessions;
    private final Supplier<Policy> policy;
    private final ReentrantLock cacheLock = new ReentrantLock();
    private Inventory cachedPhysical;
    private Instant physicalAt;

    public BestieOwnerStorageAccounting(
            final Path home,
            final Clock clock,
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieRunRetention runs,
            final ReportService reports,
            final FileSessionStore store,
            final InboxService inbox,
            final Supplier<Policy> policy) {
        physical = new BestieStorageAccounting(home, clock);
        this.clock = Objects.requireNonNull(clock);
        this.journal = Objects.requireNonNull(journal);
        this.runs = Objects.requireNonNull(runs);
        this.reports = Objects.requireNonNull(reports);
        this.inbox = Objects.requireNonNull(inbox);
        sessions = new BestieSessionAccounting(store, mapper);
        this.policy = Objects.requireNonNull(policy);
    }

    public record Policy(String configurationRevision, Duration maximum, Map<String, String> categoryCeilings) {
        public Policy {
            categoryCeilings = Map.copyOf(categoryCeilings);
            new RetentionRules(maximum);
        }
    }

    public record Snapshot(Inventory inventory, Map<String, Object> metadata) {
        public Snapshot {
            metadata = Map.copyOf(metadata);
        }
    }

    @Override
    public Inventory get() {
        return snapshot().inventory();
    }

    /** Safe additional Activity metadata callback; no blob text, filesystem paths or failure diagnostics. */
    public Map<String, Object> metadata() {
        return snapshot().metadata();
    }

    public Snapshot snapshot() {
        final var asOf = clock.instant();
        final var measured = physical(asOf);
        final var metadata = new LinkedHashMap<String, Object>();
        metadata.put("asOf", asOf.toString());
        metadata.put("status", "partial");
        metadata.put(
                "classificationBasis",
                "current-owner-policy-and-committed-creation-expiry; no-age-based-process-or-privacy-claims");
        metadata.put(
                "byteBasis",
                "file-length-not-allocated-blocks; committed-blob-payloads-deduplicated-by-digest-under-state;"
                        + " projections-and-transcripts-separate");
        metadata.put(
                "bounds",
                Map.of(
                        "journalEntries",
                        10000,
                        "decodedBlobs",
                        1000,
                        "decodedBlobBytes",
                        32 * 1024 * 1024,
                        "sessionCandidates",
                        128,
                        "sessionDirectoryEntries",
                        1000,
                        "sessionDecodedBytes",
                        32 * 1024 * 1024,
                        "physicalCacheSeconds",
                        60));
        try {
            final var configured = policy.get();
            final var rules = new RetentionRules(configured.maximum());
            metadata.put("configurationRevision", configured.configurationRevision());
            metadata.put("categoryCeilings", configured.categoryCeilings());
            final var ceilingReasons = new LinkedHashMap<String, String>();
            configured
                    .categoryCeilings()
                    .forEach((category, age) -> ceilingReasons.put(
                            category,
                            Duration.parse(age).compareTo(configured.maximum()) < 0
                                    ? "owner-configured-shorter-category-ceiling"
                                    : "global-owner-ceiling"));
            ceilingReasons.put(
                    "knowledge",
                    "active-knowledge-and-pins-are-explicit-exceptions; opaque-history-not-assumed-active");
            ceilingReasons.put("workspaces", "owner-managed-reusable-workspace-exception");
            ceilingReasons.put(
                    "state", "independent-safety-accounting-and-exclusions-are-protected; mixed-opaque-content-held");
            metadata.put("categoryReasons", ceilingReasons);
            metadata.put(
                    "ceilingStatus",
                    "configured-ceilings-not-runtime-reload-acknowledgments;"
                            + " stored-admission-and-source-deadlines-can-only-shorten");
            final var owner = journal.inspect(view -> {
                final var claims = new ArrayList<RetentionAccounting.Claim>();
                for (final var entry : view.snapshot().entries()) {
                    if (entry.operation() == BestieJournal.Operation.PUT
                            && SAFETY.contains(entry.kind())
                            && !view.snapshot()
                                    .exclusions()
                                    .contains(entry.digests().getFirst())) {
                        claims.add(new RetentionAccounting.Claim(
                                entry.transactionId(),
                                RetentionAccounting.Disposition.PROTECTED,
                                false,
                                null,
                                "protected-safety-authority"));
                    }
                }
                final var ownerQuality = new LinkedHashMap<String, Object>();
                try {
                    claims.addAll(runs.planRetention(view, rules, asOf));
                    ownerQuality.put("runs", "owner-qualified; legacy-or-opaque-isolation-held");
                } catch (final RuntimeException held) {
                    ownerQuality.put("runs", "reconciliation-or-capacity-held");
                }
                final var reportPlan = reports.planRetention(view, asOf);
                claims.addAll(reportPlan.claims());
                final var inboxPlan = inbox.planRetention(view, asOf);
                claims.addAll(inboxPlan.claims());
                ownerQuality.put("inbox", inboxPlan.metadata());
                ownerQuality.put(
                        "effectiveOwnerCeilings",
                        Map.of(
                                "runs",
                                configured.maximum().compareTo(RetentionRules.DEFAULT_MAX_AGE) > 0
                                        ? RetentionRules.DEFAULT_MAX_AGE.toString()
                                        : configured.maximum().toString(),
                                "sessions",
                                configured.maximum().toString(),
                                "backups",
                                configured.maximum().toString(),
                                "reports",
                                reportPlan.metadata().get("effectiveCeiling"),
                                "inbox",
                                inboxPlan.metadata().get("effectiveCeiling")));
                ownerQuality.put(
                        "effectiveOwnerCeilingReason",
                        "actual-owner-rules; earlier-admitted-expiry-and-source-policy-win;"
                                + " unjoined-categories-remain-configured-only");
                ownerQuality.put("reports", reportPlan.metadata());
                Map<String, Object> sessionPlan;
                try {
                    sessionPlan = sessions.plan(view, rules, asOf);
                } catch (final RuntimeException held) {
                    sessionPlan = Map.of("status", "reconciliation-or-capacity-held");
                }
                ownerQuality.put("sessions", sessionPlan);
                final var plan = journal.planRetention(view, rules, asOf, claims);
                ownerQuality.put(
                        "journal",
                        Map.of(
                                "revision",
                                plan.revision(),
                                "reclaimableBytes",
                                plan.reclaimableBytes(),
                                "protectedBytes",
                                plan.protectedBytes(),
                                "unknownBytes",
                                plan.unknownBytes(),
                                "pendingCleanupBytes",
                                plan.pendingCleanupBytes(),
                                "pendingCleanupBlobs",
                                plan.pendingCleanupBlobs(),
                                "pendingPurgeIntents",
                                plan.pendingPurgeIntents(),
                                "reasonBytes",
                                plan.reasons()));
                final var inventory = new ArrayList<Storage>();
                for (final var row : measured.storage()) {
                    final Long reclaimable;
                    final Long protectedBytes;
                    switch (row.category()) {
                        case "state" -> {
                            reclaimable = plan.reclaimableBytes();
                            protectedBytes = plan.protectedBytes();
                        }
                        case "reports" -> {
                            reclaimable =
                                    ((Number) reportPlan.metadata().get("reclaimableProjectionBytes")).longValue();
                            protectedBytes =
                                    ((Number) reportPlan.metadata().get("protectedProjectionBytes")).longValue();
                        }
                        case "sessions" -> {
                            reclaimable =
                                    sessionPlan.get("reclaimableBytes") instanceof Number n ? n.longValue() : null;
                            protectedBytes =
                                    null; // Projected rewrite output is not current protected physical content.
                        }
                        default -> {
                            reclaimable = null;
                            protectedBytes = null;
                        }
                    }
                    // Classification is fresh; physical observation has its own original cache timestamp below.
                    inventory.add(new Storage(
                            row.category(),
                            row.sampledAt(),
                            Quality.PARTIAL,
                            row.observedBytes(),
                            row.observedFiles(),
                            reclaimable,
                            protectedBytes));
                }
                return new Snapshot(new Inventory(inventory), ownerQuality);
            });
            metadata.putAll(owner.metadata());
            metadata.put(
                    "physicalAsOf",
                    measured.storage().stream()
                            .map(s -> Map.of(
                                    "category",
                                    s.category(),
                                    "asOf",
                                    s.sampledAt(),
                                    "quality",
                                    s.quality().name()))
                            .toList());
            metadata.put("workspaceReason", "owner-managed-reusable-workspace; never-routine-age-reclaimed");
            if (!configured.equals(policy.get())) {
                metadata.put("status", "stale-policy-revision");
                return new Snapshot(measured, metadata);
            }
            final var revisionAfterRead =
                    journal.inspect(view -> view.snapshot().revision());
            metadata.put("revisionAfterRead", revisionAfterRead);
            if (((Number) ((Map<?, ?>) owner.metadata().get("journal")).get("revision")).longValue()
                    != revisionAfterRead) {
                metadata.put("status", "stale-journal-revision");
                return new Snapshot(measured, metadata);
            }
            return new Snapshot(owner.inventory(), metadata);
        } catch (final RuntimeException held) {
            metadata.put("status", "owner-accounting-unavailable-or-capacity-held");
            return new Snapshot(measured, metadata);
        }
    }

    private Inventory physical(final Instant now) {
        cacheLock.lock();
        try {
            if (cachedPhysical == null || now.isBefore(physicalAt) || !now.isBefore(physicalAt.plusSeconds(60))) {
                cachedPhysical = physical.get();
                physicalAt = now;
            }
            return cachedPhysical;
        } finally {
            cacheLock.unlock();
        }
    }
}
