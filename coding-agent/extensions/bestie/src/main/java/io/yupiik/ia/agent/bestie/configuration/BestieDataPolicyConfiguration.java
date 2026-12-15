/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@JsonModel
public record BestieDataPolicyConfiguration(
        @Property(
                documentation = "Exact model destinations ($provider/model) eligible under this policy. Defaults"
                        + " to an empty list. Being listed does not give a model permission to receive data.")
        List<String> allowedModelRefs) {
    public BestieDataPolicyConfiguration {
        allowedModelRefs = allowedModelRefs == null ? List.of() : List.copyOf(allowedModelRefs);
    }
}
