/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/** Pure routine-retention eligibility, not a deletion authority or privacy-purge implementation. */
public final class RetentionRules {
    public static final Duration DEFAULT_MAX_AGE = Duration.ofDays(7);
    public static final int DEFAULT_MAX_SNAPSHOTS_INSPECTED_PER_RUN_PER_CYCLE = 8;
    public static final Duration TERMINAL_REPLAY_AGE = Duration.ofDays(30);
    private final Duration maxAge;
    private final int maxSnapshotsInspectedPerRunPerCycle;

    public RetentionRules(final Duration maxAge) {
        this(maxAge, DEFAULT_MAX_SNAPSHOTS_INSPECTED_PER_RUN_PER_CYCLE);
    }

    public RetentionRules(final Duration maxAge, final int maxSnapshotsInspectedPerRunPerCycle) {
        this.maxAge = positive(maxAge);
        this.maxSnapshotsInspectedPerRunPerCycle =
                validateMaxSnapshotsInspectedPerRunPerCycle(maxSnapshotsInspectedPerRunPerCycle);
    }

    public static int validateMaxSnapshotsInspectedPerRunPerCycle(final int value) {
        if (value < 1 || value > 64) {
            throw new IllegalArgumentException(
                    "retention.maxSnapshotsInspectedPerRunPerCycle must be between 1 and 64");
        }
        return value;
    }

    public int maxSnapshotsInspectedPerRunPerCycle() {
        return maxSnapshotsInspectedPerRunPerCycle;
    }

    public static RetentionRules defaults() {
        return new RetentionRules(DEFAULT_MAX_AGE);
    }

    /** A task/resource may only shorten the global owner-selected ceiling. */
    public Duration effectiveAge(final Duration resourceAge) {
        if (resourceAge == null) {
            return maxAge;
        }
        positive(resourceAge);
        if (resourceAge.compareTo(maxAge) > 0) {
            throw new BestieJournal.JournalException(
                    "invalid-definition", "Resource retention cannot extend the global ceiling");
        }
        return resourceAge;
    }

    public Decision evaluate(
            final Category category,
            final Instant createdAt,
            final Duration resourceAge,
            final Instant now,
            final boolean pinned,
            final boolean unresolvedSafety) {
        Objects.requireNonNull(category);
        Objects.requireNonNull(createdAt);
        Objects.requireNonNull(now);
        final var age = effectiveAge(resourceAge);
        final Instant expiry;
        try {
            expiry = createdAt.plus(age);
        } catch (final DateTimeException | ArithmeticException exception) {
            throw new BestieJournal.JournalException(
                    "invalid-definition", "Retention expiry is outside supported time bounds", exception);
        }
        if (category != Category.ROUTINE_HISTORY && category != Category.REPORT) {
            return new Decision(
                    false,
                    null,
                    switch (category) {
                        case ACTIVE_KNOWLEDGE -> "active-knowledge";
                        case APPROVED_SETUP -> "approved-setup";
                        case REUSABLE_WORKSPACE -> "owner-managed-workspace";
                        case IMPORTED_SOURCE -> "read-only-import";
                        case SAFETY_RECEIPT -> "protected-safety";
                        default -> throw new IllegalStateException("Unhandled retention category");
                    });
        }
        // Report bytes are never kept beyond expiry to substitute for independent safety receipts.
        if (category == Category.ROUTINE_HISTORY && (pinned || unresolvedSafety)) {
            return new Decision(false, expiry.toString(), pinned ? "pinned" : "unresolved-safety");
        }
        return new Decision(!now.isBefore(expiry), expiry.toString(), now.isBefore(expiry) ? "retained" : "expired");
    }

    private Duration positive(final Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new BestieJournal.JournalException("invalid-definition", "Retention requires a positive duration");
        }
        return duration;
    }

    public enum Category {
        ROUTINE_HISTORY,
        REPORT,
        ACTIVE_KNOWLEDGE,
        APPROVED_SETUP,
        REUSABLE_WORKSPACE,
        IMPORTED_SOURCE,
        SAFETY_RECEIPT
    }

    @JsonModel
    public record Decision(boolean eligible, String expiresAt, String reason) {}
}
