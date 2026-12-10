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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class GitPackNativeIndexTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final String SHELL_GIT = "'" + GIT.toString().replace("'", "'\"'\"'") + "'";
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 8, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(5));
    private static final String HELLO = "ce013625030ba8dba906f756967f9e9ca394464a";
    private static final String EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904";

    @TempDir
    Path temporary;

    @Test
    void indexesQuarantinedPackWithCompleteIndependentNativeInventoryAndNoHostIndex() throws Exception {
        final var bytes = pack(new Entry(2, ""), new Entry(3, "hello\n"));
        final var upload = upload(bytes);
        final var file = upload.pack();
        try (upload) {
            final var result = indexer(GIT).inspect(upload, LIMITS);
            assertEquals(Set.of(HELLO, EMPTY_TREE), result.objects());
            assertEquals(6, result.expandedBytes());
            assertEquals(
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-1").digest(Arrays.copyOf(bytes, bytes.length - 20))),
                    result.packChecksum());
            assertThrows(
                    UnsupportedOperationException.class, () -> result.objects().clear());
            try (final var children = Files.list(file.getParent())) {
                assertEquals(
                        Set.of("upload.pack"),
                        children.map(it -> it.getFileName().toString()).collect(toSet()));
            }
            assertFalse(upload.resourcesDrained());
        }
        assertTrue(upload.resourcesDrained());
        assertFalse(Files.exists(file));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void nativeChecksMalformedObjectIntegrityBeyondResourcePreflight(final int type) throws Exception {
        // Valid pack checksum, object hash and zlib stream, but malformed commit/tree content.
        final var bytes = pack(new Entry(type, "not a Git object"));
        assertEquals(1, GitPackPreflight.inspect(bytes, LIMITS).objects().size());
        try (final var upload = upload(bytes)) {
            assertThrows(IOException.class, () -> indexer(GIT).inspect(upload, LIMITS));
        }
    }

    @Test
    void completeCommitTreeAndBlobAreAccepted() throws Exception {
        final var commit = "tree " + EMPTY_TREE + "\nauthor Test <test@example.invalid> 1 +0000\n"
                + "committer Test <test@example.invalid> 1 +0000\n\nsynthetic\n";
        try (final var upload = upload(pack(new Entry(1, commit), new Entry(2, "")))) {
            assertEquals(2, indexer(GIT).inspect(upload, LIMITS).objects().size());
        }
    }

    @Test
    void incrementalNonThinPackIndexesWithoutItsTrustedBaseParentTreeOrBlob() throws Exception {
        final var commit = "tree " + EMPTY_TREE + "\nparent " + "a".repeat(40)
                + "\nauthor Test <test@example.invalid> 1 +0000\n"
                + "committer Test <test@example.invalid> 1 +0000\n\nincremental\n";
        // A separate tree refers to an absent blob. All absent links are ordinary objects,
        // not delta bases; indexing has no repository and cannot decide their provenance.
        final var tree = new ByteArrayOutputStream();
        tree.write("100644 file\0".getBytes(StandardCharsets.US_ASCII));
        tree.write(HexFormat.of().parseHex(HELLO));
        final var bytes = pack(new Entry(1, commit), new Entry(2, tree.toByteArray()));
        final var expected = GitPackPreflight.inspect(bytes, LIMITS).objects().stream()
                .map(GitPackPreflight.ObjectEntry::oid)
                .collect(toSet());
        try (final var upload = upload(bytes)) {
            assertEquals(expected, indexer(GIT).inspect(upload, LIMITS).objects());
            final var indexed = indexer(GIT).index(upload, LIMITS);
            assertEquals(expected, indexed.result().objects());
            assertEquals(1072 + 28 * expected.size(), indexed.indexBytes().length);
        }
    }

    @Test
    void missingExternalGitmodulesObjectIsNotSilentlyWaived() throws Exception {
        final var tree = new ByteArrayOutputStream();
        tree.write("100644 .gitmodules\0".getBytes(StandardCharsets.US_ASCII));
        tree.write(HexFormat.of().parseHex(HELLO));
        try (final var upload = upload(pack(new Entry(2, tree.toByteArray())))) {
            assertThrows(IOException.class, () -> indexer(GIT).index(upload, LIMITS));
        }
    }

    @Test
    void unexpectedDiagnosticsDenyEvenWhenNativeIndexAndInventoryAreValid() throws Exception {
        final var script =
                executable("noisy-git", "#!/usr/bin/sh\necho unknown-diagnostic >&2\nexec " + SHELL_GIT + " \"$@\"\n");
        try (final var upload = upload(pack(new Entry(3, "hello\n")))) {
            assertEquals(
                    "Unexpected native pack identity or diagnostics",
                    assertThrows(IOException.class, () -> indexer(script).inspect(upload, LIMITS))
                            .getMessage());
        }
    }

    @Test
    void actualNamespaceAndRlimitsAreRequiredBeforeRunningRealGit() throws Exception {
        final var script = executable("checked-git", """
            #!/usr/bin/sh
            set -eu
            test "$(ulimit -v)" = 262144
            test "$(ulimit -f)" = 512
            test "$(ulimit -n)" = 64
            test "$(ulimit -t)" = 5
            test "$(ulimit -c)" = 0
            test ! -e /etc/passwd
            test ! -e /home
            test ! -e /tmp
            test -r /input.pack
            test ! -w /input.pack
            test -w /work
            test ! -w /
            test "${HOME}" = /nonexistent
            test "${GIT_CONFIG_NOSYSTEM}" = 1
            test "${GIT_CONFIG_GLOBAL}" = /dev/null
            test "${GIT_NO_LAZY_FETCH}" = 1
            test -z "${GIT_OBJECT_DIRECTORY-}"
            test -z "${GIT_ALTERNATE_OBJECT_DIRECTORIES-}"
            exec %s "$@"
            """.formatted(SHELL_GIT));
        try (final var upload = upload(pack(new Entry(3, "hello\n")))) {
            assertEquals(Set.of(HELLO), indexer(script).inspect(upload, LIMITS).objects());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7})
    void bothDeltaTypesFailBeforeAnyNativeLaunch(final int type) throws Exception {
        final var marker = temporary.resolve("must-not-launch");
        final var limiter = executable("launch-marker", "#!/usr/bin/sh\necho invoked > '" + marker + "'\nexit 1\n");
        final var indexer = new GitPackNativeIndex(GIT, Path.of("/usr/bin/bwrap"), limiter);
        try (final var upload = upload(pack(new Entry(type, "hello\n")))) {
            assertThrows(IOException.class, () -> indexer.inspect(upload, LIMITS));
            assertFalse(Files.exists(marker));
        }
    }

    @Test
    void unsupportedBackendNeverFallsBackToHostGit() throws Exception {
        final var unavailable = executable("no-namespaces", "#!/usr/bin/sh\nexit 1\n");
        try (final var upload = upload(pack(new Entry(3, "hello\n")))) {
            final var indexer = new GitPackNativeIndex(GIT, unavailable, Path.of("/usr/bin/prlimit"));
            assertThrows(IOException.class, () -> indexer.inspect(upload, LIMITS));
        }
    }

    @Test
    void preflightLimitsClosedQuarantineAndInterruptionDeny() throws Exception {
        final var upload = upload(pack(new Entry(3, "hello\n")));
        try (upload) {
            final var indexer = indexer(GIT);
            assertThrows(
                    IOException.class,
                    () -> indexer.inspect(upload, new GitPackPreflight.Limits(1024, 1, 1, 1, Duration.ofSeconds(1))));
            Thread.currentThread().interrupt();
            try {
                assertThrows(IOException.class, () -> indexer.inspect(upload, LIMITS));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        assertThrows(IllegalStateException.class, () -> indexer(GIT).inspect(upload, LIMITS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit 1", "echo invalid", "yes x", "sleep 30"})
    void nativeFailureOutputOverflowAndDeadlineFailClosed(final String body) throws Exception {
        final var script = executable("bad-git", "#!/usr/bin/sh\n" + body + '\n');
        try (final var upload = upload(pack(new Entry(3, "hello\n")))) {
            final var shortLimits = new GitPackPreflight.Limits(1024, 1, 1024, 1024, Duration.ofMillis(500));
            assertThrows(IOException.class, () -> indexer(script).inspect(upload, shortLimits));
        }
    }

    @Test
    void interruptionReapsAnObservedNamespaceChildInsteadOfLeavingItBehind() throws Exception {
        final var marker = "git-index-child-" + temporary.getFileName();
        final var script =
                executable("slow-git", "#!/usr/bin/sh\n/usr/bin/sh -c 'sleep 30 & wait' " + marker + " &\nwait\n");
        try (final var upload = upload(pack(new Entry(3, "hello\n")))) {
            // Keep the deadline test separate: cancellation must follow observed startup, not race it.
            final var call = new FutureTask<>(() -> {
                final var failure = assertThrows(
                        IOException.class,
                        () -> indexer(script)
                                .inspect(
                                        upload,
                                        new GitPackPreflight.Limits(1024, 1, 1024, 1024, Duration.ofSeconds(15))));
                assertTrue(Thread.currentThread().isInterrupted(), "Cancellation preserves interruption");
                return failure;
            });
            final var thread = Thread.ofVirtual().start(call);
            try {
                ProcessHandle child = null;
                final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (child == null && !call.isDone() && deadline - System.nanoTime() > 0) {
                    try (final var processes = ProcessHandle.current().descendants()) {
                        child = processes
                                .filter(process -> Arrays.asList(
                                                process.info().arguments().orElseGet(() -> new String[0]))
                                        .contains(marker))
                                .findFirst()
                                .orElse(null);
                    }
                    if (child == null) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                    }
                }
                if (call.isDone()) {
                    throw new AssertionError("Native indexing ended before cancellation", call.get());
                }
                assertTrue(child != null, "The marked namespace child must actually start before cancellation");
                final var captured = child;
                assertTrue(captured.info().startInstant().isPresent());
                thread.interrupt();
                assertEquals(
                        "Native indexing interrupted",
                        call.get(5, TimeUnit.SECONDS).getMessage());
                captured.onExit().get(5, TimeUnit.SECONDS);
                assertFalse(captured.isAlive(), "The observed child must not outlive namespace cleanup");
            } finally {
                thread.interrupt();
                thread.join(5000);
                assertFalse(thread.isAlive());
            }
        }
    }

    @Test
    void nativeInventoryCannotOmitAddOrSubstituteObjectsEvenWithMatchingPackIdentity() throws Exception {
        final var bytes = pack(new Entry(3, "hello\n"));
        final var checksum = GitPackPreflight.inspect(bytes, LIMITS).packChecksum();
        for (final var listing : new String[] {
            "",
            "12 " + "a".repeat(40) + " (52941500)\\n",
            "12 " + HELLO + " (52941500)\\n12 " + HELLO + " (52941500)\\n",
            "0 " + HELLO + " (52941500)\\n",
            "12 " + HELLO + " (52941500)"
        }) {
            final var script = executable(
                    "wrong-inventory-" + listing.length(),
                    "#!/usr/bin/sh\n"
                            + "case \"$*\" in *index-pack*) : > /work/upload.idx; echo " + checksum + ";;\n"
                            + "*) printf '" + listing + "';; esac\n");
            try (final var upload = upload(bytes)) {
                assertThrows(IOException.class, () -> indexer(script).inspect(upload, LIMITS));
            }
        }
    }

    private GitPackNativeIndex indexer(final Path git) {
        return new GitPackNativeIndex(git, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit"));
    }

    private Path executable(final String name, final String text) throws IOException {
        final var path = temporary.resolve(name);
        Files.writeString(path, text);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    private GitUploadQuarantine upload(final byte[] pack) throws IOException {
        final var root = Files.createTempDirectory(
                temporary.toRealPath(),
                "uploads-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var payload = ("a".repeat(40) + " " + "b".repeat(40) + " refs/heads/topic\0report-status")
                .getBytes(StandardCharsets.US_ASCII);
        final var request = new ByteArrayOutputStream();
        request.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(StandardCharsets.US_ASCII));
        request.write(payload);
        request.write("0000".getBytes(StandardCharsets.US_ASCII));
        request.write(pack);
        return GitUploadQuarantine.receive(
                root, request.toByteArray(), "refs/heads/topic", "a".repeat(40), LIMITS.packBytes());
    }

    private byte[] pack(final Entry... entries) throws Exception {
        final var bytes = new ByteArrayOutputStream();
        final var data = new DataOutputStream(bytes);
        data.writeInt(0x5041434b);
        data.writeInt(2);
        data.writeInt(entries.length);
        for (final var entry : entries) {
            final var content = entry.body();
            int size = content.length;
            data.writeByte((entry.type() << 4) | (size & 15) | (size > 15 ? 128 : 0));
            size >>>= 4;
            while (size != 0) {
                data.writeByte((size & 127) | (size > 127 ? 128 : 0));
                size >>>= 7;
            }
            final var zipped = new ByteArrayOutputStream();
            try (final var zip = new DeflaterOutputStream(zipped)) {
                zip.write(content);
            }
            data.write(zipped.toByteArray());
        }
        final var body = bytes.toByteArray();
        data.write(MessageDigest.getInstance("SHA-1").digest(body));
        return bytes.toByteArray();
    }

    private record Entry(int type, byte[] body) {
        private Entry(final int type, final String body) {
            this(type, body.getBytes(StandardCharsets.US_ASCII));
        }
    }
}
