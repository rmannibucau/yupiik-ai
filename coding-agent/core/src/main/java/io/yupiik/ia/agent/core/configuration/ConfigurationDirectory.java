/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package io.yupiik.ia.agent.core.configuration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Shared drop-in ordering and JSON object merge for trusted YCA and Bestie base configuration. */
public final class ConfigurationDirectory {
    private static final String BASE = "configuration.json";
    private static final String SUFFIX = ".sorted.yca.json";

    private ConfigurationDirectory() {}

    public static List<Path> files(final Path directory) {
        final var fragments = new ArrayList<Fragment>();
        try (final var entries = Files.newDirectoryStream(directory)) {
            for (final var path : entries) {
                final var name = path.getFileName().toString();
                if (!(BASE.equals(name) || name.endsWith(SUFFIX))
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                fragments.add(new Fragment(path, name, ordinal(name)));
            }
        } catch (final DirectoryIteratorException e) {
            throw new UncheckedIOException("Cannot list configuration directory: '" + directory + "'", e.getCause());
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot list configuration directory: '" + directory + "'", e);
        }
        return fragments.stream()
                .sorted(Comparator.comparing((Fragment fragment) -> !BASE.equals(fragment.name()))
                        .thenComparing(Fragment::ordinal, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(Fragment::name))
                .map(Fragment::path)
                .toList();
    }

    private static BigInteger ordinal(final String name) {
        final var separator = name.indexOf('_');
        if (separator <= 0) {
            return null;
        }
        for (var i = 0; i < separator; i++) {
            final var digit = name.charAt(i);
            if (digit < '0' || digit > '9') {
                return null;
            }
        }
        try {
            return BigInteger.valueOf(Integer.parseInt(name, 0, separator, 10));
        } catch (final NumberFormatException overflow) {
            return new BigInteger(name.substring(0, separator));
        }
    }

    public static Map<String, Object> merge(final Path directory, final Function<Path, Map<String, Object>> reader) {
        var merged = new LinkedHashMap<String, Object>();
        for (final var path : files(directory)) {
            try {
                merged = mergeObjects(merged, reader.apply(path));
            } catch (final RuntimeException e) {
                throw new IllegalArgumentException("Invalid configuration fragment: '" + path + "'", e);
            }
        }
        return merged;
    }

    public static Map<String, Object> readObject(final Path path, final Function<String, Object> parser) {
        try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final var parsed = parser.apply(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> object)) {
                throw new IllegalArgumentException("Expected a JSON object");
            }
            final var result = new LinkedHashMap<String, Object>();
            object.forEach((key, value) -> result.put((String) key, value));
            return result;
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot read configuration fragment: '" + path + "'", e);
        }
    }

    private static <K> LinkedHashMap<K, Object> mergeObjects(
            final Map<? extends K, ?> base, final Map<? extends K, ?> overlay) {
        final var result = new LinkedHashMap<K, Object>(base);
        overlay.forEach((key, value) -> {
            if (value instanceof Map<?, ?> child && result.get(key) instanceof Map<?, ?> parent) {
                result.put(key, mergeObjects(parent, child));
            } else {
                result.put(key, value);
            }
        });
        return result;
    }

    private record Fragment(Path path, String name, BigInteger ordinal) {}
}
