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
public record BestieMonitoringConfiguration(
        @Property(
                documentation = "Time between activity-view refreshes, as an ISO-8601 duration. Defaults to two"
                        + " seconds (PT2S). Changing it does not start monitoring.")
        String refreshInterval) {}
