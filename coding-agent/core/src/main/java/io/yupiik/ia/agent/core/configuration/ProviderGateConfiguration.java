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
 * Per-provider compaction-gate budget override. Every field is nullable: a value below zero (the
 * default) inherits the global {@link GateConfiguration} value of the {@link CompactionConfiguration}.
 * See {@link GateConfiguration} for the field meaning.
 */
@JsonModel
public record ProviderGateConfiguration(
        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum summarizer attempts before automatic compaction reports that it cannot shorten the context"
                                + " further. Set to 0 to disable the gate. Omit it or use a negative value to inherit"
                                + " yca.compaction.gate.maxAttempts.")
        Integer maxAttempts,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Time in milliseconds automatic compaction can spend before reporting failure, even if attempts remain."
                                + " Set to 0 for no time limit. Omit it or use a negative value to inherit"
                                + " yca.compaction.gate.maxDurationMs.")
        Integer maxDurationMs) {}
