/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;

/** A bounded representation-only pass, invoked with the owning service gate held. */
final class BestieTranscriptCompression {
    private final FileSessionStore store;
    private final LearningSources sources;
    private final Collection<LearningSources.Registration> registrations;
    private final Clock clock;
    private int remaining = 8;

    BestieTranscriptCompression(
            final FileSessionStore store,
            final LearningSources sources,
            final Collection<LearningSources.Registration> registrations,
            final Clock clock) {
        this.store = store;
        this.sources = sources;
        this.registrations = registrations;
        this.clock = clock;
    }

    boolean hasAllowance() {
        return remaining > 0;
    }

    void compress(final Map<String, BestieOwnedSessionPurge.Ownership> group, final Instant deadline)
            throws IOException {
        for (final var member : group.entrySet()) {
            final var now = clock.instant();
            if (!hasAllowance() || !now.isBefore(deadline)) {
                return;
            }
            final var id = member.getKey();
            if (!Files.exists(store.sessionDir(id).resolve(id + ".jsonl"), LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            final var sourceId = member.getValue().sourceId();
            if (sources.expired(sourceId)
                    || registrations.stream()
                            .noneMatch(r -> r.id().equals(sourceId)
                                    && now.isBefore(r.policy().retainUntil()))) {
                continue;
            }
            remaining--; // Charge attempted writes, including interruptions.
            store.compressClosedSession(id, member.getValue().directoryKey());
        }
    }
}
