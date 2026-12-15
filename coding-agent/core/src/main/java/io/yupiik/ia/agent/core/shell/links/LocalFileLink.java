/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell.links;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

/** A Markdown file destination, decoded once, without performing any filesystem access. */
public record LocalFileLink(String path, Integer startLine, Integer endLine) {
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:.*", Pattern.DOTALL);
    private static final Pattern DRIVE = Pattern.compile("^[a-zA-Z]:[/\\\\].*", Pattern.DOTALL);
    private static final Pattern FRAGMENT = Pattern.compile("L?([1-9][0-9]*)(?:-L?([1-9][0-9]*))?");
    private static final Pattern LOCATION = Pattern.compile("^(.*?):([1-9][0-9]*)(?::[1-9][0-9]*)?$");

    public LocalFileLink {
        if (path == null || path.isBlank() || hasControl(path) || path.startsWith("//") || path.startsWith("\\\\")) {
            throw new IllegalArgumentException("Invalid local file path");
        }
        if ((startLine != null && startLine < 1) || (endLine != null && (startLine == null || endLine < startLine))) {
            throw new IllegalArgumentException("Invalid line range");
        }
    }

    /** Recognizes relative/absolute paths and local file: URIs, never remote or executable schemes. */
    public static Optional<LocalFileLink> parse(final String destination) {
        if (destination == null
                || destination.isBlank()
                || hasControl(destination)
                || destination.startsWith("#")
                || destination.startsWith("?")
                || destination.startsWith("//")
                || destination.startsWith("\\\\")) {
            return Optional.empty();
        }
        try {
            var value = destination;
            final var fileUri = value.regionMatches(true, 0, "file:", 0, 5);
            if (fileUri) {
                value = value.substring(5);
                // file:///path is local. file://host/path (even localhost) is not accepted.
                if (value.startsWith("///")) {
                    value = value.substring(2);
                } else if (value.startsWith("//") || !value.startsWith("/")) {
                    return Optional.empty();
                }
            }
            Integer start = null;
            Integer end = null;
            final var fragment = value.indexOf('#');
            if (fragment >= 0) {
                final var location = FRAGMENT.matcher(value.substring(fragment + 1));
                if (location.matches()) {
                    start = Integer.valueOf(location.group(1));
                    end = location.group(2) == null ? start : Integer.valueOf(location.group(2));
                }
                value = value.substring(0, fragment);
            }
            if (value.contains("?")) {
                return Optional.empty();
            }
            final var location = LOCATION.matcher(value);
            if (start == null && location.matches()) {
                value = location.group(1);
                start = Integer.valueOf(location.group(2));
                end = start;
            }
            if (SCHEME.matcher(value).matches() && !DRIVE.matcher(value).matches()) {
                return Optional.empty();
            }
            value = decode(value);
            if (SCHEME.matcher(value).matches() && !DRIVE.matcher(value).matches()) {
                return Optional.empty();
            }
            // A file URI's /C:/path represents a Windows drive, not a POSIX path.
            if (fileUri
                    && value.length() > 3
                    && value.charAt(0) == '/'
                    && DRIVE.matcher(value.substring(1)).matches()) {
                value = value.substring(1);
            }
            return Optional.of(new LocalFileLink(value, start, end));
        } catch (final IllegalArgumentException | CharacterCodingException invalid) {
            return Optional.empty();
        }
    }

    /** Resolves lexically against the owning session, not the process working directory. */
    public Path resolve(final Path workdir) {
        if (DRIVE.matcher(path).matches()
                && !"\\".equals(workdir.getFileSystem().getSeparator())) {
            throw new IllegalArgumentException("Windows file paths require Windows");
        }
        final var target = path.startsWith("~/")
                ? Path.of(System.getProperty("user.home")).resolve(path.substring(2))
                : Path.of(path);
        return (target.isAbsolute() ? target : workdir.resolve(target))
                .toAbsolutePath()
                .normalize();
    }

    private static boolean hasControl(final String value) {
        return value.codePoints().anyMatch(Character::isISOControl);
    }

    private static String decode(final String value) throws CharacterCodingException {
        final var decoded = new StringBuilder();
        for (int i = 0; i < value.length(); ) {
            if (value.charAt(i) != '%') {
                decoded.append(value.charAt(i++)); // '+' in a path is literal, never a form-encoded space.
                continue;
            }
            final var bytes = new ByteArrayOutputStream();
            while (i < value.length() && value.charAt(i) == '%') {
                if (i + 2 >= value.length()) {
                    throw new IllegalArgumentException("Invalid escape");
                }
                final var high = Character.digit(value.charAt(i + 1), 16);
                final var low = Character.digit(value.charAt(i + 2), 16);
                if (high < 0 || low < 0) {
                    throw new IllegalArgumentException("Invalid escape");
                }
                bytes.write((high << 4) + low);
                i += 3;
            }
            decoded.append(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())));
        }
        return decoded.toString();
    }
}
