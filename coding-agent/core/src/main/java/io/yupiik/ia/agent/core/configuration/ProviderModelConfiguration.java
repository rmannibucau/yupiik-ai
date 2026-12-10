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
 * A per-model configuration entry of a provider. The {@code model} id is matched exactly first,
 * then as a substring of the model name ({@code claude} matches {@code claude-sonnet-5}).
 * Everything is nullable so each facet falls back to the provider default then to the implicit
 * value-based scheme.
 */
@JsonModel
public record ProviderModelConfiguration(
        @Property(
                documentation =
                        "Model ID or substring, for example claude to match claude-sonnet-5. YCA looks for an exact match first,"
                                + " then uses the first matching substring in list order.")
        String model,

        @Property(
                documentation =
                        "Display color and bold setting for this model. Options left unset use the normal provider or list"
                                + " styling.")
        ModelStyleConfiguration style,

        @Property(
                documentation =
                        "Reasoning effort, output token limit, variants and extra request options for this model. Options left"
                                + " unset use provider or built-in defaults.")
        ModelTuningConfiguration behavior,

        @Property(
                defaultValue = "0",
                documentation =
                        "Total input and output tokens for this model. At 0 (the default) or below, YCA uses the provider's"
                                + " setting, then model metadata, then 32,000 tokens.")
        int contextWindow) {}
