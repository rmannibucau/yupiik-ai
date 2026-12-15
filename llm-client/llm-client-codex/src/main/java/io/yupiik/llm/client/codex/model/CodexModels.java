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
package io.yupiik.llm.client.codex.model;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.json.JsonProperty;
import java.math.BigDecimal;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The model catalog returned by the ChatGPT Codex backend at {@code /codex/models?client_version=N}.
 * This is a different shape than the public OpenAI {@code {data:[...]}} models endpoint: an array of
 * per-model objects carrying eligibility fields (visibility, supported_in_api, minimal_client_version)
 * that the public endpoint does not expose.
 *
 * @param models the catalog entries.
 */
@JsonModel
public record CodexModels(List<CodexModel> models) {

    /**
     * A single Codex catalog entry carrying the fields relevant to model discovery.
     *
     * @param minimalClientVersion the backend's {@code minimal_client_version} eligibility requirement,
     *     accepted as either a dotted version string ({@code "0.160.0"}) or a legacy numeric array
     *     ({@code [0,160,0]}). It is deliberately an {@link Object} because a single fixed JSON type
     *     cannot decode both representations. Missing/null values impose no version gate; malformed
     *     values exclude only this entry, not the whole catalog. This belongs to the ChatGPT Codex
     *     backend catalog, not the public OpenAI Models API. OpenAI's
     *     <a href="https://github.com/openai/codex/blob/181d051417b3d5a4af558a188897e4c90f8eb5a8/codex-rs/models-manager/models.json">bundled Codex catalog</a>
     *     uses dotted strings; its
     *     <a href="https://github.com/openai/codex/blob/181d051417b3d5a4af558a188897e4c90f8eb5a8/codex-rs/protocol/src/openai_models.rs">catalog model definitions</a>
     *     describe the backend endpoint but do not declare this field.
     */
    @JsonModel
    public record CodexModel(
            @JsonProperty("slug") String slug,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("description") String description,
            @JsonProperty("visibility") String visibility,
            @JsonProperty("supported_in_api") Boolean supportedInApi,
            @JsonProperty("minimal_client_version") Object minimalClientVersion,
            @JsonProperty("context_window") Long contextWindow,
            @JsonProperty("max_context_window") Long maxContextWindow,
            @JsonProperty("default_reasoning_level") String defaultReasoningLevel,
            @JsonProperty("supported_reasoning_levels") List<ReasoningLevel> supportedReasoningLevels) {
        private static final Pattern VERSION = Pattern.compile("([0-9]+)\\.([0-9]+)\\.([0-9]+)");

        /** The model id handed to the Responses API {@code model} field. */
        public String id() {
            return slug;
        }

        /** True when the model is publicly selectable (listed, API-backed and not internal). */
        public boolean selectable() {
            return !Boolean.FALSE.equals(supportedInApi) && "list".equalsIgnoreCase(visibility);
        }

        /**
         * True when this model can be used by a client advertising {@code clientVersion} (the whole
         * part of {@code 0.<clientVersion>.0}). Both supported representations retain the existing
         * major/minor gate: major must be zero and minor must not exceed {@code clientVersion}.
         * The patch is validated but does not affect eligibility.
         */
        public boolean usableWith(final int clientVersion) {
            if (minimalClientVersion == null) {
                return true;
            }

            final List<?> components;
            if (minimalClientVersion instanceof String version) {
                final var matcher = VERSION.matcher(version);
                if (!matcher.matches()) {
                    return false;
                }
                components = List.of(matcher.group(1), matcher.group(2), matcher.group(3));
            } else if (minimalClientVersion instanceof List<?> version) {
                components = version;
            } else {
                return false;
            }

            if (components.isEmpty()) {
                return true;
            }
            if (components.size() > 3) {
                return false;
            }

            try {
                final var major = versionComponent(components.get(0));
                final var minor = components.size() > 1 ? versionComponent(components.get(1)) : 0;
                if (components.size() > 2) {
                    versionComponent(components.get(2));
                }
                return major == 0 && minor <= clientVersion;
            } catch (final IllegalArgumentException | ArithmeticException invalidVersion) {
                return false;
            }
        }

        private static int versionComponent(final Object value) {
            if (value == null) {
                return 0;
            }
            if (!(value instanceof Number) && !(value instanceof String)) {
                throw new IllegalArgumentException("Invalid version component");
            }
            final var component = new BigDecimal(value.toString()).intValueExact();
            if (component < 0) {
                throw new IllegalArgumentException("Negative version component");
            }
            return component;
        }
    }

    /** A reasoning effort advertised by the catalog for a model. */
    @JsonModel
    public record ReasoningLevel(
            @JsonProperty("effort") String effort,
            @JsonProperty("description") String description) {}
}
