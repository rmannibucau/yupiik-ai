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
 * Speaker labels rendered in the terminal transcript headers.
 *
 * <p>This is strictly a UI feature: the labels only decorate the rendered
 * markdown of {@code ConversationTranscript} (the {@code **label**} markers
 * before user/assistant blocks and the TUI turn headers). The LLM conversation
 * is always built from {@code Message} records with the hardcoded roles
 * {@code user}/{@code assistant} and never sees these labels.</p>
 */
@JsonModel
public record LabelsConfiguration(
        @Property(
                defaultValue = "\"{{> logsTemplate}} {{systemProperty \\\"user.name\\\" \\\"You\\\"}}\"",
                documentation =
                        "Handlebars template for the user's terminal transcript label. By default, it shows the shared timestamp prefix "
                                + "and the JVM user name, or `You` if absent. Templates can use `userName`, `modelName`, `model.name`, "
                                + "`model.provider`, `provider` (also `providerName`), `agent`, `mode`, `variant`, the boolean `acp`, "
                                + "`sessionId`, and `configuration`. Use `{{systemProperty "
                                + "\"user.name\" \"You\"}}` to look up a JVM property with a fallback. See `logsTemplate` for time formatting. "
                                + "Labels do not change message roles sent to the model.")
        String userTemplate,

        @Property(
                defaultValue =
                        "\"{{> logsTemplate}} {{#if provider}}{{provider}}{{#if model.name}}::{{/if}}{{/if}}"
                                + "{{#if model.name}}{{model.name}}{{else}}{{#unless provider}}Assistant{{/unless}}{{/if}}{{#if acp}} [ACP]{{/if}}\"",
                documentation =
                        "Handlebars template for the assistant's terminal transcript label. Defaults to the shared timestamp and "
                                + "`provider::model` (or whichever is available), with `Assistant` when neither is known. "
                                + "An ACP route adds an `[ACP]` suffix. ACP mode, model, and variant come only "
                                + "from the peer and may be absent. It uses the same fields and helpers as "
                                + "`userTemplate`. Text and reasoning blocks retain their first visible time on replay. Remove `{{> "
                                + "logsTemplate}}` to omit the shared prefix for this label only.")
        String assistantTemplate,

        @Property(
                defaultValue = "\"{{#if timestampKnown}}[{{formatDate \\\"HH:mm:ss\\\"}}]{{/if}}\"",
                documentation =
                        "Handlebars template for captured log labels and the shared prefix used by the default speaker labels. The "
                                + "default shows `[HH:mm:ss]` when `timestampKnown` is true; older history may have no timestamp. "
                                + "`{{formatDate}}` uses the JVM's local time zone, and `{{formatDate \"yyyy-MM-dd HH:mm:ss\"}}` accepts a Java "
                                + "time format. The template cannot include other templates. An empty value removes the shared prefix; a blank "
                                + "standalone log label displays as `Logs`.")
        String logsTemplate) {

    /** The rendered user label when a template renders blank: the OS user name, else "You". */
    public static String defaultUserLabel() {
        final var name = System.getProperty("user.name");
        return name == null || name.isBlank() ? "You" : name;
    }

    /** The rendered assistant label when a template renders blank. */
    public static String defaultAssistantLabel() {
        return "Assistant";
    }

    /** The rendered log block label when a template renders blank. */
    public static String defaultLogsLabel() {
        return "Logs";
    }
}
