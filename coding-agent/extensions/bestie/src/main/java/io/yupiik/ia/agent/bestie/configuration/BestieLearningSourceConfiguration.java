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
public record BestieLearningSourceConfiguration(
        @Property(
                documentation = "Location of the learning source on disk. No default. Naming a path does not"
                        + " register the source or give Bestie permission to read it.")
        String path,

        @Property(
                documentation = "Name of the data policy for this source. No default. A policy can limit eligible"
                        + " model destinations but does not give permission to send source data.")
        String dataPolicy,

        @Property(
                documentation = "Project identifiers listed for this source. Defaults to an empty list; listing"
                        + " a project is not permission to read it.")
        List<String> projects,

        @Property(
                documentation = "Session identifiers listed for this source. Defaults to an empty list; listing"
                        + " a session is not permission to read it.")
        List<String> sessions) {
    public BestieLearningSourceConfiguration {
        projects = projects == null ? List.of() : List.copyOf(projects);
        sessions = sessions == null ? List.of() : List.copyOf(sessions);
    }
}
