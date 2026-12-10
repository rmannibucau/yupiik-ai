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
 * Buffer-mode trigger knobs of the automatic compaction.
 *
 * <p>The global {@link CompactionConfiguration#buffer()} carries the defaults below; the
 * per-provider {@link ProviderBufferConfiguration} mirrors the shape with null fields meaning
 * "inherit the global value".</p>
 */
@JsonModel
public record BufferConfiguration(
        @Property(
                defaultValue = "15",
                documentation =
                        "Percentage of the model's total context window to reserve as headroom, not the percentage at which compaction "
                                + "starts. Defaults to 15%; `minTokens` can require more room.")
        int percent,

        @Property(
                defaultValue = "16000",
                documentation =
                        "Minimum number of tokens to reserve as headroom for automatic compaction. Defaults to 16,000 tokens.")
        int minTokens,

        @Property(
                defaultValue = "90",
                documentation =
                        "Latest point at which automatic compaction can start, as a percentage of the usable context window. Defaults "
                                + "to 90%. Set to `100` to allow the trigger to reach the usable limit, even when the model reserves a large "
                                + "output budget.")
        int safetyPercent) {

    /** Default reserved headroom percentage (15 by default). */
    public static final int DEFAULT_PERCENT = 15;

    /** Default reserved headroom floor in tokens (16000 by default). */
    public static final int DEFAULT_MIN_TOKENS = 16_000;

    /** Default safety cap percentage of the usable window (90 by default). */
    public static final int DEFAULT_SAFETY_PERCENT = 90;

    public BufferConfiguration {
        if (safetyPercent < 1 || safetyPercent > 100) {
            throw new IllegalArgumentException("safetyPercent must be between 1 and 100");
        }
        if (percent < 0) {
            throw new IllegalArgumentException("percent must be zero or positive");
        }
        if (minTokens < 0) {
            throw new IllegalArgumentException("minTokens must be zero or positive");
        }
    }
}
