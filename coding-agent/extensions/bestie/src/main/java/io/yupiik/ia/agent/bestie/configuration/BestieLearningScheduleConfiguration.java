/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;

/** An explicit built-in automation definition, never learning consent. */
@JsonModel
public record BestieLearningScheduleConfiguration(
        @Property(
                documentation =
                        "Lets the coordinator check for learning work on a schedule. Off by default."
                                + " Turning this on does not consent to reading sources, calling a model, or publishing results.")
        Boolean enabled,

        @Property(
                documentation = "Required when scheduling is enabled; no default. Choose an hourly interval"
                        + " (PT1H with a UTC start time) or a daily calendar time with a time zone.")
        AutomationDefinition.Trigger trigger) {}
