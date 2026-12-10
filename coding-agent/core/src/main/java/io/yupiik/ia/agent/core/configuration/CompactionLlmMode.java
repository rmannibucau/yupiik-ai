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
import java.util.Locale;

/**
 * Compaction LLM mode selector ({@code yca.compaction.mode}, per-provider
 * {@code providers.<id>.compaction.mode}). The tri-state keeps the explicit per-provider opt-out
 * of a global {@code NO_LLM} expressible: a plain Boolean cannot, because the configuration
 * framework materializes a default-filled per-provider block, binding an absent Boolean to
 * {@code false} and making it indistinguishable from an explicit opt-out.
 */
@JsonModel
public enum CompactionLlmMode {
    @Property(documentation = "Inherit the global mode for a provider. At the global level, use `llm`.")
    AUTO,

    @Property(
            documentation =
                    "Summarize older messages with a model. YCA tries `backgroundModelOverrides.compact`, then `yca.model.compact`, "
                            + "then the session model.")
    LLM,

    @Property(
            documentation =
                    "Shorten history locally without model calls, including during automatic or manual compaction and recovery from "
                            + "context overflow.")
    NO_LLM;

    /** Parses the configuration string; blank/unrecognized values inherit (AUTO). */
    public static CompactionLlmMode fromConfigurationString(final String value) {
        if (value == null || value.isBlank()) {
            return AUTO;
        }
        return switch (value.strip().toLowerCase(Locale.ROOT).replace('-', '_')) {
            case "llm", "on", "true" -> LLM;
            case "no_llm", "off", "false" -> NO_LLM;
            default -> AUTO;
        };
    }

    /** Whether this (already-resolved) mode means LLM-free compaction; AUTO resolves to the LLM behavior. */
    public boolean llmFree() {
        return this == NO_LLM;
    }
}
