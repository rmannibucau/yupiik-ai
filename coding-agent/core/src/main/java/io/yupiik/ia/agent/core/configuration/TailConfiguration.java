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

/**
 * Kept-tail / verbatim-recent-segment knobs of the automatic compaction. The global
 * {@link CompactionConfiguration#tail()} carries the defaults below; the per-provider
 * {@link ProviderTailConfiguration} mirrors the shape with null fields meaning "inherit the global
 * value".
 */
@JsonModel
public record TailConfiguration(
        @Property(
                defaultValue = "0",
                documentation =
                        "Approximate token budget for recent history kept verbatim. `0` (default) uses 25% of the usable window, "
                                + "bounded to 2,000-15,000 tokens. YCA keeps whole turns and does not separate tool calls from their results.")
        int budgetTokens,

        @Property(
                defaultValue = "800",
                documentation =
                        "Maximum characters retained from the beginning and end of each tool call's arguments in the summarizer input. "
                                + "Defaults to 800. Set to `0` to keep full arguments, which can increase the number of summary requests.")
        int toolArgumentsCapChars,

        @Property(
                defaultValue = "500",
                documentation =
                        "Maximum characters retained from the beginning and end of messages in the recent history if it still exceeds "
                                + "the provider's context window after compaction. Defaults to 500.")
        int overflowSpliceChars) {

    /** Default tail budget: 0 means auto-derived from the usable window. */
    public static final int DEFAULT_BUDGET_TOKENS = 0;

    /** Default head+tail cap of tool call arguments in chars (800). */
    public static final int DEFAULT_TOOL_ARGUMENTS_CAP_CHARS = 800;

    /** Default head+tail cap of kept-tail messages in chars (500). */
    public static final int DEFAULT_OVERFLOW_SPLICE_CHARS = 500;

    public TailConfiguration {
        if (budgetTokens < 0) {
            throw new IllegalArgumentException("budgetTokens must be zero or positive");
        }
        if (toolArgumentsCapChars < 0) {
            throw new IllegalArgumentException("toolArgumentsCapChars must be zero or positive");
        }
        if (overflowSpliceChars < 0) {
            throw new IllegalArgumentException("overflowSpliceChars must be zero or positive");
        }
    }
}
