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
import java.util.Map;

@JsonModel
public record BestieLearningConfiguration(
        @Property(
                documentation = "Named source descriptions. Defaults to an empty map. Listing a source does not"
                        + " register it for learning or give Bestie permission to read it or send excerpts to a model.")
        Map<String, BestieLearningSourceConfiguration> sources,

        @Property(
                documentation = "How to handle learned results: off (the default), review (propose results for"
                        + " approval), or automatic (publish eligible results if separately authorized). Choosing a mode"
                        + " does not itself consent to a learning run or publication.")
        BestieLearningPublication publication,

        @Property(
                documentation = "Exact learning model, written as $provider/literal-model. There is no default."
                        + " Selecting a model does not permit sending it source data.")
        String modelRef,

        @Property(
                documentation = "Fallback model destinations. Defaults to empty and must stay empty: the current"
                        + " learning runtime does not support falling back to another model.")
        List<String> fallbackModelRefs,

        @Property(
                documentation =
                        "Makes learning eligible to run when the other requirements are met. Off by"
                                + " default. Turning this on does not start a run or grant consent to read, send, or publish data.")
        Boolean enabled,

        @Property(
                documentation = "Request, token, and spending limits for learning. The runtime requires explicit"
                        + " limits for the chosen request policy; setting them does not approve any requests.")
        BestieLearningLimitsConfiguration limits,

        @Property(
                documentation = "Optional quiet period for source changes, as an ISO-8601 duration. The setting"
                        + " is validated but does not override the runtime's fixed 15-minute quiet period.")
        String idleGrace,

        @Property(documentation = "Time zone for daily learning budgets. Defaults to UTC, the only supported value.")
        String budgetTimezone,

        @Property(
                documentation = "Omit this to require verified token and spending bounds. Set it to explicitly choose"
                        + " free request counting or paid request reservations instead. Neither count mode"
                        + " guarantees token usage or what the provider actually bills, and choosing one"
                        + " does not approve sending requests.")
        BestieLearningRequestPolicy requestPolicy,

        @Property(
                documentation = "When the coordinator should check whether learning can run. Scheduling is off"
                        + " by default. A scheduled check does not grant consent to run or publish.")
        BestieLearningScheduleConfiguration schedule) {

    public BestieLearningConfiguration {
        if (requestPolicy != null && requestPolicy.mode() == null) {
            requestPolicy = null;
        }
        sources = sources == null ? Map.of() : Map.copyOf(sources);
        fallbackModelRefs = fallbackModelRefs == null ? List.of() : List.copyOf(fallbackModelRefs);
    }
}
