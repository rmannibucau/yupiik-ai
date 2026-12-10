/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell.links;

import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/** User-requested, bounded text preview. Never added to conversation history or model context. */
public final class LocalFilePreview {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int PAGE_LINES = 400;

    /** Offset is zero-based; null initially starts the page at the destination's line. */
    public Preview read(final SessionRuntime runtime, final LocalFileLink target, final Integer offset) {
        final Path path;
        try {
            path = target.resolve(runtime.workdir());
        } catch (final IllegalArgumentException invalid) {
            return failure(target, "invalid_path");
        }
        try {
            // Approval can block: callers must run this outside the UI/render thread.
            runtime.sandbox().checkActive();
            runtime.sandbox().requireRead(path);
            final var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                return failure(target, "not_regular_file");
            }
            if (attributes.size() > MAX_BYTES) {
                return failure(target, "too_large");
            }
            final byte[] bytes;
            try (final var input = Files.newInputStream(path)) {
                // Check the bound again while reading in case the file grew after the stat.
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) {
                return failure(target, "too_large");
            }
            final var text = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (text.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
                return failure(target, "not_text");
            }
            final var lines = text.lines().toList();
            final var requested = offset == null ? (target.startLine() == null ? 0 : target.startLine() - 1) : offset;
            final var from = Math.clamp(requested, 0, Math.max(0, lines.size() - 1));
            final var to = Math.min(lines.size(), from + PAGE_LINES);
            runtime.sandbox().checkActive();
            return new Preview(
                    path.toString(),
                    from,
                    List.copyOf(lines.subList(from, to)),
                    target.startLine(),
                    target.endLine(),
                    from > 0,
                    to < lines.size(),
                    null);
        } catch (final SecurityException denied) {
            return failure(target, "access_denied");
        } catch (final NoSuchFileException missing) {
            return failure(target, "not_found");
        } catch (final CharacterCodingException binary) {
            return failure(target, "not_text");
        } catch (final IOException unreadable) {
            return failure(target, "unreadable");
        } catch (final IllegalStateException closed) {
            return failure(target, "session_closed");
        }
    }

    private Preview failure(final LocalFileLink target, final String error) {
        // Do not leak canonical paths or filesystem metadata on a denied request.
        return new Preview(target.path(), 0, List.of(), target.startLine(), target.endLine(), false, false, error);
    }

    public record Preview(
            String path,
            int offset,
            List<String> lines,
            Integer startLine,
            Integer endLine,
            boolean hasPrevious,
            boolean hasNext,
            String error) {}
}
