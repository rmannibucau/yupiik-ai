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

import java.util.function.Consumer;

/** Optional per-call observation, carried with the existing explicit pause listener across executors. */
public interface LlmRequestObserver extends Consumer<PauseEvent> {
    /** Called after admission and cancellation checks, immediately before a dialect dispatch. */
    void onAttempt();

    enum WaitKind {
        ADMISSION,
        THROTTLE,
        RETRY
    }

    /** Actual monotonic waiting, including waits ended by cancellation or admission failure. */
    default void onWait(final WaitKind kind, final long durationNanos) {}

    static void waited(final Consumer<PauseEvent> listener, final WaitKind kind, final long startedAt) {
        if (listener instanceof LlmRequestObserver observer) {
            try {
                observer.onWait(kind, Math.max(0, System.nanoTime() - startedAt));
            } catch (final RuntimeException ignored) {
                // A measurement must not change admission, cancellation or retry decisions.
            }
        }
    }

    static void attempt(final Consumer<PauseEvent> listener) {
        if (listener instanceof LlmRequestObserver observer) {
            try {
                observer.onAttempt();
            } catch (final RuntimeException ignored) {
                // Observation must not affect provider execution or permit ownership.
            }
        }
    }
}
