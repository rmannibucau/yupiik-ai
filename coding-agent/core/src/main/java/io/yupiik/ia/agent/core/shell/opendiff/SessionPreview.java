/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.shell.opendiff;

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.session.SessionStorageLayout;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The one disposable preview owned by a session; explicit exports never use this lifecycle. */
public final class SessionPreview {
    private SessionPreview() {
        // utility
    }

    public static Path path(final CodingAgentConfiguration configuration, final String sessionId) {
        if (sessionId == null
                || sessionId.isBlank()
                || sessionId.equals(".")
                || sessionId.equals("..")
                || sessionId.contains("/")
                || sessionId.contains("\\")) {
            throw new IllegalArgumentException("An active session is required for a diff preview");
        }
        return SessionStorageLayout.sessionDir(Path.of(configuration.resolveStorageHome()), sessionId)
                .resolve("preview.html")
                .toAbsolutePath()
                .normalize();
    }

    /** Called at the real user-input acceptance boundary, including queued input, never on a retry. */
    public static void onUserPrompt(final CodingAgentConfiguration configuration, final String sessionId) {
        if (configuration == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(path(configuration, sessionId));
        } catch (final IOException e) {
            throw new UncheckedIOException("Could not remove the previous diff preview", e);
        }
    }
}
