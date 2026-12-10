/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/** Presence-preserving JSON input; only the runtime service creates validated core settings. */
@JsonModel
public record BestieRuntimeOverrides(String storageHome, Memory memory, Skills skills) {
    @JsonModel
    public record Memory(
            Boolean enabled,
            String mode,
            Integer maxChars,
            Double maxRatio,
            Boolean compactEnabled,
            Integer extractMinChars,
            Integer maxLines,
            Integer maxKeepLines,
            Integer defaultPriority,
            Integer extractEveryTurns,
            Boolean extractOnTodosDone,
            Boolean automaticExtractionEnabled,
            String projectMemoryRoot) {}

    @JsonModel
    public record Skills(Boolean enabled, Boolean exclusiveRoots, List<String> roots) {
        public Skills {
            roots = roots == null ? null : List.copyOf(roots);
        }
    }
}
