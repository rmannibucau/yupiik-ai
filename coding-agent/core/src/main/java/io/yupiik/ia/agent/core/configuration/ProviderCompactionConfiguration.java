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
 * Per-provider overrides of the compaction resilience knobs. A null/non-positive field inherits the
 * global {@link CompactionConfiguration} / {@link LlmConfiguration} value, so an unset block keeps
 * the historical behavior. Each group ({@code buffer}, {@code gate}, {@code summarizer},
 * {@code speculative}, {@code tail}, {@code contextLimit}) is a nullable record whose per-field
 * management mirrors the global shape: a null field inside a group inherits the global value.
 */
@JsonModel
public record ProviderCompactionConfiguration(
        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum attempts to summarize history when a retryable error occurs. The default (-1), like 0, uses the"
                                + " global attempt limit. The automatic compaction coordinator checks yca.compaction.retriesMaxAttempts"
                                + " first, then yca.llm.retriesMaxAttempts.")
        int retriesMaxAttempts,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Starting delay in milliseconds between summarizer attempts. Retries increase the delay and add a small"
                                + " random variation. Use 0 or a negative value (default -1) to inherit yca.llm.retriesBaseDelayMs.")
        int retriesBaseDelayMs,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Requests per minute allowed by YCA for the summarizer. Use 0 or a negative value (default -1) to inherit"
                                + " yca.llm.rateLimitRequestsPerMinute.")
        int rateLimitRequestsPerMinute,

        @Property(
                defaultValue = "null",
                documentation =
                        "Whether to try the provider's main model once after a dedicated summarizer runs out of retries on a"
                                + " temporary failure. Does not apply to context-size errors. If unset, uses"
                                + " yca.compaction.fallbackToMainModel.")
        Boolean fallbackToMainModel,

        @Property(
                documentation =
                        "When to shorten history in buffer mode. Fields left unset use yca.compaction.buffer settings.")
        ProviderBufferConfiguration buffer,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.CompactionLlmMode.AUTO",
                documentation =
                        "How YCA shortens history for this provider: auto (default) uses yca.compaction.mode, llm uses a model,"
                                + " and no_llm shortens history without a model.")
        CompactionLlmMode mode,

        @Property(
                documentation =
                        "Attempt and time limits for automatic compaction. Fields left unset use yca.compaction.gate settings.")
        ProviderGateConfiguration gate,

        @Property(
                documentation =
                        "How much recent history compaction keeps as written, and when long entries are shortened. Fields left"
                                + " unset use yca.compaction.tail settings.")
        ProviderTailConfiguration tail,

        @Property(
                documentation = "Limits on the text sent to the model that summarizes history. Fields left unset use"
                        + " yca.compaction.summarizer settings.")
        ProviderSummarizerConfiguration summarizer,

        @Property(
                documentation =
                        "Whether and when to prepare a summary in the background before automatic compaction is due. Fields left"
                                + " unset use yca.compaction.speculative settings.")
        ProviderSpeculativeConfiguration speculative,

        @Property(
                documentation =
                        "Context sizes at which YCA prompts the model to compress history. Fields left unset use"
                                + " yca.compress.contextLimit settings.")
        ProviderContextLimit contextLimit) {}
