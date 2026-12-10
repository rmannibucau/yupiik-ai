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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/** Root {@code yca.hooks} settings: the external-program hook callbacks bound to events. */
@JsonModel
public record HooksConfiguration(
        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "External programs attached to agent events. Each entry selects an event and a program that reads event JSON "
                                + "and may return a JSON decision. No hooks are registered by default. Hooks run concurrently when their event "
                                + "fires. See the hooks reference for supported events.")
        List<HookRegistration> hooks) {

    /** All callbacks registered for the given event id, in declaration order. */
    public List<HookRegistration> forEvent(final String eventId) {
        if (hooks == null || eventId == null) {
            return List.of();
        }
        return hooks.stream()
                .filter(h -> h != null && eventId.equals(h.event()))
                .toList();
    }
}
