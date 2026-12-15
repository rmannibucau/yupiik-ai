/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.configuration.MemoryConfiguration;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import java.nio.file.Path;
import java.util.List;

/** The core settings owned by Bestie's runtime constraints, not a replacement for the core schema. */
@JsonModel
public record BestieRuntimeConfiguration(
        @Property(
                documentation = "Directory used for Bestie storage. Bestie sets it to its resolved home directory"
                        + " regardless of the configured value.")
        String storageHome,

        @Property(
                documentation = "Bestie disables core memory, including its compaction and automatic extraction."
                        + " Bestie's own memory is independent.")
        MemoryConfiguration memory,

        @Property(
                documentation = "Core skill settings (enabled by default). Bestie looks for skills only in the"
                        + " skills directory under its own home, regardless of configured roots.")
        SkillsConfiguration skills) {
    public BestieRuntimeConfiguration constrain(final Path home) {
        if (memory.mode() == null) {
            throw new IllegalArgumentException("A supported memory mode is required");
        }
        return new BestieRuntimeConfiguration(
                home.toString(),
                new MemoryConfiguration(
                        false,
                        memory.mode(),
                        memory.maxChars(),
                        memory.maxRatio(),
                        false,
                        memory.extractMinChars(),
                        memory.maxLines(),
                        memory.maxKeepLines(),
                        memory.defaultPriority(),
                        memory.extractEveryTurns(),
                        memory.extractOnTodosDone(),
                        false,
                        home.resolve("memory/projects").toString()),
                new SkillsConfiguration(
                        skills.enabled(), true, List.of(home.resolve("skills").toString())));
    }
}
