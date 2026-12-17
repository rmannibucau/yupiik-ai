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

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitCandidateValidatorTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final String ABSENT = "0123456789012345678901234567890123456789";
    private static final Pattern PATH_SEPARATOR = Pattern.compile("/");

    @TempDir
    Path temporary;

    private Path repository;
    private String emptyTree;
    private String base;
    private GitCandidateValidator validator;

    @BeforeEach
    void initialize() throws Exception {
        Assumptions.assumeTrue(
                System.getProperty("os.name").equals("Linux") && Files.isExecutable(GIT),
                "Requires the Linux native Git fixture toolchain");
        repository = temporary.resolve("staging.git");
        git(new byte[0], Map.of(), "init", "--bare", "--object-format=sha1", "--template=", repository.toString());
        emptyTree = git(new byte[0], "mktree");
        base = commit(emptyTree);
        validator = new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(10));
    }

    @Test
    void linearResultHasExactTreeCommitsAndPathsAndIsImmutable() throws Exception {
        final var firstTree = tree("src/One.java");
        final var first = commit(firstTree, base);
        final var secondTree = tree("src/Two.java");
        final var second = commit(secondTree, first);
        final var result = validator.validate(repository, base, second, List.of("src/"));
        assertEquals(base, result.base());
        assertEquals(second, result.candidate());
        assertEquals(secondTree, result.candidateTree());
        assertEquals(List.of(first, second), result.introducedCommits());
        assertEquals(List.of("src/One.java", "src/Two.java"), result.changedPaths());
        assertThrows(
                UnsupportedOperationException.class, () -> result.changedPaths().add("other"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> result.introducedCommits().clear());
        // An empty commit is a valid distinct commit, even if its tree equals the base tree.
        assertTrue(validator
                .validate(repository, base, commit(emptyTree, base), List.of("src/"))
                .changedPaths()
                .isEmpty());
    }

    @Test
    void uploadInventoryMustBeInsideTheExactCandidateGraph() throws Exception {
        final var content = blob();
        final var candidate = commit(tree("src/allowed", content), base);
        final var reachable = git(new byte[0], "rev-list", "--objects", "--no-object-names", candidate)
                .lines()
                .collect(toSet());
        final var expected = validator.validate(repository, base, candidate, List.of("src/"));
        assertEquals(expected, validator.validateUpload(repository, base, candidate, List.of("src/"), reachable));
        // Reusing a reachable base object is permitted; a sibling commit is not reachable.
        assertEquals(expected, validator.validateUpload(repository, base, candidate, List.of("src/"), Set.of(base)));
        final var unrelated = commit(tree("src/unrelated", content), base);
        final var unusedBlob =
                git("unreachable secret".getBytes(StandardCharsets.US_ASCII), "hash-object", "-w", "--stdin");
        assertThrows(
                IOException.class,
                () -> validator.validateUpload(
                        repository, base, candidate, List.of("src/"), Set.of(candidate, unrelated)));
        assertThrows(
                IOException.class,
                () -> validator.validateUpload(
                        repository, base, candidate, List.of("src/"), Set.of(candidate, unusedBlob)));
        assertThrows(
                IOException.class,
                () -> validator.validateUpload(repository, base, candidate, List.of("src/"), Set.of(ABSENT)));
        // Unreachable valid objects do not alter the original local candidate API's semantics.
        assertEquals(expected, validator.validate(repository, base, candidate, List.of("src/")));
    }

    @Test
    void malformedOrOverCapacityUploadInventoryIsNotAdmission() {
        assertThrows(
                IOException.class, () -> validator.validateUpload(repository, base, ABSENT, List.of("src/"), null));
        assertThrows(
                IOException.class, () -> validator.validateUpload(repository, base, ABSENT, List.of("src/"), Set.of()));
        assertThrows(
                IOException.class,
                () -> validator.validateUpload(repository, base, ABSENT, List.of("src/"), Set.of("HEAD")));
        final var excessive = new HashSet<String>();
        for (int i = 1; i <= 4097; i++) {
            excessive.add(String.format(Locale.ROOT, "%040x", i));
        }
        assertThrows(
                IOException.class,
                () -> validator.validateUpload(repository, base, ABSENT, List.of("src/"), excessive));
    }

    @Test
    void checksEveryIntroducedCommitIncludingTransientAddDelete() throws Exception {
        final var introduced = commit(tree("outside/secret.txt"), base);
        final var removed = commit(emptyTree, introduced);
        assertDenied(base, introduced, List.of("src/"));
        assertDenied(base, removed, List.of("src/"));
        final var allowed = commit(tree("src/temporary.txt"), base);
        final var reverted = commit(emptyTree, allowed);
        assertEquals(
                List.of("src/temporary.txt"),
                validator.validate(repository, base, reverted, List.of("src/")).changedPaths());
        assertDenied(base, commit(tree("src-other/escape.txt"), base), List.of("src/"));
    }

    @Test
    void mandatoryDenialsCannotBeAllowedOrHiddenByDeletion() throws Exception {
        final var paths = List.of(
                ".github/workflows/build.yml",
                ".github/workflows",
                ".github/WORKFLOWS/build.yml",
                "src/.gitmodules",
                "src/SECURITY.md",
                ".github/SECURITY.md",
                "src/security.txt",
                "src/security/policy.md",
                ".gitmodules");
        final var trees = singlePathTrees(paths, blob());
        for (int i = 0; i < paths.size() - 1; i++) {
            final var prefix = paths.get(i).startsWith(".github/") ? ".github/" : "src/";
            final var introduced = commit(trees[i], base);
            final var removed = commit(emptyTree, introduced);
            assertDenied(base, introduced, List.of(prefix));
            assertDenied(base, removed, List.of(prefix));
            // Deletion of pre-existing protected content is forbidden too.
            assertDenied(introduced, removed, List.of(prefix));
        }
        // Root .gitmodules cannot be covered by any supported directory prefix in the first place.
        assertDenied(base, commit(trees[trees.length - 1], base), List.of("src/"));
    }

    private String[] singlePathTrees(final List<String> paths, final String content) throws Exception {
        // Build independent single-path trees, batching by height rather than mixing paths.
        final var components =
                paths.stream().map(path -> PATH_SEPARATOR.split(path, -1)).toList();
        final var trees = new String[paths.size()];
        final var height =
                components.stream().mapToInt(parts -> parts.length).max().orElseThrow();
        for (int level = 0; level < height; level++) {
            final var input = new StringBuilder();
            final var indexes = new ArrayList<Integer>();
            for (int i = 0; i < components.size(); i++) {
                final var parts = components.get(i);
                if (level < parts.length) {
                    indexes.add(i);
                    input.append(level == 0 ? "100644 blob " + content : "040000 tree " + trees[i])
                            .append('\t')
                            .append(parts[parts.length - level - 1])
                            .append("\0\0");
                }
            }
            final var ids = git(input.toString().getBytes(StandardCharsets.UTF_8), "mktree", "-z", "--batch")
                    .lines()
                    .toList();
            assertEquals(indexes.size(), ids.size(), "Native mktree must yield one tree per input record");
            for (int i = 0; i < ids.size(); i++) {
                trees[indexes.get(i)] = ids.get(i);
            }
        }
        return trees;
    }

    @Test
    void renameCannotHideProtectedSource() throws Exception {
        final var protectedBase = commit(tree(".github/workflows/old.yml"), base);
        final var renamed = commit(tree("src/old.yml"), protectedBase);
        assertDenied(protectedBase, renamed, List.of("src/", ".github/"));
    }

    @Test
    void rejectsMergeUnrelatedReverseAndOverlongHistory() throws Exception {
        final var first = commit(tree("src/a"), base);
        final var other = commit(tree("src/b"), base);
        assertDenied(base, commit(emptyTree, first, other), List.of("src/"));
        assertDenied(base, commit(tree("src/unrelated")), List.of("src/"));
        assertDenied(first, base, List.of("src/"));
        final var second = commit(emptyTree, first);
        final var oneCommit = new GitCandidateValidator(GIT, 1, 1024 * 1024, Duration.ofSeconds(10));
        assertThrows(IOException.class, () -> oneCommit.validate(repository, base, second, List.of("src/")));
    }

    @Test
    void exactIdsAndNativeCommitTypesAreRequired() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var blob = git("blob".getBytes(StandardCharsets.UTF_8), "hash-object", "-w", "--stdin");
        final var tag = git(
                ("object " + candidate
                                + "\n"
                                + "type commit\n"
                                + "tag candidate\n"
                                + "tagger Fixture <fixture@example.invalid> 1 +0000\n\n"
                                + "tag\n")
                        .getBytes(StandardCharsets.UTF_8),
                "mktag");
        for (final var invalid : List.of(
                blob,
                emptyTree,
                tag,
                ABSENT,
                "HEAD",
                "--help",
                candidate.substring(0, 12),
                candidate.toUpperCase(Locale.ROOT))) {
            assertDenied(base, invalid, List.of("src/"));
            assertDenied(invalid, candidate, List.of("src/"));
        }
        assertDenied(base, base, List.of("src/"));
    }

    @Test
    void strictPathDecodingAndPrefixValidation() throws Exception {
        for (final var path : List.of(
                "src/a b",
                "src/a\nb",
                "src/a\\b",
                "src/a:b",
                "src/trailing.",
                "src/../escape",
                "src/./escape",
                "src//escape",
                "src/.GIT/config",
                "src/caf\u00e9")) {
            assertDenied(base, commit(tree(path), base), List.of("src/"));
        }
        // Malformed UTF-8 bytes must not be repaired into an apparently allowed name.
        final var badName = new byte[] {'b', 'a', 'd', (byte) 0xff};
        final var subtree = rawTree(badName, blob());
        final var root =
                git(("040000 tree " + subtree + "\tsrc\0").getBytes(StandardCharsets.US_ASCII), "mktree", "-z");
        assertDenied(base, commit(root, base), List.of("src/"));
        final var candidate = commit(tree("src/a"), base);
        for (final var prefixes : List.of(
                List.<String>of(), List.of(""), List.of("/"), List.of("src"), List.of("src/../"), List.of("src//"))) {
            assertDenied(base, candidate, prefixes);
        }
    }

    @Test
    void rejectsReplaceRefsAlternatesGraftsShallowAndConfigIndirection() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        for (final var name : List.of(
                "objects/info/alternates",
                "objects/info/http-alternates",
                "info/grafts",
                "shallow",
                "commondir",
                "gitdir",
                "config.worktree",
                "packed-refs",
                "objects/pack/test.promisor")) {
            final var control = repository.resolve(name);
            Files.createDirectories(control.getParent());
            Files.writeString(control, "untrusted\n");
            assertDenied(base, candidate, List.of("src/"));
            Files.delete(control);
        }
        final var replacement = repository.resolve("refs/replace").resolve(candidate);
        Files.createDirectories(replacement.getParent());
        Files.writeString(replacement, base + "\n");
        assertDenied(base, candidate, List.of("src/"));
        Files.delete(replacement);
        Files.delete(replacement.getParent());
        assertEquals(
                candidate,
                validator.validate(repository, base, candidate, List.of("src/")).candidate());
    }

    @Test
    void rejectsEveryNonminimalConfigBeforeGitCanReadIncludesOrHelpers() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var config = repository.resolve("config");
        final var original = Files.readString(config);
        final var marker = temporary.resolve("must-not-exist");
        for (final var injected : List.of(
                "[include]\n path = " + temporary.resolve("external-config") + "\n",
                "[includeIf \"gitdir:**\"]\n path = /dev/null\n",
                "[core]\n hooksPath = /tmp/untrusted\n",
                "[core]\n sshCommand = touch " + marker + "\n",
                "[diff]\n external = touch " + marker + "\n",
                "[credential]\n helper = !touch " + marker + "\n",
                "[extensions]\n objectFormat = sha256\n",
                "[extensions]\n worktreeConfig = true\n",
                "[remote \"origin\"]\n promisor = true\n")) {
            Files.writeString(config, original + injected);
            assertDenied(base, candidate, List.of("src/"));
            assertFalse(Files.exists(marker));
        }
        Files.writeString(config, original.replace("repositoryformatversion = 0", "repositoryformatversion = 1"));
        assertDenied(base, candidate, List.of("src/"));
        Files.writeString(config, original);
        assertEquals(
                candidate,
                validator.validate(repository, base, candidate, List.of("src/")).candidate());
    }

    @Test
    void rejectsFilesystemSymlinksAndWorktrees() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var linkedEntry = repository.resolve("hooks/linked");
        Files.createDirectories(linkedEntry.getParent());
        Files.createSymbolicLink(linkedEntry, temporary);
        assertDenied(base, candidate, List.of("src/"));
        Files.delete(linkedEntry);
        final var alias = temporary.resolve("alias.git");
        Files.createSymbolicLink(alias, repository);
        assertThrows(IOException.class, () -> validator.validate(alias, base, candidate, List.of("src/")));
        final var worktree = temporary.resolve("worktree");
        git(new byte[0], Map.of(), "init", "--template=", worktree.toString());
        assertThrows(IOException.class, () -> validator.validate(worktree, base, candidate, List.of("src/")));
        assertThrows(
                IOException.class,
                () -> validator.validate(repository.resolve("../staging.git"), base, candidate, List.of("src/")));
    }

    @Test
    void nativePackedObjectsRemainLocallyValidatable() throws Exception {
        final var candidate = commit(tree("src/packed"), base);
        git(new byte[0], "update-ref", "refs/heads/fixture", candidate);
        // Do not generate dumb-HTTP objects/info/packs: this validator admits empty objects/info only.
        git(new byte[0], "repack", "-adn", "--threads=1");
        try (final var packs = Files.list(repository.resolve("objects/pack"))) {
            assertTrue(packs.anyMatch(path -> path.toString().endsWith(".pack")));
        }
        assertEquals(
                List.of("src/packed"),
                validator.validate(repository, base, candidate, List.of("src/")).changedPaths());
    }

    @Test
    void outputAndWholeValidationDeadlineAreBounded() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var tinyOutput = new GitCandidateValidator(GIT, 8, 4, Duration.ofSeconds(10));
        assertThrows(IOException.class, () -> tinyOutput.validate(repository, base, candidate, List.of("src/")));
        final var tinyTime = new GitCandidateValidator(GIT, 8, 1024, Duration.ofNanos(1));
        assertThrows(IOException.class, () -> tinyTime.validate(repository, base, candidate, List.of("src/")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitCandidateValidator(Path.of("git"), 8, 1024, Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class, () -> new GitCandidateValidator(GIT, 0, 1024, Duration.ofSeconds(1)));
        final var largeCommit =
                git(new byte[0], "commit-tree", emptyTree, "-p", base, "-m", "large-message-" + "x".repeat(16_384));
        final var boundedOutput = new GitCandidateValidator(GIT, 8, 1024, Duration.ofSeconds(10));
        assertThrows(IOException.class, () -> boundedOutput.validate(repository, base, largeCommit, List.of("src/")));
    }

    @Test
    void symlinksGitlinksAndMalformedCommitObjectsAreDenied() throws Exception {
        final var link =
                git(("120000 blob " + blob() + "\tlink\0").getBytes(StandardCharsets.US_ASCII), "mktree", "-z");
        final var submodule =
                git(("160000 commit " + base + "\tsubmodule\0").getBytes(StandardCharsets.US_ASCII), "mktree", "-z");
        for (final var unsafe : List.of(link, submodule)) {
            final var root =
                    git(("040000 tree " + unsafe + "\tsrc\0").getBytes(StandardCharsets.US_ASCII), "mktree", "-z");
            assertDenied(base, commit(root, base), List.of("src/"));
        }
        // Native object handling, not our structural parent reader, must reject invalid commits.
        final var malformed = "tree " + tree("src/a") + "\nparent " + base + "\n\nmissing identities\n";
        final var candidate = git(
                malformed.getBytes(StandardCharsets.US_ASCII),
                "hash-object",
                "--literally",
                "-t",
                "commit",
                "-w",
                "--stdin");
        assertDenied(base, candidate, List.of("src/"));
    }

    @Test
    void emptySubtreesCannotHideOutOfPolicyOrProtectedChanges() throws Exception {
        for (final var path : List.of(
                "outside", "security", "src", "outside/nested", ".github/workflows", "src/security", "src/allowed")) {
            String root = emptyTree;
            final var components = PATH_SEPARATOR.split(path);
            for (int i = components.length - 1; i >= 0; i--) {
                root = git(
                        ("040000 tree " + root + "\t" + components[i] + "\0").getBytes(StandardCharsets.US_ASCII),
                        "mktree",
                        "-z");
            }
            final var withEmptySubtree = commit(root, base);
            final var removed = commit(emptyTree, withEmptySubtree);
            assertDenied(base, withEmptySubtree, List.of("src/", ".github/"));
            // A clean final tree cannot hide a transient empty-subtree addition in history.
            assertDenied(base, removed, List.of("src/", ".github/"));
            // Recursive name-only diff emits nothing when the base-only empty entry is deleted.
            assertDenied(withEmptySubtree, removed, List.of("src/", ".github/"));
        }
    }

    @Test
    void looseObjectContentMustHashToItsRequestedIdentity() throws Exception {
        final var first = commit(tree("src/first"), base);
        final var other = commit(tree("src/other"), base);
        final var object =
                repository.resolve("objects").resolve(first.substring(0, 2)).resolve(first.substring(2));
        final var replacement =
                repository.resolve("objects").resolve(other.substring(0, 2)).resolve(other.substring(2));
        Files.delete(object);
        Files.copy(replacement, object);
        assertDenied(base, first, List.of("src/"));
    }

    @Test
    void nativeIntegrityChecksBindTreesBlobsAndBaseToTheirIds() throws Exception {
        final var originalBlob = blob();
        final var otherBlob = git("changed\n".getBytes(StandardCharsets.US_ASCII), "hash-object", "-w", "--stdin");
        final var originalTree = tree("src/first");
        final var otherTree = tree("src/other");
        final var candidate = commit(originalTree, base);
        final var otherBase = commit(emptyTree);
        // All replacements are well-formed native objects with allowed paths. Merely asking
        // cat-file/ls-tree/diff-tree for the object by its filename is not hash verification.
        for (final var pair :
                List.of(List.of(originalBlob, otherBlob), List.of(originalTree, otherTree), List.of(base, otherBase))) {
            final var object = repository
                    .resolve("objects")
                    .resolve(pair.get(0).substring(0, 2))
                    .resolve(pair.get(0).substring(2));
            final var replacement = repository
                    .resolve("objects")
                    .resolve(pair.get(1).substring(0, 2))
                    .resolve(pair.get(1).substring(2));
            final var original = Files.readAllBytes(object);
            try {
                Files.delete(object);
                Files.write(object, Files.readAllBytes(replacement));
                assertDenied(base, candidate, List.of("src/"));
            } finally {
                Files.deleteIfExists(object);
                Files.write(object, original);
            }
            assertEquals(
                    candidate,
                    validator
                            .validate(repository, base, candidate, List.of("src/"))
                            .candidate());
        }
    }

    @Test
    void runningProcessIsReapedOnDeadlineAndOutputFailure() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        for (final var mode : List.of("deadline", "overflow", "inherited-pipe", "closed-pipe", "nonzero")) {
            final var overflow = mode.equals("overflow");
            final var pid = temporary.resolve("helper-" + mode + ".pid");
            final var helper = temporary.resolve("helper-" + mode);
            // Fixture-only trusted executable to force the native runner's failure boundaries.
            Files.writeString(
                    helper,
                    "#!/bin/sh\nprintf '%s' \"$$\" > '" + pid + "'\n"
                            + (overflow ? "printf 'output exceeding the four byte ceiling'\n" : "")
                            + switch (mode) {
                                case "inherited-pipe" -> "/bin/sleep 30 &\nwait\n";
                                case "closed-pipe" -> "exec 1>&- 2>&-\nexec /bin/sleep 30\n";
                                case "nonzero" -> "exit 7\n";
                                default -> "exec /bin/sleep 30\n";
                            });
            Files.setPosixFilePermissions(helper, PosixFilePermissions.fromString("rwx------"));
            final var bounded = new GitCandidateValidator(helper, 8, overflow ? 4 : 1024, Duration.ofSeconds(1));
            final var start = System.nanoTime();
            final var failure = assertThrows(
                    IOException.class, () -> bounded.validate(repository, base, candidate, List.of("src/")));
            assertFalse(failure.getMessage().contains("cleanup"), "Process and reader cleanup must finish");
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "Cleanup must remain bounded");
            final var identity = Long.parseLong(Files.readString(pid));
            assertFalse(
                    ProcessHandle.of(identity).map(ProcessHandle::isAlive).orElse(false),
                    "Failed native invocation must be reaped before returning");
        }
    }

    @Test
    void cancellationReapsNativeProcessAndPreservesInterrupt() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var pid = temporary.resolve("interrupted.pid");
        final var helper = temporary.resolve("interrupted-helper");
        Files.writeString(helper, "#!/bin/sh\nprintf '%s' \"$$\" > '" + pid + "'\nexec /bin/sleep 30\n");
        Files.setPosixFilePermissions(helper, PosixFilePermissions.fromString("rwx------"));
        final var bounded = new GitCandidateValidator(helper, 8, 1024, Duration.ofSeconds(10));
        final var task = new FutureTask<Boolean>(() -> {
            assertThrows(IOException.class, () -> bounded.validate(repository, base, candidate, List.of("src/")));
            return Thread.currentThread().isInterrupted();
        });
        final var caller = Thread.startVirtualThread(task);
        try {
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((!Files.exists(pid) || Files.size(pid) == 0) && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(Files.exists(pid) && Files.size(pid) > 0, "Native fixture must have started");
            caller.interrupt();
            assertTrue(task.get(5, TimeUnit.SECONDS), "Cancellation flag must survive cleanup");
            final var identity = Long.parseLong(Files.readString(pid));
            assertFalse(ProcessHandle.of(identity).map(ProcessHandle::isAlive).orElse(false));
        } finally {
            caller.interrupt();
            caller.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void inheritedGitVariablesCannotRedirectObjectsConfigOrRepository() throws Exception {
        final var candidate = commit(tree("src/a"), base);
        final var marker = temporary.resolve("executed");
        final var poison = temporary.resolve("poison-config");
        Files.writeString(poison, "[core]\n repositoryformatversion = 99\n[diff]\n external = touch " + marker + "\n");
        // A separate JVM permits genuinely hostile inherited variables without mutating this JVM's environment.
        final var command = List.of(
                Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                GitCandidateValidatorTest.class.getName(),
                repository.toString(),
                base,
                candidate);
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment()
                .putAll(Map.of(
                        "GIT_DIR",
                        temporary.resolve("absent").toString(),
                        "GIT_OBJECT_DIRECTORY",
                        temporary.resolve("absent-objects").toString(),
                        "GIT_ALTERNATE_OBJECT_DIRECTORIES",
                        temporary.resolve("absent-alternates").toString(),
                        "GIT_CONFIG_GLOBAL",
                        poison.toString(),
                        "GIT_CONFIG_COUNT",
                        "1",
                        "GIT_CONFIG_KEY_0",
                        "core.repositoryformatversion",
                        "GIT_CONFIG_VALUE_0",
                        "99",
                        "GIT_EXTERNAL_DIFF",
                        "touch " + marker));
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(
                    0,
                    process.exitValue(),
                    new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8));
            assertFalse(Files.exists(marker));
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(final String[] args) throws Exception {
        final var validator = new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(10));
        if (!args[2].equals(validator
                .validate(Path.of(args[0]), args[1], args[2], List.of("src/"))
                .candidate())) {
            throw new IllegalStateException("Wrong candidate");
        }
    }

    private void assertDenied(final String from, final String to, final List<String> prefixes) {
        assertThrows(IOException.class, () -> validator.validate(repository, from, to, prefixes));
    }

    private String blob() throws Exception {
        return git("content\n".getBytes(StandardCharsets.US_ASCII), "hash-object", "-w", "--stdin");
    }

    private String tree(final String path) throws Exception {
        return tree(path, blob());
    }

    private String tree(final String path, final String content) throws Exception {
        // Build component trees directly with native mktree, including deliberately unsupported names.
        // No checkout, index, project Git writes, network or handcrafted pack format is involved.
        final var parts = PATH_SEPARATOR.split(path, -1);
        String oid = content;
        boolean directory = false;
        for (int i = parts.length - 1; i >= 0; i--) {
            final var entry = (directory ? "040000 tree " : "100644 blob ") + oid + "\t" + parts[i] + "\0";
            oid = git(entry.getBytes(StandardCharsets.UTF_8), "mktree", "-z");
            directory = true;
        }
        return oid;
    }

    private String rawTree(final byte[] name, final String blob) throws Exception {
        final var prefix = ("100644 blob " + blob + "\t").getBytes(StandardCharsets.US_ASCII);
        final var input = new byte[prefix.length + name.length + 1];
        System.arraycopy(prefix, 0, input, 0, prefix.length);
        System.arraycopy(name, 0, input, prefix.length, name.length);
        return git(input, "mktree", "-z");
    }

    private String commit(final String tree, final String... parents) throws Exception {
        final var args = new ArrayList<>(List.of("commit-tree", tree));
        for (final var parent : parents) {
            args.add("-p");
            args.add(parent);
        }
        // Unique messages ensure distinct empty commits without sleep or wall-clock dependence.
        args.addAll(List.of("-m", "fixture-" + UUID.randomUUID()));
        return git(new byte[0], args.toArray(String[]::new));
    }

    private String git(final byte[] input, final String... args) throws Exception {
        final var all = new ArrayList<>(List.of("--git-dir=" + repository));
        all.addAll(List.of(args));
        return git(input, Map.of(), all.toArray(String[]::new));
    }

    private String git(final byte[] input, final Map<String, String> extraEnv, final String... args) throws Exception {
        final var command = new ArrayList<>(List.of(GIT.toString(), "--no-replace-objects"));
        command.addAll(List.of(args));
        final var builder =
                new ProcessBuilder(command).directory(temporary.toFile()).redirectErrorStream(true);
        final var env = builder.environment();
        env.clear();
        env.putAll(Map.of(
                "PATH",
                "/dev/null",
                "HOME",
                temporary.toString(),
                "GIT_CONFIG_NOSYSTEM",
                "1",
                "GIT_CONFIG_GLOBAL",
                "/dev/null",
                "LC_ALL",
                "C",
                "GIT_AUTHOR_NAME",
                "Fixture",
                "GIT_AUTHOR_EMAIL",
                "fixture@example.invalid",
                "GIT_COMMITTER_NAME",
                "Fixture",
                "GIT_COMMITTER_EMAIL",
                "fixture@example.invalid"));
        env.putAll(extraEnv);
        final var process = builder.start();
        try {
            try (final var out = process.getOutputStream()) {
                out.write(input);
            }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Fixture Git deadline");
            final var output = new String(process.getInputStream().readNBytes(8192), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            return output.strip();
        } finally {
            process.destroyForcibly();
        }
    }
}
