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

@JsonModel
public record AgentConfiguration(
        @Property(
                required = true,
                documentation =
                        "Unique name used with `/agent <name>`, `--agent <name>`, or an `@<name>` prefix on a prompt.")
        String name,

        @Property(
                required = true,
                documentation =
                        "Instructions for this agent. If the value resolves to an existing regular file, YCA reads the instructions "
                                + "from that file; otherwise it uses the value as inline text.")
        String prompt,

        @Property(
                documentation =
                        "Short description that helps the parent agent decide when to delegate to this agent. Put detailed instructions "
                                + "in `prompt`.")
        String description,

        @Property(
                documentation =
                        "Optional model and request settings for this agent. Use a model ID or `$provider/model` as the name. If "
                                + "omitted, the agent uses the model it would otherwise run with.")
        ModelVariantConfiguration model,

        @Property(
                documentation =
                        "Names of tools this agent may use. Omit to keep all otherwise available tools. Tool permissions and sandbox "
                                + "rules still apply.")
        List<String> tools) {
    public AgentConfiguration(final String name, final String prompt, final List<String> tools) {
        this(name, prompt, null, null, tools);
    }

    public AgentConfiguration(final String name, final String prompt) {
        this(name, prompt, null, null, null);
    }
}
