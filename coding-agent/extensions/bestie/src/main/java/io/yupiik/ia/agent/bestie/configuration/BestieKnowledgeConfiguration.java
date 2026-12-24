/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.maven.MavenCoordinate;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import java.util.List;
import java.util.Map;

@JsonModel
public record BestieKnowledgeConfiguration(
        @Property(
                documentation = "Name of the data policy to use at runtime, from dataPolicies. No policy is selected"
                        + " by default. Selecting one does not import knowledge or authorize sending it to a model.")
        String defaultDataPolicy,

        @Property(
                documentation =
                        "Owner-registered local SkillsJars, keyed by skill ID. Disabled unless enabled for all sessions or selected tasks.")
        Map<String, SkillJarRegistration> skillJars) {
    public BestieKnowledgeConfiguration(final String defaultDataPolicy) {
        this(defaultDataPolicy, Map.of());
    }

    public BestieKnowledgeConfiguration {
        skillJars = skillJars == null ? Map.of() : Map.copyOf(skillJars);
    }

    @JsonModel
    public record SkillJarRegistration(
            @Property(documentation = "Exact Maven groupId:artifactId:version of a locally installed JAR.")
            String gav,

            @Property(documentation = "Exact case-sensitive path to the skill file inside the JAR.")
            String entry,

            @Property(documentation = "Enable in all applicable sessions. Off by default.")
            Boolean global,

            @Property(
                    documentation =
                            "Enable only in the listed task IDs and their child sessions, unless global is true.")
            List<String> tasks) {
        public SkillJarRegistration {
            MavenCoordinate.validate(gav);
            SkillJar.validateEntry(entry);
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
        }

        public boolean enabledFor(final String task) {
            return Boolean.TRUE.equals(global) || (task != null && tasks.contains(task));
        }
    }
}
