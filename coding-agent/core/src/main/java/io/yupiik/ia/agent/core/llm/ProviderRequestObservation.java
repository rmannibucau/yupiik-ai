/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.llm;

import java.time.Instant;

/**
 * Content-free logical provider request boundaries. MAIN usage is deliberately absent: its sole
 * authoritative source remains AgentEvent.LlmRequestCompleted. AUXILIARY usage is reported here.
 * Wait millis are requested backoff/throttle delays, not measured elapsed time; concurrency waits
 * have no predetermined duration. Attempts count dialect dispatches, not HTTP implementation retries.
 */
public record ProviderRequestObservation(
        String requestId,
        String turnId,
        String sessionId,
        String subagentId,
        String providerId,
        String model,
        Kind kind,
        Phase phase,
        Outcome outcome,
        long durationNanos,
        int attempts,
        int waits,
        long requestedWaitMillis,
        Usage usage,
        Instant occurredAt,
        long measuredWaitNanos,
        long firstOutputNanos,
        Failure failure) {
    public ProviderRequestObservation(
            final String requestId,
            final String turnId,
            final String sessionId,
            final String subagentId,
            final String providerId,
            final String model,
            final Kind kind,
            final Phase phase,
            final Outcome outcome,
            final long durationNanos,
            final int attempts,
            final int waits,
            final long requestedWaitMillis,
            final Usage usage,
            final Instant occurredAt,
            final long measuredWaitNanos,
            final long firstOutputNanos) {
        this(
                requestId,
                turnId,
                sessionId,
                subagentId,
                providerId,
                model,
                kind,
                phase,
                outcome,
                durationNanos,
                attempts,
                waits,
                requestedWaitMillis,
                usage,
                occurredAt,
                measuredWaitNanos,
                firstOutputNanos,
                null);
    }

    /** Closed vocabulary only; never attach exception text or response content. */
    public enum Failure {
        AUTH_REQUIRED,
        REQUEST_SETUP,
        TRANSPORT,
        HTTP_AUTH,
        HTTP_REJECTED,
        HTTP_THROTTLED,
        HTTP_SERVER,
        RESPONSE_PROTOCOL,
        BUDGET_DENIED,
        UNKNOWN
    }

    public enum Kind {
        MAIN,
        AUXILIARY
    }

    public enum Phase {
        STARTED,
        COMPLETED
    }

    public enum Outcome {
        SUCCESS,
        CANCELLED,
        FAILED
    }
}
