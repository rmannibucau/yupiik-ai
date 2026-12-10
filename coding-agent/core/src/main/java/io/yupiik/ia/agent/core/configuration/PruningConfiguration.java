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

@JsonModel
public record PruningConfiguration(
        @Property(
                defaultValue = "false",
                documentation =
                        "Prune old tool results automatically at `thresholdPercent`. Off by default: model-driven compression manages "
                                + "ongoing growth, and automatic compaction protects the context limit.")
        boolean enabled,

        @Property(
                defaultValue = "65",
                documentation =
                        "Percentage of the usable context window that triggers automatic pruning when enabled. Defaults to 65%.")
        int thresholdPercent,

        @Property(
                defaultValue = "6",
                documentation =
                        "Minimum number of recent messages to leave untouched. Defaults to 6; protection extends to whole user turns.")
        int keepRecent,

        @Property(
                defaultValue = "2",
                documentation =
                        "Number of recent user turns to leave untouched. Defaults to 2. A turn starts with a user prompt and ends "
                                + "before the next one.")
        int protectTurns,

        @Property(
                defaultValue = "40000",
                documentation =
                        "Estimated tokens of recent tool results to protect, counted backward from the protected turn boundary. "
                                + "Defaults to 40,000.")
        int protectRecentTokens,

        @Property(
                defaultValue = "20000",
                documentation =
                        "Minimum estimated tokens in eligible old tool results before pruning changes the history. Defaults to 20,000 "
                                + "to avoid rewriting history for small savings.")
        int minPruneTokens,

        @Property(
                defaultValue = "2000",
                documentation =
                        "Maximum characters kept from the beginning and end of each old tool result in the first pruning pass. Defaults "
                                + "to 2,000. Set to `0` to skip this pass.")
        int shrinkOutputChars,

        @Property(
                defaultValue = "80",
                documentation =
                        "Maximum characters kept from the beginning and end of old tool results when local shortening is used after a "
                                + "summarizer failure. Defaults to 80.")
        int toolOutputMaxChars,

        @Property(
                defaultValue = "20000",
                documentation =
                        "Maximum characters kept from the beginning and end of a tool result before adding it to the conversation. "
                                + "Defaults to 20,000. Set to `0` for no cap.")
        int ingestionOutputCapChars,

        @Property(
                defaultValue = "true",
                documentation =
                        "Keep only the newest call when the same tool was called with equivalent arguments. Earlier calls are replaced "
                                + "by a short marker before sending history to the model. On by default.")
        boolean deduplicateToolCalls,

        @Property(
                defaultValue = "false",
                documentation =
                        "Replace the arguments of `write_file`, `edit_file`, or `apply_patch` with a short marker when a later read "
                                + "contains the same file. Keep the write confirmation. Off by default.")
        boolean supersedeOverwrittenWrites,

        @Property(
                defaultValue = "true",
                documentation =
                        "Remove arguments from old failed tool calls while keeping their error messages. On by default.")
        boolean purgeFailedToolInputs,

        @Property(
                defaultValue = "4",
                documentation =
                        "Turns to wait before removing the arguments from a failed tool call. Defaults to 4; `0` removes them "
                                + "immediately.")
        int purgeFailedToolInputsTurns,

        @Property(
                defaultValue = "true",
                documentation =
                        "Shorten older delivered subagent results to a line with their session ID, status, and description. On by "
                                + "default.")
        boolean purgeDeliveredSubagents,

        @Property(
                defaultValue = "10",
                documentation =
                        "User turns to wait before shortening a delivered subagent result. Defaults to 10; `0` shortens immediately. "
                                + "The two latest deliveries are always kept verbatim.")
        int purgeDeliveredSubagentsTurns,

        @Property(
                defaultValue = "55",
                documentation =
                        "Percentage of the usable context window at which YCA may suggest wrapping up or compacting, once the other "
                                + "reminder thresholds are met. Defaults to 55%; `0` disables the reminder.")
        int nudgeThresholdPercent,

        @Property(
                defaultValue = "15",
                documentation =
                        "Rounds since the last user message before YCA may show a context usage reminder. Defaults to 15; ignored if "
                                + "`nudgeThresholdPercent` is `0`.")
        int nudgeIterationThreshold,

        @Property(
                defaultValue = "64000",
                documentation =
                        "Suppress reminders below this estimated token count or 90% of the usable window, whichever is smaller. "
                                + "Defaults to 64,000 tokens. Set to `0` for no token minimum.")
        int nudgeMinTokens,

        @Property(
                defaultValue =
                        "\"Context is at ~%USAGE%% of the usable window. Prefer wrapping this step up, or compact soon.\"",
                documentation =
                        "Reminder text below the prune threshold. Placeholders: `%USAGE%` for current usage, `%PRUNE%` for the prune "
                                + "threshold, `%COMPACT%` for the compaction threshold, and `%ACTIONS%` for a `manage_context` suggestion or a "
                                + "hint to wrap up.")
        String nudgeTemplate,

        @Property(
                defaultValue =
                        "\"Context is at ~%USAGE%% and above the prune threshold (%PRUNE%%). Do not start new work - %ACTIONS% now to avoid the hard compaction wall.\"",
                documentation =
                        "Reminder text at or above the prune threshold. Supports the same placeholders as `nudgeTemplate`.")
        String nudgeUrgentTemplate) {}
