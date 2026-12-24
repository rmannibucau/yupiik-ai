/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageLocksTest {
    @TempDir
    Path root;

    @Test
    void gateWaiterDoesNotPreventIndependentJournalProgress() throws Exception {
        final var home = root.resolve("home");
        final var journal = new BestieJournal(home.resolve("state/journal"));
        // This fixture does not serialize application records; avoid starting a Fusion container.
        try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
            final var gate = new ServiceAdmissionGate(home, journal, mapper);
            final var output = root.resolve("worker.log");
            final var child = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-cp",
                            System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                            Worker.class.getName(),
                            root.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                awaitAdmission(child, output);
                final var background = new ServiceAdmissionGate(home, journal.forMaintenance(() -> false), mapper);
                assertEquals(
                        "busy",
                        assertThrows(BestieJournal.JournalException.class, background::exclusive)
                                .code());
                final var waiter = new FutureTask<>(
                        () -> gate.admitted(() -> journal.snapshot().revision()));
                final var thread = Thread.ofPlatform().start(waiter);
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (thread.getState() != Thread.State.TIMED_WAITING
                        && !waiter.isDone()
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertFalse(waiter.isDone());
                journal.readSelected(Set.of(), (_, _) -> {
                    signal(root.resolve("read"));
                    await(root.resolve("waiting"));
                    assertFalse(Files.exists(root.resolve("finished")));
                    return null;
                });
                assertEquals(1L, waiter.get(8, TimeUnit.SECONDS));
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue(), () -> workerOutput(output));
                assertTrue(Files.exists(root.resolve("finished")));
            } finally {
                child.destroyForcibly().waitFor();
            }
        }
    }

    private void awaitAdmission(final Process child, final Path output) throws InterruptedException {
        // JVM startup under the parallel reactor is independent of the storage contention budget.
        final var marker = root.resolve("admitted");
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(marker)) {
            assertTrue(child.isAlive(), () -> "Worker exited before admission: " + workerOutput(output));
            assertTrue(System.nanoTime() < deadline, () -> "Worker did not acquire the gate: " + workerOutput(output));
            Thread.sleep(2);
        }
    }

    private static String workerOutput(final Path output) {
        try {
            return Files.readString(output);
        } catch (final IOException failure) {
            return failure.toString();
        }
    }

    @Test
    void maintenanceSharesForegroundExclusionButNotItsWaitPolicy() throws Exception {
        final var home = root.resolve("home");
        final var journal = new BestieJournal(home.resolve("state/journal"));
        final var maintenance = journal.forMaintenance(() -> false);
        try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
            final var gate = new ServiceAdmissionGate(home, journal, mapper);
            final var background = new ServiceAdmissionGate(home, maintenance, mapper);
            try (final var lease = gate.exclusive();
                    final var nested = background.exclusive()) {
                nested.verify();
                final var contender =
                        new FutureTask<>(() -> assertThrows(BestieJournal.JournalException.class, background::exclusive)
                                .code());
                Thread.ofPlatform().start(contender);
                assertEquals("busy", contender.get(2, TimeUnit.SECONDS));
                lease.verify();
            }
            journal.readSelected(Set.of(), (_, _) -> {
                final var contender =
                        new FutureTask<>(() -> assertThrows(BestieJournal.JournalException.class, maintenance::snapshot)
                                .code());
                Thread.ofPlatform().start(contender);
                try {
                    assertEquals("busy", contender.get(2, TimeUnit.SECONDS));
                } catch (final Exception failure) {
                    throw new AssertionError(failure);
                }
                return null;
            });
            assertEquals(
                    0,
                    background.admitted(() -> maintenance.snapshot().revision()).longValue());
        }
    }

    @Test
    void localWaitIsBoundedAndBackgroundDoesNotQueue() throws Exception {
        final var local = new ReentrantLock();
        local.lock();
        try {
            final var waiter = new FutureTask<>(() -> {
                final var background = new StorageLocks(() -> false);
                assertEquals(
                        "busy",
                        assertThrows(BestieJournal.JournalException.class, () -> background.acquire(local))
                                .code());
                signal(root.resolve("foreground"));
                return assertThrows(BestieJournal.JournalException.class, () -> new StorageLocks().acquire(local))
                        .code();
            });
            Thread.ofPlatform().start(waiter);
            assertEquals("busy", waiter.get(8, TimeUnit.SECONDS));
            assertTrue(Files.exists(root.resolve("foreground")));
        } finally {
            local.unlock();
        }
    }

    public static class Worker {
        public static void main(final String[] args) throws Exception {
            final var root = Path.of(args[0]);
            final var home = root.resolve("home");
            final var journal = new BestieJournal(home.resolve("state/journal"));
            try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty());
                    final var lease = new ServiceAdmissionGate(home, journal, mapper).exclusive()) {
                lease.verify();
                signal(root.resolve("admitted"));
                await(root.resolve("read"));
                final var read = new FutureTask<>(() -> new KnowledgeRecords(journal, mapper).readView(Set.of()));
                final var thread = Thread.ofPlatform().start(read);
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (thread.getState() != Thread.State.TIMED_WAITING
                        && !read.isDone()
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertFalse(read.isDone());
                signal(root.resolve("waiting"));
                assertEquals(0, read.get(6, TimeUnit.SECONDS).snapshot().revision());
                journal.commit("worker", 0, "run", "one", new byte[] {1});
                signal(root.resolve("finished"));
            }
        }
    }

    private static void signal(final Path marker) {
        try {
            Files.createFile(marker);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void await(final Path marker) {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(marker)) {
            assertTrue(System.nanoTime() < deadline, marker.toString());
            try {
                Thread.sleep(2);
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        }
    }
}
