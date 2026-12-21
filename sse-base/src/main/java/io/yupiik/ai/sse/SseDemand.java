/*
 * Copyright (c) 2026 - present - Yupiik SAS - https://www.yupiik.com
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
package io.yupiik.ai.sse;

/** Demand arithmetic; subscriptions own request validation and synchronization. */
public final class SseDemand {
    private SseDemand() {}

    /** Adds validated, nonnegative demand, saturating at unbounded demand. */
    public static long add(final long pending, final long requested) {
        return pending > Long.MAX_VALUE - requested ? Long.MAX_VALUE : pending + requested;
    }
}
