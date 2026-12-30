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
package io.yupiik.ia.agent.core.shell;

import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import java.nio.file.Path;

public final class SessionRuntimeTestSupport {
    private SessionRuntimeTestSupport() {}

    public static SessionRuntime withEvents(
            final AgentLoop loop,
            final PermissionService permissions,
            final Path cwd,
            final SecretRedactor redactor,
            final EventSender events) {
        return new SessionRuntime(
                loop,
                permissions,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                cwd,
                new DisabledSandbox(cwd),
                redactor,
                null,
                events);
    }
}
