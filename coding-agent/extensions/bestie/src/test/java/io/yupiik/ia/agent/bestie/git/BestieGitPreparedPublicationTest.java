/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.GitPackPreflight;
import io.yupiik.ia.agent.gitproxy.GitPublicationProtocol;
import io.yupiik.ia.agent.gitproxy.GitStagingRepository;
import io.yupiik.ia.agent.gitproxy.GitUploadQuarantine;
import io.yupiik.ia.agent.gitproxy.Gits;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieGitPreparedPublicationTest {
    private static final String REF = "refs/heads/topic";
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final Path BWRAP = Path.of("/usr/bin/bwrap");
    private static final Path PRLIMIT = Path.of("/usr/bin/prlimit");
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 32, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(10));

    @TempDir
    Path home;

    @Test
    void preparedNativeCandidateIsDurablyBoundAndAcknowledgmentDoesNotConfirmIt() throws Exception {
        final var repository = home.resolve("fixture.git");
        run(repository, new byte[0], "init", "--bare", "--template=", repository.toString());
        final var tree = text(run(repository, new byte[0], "mktree"));
        final var base = text(run(repository, "base\n".getBytes(US_ASCII), "commit-tree", tree));
        final var candidate = text(run(repository, "candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
        final var basePack = run(
                repository,
                (base + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--revs",
                "--window=0",
                "--depth=0");
        final var candidatePack = run(
                repository,
                (candidate + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--revs",
                "--window=0",
                "--depth=0");
        try (final var trustedBase = upload(basePack, "a".repeat(40), base);
                final var uploaded = upload(candidatePack, base, candidate);
                final var stage = GitStagingRepository.create(
                        directory("stage"),
                        trustedBase,
                        uploaded,
                        base,
                        new GitPackNativeIndex(GIT, BWRAP, PRLIMIT),
                        LIMITS);
                final var support = new ArtifactTestSupport(directory("account"))) {
            final var outbound = new GitOutboundPack(GIT, BWRAP, PRLIMIT).build(stage, List.of("src/"), LIMITS);
            final var request = GitPublicationProtocol.prepare(REF, base, outbound);
            final var intent = BestieGitPublicationLedger.Intent.prepared(
                    "run", "operation", "repository", "d".repeat(64), request);
            assertEquals(base, intent.expectedOld());
            assertEquals(candidate, intent.candidate());
            assertEquals(tree, intent.tree());
            assertEquals(request.bodyDigest(), intent.requestDigest());
            assertEquals(request.body().length, intent.requestBytes());
            final var ledger = new BestieGitPublicationLedger(support.journal(), support.mapper(), support.clock());
            final var limits = new BestieGitPublicationLedger.Limits(
                    1, support.clock().instant().plusSeconds(60).toString());
            ledger.reserve(intent, limits, support.journal().snapshot().revision());
            final var before = support.journal().snapshot().revision();
            final var substituted = GitPublicationProtocol.prepare("refs/heads/other", base, outbound);
            assertThrows(IllegalStateException.class, () -> ledger.begin(intent, substituted.body(), before));
            assertEquals(before, support.journal().snapshot().revision());
            final var dispatch = ledger.begin(intent, request.body(), before);
            assertArrayEquals(request.body(), dispatch.takeBody());
            assertThrows(IllegalStateException.class, dispatch::takeBody);
            // Parsing a successful receiver acknowledgment has no accounting side effect.
            GitPublicationProtocol.requireAcknowledged(
                    "000eunpack ok\n0018ok refs/heads/topic\n0000".getBytes(US_ASCII), REF);
            final var restarted = new BestieGitPublicationLedger(support.journal(), support.mapper(), support.clock());
            assertEquals(
                    BestieGitPublicationLedger.State.UNCERTAIN,
                    restarted.inspect("run").publications().get("operation").state());
            assertThrows(
                    IllegalStateException.class,
                    () -> restarted.begin(
                            intent, request.body(), support.journal().snapshot().revision()));
            assertEquals(Set.of(candidate), outbound.objects());
            try (final var refs = Files.walk(repository.resolve("refs"))) {
                assertEquals(
                        0, refs.filter(Files::isRegularFile).count(), "No local or upstream publication performed");
            }
        }
    }

    private GitUploadQuarantine upload(final byte[] pack, final String oldObject, final String candidate)
            throws Exception {
        final var payload = (oldObject + ' ' + candidate + ' ' + REF + "\0report-status").getBytes(US_ASCII);
        final var bytes = new ByteArrayOutputStream();
        bytes.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        bytes.write(payload);
        bytes.write("0000".getBytes(US_ASCII));
        bytes.write(pack);
        return GitUploadQuarantine.receive(
                directory("upload"), bytes.toByteArray(), REF, oldObject, LIMITS.packBytes());
    }

    private Path directory(final String prefix) throws Exception {
        return Files.createTempDirectory(
                home, prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private String text(final byte[] bytes) {
        return new String(bytes, US_ASCII).strip();
    }

    private byte[] run(final Path repository, final byte[] input, final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of(GIT.toString(), "--git-dir=" + repository));
        command.addAll(List.of(arguments));
        final var builder = new ProcessBuilder(command).directory(home.toFile());
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "HOME",
                        "/nonexistent",
                        "GIT_CONFIG_NOSYSTEM",
                        "1",
                        "GIT_CONFIG_GLOBAL",
                        "/dev/null",
                        "GIT_AUTHOR_NAME",
                        "Test",
                        "GIT_AUTHOR_EMAIL",
                        "test@example.invalid",
                        "GIT_COMMITTER_NAME",
                        "Test",
                        "GIT_COMMITTER_EMAIL",
                        "test@example.invalid",
                        "GIT_AUTHOR_DATE",
                        "2000-01-01T00:00:00 +0000",
                        "GIT_COMMITTER_DATE",
                        "2000-01-01T00:00:00 +0000"));
        final var process = builder.start();
        final var stdout = new FutureTask<>(() -> process.getInputStream().readNBytes(1024 * 1024));
        final var stderr = new FutureTask<>(() -> process.getErrorStream().readNBytes(4096));
        final var out = Thread.ofVirtual().start(stdout);
        final var err = Thread.ofVirtual().start(stderr);
        try {
            try (final var stream = process.getOutputStream()) {
                stream.write(input);
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(stderr.get(5, TimeUnit.SECONDS), US_ASCII));
            return stdout.get(5, TimeUnit.SECONDS);
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            process.getInputStream().close();
            process.getErrorStream().close();
            out.join(5000);
            err.join(5000);
            assertFalse(out.isAlive());
            assertFalse(err.isAlive());
        }
    }
}
