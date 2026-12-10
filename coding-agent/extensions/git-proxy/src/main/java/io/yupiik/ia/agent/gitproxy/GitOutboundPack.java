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
package io.yupiik.ia.agent.gitproxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Local-only candidate-minus-base pack reconstruction. Never forwards uploaded pack bytes, updates
 * refs or connects to an upstream. Base provenance, authority, cumulative accounting and publication
 * CAS/intent/recovery remain the caller's responsibility. The returned bytes are not a write grant.
 *
 * <p>The caller must keep the sealed staging namespace and its ancestors immutable and open for this
 * entire operation. Trusted Git, bwrap, prlimit, /usr and libraries must remain immutable. Like the
 * indexer, the reconstruction phase fails closed without a qualified namespace backend; it is not
 * protection against a hostile same-UID host. Native reconstruction has 256 MiB address space, 5 CPU seconds
 * per process, 64 descriptors, one pack thread and a 2 MiB private work tmpfs. Preceding candidate
 * policy validation uses the existing validator's host-native boundary with wall/output bounds,
 * not those reconstruction memory/CPU limits. The shrinking wall
 * deadline also covers local validation and output checks, not cumulative/controller-wide quotas.
 */
public final class GitOutboundPack {
    private static final Pattern SHA1 = Pattern.compile("[0-9a-f]{40}");
    // Only validated object names enter positional arguments, never script text or ref expressions.
    private static final String SCRIPT =
            "/native/git --no-replace-objects --git-dir=/repo rev-list --objects --no-object-names \"$1\" \"^$2\" >"
                    + " /work/objects && /usr/bin/cat /work/objects && /usr/bin/printf '\\n"
                    + "' && /native/git --no-replace-objects --git-dir=/repo pack-objects --stdout --quiet"
                    + " --no-reuse-object --no-reuse-delta --window=0 --depth=0 --threads=1 < /work/objects";
    private final Path git;
    private final Path bubblewrap;
    private final Path prlimit;

    public GitOutboundPack(final Path git, final Path bubblewrap, final Path prlimit) {
        this.git = executable(git);
        this.bubblewrap = executable(bubblewrap);
        this.prlimit = executable(prlimit);
    }

    /** Immutable local evidence and defensive pack bytes; no public evidence-forging constructor. */
    public static final class Result {
        private final GitCandidateValidator.Result candidate;
        private final Set<String> objects;
        private final String checksum;
        private final byte[] pack;

        private Result(
                final GitCandidateValidator.Result candidate,
                final Set<String> objects,
                final String checksum,
                final byte[] pack) {
            this.candidate = candidate;
            this.objects = Set.copyOf(objects);
            this.checksum = checksum;
            this.pack = pack.clone();
        }

        public GitCandidateValidator.Result candidate() {
            return candidate;
        }

        public Set<String> objects() {
            return objects;
        }

        public String packChecksum() {
            return checksum;
        }

        public byte[] packBytes() {
            return pack.clone();
        }
    }

    /** Revalidates policy here; a caller-created validator Result is never accepted as authority. */
    public Result build(
            final GitStagingRepository staging,
            final List<String> allowPathPrefixes,
            final GitPackPreflight.Limits limits)
            throws IOException {
        if (staging == null || limits == null || allowPathPrefixes == null) {
            throw new IOException("Live sealed staging and bounded policy required");
        }
        final var deadline = System.nanoTime() + limits.timeout().toNanos();
        remaining(deadline);
        final var directory = staging.directory();
        final var validated = new GitCandidateValidator(git, 1024, 16 * 1024 * 1024, remainingDuration(deadline))
                .validateUpload(
                        directory, staging.base(), staging.candidate(), allowPathPrefixes, staging.uploadedObjects());
        final var output = run(directory, staging.candidate(), staging.base(), limits, deadline);
        try {
            final var objects = new HashSet<String>();
            int offset = 0;
            while (offset < output.length && output[offset] != '\n') {
                remaining(deadline);
                if (objects.size() >= limits.objects() || offset + 41 > output.length || output[offset + 40] != '\n') {
                    throw new IOException("Malformed or excessive native outbound inventory");
                }
                final var oid = new String(output, offset, 40, StandardCharsets.US_ASCII);
                if (!SHA1.matcher(oid).matches() || !objects.add(oid)) {
                    throw new IOException("Invalid or duplicate outbound object identity");
                }
                offset += 41;
            }
            if (offset >= output.length || !objects.contains(staging.candidate()) || objects.contains(staging.base())) {
                throw new IOException("Outbound inventory does not isolate candidate from base");
            }
            final var pack = Arrays.copyOfRange(output, offset + 1, output.length);
            try {
                final var checked = GitPackPreflight.inspect(pack, remainingLimits(limits, deadline));
                final var packed = new HashSet<String>();
                for (final var object : checked.objects()) {
                    packed.add(object.oid());
                }
                if (!packed.equals(objects)) {
                    throw new IOException("Reconstructed pack differs from exact native candidate inventory");
                }
                // Defense in depth, not a cure for caller namespace races.
                if (!directory.equals(staging.directory())) {
                    throw new IOException("Staging identity changed");
                }
                remaining(deadline);
                return new Result(validated, objects, checked.packChecksum(), pack);
            } finally {
                Arrays.fill(pack, (byte) 0);
            }
        } finally {
            Arrays.fill(output, (byte) 0);
        }
    }

    private byte[] run(
            final Path repository,
            final String candidate,
            final String base,
            final GitPackPreflight.Limits limits,
            final long deadline)
            throws IOException {
        final var command = new ArrayList<>(List.of(
                prlimit.toString(),
                "--as=268435456",
                "--cpu=5",
                "--fsize=262144",
                "--nofile=64",
                "--core=0",
                bubblewrap.toString(),
                "--unshare-all",
                "--die-with-parent",
                "--new-session",
                "--cap-drop",
                "ALL",
                "--ro-bind",
                "/usr",
                "/usr"));
        for (final var library : List.of("/lib", "/lib64")) {
            if (Files.exists(Path.of(library))) {
                command.addAll(List.of("--ro-bind", library, library));
            }
        }
        command.addAll(List.of(
                "--proc",
                "/proc",
                "--dev",
                "/dev",
                "--size",
                "2097152",
                "--tmpfs",
                "/work",
                "--ro-bind",
                git.toString(),
                "/native/git",
                "--ro-bind",
                repository.toString(),
                "/repo",
                "--chdir",
                "/work",
                "--setenv",
                "HOME",
                "/nonexistent",
                "--setenv",
                "GIT_CONFIG_NOSYSTEM",
                "1",
                "--setenv",
                "GIT_CONFIG_GLOBAL",
                "/dev/null",
                "--setenv",
                "GIT_TERMINAL_PROMPT",
                "0",
                "--setenv",
                "GIT_NO_LAZY_FETCH",
                "1",
                "--setenv",
                "LC_ALL",
                "C",
                "--remount-ro",
                "/",
                "/usr/bin/sh",
                "-c",
                SCRIPT,
                "outbound",
                candidate,
                base));
        final var builder = new ProcessBuilder(command).directory(Path.of("/").toFile());
        builder.environment().clear();
        remaining(deadline);
        final var process = builder.start();
        final var stdout = new FutureTask<>(
                () -> bounded(process.getInputStream(), limits.packBytes() + 41 * limits.objects() + 1, process));
        final var stderr = new FutureTask<>(() -> bounded(process.getErrorStream(), 4096, process));
        final var outThread = Thread.ofVirtual().start(stdout);
        final var errThread = Thread.ofVirtual().start(stderr);
        try {
            process.getOutputStream().close();
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) {
                throw new IOException("Outbound construction deadline exceeded");
            }
            final var out = stdout.get(remaining(deadline), TimeUnit.NANOSECONDS);
            final var err = stderr.get(remaining(deadline), TimeUnit.NANOSECONDS);
            if (process.exitValue() != 0 || err.length != 0) {
                throw new IOException("Isolated outbound construction refused; no host fallback");
            }
            return out;
        } catch (final InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Outbound construction interrupted", failure);
        } catch (final ExecutionException | TimeoutException failure) {
            throw new IOException("Outbound construction output unavailable", failure);
        } finally {
            cleanup(process, outThread, errThread);
        }
    }

    private static void cleanup(final Process process, final Thread stdout, final Thread stderr) throws IOException {
        boolean interrupted = Thread.interrupted();
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        IOException failure = null;
        try {
            process.destroyForcibly();
            // Interruption must not skip the remaining independent cleanup attempts.
            while (process.isAlive() && deadline - System.nanoTime() > 0) {
                try {
                    process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
            for (final var stream : List.of(process.getInputStream(), process.getErrorStream())) {
                try {
                    stream.close();
                } catch (final IOException error) {
                    if (failure == null) {
                        failure = error;
                    } else {
                        failure.addSuppressed(error);
                    }
                }
            }
            for (final var reader : List.of(stdout, stderr)) {
                while (reader.isAlive() && deadline - System.nanoTime() > 0) {
                    try {
                        TimeUnit.NANOSECONDS.timedJoin(reader, deadline - System.nanoTime());
                    } catch (final InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            }
            if (process.isAlive() || stdout.isAlive() || stderr.isAlive()) {
                final var pending = new IOException("Outbound construction cleanup pending");
                if (failure != null) {
                    pending.addSuppressed(failure);
                }
                throw pending;
            }
            if (failure != null) {
                throw failure;
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static byte[] bounded(final InputStream input, final int maximum, final Process process)
            throws IOException {
        try (input;
                final var output = new ByteArrayOutputStream()) {
            final var buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > maximum - output.size()) {
                    process.destroyForcibly();
                    throw new IOException("Outbound native output exceeds bounds");
                }
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static GitPackPreflight.Limits remainingLimits(final GitPackPreflight.Limits limits, final long deadline)
            throws IOException {
        return new GitPackPreflight.Limits(
                limits.packBytes(),
                limits.objects(),
                limits.objectBytes(),
                limits.expandedBytes(),
                remainingDuration(deadline));
    }

    private static Duration remainingDuration(final long deadline) throws IOException {
        return Duration.ofNanos(remaining(deadline));
    }

    private static long remaining(final long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0) {
            throw new IOException("Outbound construction expired or interrupted");
        }
        return deadline - System.nanoTime();
    }

    private static Path executable(final Path path) {
        if (path == null
                || !path.isAbsolute()
                || !path.normalize().equals(path)
                || !Files.isRegularFile(path)
                || !Files.isExecutable(path)) {
            throw new IllegalArgumentException("Trusted absolute native executable required");
        }
        return path;
    }
}
