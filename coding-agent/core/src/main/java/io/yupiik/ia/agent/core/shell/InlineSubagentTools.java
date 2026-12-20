/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied.  See the License for the specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.shell;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.cli.ToolPresenter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Expanded child tool blocks, called under the frontend's event lock. */
final class InlineSubagentTools {
    private static final int MAX_STREAMS = 64;
    private static final int BLOCK_CHARS = 16 * 1024;
    private final LinkedHashMap<Call, Stream> streams = new LinkedHashMap<>();
    private final Consumer<Block> output;

    InlineSubagentTools(final Consumer<Block> output) {
        this.output = output;
    }

    boolean accept(
            final AgentEvent event,
            final ToolOutputVisibility visibility,
            final ToolPresenter presenter,
            final BiFunction<String, String, String> redact,
            final BiFunction<List<String>, String, List<String>> diff) {
        if (event.subagentId() == null) {
            return false;
        }
        final var visible = visibility != ToolOutputVisibility.HIDDEN;
        switch (event) {
            case AgentEvent.ToolStarted t -> {
                final var call = call(t, t.name(), t.ordinal());
                flush(streams.remove(call));
                if (visible) {
                    emit(call, "started", "", false, false);
                    if (t.args() != null && !t.args().isEmpty()) {
                        final var args = redact.apply(t.args(), t.sessionId());
                        final var preview = args.length() <= DiffLayout.MAX_CHARS
                                ? presenter.diff(t.name(), args, DiffLayout.MAX_OUTPUT_LINES)
                                : List.<String>of();
                        body(call, "request", args, false, false);
                        if (!preview.isEmpty()) {
                            emit(
                                    call,
                                    "request preview (not applied)",
                                    String.join("\n", diff.apply(preview, "")),
                                    true,
                                    false);
                        }
                    }
                }
            }
            case AgentEvent.ToolStream t -> {
                if (visible && t.fragment() != null && !t.fragment().isEmpty()) {
                    final var call = call(t, t.name(), t.ordinal());
                    var stream = streams.get(call);
                    if (stream == null) {
                        if (streams.size() >= MAX_STREAMS) {
                            flush(streams.pollFirstEntry().getValue());
                        }
                        stream = new Stream(call);
                        streams.put(call, stream);
                    }
                    stream.append(t.fragment());
                }
            }
            case AgentEvent.ToolFilesChanged t -> {
                final var call = call(t, t.name(), t.ordinal());
                flush(streams.get(call));
                if (visible) {
                    for (final var file : t.files()) {
                        final var path = redact.apply(file.path().toString(), t.sessionId());
                        final var content = file.content();
                        final List<String> lines;
                        if (content == null) {
                            lines = List.of("(content unavailable)");
                        } else if ((content.oldText() != null
                                        && content.oldText().length() > DiffLayout.MAX_CHARS)
                                || content.newText().length() > DiffLayout.MAX_CHARS) {
                            lines = List.of("(diff omitted: content limit)");
                        } else {
                            final var before = redact.apply(content.oldText(), t.sessionId());
                            final var after = redact.apply(content.newText(), t.sessionId());
                            lines = Objects.equals(before, content.oldText())
                                            && Objects.equals(after, content.newText())
                                    ? DiffLayout.between(before, after)
                                    : List.of("(exact diff unavailable: redacted content unavailable)");
                        }
                        final var heading = "applied " + file.kind().name().toLowerCase(Locale.ROOT) + ": " + path;
                        emit(
                                call,
                                "file changes",
                                String.join("\n", diff.apply(List.of(heading), "")) + "\n"
                                        + String.join("\n", diff.apply(lines, path)),
                                true,
                                false);
                    }
                }
            }
            case AgentEvent.ToolDiagnostic t -> {
                final var call = call(t, t.name(), t.ordinal());
                flush(streams.get(call));
                body(call, "diagnostic", t.detail(), true, false);
            }
            case AgentEvent.ToolFinished t -> {
                final var call = call(t, t.name(), t.ordinal());
                final var stream = streams.remove(call);
                flush(stream);
                final var failed = !t.success() && !t.pending();
                if (visible || failed) {
                    emit(call, t.pending() ? "pending" : failed ? "failed" : "done", "", false, failed);
                    var result = t.output();
                    if (result != null
                            && stream != null
                            && stream.prefix != null
                            && result.startsWith(stream.prefix.toString())) {
                        result = result.substring(stream.prefix.length());
                    }
                    if (result != null && !result.isEmpty()) {
                        body(call, "result", result, false, failed);
                    }
                }
                final var diagnostic = t.pending() ? "" : presenter.executionDiagnostic(t.name(), t.output());
                if (!diagnostic.isEmpty()) {
                    body(call, "execution", diagnostic, false, true);
                }
            }
            default -> {
                if (event instanceof AgentEvent.TurnDone
                        || event instanceof AgentEvent.TurnCancelled
                        || event instanceof AgentEvent.SubagentCompleted
                        || event instanceof AgentEvent.SubagentInvocationChanged
                        || event instanceof AgentEvent.Error) {
                    drain(call -> Objects.equals(call.session(), event.sessionId())
                            && Objects.equals(call.id(), event.subagentId()));
                }
                return false;
            }
        }
        return true;
    }

    void flushAvailable() {
        streams.values().forEach(this::flush);
    }

    void drain(final Predicate<Call> filter) {
        final var iterator = streams.entrySet().iterator();
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            if (filter.test(entry.getKey())) {
                flush(entry.getValue());
                iterator.remove();
            }
        }
    }

    private void flush(final Stream stream) {
        if (stream != null && !stream.pending.isEmpty()) {
            stream.publish(stream.pending.length());
        }
    }

    private void body(
            final Call call, final String kind, final String text, final boolean displayOnly, final boolean warning) {
        if (text == null) {
            return;
        }
        for (var start = 0; start < text.length(); ) {
            var end = start + Math.min(BLOCK_CHARS, text.length() - start);
            if (end < text.length()) {
                final var newline = text.lastIndexOf('\n', end - 1);
                end = newline >= start ? newline + 1 : unicodeBoundary(text, end);
            }
            emit(call, kind, text.substring(start, end), displayOnly, warning);
            start = end;
        }
    }

    private void emit(
            final Call call, final String kind, final String body, final boolean displayOnly, final boolean warning) {
        final var tool = (call.ordinal() >= 0 ? "#" + call.ordinal() + " " : "") + call.tool();
        output.accept(
                new Block(call.name(), tool + " " + kind + (body.isEmpty() ? "" : ":\n" + body), displayOnly, warning));
    }

    private static int unicodeBoundary(final String text, final int end) {
        return end < text.length()
                        && Character.isHighSurrogate(text.charAt(end - 1))
                        && Character.isLowSurrogate(text.charAt(end))
                ? end - 1
                : end;
    }

    private static Call call(final AgentEvent event, final String tool, final long ordinal) {
        final var id = event.subagentId();
        final var name = event.subagentName();
        return new Call(
                event.sessionId(),
                id,
                ordinal,
                tool,
                name == null || name.isBlank() ? id.substring(0, Math.min(8, id.length())) : name);
    }

    record Block(String name, String text, boolean displayOnly, boolean warning) {}

    record Call(String session, String id, long ordinal, String tool, String name) {
        // Name is a display label, never a correlation key.
        @Override
        public boolean equals(final Object other) {
            return other instanceof Call call
                    && ordinal == call.ordinal
                    && Objects.equals(session, call.session)
                    && Objects.equals(id, call.id)
                    && Objects.equals(tool, call.tool);
        }

        @Override
        public int hashCode() {
            return Objects.hash(session, id, ordinal, tool);
        }
    }

    private final class Stream {
        private final Call call;
        private final StringBuilder pending = new StringBuilder();
        private StringBuilder prefix = new StringBuilder();

        private Stream(final Call call) {
            this.call = call;
        }

        private void append(final String fragment) {
            if (prefix != null) {
                if (fragment.length() <= BLOCK_CHARS - prefix.length()) {
                    prefix.append(fragment);
                } else {
                    prefix = null; // bounded exact dedup; prefer a repeated result over dropping any data
                }
            }
            for (var start = 0; start < fragment.length(); ) {
                final var end = unicodeBoundary(
                        fragment, start + Math.min(BLOCK_CHARS - pending.length(), fragment.length() - start));
                pending.append(fragment, start, end);
                final var newline = pending.lastIndexOf("\n");
                if (newline >= 0) {
                    publish(newline + 1);
                } else if (pending.length() == BLOCK_CHARS || end < fragment.length()) {
                    publish(pending.length());
                }
                start = end;
            }
        }

        private void publish(final int end) {
            emit(call, "output", pending.substring(0, end), false, false);
            pending.delete(0, end);
        }
    }
}
