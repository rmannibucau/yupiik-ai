/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

/** Immutable caller-side argument policy, independent of destination routing and child hard caps. */
public record SubagentMaxTurns(int defaultValue) {
    public static SubagentMaxTurns resolve(
            final SubagentConfiguration global, final ProviderSubagentConfiguration caller) {
        return new SubagentMaxTurns(
                caller != null && caller.maxTurns() > 0 ? caller.maxTurns() : global == null ? -1 : global.maxTurns());
    }

    public boolean enabled() {
        return defaultValue > 0;
    }

    /** Disabled arguments are ignored; explicit non-positive values retain the hard-cap-only behavior. */
    public Integer executionValue(final Object argument) {
        if (!enabled()) {
            return null;
        }
        if (argument instanceof Number number) {
            return number.intValue() > 0 ? number.intValue() : null;
        }
        return defaultValue;
    }
}
