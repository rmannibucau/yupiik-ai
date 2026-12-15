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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.nio.file.Path;

@JsonModel
public record MemoryConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Learn reusable information from conversations and save it for future sessions. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.MemoryMode.AUTO",
                documentation =
                        "When to write newly learned information to disk. `auto` (default) chooses `lazy` if extraction uses the same "
                                + "model as the current turn, else `full`. `lazy` writes at task milestones or session close; `full` also runs "
                                + "periodically. Writes affect future sessions, not the current session's system instructions.")
        MemoryMode mode,

        @Property(
                defaultValue = "2000",
                documentation =
                        "Maximum characters of saved memory included in system instructions. Defaults to 2,000, subject to `maxRatio` "
                                + "and the minimum effective size.")
        int maxChars,

        @Property(
                defaultValue = "0.2",
                documentation =
                        "Maximum fraction of the effective system prompt budget reserved for memory. Defaults to `0.2` (20%), subject "
                                + "to `maxChars`. `0` uses `maxChars` alone. If fewer than 1,000 characters are available, YCA skips both memory "
                                + "inclusion and extraction.")
        double maxRatio,

        @Property(
                defaultValue = "true",
                documentation =
                        "Periodically ask the compaction model to consolidate project memory after it exceeds 64 KiB. On by default. "
                                + "YCA keeps `MEMORY.md.bak` and discards rewrites that save less than 20%.")
        boolean compactEnabled,

        @Property(
                defaultValue = "1000",
                documentation =
                        "Minimum characters of new user and assistant text before end-of-turn extraction. Defaults to 1,000. "
                                + "Session-close extraction ignores the minimum but still skips text already processed.")
        int extractMinChars,

        @Property(
                defaultValue = "200",
                documentation =
                        "Maximum saved bullets per memory file. Defaults to 200 for each of the user and project files. YCA trims the "
                                + "file without a model call and includes only relevant bullets in system instructions.")
        int maxLines,

        @Property(
                defaultValue = "50",
                documentation =
                        "Maximum protected priority-5 bullets per memory file. Defaults to 50. Above the limit, YCA lowers the oldest "
                                + "protected bullet to priority 4 before normal trimming. `0` removes this protected-bullet limit.")
        int maxKeepLines,

        @Property(
                defaultValue = "2",
                documentation =
                        "Importance of a bullet with no recorded priority. Defaults to 2 on a scale of 1-5, with 5 reserved for "
                                + "explicit keep directives. Priority affects selection and which bullets are removed first.")
        int defaultPriority,

        @Property(
                defaultValue = "3",
                documentation =
                        "Completed user turns between periodic extraction runs in `full` mode. Defaults to 3. `0` or less disables "
                                + "periodic extraction, not task milestones or session-close extraction. Skipped text remains eligible next time.")
        int extractEveryTurns,

        @Property(
                defaultValue = "true",
                documentation =
                        "Extract memory when a task item becomes complete or cancelled, even before the periodic interval elapses. On "
                                + "by default.")
        boolean extractOnTodosDone,

        @Property(
                defaultValue = "true",
                documentation =
                        "Allow automatic model calls to extract memory, including at session close. On by default. Turning off still "
                                + "allows reads and explicit writes; `/memory` cannot override this runtime restriction.")
        boolean automaticExtractionEnabled,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Optional absolute directory for storing project memory outside the project. Each working directory gets a "
                                + "separate child named by its SHA-256 hash, holding `MEMORY.md`, backups, and compaction state. Blank keeps "
                                + "project-local storage under `.yca/memory`. This changes storage only; it does not restrict filesystem access "
                                + "or publish knowledge.")
        String projectMemoryRoot) {
    public MemoryConfiguration {
        projectMemoryRoot = projectMemoryRoot == null ? "" : projectMemoryRoot;
        if (!projectMemoryRoot.isBlank()) {
            final var path = Path.of(projectMemoryRoot);
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException("memory.projectMemoryRoot must be absolute");
            }
            projectMemoryRoot = path.normalize().toString();
        }
    }

    /** Source-compatible coding defaults for integrations constructing the legacy configuration. */
    public MemoryConfiguration(
            final boolean enabled,
            final MemoryMode mode,
            final int maxChars,
            final double maxRatio,
            final boolean compactEnabled,
            final int extractMinChars,
            final int maxLines,
            final int maxKeepLines,
            final int defaultPriority,
            final int extractEveryTurns,
            final boolean extractOnTodosDone) {
        this(
                enabled,
                mode,
                maxChars,
                maxRatio,
                compactEnabled,
                extractMinChars,
                maxLines,
                maxKeepLines,
                defaultPriority,
                extractEveryTurns,
                extractOnTodosDone,
                true,
                "");
    }
}
