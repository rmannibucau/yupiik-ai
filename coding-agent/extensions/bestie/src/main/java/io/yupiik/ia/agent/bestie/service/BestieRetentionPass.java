/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.io.IOException;
import java.time.Instant;

/** Advisory coverage of one rotation over an unchanged candidate set, never a retention authority. */
final class BestieRetentionPass {
    private int remaining = Integer.MAX_VALUE;
    private boolean retry;
    private Instant expiry = Instant.MAX;

    void reset() {
        remaining = Integer.MAX_VALUE;
        retry = false;
        expiry = Instant.MAX;
    }

    boolean pending() {
        return remaining > 0;
    }

    int limit(final int maximum) {
        return Math.min(remaining, maximum);
    }

    void visited(final int examined, final int candidates) {
        remaining = Math.max(0, Math.min(remaining, candidates) - examined);
        if (remaining == 0 && retry) {
            // Finish rotating before revisiting attempted but unfinished work.
            remaining = Integer.MAX_VALUE;
            retry = false;
        }
    }

    void retry() {
        retry = true;
    }

    void retryOnFailure(final Exception failure) {
        if (failure instanceof IOException
                || failure.getCause() instanceof IOException
                || failure instanceof JournalException journal && "stale-revision".equals(journal.code())) {
            retry();
        }
    }

    void wakeBy(final Instant deadline) {
        if (deadline.isBefore(expiry)) {
            expiry = deadline;
        }
    }

    Instant expiry() {
        return expiry;
    }
}
