/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

@JsonModel
public record BestieForegroundConfiguration(
        @Property(documentation = "Project ID to use when no project is selected. Must be enabled for foreground use.")
        String defaultProject,

        @Property(
                documentation = "ID of the data policy that governs foreground model access. Required when the"
                        + " foreground section is present.")
        String dataPolicy,

        @Property(
                defaultValue = "false",
                documentation = "Allow explicitly selecting an absolute directory outside"
                        + " task-only project scopes. Off by default.")
        boolean allowCustomProjectDir) {}
