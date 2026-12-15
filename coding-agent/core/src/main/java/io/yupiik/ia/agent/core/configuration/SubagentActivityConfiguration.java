/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

@JsonModel
public record SubagentActivityConfiguration(
        @Property(
                defaultValue = "4",
                documentation =
                        "Maximum simultaneous live subagent output panels shown in the web and terminal UIs. Defaults to 4; `0` hides "
                                + "the panels. This does not limit running subagents or change CLI or `run` output.")
        int visibleAgents) {
    public SubagentActivityConfiguration {
        if (visibleAgents < 0) {
            throw new IllegalArgumentException("yca.subagents.activity.visibleAgents must be nonnegative");
        }
    }
}
