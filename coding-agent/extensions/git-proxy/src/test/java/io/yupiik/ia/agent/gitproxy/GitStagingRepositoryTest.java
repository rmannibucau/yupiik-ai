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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class GitStagingRepositoryTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final String REF = "refs/heads/topic";
    private static final String ABSENT = "a".repeat(40);
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 32, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(10));

    @TempDir
    Path temporary;

    private Path fixture;
    private Path stagingRoot;
    private String base;
    private String candidate;
    private byte[] basePack;
    private byte[] candidatePack;

    @BeforeEach
    void fixture() throws Exception {
        fixture = temporary.resolve("fixture.git");
        stagingRoot = privateDirectory("staging-root");
        run(new byte[0], "init", "--bare", "--object-format=sha1", "--template=", fixture.toString());
        final var emptyTree = text(run(new byte[0], "mktree"));
        base = text(run("base\n".getBytes(US_ASCII), "commit-tree", emptyTree));
        final var blob = text(run("candidate\n".getBytes(US_ASCII), "hash-object", "-w", "--stdin"));
        final var src = text(run(("100644 blob " + blob + "\tMain.java\n").getBytes(US_ASCII), "mktree"));
        final var tree = text(run(("040000 tree " + src + "\tsrc\n").getBytes(US_ASCII), "mktree"));
        candidate = text(run("candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
        basePack = fullPack(base);
        candidatePack = fullPack(candidate);
        // Both independently contain their complete closures and no deltas.
        assertEquals(2, GitPackPreflight.inspect(basePack, LIMITS).objects().size());
        assertEquals(
                6, GitPackPreflight.inspect(candidatePack, LIMITS).objects().size());
    }

    @Test
    void stagesActualNativePacksForCandidateValidatorAndDeletesOnlyOwnedEntries() throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            final var basePath = trustedBase.pack();
            final var uploadPath = upload.pack();
            final var baseAttributes = Files.readAttributes(basePath, "unix:dev,ino,mode,nlink,size");
            final var uploadAttributes = Files.readAttributes(uploadPath, "unix:dev,ino,mode,nlink,size");
            final var stage = create(trustedBase, upload, base);
            final var directory = stage.directory();
            final List<Path> owned;
            try (stage) {
                assertFalse(stage.resourcesDrained());
                assertEquals(base, stage.base());
                assertEquals(candidate, stage.candidate());
                assertEquals(6, stage.uploadedObjects().size());
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> stage.uploadedObjects().clear());
                final var validated = new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(5))
                        .validateUpload(
                                directory, stage.base(), stage.candidate(), List.of("src/"), stage.uploadedObjects());
                assertEquals(List.of("src/Main.java"), validated.changedPaths());
                assertEquals(List.of(candidate), validated.introducedCommits());
                try (final var entries = Files.walk(directory)) {
                    owned = entries.toList();
                }
                assertEquals(10, owned.size());
                for (final var entry : owned) {
                    assertEquals(
                            PosixFilePermissions.fromString(Files.isDirectory(entry) ? "r-x------" : "r--------"),
                            Files.getPosixFilePermissions(entry));
                }
                assertEquals("ref: refs/heads/staging\n", Files.readString(directory.resolve("HEAD")));
                try (final var refs = Files.list(directory.resolve("refs"))) {
                    assertEquals(0, refs.count());
                }
            }
            assertTrue(stage.resourcesDrained());
            stage.close();
            for (final var path : owned) {
                assertFalse(Files.exists(path));
            }
            assertThrows(IllegalStateException.class, stage::directory);
            assertEquals(candidate, stage.candidate());
            assertArrayEquals(basePack, Files.readAllBytes(basePath));
            assertArrayEquals(candidatePack, Files.readAllBytes(uploadPath));
            assertEquals(baseAttributes, Files.readAttributes(basePath, "unix:dev,ino,mode,nlink,size"));
            assertEquals(uploadAttributes, Files.readAttributes(uploadPath, "unix:dev,ino,mode,nlink,size"));
            assertFalse(trustedBase.resourcesDrained());
            assertFalse(upload.resourcesDrained());
            assertRootEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mode", "contents", "unknown", "hardlink", "replacement", "symlink", "root-mode"})
    void cleanupRefusesMutationBeforeDeletingAnythingAndNeverRetries(final String mutation) throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            final var stage = create(trustedBase, upload, base);
            final var directory = stage.directory();
            final var config = directory.resolve("config");
            final var head = directory.resolve("HEAD");
            final var original = Files.readAllBytes(config);
            switch (mutation) {
                case "mode" -> mode(config, "rw-------");
                case "contents" -> {
                    mode(config, "rw-------");
                    final var altered = original.clone();
                    altered[0] = '!';
                    Files.write(config, altered);
                    mode(config, "r--------");
                }
                case "unknown" -> {
                    mode(directory, "rwx------");
                    Files.writeString(directory.resolve("unknown"), "not owned");
                    mode(directory, "r-x------");
                }
                case "hardlink" -> Files.createLink(temporary.resolve("alias"), config);
                case "replacement" -> {
                    mode(directory, "rwx------");
                    Files.move(config, temporary.resolve("old-config"));
                    Files.write(config, original);
                    mode(config, "r--------");
                    mode(directory, "r-x------");
                }
                case "symlink" -> {
                    mode(directory, "rwx------");
                    Files.move(config, temporary.resolve("old-config"));
                    Files.createSymbolicLink(config, trustedBase.pack());
                    mode(directory, "r-x------");
                }
                case "root-mode" -> mode(stagingRoot, "rwxr-x---");
                default -> throw new IllegalArgumentException(mutation);
            }
            assertThrows(IOException.class, stage::close);
            assertFalse(stage.resourcesDrained());
            assertTrue(Files.exists(head), "All-tree preflight must precede deletion");
            // Restoring what can be restored does not forgive already recorded cleanup debt.
            if (mutation.equals("mode")) {
                mode(config, "r--------");
            } else if (mutation.equals("root-mode")) {
                mode(stagingRoot, "rwx------");
            }
            assertThrows(IOException.class, stage::close);
            assertThrows(IllegalStateException.class, stage::directory);
            assertTrue(Files.exists(head));
            assertArrayEquals(basePack, Files.readAllBytes(trustedBase.pack()));
            assertArrayEquals(candidatePack, Files.readAllBytes(upload.pack()));
            // Test-owned tree only: make directories traversable for @TempDir cleanup.
            mode(stagingRoot, "rwx------");
            try (final var entries = Files.walk(directory)) {
                for (final var entry : entries.filter(Files::isDirectory).toList()) {
                    mode(entry, "rwx------");
                }
            }
        }
    }

    @Test
    void failedBorrowCheckIsStickyEvenIfPermissionsAreRestored() throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            final var stage = create(trustedBase, upload, base);
            final var directory = stage.directory();
            mode(directory.resolve("HEAD"), "rw-------");
            assertThrows(IOException.class, stage::directory);
            mode(directory.resolve("HEAD"), "r--------");
            assertThrows(IOException.class, stage::close);
            assertFalse(stage.resourcesDrained());
            assertTrue(Files.exists(directory.resolve("HEAD")));
            try (final var entries = Files.walk(directory)) {
                for (final var entry : entries.filter(Files::isDirectory).toList()) {
                    mode(entry, "rwx------");
                }
            }
        }
    }

    @Test
    void exactOldBaseAndBothActualInventoriesAreRequired() throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate);
                final var absentBase = upload(basePack, ABSENT, base);
                final var absentCandidate = upload(basePack, base, candidate)) {
            assertThrows(IOException.class, () -> create(trustedBase, upload, ABSENT));
            assertThrows(IOException.class, () -> create(trustedBase, absentBase, ABSENT));
            assertThrows(IOException.class, () -> create(trustedBase, absentCandidate, base));
            assertThrows(IOException.class, () -> create(trustedBase, upload, "../bad"));
            assertRootEmpty();
        }
    }

    @Test
    void badRootsAndRejectedRefNeverAllocateStaging() throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            mode(stagingRoot, "rwxr-xr-x");
            assertThrows(IOException.class, () -> create(trustedBase, upload, base));
            mode(stagingRoot, "rwx------");
            final var symlink = temporary.resolve("root-alias");
            Files.createSymbolicLink(symlink, stagingRoot);
            assertThrows(
                    IOException.class,
                    () -> GitStagingRepository.create(symlink, trustedBase, upload, base, indexer(), LIMITS));
            assertThrows(
                    IOException.class,
                    () -> GitStagingRepository.create(
                            Path.of("relative"), trustedBase, upload, base, indexer(), LIMITS));
            final var request = request(candidatePack, base, candidate, "refs/heads/other");
            assertThrows(
                    IOException.class,
                    () -> GitUploadQuarantine.receive(
                            privateDirectory("bad-ref"), request, REF, base, LIMITS.packBytes()));
            assertRootEmpty();
        }
    }

    @Test
    void closedInputsAndExceededPackBoundsDenyWithoutAllocating() throws Exception {
        final var trustedBase = upload(basePack, ABSENT, base);
        try (final var upload = upload(candidatePack, base, candidate)) {
            trustedBase.close();
            assertThrows(IllegalStateException.class, () -> create(trustedBase, upload, base));
            assertRootEmpty();
        }
        try (final var liveBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            final var tiny = new GitPackPreflight.Limits(32, 32, 1024, 1024, Duration.ofSeconds(1));
            assertThrows(
                    IOException.class,
                    () -> GitStagingRepository.create(stagingRoot, liveBase, upload, base, indexer(), tiny));
            assertRootEmpty();
        }
        final var closedUpload = upload(candidatePack, base, candidate);
        closedUpload.close();
        try (final var liveBase = upload(basePack, ABSENT, base)) {
            assertThrows(IllegalStateException.class, () -> create(liveBase, closedUpload, base));
            assertRootEmpty();
        }
    }

    @Test
    void identicalIndependentPacksAreCopiedOnceWithoutOverwrite() throws Exception {
        try (final var trustedBase = upload(candidatePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate);
                final var stage = create(trustedBase, upload, base)) {
            try (final var files = Files.list(stage.directory().resolve("objects/pack"))) {
                assertEquals(2, files.count());
            }
            new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(5))
                    .validateUpload(stage.directory(), base, candidate, List.of("src/"), stage.uploadedObjects());
        }
        assertRootEmpty();
    }

    @Test
    void callerNativeBackendRefusalHasNoHostFallback() throws Exception {
        final var marker = temporary.resolve("must-not-launch-git");
        final var git = temporary.resolve("marked-git");
        Files.writeString(git, "#!/usr/bin/sh\necho invoked > '" + marker + "'\nexit 1\n");
        mode(git, "rwx------");
        final var refusal = temporary.resolve("no-namespace");
        Files.writeString(refusal, "#!/usr/bin/sh\nexit 1\n");
        mode(refusal, "rwx------");
        final var refusing = new GitPackNativeIndex(git, refusal, Path.of("/usr/bin/prlimit"));
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            assertThrows(
                    IOException.class,
                    () -> GitStagingRepository.create(stagingRoot, trustedBase, upload, base, refusing, LIMITS));
            assertFalse(Files.exists(marker));
            assertRootEmpty();
            assertArrayEquals(basePack, Files.readAllBytes(trustedBase.pack()));
            assertArrayEquals(candidatePack, Files.readAllBytes(upload.pack()));
        }
    }

    @Test
    void missingObjectsNotSuppliedByTrustedBaseAreRejectedByFinalValidation() throws Exception {
        // Real Git pack containing only the candidate commit, not its parent/tree/blob closure.
        final var incomplete =
                run((candidate + '\n').getBytes(US_ASCII), "pack-objects", "--stdout", "--window=0", "--depth=0");
        assertEquals(1, GitPackPreflight.inspect(incomplete, LIMITS).objects().size());
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(incomplete, base, candidate);
                final var stage = create(trustedBase, upload, base)) {
            assertEquals(Set.of(candidate), stage.uploadedObjects());
            assertThrows(
                    IOException.class,
                    () -> new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(5))
                            .validateUpload(
                                    stage.directory(), base, candidate, List.of("src/"), stage.uploadedObjects()));
        }
        try (final var trustedBase = upload(incomplete, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            assertThrows(IOException.class, () -> create(trustedBase, upload, base));
        }
        assertRootEmpty();
    }

    @Test
    void incrementalPackUsesTrustedBaseTreeAndBlobWithoutInventingInventory() throws Exception {
        final var tree = text(run(new byte[0], "rev-parse", candidate + "^{tree}"));
        final var next = text(run("next\n".getBytes(US_ASCII), "commit-tree", tree, "-p", candidate));
        final var incremental = run(
                (next + "\n^" + candidate + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--revs",
                "--window=0",
                "--depth=0");
        assertEquals(1, GitPackPreflight.inspect(incremental, LIMITS).objects().size());
        try (final var trustedBase = upload(candidatePack, ABSENT, candidate);
                final var upload = upload(incremental, candidate, next);
                final var stage = create(trustedBase, upload, candidate)) {
            assertEquals(Set.of(next), stage.uploadedObjects());
            final var validated = new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(5))
                    .validateUpload(stage.directory(), candidate, next, List.of("src/"), stage.uploadedObjects());
            assertEquals(List.of(next), validated.introducedCommits());
            assertEquals(List.of(), validated.changedPaths());
        }
        assertRootEmpty();
    }

    @Test
    void finalStrictFsckRejectsMissingBlobAfterSuccessfulIndexingAndTreeChecks() throws Exception {
        final var objects = GitPackPreflight.inspect(candidatePack, LIMITS).objects().stream()
                .filter(it -> !it.type().equals("blob"))
                .map(GitPackPreflight.ObjectEntry::oid)
                .collect(joining("\n", "", "\n"));
        final var incomplete = run(objects.getBytes(US_ASCII), "pack-objects", "--stdout", "--window=0", "--depth=0");
        final var marker = temporary.resolve("strict-fsck-invoked");
        final var checkedGit = temporary.resolve("checked-validator-git");
        Files.writeString(
                checkedGit,
                "#!/usr/bin/sh\ncase \"$*\" in *' fsck --strict --no-reflogs --no-dangling '*) "
                        + "echo strict > '" + marker + "';; esac\nexec '"
                        + GIT.toString().replace("'", "'\"'\"'") + "' \"$@\"\n");
        mode(checkedGit, "rwx------");
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(incomplete, base, candidate);
                final var stage = create(trustedBase, upload, base)) {
            assertEquals(5, stage.uploadedObjects().size());
            assertEquals(
                    "Native Git rejected staging objects",
                    assertThrows(
                                    IOException.class,
                                    () -> new GitCandidateValidator(checkedGit, 8, 1024 * 1024, Duration.ofSeconds(5))
                                            .validateUpload(
                                                    stage.directory(),
                                                    base,
                                                    candidate,
                                                    List.of("src/"),
                                                    stage.uploadedObjects()))
                            .getMessage());
            assertEquals("strict\n", Files.readString(marker));
        }
        assertRootEmpty();
    }

    @Test
    void incrementalPackCannotSmuggleObjectsOutsideCandidateClosure() throws Exception {
        final var extra = text(run("unreachable\n".getBytes(US_ASCII), "hash-object", "-w", "--stdin"));
        final var objects = GitPackPreflight.inspect(candidatePack, LIMITS).objects().stream()
                        .map(GitPackPreflight.ObjectEntry::oid)
                        .filter(it -> !it.equals(base))
                        .collect(joining("\n", "", "\n"))
                + extra
                + '\n';
        final var smuggled = run(objects.getBytes(US_ASCII), "pack-objects", "--stdout", "--window=0", "--depth=0");
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(smuggled, base, candidate);
                final var stage = create(trustedBase, upload, base)) {
            assertEquals(6, stage.uploadedObjects().size());
            assertTrue(stage.uploadedObjects().contains(extra));
            assertFalse(stage.uploadedObjects().contains(base));
            assertEquals(
                    "Upload contains objects outside the candidate graph",
                    assertThrows(
                                    IOException.class,
                                    () -> new GitCandidateValidator(GIT, 8, 1024 * 1024, Duration.ofSeconds(5))
                                            .validateUpload(
                                                    stage.directory(),
                                                    base,
                                                    candidate,
                                                    List.of("src/"),
                                                    stage.uploadedObjects()))
                            .getMessage());
        }
        assertRootEmpty();
    }

    @Test
    void totalDeadlineAndInterruptionDenyWithoutLeakingStaging() throws Exception {
        try (final var trustedBase = upload(basePack, ABSENT, base);
                final var upload = upload(candidatePack, base, candidate)) {
            final var expired = new GitPackPreflight.Limits(
                    LIMITS.packBytes(), 32, LIMITS.objectBytes(), LIMITS.expandedBytes(), Duration.ofNanos(1));
            assertThrows(
                    IOException.class,
                    () -> GitStagingRepository.create(stagingRoot, trustedBase, upload, base, indexer(), expired));
            Thread.currentThread().interrupt();
            try {
                assertThrows(IOException.class, () -> create(trustedBase, upload, base));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertRootEmpty();
        }
    }

    private GitStagingRepository create(
            final GitUploadQuarantine trustedBase, final GitUploadQuarantine upload, final String baseOid)
            throws IOException {
        return GitStagingRepository.create(stagingRoot, trustedBase, upload, baseOid, indexer(), LIMITS);
    }

    private GitPackNativeIndex indexer() {
        return new GitPackNativeIndex(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit"));
    }

    private byte[] fullPack(final String tip) throws Exception {
        return run((tip + '\n').getBytes(US_ASCII), "pack-objects", "--stdout", "--revs", "--window=0", "--depth=0");
    }

    private GitUploadQuarantine upload(final byte[] pack, final String oldOid, final String newOid) throws IOException {
        return GitUploadQuarantine.receive(
                privateDirectory("uploads"), request(pack, oldOid, newOid, REF), REF, oldOid, LIMITS.packBytes());
    }

    private byte[] request(final byte[] pack, final String oldOid, final String newOid, final String ref)
            throws IOException {
        final var payload = (oldOid + ' ' + newOid + ' ' + ref + "\0report-status").getBytes(US_ASCII);
        final var bytes = new ByteArrayOutputStream();
        bytes.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        bytes.write(payload);
        bytes.write("0000".getBytes(US_ASCII));
        bytes.write(pack);
        return bytes.toByteArray();
    }

    private Path privateDirectory(final String prefix) throws IOException {
        return Files.createTempDirectory(
                temporary.toRealPath(),
                prefix,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private void assertRootEmpty() throws IOException {
        try (final var entries = Files.list(stagingRoot)) {
            assertEquals(
                    Set.of(), entries.map(it -> it.getFileName().toString()).collect(toSet()));
        }
    }

    private void mode(final Path path, final String permissions) throws IOException {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
    }

    private String text(final byte[] bytes) {
        return new String(bytes, US_ASCII).strip();
    }

    private byte[] run(final byte[] input, final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of(GIT.toString(), "--git-dir=" + fixture));
        command.addAll(Arrays.asList(arguments));
        final var builder = new ProcessBuilder(command).directory(temporary.toFile());
        builder.environment().clear();
        builder.environment().put("HOME", "/nonexistent");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_AUTHOR_NAME", "Test");
        builder.environment().put("GIT_AUTHOR_EMAIL", "test@example.invalid");
        builder.environment().put("GIT_COMMITTER_NAME", "Test");
        builder.environment().put("GIT_COMMITTER_EMAIL", "test@example.invalid");
        builder.environment().put("GIT_AUTHOR_DATE", "2000-01-01T00:00:00 +0000");
        builder.environment().put("GIT_COMMITTER_DATE", "2000-01-01T00:00:00 +0000");
        builder.environment().put("LC_ALL", "C");
        final var process = builder.start();
        final var output = new FutureTask<>(() -> process.getInputStream().readNBytes(LIMITS.packBytes() + 1));
        final var errors = new FutureTask<>(() -> process.getErrorStream().readNBytes(4097));
        final var outThread = Thread.ofVirtual().start(output);
        final var errThread = Thread.ofVirtual().start(errors);
        try {
            try (final var stream = process.getOutputStream()) {
                stream.write(input);
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            final var bytes = output.get(5, TimeUnit.SECONDS);
            final var diagnostics = errors.get(5, TimeUnit.SECONDS);
            assertEquals(0, process.exitValue(), new String(diagnostics, US_ASCII));
            assertTrue(bytes.length <= LIMITS.packBytes());
            return bytes;
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            process.getInputStream().close();
            process.getErrorStream().close();
            outThread.join(5000);
            errThread.join(5000);
            assertFalse(outThread.isAlive());
            assertFalse(errThread.isAlive());
        }
    }
}
