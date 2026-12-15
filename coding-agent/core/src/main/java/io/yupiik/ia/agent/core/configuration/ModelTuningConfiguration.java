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
import java.util.List;

/**
 * Tuning defaults of a model (or of a provider when used at the provider level). When a facet is
 * unset the value falls back to the provider default, then to the implicit per-family scheme.
 * Highly inspired from the {code tuning} concept of opencode.
 */
@JsonModel
public record ModelTuningConfiguration(
        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Default reasoning effort for this model, such as `low`, `medium`, or `high`. Used only if the request, "
                                + "provider-specific options, and selected variant leave it unset. Leave blank for no model-specific hint.")
        String reasoningEffort,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.RepairToolCallArgumentsMode.AUTO",
                documentation =
                        "Whether to try to fix malformed tool-call arguments before displaying or saving them. `enabled` always tries; "
                                + "`disabled` never does. `auto` (default) inherits the provider setting and otherwise enables repair for "
                                + "OpenAI-compatible or unknown APIs and Qwen 27B variants.")
        RepairToolCallArgumentsMode repairToolCallArguments,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.InBandToolCallsMode.AUTO",
                documentation =
                        "Whether to turn tool-call markup in reply text into structured tool calls. `auto` (default) checks only when "
                                + "the provider sent no structured calls, `enabled` always checks, and `disabled` never checks. Provider-supplied "
                                + "structured calls take precedence; extracted markup is removed from saved and replayed text.")
        InBandToolCallsMode inBandToolCalls,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.ReasoningFormatMode.AUTO",
                documentation =
                        "How to recognize reasoning embedded in ordinary reply text and remove it before saving or replaying the reply. "
                                + "`auto` (default) handles whole-line GLM/Qwen markers; `deepseek_r1` treats text before the response marker as "
                                + "reasoning; `qwen` also handles unclosed tool-call boundaries. This does not affect separate reasoning fields.")
        ReasoningFormatMode reasoningFormat,

        @Property(
                defaultValue = "false",
                documentation =
                        "Use the end of the reasoning text as the visible answer when the output limit cuts off a reply before any "
                                + "answer appears. Off by default. An explicit `false` can override provider tuning.")
        Boolean forceNonEmptyContent,

        @Property(
                documentation =
                        "Default output token budget for this model when the request does not set one. Omit it or use `0` or less to "
                                + "keep the provider's output token default.")
        Integer outputTokens,

        @Property(
                documentation =
                        "Maximum characters for system instructions with this model. Omit it or use `0` or less to inherit provider "
                                + "tuning, then the global LLM setting, then a context-window-based limit.")
        Integer systemPromptMaxChars,

        @Property(
                documentation =
                        "Consecutive read-only rounds that revisit known results before stopping this model's turn. A negative override "
                                + "allows a warning without a forced stop. Without an override, YCA uses provider tuning or "
                                + "`yca.llm.plateauRounds`.")
        Integer plateauRounds,

        @Property(
                documentation =
                        "Maximum model rounds per turn window. A negative value removes the round limit; `0` or unset inherits provider "
                                + "tuning, then `yca.llm.maxIterations` (250 by default). Other stop conditions still apply.")
        Integer maxIterations,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.PlateauFeedbackMode.NUDGE_2",
                documentation =
                        "Warning before stopping repetitive read-only exploration: `nudge_2` warns two rounds early, `nudge_1` warns "
                                + "one round early, and `none` skips the warning. When no model override applies, use provider tuning or the "
                                + "global default (`nudge_2`).")
        PlateauFeedbackMode plateauFeedback,

        @Property(
                documentation =
                        "Number of read-only rounds that find new information without answering before YCA asks the model to wrap up. A "
                                + "positive value overrides provider and global tuning; otherwise inherit the applicable setting. Set the global "
                                + "limit to `0` to disable reminders when no override applies.")
        Integer explorationNudgeRounds,

        @Property(
                documentation =
                        "Continue automatically after a complete text-only reply if tasks remain unfinished. By default, YCA pauses and "
                                + "asks you to send `continue` unless provider tuning enables continuation. Set `false` to override a provider's "
                                + "`true`.")
        Boolean turnContinuesOnTextEnd,

        @Property(
                documentation =
                        "Maximum consecutive successful repeats of the same call with unchanged output, ignoring dates and timestamps. "
                                + "YCA refuses the next repeat; failures and useful new results reset the count. Omit it or use `0` or less to "
                                + "inherit provider tuning or `yca.tools.repeatSuccessThreshold` (default 3).")
        Integer repeatSuccessThreshold,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Named request presets for this model, selectable with `/model`. If omitted, YCA uses provider presets or "
                                + "built-in presets for the model family.")
        List<ModelVariantConfiguration> variants,

        @Property(
                documentation =
                        "Preset to apply when the session has not selected one. Blank or unknown names use the built-in selection; "
                                + "unknown names log a warning. A selected preset fills unset request fields and takes precedence over the "
                                + "model's `reasoningEffort` if it supplies one.")
        String defaultVariant,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Optional JSON object with extra request fields for this model. Model options take precedence over provider "
                                + "options and fill fields not already set on the request. Blank adds nothing.")
        String providerSpecificOptions,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.BoundaryOnlyRefMode.AUTO",
                documentation =
                        "How messages are labeled for the `compress` tool. `enabled` labels eligible older turns with a range such as "
                                + "`compactIds=A-B`; `disabled` keeps a separate label on each message. `auto` (default) inherits the provider "
                                + "setting and otherwise uses ranges.")
        BoundaryOnlyRefMode compressionBoundaryOnly) {
    public ModelTuningConfiguration(
            final String reasoningEffort,
            final RepairToolCallArgumentsMode repairToolCallArguments,
            final InBandToolCallsMode inBandToolCalls,
            final ReasoningFormatMode reasoningFormat,
            final Boolean forceNonEmptyContent,
            final Integer outputTokens,
            final Integer systemPromptMaxChars,
            final Integer plateauRounds,
            final Integer maxIterations,
            final PlateauFeedbackMode plateauFeedback,
            final Integer explorationNudgeRounds,
            final Boolean turnContinuesOnTextEnd,
            final Integer repeatSuccessThreshold,
            final List<ModelVariantConfiguration> variants,
            final String defaultVariant,
            final String providerSpecificOptions) {
        this(
                reasoningEffort,
                repairToolCallArguments,
                inBandToolCalls,
                reasoningFormat,
                forceNonEmptyContent,
                outputTokens,
                systemPromptMaxChars,
                plateauRounds,
                maxIterations,
                plateauFeedback,
                explorationNudgeRounds,
                turnContinuesOnTextEnd,
                repeatSuccessThreshold,
                variants,
                defaultVariant,
                providerSpecificOptions,
                BoundaryOnlyRefMode.AUTO);
    }
}
