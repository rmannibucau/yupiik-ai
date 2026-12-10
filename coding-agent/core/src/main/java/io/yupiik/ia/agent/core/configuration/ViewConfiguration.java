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
import io.yupiik.ia.agent.core.shell.DiffViewMode;

@JsonModel
public record ViewConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.core.shell.DiffViewMode.AUTO",
                documentation =
                        "Default diff layout across CLI, terminal UI, and web: `AUTO` (default) adapts to the available space, "
                                + "`SIDE_BY_SIDE` shows columns, and `SIMPLE` shows one column. Collapsing tool details keeps diffs visible; "
                                + "hiding tool output hides them. Use `/diff-view` to change the current session.")
        DiffViewMode diffViewMode) {}
