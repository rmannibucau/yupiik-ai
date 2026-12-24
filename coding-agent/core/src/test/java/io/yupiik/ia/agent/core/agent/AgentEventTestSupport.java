/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import io.yupiik.ia.agent.core.event.EventSender;
import java.util.function.Consumer;

final class AgentEventTestSupport {
    private AgentEventTestSupport() {}

    static EventSender forwardTo(final Consumer<Object> sink) {
        return new EventSender(sink::accept);
    }
}
