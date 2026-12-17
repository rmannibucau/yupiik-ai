/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Locale;

@JsonModel
public enum VaultMode {
    @Property(documentation = "Store credentials in local files without encryption. This is the default.")
    CLEAR,

    @Property(
            documentation =
                    "Use the Linux keyring when available. Use CLEAR only on non-Linux platforms or when libsecret is absent; keyring access errors do not fall back.")
    AUTO,

    @Property(documentation = "Require the Linux Secret Service keyring. Never fall back to clear files.")
    OS;

    public static VaultMode fromConfigurationString(final String value) {
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException invalid) {
            throw new IllegalArgumentException("yca.vault.mode must be AUTO, OS or CLEAR");
        }
    }
}
