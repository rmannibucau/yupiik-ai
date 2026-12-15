/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.nio.file.Path;

@JsonModel
public record BestieProjectConfiguration(
        @Property(
                required = true,
                documentation = "Local directory of the project. Relative paths are relative to"
                        + " the Bestie process working directory.")
        String path,

        @Property(
                defaultValue = "false",
                documentation = "Allow selecting this project in interactive Bestie"
                        + " sessions. Off by default; does not affect task access.")
        boolean foreground) {
    public Path directory() {
        return Path.of(CodingAgentConfiguration.expandHome(path));
    }
}
