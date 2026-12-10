/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.util.List;
import java.util.Map;

/**
 * Trusted, model-free policy/catalog adapter supplied by the embedding product.
 * This is not a caller-supplied grant: never implement it using task output or HTTP parameters.
 */
public interface AdmissionAuthority {
    /** Resolve actual route, sandbox/backend qualification, workspace and all immutable transitive content. */
    Pin authorize(
            CoordinatorModels.Catalog catalog,
            String taskId,
            TaskDefinition task,
            Map<String, TaskDefinition.Value> inputs);

    /** Current narrowing, revocation, credentials and disclosure checks; never broadens the original pins. */
    void revalidate(CoordinatorModels.RunSpec spec);

    record Pin(TaskValidationService.Bindings bindings, Map<String, String> content, List<String> claims) {
        public Pin {
            content = Map.copyOf(content);
            claims = List.copyOf(claims);
        }
    }
}
