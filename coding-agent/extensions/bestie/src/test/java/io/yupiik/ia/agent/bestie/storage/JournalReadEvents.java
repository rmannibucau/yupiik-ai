/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import jdk.jfr.Event;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/** Traces the real journal read path, including warm reads that do not need a durability barrier. */
public final class JournalReadEvents implements AutoCloseable {
    private static final String METHOD_TRACE = "jdk.MethodTrace";
    private static final String READ_METHOD = "readLocked";
    private static final AtomicLong MARKERS = new AtomicLong();

    private final Path scratchParent;
    private Recording recording;
    private Path dump;
    private long markerId;
    private List<RecordedEvent> reads;

    public JournalReadEvents(final Path scratchParent) {
        this.scratchParent = scratchParent;
    }

    public void reset() {
        reads = null;
        if (recording == null) {
            try {
                // Dump below a separate directory so writing it does not change the journal's namespace stamp.
                dump = Files.createTempDirectory(scratchParent, "read-events-").resolve("reads.jfr");
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
            recording = new Recording();
            recording.enable(ReadMarker.class).withoutStackTrace();
            recording
                    .enable(METHOD_TRACE)
                    .with("filter", BestieJournal.class.getName() + "::" + READ_METHOD)
                    .withoutThreshold()
                    .withStackTrace();
            recording.start();
        }
        final var marker = new ReadMarker();
        marker.id = markerId = MARKERS.incrementAndGet();
        marker.commit();
    }

    public long count() {
        return count(event -> true);
    }

    public long countFrom(final Class<?> caller, final Set<String> methods) {
        return countFrom(caller, methods, Set.of());
    }

    public long countFrom(final Class<?> caller, final Set<String> methods, final Set<String> excludedMethods) {
        return count(event -> event.getStackTrace().getFrames().stream()
                .map(frame -> frame.getMethod())
                .filter(method -> method.getType().getName().equals(caller.getName()))
                .map(RecordedMethod::getName)
                .dropWhile(method -> !methods.contains(method) && !excludedMethods.contains(method))
                .findFirst()
                .filter(methods::contains)
                .isPresent());
    }

    private long count(final Predicate<RecordedEvent> selection) {
        // All assertions after a reset inspect the same measurement window.
        if (reads == null) {
            reads = capture();
        }
        return reads.stream().filter(selection).count();
    }

    private List<RecordedEvent> capture() {
        final List<RecordedEvent> events;
        try {
            recording.dump(dump);
            events = RecordingFile.readAllEvents(dump);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
        final var start = events.stream()
                .filter(event -> event.getEventType().getName().equals(ReadMarker.class.getName()))
                .filter(event -> event.getLong("id") == markerId)
                .findFirst()
                .orElseThrow();
        final var thread = start.getThread().getJavaThreadId();
        return events.stream()
                .filter(event -> event.getEventType().getName().equals(METHOD_TRACE))
                .filter(event -> event.getThread().getJavaThreadId() == thread)
                .filter(event -> !event.getStartTime().isBefore(start.getStartTime()))
                .filter(event -> {
                    final RecordedMethod method = event.getValue("method");
                    return method.getType().getName().equals(BestieJournal.class.getName())
                            && method.getName().equals(READ_METHOD);
                })
                .toList();
    }

    @Override
    public void close() {
        if (recording != null) {
            recording.close();
        }
        if (dump != null) {
            try {
                Files.deleteIfExists(dump);
                Files.delete(dump.getParent());
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private static final class ReadMarker extends Event {
        private long id;
    }
}
