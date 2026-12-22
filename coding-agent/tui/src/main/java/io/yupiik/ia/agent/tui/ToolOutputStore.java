/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.shell.DiffLayout;
import io.yupiik.ia.agent.core.tools.FileMutation;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Captures bounded output of running and finished tool calls, keyed by the
 * {@code #N} ordinal embedded in the transcript tool headers, so the UI can
 * expand a truncated tool card into a full-screen overlay. Entries live in a
 * bounded FIFO ring (default 128 calls, 256 KiB of output each), optionally
 * bounded by a total character budget. Re-recording an existing ordinal
 * (stream chunks, the finish record) updates it in place without rotating the
 * eviction order, so a long-running tool cannot evict the rest of the ring
 * around itself. Pure and terminal-free so it is unit testable.
 */
public final class ToolOutputStore {
    /** Immutable tool output snapshot; {@code elapsedMs < 0} marks a still-running call. */
    public record Entry(String name, String args, String output, boolean failed, boolean pending, long elapsedMs) {
        public Entry {
            failed = failed || (elapsedMs >= 0 && !pending && BashExitStatus.failed(name, output));
        }

        /** Whether the call is still running (no final output/elapsed yet). */
        public boolean running() {
            return elapsedMs < 0;
        }

        /** Backward-compatible 5-arg form: a non-pending (terminal) tool result. */
        public Entry(
                final String name, final String args, final String output, final boolean failed, final long elapsedMs) {
            this(name, args, output, failed, false, elapsedMs);
        }
    }

    public static final int DEFAULT_MAX_ENTRIES = 128;
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 256 * 1024;

    private static final String TRUNCATED = "\n... older output truncated";
    private static final int CHUNK_SIZE = 1024;

    private final int maxEntries;
    private final int maxOutputChars;
    private final long maxTotalChars;
    private final Map<Long, StoredEntry> entries = new HashMap<>();
    private final Deque<Long> order = new ArrayDeque<>();
    private long totalChars;
    private long latest = -1;
    private long maxOrdinalSeen = -1;
    private long revision;
    /** UI-only projection, never a full-file snapshot or an executable patch. */
    public record FilePreview(
            Path path, FileMutation.Kind kind, String patch, Notice notice, boolean requestedFallbackAllowed) {}

    /** Known presentation failures only; the capture layer does not supply failure reasons. */
    public enum Notice {
        CAPTURE_UNAVAILABLE("Exact applied diff unavailable: before/after capture unavailable"),
        WITHHELD("Exact applied diff unavailable: withheld by display policy"),
        PARTIAL_DIFF("Partial applied preview: diff work/output limit; some changes omitted"),
        RETENTION_LIMIT("Partial applied preview: TUI retention limit; remaining text omitted"),
        FILES_OMITTED("Partial applied preview: additional files omitted by TUI retention/file limit");

        private final String text;

        Notice(final String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    private final Map<Long, List<FilePreview>> captures = new HashMap<>();
    private long captureChars;

    /** Checks complete snapshots before projecting and retaining bounded display-only diffs. */
    public void recordFiles(
            final long ordinal, final List<FileMutation> files, final UnaryOperator<String> displayPolicy) {
        if (!entries.containsKey(ordinal)) {
            return;
        }
        captureChars -= captureWeight(captures.remove(ordinal));
        final var retained = new ArrayList<FilePreview>();
        final var args = entries.get(ordinal).metadata.args();
        final var requestSafe = args != null && args.length() <= maxOutputChars && displaySafe(args, displayPolicy);
        long chars = 0;
        for (final var file : files) {
            final var path = displayPath(file.path(), displayPolicy);
            if (retained.size() >= maxEntries || chars + path.toString().length() > maxOutputChars) {
                retained.add(new FilePreview(null, null, "", Notice.FILES_OMITTED, false));
                break;
            }
            final var remaining =
                    (int) (maxOutputChars - chars - path.toString().length());
            final var content = file.content();
            String patch = "";
            Notice notice;
            if (content == null) {
                notice = Notice.CAPTURE_UNAVAILABLE;
            } else if (!displaySafe(content, displayPolicy)) {
                notice = Notice.WITHHELD;
            } else {
                final var diff = appliedPreview(content);
                notice = diff.stream().anyMatch(line -> line.startsWith("...") || line.startsWith("(diff omitted:"))
                        ? Notice.PARTIAL_DIFF
                        : null;
                final var oldPath = path.isAbsolute() ? path.toString() : "a/" + path;
                final var newPath = path.isAbsolute() ? path.toString() : "b/" + path;
                patch = "--- " + (file.kind() == FileMutation.Kind.CREATE ? "/dev/null" : oldPath) + "\n+++ "
                        + (file.kind() == FileMutation.Kind.DELETE ? "/dev/null" : newPath) + "\n"
                        + String.join("\n", diff);
                if (patch.length() > remaining) {
                    // A preview can end mid-line, but is never passed off as a complete patch.
                    patch = patch.substring(0, remaining);
                    if (!patch.isEmpty() && Character.isHighSurrogate(patch.charAt(patch.length() - 1))) {
                        patch = patch.substring(0, patch.length() - 1);
                    }
                    notice = Notice.RETENTION_LIMIT;
                }
            }
            retained.add(new FilePreview(
                    path,
                    file.kind(),
                    patch,
                    notice,
                    requestSafe && path.equals(file.path()) && notice != Notice.WITHHELD));
            chars += path.toString().length() + patch.length();
        }
        captures.put(ordinal, List.copyOf(retained));
        captureChars += chars;
        revision++;
        evict();
    }

    private static List<String> appliedPreview(final FileMutation.Content content) {
        var before = content.oldText();
        var after = content.newText();
        final var oldEndings = lineEndings(before);
        final var newEndings = lineEndings(after);
        final var lines = new ArrayList<String>();
        if (oldEndings.uniform() && newEndings.uniform()) {
            // Separate a file-wide conversion from text changes. Mixed endings are compared exactly.
            if (oldEndings != newEndings) {
                lines.add("Line endings: " + oldEndings + " -> " + newEndings);
            }
            if (oldEndings == Endings.CRLF) {
                before = before.replace("\r\n", "\n");
            }
            if (newEndings == Endings.CRLF) {
                after = after.replace("\r\n", "\n");
            }
        }
        final var diff = DiffLayout.preview(before, after);
        // A source CR must not break a display row or disappear as part of CRLF during parsing.
        // Make zero-width BOM changes visible too. This projection is not an executable patch.
        if (diff.stream().anyMatch(line -> line.contains("\r") || line.contains("\uFEFF"))) {
            lines.add("Source escapes: \\r = CR, \\uFEFF = BOM, \\\\ = backslash");
            for (final var line : diff) {
                lines.add(
                        line.startsWith("\\ No newline")
                                ? line
                                : line.replace("\\", "\\\\")
                                        .replace("\r", "\\r")
                                        .replace("\uFEFF", "\\uFEFF"));
            }
        } else {
            lines.addAll(diff);
        }
        return lines;
    }

    private enum Endings {
        NONE,
        LF,
        CRLF,
        MIXED;

        private boolean uniform() {
            return this == LF || this == CRLF;
        }
    }

    private static Endings lineEndings(final String text) {
        var result = Endings.NONE;
        if (text != null) {
            for (var i = text.indexOf('\n'); i != -1; i = text.indexOf('\n', i + 1)) {
                final var current = i > 0 && text.charAt(i - 1) == '\r' ? Endings.CRLF : Endings.LF;
                if (result != Endings.NONE && current != result) {
                    return Endings.MIXED;
                }
                result = current;
            }
        }
        return result;
    }

    private static Path displayPath(final Path path, final UnaryOperator<String> displayPolicy) {
        try {
            return Path.of(displayPolicy.apply(path.toString())).toAbsolutePath();
        } catch (final RuntimeException unavailable) {
            return path.getRoot().resolve("redacted-path");
        }
    }

    private static boolean displaySafe(final FileMutation.Content content, final UnaryOperator<String> displayPolicy) {
        return (content.oldText() == null || displaySafe(content.oldText(), displayPolicy))
                && displaySafe(content.newText(), displayPolicy);
    }

    private static boolean displaySafe(final String text, final UnaryOperator<String> displayPolicy) {
        try {
            return text.equals(displayPolicy.apply(text));
        } catch (final RuntimeException unavailable) {
            return false;
        }
    }

    public List<FilePreview> files(final long ordinal) {
        return captures.getOrDefault(ordinal, List.of());
    }

    private static long captureWeight(final List<FilePreview> files) {
        if (files == null) {
            return 0;
        }
        long chars = 0;
        for (final var file : files) {
            chars += (file.path() == null ? 0 : file.path().toString().length())
                    + file.patch().length();
        }
        return chars;
    }

    /** Includes updates of an existing ordinal, not just insertions. */
    long revision() {
        return revision;
    }

    public ToolOutputStore() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_OUTPUT_CHARS, 0);
    }

    public ToolOutputStore(final int maxEntries, final int maxOutputChars) {
        this(maxEntries, maxOutputChars, 0);
    }

    public ToolOutputStore(final int maxEntries, final int maxOutputChars, final long maxTotalChars) {
        this.maxEntries = Math.max(1, maxEntries);
        this.maxOutputChars = Math.max(1, maxOutputChars);
        this.maxTotalChars = Math.max(0, maxTotalChars);
    }

    public void record(final long ordinal, final Entry entry) {
        if (ordinal < 0 || entry == null) {
            return;
        }
        revision++;
        var output = entry.output() == null ? "" : entry.output();
        if (output.length() > maxOutputChars) {
            output = output.substring(output.length() - maxOutputChars) + TRUNCATED;
        }
        final var stored =
                new Entry(entry.name(), entry.args(), output, entry.failed(), entry.pending(), entry.elapsedMs());
        final var replaced = entries.put(
                ordinal,
                new StoredEntry(stored, entry.output() != null && entry.output().length() > maxOutputChars));
        // Not a LinkedHashMap on purpose: the separate insertion deque lets us plug more
        // complex eviction policies later (pinning running ordinals, two-tier aging, LRU...),
        // not just the FIFO one. The guard below is the invariant an insertion-order
        // LinkedHashMap would give for free: re-recording an existing ordinal (stream
        // chunks, the finish record) updates it in place and must never rotate the
        // eviction order, otherwise a long-running tool evicts the whole ring around it.
        if (replaced == null) {
            order.addLast(ordinal);
            totalChars += output.length();
        } else {
            totalChars += output.length() - replaced.length();
            if (!Objects.equals(stored.name(), replaced.metadata.name())
                    || !Objects.equals(stored.args(), replaced.metadata.args())) {
                // Preview admission (including requested fallback) belongs to this exact request.
                captureChars -= captureWeight(captures.remove(ordinal));
            }
        }
        if (ordinal > latest) {
            latest = ordinal;
        }
        if (ordinal > maxOrdinalSeen) {
            maxOrdinalSeen = ordinal;
        }
        evict();
    }

    /**
     * Appends a live fragment to an existing running call. Missing calls, finished
     * calls and null fragments are ignored. A missing LF/CR is restored, including
     * for an empty fragment. The newest {@link #maxOutputChars()} characters are
     * retained, plus the truncation marker when older output was discarded.
     * No immutable snapshot is built until {@link #get(long)} is called.
     */
    public void append(final long ordinal, final String fragment) {
        final var stored = entries.get(ordinal);
        if (fragment == null || stored == null || !stored.metadata.running()) {
            return;
        }
        revision++;
        final var previousLength = stored.length();
        stored.append(fragment, maxOutputChars);
        if (!fragment.endsWith("\n") && !fragment.endsWith("\r")) {
            stored.append("\n", maxOutputChars);
        }
        totalChars += stored.length() - previousLength;
        evict();
    }

    private void evict() {
        // FIFO eviction bound by the entry count and, when configured, by the total
        // retained characters: the oldest entries drop first until the budget fits.
        while (order.size() > maxEntries || (maxTotalChars > 0 && totalChars + captureChars > maxTotalChars)) {
            final var evicted = order.removeFirst();
            final var entryEvicted = entries.remove(evicted);
            captureChars -= captureWeight(captures.remove(evicted));
            if (entryEvicted != null) {
                totalChars -= entryEvicted.length();
            }
        }
    }

    /** @return a cached immutable snapshot for the given ordinal, or null. */
    public Entry get(final long ordinal) {
        final var stored = entries.get(ordinal);
        return stored == null ? null : stored.snapshot();
    }

    /** Releases all outputs and resets ordinal tracking. */
    public void clear() {
        revision++;
        entries.clear();
        captures.clear();
        captureChars = 0;
        order.clear();
        totalChars = 0;
        latest = -1;
        maxOrdinalSeen = -1;
    }

    private static final class StoredEntry {
        private final Entry metadata;
        private Entry cached;
        private Deque<StringBuilder> chunks;
        private int tailLength;
        private boolean truncated;

        private StoredEntry(final Entry entry, final boolean truncated) {
            metadata = new Entry(entry.name(), entry.args(), "", entry.failed(), entry.pending(), entry.elapsedMs());
            cached = entry;
            this.truncated = truncated;
            tailLength = entry.output().length() - (truncated ? TRUNCATED.length() : 0);
        }

        private int length() {
            return tailLength + (truncated ? TRUNCATED.length() : 0);
        }

        private void append(final String fragment, final int cap) {
            if (chunks == null) {
                chunks = new ArrayDeque<>();
                copy(cached.output(), 0, tailLength);
            }
            cached = null;
            // Trim before copying so even a huge incoming fragment cannot grow the
            // retained buffer beyond the cap. Never retain the producer's String.
            final int start = Math.max(0, fragment.length() - cap);
            final int added = fragment.length() - start;
            final long overflow = Math.max(0L, (long) tailLength + fragment.length() - cap);
            if (overflow > 0) {
                truncated = true;
                int discard = (int) Math.min(overflow, tailLength);
                while (discard > 0) {
                    final var first = chunks.getFirst();
                    final int removed = Math.min(discard, first.length());
                    if (removed == first.length()) {
                        chunks.removeFirst();
                    } else {
                        first.delete(0, removed);
                    }
                    discard -= removed;
                    tailLength -= removed;
                }
            }
            copy(fragment, start, fragment.length());
            tailLength += added;
        }

        private void copy(final String source, final int start, final int end) {
            int offset = start;
            while (offset < end) {
                if (chunks.isEmpty() || chunks.getLast().length() == CHUNK_SIZE) {
                    chunks.addLast(new StringBuilder(CHUNK_SIZE));
                }
                final var last = chunks.getLast();
                final int count = Math.min(end - offset, CHUNK_SIZE - last.length());
                last.append(source, offset, offset + count);
                offset += count;
            }
        }

        private Entry snapshot() {
            if (cached == null) {
                final var output = new StringBuilder(length());
                for (final var chunk : chunks) {
                    output.append(chunk);
                }
                if (truncated) {
                    output.append(TRUNCATED);
                }
                cached = new Entry(
                        metadata.name(),
                        metadata.args(),
                        output.toString(),
                        metadata.failed(),
                        metadata.pending(),
                        metadata.elapsedMs());
            }
            return cached;
        }
    }

    /** @return the highest recorded ordinal, or -1 when empty. */
    public long latestOrdinal() {
        return latest;
    }

    /**
     * @return the highest ordinal ever recorded, even if it was evicted since;
     *     lets the UI tell "captured then evicted" apart from "never captured".
     */
    public long maxOrdinalSeen() {
        return maxOrdinalSeen;
    }

    /** @return the configured per-entry output cap (characters). */
    public int maxOutputChars() {
        return maxOutputChars;
    }

    /** @return how many distinct tool calls are currently retained. */
    public int size() {
        return entries.size();
    }

    /** @return total characters currently retained across all entries (truncation markers included). */
    public long totalChars() {
        return totalChars + captureChars;
    }
}
