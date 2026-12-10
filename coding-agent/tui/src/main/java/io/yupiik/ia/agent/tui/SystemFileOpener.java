/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.shell.links.LocalFileLink;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** User-triggered external application launch, not an agent command or an embedded viewer. */
public final class SystemFileOpener {
    @FunctionalInterface
    public interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private final String os;
    private final ProcessStarter starter;

    public SystemFileOpener() {
        this(System.getProperty("os.name", ""), ProcessBuilder::start);
    }

    public SystemFileOpener(final String os, final ProcessStarter starter) {
        this.os = os.toLowerCase(Locale.ROOT);
        this.starter = starter;
    }

    /** Must be called off the UI thread. Line metadata is retained by the link, not passed as shell syntax. */
    public void open(final LocalFileLink link, final Path workdir, final Sandbox sandbox)
            throws IOException, InterruptedException {
        sandbox.checkActive();
        final var path = link.resolve(workdir).toAbsolutePath().normalize();
        sandbox.requireRead(path);
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            throw new IOException("Link target is not an existing regular file: " + path);
        }
        sandbox.checkActive();
        final String launcher;
        if (os.contains("mac") || os.contains("darwin")) {
            launcher = "open";
        } else if (os.contains("win")) {
            launcher = "explorer.exe";
        } else if (os.contains("linux")) {
            launcher = "xdg-open";
        } else {
            throw new IOException("No system file opener for OS: " + os);
        }
        // Deliberately do not use sandbox.launch: this is the user's desktop application.
        // Absolute single path argument prevents option injection; no shell interprets it.
        final var process = starter.start(new ProcessBuilder(List.of(launcher, path.toString()))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD));
        closeStreams(process);
        // xdg-open can remain in the foreground for the entire desktop application's lifetime.
        // This user-owned process must survive both the bounded wait and agent shutdown.
        if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() != 0) {
            throw new IOException("System file opener exited with status " + process.exitValue());
        }
    }

    @SuppressWarnings("try") // These resources are acquired only to close all three, even if a close fails.
    private static void closeStreams(final Process process) throws IOException {
        try (final var stdin = process.getOutputStream();
                final var stdout = process.getInputStream();
                final var stderr = process.getErrorStream()) {
            // Output is redirected to DISCARD; close stdin before waiting for the launcher.
        }
    }
}
