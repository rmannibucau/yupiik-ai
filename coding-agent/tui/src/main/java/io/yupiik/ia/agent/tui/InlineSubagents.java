/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Render-thread-only tool details for registry captures. The child text stays in the registry. */
final class InlineSubagents {
    record Section(String id, String name, String userMarker, String markdown) {}

    private record ToolKey(String childId, long ordinal) {}

    // Runtime ordinals count up from one. Reserve the high half of the positive space for
    // display-only child anchors (negative values already denote collapsed runs).
    private static final long FIRST_CHILD_ORDINAL = 1L << 62;
    private long nextOrdinal = FIRST_CHILD_ORDINAL;
    private final Map<ToolKey, Long> ordinals = new HashMap<>();
    private final ToolOutputStore outputs;
    private Set<String> cleared = Set.of();

    InlineSubagents(final TuiConfiguration.ToolOutputConfiguration limits) {
        outputs = new ToolOutputStore(limits.maxEntries(), limits.maxOutputChars(), limits.maxTotalChars());
    }

    static boolean isChildTool(final long ordinal) {
        return ordinal >= FIRST_CHILD_ORDINAL;
    }

    long displayOrdinal(final String childId, final long ordinal) {
        return ordinal > 0 ? ordinals.computeIfAbsent(new ToolKey(childId, ordinal), ignored -> nextOrdinal++) : -1;
    }

    ToolOutputStore outputs() {
        return outputs;
    }

    boolean visible(final String childId) {
        return !cleared.contains(childId);
    }

    void clear(final Set<String> existing) {
        cleared = Set.copyOf(existing);
        ordinals.clear();
        outputs.clear();
    }

    void retain(final Set<String> children) {
        ordinals.keySet().removeIf(tool -> !children.contains(tool.childId()));
    }

    void onEvent(final AgentEvent event, final UnaryOperator<String> displayPolicy) {
        final var childId = event.subagentId();
        if (!visible(childId)) {
            return;
        }
        switch (event) {
            case AgentEvent.ToolStarted started
            when started.ordinal() > 0 ->
                outputs.record(
                        displayOrdinal(childId, started.ordinal()),
                        new ToolOutputStore.Entry(started.name(), started.args(), "", false, -1));
            case AgentEvent.ToolStream stream
            when stream.ordinal() > 0 -> outputs.append(displayOrdinal(childId, stream.ordinal()), stream.fragment());
            case AgentEvent.ToolFilesChanged files
            when files.ordinal() > 0 ->
                outputs.recordFiles(displayOrdinal(childId, files.ordinal()), files.files(), displayPolicy);
            case AgentEvent.ToolFinished finished
            when finished.ordinal() > 0 -> {
                final var ordinal = displayOrdinal(childId, finished.ordinal());
                final var start = outputs.get(ordinal);
                outputs.record(
                        ordinal,
                        new ToolOutputStore.Entry(
                                finished.name(),
                                start == null ? "" : start.args(),
                                finished.output(),
                                !finished.success(),
                                finished.pending(),
                                0));
            }
            default -> {
                // Other child events are already folded into the registry capture.
            }
        }
    }
}
