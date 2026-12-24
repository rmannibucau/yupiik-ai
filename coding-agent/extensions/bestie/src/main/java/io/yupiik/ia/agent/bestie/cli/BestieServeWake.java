/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Fixed-cost daemon wake hints, never a storage or admission check. */
final class BestieServeWake {
    private static final long RECHECK_NANOS = Duration.ofMinutes(1).toNanos();
    private final List<Path> paths;
    private final Supplier<BestieJournal.Snapshot> journal;
    private BestieJournal.Snapshot validated;
    private List<Stamp> observed;
    private Instant lastWall;
    private Instant due;
    private long checkedAt;
    private boolean retry;

    BestieServeWake(final List<Path> paths) {
        this(paths, null);
    }

    // The classified journal file and blob directory occupy the last two slots.
    BestieServeWake(final List<Path> paths, final Supplier<BestieJournal.Snapshot> journal) {
        this.paths = List.copyOf(paths);
        this.journal = journal;
    }

    void poll(final Instant now, final long monotonic, final Supplier<Instant> tick) {
        poll(now, monotonic, (changed, fallback) -> tick.get());
    }

    @FunctionalInterface
    interface Tick {
        Instant run(boolean changed, boolean fallback);
    }

    void poll(final Instant now, final long monotonic, final Tick tick) {
        poll(now, monotonic, false, tick);
    }

    void poll(final Instant now, final long monotonic, final boolean localWake, final Tick tick) {
        try {
            pollOnce(now, monotonic, localWake, tick);
            retry = false;
        } catch (final BestieJournal.JournalException failure) {
            if (!"stale-revision".equals(failure.code()) && !"not-ready".equals(failure.code())) {
                throw failure;
            }
            // Return to the serve wait, then re-enter through normal recovery. Never retry an
            // individual write or trust a wake hint from the interrupted iteration.
            retry = true;
            validated = null;
        }
    }

    private void pollOnce(final Instant now, final long monotonic, final boolean localWake, final Tick tick) {
        final var current = probe();
        final var previousWall = lastWall;
        lastWall = now;
        final var changed = current.isEmpty() || !current.get().equals(observed);
        final var refresh = retry || due == null || now.isBefore(previousWall);
        final var required = localWake || refresh || !now.isBefore(due);
        final var fallback = monotonic - checkedAt >= RECHECK_NANOS;
        if (changed || required || fallback) {
            final var before = validated;
            if (journal != null && changed && !Instant.MIN.equals(due)) {
                // Recovery is still mandatory on a change; coalescing only avoids unrelated controller work.
                validated = journal.get();
            } else if (changed) {
                // Active work already requires a full controller tick.
                validated = null;
            }
            final var diagnosticsOnly = changed
                    && before != null
                    && current.isPresent()
                    && sameJournalGrowth(current.get())
                    && validated != null
                    && BestieJournal.onlyAppendedKinds(
                            before, validated, Set.of("diagnostic", DiagnosticService.RUN_DIAGNOSTIC_SOURCE))
                    && current.equals(probe());
            // Remember only the pre-tick hint: a concurrent append or a commit made by the tick
            // must still be observable on the next probe, even if it followed the tick's last read.
            observed = current.orElse(null);
            if (fallback || refresh) {
                checkedAt = monotonic;
            }
            if (required || fallback || !diagnosticsOnly) {
                due = tick.run(refresh || (changed && !diagnosticsOnly), fallback);
            }
        }
    }

    private boolean sameJournalGrowth(final List<Stamp> current) {
        if (observed == null) {
            return false;
        }
        final var file = current.size() - 2;
        final var old = observed.get(file);
        final var next = current.get(file);
        final var blobs = current.getLast();
        return old.key() != null
                && old.key().equals(next.key())
                && next.size() > old.size()
                && blobs.key() != null
                && blobs.key().equals(observed.getLast().key())
                && current.subList(0, file).equals(observed.subList(0, file));
    }

    private Optional<List<Stamp>> probe() {
        final var stamps = new ArrayList<Stamp>(paths.size());
        try {
            for (final var path : paths) {
                try {
                    final var attrs = Files.readAttributes(path, BasicFileAttributes.class);
                    if (attrs.fileKey() == null) {
                        return Optional.empty();
                    }
                    stamps.add(new Stamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime()));
                } catch (final NoSuchFileException missing) {
                    stamps.add(new Stamp(null, -1, null));
                }
            }
            return Optional.of(stamps);
        } catch (final IOException unavailable) {
            return Optional.empty();
        }
    }

    private record Stamp(Object key, long size, FileTime modified) {}
}
