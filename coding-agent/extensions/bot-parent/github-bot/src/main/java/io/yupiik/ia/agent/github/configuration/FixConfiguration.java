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
package io.yupiik.ia.agent.github.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

/** Trusted host policy, independent of agent context and execution backend. */
@RootConfiguration("github.fix")
public record FixConfiguration(
        @Property(
                defaultValue = "false",
                documentation = "Explicitly enable fixes to existing open pull request heads.")
        boolean enabled,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Comma-separated exact canonical head repository names allowed for fixes; empty denies all. No wildcards. Independent of context code grants.")
        String repositories,

        @Property(
                defaultValue = "false",
                documentation = "Explicitly enable history replay on configured bot-managed pull request heads.")
        boolean replayEnabled,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Comma-separated exact canonical bot-managed head refs in owner/repository:refs/heads/branch form; empty denies all. No wildcards.")
        String replayHeadRefs) {
    public FixConfiguration(final boolean enabled, final String repositories) {
        this(enabled, repositories, false, "");
    }
}
