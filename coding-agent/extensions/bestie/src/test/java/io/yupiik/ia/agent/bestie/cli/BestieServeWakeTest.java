/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieServeWakeTest {
    @TempDir
    Path root;

    @Test
    void crossProcessJournalAppendSkipsOnlyValidatedDiagnostics() throws Exception {
        final var journal = new BestieJournal(root.resolve("journal"));
        journal.commit("root", 0, "test-source", "one", new byte[] {1});
        final var wake = new BestieServeWake(
                List.of(root.resolve("config"), root.resolve("journal/journal.bin"), root.resolve("journal/blobs")),
                journal::snapshot);
        final var calls = new AtomicInteger();
        final Supplier<Instant> tick = () -> {
            calls.incrementAndGet();
            return Instant.MAX;
        };
        wake.poll(Instant.EPOCH, 0, tick);
        appendInChild("diagnostic");
        wake.poll(Instant.EPOCH, 1, tick);
        assertEquals(1, calls.get(), "Valid diagnostic lineage and PUT do not wake dispatch");
        appendInChild("other");
        wake.poll(Instant.EPOCH, 2, tick);
        assertEquals(2, calls.get(), "An unknown journal change must wake dispatch");
        appendInChild("diagnostic");
        wake.poll(Instant.EPOCH.plusSeconds(60), Duration.ofMinutes(1).toNanos() + 2, tick);
        assertEquals(3, calls.get(), "Diagnostic writes cannot defer periodic recovery");
        appendInChild("diagnostic");
        final var file = root.resolve("journal/journal.bin");
        final var frames = Files.readAllBytes(file);
        frames[frames.length - 1] ^= 1; // Corrupt the appended frame checksum, not a dormant payload.
        Files.write(file, frames);
        assertThrows(
                BestieJournal.JournalException.class,
                () -> wake.poll(
                        Instant.EPOCH.plusSeconds(61), Duration.ofSeconds(61).toNanos(), tick));
        assertEquals(3, calls.get(), "Journal metadata corruption fails closed before dispatch");
    }

    private void appendInChild(final String kind) throws Exception {
        final var child = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        Append.class.getName(),
                        root.resolve("journal").toString(),
                        kind)
                .inheritIO()
                .start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
        } finally {
            child.destroyForcibly();
        }
    }

    public static class Append {
        public static void main(final String[] args) {
            final var journal = new BestieJournal(Path.of(args[0]));
            final var state = journal.snapshot();
            journal.commitDependent(
                    "append-" + state.revision(),
                    state.revision(),
                    args[1],
                    "one",
                    new byte[] {(byte) (state.revision() + 1)},
                    Set.of(state.entries().getFirst().digests().getFirst()));
        }
    }

    @Test
    void unchangedProbeOnlyTicksAtDeadlineRollbackOrFallback() {
        final var wake = new BestieServeWake(List.of(root.resolve("journal.bin")));
        final var calls = new AtomicInteger();
        final var start = Instant.parse("2026-01-01T00:00:00Z");
        final Supplier<Instant> tick = () -> calls.incrementAndGet() == 1 ? start.plusSeconds(5) : Instant.MAX;
        wake.poll(start, 0, tick);
        wake.poll(start.plusSeconds(4), Duration.ofSeconds(4).toNanos(), tick);
        assertEquals(1, calls.get());
        wake.poll(start.plusSeconds(5), Duration.ofSeconds(5).toNanos(), tick);
        assertEquals(2, calls.get());
        wake.poll(start, Duration.ofSeconds(6).toNanos(), tick);
        assertEquals(3, calls.get());
        wake.poll(start.plusSeconds(60), Duration.ofSeconds(66).toNanos(), tick);
        assertEquals(4, calls.get());
    }

    @Test
    void unchangedProbesAndFallbackDoNotReadJournalHistory() {
        final var journal = new BestieJournal(root.resolve("journal"));
        for (int i = 0; i < 128; i++) {
            journal.commit("history-" + i, i, "test-source", "one", new byte[] {(byte) i});
        }
        final var reads = new AtomicInteger();
        final var wake = new BestieServeWake(
                List.of(root.resolve("config"), root.resolve("journal/journal.bin"), root.resolve("journal/blobs")),
                () -> {
                    reads.incrementAndGet();
                    return journal.snapshot();
                });
        final var reasons = new ArrayList<String>();
        final BestieServeWake.Tick tick = (changed, fallback) -> {
            reasons.add(changed + ":" + fallback);
            return Instant.MAX;
        };
        for (int seconds = 0; seconds <= 65; seconds++) {
            wake.poll(Instant.EPOCH.plusSeconds(seconds), TimeUnit.SECONDS.toNanos(seconds), tick);
        }
        assertEquals(List.of("true:false", "false:true"), reasons);
        assertEquals(1, reads.get());

        journal.commit("changed", 128, "other", "one", new byte[] {1});
        wake.poll(Instant.EPOCH.plusSeconds(66), TimeUnit.SECONDS.toNanos(66), tick);
        assertEquals(List.of("true:false", "false:true", "true:false"), reasons);
        assertEquals(2, reads.get());
    }

    @Test
    void changesDuringTickAndReplacementWithSameLengthAndTimeAreNotSwallowed() throws Exception {
        final var path = Files.writeString(root.resolve("journal.bin"), "first");
        final var replacement = Files.writeString(root.resolve("replacement"), "other");
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(path));
        final var wake = new BestieServeWake(List.of(path));
        final var calls = new AtomicInteger();
        wake.poll(Instant.EPOCH, 0, () -> {
            calls.incrementAndGet();
            try {
                Files.move(replacement, path, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
            return Instant.MAX;
        });
        final Supplier<Instant> tick = () -> {
            calls.incrementAndGet();
            return Instant.MAX;
        };
        wake.poll(Instant.EPOCH, 1, tick);
        wake.poll(Instant.EPOCH, 2, tick);
        assertEquals(2, calls.get());
    }
}
