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
import io.yupiik.fusion.framework.build.api.json.JsonProperty;

/**
 * A named tuning preset a user can pick at runtime (eg. {@code idle}, {@code balanced},
 * {@code reasoning}). When a facet is unset it defers to the model default then to the implicit
 * scheme. Highly inspired from the {code variants} concept of opencode.
 */
@JsonModel
public record ModelVariantConfiguration(
        @Property(
                defaultValue = "\"default\"",
                documentation =
                        "Preset name for `/model <model> <variant>`, defaulting to `default`. In a background model block, such as "
                                + "`yca.model.compact`, this is the actual model ID instead of a preset name.")
        String name,

        @Property(
                defaultValue = "null",
                documentation =
                        "Sampling temperature for this preset. Higher values usually increase variation. Omit to keep the model or "
                                + "built-in preset default.")
        Double temperature,

        @JsonProperty("top_p")
        @Property(
                value = "top_p",
                defaultValue = "null",
                documentation =
                        "Cumulative probability cutoff for candidate tokens (`top_p`). Omit to keep the model default.")
        Double topP,

        @JsonProperty("top_k")
        @Property(
                value = "top_k",
                defaultValue = "null",
                documentation =
                        "Limit sampling to the most likely candidate tokens (`top_k`). Omit to keep the model default.")
        Double topK,

        @JsonProperty("max_tokens")
        @Property(
                value = "max_tokens",
                defaultValue = "-1",
                documentation =
                        "Maximum output tokens for this preset. YCA uses `max_completion_tokens` for OpenAI and `max_tokens` elsewhere. "
                                + "Unset, `0`, or negative values use the normal output budget.")
        Integer maxTokens,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Reasoning effort for this preset, such as `low`, `medium`, or `high`. Fills the request only if not already "
                                + "set. Blank uses the model's normal default.")
        String reasoningEffort,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Optional JSON object of extra request fields for this preset, such as `{\"thinking\":{\"type\":\"enabled\"}}`. "
                                + "Fields already set on the request are not replaced. Blank adds nothing.")
        String extra) {}
