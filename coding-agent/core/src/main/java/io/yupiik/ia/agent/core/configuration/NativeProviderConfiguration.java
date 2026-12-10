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
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.llm.ApiFlavor;

@JsonModel
@RootConfiguration("yca.native.provider")
public record NativeProviderConfiguration(
        @Property(
                documentation =
                        "Absolute path to a Unix socket prepared by the launcher for the native provider bridge. Unset disables this "
                                + "transport. Set only in a trusted launcher; this does not set a provider URL or restrict network access.")
        String socket,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.llm.ApiFlavor.COMPLETIONS",
                documentation =
                        "Provider API used on the launcher socket: `COMPLETIONS` (default) or `RESPONSES`. Must match the controller's "
                                + "bridge.")
        ApiFlavor api) {}
