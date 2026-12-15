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
public record BuiltinToolsConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Make YCA's built-in tools available, such as `read`, `bash`, `edit_file`, and `skill`. On by default. Turn off "
                                + "to omit the local tool server while retaining configured MCP servers.")
        boolean enabled,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Exact built-in tool names to expose to the model. An empty list (default) includes all enabled built-ins. "
                                + "Listing only the tools you need reduces the tool definitions sent with each model request.")
        List<String> enabledTools,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Exact built-in tool names to hide, even if they appear in `enabledTools`. Defaults to no exclusions.")
        List<String> disabledTools) {

    public boolean keeps(final String name) {
        if (disabledTools != null && disabledTools.contains(name)) {
            return false;
        }
        return enabledTools == null || enabledTools.isEmpty() || enabledTools.contains(name);
    }
}
