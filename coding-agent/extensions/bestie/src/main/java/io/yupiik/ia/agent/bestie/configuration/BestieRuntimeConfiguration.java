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
import io.yupiik.ia.agent.core.configuration.MemoryMode;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
        return constrain(home, null, null);
    }

    BestieRuntimeConfiguration constrain(
            final Path home,
            final BestieRuntimeOverrides.Memory values,
            final BestieRuntimeOverrides.Skills overrides) {
        final var mode = values == null || values.mode() == null ? memory.mode() : MemoryMode.valueOf(values.mode());
        if (mode == null) {
            throw new IllegalArgumentException("A supported memory mode is required");
        }
        return new BestieRuntimeConfiguration(
                home.toString(),
                new MemoryConfiguration(
                        false,
                        mode,
                        fallback(values == null ? null : values.maxChars(), memory.maxChars()),
                        fallback(values == null ? null : values.maxRatio(), memory.maxRatio()),
                        false,
                        fallback(values == null ? null : values.extractMinChars(), memory.extractMinChars()),
                        fallback(values == null ? null : values.maxLines(), memory.maxLines()),
                        fallback(values == null ? null : values.maxKeepLines(), memory.maxKeepLines()),
                        fallback(values == null ? null : values.defaultPriority(), memory.defaultPriority()),
                        fallback(values == null ? null : values.extractEveryTurns(), memory.extractEveryTurns()),
                        fallback(values == null ? null : values.extractOnTodosDone(), memory.extractOnTodosDone()),
                        false,
                        home.resolve("memory/projects").toString()),
                new SkillsConfiguration(
                        fallback(overrides == null ? null : overrides.enabled(), skills.enabled()),
                        true,
                        List.of(home.resolve("skills").toString())));
    }

    private static <T> T fallback(final T value, final T inherited) {
        return value == null ? inherited : value;
    }

    /** Natural JSON values for the constrained core fields, preserving the document's numeric representation. */
    Map<String, Object> document() {
        final var memoryFields = new LinkedHashMap<String, Object>();
        memoryFields.put("automaticExtractionEnabled", memory.automaticExtractionEnabled());
        memoryFields.put("compactEnabled", memory.compactEnabled());
        memoryFields.put("defaultPriority", BigDecimal.valueOf(memory.defaultPriority()));
        memoryFields.put("enabled", memory.enabled());
        memoryFields.put("extractEveryTurns", BigDecimal.valueOf(memory.extractEveryTurns()));
        memoryFields.put("extractMinChars", BigDecimal.valueOf(memory.extractMinChars()));
        memoryFields.put("extractOnTodosDone", memory.extractOnTodosDone());
        memoryFields.put("maxChars", BigDecimal.valueOf(memory.maxChars()));
        memoryFields.put("maxKeepLines", BigDecimal.valueOf(memory.maxKeepLines()));
        memoryFields.put("maxLines", BigDecimal.valueOf(memory.maxLines()));
        memoryFields.put("maxRatio", BigDecimal.valueOf(memory.maxRatio()));
        memoryFields.put("mode", memory.mode().name());
        memoryFields.put("projectMemoryRoot", memory.projectMemoryRoot());
        final var projection = new LinkedHashMap<String, Object>();
        projection.put("memory", memoryFields);
        projection.put(
                "skills",
                Map.of(
                        "enabled",
                        skills.enabled(),
                        "exclusiveRoots",
                        skills.exclusiveRoots(),
                        "roots",
                        skills.roots()));
        projection.put("storageHome", storageHome);
        return projection;
    }
}
