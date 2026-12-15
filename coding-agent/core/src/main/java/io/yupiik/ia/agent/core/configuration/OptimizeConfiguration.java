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
 * Tool output optimization settings (rtk style token reduction).
 *
 * <p>Every processor can be individually disabled either globally ({@code disabled},
 * loose command-name matching) or per tool through {@code toolOutputs.<tool>.enabled}
 * (default {@code true}): a disabled processor behaves as an identity (passthrough)
 * implementation, so no processor error ever surfaces from a disabled path.</p>
 */
@JsonModel
public record OptimizeConfiguration(
        @Property(
                defaultValue = "true",
                documentation = "Shorten and filter tool output before sending it to the model. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "400",
                documentation =
                        "Maximum lines the fallback filter keeps from the beginning and end of output. Defaults to 400.")
        int genericMaxLines,

        @Property(
                defaultValue = "20",
                documentation =
                        "Maximum file or test entries shown in a filtered result before truncation. Defaults to 20.")
        int maxEntries,

        @Property(
                defaultValue = "10",
                documentation =
                        "Minimum percentage by which a filtered result must be shorter before YCA uses it instead of the original. "
                                + "Defaults to 10%.")
        int minReductionPercent,

        @Property(
                defaultValue = "true",
                documentation =
                        "Identify the inner command when selecting an output filter for a wrapped command, such as Maven inside "
                                + "`timeout 120 mvn ...`. On by default. Recognized wrappers include `sudo`, `nohup`, `timeout`, `env`, "
                                + "`command`, and shell `-c`. Scripts with multiple commands use the fallback filter. This does not change the "
                                + "command that runs.")
        boolean skipCommandWrapper,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Processor or tool names to leave unfiltered. Defaults to none. Matching ignores directories, case, and common "
                                + "executable suffixes (`.cmd`, `.exe`, `.sh`).")
        List<String> disabled,

        @Property(
                documentation =
                        "Controls for individual command output filters. Each filter defaults to on; turn one off to leave its output "
                                + "unchanged by that filter.")
        ProcessorOutputConfiguration toolOutputs,

        @Property(
                documentation =
                        "Log-line rules used by Maven and Gradle filters. `excludes` removes matching lines; `includes` keeps a line "
                                + "even if an exclusion matches. The defaults remove routine INFO and debug output while keeping warnings and "
                                + "errors.")
        LogNoiseConfiguration logNoise) {}
