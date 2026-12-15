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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Linux-only local native indexing prerequisite, NEVER a publisher or staging-repository authority.
 * Rechecks the exact quarantined non-delta pack with native index-pack --fsck-objects, in an empty,
 * offline namespace with no repository, alternates, refs, hooks, owner configuration or credentials.
 * Object structure and integrity are checked, NOT connectivity: incremental non-thin packs may
 * reference parent, tree or blob objects in the caller's trusted base. Indexing never assembles
 * that base or certifies that missing references will be supplied. Final candidate validation must
 * enforce full connectivity with fsck --strict after trusted-base assembly.
 * Inspection returns complete inventory metadata; explicit index export additionally returns bounded
 * native index bytes for local staging. Neither API retains a repository or grants publication authority.
 * The temporary native index dies with the namespace.
 * External checks such as .gitmodules references are not waived; unexpected diagnostics still deny.
 *
 * <p>The caller must retain the quarantine and keep its namespaces immutable throughout this call.
 * Git, bubblewrap, prlimit, /usr (including /usr/bin/sh) and runtime libraries must be trusted,
 * immutable installations. This is not confinement against a hostile same-UID host or proof of
 * native-parser correctness. No fallback is attempted if namespace/resource enforcement fails.
 *
 * <p>Bounds: existing pack/inflation limits; one whole-call wall deadline; 256 MiB native address
 * space, 5 CPU seconds per process, one Git indexing thread, 64 descriptors, no core files,
 * 256 KiB per output file and a 2 MiB writable work tmpfs. Output pipes are independently bounded.
 * These are not controller-wide quotas, a whole-process-tree CPU budget, or whole-worker closure.
 * The caller still owns cumulative admission counts and quarantine cleanup/debt.
 */
public final class GitPackNativeIndex {
    private static final Pattern ENTRY = Pattern.compile("([0-9]{1,9}) ([0-9a-f]{40}) \\([0-9a-f]{8}\\)");
    // Fixed script only: no caller bytes, paths, command metadata or refnames become shell syntax.
    private static final String SCRIPT = "/native/git --no-replace-objects index-pack --fsck-objects "
            + "--index-version=2 --threads=1 -o /work/upload.idx /input.pack >&2 && "
            + "/native/git show-index --object-format=sha1 < /work/upload.idx";
    private final Path git;
    private final Path bubblewrap;
    private final Path prlimit;

    public GitPackNativeIndex(final Path git, final Path bubblewrap, final Path prlimit) {
        this.git = executable(git);
        this.bubblewrap = executable(bubblewrap);
        this.prlimit = executable(prlimit);
    }

    /** Metadata only; does not authorize materialization, checkout, forwarding or publication. */
    public record Result(String packChecksum, Set<String> objects, int expandedBytes) {
        public Result {
            objects = Set.copyOf(objects);
        }
    }

    /** Native index bytes for local staging only, never publication permission or base authority. */
    public static final class IndexedPack {
        private final Result result;
        private final byte[] index;

        private IndexedPack(final Result result, final byte[] index) {
            this.result = result;
            this.index = index.clone();
        }

        public Result result() {
            return result;
        }

        public byte[] indexBytes() {
            return index.clone();
        }
    }

    public Result inspect(final GitUploadQuarantine upload, final GitPackPreflight.Limits limits) throws IOException {
        return inspect(upload, limits, false).result();
    }

    /**
     * Exports the bounded native index after complete inventory and index identity checks.
     * The caller still owns input immutability, trusted-base selection and staging lifecycle.
     */
    public IndexedPack index(final GitUploadQuarantine upload, final GitPackPreflight.Limits limits)
            throws IOException {
        return inspect(upload, limits, true);
    }

    private IndexedPack inspect(
            final GitUploadQuarantine upload, final GitPackPreflight.Limits limits, final boolean exportIndex)
            throws IOException {
        if (upload == null || limits == null || upload.packBytes() > limits.packBytes()) {
            throw new IOException("Bounded live quarantine required");
        }
        final var deadline = System.nanoTime() + limits.timeout().toNanos();
        final var file = upload.pack();
        final byte[] input;
        try (final var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            input = stream.readNBytes(limits.packBytes() + 1);
        }
        try {
            if (input.length != upload.packBytes()) {
                throw new IOException("Quarantined pack changed or exceeds bounds");
            }
            final var preflight = GitPackPreflight.inspect(
                    input,
                    new GitPackPreflight.Limits(
                            limits.packBytes(),
                            limits.objects(),
                            limits.objectBytes(),
                            limits.expandedBytes(),
                            Duration.ofNanos(remaining(deadline))));
            final var output = run(file, deadline, preflight.objects().size(), exportIndex);
            if (!new String(output.diagnostics(), StandardCharsets.US_ASCII).equals(preflight.packChecksum() + '\n')) {
                throw new IOException("Unexpected native pack identity or diagnostics");
            }
            final var count = preflight.objects().size();
            final var split = exportIndex ? inventoryEnd(output.inventory(), count) : output.inventory().length;
            final var inventory = inventory(Arrays.copyOf(output.inventory(), split), input.length, count);
            final var expected = new HashSet<String>();
            for (final var entry : preflight.objects()) {
                expected.add(entry.oid());
            }
            if (!inventory.equals(expected)) {
                throw new IOException("Native inventory differs from complete preflight inventory");
            }
            final var index = exportIndex
                    ? Arrays.copyOfRange(output.inventory(), split, output.inventory().length)
                    : new byte[0];
            if (exportIndex) {
                checkIndex(index, preflight.packChecksum(), inventory, input.length);
            }
            // Caller immutability is required; this recheck is defense in depth, not a TOCTOU cure.
            try (final var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                if (!Arrays.equals(input, stream.readNBytes(limits.packBytes() + 1))) {
                    throw new IOException("Quarantined input changed during native indexing");
                }
            }
            remaining(deadline);
            return new IndexedPack(new Result(preflight.packChecksum(), inventory, preflight.expandedBytes()), index);
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    private Output run(final Path pack, final long deadline, final int objects, final boolean exportIndex)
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
                pack.toString(),
                "/input.pack",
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
                exportIndex ? SCRIPT + " && /usr/bin/cat /work/upload.idx" : SCRIPT));
        final var builder = new ProcessBuilder(command).directory(Path.of("/").toFile());
        builder.environment().clear();
        remaining(deadline);
        final var process = builder.start();
        final var maximum = objects * 64 + 1 + (exportIndex ? 1072 + 28 * objects : 0);
        final var stdout = new FutureTask<>(() -> bounded(process.getInputStream(), maximum, process));
        final var stderr = new FutureTask<>(() -> bounded(process.getErrorStream(), 4096, process));
        final var outThread = Thread.ofVirtual().start(stdout);
        final var errThread = Thread.ofVirtual().start(stderr);
        try {
            process.getOutputStream().close();
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) {
                throw new IOException("Native indexing deadline exceeded");
            }
            final var out = stdout.get(remaining(deadline), TimeUnit.NANOSECONDS);
            final var err = stderr.get(remaining(deadline), TimeUnit.NANOSECONDS);
            if (process.exitValue() != 0) {
                throw new IOException("Isolated native indexing refused; no host fallback");
            }
            return new Output(out, err);
        } catch (final InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Native indexing interrupted", failure);
        } catch (final ExecutionException | TimeoutException failure) {
            throw new IOException("Native indexing output unavailable", failure);
        } finally {
            // bwrap owns PID1 and --die-with-parent; never release while its launcher/readers live.
            final var interrupted = Thread.interrupted();
            try {
                process.destroyForcibly();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new IOException("Native indexing cleanup pending");
                }
                process.getInputStream().close();
                process.getErrorStream().close();
                outThread.join(5000);
                errThread.join(5000);
                if (outThread.isAlive() || errThread.isAlive()) {
                    throw new IOException("Native indexing reader cleanup pending");
                }
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Native indexing cleanup interrupted", failure);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private byte[] bounded(final InputStream stream, final int maximum, final Process process) throws IOException {
        try (stream) {
            final var bytes = stream.readNBytes(maximum + 1);
            if (bytes.length > maximum) {
                process.destroyForcibly();
                throw new IOException("Native indexing output bound exceeded");
            }
            return bytes;
        }
    }

    private Set<String> inventory(final byte[] bytes, final int packBytes, final int count) throws IOException {
        final var text = new String(bytes, StandardCharsets.US_ASCII);
        if (!text.endsWith("\n")) {
            throw new IOException("Truncated native inventory");
        }
        final var result = new HashSet<String>();
        final var offsets = new HashSet<Integer>();
        String previous = "";
        for (final var line : text.substring(0, text.length() - 1).split("\n", -1)) {
            final var match = ENTRY.matcher(line);
            if (!match.matches()) {
                throw new IOException("Unsupported native inventory");
            }
            final var offset = Integer.parseInt(match.group(1));
            final var oid = match.group(2);
            if (offset < 12
                    || offset >= packBytes - 20
                    || !offsets.add(offset)
                    || oid.compareTo(previous) <= 0
                    || !result.add(oid)
                    || result.size() > count) {
                throw new IOException("Invalid native inventory membership");
            }
            previous = oid;
        }
        if (result.size() != count) {
            throw new IOException("Incomplete native inventory");
        }
        return Set.copyOf(result);
    }

    private int inventoryEnd(final byte[] output, final int count) throws IOException {
        int lines = 0;
        for (int i = 0; i < output.length && i < count * 64; i++) {
            if (output[i] == '\n' && ++lines == count) {
                return i + 1;
            }
        }
        throw new IOException("Missing bounded native index prelude");
    }

    private void checkIndex(final byte[] index, final String checksum, final Set<String> inventory, final int packBytes)
            throws IOException {
        final var count = inventory.size();
        if (index.length != 1072 + 28 * count) {
            throw new IOException("Unsupported native index length");
        }
        final var input = ByteBuffer.wrap(index);
        if (input.getInt() != 0xff744f63 || input.getInt() != 2) {
            throw new IOException("Unsupported native index format");
        }
        final var sorted = new TreeSet<>(inventory);
        final var counts = new int[256];
        for (final var oid : sorted) {
            counts[Integer.parseInt(oid.substring(0, 2), 16)]++;
        }
        int total = 0;
        for (int i = 0; i < counts.length; i++) {
            total += counts[i];
            if (input.getInt() != total) {
                throw new IOException("Native index fanout differs from inventory");
            }
        }
        final var oidBytes = new byte[20];
        for (final var oid : sorted) {
            input.get(oidBytes);
            if (!HexFormat.of().formatHex(oidBytes).equals(oid)) {
                throw new IOException("Native index membership differs from inventory");
            }
        }
        input.position(input.position() + 4 * count); // Native CRC table; Git validates pack contents.
        final var offsets = new HashSet<Integer>();
        for (int i = 0; i < count; i++) {
            final var offset = input.getInt();
            if (offset < 12 || offset >= packBytes - 20 || !offsets.add(offset)) {
                throw new IOException("Unsupported native index offset");
            }
        }
        input.get(oidBytes);
        if (!HexFormat.of().formatHex(oidBytes).equals(checksum)) {
            throw new IOException("Native index pack identity differs");
        }
        input.get(oidBytes);
        try {
            if (!MessageDigest.isEqual(
                    oidBytes, MessageDigest.getInstance("SHA-1").digest(Arrays.copyOf(index, index.length - 20)))) {
                throw new IOException("Native index checksum differs");
            }
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Required SHA-1 unavailable", failure);
        }
    }

    private static Path executable(final Path path) {
        if (!System.getProperty("os.name").equals("Linux")
                || path == null
                || !path.isAbsolute()
                || !path.normalize().equals(path)
                || !Files.isRegularFile(path, NOFOLLOW_LINKS)
                || !Files.isExecutable(path)) {
            throw new IllegalArgumentException("Trusted absolute Linux native executable required");
        }
        return path;
    }

    private static long remaining(final long deadline) throws IOException {
        final var left = deadline - System.nanoTime();
        if (Thread.currentThread().isInterrupted() || left <= 0) {
            throw new IOException("Native indexing interrupted or expired");
        }
        return left;
    }

    private record Output(byte[] inventory, byte[] diagnostics) {}
}
