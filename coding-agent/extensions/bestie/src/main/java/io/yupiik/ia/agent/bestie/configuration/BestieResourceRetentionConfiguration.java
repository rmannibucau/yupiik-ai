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
public record BestieResourceRetentionConfiguration(
        @Property(
                documentation = "Age limit for this category, as an ISO-8601 duration. Inherits retention.maxAge"
                        + " when omitted and cannot exceed it.")
        String maxAge,

        @Property(
                documentation = "Optional positive item-count limit. Unset by default; currently validated but"
                        + " not enforced as a retention limit.")
        Long maxCount,

        @Property(
                documentation = "Optional positive storage limit in bytes. Unset by default; currently validated"
                        + " but not enforced as a retention limit.")
        Long maxBytes) {}
