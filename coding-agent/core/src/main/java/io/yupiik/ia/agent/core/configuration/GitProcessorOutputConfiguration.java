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

/** Per-tool tuning for the git output processor. */
@JsonModel
public record GitProcessorOutputConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Shorten Git command output before sending it to the model. On by default; turn off to leave output unchanged "
                                + "by this filter.")
        boolean enabled,

        @Property(
                defaultValue = "8192",
                documentation =
                        "Maximum characters to keep from `git show <rev>:<path>` before showing only the initial complete lines and a "
                                + "hint for reading the rest. Defaults to 8,192. `0` keeps the full content. YCA does not run a second Git "
                                + "command.")
        int maxBlobBytes) {

    /** @return maxBlobBytes value with the record default when the config resolved 0 from an absent entry. */
    public int effectiveMaxBlobBytes() {
        return maxBlobBytes > 0 ? maxBlobBytes : 8192;
    }
}
