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
        Integer port,

        @Property(documentation = "Maximum failed daemon report authentication checks per minute. Defaults to 60.")
        Integer maxFailedAuthChecksPerMinute,

        @Property(documentation = "Maximum simultaneous daemon report authentication checks. Defaults to 60.")
        Integer maxConcurrentAuthChecks,

        @Property(documentation = "Allow vault Admins to manage Bestie on the daemon report listener. Off by default.")
        Boolean managementEnabled) {
    public BestieReportHttpConfiguration(
            final Boolean enabled,
            final String host,
            final Integer port,
            final Integer maxFailedAuthChecksPerMinute,
            final Integer maxConcurrentAuthChecks) {
        this(enabled, host, port, maxFailedAuthChecksPerMinute, maxConcurrentAuthChecks, null);
    }
}
