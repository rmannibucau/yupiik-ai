/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Inventory;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Quality;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Storage;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Read-only physical accounting for fixed controller-owned home paths. Shared journal blobs are
 * counted once under state, not attributed to logical knowledge, inbox or diagnostic references.
 * Scratch can live outside home and is deliberately not guessed. No content, process metadata,
 * provider, retention cleanup or worker lifecycle is consulted.
 */
public final class BestieStorageAccounting implements Supplier<Inventory> {
    private static final List<String> PATHS = List.of("state", "sessions", "artifacts", "reports", "workspaces");
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_DEPTH = 32;
    private static final long MAX_NANOS = 100_000_000;
    private final Path home;
    private final Clock clock;

    public BestieStorageAccounting(final Path home, final Clock clock) {
        this.home = Objects.requireNonNull(home).toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Inventory get() {
        final var sampledAt = clock.instant().toString();
        final var started = System.nanoTime();
        final var remaining = new int[] {MAX_ENTRIES};
        // Do not create a missing home or report it as an empty initialized store.
        try {
            if (!home.toRealPath().equals(home)
                    || !Files.readAttributes(home, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                            .isDirectory()) {
                return unavailable(sampledAt);
            }
        } catch (final IOException | SecurityException unavailable) {
            return unavailable(sampledAt);
        }
        final var storage = new ArrayList<Storage>();
        for (final var name : PATHS) {
            storage.add(scan(name, sampledAt, started, remaining));
        }
        return new Inventory(storage);
    }

    private Inventory unavailable(final String sampledAt) {
        return new Inventory(PATHS.stream()
                .map(name -> new Storage(name, sampledAt, Quality.UNAVAILABLE, null, null, null, null))
                .toList());
    }

    private Storage scan(final String name, final String sampledAt, final long started, final int[] remaining) {
        final var root = home.resolve(name);
        final var count = new long[2];
        final var quality = new Quality[] {Quality.MEASURED};
        if (remaining[0] <= 0 || System.nanoTime() - started >= MAX_NANOS) {
            return new Storage(name, sampledAt, Quality.PARTIAL, null, null, null, null);
        }
        try {
            Files.walkFileTree(root, java.util.Set.of(), MAX_DEPTH, new SimpleFileVisitor<>() {
                private FileVisitResult budget() {
                    if (remaining[0]-- <= 0 || System.nanoTime() - started >= MAX_NANOS) {
                        quality[0] = Quality.PARTIAL;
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
                    if (attributes.isRegularFile()) {
                        count[0] = Math.addExact(count[0], attributes.size());
                        count[1]++;
                    } else {
                        // Includes symlinks, special files, and directories at the depth limit.
                        quality[0] = Quality.PARTIAL;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(final Path path, final IOException failure) {
                    budget();
                    if (path.equals(root) && failure instanceof NoSuchFileException) {
                        // An absent fixed physical path is a measured zero, not a logical-content count.
                        return FileVisitResult.CONTINUE;
                    }
                    quality[0] = count[1] == 0 ? Quality.UNAVAILABLE : Quality.PARTIAL;
                    return FileVisitResult.TERMINATE;
                }

                @Override
                public FileVisitResult postVisitDirectory(final Path path, final IOException failure) {
                    if (failure != null) {
                        quality[0] = count[1] == 0 ? Quality.UNAVAILABLE : Quality.PARTIAL;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (final IOException | SecurityException | ArithmeticException unavailable) {
            quality[0] = count[1] == 0 ? Quality.UNAVAILABLE : Quality.PARTIAL;
        }
        return new Storage(
                name,
                sampledAt,
                quality[0],
                quality[0] == Quality.UNAVAILABLE ? null : count[0],
                quality[0] == Quality.UNAVAILABLE ? null : count[1],
                null,
                null);
    }
}
