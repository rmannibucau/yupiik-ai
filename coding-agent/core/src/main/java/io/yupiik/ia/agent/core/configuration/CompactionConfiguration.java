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
public record CompactionConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Automatically make room in conversation history when usage reaches the compaction threshold. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "0",
                documentation =
                        "Percentage of the usable context window at which automatic compaction starts. `0` (default) instead starts "
                                + "compaction based on reserved headroom, as configured in `buffer`.")
        int thresholdPercent,

        @Property(documentation = "How much room to reserve in the context window when calculating when to compact.")
        BufferConfiguration buffer,

        @Property(
                documentation =
                        "How long YCA tries automatic compaction before pausing a turn and asking you to intervene.")
        GateConfiguration gate,

        @Property(
                documentation =
                        "How much recent history to keep verbatim and how to shorten it if it still does not fit.")
        TailConfiguration tail,

        @Property(
                documentation =
                        "How much history and tool output to send in each request to the model that summarizes older messages.")
        SummarizerConfiguration summarizer,

        @Property(
                documentation =
                        "Whether to start preparing a summary in the background before the compaction threshold is reached.")
        SpeculativeConfiguration speculative,

        @Property(
                defaultValue = "false",
                documentation =
                        "Retry once with the conversation model if the summarizer runs out of retries for network or server errors "
                                + "(HTTP 5xx). Off by default because the conversation model may cost more. A provider can override this setting.")
        boolean fallbackToMainModel,

        @Property(
                defaultValue = "2",
                documentation =
                        "Model attempts per chunk of history, including the first request. Defaults to 2 (one request and one retry for "
                                + "temporary failures). Must be at least 1. This is separate from `yca.llm.retriesMaxAttempts`; oversized inputs "
                                + "are retried with smaller chunks instead. A provider can override this setting.")
        int retriesMaxAttempts,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.CompactionLlmMode.LLM",
                documentation =
                        "`llm` (default) uses a model to summarize older history. `no_llm` only shortens history locally, preserving "
                                + "protection rules and safety limits but producing no summary; it applies to automatic and manual compaction, "
                                + "including recovery from overflow. Global `auto` means `llm`; provider-level `auto` inherits the global mode. "
                                + "An explicit provider mode overrides it. This setting does not re-enable disabled automatic compaction.")
        CompactionLlmMode mode) {

    /** The effective buffer-mode knobs, or the defaults when unset. */
    public BufferConfiguration resolvedBuffer() {
        return buffer == null
                ? new BufferConfiguration(
                        BufferConfiguration.DEFAULT_PERCENT,
                        BufferConfiguration.DEFAULT_MIN_TOKENS,
                        BufferConfiguration.DEFAULT_SAFETY_PERCENT)
                : buffer;
    }

    /** The effective gate budgets, or the defaults when unset. */
    public GateConfiguration resolvedGate() {
        return gate == null
                ? new GateConfiguration(
                        GateConfiguration.DEFAULT_MAX_ATTEMPTS, GateConfiguration.DEFAULT_MAX_DURATION_MS)
                : gate;
    }

    /** The effective tail knobs, or the defaults when unset. */
    public TailConfiguration resolvedTail() {
        return tail == null
                ? new TailConfiguration(
                        TailConfiguration.DEFAULT_BUDGET_TOKENS,
                        TailConfiguration.DEFAULT_TOOL_ARGUMENTS_CAP_CHARS,
                        TailConfiguration.DEFAULT_OVERFLOW_SPLICE_CHARS)
                : tail;
    }

    /** The effective summarizer caps, or the defaults when unset. */
    public SummarizerConfiguration resolvedSummarizer() {
        return summarizer == null
                ? new SummarizerConfiguration(
                        SummarizerConfiguration.DEFAULT_CHUNK_CHARS,
                        SummarizerConfiguration.DEFAULT_MIN_CHUNK_CHARS,
                        SummarizerConfiguration.DEFAULT_DIGEST_CHARS,
                        SummarizerConfiguration.DEFAULT_TOOL_OUTPUT_CHARS)
                : summarizer;
    }

    /** The effective speculative knobs, or the defaults when unset. */
    public SpeculativeConfiguration resolvedSpeculative() {
        return speculative == null
                ? new SpeculativeConfiguration(
                        SpeculativeConfiguration.DEFAULT_POLICY, SpeculativeConfiguration.DEFAULT_START_PERCENT)
                : speculative;
    }

    public CompactionConfiguration {
        if (retriesMaxAttempts < 1) {
            throw new IllegalArgumentException("retriesMaxAttempts must be at least 1");
        }
    }
}
