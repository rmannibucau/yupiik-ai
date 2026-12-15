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
public record SessionCleanConfiguration(
        @Property(
                defaultValue = "15",
                documentation =
                        "Delete sessions inactive for more than this many days. Defaults to 15 days. Set to `0` or less to disable the "
                                + "age criterion. Startup cleanup uses age alone; explicit maintenance requires both age and size to match when "
                                + "both are set.")
        int retentionDays,

        @Property(
                defaultValue = "null",
                documentation =
                        "Optional minimum session size for explicit cleanup, such as `1M`. A session must exceed this size. YCA counts "
                                + "owned regular files, including artifacts and sidecars, uses the actual size of compressed files, and does not "
                                + "follow symbolic links. Without any criteria, nothing is deleted. The selected session and sessions written "
                                + "within the last 24 hours are protected.")
        String biggerThan) {}
