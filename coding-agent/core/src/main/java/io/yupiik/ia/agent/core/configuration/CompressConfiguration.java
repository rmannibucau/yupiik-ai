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
import java.util.List;

/**
 * Model-driven context compression (DCP style): the model calls the {@code compress} tool on
 * closed conversation ranges and writes the replacement summary itself, so compression costs no
 * extra LLM call and the model decides what is safe to drop.
 *
 * <p>Compression is a wire-level view: the session transcript is append-only, blocks only rewrite
 * the messages sent to the provider. It is complementary to the automatic compaction which still
 * guards the model window near its hard limit.
 */
@JsonModel
public record CompressConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Enable the `compress` tool and its guidance so the model can summarize selected parts of the conversation. On "
                                + "by default. Turning this off does not disable automatic compaction.")
        boolean enabled,

        @Property(
                documentation =
                        "Estimated working-context sizes at which YCA suggests or strongly recommends compression. Defaults to 50,000 "
                                + "and 100,000 tokens, respectively. Both limits also accept percentages.")
        ContextLimit contextLimit,

        @Property(
                defaultValue = "15",
                documentation =
                        "Rounds since the last user message before YCA may suggest compression at the soft limit. Defaults to 15. Set "
                                + "to `0` to keep only the hard-limit reminder.")
        int iterationNudgeThreshold,

        @Property(
                defaultValue = "5",
                documentation =
                        "Minimum number of actual model request rounds between hard-limit reminders and after compression. Defaults to "
                                + "5. Context previews do not count as rounds.")
        int nudgeFrequency,

        @Property(
                defaultValue = "true",
                documentation =
                        "When on (the default), raise the hard reminder threshold by the size of active compressed summaries. This only "
                                + "changes when YCA prompts the model: summaries still use real context space, and the automatic compaction limit "
                                + "is unchanged.")
        boolean summaryBuffer,

        @Property(
                defaultValue = "false",
                documentation = "Copy user messages from a compressed range into its summary verbatim. Off by default.")
        boolean protectUserMessages,

        @Property(
                defaultValue = "false",
                documentation =
                        "Copy the contents of `<protect>...</protect>` blocks from a compressed range into its summary. Off by default.")
        boolean protectTags,

        @Property(
                defaultValue = "java.util.List.of(\"spawn_subagent\", \"skill\", \"write_todo\")",
                documentation =
                        "Tools whose results are copied verbatim into a summary when their messages are compressed. Defaults to "
                                + "`spawn_subagent`, `skill`, and `write_todo`.")
        List<String> protectedTools,

        @Property(
                defaultValue = "false",
                documentation =
                        "Prevent compression from covering the most recent user turns. Off by default; set `turnProtectionTurns` to "
                                + "control how many are protected.")
        boolean turnProtection,

        @Property(
                defaultValue = "4",
                documentation =
                        "Number of most recent user turns to protect when `turnProtection` is on. Defaults to 4.")
        int turnProtectionTurns,

        @Property(
                defaultValue = "true",
                documentation =
                        "Remove repeated calls with the same tool and arguments during compression. On by default.")
        boolean deduplicateToolCalls,

        @Property(
                defaultValue = "true",
                documentation =
                        "Remove arguments from older failed tool calls when compression runs. On by default; the age is set by "
                                + "`purgeFailedToolInputsTurns`.")
        boolean purgeFailedToolInputs,

        @Property(
                defaultValue = "4",
                documentation =
                        "Number of turns before compression may remove arguments from a failed tool call. Defaults to 4.")
        int purgeFailedToolInputsTurns) {

    /** The effective soft/hard context limits: the configured record, or the defaults when absent. */
    public ContextLimit resolvedContextLimit() {
        return contextLimit == null ? new ContextLimit(null, null) : contextLimit;
    }
}
