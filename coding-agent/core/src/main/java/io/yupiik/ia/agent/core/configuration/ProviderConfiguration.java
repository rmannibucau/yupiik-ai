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
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import java.util.List;
import java.util.Map;

@JsonModel
public record ProviderConfiguration(
        @Property(
                defaultValue = "\"default\"",
                documentation =
                        "Unique provider ID. Use $<id>/<model> to select a model from this provider. The default ID is default.")
        String id,

        @Property(
                defaultValue = "\"https://api.openai.com/v1\"",
                documentation =
                        "Provider endpoint URL. Include the API route, such as /chat/completions, /responses or /messages, to"
                                + " avoid ambiguity. The default is https://api.openai.com/v1. If the route is missing, YCA appends one for"
                                + " the selected API. Model listing normally uses /models in place of the chat route.")
        String baseUrl,

        @Property(
                defaultValue = "configuration.get(\"OPENAI_API_KEY\").orElse(\"\")",
                documentation =
                        "Key used to authenticate with the provider. If unset, uses OPENAI_API_KEY when available; set it to an"
                                + " empty string to skip that fallback.")
        String apiKey,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Default model for chat with this provider. No model is set by default. YCA checks the model when it is"
                                + " needed, so help does not require one.")
        String model,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.llm.ApiFlavor.AUTO",
                documentation =
                        "API to use: auto (default), completions, responses, anthropic, codex, google-interaction or experimental"
                                + " opencode-free. With auto, YCA checks the endpoint URL. The exact host"
                                + " generativelanguage.googleapis.com selects Google Interactions unless the path ends in"
                                + " /openai/chat/completions. YCA uses Chat Completions when it cannot identify the API.")
        ApiFlavor api,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Default total context size for this provider, in tokens (input plus output). A model-specific setting"
                                + " takes priority. At 0 or below, YCA tries the provider's model metadata, caches the result for a day, and"
                                + " falls back to 32,000 tokens. The input budget sets aside room for output: if there is no usable output"
                                + " limit, it reserves one quarter of the window, up to 20,000 tokens.")
        int contextWindow,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Default output token limit for this provider, used by APIs that require it, such as Anthropic. A model's"
                                + " behavior.outputTokens takes priority. At 0 or below, YCA tries the provider's model metadata, caches the"
                                + " result for a day, and falls back to 32,000 tokens before adjusting for the context size. A usable output"
                                + " limit also determines how much context is reserved for output.")
        int outputTokens,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Optional release date (YYYY-MM-DD) for the latest model on this provider. YCA uses it when choosing"
                                + " built-in reasoning presets. Where supported by the OpenAI model family, none is available"
                                + " from 2025-11-13 and xhigh from 2025-12-04.")
        String releaseDate,

        @Property(
                documentation =
                        "Default reasoning levels, variants and request options for this provider's models. Model settings take"
                                + " priority; otherwise YCA uses built-in model-family defaults for settings you leave unset.")
        ModelTuningConfiguration tuning,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Optional display and behavior settings for individual models. An exact model ID match takes priority"
                                + " over the first substring match. The first two listed entries are bold by default.")
        List<ProviderModelConfiguration> models,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum simultaneous requests to this provider. Use 0 or a negative value (default -1) to use"
                                + " yca.llm.maxConcurrent. Without a positive limit, YCA starts without a fixed cap and can learn a limit"
                                + " from a provider's concurrency error.")
        int maxConcurrent,

        @Property(
                defaultValue = "300",
                documentation =
                        "HTTP request timeout for this provider, in seconds. Defaults to 300 seconds (5 minutes).")
        int timeoutSeconds,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Extra options to merge into this provider's model request body as a JSON object, for example"
                                + " {\"reasoning_effort\":\"high\"}. Empty by default.")
        String providerSpecificOptions,

        @Property(
                defaultValue = "java.util.Map.of()",
                documentation =
                        "Extra HTTP headers to send to this provider. No extra headers are set by default. Entries with empty"
                                + " values are skipped; a matching dynamicHeaders entry can take priority.")
        Map<String, String> headers,

        @Property(
                defaultValue = "java.util.Map.of()",
                documentation =
                        "HTTP headers computed for each request from Handlebars templates. Blank results are skipped; other"
                                + " results override matching headers and can replace API-key authorization. The exec helper runs a local"
                                + " command and uses its standard output. Put KEY=VALUE environment entries before the command. In"
                                + " exec_options, ttl=N caches output for N seconds and strip=true or strip=false controls trimming (on by"
                                + " default). Only use trusted commands.")
        Map<String, String> dynamicHeaders,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Hex color for this provider's label and base hue for its models, such as #e0a458. Leave it blank to"
                                + " derive the hue from the provider ID. Individual model styles do not affect the provider label.")
        String color,

        @Property(documentation = "Customize the to-do and planning guidance in the system prompt for this provider.")
        PromptConfiguration prompt,

        @Property(
                documentation =
                        "Settings for which models sub-agents may use, how deeply they may nest and how many may run. Routing"
                                + " settings left unset use the global yca.subagents policy.")
        ProviderSubagentConfiguration subagents,

        @Property(
                documentation =
                        "Choose models for compaction, pruning, memory and title generation. For compact, prune and memory, a"
                                + " bare name uses this provider, $provider/model selects an explicit route, and inherit uses the"
                                + " corresponding global yca.model settings and their fallbacks. A blank name in this section uses this"
                                + " provider's default model. Title generation requires a concrete title.name here (not blank, default or"
                                + " inherit) and has no global fallback.")
        ModelConfiguration backgroundModelOverrides,

        @Property(
                documentation =
                        "Settings for shortening long conversations on this provider, including when to compact, what to keep and"
                                + " how to retry summarization. Settings left unset use their global counterparts.")
        ProviderCompactionConfiguration compaction,

        @Property(
                documentation =
                        "Optional features that YCA handles for this provider, such as session cache keys, Codex usage and shared"
                                + " concurrency. Unlike providerSpecificOptions, this settings block is not copied into the request body.")
        ProviderCapabilities capabilities) {

    /** The effective per-provider compaction overrides: the configured record, or null when absent. */
    public ProviderCompactionConfiguration resolvedCompaction() {
        return compaction;
    }

    /** The effective codex capabilities: the configured record, or empty defaults when absent. */
    public CodexCapabilities codexCapabilities() {
        final var caps = capabilities;
        if (caps == null || caps.codex() == null) {
            return new CodexCapabilities(999, false, false);
        }
        return caps.codex();
    }

    /** The effective OpenAI capabilities: the configured record, or empty defaults when absent. */
    public OpenAICapabilities openaiCapabilities() {
        final var caps = capabilities;
        if (caps == null || caps.openai() == null) {
            return new OpenAICapabilities(null, false);
        }
        return caps.openai();
    }

    /** Whether this provider enables the Codex account usage quota (the /usage command and sidebar gauge). */
    public boolean usageEnabled() {
        return codexCapabilities().enableUsage();
    }

    /** True when the value is the reserved "inherit" keyword (resolves the global yca.model.* chain). */
    public static boolean isInheritKeyword(final String value) {
        return value != null && "inherit".equalsIgnoreCase(value.strip());
    }

    public String resolveApiKey() {
        if (api == ApiFlavor.OPENCODE_FREE
                || (api == null || api == ApiFlavor.AUTO)
                        && ChatRoutes.detectFlavor(baseUrl) == ApiFlavor.OPENCODE_FREE) {
            return "public";
        }
        return apiKey == null ? "" : apiKey;
    }

    /** The todo-guidance mode for this provider: 'auto' when the prompt section is absent or unset. */
    public String todoPrompt() {
        final var p = prompt;
        return p == null || p.todo() == null || p.todo().isBlank() ? "auto" : p.todo();
    }

    /**
     * Whether this provider configures the todo guidance itself, as opposed to inheriting the global
     * {@code yca.todos.guidance}. Blank and {@code auto} both mean unset: {@code auto} is the
     * documented default of {@link PromptConfiguration#todo()} and only asks for the family block.
     * Any other value (verbatim guidance, or {@code false} to opt out) is an explicit choice.
     */
    public boolean todoPromptConfigured() {
        final var p = prompt;
        if (p == null || p.todo() == null || p.todo().isBlank()) {
            return false;
        }
        return !p.todo().trim().equalsIgnoreCase("auto");
    }
}
