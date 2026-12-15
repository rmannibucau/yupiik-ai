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
public record BtwConfiguration(
        @Property(
                defaultValue = "\"\"",
                documentation = "Model used to answer `/btw` side questions. Leave blank to use the provider model.")
        String model,

        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum output tokens for a `/btw` answer. `0` (default) uses the normal provider or model budget, which "
                                + "leaves reasoning models room to think and answer.")
        int maxTokens,

        @Property(
                defaultValue = "200",
                documentation =
                        "Maximum recent conversation messages included with a `/btw` question. Defaults to 200; `0` or less keeps the "
                                + "entire conversation.")
        int maxHistoryMessages,

        @Property(
                defaultValue = "5",
                documentation =
                        "Previous `/btw` question-and-answer pairs included for follow-up questions. Defaults to 5; `0` includes none. "
                                + "These pairs stay in memory and are not saved to disk.")
        int recall,

        @Property(
                defaultValue = "false",
                documentation =
                        "Let `/btw` inspect the project with plan-mode read-only tools. Off by default: it asks the model to answer "
                                + "directly and does not execute tool requests. An attempted tool call is reported so you can retry the question.")
        boolean tools) {}
