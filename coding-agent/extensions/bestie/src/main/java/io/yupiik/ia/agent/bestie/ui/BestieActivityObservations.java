/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.service.BestieStorageAccounting;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Model-free observations, not an admission, retention or process-liveness authority. */
public final class BestieActivityObservations {
    private static final int MAX_ENTRIES = 1000;
    private static final List<String> CATEGORIES = List.of(
            "sessions",
            "knowledge",
            "proposals",
            "state",
            "artifacts",
            "reports",
            "inbox",
            "diagnostics",
            "workspaces",
            "scratch");
    private final Supplier<BestieJournal.Snapshot> journal;
    private final InboxService inbox;
    private final Clock clock;
    private final Supplier<BestieActivity.Work> work;
    private final Supplier<Inventory> inventory;
    private final BestieStorageAccounting physicalStorage;
    private final Supplier<Retention> retention;
    private final Path home;
    private final ReentrantLock accountingLock = new ReentrantLock();
    private Inventory cachedPhysical;
    private Instant physicalSampledAt;
    private Long availableStorageBytes;
    private volatile Supplier<Map<String, Object>> owners = () -> Map.of("status", "unknown-owner-not-connected");
    private volatile Supplier<Map<String, Object>> budgets = () -> Map.of("status", "unknown-not-connected");
    private volatile Supplier<BestieJournal.StorageUsage> journalUsage;

    /** Existing bounded, non-repairing accounting projection, not a learner or scheduler activation. */
    public BestieActivityObservations observeBudgets(final Supplier<Map<String, Object>> source) {
        budgets = Objects.requireNonNull(source);
        return this;
    }

    /** Distribution wiring to already-created owner observations. Never resolves or activates an owner. */
    public BestieActivityObservations observeOwners(final Supplier<Map<String, Object>> source) {
        owners = Objects.requireNonNull(source);
        return this;
    }

    /** Journal capacity is separate from the bounded physical-home inventory. */
    public BestieActivityObservations observeJournalStorage(final Supplier<BestieJournal.StorageUsage> source) {
        journalUsage = Objects.requireNonNull(source);
        return this;
    }

    /** Compatibility for explicitly supplied observations without an authorized physical inventory root. */
    public BestieActivityObservations(
            final Supplier<BestieJournal.Snapshot> journal,
            final InboxService inbox,
            final Clock clock,
            final Supplier<BestieActivity.Work> work,
            final Supplier<Inventory> inventory,
            final Supplier<Retention> retention) {
        this(null, journal, inbox, clock, work, inventory, retention);
    }

    /** Suppliers must return bounded, safe, already-accounted DTOs, never poll processes,
     * call providers or activate services. Missing categories use bounded physical home accounting;
     * supplied observations retain their original quality and as-of time.
     */
    public BestieActivityObservations(
            final Path home,
            final Supplier<BestieJournal.Snapshot> journal,
            final InboxService inbox,
            final Clock clock,
            final Supplier<BestieActivity.Work> work,
            final Supplier<Inventory> inventory,
            final Supplier<Retention> retention) {
        this.journal = Objects.requireNonNull(journal);
        this.inbox = Objects.requireNonNull(inbox);
        this.clock = Objects.requireNonNull(clock);
        this.work = Objects.requireNonNull(work);
        this.inventory = Objects.requireNonNull(inventory);
        this.physicalStorage = home == null ? null : new BestieStorageAccounting(home, clock);
        this.retention = Objects.requireNonNull(retention);
        this.home = home == null ? null : home.toAbsolutePath().normalize();
    }

    public enum Quality {
        MEASURED,
        ESTIMATED,
        PARTIAL,
        STALE,
        UNKNOWN,
        UNAVAILABLE
    }

    /** Physical accounting only. Null is unknown; counts/bytes are not inferred from journal references.
     * Reclaimable/protected figures must come from the owning retention service, not a UI age heuristic.
     */
    public record Storage(
            String category,
            String sampledAt,
            Quality quality,
            Long observedBytes,
            Long observedFiles,
            Long reclaimableBytes,
            Long protectedBytes) {
        public Storage {
            if (!CATEGORIES.contains(category)) {
                throw new IllegalArgumentException("Unknown storage category");
            }
            Objects.requireNonNull(quality);
            if (sampledAt != null) {
                Instant.parse(sampledAt);
            }
            for (final var value : new Long[] {observedBytes, observedFiles, reclaimableBytes, protectedBytes}) {
                if (value != null && value < 0) {
                    throw new IllegalArgumentException("Negative storage observation");
                }
            }
            if (quality != Quality.UNKNOWN && quality != Quality.UNAVAILABLE && sampledAt == null) {
                throw new IllegalArgumentException("Accounting as-of time required");
            }
            if ((quality == Quality.UNKNOWN || quality == Quality.UNAVAILABLE)
                    && (observedBytes != null
                            || observedFiles != null
                            || reclaimableBytes != null
                            || protectedBytes != null)) {
                throw new IllegalArgumentException("Unknown accounting must not claim values");
            }
        }
    }

    /** At most one observation per fixed category. Missing categories remain unknown. */
    public record Inventory(List<Storage> storage) {
        public Inventory {
            storage = List.copyOf(storage);
            if (storage.size() > CATEGORIES.size()
                    || storage.stream().map(Storage::category).distinct().count() != storage.size()) {
                throw new IllegalArgumentException("Bounded unique storage categories required");
            }
        }

        public static Inventory unknown() {
            return new Inventory(List.of());
        }
    }

    /** Effective configured routine-history ceiling, not proof that a running owner has reloaded it. */
    public record Retention(String configurationRevision, String maxAge, String refreshInterval) {}

    public Map<String, Object> snapshot(final BestieManagement.Owner owner) {
        final var result = new LinkedHashMap<String, Object>();
        result.put("sampledAt", clock.instant().toString());
        try {
            result.put("budgets", budgets.get());
        } catch (final RuntimeException unavailable) {
            result.put("budgets", unknown("unavailable"));
        }
        try {
            result.put("owners", owners.get());
        } catch (final RuntimeException unavailable) {
            result.put("owners", unknown("unavailable"));
        }
        try {
            final var observed = Objects.requireNonNull(work.get());
            final var fields = new LinkedHashMap<String, Object>();
            fields.put("status", observed.status());
            fields.put("sampledAt", observed.sampledAt());
            fields.put("active", observed.active());
            fields.put("queued", observed.queued());
            fields.put("waiting", observed.waiting());
            fields.put("blocked", observed.blocked());
            fields.put("uncertain", observed.uncertain());
            result.put("work", fields);
        } catch (final RuntimeException unavailable) {
            result.put("work", unknown("unavailable"));
        }
        try {
            final var state = Objects.requireNonNull(journal.get());
            result.put("committedRevision", state.revision());
            // Do not decode blobs or call ReportService.list(): that API can fence expiry and delete content.
            final var bounded = state.entries().size() > MAX_ENTRIES;
            result.put(
                    "journal",
                    Map.of(
                            "status", bounded ? "bounded" : "last-recorded",
                            "countsScope", bounded ? "first-1000-entries" : "all-committed-entries",
                            "committedEntries", state.entries().size(),
                            "observedEntries",
                                    Math.min(MAX_ENTRIES, state.entries().size()),
                            "nonExcludedBlobReferences",
                                    state.entries().stream()
                                            .limit(MAX_ENTRIES)
                                            .filter(entry -> entry.operation() == BestieJournal.Operation.PUT)
                                            .flatMap(entry -> entry.digests().stream())
                                            .filter(digest ->
                                                    !state.exclusions().contains(digest))
                                            .distinct()
                                            .count(),
                            "excludedBlobs", state.exclusions().size(),
                            "reportPublicationRecords",
                                    state.entries().stream()
                                            .limit(MAX_ENTRIES)
                                            .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                                                    && entry.kind().equals("report"))
                                            .count()));
            if (bounded) {
                result.put("inbox", unknown("bounded"));
            } else {
                try {
                    final var items = inbox.inspectList(owner.id(), false, false);
                    result.put(
                            "inbox",
                            Map.of(
                                    "status",
                                    "observed",
                                    "visibleItems",
                                    items.size(),
                                    "unread",
                                    items.stream()
                                            .filter(InboxService.View::unread)
                                            .count(),
                                    "attention",
                                    items.stream()
                                            .filter(item -> item.content().needsAttention())
                                            .count()));
                } catch (final RuntimeException unavailable) {
                    result.put("inbox", unknown("unavailable"));
                }
            }
            result.put(
                    "revisionAfterRead", Objects.requireNonNull(journal.get()).revision());
        } catch (final RuntimeException unavailable) {
            result.put("committedRevision", null);
            result.put("journal", unknown("unavailable"));
            result.put("inbox", unknown("unavailable"));
        }
        try {
            final var policy = Objects.requireNonNull(retention.get());
            final var fields = new LinkedHashMap<String, Object>();
            fields.put("status", "configured-not-runtime-acknowledged");
            fields.put("configurationRevision", policy.configurationRevision());
            fields.put("maxAge", policy.maxAge());
            result.put("retention", fields);
            result.put(
                    "refreshIntervalMillis",
                    Duration.parse(policy.refreshInterval()).toMillis());
        } catch (final RuntimeException unavailable) {
            result.put("retention", unknown("unavailable"));
        }
        Inventory accounting;
        try {
            accounting = Objects.requireNonNull(inventory.get());
        } catch (final RuntimeException unavailable) {
            accounting = new Inventory(CATEGORIES.stream()
                    .map(category -> new Storage(category, null, Quality.UNAVAILABLE, null, null, null, null))
                    .toList());
        }
        final var supplied = accounting;
        final var physical = physicalInventory();
        result.put(
                "storage",
                CATEGORIES.stream()
                        .map(category -> {
                            final var item = supplied.storage().stream()
                                    .filter(value -> value.category().equals(category))
                                    .findFirst()
                                    .orElseGet(() -> physical.storage().stream()
                                            .filter(value -> value.category().equals(category))
                                            .findFirst()
                                            .orElseGet(() -> new Storage(
                                                    category, null, Quality.UNKNOWN, null, null, null, null)));
                            final var fields = new LinkedHashMap<String, Object>();
                            fields.put("category", category);
                            fields.put("sampledAt", item.sampledAt());
                            fields.put("status", item.quality().name().toLowerCase(Locale.ROOT));
                            fields.put("observedBytes", item.observedBytes());
                            fields.put("observedFiles", item.observedFiles());
                            fields.put("reclaimableBytes", item.reclaimableBytes());
                            fields.put("protectedBytes", item.protectedBytes());
                            return fields;
                        })
                        .toList());
        result.put("storageStatus", "partial");
        result.put("storageScope", "physical-home-paths; shared-journal-content-counted-once-under-state");
        result.put("journalStorage", journalStorage());
        accountingLock.lock();
        try {
            result.put("availableStorageBytes", availableStorageBytes);
            result.put(
                    "availableStorageSampledAt", availableStorageBytes == null ? null : physicalSampledAt.toString());
        } finally {
            accountingLock.unlock();
        }
        return result;
    }

    private Map<String, Object> journalStorage() {
        final var source = journalUsage;
        if (source == null) {
            return unknown("unknown-not-connected");
        }
        try {
            final var usage = source.get();
            return Map.of(
                    "status", "measured",
                    "sampledAt", clock.instant().toString(),
                    "usedBytes", usage.usedBytes(),
                    "limitBytes", usage.limitBytes(),
                    "reservedBytes", usage.reservedBytes(),
                    "reclaimableBytes", usage.reclaimableBytes(),
                    "reclaimableScope", "lower-bound");
        } catch (final RuntimeException unavailable) {
            return unknown("unavailable");
        }
    }

    /** Observation cache only: never cache journal, ownership, policy or cleanup authority.
     * Keep the original category timestamps; refreshing a screen is not a new storage measurement.
     */
    private Inventory physicalInventory() {
        if (physicalStorage == null) {
            return Inventory.unknown();
        }
        accountingLock.lock();
        try {
            final var now = clock.instant();
            if (cachedPhysical == null
                    || now.isBefore(physicalSampledAt)
                    || !now.isBefore(physicalSampledAt.plusSeconds(60))) {
                cachedPhysical = physicalStorage.get();
                physicalSampledAt = now;
                availableStorageBytes = null;
                try {
                    if (home.equals(home.toRealPath()) && Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)) {
                        availableStorageBytes = Files.getFileStore(home).getUsableSpace();
                    }
                } catch (final IOException | SecurityException unavailable) {
                    // Capacity is an observation, not a reason to probe, create a home or claim zero.
                }
            }
            return cachedPhysical;
        } finally {
            accountingLock.unlock();
        }
    }

    private Map<String, Object> unknown(final String status) {
        final var fields = new LinkedHashMap<String, Object>();
        fields.put("status", status);
        fields.put("sampledAt", null);
        return fields;
    }
}
