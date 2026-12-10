/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.ia.agent.core.configuration.AgentMode;
import java.util.Objects;
import java.util.Set;

/** Fixed task identity, mode and exact tool admission, independent of mutable foreground consent. */
public record ExecutionConstraints(String scopeId, AgentMode mode, Set<String> tools) {
    public ExecutionConstraints {
        Objects.requireNonNull(scopeId);
        Objects.requireNonNull(mode);
        tools = Set.copyOf(tools);
    }
}
