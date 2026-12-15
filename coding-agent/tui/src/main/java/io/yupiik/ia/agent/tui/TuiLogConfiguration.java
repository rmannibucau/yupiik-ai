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
package io.yupiik.ia.agent.tui;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/**
 * Per-level colors of the captured log regions ({@code yca.tui.log.<level>.color}).
 * Every JUL level (SEVERE, WARNING, INFO, CONFIG, FINE, FINER, FINEST) has its
 * own color so each severity keeps a distinct hue next to the user (primary) and
 * assistant (accent) turns.
 */
@JsonModel
public record TuiLogConfiguration(
        @Property(documentation = "Color for SEVERE messages. By default, uses the theme's error color.")
        TuiLogLevelConfiguration severe,

        @Property(documentation = "Color for WARNING messages. By default, uses the theme's warning color.")
        TuiLogLevelConfiguration warning,

        @Property(documentation = "Color for INFO messages. By default, uses the theme's info color.")
        TuiLogLevelConfiguration info,

        @Property(documentation = "Color for CONFIG messages. By default, uses the theme's info color.")
        TuiLogLevelConfiguration config,

        @Property(
                documentation =
                        "Color for FINE messages. By default, blends the info color 25% toward the panel background.")
        TuiLogLevelConfiguration fine,

        @Property(
                documentation =
                        "Color for FINER messages. By default, blends the info color 40% toward the panel background.")
        TuiLogLevelConfiguration finer,

        @Property(
                documentation =
                        "Color for FINEST messages. By default, blends the info color 55% toward the panel background.")
        TuiLogLevelConfiguration finest) {}
