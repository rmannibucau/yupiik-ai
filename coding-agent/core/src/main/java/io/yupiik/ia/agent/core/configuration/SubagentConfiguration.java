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
public record SubagentConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Make `spawn_subagent` and `check_subagents` available for delegating work. On by default, subject to other "
                                + "tool rules.")
        boolean enabled,

        @Property(
                defaultValue = "4",
                documentation =
                        "Maximum simultaneous subagents across the entire tree of one root session. Defaults to 4. A nonnegative "
                                + "setting on the root provider overrides it; `0` disables subagents. Destination providers separately limit "
                                + "simultaneous requests and can reserve one slot for foreground work.")
        int maxConcurrent,

        @Property(
                defaultValue = "250",
                documentation =
                        "Maximum model rounds per subagent run. Defaults to 250; an unset value uses `yca.llm.maxIterations`. Per-spawn "
                                + "`max_turns` and provider or model limits can impose a smaller cap.")
        Integer maxIterations,

        @Property(
                defaultValue = "false",
                documentation =
                        "Let subagents automatically use alternative models listed in `includes`. Off by default. The same-provider "
                                + "default is allowed independently. Other explicit routes require separate approval even in `yolo` and are "
                                + "rejected if approval is unavailable. Finding a model in the catalog does not authorize using it.")
        boolean allowModelOverride,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Exact `$provider/model` routes eligible for automatic use when `allowModelOverride` is on. An empty list "
                                + "(default) grants no extra routes. This list does not control which models appear in searches.")
        List<String> includes,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Exact `$provider/model` routes unavailable for both discovery and use. Defaults to none. These exclusions add "
                                + "to source and destination provider exclusions and apply even to default or inherited routes. Approval cannot "
                                + "override them.")
        List<String> excludes,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Default subagent model on the current provider. Leave blank to use the parent's exact route. If you choose a "
                                + "different default, the parent's route is no longer automatically allowed. Default and profile selection cannot "
                                + "silently cross providers; a cross-provider route must use `$other/model` and be authorized. All exclusions "
                                + "still apply.")
        String defaultModel,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Default `max_turns` for `spawn_subagent`. A positive value on the calling provider takes precedence. `-1` "
                                + "(default) or `0` leaves the argument unset. This is separate from the child's `maxIterations` cap.")
        int maxTurns,

        @Property(
                defaultValue = "2",
                documentation =
                        "Times the same child can resume after exhausting its model rounds. Defaults to 2. At `0` or less, the parent "
                                + "takes over instead. A resumed run uses the child's `maxIterations` limit, not the initial spawn allowance.")
        int maxContinues,

        @Property(
                documentation =
                        "Display settings for live output from active subagents in the web and terminal UIs. These do not change "
                                + "concurrency or CLI or `run` output.")
        SubagentActivityConfiguration activity) {
    public SubagentConfiguration(
            final boolean enabled,
            final int maxConcurrent,
            final Integer maxIterations,
            final boolean allowModelOverride,
            final List<String> includes,
            final List<String> excludes,
            final String defaultModel,
            final int maxTurns,
            final int maxContinues) {
        this(
                enabled,
                maxConcurrent,
                maxIterations,
                allowModelOverride,
                includes,
                excludes,
                defaultModel,
                maxTurns,
                maxContinues,
                null);
    }

    public SubagentConfiguration(
            final boolean enabled,
            final int maxConcurrent,
            final Integer maxIterations,
            final boolean allowModelOverride,
            final List<String> includes,
            final List<String> excludes,
            final String defaultModel,
            final int maxTurns) {
        this(enabled, maxConcurrent, maxIterations, allowModelOverride, includes, excludes, defaultModel, maxTurns, 2);
    }

    public SubagentConfiguration(
            final boolean enabled,
            final int maxConcurrent,
            final Integer maxIterations,
            final boolean allowModelOverride,
            final List<String> includes,
            final List<String> excludes,
            final String defaultModel) {
        this(enabled, maxConcurrent, maxIterations, allowModelOverride, includes, excludes, defaultModel, -1);
    }

    public SubagentConfiguration {
        includes = includes == null ? List.of() : List.copyOf(includes);
        excludes = excludes == null ? List.of() : List.copyOf(excludes);
        activity = activity == null ? new SubagentActivityConfiguration(4) : activity;
    }
}
