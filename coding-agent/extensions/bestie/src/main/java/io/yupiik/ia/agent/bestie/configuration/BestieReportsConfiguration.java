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
public record BestieReportsConfiguration(
        @Property(
                documentation = "Allows approved tasks to generate reports. Off by default. Turning this on does"
                        + " not approve or start a task, or start the report viewer.")
        Boolean enabled,

        @Property(documentation = "Maximum size of one report in bytes. Defaults to 5,242,880 bytes (5 MiB).")
        Long maxReportBytes,

        @Property(documentation = "Maximum number of reports a run can produce. Defaults to 5.")
        Long maxReportsPerRun,

        @Property(documentation = "Total storage limit for reports in bytes. Defaults to 268,435,456 bytes (256 MiB).")
        Long maxStoredBytes,

        @Property(documentation = "Maximum number of stored reports. Defaults to 1,000.")
        Long maxStoredReports,

        @Property(
                documentation = "Report age limit, as an ISO-8601 duration. Inherits retention.maxAge when omitted"
                        + " and cannot exceed it.")
        String retention,

        @Property(
                documentation = "Settings for the local report viewer. HTTP serving is off by default and must"
                        + " be started separately from report generation.")
        BestieReportHttpConfiguration http) {}
