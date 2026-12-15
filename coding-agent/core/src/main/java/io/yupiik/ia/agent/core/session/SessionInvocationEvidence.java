/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import io.yupiik.ia.agent.core.agent.AgentEvent;

/** Explicit owner-bound invocation persistence capability, separate from protocol/human evidence. */
public interface SessionInvocationEvidence {
    /** Serialize completion visibility, event append and delivery with the owner's evidence writers. */
    void publishInvocation(Runnable publication);

    /** Register immutable cleanup lineage before the exact event append, under the owner's gate.
     * childSession is the core runtime identity, not a provider-authored provenance annotation.
     */
    void appendInvocation(AgentEvent.SubagentInvocationChanged event, String childSession);
}
