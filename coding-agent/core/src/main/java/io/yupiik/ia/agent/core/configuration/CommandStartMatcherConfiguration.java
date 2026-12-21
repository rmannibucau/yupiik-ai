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
public record CommandStartMatcherConfiguration(
        @Property(
                documentation =
                        "Exact tokens that must start a command segment, such as `[git,status]` or `[java,-version]`. A prefix of a "
                                + "token does not count: `git diff` does not match `git difftool`.")
        CommandOptionsConfiguration commandStart,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Option patterns that reject a match. For example, `[-i]` excludes `sed -i`, and `--output` also matches "
                                + "`--output=out.txt`. Patterns with multiple tokens must appear consecutively. Defaults to no exclusions.")
        List<CommandOptionsConfiguration> excludeOptions,

        @Property(documentation = "Optional strict grammar for the arguments after the command prefix.")
        CommandArgumentsConfiguration arguments,

        @Property(defaultValue = "false", documentation = "Do not count this rule as exploration coverage.")
        boolean ignoreCoverage) {
    public CommandStartMatcherConfiguration(
            final CommandOptionsConfiguration commandStart, final List<CommandOptionsConfiguration> excludeOptions) {
        this(commandStart, excludeOptions, null, false);
    }
}
