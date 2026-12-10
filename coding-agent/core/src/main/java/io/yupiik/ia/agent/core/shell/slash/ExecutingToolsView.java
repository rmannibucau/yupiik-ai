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
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Shared snapshot view of the current session's tools and those of its active direct children. */
public final class ExecutingToolsView {
    private ExecutingToolsView() {}

    public static String markdown(
            final ConversationTranscript transcript, final SubagentRegistry subagents, final String sessionId) {
        final var rows = new ArrayList<List<String>>();
        append(rows, "main", transcript);
        if (subagents != null && sessionId != null && !sessionId.isBlank()) {
            final var children = subagents.listActive(sessionId).stream()
                    .sorted(Comparator.comparingLong(SubagentRegistry.SubagentState::startedAt)
                            .thenComparing(SubagentRegistry.SubagentState::id))
                    .toList();
            for (final var child : children) {
                final var name = child.name();
                final var source =
                        "subagent: " + (name == null || name.isBlank() ? "" : name + " ") + "[" + child.id() + "]";
                append(rows, source, subagents.transcriptOf(child.id()));
            }
        }
        return rows.isEmpty()
                ? "(no tool executing)"
                : SlashRegistry.table(List.of("ordinal", "source", "tool", "command"), rows);
    }

    private static void append(
            final List<List<String>> rows, final String source, final ConversationTranscript transcript) {
        for (final var tool : transcript.runningToolsSnapshot()) {
            final var command = tool.command() == null || tool.command().isBlank() ? tool.name() : tool.command();
            rows.add(List.of(
                    tool.ordinal() > 0 ? "#" + tool.ordinal() : "",
                    SlashRegistry.cell(source),
                    SlashRegistry.cell(tool.name()),
                    SlashRegistry.cell(command)));
        }
    }
}
