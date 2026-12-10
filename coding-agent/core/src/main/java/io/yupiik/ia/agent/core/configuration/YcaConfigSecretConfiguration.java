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
import java.util.List;

/**
 * YCA configuration file secret harvesting: the {@code configuration.json} files (global and
 * project-local) whose {@code apiKey} and secret HTTP header values are redacted on the wire.
 */
@JsonModel
public record YcaConfigSecretConfiguration(
        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Configuration files to scan for API keys and sensitive HTTP headers. `~` expands to the user home; relative "
                                + "paths resolve from the working directory. The default empty list scans `.yca/configuration.json` and the "
                                + "user-level `configuration.json` (normally under `~/.yupiik/coding-agent`, or at its overridden location). YCA "
                                + "scans both even if project configuration replaces the user settings.")
        List<String> locations) {}
