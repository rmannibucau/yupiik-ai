/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.GitPackPreflight;
import io.yupiik.ia.agent.gitproxy.GitReceiverAdvertisement;
import io.yupiik.ia.agent.gitproxy.Gits;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class BestieGitPublisherTest {
    private static final String REF = "refs/heads/topic";
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 64, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(30));

    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authenticatesBasePublishesOnceAndReconcilesIndependentlyEvenWhenReplyIsLost(final boolean loseReply)
            throws Exception {
        try (final var fixture = new Fixture(loseReply)) {
            final var prepared = fixture.prepare();
            assertEquals(fixture.base, prepared.intent().expectedOld());
            assertEquals(0, fixture.posts.get());
            final var publication = fixture.publisher.publish(
                    prepared, fixture.allowance(), LIMITS, fixture::authorization, fixture::authority, () -> false);
            assertEquals(BestieGitPublicationLedger.State.CONFIRMED, publication.state());
            assertEquals(fixture.candidate, fixture.head());
            assertEquals(1, fixture.posts.get());
            assertTrue(fixture.fetches.get() >= 2, "Base and post-state fetched independently");
            assertThrows(
                    IllegalStateException.class,
                    () -> fixture.publisher.publish(
                            prepared,
                            fixture.allowance(),
                            LIMITS,
                            fixture::authorization,
                            fixture::authority,
                            () -> false));
            final var restarted = fixture.newPublisher();
            final var substituted = new BestieGitPublisher.Repository(
                    fixture.binding.id(),
                    URI.create("https://localhost:1/different.git"),
                    fixture.binding.ref(),
                    fixture.binding.authorityFingerprint(),
                    fixture.binding.receiverContract());
            assertThrows(
                    SecurityException.class,
                    () -> restarted.reconcile(
                            substituted,
                            prepared.intent(),
                            LIMITS,
                            () -> fail("No credential lookup for substituted source"),
                            (repository, mutation) -> fail("No authority callback for substituted source"),
                            () -> false));
            assertEquals(
                    BestieGitPublicationLedger.State.CONFIRMED,
                    restarted
                            .reconcile(
                                    fixture.binding,
                                    prepared.intent(),
                                    LIMITS,
                                    fixture::authorization,
                                    fixture::authority,
                                    () -> false)
                            .state());
            assertEquals(1, fixture.posts.get(), "Recovery never resends");
        }
    }

    @Test
    void changedRemoteHeadAndRevokedAuthorityNeverTransmitPublication() throws Exception {
        try (final var fixture = new Fixture(false)) {
            final var prepared = fixture.prepare();
            fixture.git(new byte[0], "update-ref", REF, fixture.other);
            assertThrows(
                    IOException.class,
                    () -> fixture.publisher.publish(
                            prepared,
                            fixture.allowance(),
                            LIMITS,
                            fixture::authorization,
                            fixture::authority,
                            () -> false));
            assertEquals(0, fixture.posts.get());
            assertNull(fixture.ledger.inspect("run"));
            fixture.revoked.set(true);
            assertThrows(IOException.class, fixture::prepare);
            assertEquals(0, fixture.posts.get());
        }
    }

    @Test
    void advertisementRevealsOnlyTheOwnerSelectedRefAndOwnsItsBytes() throws Exception {
        try (final var fixture = new Fixture(false)) {
            fixture.git(new byte[0], "update-ref", "refs/heads/private-other", fixture.other);
            final var ad = fixture.publisher.advertisement(
                    fixture.binding, LIMITS, fixture::authorization, fixture::authority, () -> false);
            assertEquals(fixture.base, ad.expectedOld());
            final var parsed = GitReceiverAdvertisement.parse(ad.body());
            parsed.requireHead(REF, fixture.base);
            assertThrows(IOException.class, () -> parsed.head("refs/heads/private-other"));
            assertFalse(new String(ad.body(), US_ASCII).contains(fixture.other));
            final var bytes = ad.body();
            bytes[0] = 'f';
            assertEquals('0', ad.body()[0]);
            assertEquals(0, fixture.posts.get());
            assertEquals(0, fixture.fetches.get());
            fixture.revoked.set(true);
            assertThrows(
                    IOException.class,
                    () -> fixture.publisher.advertisement(
                            fixture.binding, LIMITS, fixture::authorization, fixture::authority, () -> false));
        }
    }

    @Test
    void unavailablePostStateRetainsDebtAndRestartObservesWithoutResending() throws Exception {
        try (final var fixture = new Fixture(true)) {
            fixture.hideAfterPush.set(true);
            final var prepared = fixture.prepare();
            final var state = fixture.publisher.publish(
                    prepared, fixture.allowance(), LIMITS, fixture::authorization, fixture::authority, () -> false);
            assertEquals(BestieGitPublicationLedger.State.UNCERTAIN, state.state());
            assertEquals(1, fixture.posts.get());
            fixture.hideAfterPush.set(false);
            assertEquals(
                    BestieGitPublicationLedger.State.CONFIRMED,
                    fixture.newPublisher()
                            .reconcile(
                                    fixture.binding,
                                    prepared.intent(),
                                    LIMITS,
                                    fixture::authorization,
                                    fixture::authority,
                                    () -> false)
                            .state());
            assertEquals(1, fixture.posts.get());
        }
    }

    @Test
    void automaticRecoveryCannotStartANewDeadlineAfterPublicationUsesItsWholeAllowance() throws Exception {
        try (final var fixture = new Fixture(false)) {
            final var prepared = fixture.prepare();
            fixture.holdPostReply.set(true);
            final var bounds = new GitPackPreflight.Limits(
                    LIMITS.packBytes(),
                    LIMITS.objects(),
                    LIMITS.objectBytes(),
                    LIMITS.expandedBytes(),
                    Duration.ofSeconds(3));
            final var state = fixture.publisher.publish(
                    prepared, fixture.allowance(), bounds, fixture::authorization, fixture::authority, () -> false);
            assertEquals(1, fixture.posts.get());
            assertEquals(fixture.candidate, fixture.head());
            assertEquals(BestieGitPublicationLedger.State.UNCERTAIN, state.state());
            assertEquals(1, fixture.fetches.get(), "Only preparation fetched: automatic recovery has no time left");
            fixture.releasePostReply.countDown();
            assertEquals(
                    BestieGitPublicationLedger.State.CONFIRMED,
                    fixture.publisher
                            .reconcile(
                                    fixture.binding,
                                    prepared.intent(),
                                    LIMITS,
                                    fixture::authorization,
                                    fixture::authority,
                                    () -> false)
                            .state());
            assertEquals(1, fixture.posts.get(), "Explicit read-only recovery never repeats publication");
        }
    }

    private final class Fixture implements AutoCloseable {
        private final Path repository;
        private final Path scratch;
        private final ArtifactTestSupport support;
        private final BestieGitPublicationLedger ledger;
        private final SSLContext tls;
        private final HttpsServer server;
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicInteger fetches = new AtomicInteger();
        private final AtomicBoolean hideAfterPush = new AtomicBoolean();
        private final AtomicBoolean revoked = new AtomicBoolean();
        private final AtomicBoolean holdPostReply = new AtomicBoolean();
        private final java.util.concurrent.CountDownLatch releasePostReply = new java.util.concurrent.CountDownLatch(1);
        private final String base;
        private final String candidate;
        private final String other;
        private final byte[] upload;
        private final BestieGitPublisher.Repository binding;
        private final BestieGitPublisher publisher;

        private Fixture(final boolean loseReply) throws Exception {
            repository = directory("remote");
            scratch = directory("scratch");
            git(new byte[0], "init", "--bare", "--template=", repository.toString());
            // Disable delta generation so this receiver exercises the deliberately narrow fetch profile.
            git(new byte[0], "config", "pack.window", "0");
            git(new byte[0], "config", "pack.depth", "0");
            final var tree = text(git(new byte[0], "mktree"));
            base = text(git("base\n".getBytes(US_ASCII), "commit-tree", tree));
            candidate = text(git("candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
            other = text(git("other\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
            git(new byte[0], "update-ref", REF, base);
            final var pack = git(
                    (candidate + '\n').getBytes(US_ASCII),
                    "pack-objects",
                    "--stdout",
                    "--revs",
                    "--window=0",
                    "--depth=0");
            final var payload = (base + ' ' + candidate + ' ' + REF + "\0report-status").getBytes(US_ASCII);
            final var bytes = new ByteArrayOutputStream();
            bytes.writeBytes(
                    String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
            bytes.writeBytes(payload);
            bytes.writeBytes("0000".getBytes(US_ASCII));
            bytes.writeBytes(pack);
            upload = bytes.toByteArray();
            support = new ArtifactTestSupport(directory("account"));
            ledger = new BestieGitPublicationLedger(support.journal(), support.mapper(), support.clock());
            tls = tls();
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.setExecutor(executor);
            server.createContext("/repository.git/", exchange -> {
                try (exchange) {
                    if (!authorization().equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    if (hideAfterPush.get() && posts.get() > 0) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    final var path = exchange.getRequestURI().getPath();
                    final byte[] response;
                    final String type;
                    if (path.endsWith("/info/refs")) {
                        final var ad = new ByteArrayOutputStream();
                        ad.writeBytes("001f# service=git-receive-pack\n0000".getBytes(US_ASCII));
                        ad.writeBytes(git(
                                new byte[0],
                                "receive-pack",
                                "--stateless-rpc",
                                "--advertise-refs",
                                repository.toString()));
                        response = ad.toByteArray();
                        type = "application/x-git-receive-pack-advertisement";
                    } else if (path.endsWith("/git-upload-pack")) {
                        fetches.incrementAndGet();
                        response = git(
                                exchange.getRequestBody().readNBytes(65536),
                                "upload-pack",
                                "--stateless-rpc",
                                repository.toString());
                        type = "application/x-git-upload-pack-result";
                    } else if (path.endsWith("/git-receive-pack")) {
                        posts.incrementAndGet();
                        response = git(
                                exchange.getRequestBody().readNBytes(1024 * 1024),
                                "receive-pack",
                                "--stateless-rpc",
                                repository.toString());
                        if (holdPostReply.get()) {
                            if (!releasePostReply.await(15, TimeUnit.SECONDS)) {
                                throw new IOException("Fixture response was not released");
                            }
                        }
                        if (loseReply) {
                            return;
                        }
                        type = "application/x-git-receive-pack-result";
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type", type);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (final Exception failure) {
                    throw new IOException("Synthetic Git receiver failed", failure);
                }
            });
            server.start();
            binding = new BestieGitPublisher.Repository(
                    "repository",
                    URI.create("https://localhost:" + server.getAddress().getPort() + "/repository.git"),
                    REF,
                    "d".repeat(64),
                    BestieGitPublisher.ReceiverContract.QUALIFIED_GIT_EXPECTED_OLD);
            publisher = newPublisher();
        }

        private BestieGitPublisher newPublisher() {
            return new BestieGitPublisher(
                    ledger,
                    () -> support.journal().snapshot().revision(),
                    scratch,
                    new GitPackNativeIndex(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                    new GitOutboundPack(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                    tls);
        }

        private BestieGitPublisher.Prepared prepare() throws IOException {
            return publisher.prepare(
                    binding,
                    "run",
                    "operation",
                    base,
                    upload,
                    List.of("src/"),
                    LIMITS,
                    this::authorization,
                    this::authority,
                    () -> false);
        }

        private BestieGitPublicationLedger.Limits allowance() {
            return new BestieGitPublicationLedger.Limits(
                    1, support.clock().instant().plusSeconds(120).toString());
        }

        private String authorization() {
            return "Bearer synthetic-controller-only";
        }

        private void authority(final BestieGitPublisher.Repository actual, final boolean mutation) throws IOException {
            if (revoked.get() || !binding.equals(actual)) {
                throw new IOException("Revoked exact repository");
            }
        }

        private String head() throws Exception {
            return text(git(new byte[0], "rev-parse", REF));
        }

        private byte[] git(final byte[] input, final String... arguments) throws Exception {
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
                            "test@example.invalid"));
            final var process = builder.start();
            final var stdout = new FutureTask<>(() -> process.getInputStream().readNBytes(2 * 1024 * 1024));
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

        @Override
        public void close() {
            releasePostReply.countDown();
            server.stop(0);
            executor.close();
            support.close();
        }
    }

    private SSLContext tls() throws Exception {
        final var file = home.resolve("tls-" + UUID.randomUUID() + ".p12");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "local",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=DNS:localhost",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        file.toString(),
                        "-storepass",
                        "test-password",
                        "-keypass",
                        "test-password",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(home.resolve(file.getFileName() + ".log").toFile())
                .start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var result = SSLContext.getInstance("TLS");
        result.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return result;
    }

    private Path directory(final String prefix) throws IOException {
        return Files.createTempDirectory(
                home, prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, US_ASCII).strip();
    }
}
