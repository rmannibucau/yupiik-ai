/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.agent;

import static java.util.stream.Collectors.toUnmodifiableMap;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Wire states and their ordering within a single subagent invocation. */
public enum SubagentInvocationState {
    RUNNING("running", 0),
    CONTINUING("continuing", 1),
    BUDGET_EXHAUSTED("budget_exhausted", 2),
    SUCCEEDED("succeeded", 3),
    FAILED("failed", 3),
    CANCELLED("cancelled", 3),
    TAKEN_OVER("taken_over", 3);

    private static final Map<String, SubagentInvocationState> BY_WIRE_TOKEN =
            Arrays.stream(values()).collect(toUnmodifiableMap(SubagentInvocationState::wireToken, Function.identity()));

    private final String wireToken;
    private final int phase;

    SubagentInvocationState(final String wireToken, final int phase) {
        this.wireToken = wireToken;
        this.phase = phase;
    }

    public String wireToken() {
        return wireToken;
    }

    public int phase() {
        return phase;
    }

    public static SubagentInvocationState fromWireToken(final String state) {
        final var parsed = BY_WIRE_TOKEN.get(Objects.requireNonNull(state, "state"));
        if (parsed == null) {
            throw new IllegalArgumentException("Unknown subagent invocation state: " + state);
        }
        return parsed;
    }
}
