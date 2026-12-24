/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.session.BeforeTurnEvent;
import io.yupiik.ia.agent.core.session.ProviderRouteEvent;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.session.TurnEvidenceEvent;
import io.yupiik.ia.agent.core.shell.RuntimeAdmissionEvent;
import java.util.function.Consumer;

final class BestieExecutionTestSupport {
    private BestieExecutionTestSupport() {}

    static EventSender forwardTo(final Consumer<Object> sink) {
        return new EventSender(sink::accept);
    }

    static void dispatch(final BestieExecutions executions, final Object event) {
        switch (event) {
            case RuntimeAdmissionEvent admission -> executions.admitRuntime(admission);
            case BeforeTurnEvent beforeTurn -> executions.beforeTurn(beforeTurn);
            case ProviderRouteEvent route -> executions.route(route);
            case TurnEvidenceEvent evidence -> executions.evidence(evidence);
            case SubagentInvocationHistory.Publication publication -> executions.invocationPublication(publication);
            case SubagentInvocationHistory.Persistence invocation -> executions.invocation(invocation);
            default -> {}
        }
    }
}
