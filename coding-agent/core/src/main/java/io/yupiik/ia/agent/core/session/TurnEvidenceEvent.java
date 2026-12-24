/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import java.util.Objects;

/** Synchronous request for the trusted persistence and resource boundary of a turn. */
public final class TurnEvidenceEvent {
    private final String sessionId;
    private final String turnId;
    private SessionEvidence evidence;

    public TurnEvidenceEvent(final String sessionId, final String turnId) {
        this.sessionId = sessionId;
        this.turnId = turnId;
    }

    public String sessionId() {
        return sessionId;
    }

    /** Null for an ordinary turn without an externally supplied identity. */
    public String turnId() {
        return turnId;
    }

    public void respond(final SessionEvidence value) {
        if (evidence != null) {
            throw new IllegalStateException("Turn evidence already supplied");
        }
        evidence = Objects.requireNonNull(value, "evidence");
    }

    /** Null when no listener supplies evidence; the ordinary session store is used instead. */
    public SessionEvidence evidence() {
        return evidence;
    }
}
