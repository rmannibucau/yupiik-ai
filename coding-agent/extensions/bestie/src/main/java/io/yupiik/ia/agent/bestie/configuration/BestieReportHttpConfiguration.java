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
                documentation =
                        "Starts the local report viewer with bestie serve and allows reports serve. Off by default."
                                + " The daemon uses vault report users; standalone serving requires pairing."
                                + " Configuration inspection alone never starts a listener.")
        Boolean enabled,

        @Property(
                documentation = "Literal loopback bind address for the local viewer. Defaults to 127.0.0.1."
                        + " The daemon also accepts the exact localhost browser alias on the actual port.")
        String host,

        @Property(documentation = "Port for the local viewer. Defaults to 6062; use 0 to choose an available port.")
        Integer port) {}
