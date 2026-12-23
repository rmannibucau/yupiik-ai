/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;

@JsonModel
public record BestieRetentionConfiguration(
        @Property(
                defaultValue = "\"P7D\"",
                documentation = "Overall age limit for routine history and reports."
                        + " Defaults to seven days (P7D). Category limits may shorten it but cannot extend it.")
        String maxAge,

        @Property(documentation = "Retention settings for run history. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration runs,

        @Property(documentation = "Retention settings for inbox items. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration inbox,

        @Property(documentation = "Retention settings for session history. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration sessions,

        @Property(documentation = "Retention settings for diagnostics. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration diagnostics,

        @Property(documentation = "Retention settings for proposals. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration proposals,

        @Property(documentation = "Retention settings for backups. The age limit defaults to retention.maxAge.")
        BestieResourceRetentionConfiguration backups,

        @Property(
                defaultValue = "" + RetentionRules.DEFAULT_MAX_SNAPSHOTS_INSPECTED_PER_RUN_PER_CYCLE,
                documentation =
                        "Distinct historical snapshots inspected per retired run per maintenance turn"
                                + " (1-64, default 8). Smaller pages shorten journal lock holds. Cleanup resumes on later turns.")
        Integer maxSnapshotsInspectedPerRunPerCycle) {
    public BestieRetentionConfiguration {
        maxAge = maxAge == null ? "P7D" : maxAge;
        maxSnapshotsInspectedPerRunPerCycle = maxSnapshotsInspectedPerRunPerCycle == null
                ? RetentionRules.DEFAULT_MAX_SNAPSHOTS_INSPECTED_PER_RUN_PER_CYCLE
                : RetentionRules.validateMaxSnapshotsInspectedPerRunPerCycle(maxSnapshotsInspectedPerRunPerCycle);
    }
}
