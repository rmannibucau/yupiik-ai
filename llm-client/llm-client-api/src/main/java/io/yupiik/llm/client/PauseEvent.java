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
package io.yupiik.llm.client;

/**
 * A non-fatal, self-resolving pause signal emitted by {@link LlmClient} (throttle or retry backoff)
 * that an interactive shell can surface without aborting the call.
 *
 * @param attempt the attempt number that triggered the pause (0 for throttling).
 * @param reason the pause cause, e.g. {@code throttle} or an error message.
 * @param waitMs the duration to wait.
 * @param kind distinguishes a blocked admission from a learned limit notification.
 */
public record PauseEvent(int attempt, String reason, long waitMs, Kind kind) {
    public enum Kind {
        ADMISSION,
        LIMIT,
        THROTTLE,
        RETRY
    }

    public PauseEvent(final int attempt, final String reason, final long waitMs) {
        this(attempt, reason, waitMs, attempt > 0 ? Kind.RETRY : Kind.THROTTLE);
    }
}
