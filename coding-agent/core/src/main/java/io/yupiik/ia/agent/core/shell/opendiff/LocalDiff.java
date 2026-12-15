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
package io.yupiik.ia.agent.core.shell.opendiff;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Read-only capture of the working tree, never the staged diff. */
public class LocalDiff {
    /**
     * Captures an unstaged diff and porcelain status relative to {@code project}.
     * {@code gitpath} is an optional single literal project-relative path, not a Git expression.
     * Each command's stdout is limited to {@code maxBytes}; diagnostics are additionally capped at 64 KiB.
     * No partial capture is returned on overflow, Git failure, timeout, or interruption.
     *
     * @throws IllegalArgumentException for an invalid limit or a path outside the project
     * @throws IllegalStateException when capture fails (the interrupt flag is preserved)
     */
    public Capture capture(final Path project, final String gitpath, final int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        try {
            final var directory = project.toRealPath();
            final var filter = filter(directory, gitpath);
            final var statusArgs = new ArrayList<>(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all"));
            statusArgs.addAll(filter);
            final var status = run(directory, maxBytes, statusArgs, false).output();
            final var diffArgs = new ArrayList<>(List.of(
                    "diff",
                    "--patch",
                    "--no-color",
                    "--no-ext-diff",
                    "--no-textconv",
                    "--src-prefix=a/",
                    "--dst-prefix=b/",
                    "--no-relative",
                    "--output-indicator-new=+",
                    "--output-indicator-old=-",
                    "--output-indicator-context= "));
            diffArgs.addAll(filter);
            final var raw = run(directory, maxBytes, diffArgs, false).output();
            final var branchResult =
                    run(directory, maxBytes, List.of("symbolic-ref", "--quiet", "--short", "HEAD"), true);
            final var branch = branchResult.exit() == 1
                    ? "HEAD (detached)"
                    : branchResult.output().stripTrailing();
            final var untracked = new ArrayList<String>();
            final var human = new StringBuilder();
            int cursor = 0;
            while (cursor < status.length()) {
                final int end = status.indexOf('\0', cursor);
                if (end < cursor + 3 || status.charAt(cursor + 2) != ' ') {
                    throw new IllegalStateException("Invalid Git porcelain status");
                }
                final var code = status.substring(cursor, cursor + 2);
                final var name = status.substring(cursor + 3, end);
                cursor = end + 1;
                human.append(code).append(' ');
                if (code.contains("R") || code.contains("C")) {
                    final int sourceEnd = status.indexOf('\0', cursor);
                    if (sourceEnd < cursor) {
                        throw new IllegalStateException("Missing Git rename/copy source");
                    }
                    human.append(display(status.substring(cursor, sourceEnd))).append(" -> ");
                    cursor = sourceEnd + 1;
                }
                human.append(display(name)).append('\n');
                if ("??".equals(code)) {
                    untracked.add(name);
                }
            }
            return new Capture(raw, human.toString(), branch, List.copyOf(untracked));
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot capture local Git diff", e);
        }
    }

    private List<String> filter(final Path project, final String gitpath) throws IOException {
        if (gitpath == null || gitpath.isEmpty()) {
            return List.of("--");
        }
        final var relative = Path.of(gitpath);
        final var resolved = project.resolve(relative).normalize();
        if (relative.isAbsolute() || !resolved.startsWith(project)) {
            throw new IllegalArgumentException("gitpath must be inside the project");
        }
        // Also reject escapes through existing symlink ancestors, including for not-yet-existing files.
        var ancestor = resolved;
        while (!Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.getParent();
        }
        if (!ancestor.toRealPath().startsWith(project)) {
            throw new IllegalArgumentException("gitpath must be inside the project");
        }
        final var path = project.relativize(resolved)
                .toString()
                .replace(project.getFileSystem().getSeparator(), "/");
        return List.of("--", ":(literal)" + (path.isEmpty() ? "." : path));
    }

    private String display(final String name) {
        if (name.chars().anyMatch(c -> c < 32 || c == 127 || c == '"' || c == '\\')) {
            return '"'
                    + name.replace("\\", "\\\\")
                            .replace("\"", "\\\"")
                            .replace("\n", "\\n")
                            .replace("\r", "\\r")
                            .replace("\t", "\\t")
                    + '"';
        }
        return name;
    }

    private Result run(
            final Path project, final int maxBytes, final List<String> arguments, final boolean allowDetached)
            throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Git capture interrupted");
        }
        final var command = new ArrayList<>(
                List.of("git", "--no-pager", "--no-optional-locks", "-c", "diff.suppressBlankEmpty=false"));
        command.addAll(arguments);
        final var builder = new ProcessBuilder(command).directory(project.toFile());
        final var environment = builder.environment();
        // Do not let inherited repository/index overrides redirect this project capture.
        environment.keySet().removeIf(key -> key.startsWith("GIT_"));
        environment.put("GIT_OPTIONAL_LOCKS", "0");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GIT_PAGER", "cat");
        environment.put("LC_ALL", "C");
        final var process = builder.start();
        final var stdout = reader(process, process.getInputStream(), maxBytes, "stdout");
        final var stderr = reader(process, process.getErrorStream(), Math.min(maxBytes, 65_536), "diagnostics");
        final var outThread = Thread.ofVirtual().name("local-diff-stdout").start(stdout);
        final var errThread = Thread.ofVirtual().name("local-diff-stderr").start(stderr);
        try {
            process.getOutputStream().close();
            final var output = stdout.get(30, TimeUnit.SECONDS);
            final var diagnostics = stderr.get(30, TimeUnit.SECONDS);
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Git capture timed out");
            }
            final int exit = process.exitValue();
            if (exit != 0 && !(allowDetached && exit == 1)) {
                throw new IllegalStateException("Git capture failed (exit " + exit + "): " + diagnostics.strip());
            }
            return new Result(output, exit);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Git capture interrupted", e);
        } catch (final ExecutionException e) {
            throw new IllegalStateException(
                    "Cannot read Git capture: " + e.getCause().getMessage(), e.getCause());
        } catch (final TimeoutException e) {
            throw new IllegalStateException("Git capture timed out", e);
        } finally {
            cleanup(process, outThread, errThread);
        }
    }

    private FutureTask<String> reader(
            final Process process, final InputStream stream, final int maxBytes, final String label) {
        return new FutureTask<>(() -> {
            try (stream;
                    final var bytes = new ByteArrayOutputStream(Math.min(maxBytes, 8192))) {
                final var buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (count > maxBytes - bytes.size()) {
                        throw new IOException("Git " + label + " exceeds " + maxBytes + " bytes");
                    }
                    bytes.write(buffer, 0, count);
                }
                return bytes.toString(StandardCharsets.UTF_8);
            } catch (final IOException | RuntimeException e) {
                kill(process);
                throw e;
            }
        });
    }

    private void kill(final Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } finally {
            process.destroyForcibly();
        }
    }

    private void cleanup(final Process process, final Thread stdout, final Thread stderr) {
        boolean interrupted = Thread.interrupted();
        try {
            if (process.isAlive()) {
                kill(process);
            }
            // Killing closes the producer end; readers consume remaining bytes or close on overflow.
            process.waitFor(2, TimeUnit.SECONDS);
            stdout.join(Duration.ofSeconds(2));
            stderr.join(Duration.ofSeconds(2));
        } catch (final InterruptedException e) {
            interrupted = true;
        } finally {
            close(process.getInputStream());
            close(process.getErrorStream());
            close(process.getOutputStream());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void close(final Closeable stream) {
        try {
            stream.close();
        } catch (final IOException ignored) {
            // Best-effort cleanup after the process has been terminated.
        }
    }

    private record Result(String output, int exit) {}

    public record Capture(String raw, String status, String branch, List<String> untracked) {}
}
