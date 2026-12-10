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

@JsonModel
public record TuiTranscriptConfiguration(
        @Property(
                defaultValue = "10000000L",
                documentation =
                        "Maximum characters kept in the terminal UI's in-memory transcript. Defaults to 10,000,000; nonpositive"
                                + " values use the default. The oldest content is trimmed first. This does not set a limit on saved session"
                                + " history.")
        long maxHistoryCharacters) {}
