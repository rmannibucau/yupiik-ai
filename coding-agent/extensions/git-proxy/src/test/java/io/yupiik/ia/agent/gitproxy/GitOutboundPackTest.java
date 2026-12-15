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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class GitOutboundPackTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final Path BWRAP = Path.of("/usr/bin/bwrap");
    private static final Path PRLIMIT = Path.of("/usr/bin/prlimit");
    private static final String REF = "refs/heads/topic";
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 32, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(10));

    @TempDir
    Path temporary;

    private Path fixture;
    private String base;
    private String candidate;
    private String emptyTree;
    private String blob;
    private String src;
    private String tree;
    private String unrelated;
    private byte[] basePack;
    private byte[] uploadPack;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactOldCommandIsAcceptedOrRejectedByActualLocalReceivePack(final boolean changedHead) throws Exception {
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            final var outbound = outbound().build(stage, List.of("src/"), LIMITS);
            final var prepared = GitPublicationProtocol.prepare(REF, base, outbound);
            final var input = new ByteArrayInputStream(prepared.body());
            final var command = GitReceivePackCommand.read(input, REF, base);
            assertEquals(candidate, command.newObject());
            assertArrayEquals(outbound.packBytes(), input.readAllBytes());
            final var bytes = prepared.body();
            bytes[0] = '!';
            assertFalse(Arrays.equals(bytes, prepared.body()));
            assertEquals(
                    prepared.bodyDigest(),
                    GitPublicationProtocol.prepare(REF, base, outbound).bodyDigest());
            assertThrows(IOException.class, () -> GitPublicationProtocol.prepare(REF, "b".repeat(40), outbound));
            final var current = changedHead
                    ? text(run("competing\n".getBytes(US_ASCII), "commit-tree", emptyTree, "-p", base))
                    : base;
            run(new byte[0], "update-ref", REF, current);
            final var reply = run(prepared.body(), "receive-pack", "--stateless-rpc", fixture.toString());
            if (changedHead) {
                assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(reply, REF));
                assertEquals(current, text(run(new byte[0], "rev-parse", REF)));
            } else {
                GitPublicationProtocol.requireAcknowledged(reply, REF);
                assertEquals(candidate, text(run(new byte[0], "rev-parse", REF)));
                // Bytes being repeatable is NOT permission to dispatch them again.
                final var replay = run(prepared.body(), "receive-pack", "--stateless-rpc", fixture.toString());
                assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(replay, REF));
                assertEquals(candidate, text(run(new byte[0], "rev-parse", REF)));
            }
        }
    }

    @BeforeEach
    void fixture() throws Exception {
        fixture = temporary.resolve("fixture.git");
        run(new byte[0], "init", "--bare", "--object-format=sha1", "--template=", fixture.toString());
        emptyTree = text(run(new byte[0], "mktree"));
        base = text(run("base\n".getBytes(US_ASCII), "commit-tree", emptyTree));
        blob = text(run("candidate\n".getBytes(US_ASCII), "hash-object", "-w", "--stdin"));
        src = text(run(("100644 blob " + blob + "\tMain.java\n").getBytes(US_ASCII), "mktree"));
        tree = text(run(("040000 tree " + src + "\tsrc\n").getBytes(US_ASCII), "mktree"));
        candidate = text(run("candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
        unrelated = text(run("unrelated-private-data\n".getBytes(US_ASCII), "hash-object", "-w", "--stdin"));
        // Trusted base material can contain unreferenced objects. They must never escape in output.
        basePack = run(
                (base + '\n' + emptyTree + '\n' + unrelated + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--window=0",
                "--depth=0");
        uploadPack = fullPack(candidate);
    }

    @Test
    void nativeDiscoveryAndIndependentCommitBytesDistinguishAcknowledgmentFromPostState() throws Exception {
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            final var prepared =
                    GitPublicationProtocol.prepare(REF, base, outbound().build(stage, List.of("src/"), LIMITS));
            run(new byte[0], "update-ref", REF, base);
            final var before = advertisement();
            before.requireHead(REF, base);
            final var rawCommit = run(new byte[0], "cat-file", "commit", candidate);
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, before, rawCommit));
            final var reply = run(prepared.body(), "receive-pack", "--stateless-rpc", fixture.toString());
            GitPublicationProtocol.requireAcknowledged(reply, REF);
            // A successful acknowledgment still cannot change the prior independent observation.
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, before, rawCommit));
            final var after = advertisement();
            after.requireHead(REF, candidate);
            assertThrows(IOException.class, () -> after.requireHead(REF, base));
            final var observation = GitPublicationObservation.verify(prepared, after, rawCommit);
            assertEquals(REF, observation.ref());
            assertEquals(candidate, observation.commit());
            assertEquals(tree, observation.tree());
            assertEquals(prepared.bodyDigest(), observation.requestDigest());
            assertEquals(after.digest(), observation.advertisementDigest());
            assertEquals(64, observation.commitDigest().length());
            final var changedMessage = rawCommit.clone();
            changedMessage[changedMessage.length - 2] ^= 1;
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, after, changedMessage));
            final var changedTree = rawCommit.clone();
            changedTree[5] = changedTree[5] == '0' ? (byte) '1' : (byte) '0';
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, after, changedTree));
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, after, null));
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, after, new byte[45]));
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(prepared, after, new byte[65537]));
            final var other = GitPublicationProtocol.prepare("refs/heads/other", base, prepared.outbound());
            assertThrows(IOException.class, () -> GitPublicationObservation.verify(other, after, rawCommit));
            // A subsequent independent read observes a reversal; no retained status or receipt overrides
            // it.
            run(new byte[0], "update-ref", REF, base);
            assertThrows(
                    IOException.class, () -> GitPublicationObservation.verify(prepared, advertisement(), rawCommit));
        }
    }

    private GitReceiverAdvertisement advertisement() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        final var service = "# service=git-receive-pack\n";
        bytes.write((String.format(Locale.ROOT, "%04x", service.length() + 4) + service + "0000").getBytes(US_ASCII));
        bytes.write(run(new byte[0], "receive-pack", "--stateless-rpc", "--advertise-refs", fixture.toString()));
        return GitReceiverAdvertisement.parse(bytes.toByteArray());
    }

    @Test
    void rebuildsOnlyCandidateMinusBaseAndProducesNativeConsumablePackWithoutRefWrites() throws Exception {
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            final var path = stage.directory();
            final var originalHead = Files.readAllBytes(path.resolve("HEAD"));
            final var result = outbound().build(stage, List.of("src/"), LIMITS);
            assertEquals(Set.of(candidate, tree, src, blob), result.objects());
            assertFalse(result.objects().contains(base));
            assertFalse(result.objects().contains(emptyTree));
            assertFalse(result.objects().contains(unrelated));
            assertFalse(Arrays.equals(uploadPack, result.packBytes()), "Never forward the original upload");
            assertEquals(List.of(candidate), result.candidate().introducedCommits());
            assertEquals(List.of("src/Main.java"), result.candidate().changedPaths());
            assertThrows(
                    UnsupportedOperationException.class, () -> result.objects().clear());
            final var bytes = result.packBytes();
            final var checked = GitPackPreflight.inspect(bytes, LIMITS);
            assertEquals(4, checked.objects().size());
            assertEquals(checked.packChecksum(), result.packChecksum());
            bytes[0] = '!';
            assertEquals('P', result.packBytes()[0]);
            // Native Git accepts the incremental pack with only the trusted base installed.
            final var receiver = temporary.resolve("receiver.git");
            run(new byte[0], "init", "--bare", "--object-format=sha1", "--template=", receiver.toString());
            final var previous = fixture;
            fixture = receiver;
            try {
                run(basePack, "index-pack", "--stdin", "--strict");
                run(result.packBytes(), "index-pack", "--stdin", "--strict");
                assertEquals("commit", text(run(new byte[0], "cat-file", "-t", candidate)));
                run(new byte[0], "fsck", "--strict", "--no-reflogs", "--no-dangling", candidate);
            } finally {
                fixture = previous;
            }
            assertArrayEquals(originalHead, Files.readAllBytes(path.resolve("HEAD")));
            try (final var refs = Files.list(path.resolve("refs"))) {
                assertEquals(0, refs.count());
            }
            assertArrayEquals(basePack, Files.readAllBytes(trustedBase.pack()));
            assertArrayEquals(uploadPack, Files.readAllBytes(upload.pack()));
        }
    }

    @Test
    void policyIsRevalidatedRatherThanAcceptingCallerConstructedEvidence() throws Exception {
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            assertThrows(IOException.class, () -> outbound().build(stage, List.of("other/"), LIMITS));
            assertThrows(IOException.class, () -> outbound().build(stage, List.of(), LIMITS));
            assertEquals(
                    4,
                    outbound().build(stage, List.of("src/"), LIMITS).objects().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"pack", "objects", "object", "expanded", "deadline", "interrupt", "backend"})
    void refusesOutputBoundsAndUnsupportedBackendWithoutMutatingInputs(final String restriction) throws Exception {
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            final var limits =
                    switch (restriction) {
                        case "pack" -> new GitPackPreflight.Limits(32, 32, 1024, 1024, Duration.ofSeconds(5));
                        case "objects" -> new GitPackPreflight.Limits(4096, 1, 1024, 1024, Duration.ofSeconds(5));
                        case "object" -> new GitPackPreflight.Limits(4096, 32, 1, 1024, Duration.ofSeconds(5));
                        case "expanded" -> new GitPackPreflight.Limits(4096, 32, 1024, 1, Duration.ofSeconds(5));
                        case "deadline" -> new GitPackPreflight.Limits(4096, 32, 1024, 1024, Duration.ofNanos(1));
                        default -> LIMITS;
                    };
            final var builder = restriction.equals("backend")
                    ? new GitOutboundPack(GIT, Path.of("/usr/bin/false"), PRLIMIT)
                    : outbound();
            if (restriction.equals("interrupt")) {
                Thread.currentThread().interrupt();
            }
            try {
                assertThrows(IOException.class, () -> builder.build(stage, List.of("src/"), limits));
                if (restriction.equals("interrupt")) {
                    assertTrue(Thread.currentThread().isInterrupted());
                }
            } finally {
                Thread.interrupted();
            }
            assertArrayEquals(basePack, Files.readAllBytes(trustedBase.pack()));
            assertArrayEquals(uploadPack, Files.readAllBytes(upload.pack()));
            assertTrue(Files.isDirectory(stage.directory()));
        }
    }

    @Test
    void interruptionDuringNativeExecutionReapsOwnedProcessBeforeReturning() throws Exception {
        final var marker = temporary.resolve("native-owner");
        final var backend = temporary.resolve("blocking-backend");
        Files.createFile(backend, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        // Publish only the complete PID of this backend; no host-global inotify resource is needed.
        Files.writeString(
                backend,
                "#!/usr/bin/sh\numask 077\nprintf '%s' \"$$\" > '" + marker + ".tmp'\n/usr/bin/mv '" + marker
                        + ".tmp' '" + marker + "' || exit 1\nexec /usr/bin/sleep 30\n");
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            final var failure = new AtomicReference<Throwable>();
            final var interruptPreserved = new AtomicBoolean();
            final var thread = Thread.ofVirtual().start(() -> {
                try {
                    new GitOutboundPack(GIT, backend, PRLIMIT).build(stage, List.of("src/"), LIMITS);
                } catch (final Throwable caught) {
                    failure.set(caught);
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                }
            });
            try {
                final var process = awaitOwnedBackend(marker, thread, failure);
                assertFalse(Files.readString(marker).isEmpty());
                assertTrue(process.isAlive());
                thread.interrupt();
                thread.join(5000);
                assertFalse(thread.isAlive());
                assertTrue(failure.get() instanceof IOException);
                assertTrue(interruptPreserved.get());
                assertFalse(process.isAlive(), "Do not release the native owner at cancellation request alone");
            } finally {
                thread.interrupt();
                thread.join(5000);
                assertFalse(thread.isAlive());
            }
            assertTrue(Files.isDirectory(stage.directory()));
        }
    }

    @Test
    void absentBackendMarkerIsNotReady() throws IOException {
        assertNull(readOwnedBackend(temporary.resolve("absent-owner")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-pid", "0", "-1", "9223372036854775807"})
    void invalidOrDeadBackendMarkerIsNotReady(final String pid) throws IOException {
        final var marker = Files.createFile(
                temporary.resolve("invalid-owner"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(marker, pid, US_ASCII);
        assertThrows(IOException.class, () -> readOwnedBackend(marker));
    }

    private ProcessHandle awaitOwnedBackend(
            final Path marker, final Thread thread, final AtomicReference<Throwable> failure) throws IOException {
        final var start = System.nanoTime();
        while (true) {
            assertTrue(thread.isAlive(), () -> "Owned backend build exited before readiness: " + failure.get());
            assertNull(failure.get(), "Owned backend build must not fail before readiness");
            assertFalse(Thread.currentThread().isInterrupted(), "Readiness wait interrupted");
            assertTrue(
                    System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5),
                    "Owned backend must start before interruption");
            final var process = readOwnedBackend(marker);
            if (process != null) {
                return process;
            }
            // Condition polling, not a startup delay: stop as soon as the atomic publication is visible.
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private ProcessHandle readOwnedBackend(final Path marker) throws IOException {
        if (!Files.exists(marker)) {
            return null;
        }
        final long pid;
        try {
            pid = Long.parseLong(Files.readString(marker, US_ASCII));
        } catch (final NumberFormatException invalid) {
            throw new IOException("Owned backend PID must be complete and numeric", invalid);
        }
        if (pid <= 0) {
            throw new IOException("Owned backend PID must be positive");
        }
        final var process = ProcessHandle.of(pid).orElseThrow(() -> new IOException("Owned backend PID is absent"));
        if (!process.isAlive()) {
            throw new IOException("Owned backend must be alive before interruption");
        }
        return process;
    }

    @Test
    void refusesUnreachableUploadObjectsAndClosedStaging() throws Exception {
        final var extraPack = run(
                (candidate + '\n' + tree + '\n' + src + '\n' + blob + '\n' + base + '\n' + emptyTree + '\n' + unrelated
                                + '\n')
                        .getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--window=0",
                "--depth=0");
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(extraPack, base, candidate);
                final var stage = stage(trustedBase, upload)) {
            assertThrows(IOException.class, () -> outbound().build(stage, List.of("src/"), LIMITS));
        }
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var upload = upload(uploadPack, base, candidate)) {
            final var stage = stage(trustedBase, upload);
            stage.close();
            assertTrue(stage.resourcesDrained());
            assertThrows(IllegalStateException.class, () -> outbound().build(stage, List.of("src/"), LIMITS));
        }
    }

    private GitOutboundPack outbound() {
        return new GitOutboundPack(GIT, BWRAP, PRLIMIT);
    }

    private GitStagingRepository stage(final GitUploadQuarantine baseInput, final GitUploadQuarantine upload)
            throws IOException {
        return GitStagingRepository.create(
                privateDirectory("staging"),
                baseInput,
                upload,
                base,
                new GitPackNativeIndex(GIT, BWRAP, PRLIMIT),
                LIMITS);
    }

    private byte[] fullPack(final String tip) throws Exception {
        return run((tip + '\n').getBytes(US_ASCII), "pack-objects", "--stdout", "--revs", "--window=0", "--depth=0");
    }

    private GitUploadQuarantine upload(final byte[] pack, final String oldOid, final String newOid) throws IOException {
        final var payload = (oldOid + ' ' + newOid + ' ' + REF + "\0report-status").getBytes(US_ASCII);
        final var request = new ByteArrayOutputStream();
        request.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        request.write(payload);
        request.write("0000".getBytes(US_ASCII));
        request.write(pack);
        return GitUploadQuarantine.receive(
                privateDirectory("upload"), request.toByteArray(), REF, oldOid, LIMITS.packBytes());
    }

    private Path privateDirectory(final String prefix) throws IOException {
        return Files.createTempDirectory(
                temporary.toRealPath(),
                prefix,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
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
