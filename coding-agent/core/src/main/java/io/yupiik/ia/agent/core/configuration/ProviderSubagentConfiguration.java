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
public record ProviderSubagentConfiguration(
        @Property(
                defaultValue = "null",
                documentation =
                        "Allow automatic selection of an alternative model only when the effective includes list authorizes it."
                                + " If unset, uses yca.subagents.allowModelOverride (false by default). Turning this off does not block the"
                                + " allowed same-provider default model or hide models from discovery.")
        Boolean allowModelOverride,

        @Property(
                documentation =
                        "Exact $provider/model routes that a sub-agent can select automatically when model overrides are enabled."
                                + " If unset, uses the global includes list. An empty list authorizes no alternatives. This list does not"
                                + " filter model discovery.")
        List<String> includes,

        @Property(
                documentation =
                        "Exact $provider/model routes to block from discovery and sub-agent use. These are added to the global"
                                + " and other applicable providers' exclusions. The block applies even to default models and cannot be"
                                + " bypassed by approval or session grants.")
        List<String> excludes,

        @Property(
                documentation =
                        "Default sub-agent model on this provider, subject to exclusions and administrative limits. If unset,"
                                + " uses the global defaultModel; blank keeps the parent model. Setting a different default removes the"
                                + " parent's automatic allowance. Bare names stay on this provider. Choosing another provider requires an"
                                + " explicit $other/model route and authorization.")
        String defaultModel,

        @Property(
                defaultValue = "1",
                documentation =
                        "Maximum nesting depth of sub-agents. The default, 1, allows only direct children of the main agent."
                                + " Nested agents stay on this provider and cannot gain permissions or tools beyond their parent's limits.")
        Integer maxDepth,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Default max_turns for sub-agents started by a caller on this provider, regardless of the child's"
                                + " destination provider. Use 0 or a negative value (default -1) to inherit yca.subagents.maxTurns. This"
                                + " does not change the child's hard iteration limit.")
        int maxTurns,

        @Property(
                defaultValue = "null",
                documentation =
                        "Maximum sub-agents running at once across a root session and all its descendants. Use 0 to disable"
                                + " sub-agents, a positive number to set the cap, or leave it unset or negative to inherit"
                                + " yca.subagents.maxConcurrent. This is separate from the destination provider's request limit.")
        Integer maxConcurrent) {
    public ProviderSubagentConfiguration(
            final Boolean allowModelOverride,
            final List<String> includes,
            final List<String> excludes,
            final String defaultModel,
            final Integer maxDepth,
            final int maxTurns) {
        this(allowModelOverride, includes, excludes, defaultModel, maxDepth, maxTurns, null);
    }

    public ProviderSubagentConfiguration(
            final Boolean allowModelOverride,
            final List<String> includes,
            final List<String> excludes,
            final String defaultModel,
            final Integer maxDepth) {
        this(allowModelOverride, includes, excludes, defaultModel, maxDepth, -1);
    }

    public ProviderSubagentConfiguration {
        maxDepth = maxDepth == null ? 1 : maxDepth;
        if (maxDepth < 1) {
            throw new IllegalArgumentException("Provider subagents.maxDepth must be at least 1.");
        }
        includes = includes == null ? null : List.copyOf(includes);
        excludes = excludes == null ? null : List.copyOf(excludes);
    }
}
