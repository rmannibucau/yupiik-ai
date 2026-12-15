/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** Read-only bounded telemetry. Constructing or refreshing it never attaches a runtime or dispatches work. */
public final class BestieActivity {
    private static final List<String> OWNED =
            List.of("sessions", "memory", "skills", "proposals", "state", "runs", "reports", "inbox", "workspaces");
    private static final int MAX_ENTRIES = 10000;
    private static final long MAX_SCAN_NANOS = 250_000_000;
    private final Path home;
    private final Clock clock;
    private final Supplier<Work> work;

    /** The source is an existing controller projection, not a callback that starts or polls an agent. */
    public BestieActivity(final Path home, final Clock clock, final Supplier<Work> work) {
        this.home = home.toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock);
        this.work = Objects.requireNonNull(work);
    }

    public Snapshot snapshot() {
        final var sampled = clock.instant().toString();
        Work activity;
        try {
            activity = Objects.requireNonNull(work.get());
        } catch (final RuntimeException unavailable) {
            activity = Work.unavailable();
        }
        final var storage = new ArrayList<Storage>();
        final var deadline = System.nanoTime() + MAX_SCAN_NANOS;
        final var remaining = new int[] {MAX_ENTRIES};
        if (Files.exists(home, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (!home.toRealPath().equals(home) || !Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)) {
                    return new Snapshot(sampled, activity, heap(), null, "unsafe-home", List.of());
                }
            } catch (final IOException unavailable) {
                return new Snapshot(sampled, activity, heap(), null, "unavailable", List.of());
            }
        }
        for (final var name : OWNED) {
            storage.add(scan(name, remaining, deadline));
        }
        Long availableBytes = null;
        try {
            Path existing = home;
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            if (existing != null) {
                availableBytes = Files.getFileStore(existing).getUsableSpace();
            }
        } catch (final IOException | SecurityException unavailable) {
            // Unknown filesystem capacity is not zero capacity and does not dispatch a probe command.
        }
        final var status = storage.stream()
                        .allMatch(value -> value.status().equals("complete")
                                || value.status().equals("absent"))
                ? "complete"
                : "partial";
        return new Snapshot(sampled, activity, heap(), availableBytes, status, storage);
    }

    private Heap heap() {
        final var runtime = Runtime.getRuntime();
        return new Heap(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory());
    }

    private Storage scan(final String name, final int[] remaining, final long deadline) {
        final var root = home.resolve(name);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return new Storage(name, 0, 0, "absent");
        }
        if (Files.isSymbolicLink(root)) {
            return new Storage(name, 0, 0, "link-not-followed");
        }
        final var count = new long[2];
        final var status = new String[] {"complete"};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                private FileVisitResult budget() {
                    if (--remaining[0] < 0 || System.nanoTime() - deadline >= 0) {
                        status[0] = "bounded";
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(final Path path, final BasicFileAttributes attributes) {
                    return budget();
                }

                @Override
                public FileVisitResult visitFile(final Path path, final BasicFileAttributes attributes) {
                    if (budget() == FileVisitResult.TERMINATE) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isSymbolicLink()) {
                        status[0] = "links-not-followed";
                    } else if (attributes.isRegularFile()) {
                        count[0] = Math.addExact(count[0], attributes.size());
                        count[1]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(final Path path, final IOException exception) {
                    status[0] = "unavailable";
                    return FileVisitResult.TERMINATE;
                }
            });
        } catch (final IOException | SecurityException | ArithmeticException unavailable) {
            status[0] = "unavailable";
        }
        return new Storage(name, count[0], count[1], status[0]);
    }

    @JsonModel
    public record Snapshot(
            String sampledAt,
            Work work,
            Heap heap,
            Long availableStorageBytes,
            String storageStatus,
            List<Storage> storage) {
        public Snapshot {
            storage = List.copyOf(storage);
        }
    }

    @JsonModel
    public record Work(
            String status, String sampledAt, Long active, Long queued, Long waiting, Long blocked, Long uncertain) {
        public static Work unavailable() {
            return new Work("unavailable", null, null, null, null, null, null);
        }
    }

    @JsonModel
    public record Heap(long usedBytes, long maxBytes) {}

    @JsonModel
    public record Storage(String category, long observedBytes, long observedFiles, String status) {}
}
