/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportProjectionWriterTest {
    @Test
    void recoveryWaitsForOldProcessAndRereadsExclusions(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "pub",
                    0,
                    new ReportService.Context("task", "run", "invocation", "attempt", "r1"),
                    "Title",
                    "Summary",
                    null,
                    "<p>private report</p>".getBytes(StandardCharsets.UTF_8));
            final var projection = home.resolve("reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            final var entry = support.journal().snapshot().entries().getFirst();
            final var stale = fork(directory, "stale");
            try (final var staleOutput =
                    new BufferedReader(new InputStreamReader(stale.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals("STALE", line(staleOutput, stale));
                // The old process already owns the HTML bytes and the projection fence. Journal
                // authority must remain independently writable: never wait for this fence in purge.
                support.journal().purge("canonical-purge", 1, Set.copyOf(entry.digests()));
                final var purgedRevision = support.journal().snapshot().revision();
                final var recovery = fork(directory, "recovery");
                try (final var recoveryOutput =
                        new BufferedReader(new InputStreamReader(recovery.getInputStream(), StandardCharsets.UTF_8))) {
                    assertEquals("FENCED", line(recoveryOutput, recovery));
                    stale.getOutputStream().write(1);
                    stale.getOutputStream().flush();
                    assertEquals("DONE", line(staleOutput, stale));
                    assertEquals("DONE", line(recoveryOutput, recovery));
                    assertTrue(stale.waitFor(10, TimeUnit.SECONDS));
                    assertTrue(recovery.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, stale.exitValue());
                    assertEquals(0, recovery.exitValue());
                    assertFalse(Files.exists(projection));
                    assertEquals("deleted", reports.list().getFirst().status());
                    final var index = support.mapper()
                            .fromBytes(
                                    ReportService.Index.class, Files.readAllBytes(home.resolve("state/reports.json")));
                    assertEquals(purgedRevision, index.revision());
                    assertEquals("deleted", index.reports().getFirst().status());
                    assertThrows(JournalException.class, () -> reports.content(report.reportId()));
                    assertEquals(purgedRevision, support.journal().snapshot().revision());
                    reports.recover();
                    assertFalse(Files.exists(projection));
                } finally {
                    recovery.destroyForcibly();
                }
            } finally {
                stale.destroyForcibly();
            }
        }
    }

    @Test
    void fenceRejectsUnsafeFilesAndReleasesAfterFailure(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            reports.recover();
            final var fence = home.resolve("state/reports.lock");
            final var outside = Files.writeString(directory.resolve("outside"), "untouched");
            Files.delete(fence);
            Files.createSymbolicLink(fence, outside);
            assertThrows(JournalException.class, reports::recover);
            assertEquals("untouched", Files.readString(outside));
            Files.delete(fence);
            Files.createLink(fence, outside);
            assertThrows(JournalException.class, reports::recover);
            Files.delete(fence);
            reports.recover();
            Files.setPosixFilePermissions(fence, PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(JournalException.class, reports::recover);
            Files.setPosixFilePermissions(fence, PosixFilePermissions.fromString("rw-------"));
            final var identity = Files.readAttributes(fence, "unix:ino").get("ino");
            final var files = new PrivateArtifacts(home);
            assertThrows(
                    IllegalStateException.class,
                    () -> files.withWriterFence(Path.of("state/reports.lock"), () -> {
                        throw new IllegalStateException("writer failed");
                    }));
            reports.recover();
            assertEquals(identity, Files.readAttributes(fence, "unix:ino").get("ino"));
            assertEquals(0, support.journal().snapshot().revision());
        }
    }

    @Test
    void expiryRepairIsReentrant(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            reports.publish(
                    "pub",
                    0,
                    new ReportService.Context("task", "run", "invocation", "attempt", "r1"),
                    "Title",
                    "Summary",
                    null,
                    "<p>private report</p>".getBytes(StandardCharsets.UTF_8));
            final var calls = new AtomicInteger();
            final var expiring = new ReportService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    home,
                    () -> {
                        // listInternal sees a live report; content then observes a tighter ceiling.
                        if (calls.incrementAndGet() == 1) {
                            support.clock().set(1100);
                            return Duration.ofMillis(1000);
                        }
                        return Duration.ofMillis(100);
                    });
            assertEquals(
                    "expired",
                    assertThrows(JournalException.class, expiring::recover).code());
            reports.recover();
            assertEquals("expired", reports.list().getFirst().status());
        }
    }

    private static Process fork(final Path directory, final String mode) throws Exception {
        return new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:ActiveProcessorCount=2",
                        "-XX:TieredStopAtLevel=1",
                        "-XX:+UseSerialGC",
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        Fork.class.getName(),
                        directory.toString(),
                        mode)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    private static String line(final BufferedReader reader, final Process process) throws Exception {
        // Watchdog only: correctness is coordinated by pipe barriers, never by sleeps/timeouts.
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                return executor.submit(reader::readLine).get(15, TimeUnit.SECONDS);
            } catch (final TimeoutException failure) {
                // Unblock the pipe reader before closing its executor and BufferedReader.
                process.destroyForcibly();
                throw failure;
            }
        }
    }

    public static final class Fork {
        public static void main(final String[] args) throws Exception {
            final var directory = Path.of(args[0]);
            // These child processes exercise report storage/fencing, not application discovery.
            // Select only the generated codecs needed by the report mapper.
            try (final var json =
                    FixtureJsonMappers.forRecords(ReportService.Metadata.class, ReportService.Index.class)) {
                final var journal = new BestieJournal(directory.resolve("journal"));
                final var clock = new ArtifactTestSupport.MutableClock();
                final var scanner = new StaticReportSanitizer(value -> !value.contains("owner-secret"));
                if (args[1].equals("stale")) {
                    final var reads = new AtomicInteger();
                    final var mapper = (JsonMapper) Proxy.newProxyInstance(
                            JsonMapper.class.getClassLoader(),
                            new Class<?>[] {JsonMapper.class},
                            (proxy, method, arguments) -> {
                                final Object result;
                                try {
                                    result = method.invoke(json, arguments);
                                } catch (final InvocationTargetException error) {
                                    throw error.getCause();
                                }
                                if (method.getName().equals("fromBytes")
                                        && arguments[0] == ReportService.Metadata.class
                                        && reads.incrementAndGet() == 2) {
                                    // Listing decodes metadata once; the targeted content read decodes the
                                    // already-owned envelope once more before writing the projection.
                                    System.out.println("STALE");
                                    System.out.flush();
                                    if (System.in.read() != 1) {
                                        throw new IllegalStateException("Missing release barrier");
                                    }
                                }
                                return result;
                            });
                    new ReportService(
                                    journal,
                                    mapper,
                                    clock,
                                    scanner,
                                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                                    ArtifactTestSupport.budget(),
                                    directory.resolve("bestie"))
                            .recover();
                } else {
                    final var failure = new AtomicReference<Throwable>();
                    final var writer = Thread.ofPlatform().start(() -> {
                        try {
                            new ReportService(
                                            journal,
                                            json,
                                            clock,
                                            scanner,
                                            new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                                            ArtifactTestSupport.budget(),
                                            directory.resolve("bestie"))
                                    .recover();
                        } catch (final Throwable error) {
                            failure.set(error);
                        }
                    });
                    while (writer.isAlive()) {
                        final var stack = writer.getStackTrace();
                        if (Arrays.stream(stack)
                                        .anyMatch(frame -> frame.getClassName().equals(PrivateArtifacts.class.getName())
                                                && frame.getMethodName().equals("withWriterFence"))
                                && Arrays.stream(stack)
                                        .noneMatch(frame -> frame.getClassName().equals(BestieJournal.class.getName()))
                                && Arrays.stream(stack)
                                        .anyMatch(frame -> frame.getClassName().equals("sun.nio.ch.FileChannelImpl")
                                                && frame.getMethodName().equals("lock"))) {
                            System.out.println("FENCED");
                            System.out.flush();
                            break;
                        }
                        Thread.onSpinWait();
                    }
                    writer.join();
                    if (failure.get() != null) {
                        throw new IllegalStateException("Recovery failed", failure.get());
                    }
                }
                System.out.println("DONE");
                System.out.flush();
            }
        }
    }
}
