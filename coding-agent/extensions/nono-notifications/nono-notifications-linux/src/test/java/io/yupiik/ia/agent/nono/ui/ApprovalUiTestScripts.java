/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.nono.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

final class ApprovalUiTestScripts {
    private ApprovalUiTestScripts() {
        // static helper
    }

    static Path write(final Path path, final String body) throws IOException, InterruptedException {
        // A JVM write descriptor can be inherited by a concurrent launch on Linux, causing ETXTBSY.
        // Only the writer child opens the script for writing; wait for it to exit before executing it.
        final var writer = new ProcessBuilder(
                        "/bin/sh",
                        "-c",
                        "umask 077; printf '%s' \"$2\" > \"$1\"",
                        "approval-fixture",
                        path.toString(),
                        "#!/bin/sh\n" + body + "\n")
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            assertEquals(0, writer.waitFor(), "Could not write approval fixture: " + path);
        } finally {
            writer.destroyForcibly();
            writer.onExit().join();
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }
}
