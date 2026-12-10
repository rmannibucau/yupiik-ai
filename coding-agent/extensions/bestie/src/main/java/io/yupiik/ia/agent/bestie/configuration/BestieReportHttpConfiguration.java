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
public record BestieReportHttpConfiguration(
        @Property(
                documentation = "Allows the reports serve command to start a local viewer. Off by default."
                        + " Turning this on does not start the viewer or give anyone access to reports.")
        Boolean enabled,

        @Property(documentation = "Loopback address for the local viewer. Defaults to 127.0.0.1.")
        String host,

        @Property(documentation = "Port for the local viewer. Defaults to 6062; use 0 to choose an available port.")
        Integer port) {}
