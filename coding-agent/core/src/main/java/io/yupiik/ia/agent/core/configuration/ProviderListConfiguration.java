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
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import java.util.List;
import java.util.Map;

@JsonModel
public record ProviderListConfiguration(
        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Model providers available to YCA. Use $<id>/<model> to select a specific provider and model. If the list"
                                + " is empty, YCA creates a provider named default from the settings in this section.")
        List<ProviderConfiguration> providers,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "ID of the provider to use when no provider is selected. If blank (the default) or unknown, YCA uses the"
                                + " first provider.")
        String defaultProvider,

        // for convenience: when 'providers' is empty these legacy flat scalars (previously at yca.provider.*)
        // are synthesized into a single implicit provider with id "default". They let existing
        // --yca-provider-model / --yca-provider-baseUrl / YCA_PROVIDER_MODEL ... keep working unchanged.
        @Property(
                defaultValue = "\"https://api.openai.com/v1\"",
                documentation =
                        "Endpoint URL for the implicit default provider, used only when no providers are listed. Defaults to"
                                + " https://api.openai.com/v1.")
        String baseUrl,

        @Property(
                defaultValue = "configuration.get(\"OPENAI_API_KEY\").orElse(\"\")",
                documentation =
                        "API key for the implicit default provider, used only when no providers are listed. If unset, uses"
                                + " OPENAI_API_KEY when available; an explicit empty value skips that fallback.")
        String apiKey,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Chat model for the implicit default provider, used only when no providers are listed. Blank by default;"
                                + " no model is selected by this setting.")
        String model,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.llm.ApiFlavor.AUTO",
                documentation =
                        "API for the implicit default provider, used only when no providers are listed. Defaults to auto, which"
                                + " checks the endpoint URL and falls back to Chat Completions.")
        ApiFlavor api,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Total input and output tokens for the implicit default provider, used only when no providers are listed."
                                + " At 0 or below, YCA tries the provider's model metadata, caches the result for a day and falls back to"
                                + " 32,000 tokens.")
        int contextWindow,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Output token limit for the implicit default provider, used only when no providers are listed. At 0 or"
                                + " below, YCA tries the provider's model metadata and falls back to 32,000 tokens before adjusting for the"
                                + " context size.")
        int outputTokens,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum simultaneous requests for the implicit default provider, used only when no providers are listed."
                                + " Use 0 or a negative value to inherit yca.llm.maxConcurrent. Without a positive limit, YCA starts without"
                                + " a fixed cap and can learn one from the provider.")
        int maxConcurrent,

        @Property(
                defaultValue = "300",
                documentation =
                        "HTTP request timeout for the implicit default provider, used only when no providers are listed. Defaults"
                                + " to 300 seconds (5 minutes).")
        int timeoutSeconds,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Hex color for the implicit default provider's label and base hue for its models, used only when no"
                                + " providers are listed. If blank, YCA derives the hue from the provider ID.")
        String color) {

    public String resolvedDefaultProvider() {
        final var explicit = defaultProvider;
        if (explicit != null
                && !explicit.isBlank()
                && providers != null
                && providers.stream().anyMatch(p -> explicit.equals(p.id()))) {
            return explicit;
        }
        if (providers != null && !providers.isEmpty()) {
            final var first = providers.get(0).id();
            return first == null || first.isBlank() ? "default" : first;
        }
        return "default";
    }

    public ProviderConfiguration asSingleProvider() {
        // for convenience, present the legacy flat scalars as an implicit provider named "default"
        return new ProviderConfiguration(
                "default",
                baseUrl == null ? "https://api.openai.com/v1" : baseUrl,
                apiKey == null ? "" : apiKey,
                model == null ? "" : model,
                api,
                contextWindow,
                outputTokens,
                "",
                null,
                List.of(),
                maxConcurrent,
                timeoutSeconds,
                "",
                Map.of(),
                Map.of(),
                color == null ? "" : color,
                new PromptConfiguration("auto"),
                null,
                null,
                null,
                null);
    }
}
