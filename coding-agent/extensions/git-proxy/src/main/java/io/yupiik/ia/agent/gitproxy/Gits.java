/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Resolve once in the trusted caller's context, then pin the absolute executable for native work.
 * Resolution is not installation trust: callers must still protect the executable and its libraries.
 */
public final class Gits {
    private static final Pattern PATH_SEPARATOR = Pattern.compile(Pattern.quote(File.pathSeparator));

    private Gits() {}

    /** Empty and relative PATH entries are ignored; task workdirs never supply an executable. */
    public static Path resolve(final String searchPath) {
        if (searchPath != null) {
            for (final var entry : PATH_SEPARATOR.split(searchPath, -1)) {
                if (entry.isEmpty()) {
                    continue;
                }
                final var directory = Path.of(entry);
                if (!directory.isAbsolute()) {
                    continue;
                }
                final var candidate = directory.resolve("git");
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    try {
                        return candidate.toRealPath();
                    } catch (final IOException failure) {
                        throw new IllegalStateException("Git executable identity unavailable", failure);
                    }
                }
            }
        }
        throw new IllegalStateException("Git executable unavailable in trusted PATH");
    }
}
