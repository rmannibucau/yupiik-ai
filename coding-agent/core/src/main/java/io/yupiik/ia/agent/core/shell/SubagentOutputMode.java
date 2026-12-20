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
package io.yupiik.ia.agent.core.shell;

/** Command-local terminal presentation; unrelated to the TUI/web activity limit. */
public enum SubagentOutputMode {
    SEPARATE,
    GROUPED,
    INLINE;

    /** Separate retains the existing terminal presentation unless explicitly overridden. */
    public static SubagentOutputMode parse(final String value) {
        if (value == null || "separate".equals(value)) {
            return SEPARATE;
        }
        if ("grouped".equals(value)) {
            return GROUPED;
        }
        if ("inline".equals(value)) {
            return INLINE;
        }
        throw new IllegalArgumentException(
                "Invalid --subagent-output: '" + value + "' (expected separate|grouped|inline)");
    }
}
