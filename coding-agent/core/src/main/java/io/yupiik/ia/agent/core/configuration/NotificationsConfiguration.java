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

/**
 * Root {@code yca.notifications} settings: opt-in OS notifications for turn end and pending interactions.
 * This is a direct configuration root (not a hook): it controls an in-process desktop
 * notification rather than an external-program callback.
 */
@JsonModel
public record NotificationsConfiguration(
        @Property(
                defaultValue = "false",
                documentation =
                        "Send desktop notifications for enabled turn, feedback, and approval events. Off by default. Notification "
                                + "failures do not interrupt the turn.")
        boolean enabled,

        @Property(
                documentation =
                        "Optional program and arguments to run instead of the built-in desktop notifier. It receives environment "
                                + "variables with the `YCA_NOTIFICATION_` prefix: `SESSION`, `TITLE`, `MODEL`, `PROVIDER`, `SUCCESS`, `BODY`, and "
                                + "`TYPE` (`turn_end`, `input_required`, or `approval_required`). Feedback and approval also set `TOOL` and "
                                + "`SOURCE` (`main` or `btw`); `SUCCESS`, `MODEL`, and `PROVIDER` are empty while waiting for input.")
        List<String> command,

        @Property(
                documentation =
                        "Choose which events and tool requests can notify you. All individual switches default to on, but notifications "
                                + "are only sent when `enabled` is on.")
        NotificationsOnConfiguration on) {
    public NotificationsConfiguration {
        on = on == null ? new NotificationsOnConfiguration(null, null) : on;
    }
}
