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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Local-only prerequisite for mediated writes, not a publication authority or receipt.
 * The controller must supply a private, controller-owned bare staging directory, immutable for
 * the entire call (including its ancestors and objects). Never pass a user worktree or a directory
 * concurrently writable by a worker. Ownership and immutability are caller obligations, not inferred
 * from a path or a filesystem permission check. The trusted absolute native Git executable must
 * and its installed native Git helper directory must likewise remain immutable. No upload quarantine, pack filtering, object-closure attestation,
 * network operation, push API or upstream-write authorization is provided here.
 *
 * <p>Deliberately narrow representation: SHA-1, default format-0 bare config exactly as emitted by
 * {@code git init --bare}, unpacked refs, empty objects/info (if present), no repository indirection,
 * symlinks or special files. In particular, dumb-HTTP metadata and commit graphs are not admitted.
 * Ordinary pack/idx objects are supported by native Git, never parsed here. Changed paths must be
 * ASCII alphanumeric/dot/underscore/hyphen components without dot segments, trailing dots or .git.
 * Allow-prefixes are nonempty relative directory names ending in '/'; they do not imply authority
 * outside that directory. Case-insensitive workflow, .gitmodules and security/security.md/security.txt
 * components are always denied, including directory/file substitutions and transient changes.
 * Unsupported representations fail closed. These path rules are intentionally not a general Git
 * pathname or cross-platform checkout validator. Unchanged base content is not re-authorized.
 */
public final class GitCandidateValidator {
    private static final Pattern SHA1 = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern PATH_SEPARATOR = Pattern.compile("/");
    private static final Pattern HEADER_SEPARATOR = Pattern.compile("\n");
    private static final String CONFIG = "[core]\n\trepositoryformatversion = 0\n\tfilemode = true\n\tbare = true\n";
    private static final Set<String> ROOT_ENTRIES =
            Set.of("HEAD", "config", "description", "hooks", "info", "objects", "refs");
    private static final Set<String> PROTECTED_COMPONENTS =
            Set.of(".gitmodules", "security", "security.md", "security.txt");
    private static final int MAX_ENTRIES = 100_000;

    private final Path git;
    private final int maxCommits;
    private final int maxOutputBytes;
    private final long timeoutNanos;

    /** Limits cover the whole validation, not a fresh allowance for each subprocess. */
    public GitCandidateValidator(
            final Path git, final int maxCommits, final int maxOutputBytes, final Duration timeout) {
        if (git == null || !git.isAbsolute() || !Files.isRegularFile(git) || !Files.isExecutable(git)) {
            throw new IllegalArgumentException("An absolute trusted native Git executable is required");
        }
        if (maxCommits < 1
                || maxCommits > 1024
                || maxOutputBytes < 1
                || maxOutputBytes > 16 * 1024 * 1024
                || timeout == null
                || timeout.isNegative()
                || timeout.isZero()
                || timeout.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("Invalid validation limits");
        }
        this.git = git;
        this.maxCommits = maxCommits;
        this.maxOutputBytes = maxOutputBytes;
        this.timeoutNanos = timeout.toNanos();
    }

    /** Only successful local validations return a result; all denials throw IOException. */
    public Result validate(
            final Path staging, final String base, final String candidate, final List<String> allowPathPrefixes)
            throws IOException {
        return validate(staging, base, candidate, allowPathPrefixes, null);
    }

    /**
     * Additionally refuses every uploaded object outside the candidate's reachable graph.
     * Inventory must come from the exact immutable upload, not a worker-supplied list.
     * This does not certify that the inventory is complete or authorize forwarding its pack;
     * outbound publication still needs a freshly reconstructed candidate-only graph.
     */
    public Result validateUpload(
            final Path staging,
            final String base,
            final String candidate,
            final List<String> allowPathPrefixes,
            final Set<String> uploadedObjects)
            throws IOException {
        if (uploadedObjects == null || uploadedObjects.isEmpty() || uploadedObjects.size() > 4096) {
            throw new IOException("Bounded complete upload inventory required");
        }
        final var inventory = new TreeSet<String>();
        for (final var oid : uploadedObjects) {
            requireSha1(oid);
            inventory.add(oid);
        }
        return validate(staging, base, candidate, allowPathPrefixes, inventory);
    }

    private Result validate(
            final Path staging,
            final String base,
            final String candidate,
            final List<String> allowPathPrefixes,
            final Set<String> uploadedObjects)
            throws IOException {
        requireSha1(base);
        requireSha1(candidate);
        if (base.equals(candidate)) {
            throw new IOException("Candidate must differ from base");
        }
        final var prefixes = List.copyOf(allowPathPrefixes);
        if (prefixes.isEmpty()) {
            throw new IOException("At least one directory prefix is required");
        }
        for (final var prefix : prefixes) {
            if (!prefix.endsWith("/")) {
                throw new IOException("Allow-prefix must end in slash");
            }
            checkPath(prefix.substring(0, prefix.length() - 1));
        }
        final var budget = new Budget(System.nanoTime() + timeoutNanos, maxOutputBytes);
        inspectRepository(staging, budget);
        if (!"true\n".equals(text(run(staging, budget, "rev-parse", "--is-bare-repository")))) {
            throw new IOException("Not a bare staging repository");
        }
        requireCommit(staging, budget, base);
        requireCommit(staging, budget, candidate);
        // The base can contain an empty subtree which disappears without a recursive diff path.
        // Refuse this unsupported representation on both sides, including deletion-only changes.
        checkTreeRepresentation(run(staging, budget, "ls-tree", "-r", "-t", "-z", "--full-tree", base), false);
        final var commits = new ArrayList<String>();
        final var changed = new TreeSet<String>();
        String current = candidate;
        String candidateTree = null;
        while (!current.equals(base)) {
            if (commits.size() >= maxCommits) {
                throw new IOException("Introduced commit limit exceeded or base not reached");
            }
            requireCommit(staging, budget, current);
            final var commit = commitHeader(run(staging, budget, "cat-file", "commit", current));
            checkTreeRepresentation(
                    run(staging, budget, "ls-tree", "-r", "-t", "-z", "--full-tree", commit.tree()), true);
            if (candidateTree == null) {
                candidateTree = commit.tree();
                if (!"tree\n".equals(text(run(staging, budget, "cat-file", "-t", candidateTree)))) {
                    throw new IOException("Candidate tree missing or not a tree");
                }
            }
            // Explicit parent pair: every intermediate change is checked, not just the net tip diff.
            final var paths = run(
                    staging,
                    budget,
                    "diff-tree",
                    "--no-commit-id",
                    "--name-only",
                    "-r",
                    "-z",
                    "--no-renames",
                    "--no-ext-diff",
                    "--no-textconv",
                    "--ignore-submodules=none",
                    commit.parent(),
                    current,
                    "--");
            checkChanges(paths, prefixes, changed);
            commits.add(current);
            current = commit.parent();
        }
        Collections.reverse(commits);
        run(staging, budget, "fsck", "--strict", "--no-reflogs", "--no-dangling", base, candidate);
        if (uploadedObjects != null) {
            final var missing = new TreeSet<>(uploadedObjects);
            final var closure = run(staging, budget, "rev-list", "--objects", "--no-object-names", candidate);
            for (int offset = 0; offset < closure.length; offset += 41) {
                budget.remainingNanos();
                if (offset + 41 > closure.length || closure[offset + 40] != '\n') {
                    throw new IOException("Unsupported native object inventory");
                }
                final var oid = new String(closure, offset, 40, StandardCharsets.US_ASCII);
                requireSha1(oid);
                missing.remove(oid);
            }
            if (!missing.isEmpty()) {
                throw new IOException("Upload contains objects outside the candidate graph");
            }
        }
        budget.remainingNanos();
        return new Result(base, candidate, candidateTree, commits, List.copyOf(changed));
    }

    /** Immutable local evidence only. Commits are oldest-first; paths are sorted and deduplicated. */
    public record Result(
            String base,
            String candidate,
            String candidateTree,
            List<String> introducedCommits,
            List<String> changedPaths) {
        public Result {
            introducedCommits = List.copyOf(introducedCommits);
            changedPaths = List.copyOf(changedPaths);
        }
    }

    private void requireCommit(final Path staging, final Budget budget, final String oid) throws IOException {
        if (!"commit\n".equals(text(run(staging, budget, "cat-file", "-t", oid)))) {
            throw new IOException("Expected native commit object");
        }
    }

    private CommitHeader commitHeader(final byte[] bytes) throws IOException {
        // Decode only the structural ASCII header. Messages and identities need not be ASCII.
        final var raw = new String(bytes, StandardCharsets.ISO_8859_1);
        final var end = raw.indexOf("\n\n");
        if (end < 0) {
            throw new IOException("Unsupported commit header");
        }
        final var lines = HEADER_SEPARATOR.split(raw.substring(0, end), -1);
        if (!lines[0].startsWith("tree ")) {
            throw new IOException("Missing tree header");
        }
        final var tree = lines[0].substring(5);
        requireSha1(tree);
        String parent = null;
        boolean parentsEnded = false;
        for (int i = 1; i < lines.length; i++) {
            final var line = lines[i];
            if (line.startsWith("parent ")) {
                if (parent != null || parentsEnded) {
                    throw new IOException("Only exact linear parent history is supported");
                }
                parent = line.substring(7);
                requireSha1(parent);
            } else {
                parentsEnded = true;
                if (line.startsWith("tree ") || line.startsWith("parent") || line.indexOf('\r') != -1) {
                    throw new IOException("Ambiguous commit header");
                }
            }
        }
        if (parent == null) {
            throw new IOException("History does not reach admitted base");
        }
        return new CommitHeader(tree, parent);
    }

    private record CommitHeader(String tree, String parent) {}

    private void checkTreeRepresentation(final byte[] bytes, final boolean checkModes) throws IOException {
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == 0) {
                final var entry = new String(bytes, start, i - start, StandardCharsets.ISO_8859_1);
                final var directory = entry.startsWith("040000 tree ");
                if (checkModes
                        && !directory
                        && !entry.startsWith("100644 blob ")
                        && !entry.startsWith("100755 blob ")) {
                    throw new IOException("Symlink, gitlink or unsupported tree mode");
                }
                // Recursive name-only diffs omit empty directory entries. Refuse that unsupported
                // representation instead of allowing an unobserved out-of-policy tree mutation.
                if (directory && entry.startsWith("040000 tree 4b825dc642cb6eb9a060e54bf8d69288fbee4904\t")) {
                    throw new IOException("Empty subtree entries are unsupported");
                }
                start = i + 1;
            }
        }
        if (start != bytes.length) {
            throw new IOException("Unterminated native tree output");
        }
    }

    private void checkChanges(final byte[] bytes, final List<String> prefixes, final Set<String> changed)
            throws IOException {
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == 0) {
                // ASCII is a strict UTF-8 subset: reject rather than repair malformed/non-ASCII bytes.
                for (int j = start; j < i; j++) {
                    if (bytes[j] < 0) {
                        throw new IOException("Unsupported non-ASCII path");
                    }
                }
                final var path = new String(bytes, start, i - start, StandardCharsets.US_ASCII);
                checkPath(path);
                final var lower = path.toLowerCase(Locale.ROOT);
                for (final var component : PATH_SEPARATOR.split(lower, -1)) {
                    if (PROTECTED_COMPONENTS.contains(component)) {
                        throw new IOException("Protected security or submodule path");
                    }
                }
                if (lower.equals(".github/workflows") || lower.startsWith(".github/workflows/")) {
                    throw new IOException("Protected workflow path");
                }
                if (prefixes.stream().noneMatch(path::startsWith)) {
                    throw new IOException("Changed path outside allowed directories");
                }
                changed.add(path);
                start = i + 1;
            }
        }
        if (start != bytes.length) {
            throw new IOException("Unterminated native path output");
        }
    }

    private void checkPath(final String path) throws IOException {
        if (path.isEmpty() || path.length() > 4096) {
            throw new IOException("Invalid path length");
        }
        for (final var component : PATH_SEPARATOR.split(path, -1)) {
            if (!COMPONENT.matcher(component).matches()
                    || component.endsWith(".")
                    || component.equalsIgnoreCase(".git")) {
                throw new IOException("Unsupported or ambiguous path");
            }
        }
    }

    private static void requireSha1(final String oid) throws IOException {
        if (oid == null || !SHA1.matcher(oid).matches()) {
            throw new IOException("Full lowercase SHA-1 required");
        }
    }

    private void inspectRepository(final Path staging, final Budget budget) throws IOException {
        if (staging == null
                || !staging.isAbsolute()
                || !staging.normalize().equals(staging)
                || !staging.toRealPath().equals(staging)
                || !Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Canonical controller-owned bare directory required");
        }
        // Before invoking Git at all: reject indirection and all unknown root representations.
        int entries = 0;
        try (final var walk = Files.walk(staging)) {
            final var iterator = walk.iterator();
            while (iterator.hasNext()) {
                budget.remainingNanos();
                final var path = iterator.next();
                if (++entries > MAX_ENTRIES
                        || Files.isSymbolicLink(path)
                        || (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                                && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
                    throw new IOException("Unsupported staging entry or entry limit exceeded");
                }
                if (path.equals(staging)) {
                    continue;
                }
                final var relative = staging.relativize(path);
                final var name = relative.toString();
                if (!ROOT_ENTRIES.contains(relative.getName(0).toString())
                        || name.equals("info/grafts")
                        || name.equals("refs/replace")
                        || name.startsWith("objects/info/")
                        || name.endsWith(".promisor")) {
                    throw new IOException("Repository indirection or unsupported layout");
                }
            }
        }
        for (final var directory : List.of("objects", "refs")) {
            if (!Files.isDirectory(staging.resolve(directory), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing bare repository directory");
            }
        }
        try (final var input = Files.newInputStream(staging.resolve("config"))) {
            if (!CONFIG.equals(text(input.readNBytes(1024)))) {
                throw new IOException("Only minimal default format-0 bare config is admitted");
            }
        }
    }

    private byte[] run(final Path staging, final Budget budget, final String... arguments) throws IOException {
        budget.remainingNanos();
        final var argv = new ArrayList<>(List.of(
                git.toString(),
                "--no-replace-objects",
                "--no-pager",
                "--no-optional-locks",
                "--git-dir=" + staging,
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "core.attributesFile=/dev/null",
                "-c",
                "core.commitGraph=false",
                "-c",
                "protocol.allow=never",
                "-c",
                "gc.auto=0",
                "-c",
                "maintenance.auto=false"));
        argv.addAll(List.of(arguments));
        final var builder = new ProcessBuilder(argv).directory(staging.toFile()).redirectErrorStream(true);
        final var env = builder.environment();
        env.clear();
        env.put("PATH", "/dev/null");
        env.put("HOME", "/dev/null");
        env.put("XDG_CONFIG_HOME", "/dev/null");
        env.put("LC_ALL", "C");
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_SYSTEM", "/dev/null");
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        // fsck invokes Git's installed refs/multi-pack-index helpers. Clearing inherited overrides
        // leaves only the trusted native installation's compiled-in helper directory.
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_NO_REPLACE_OBJECTS", "1");
        env.put("GIT_NO_LAZY_FETCH", "1");
        env.put("GIT_ATTR_NOSYSTEM", "1");
        final var process = builder.start();
        final var read = new FutureTask<byte[]>(() -> process.getInputStream().readNBytes(budget.bytes + 1));
        final var reader = Thread.startVirtualThread(read);
        try {
            process.getOutputStream().close();
            final var output = read.get(budget.remainingNanos(), TimeUnit.NANOSECONDS);
            if (output.length > budget.bytes) {
                throw new IOException("Native Git output limit exceeded");
            }
            budget.bytes -= output.length;
            if (!process.waitFor(budget.remainingNanos(), TimeUnit.NANOSECONDS)) {
                throw new IOException("Native Git deadline exceeded");
            }
            if (process.exitValue() != 0) {
                // Never expose arbitrary repository content or native diagnostics to a caller.
                throw new IOException("Native Git rejected staging objects");
            }
            return output;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Validation interrupted");
        } catch (final TimeoutException | ExecutionException e) {
            throw new IOException("Native Git deadline or output failure");
        } finally {
            cleanup(process, reader);
        }
    }

    private void cleanup(final Process process, final Thread reader) throws IOException {
        // Installed native helpers can inherit stdout. Terminate them before the parent so an
        // orphan cannot keep the reader blocked. The installation is trusted, not hostile code.
        final var descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        reader.interrupt();
        boolean interrupted = Thread.interrupted();
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        try {
            while (process.isAlive() || reader.isAlive()) {
                final var remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("Native Git process or reader cleanup remains pending");
                }
                try {
                    if (process.isAlive()) {
                        process.waitFor(remaining, TimeUnit.NANOSECONDS);
                    } else {
                        reader.join(Duration.ofNanos(remaining));
                    }
                } catch (final InterruptedException failure) {
                    // Finish bounded cleanup even if cancellation arrives during the wait.
                    interrupted = true;
                }
            }
            // Closing a pipe while its reader holds the stream lock can itself block. Only close
            // after termination and reader completion, never before the bounded waits above.
            process.getInputStream().close();
            process.getErrorStream().close();
            process.getOutputStream().close();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static final class Budget {
        private final long deadline;
        private int bytes;

        private Budget(final long deadline, final int bytes) {
            this.deadline = deadline;
            this.bytes = bytes;
        }

        private long remainingNanos() throws IOException {
            final var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("Validation deadline exceeded");
            }
            return remaining;
        }
    }
}
