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
import io.yupiik.ia.agent.core.events.YcaEvent;
import java.util.List;

/**
 * Hook callback registration under {@code yca.hooks}. Each entry binds an {@code event} (the {@link
 * YcaEvent#id()} — its simple class name, eg. {@code ToolUsePreEvent}) to an external program run as a
 * callback for that event.
 *
 * <p>The callback contract is event-based: the event {@code @JsonModel} record is piped to the program on
 * stdin as camelCase JSON, and the program may print a {@code HookResponse} JSON on stdout to drive a
 * decision (see the event documentation). Only a valid JSON output on exit 0 — or an empty one (no action) —
 * is "ok"; invalid JSON, a non-zero exit or a timeout all raise an error for that callback.</p>
 */
@JsonModel
public record HookRegistration(
        @Property(
                required = true,
                documentation =
                        "Event that triggers this hook. Use the event class name without its package, such as `ToolUsePreEvent`, "
                                + "`UserPromptSubmit`, or `PostToolUse`.")
        String event,

        @Property(
                required = true,
                documentation =
                        "Program followed by its arguments. The CLI separates entries with commas, as in `node,.yca/hooks/pre.js`. If "
                                + "an argument contains a comma, choose another separator, as in `sep=|cmd|node|.yca/hooks/pre.js`. The program "
                                + "reads event JSON from standard input and can acknowledge it with a nonempty JSON response on standard output.")
        List<String> command,

        @Property(documentation = "Working directory for the hook program. Defaults to the agent process directory.")
        String dir,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum runtime in seconds. `-1` (default) or any value at or below `0` uses the triggering event's time "
                                + "limit. A timed-out hook reports an error.")
        int timeoutSeconds) {

    /** A normalized copy with a blank timeout meaning "inherit". */
    public int effectiveTimeoutSeconds(final int inherited) {
        return timeoutSeconds > 0 ? timeoutSeconds : inherited;
    }
}
