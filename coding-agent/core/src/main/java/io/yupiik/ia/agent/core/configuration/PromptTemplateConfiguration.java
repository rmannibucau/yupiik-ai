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
import java.util.Map;

/**
 * Renders the CLI prompt line with Handlebars.
 *
 * <p>The template is compiled once at startup; the whole configuration is also
 * exposed to the template under the {@code configuration} key so the prompt can
 * render any configured value without additional wiring.</p>
 */
@JsonModel
public record PromptTemplateConfiguration(
        @Property(
                defaultValue =
                        "\"[{{#if mode}}{{#if (eq mode \\\"plan\\\")}}{{lookup colors \\\"accent\\\"}}{{else}}{{lookup colors \\\"success\\\"}}{{/if}}{{{mode}}}{{lookup colors \\\"reset\\\"}}{{/if}}"
                                + "{{#if modelName}}{{#if mode}}@{{/if}}{{lookup colors \\\"model\\\"}}{{{modelName}}}{{lookup colors \\\"reset\\\"}}{{else if providerName}}{{#if mode}}@{{/if}}{{lookup colors \\\"provider\\\"}}{{{providerName}}}{{lookup colors \\\"reset\\\"}}{{/if}}]{{#if acp}} [ACP]{{/if}}"
                                + "{{#if permission}} ({{#if (eq permission \\\"auto\\\")}}{{lookup colors \\\"warning\\\"}}{{else}}{{lookup colors \\\"status\\\"}}{{/if}}{{{permission}}}{{lookup colors \\\"reset\\\"}}){{/if}}{{#if agent}} [{{{agent}}}]{{/if}} "
                                + "{{#if model.contextWindow}}{{#if (lte model.contextPercentage 30)}}{{lookup colors \\\"dim\\\"}}{{else if (lte model.contextPercentage 70)}}{{lookup colors \\\"warning\\\"}}{{else}}{{lookup colors \\\"error\\\"}}{{/if}}{{{model.contextPercentage}}}%{{lookup colors \\\"reset\\\"}}{{/if}}> \"",
                documentation =
                        "Handlebars template for the interactive CLI input prompt. Available fields include `mode`, `modelName`, "
                                + "`model` (`name`, `contextPercentage`, `contextTokens`, `contextWindow`), `permission`, `agent`, `prune`, "
                                + "`compact`, `color`, `colors`, `configuration`, `providerName` (the active provider ID), and the boolean `acp`. "
                                + "The default uses `[mode@model]`, with the provider ID in place of a missing model and an `[ACP]` badge for ACP. "
                                + "On ACP routes, mode, model, `reasoning`, and usage come only from the peer and may be absent. "
                                + "Use double quotes in helper arguments, `{{#if agent}}` to "
                                + "omit an empty segment, `{{systemProperty \"user.name\" \"You\"}}` for JVM properties, and `{{formatDate}}` for "
                                + "local time (or pass a Java time pattern). Use `{{lookup colors \"reset\"}}` after a colored segment so typed "
                                + "input is unstyled. The built-in template ends with a space.")
        String template,

        @Property(
                defaultValue =
                        "java.util.Map.of(\"accent\", \"\\u001b[38;5;141m\", \"success\", \"\\u001b[38;5;114m\", \"error\", \"\\u001b[38;5;203m\", \"warning\", \"\\u001b[38;5;215m\", \"status\", \"\\u001b[38;5;244m\", \"info\", \"\\u001b[38;5;253m\", \"dim\", \"\\u001b[2m\", \"bold\", \"\\u001b[1m\", \"reset\", \"\\u001b[0m\")",
                documentation =
                        "Named ANSI color codes available as `colors` in the input prompt template. The selected model can supply the "
                                + "`model` color at runtime. `colors.provider` is the active provider label's ANSI foreground color when "
                                + "color is enabled and a provider ID is available. `reset` ends a colored segment. "
                                + "Use an empty map for a prompt without palette colors.")
        Map<String, String> colors) {}
