/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@JsonModel
public record SandboxUnixConfiguration(
        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Trusted Unix stream sockets to make available at loopback TCP ports inside the Linux sandbox. None by default; "
                                + "at most 32. No environment variables are added. The sandbox does not restrict what a trusted peer can do.")
        List<SandboxUnixSocketBridgeConfiguration> socketBridges) {
    public SandboxUnixConfiguration {
        socketBridges = List.copyOf(socketBridges);
    }
}
