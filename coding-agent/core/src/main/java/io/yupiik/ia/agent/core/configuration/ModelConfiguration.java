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
public record ModelConfiguration(
        @Property(
                documentation =
                        "Model and request settings for summarizing older history. Use the actual model ID in `name`, not a variant "
                                + "name. `reasoningEffort=none` disables reasoning where supported; `maxTokens` and `temperature` tune the "
                                + "request. A blank name falls back to the provider model.")
        ModelVariantConfiguration compact,

        @Property(
                documentation =
                        "Model and request settings for pruning history. Use a model ID in `name`. Leave it blank to use the compaction "
                                + "model, then the provider model. The same tuning fields as `compact` apply.")
        ModelVariantConfiguration prune,

        @Property(
                documentation =
                        "Model and request settings for extracting and rewriting saved memory. Use a model ID in `name`. Leave it blank "
                                + "to use the compaction model, then the provider model. The same tuning fields as `compact` apply.")
        ModelVariantConfiguration memory,

        @Property(
                documentation =
                        "Optional model and request settings for generating session titles. Title generation requires a concrete model "
                                + "in the selected provider's `backgroundModelOverrides.title`; a blank name, `default`, or `inherit` disables "
                                + "it. The global `yca.model.title` is not a fallback.")
        ModelVariantConfiguration title) {

    /** Compatibility constructor for the compact/prune/memory background paths. */
    public ModelConfiguration(
            final ModelVariantConfiguration compact,
            final ModelVariantConfiguration prune,
            final ModelVariantConfiguration memory) {
        this(compact, prune, memory, null);
    }

    /** The model name to use for pruning, defaulting to the compact model name when blank. */
    public String resolvedPrune() {
        return modelName(prune, compact);
    }

    /** The model name to use for memory writes, defaulting to the compact model name when blank. */
    public String resolvedMemory() {
        return modelName(memory, compact);
    }

    /** The compact tuning (may be null when unset). */
    public ModelVariantConfiguration compactTuning() {
        return compact;
    }

    /** The prune tuning, defaulting to the compact tuning when the prune one is unset. */
    public ModelVariantConfiguration pruneTuning() {
        return prune == null ? compact : prune;
    }

    /** The memory tuning, defaulting to the compact tuning when the memory one is unset. */
    public ModelVariantConfiguration memoryTuning() {
        return memory == null ? compact : memory;
    }

    private static String modelName(final ModelVariantConfiguration primary, final ModelVariantConfiguration fallback) {
        if (primary != null && modelName(primary.name()) != null) {
            return primary.name();
        }
        if (fallback != null && modelName(fallback.name()) != null) {
            return fallback.name();
        }
        return "";
    }

    /**
     * The effective background model name for a configured variant, or null when the variant is
     * unset or carries only the default placeholder ({@code name} defaults to {@code "default"} on
     * the shared {@link ModelVariantConfiguration}, which must not be mistaken for a real model).
     */
    private static String modelName(final String name) {
        if (name == null || name.isBlank() || "default".equals(name.strip())) {
            return null;
        }
        return name.strip();
    }
}
