/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import java.util.Objects;
import java.util.function.Consumer;

/** Optional synchronous attachment of a transcript to a child before it runs. */
public record SubagentSessionOpeningEvent(
        SubagentSessionHook.Origin origin, boolean qualified, Consumer<SubagentSessionHook.History> attach) {
    public void addHistory(final SubagentSessionHook.History history) {
        attach.accept(Objects.requireNonNull(history));
    }
}
