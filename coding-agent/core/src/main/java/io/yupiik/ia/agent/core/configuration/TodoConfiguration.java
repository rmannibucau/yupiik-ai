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
 * Todo list behavior: the guidance injected in the system prompt and what the agent loop does when a
 * turn ends while todos are still open.
 *
 * <p>Todo/plan guidance is primarily tuned per provider ({@code yca.provider.*.prompt.todo});
 * {@link #guidance()} is the global fallback used for the providers that do not set one.
 */
@JsonModel
public record TodoConfiguration(
        @Property(
                documentation =
                        "Default task-list and planning instructions for providers that omit their own `prompt.todo` or set it to "
                                + "`auto`. Unset or `auto` selects instructions based on the provider family. Custom text is appended verbatim; "
                                + "blank or `false` omits the extra guidance.")
        String guidance,

        @Property(
                defaultValue = "false",
                documentation =
                        "Automatically continue a top-level build turn with pending or in-progress tasks. Off by default. This also "
                                + "applies before stopping for exhausted model rounds, a cut-off reply, or an empty reply. It does not apply to "
                                + "subagents or turns that received a new user prompt while running. `maxContinues` limits restarts.")
        boolean continueOnUnfinished,

        @Property(
                defaultValue = "25",
                documentation =
                        "Maximum automatic continuations per turn when enabled. Defaults to 25. Each continuation makes another model "
                                + "request and starts a fresh `yca.llm.maxIterations` window.")
        int maxContinues,

        @Property(
                documentation =
                        "Instructions to send when continuing unfinished work. Blank or unset uses the built-in prompt to act on the "
                                + "next task and finish or cancel work already started. A custom value replaces that instruction entirely. From "
                                + "the second continuation, YCA also asks for a change of strategy.")
        String continuePrompt) {

    /** The continuation instruction to use, or the built-in one when none is configured. */
    public String resolveContinuePrompt(final String builtIn) {
        return continuePrompt == null || continuePrompt.isBlank() ? builtIn : continuePrompt;
    }
}
