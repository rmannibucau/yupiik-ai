/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

@JsonModel
public record SandboxUnixSocketBridgeConfiguration(
        @Property(
                documentation =
                        "Absolute path to an existing Unix stream socket. Use its canonical path, not a symbolic link.")
        String path,

        @Property(
                documentation =
                        "TCP port inside the sandbox for this socket. Use 1,024-65,535 except for the reserved proxy port, 3128.")
        int port) {}
