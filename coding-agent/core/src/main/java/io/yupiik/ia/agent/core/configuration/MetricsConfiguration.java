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

@JsonModel
public record MetricsConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Show model request counts, reasoning time, tool time, and output tokens per second for each turn. On by "
                                + "default.")
        boolean showPerTurn,

        @Property(defaultValue = "true", documentation = "Show cumulative metrics for the session. On by default.")
        boolean showSessionTotals,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.MetricsDisplayMode.COMPACT",
                documentation =
                        "How to display metrics: `compact` (default) uses one line per turn; `full` uses more detailed labels.")
        MetricsDisplayMode displayMode) {}
