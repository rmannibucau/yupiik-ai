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
 * Per-tool output optimization tuning, one field per processor. Absent entries use
 * the built-in defaults and every processor can be individually disabled with its
 * own {@code enabled} flag (default {@code true}): a disabled processor behaves as
 * an identity (passthrough) implementation.
 */
@JsonModel
public record ProcessorOutputConfiguration(
        @Property(
                documentation =
                        "Fallback filter that keeps the beginning and end of output when no other filter applies.")
        GenericProcessorOutputConfiguration generic,

        @Property(documentation = "Filter for filesystem and search commands such as `ls`, `find`, `grep`, and `rg`.")
        FilesystemProcessorOutputConfiguration filesystem,

        @Property(documentation = "Filter for JavaScript and TypeScript tools such as `tsc` and ESLint.")
        JsProcessorOutputConfiguration js,

        @Property(
                documentation =
                        "Filter for JSON responses from commands such as `kubectl`, `docker inspect`, `gh api`, and `aws`.")
        JsonProcessorOutputConfiguration json,

        @Property(
                documentation =
                        "Filter for Kubernetes command output, including `kubectl get` tables and `kubectl logs`.")
        KubectlProcessorOutputConfiguration kubectl,

        @Property(documentation = "Filter for Docker command output, including container lists, images, and logs.")
        DockerProcessorOutputConfiguration docker,

        @Property(documentation = "Filter for Git output, including long file contents and command confirmations.")
        GitProcessorOutputConfiguration git,

        @Property(documentation = "Filter for Maven output, including test reports and stack traces.")
        MavenProcessorOutputConfiguration maven,

        @Property(documentation = "Filter for Gradle output, including warnings and task summaries.")
        GradleProcessorOutputConfiguration gradle,

        @Property(documentation = "Filter for GitHub CLI output, including pull requests, workflow runs, and issues.")
        GhProcessorOutputConfiguration gh,

        @Property(documentation = "Filter for npm, Yarn, and pnpm command output.")
        NpmProcessorOutputConfiguration npm,

        @Property(documentation = "Filter for Prettier formatting output.")
        PrettierProcessorOutputConfiguration prettier) {}
