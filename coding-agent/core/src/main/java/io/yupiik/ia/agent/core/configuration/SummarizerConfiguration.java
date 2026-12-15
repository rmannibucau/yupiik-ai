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
 * Summarizer input-cap knobs of the automatic compaction. The global
 * {@link CompactionConfiguration#summarizer()} carries the defaults below; the per-provider
 * {@link ProviderSummarizerConfiguration} mirrors the shape with null fields meaning "inherit the
 * global value".
 */
@JsonModel
public record SummarizerConfiguration(
        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum characters of history per summary request. `0` (default) tries one request if the history, "
                                + "instructions, prior summary, and focus fit with space for the reply and a 20% safety margin; otherwise it uses "
                                + "chunks sized to roughly a quarter of the window. Oversized chunks are halved down to `minChunkChars` as "
                                + "needed.")
        int chunkChars,

        @Property(
                defaultValue = "12000",
                documentation =
                        "Minimum character limit for automatically sized chunks and retries with smaller chunks. Defaults to 12,000 "
                                + "characters.")
        int minChunkChars,

        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum characters of the running summary included in the next summary request. `0` (default) uses half the "
                                + "effective chunk limit.")
        int digestChars,

        @Property(
                defaultValue = "2000",
                documentation =
                        "Maximum characters included per tool result in the summarizer input. Defaults to 2,000. Set to `0` to keep "
                                + "full results.")
        int toolOutputChars) {

    /** Default chunk cap: 0 means auto-derived from the compact model usable window. */
    public static final int DEFAULT_CHUNK_CHARS = 0;

    /** Default floor of the auto-derived chunk cap in chars (12000). */
    public static final int DEFAULT_MIN_CHUNK_CHARS = 12_000;

    /** Default digest cap: 0 means half the effective chunk cap. */
    public static final int DEFAULT_DIGEST_CHARS = 0;

    /** Default per-tool-output cap in chars (2000). */
    public static final int DEFAULT_TOOL_OUTPUT_CHARS = 2_000;

    public SummarizerConfiguration {
        if (chunkChars < 0) {
            throw new IllegalArgumentException("chunkChars must be zero or positive");
        }
        if (minChunkChars < 1) {
            throw new IllegalArgumentException("minChunkChars must be at least 1");
        }
        if (digestChars < 0) {
            throw new IllegalArgumentException("digestChars must be zero or positive");
        }
        if (toolOutputChars < 0) {
            throw new IllegalArgumentException("toolOutputChars must be zero or positive");
        }
    }
}
