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
package io.yupiik.ia.agent.skillsjar;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

@RootConfiguration("yca.skillsjar")
public record SkillsJarConfiguration(
        @Property(defaultValue = "1048576", documentation = "Maximum uncompressed bytes per skill or resource entry.")
        int maxEntryBytes,

        @Property(defaultValue = "true", documentation = "Enable SkillsJars. Bestie still uses its own allowlist.")
        boolean enabled) {
    public static final int DEFAULT_MAX_ENTRY_BYTES = 1024 * 1024;

    public SkillsJarConfiguration(final int maxEntryBytes) {
        this(maxEntryBytes, true);
    }

    public SkillsJarConfiguration {
        if (maxEntryBytes < 1 || maxEntryBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("SkillsJar entry limit must be positive and below Integer.MAX_VALUE");
        }
    }
}
