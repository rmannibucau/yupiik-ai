/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic loopback TLS only. Native Git, where used, touches disposable bare fixtures only. */
@Timeout(30)
class GitPublicationTransportTest {
    private static final String MEDIA = "application/x-git-receive-pack-advertisement";
    private static final String SECRET = "Bearer host-only-test-secret";
    private static final GitPublicationTransport.Limits LIMITS =
            new GitPublicationTransport.Limits(1024 * 1024, 4096, 65536, 16, Duration.ofSeconds(4));
    private static final GitPackPreflight.Limits PACK_LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 32, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(10));
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final String REF = "refs/heads/topic";

    @TempDir
    private static Path directory;

    private static SSLContext tls;

    @BeforeAll
    static void tls() throws Exception {
        final var file = directory.resolve("local.p12");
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
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
        }
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    }

    @Test
    void exactGetHostCredentialsFinalAuthorityAndOwnedBinaryFixedLength() throws Exception {
        final var payload = new byte[] {0, 1, 13, 10, (byte) 255, (byte) 128};
        final var credentials = new AtomicInteger();
        final var checks = new AtomicInteger();
        try (final var peer = Peer.response(fixed(MEDIA, payload), false);
                final var transport = transport(
                        peer.uri(),
                        LIMITS,
                        () -> {
                            credentials.incrementAndGet();
                            return SECRET;
                        },
                        () -> {
                            assertEquals(1, credentials.get());
                            assertEquals(0, peer.requests.get());
                            checks.incrementAndGet();
                        })) {
            assertArrayEquals(payload, transport.advertisement(() -> false));
            final var request = peer.request.get();
            assertEquals("GET /exact/repository.git/info/refs?service=git-receive-pack HTTP/1.1", request.firstLine());
            assertTrue(request.headers().contains("Host: localhost:" + peer.listener.getLocalPort() + "\r\n"));
            assertTrue(request.headers().contains("Authorization: " + SECRET + "\r\n"));
            assertTrue(request.headers().contains("Connection: close\r\n"));
            assertTrue(request.headers().contains("Accept-Encoding: identity\r\n"));
            assertFalse(request.headers().contains("Cookie:"));
            assertEquals(0, request.body().length);
            assertEquals(1, credentials.get());
            assertEquals(1, checks.get());
            assertThrows(IllegalStateException.class, () -> transport.advertisement(() -> false));
            assertEquals(1, peer.connections.get());
            assertTrue(peer.eof.await(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void chunkedBinaryDoesNotWaitForConnectionEof() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        bytes.write(("HTTP/1.1 200 OK\r\nContent-Type: " + MEDIA + "\r\nTransfer-Encoding: chunked\r\n\r\n3\r\n")
                .getBytes(US_ASCII));
        bytes.write(new byte[] {0, (byte) 255, 7});
        bytes.write("\r\n2\r\nab\r\n0\r\n\r\n".getBytes(US_ASCII));
        try (final var peer = Peer.response(bytes.toByteArray(), false);
                final var transport = transport(peer)) {
            assertArrayEquals(new byte[] {0, (byte) 255, 7, 'a', 'b'}, transport.advertisement(() -> false));
            assertTrue(peer.eof.await(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void hostnameVerificationCannotBeDisabledByTrustingContext() throws Exception {
        final var auth = new AtomicInteger();
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]));
                final var transport = transport(
                        URI.create(peer.uri().toString().replace("localhost", "127.0.0.1")),
                        LIMITS,
                        () -> {
                            auth.incrementAndGet();
                            return SECRET;
                        },
                        () -> fail("No dispatch on TLS mismatch"))) {
            assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            assertEquals(0, auth.get());
            assertEquals(0, peer.requests.get());
            assertEquals(1, peer.connections.get());
        }
    }

    @Test
    void defaultTrustCannotTrustSyntheticCertificate() throws Exception {
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]));
                final var transport = new GitPublicationTransport(
                        peer.uri(),
                        SSLContext.getDefault(),
                        LIMITS,
                        () -> fail("No credentials before trust verification"),
                        () -> fail("No dispatch"))) {
            assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            assertEquals(0, peer.requests.get());
        }
    }

    @Test
    void revocationAfterCredentialLookupSendsNoHttpBytesAndConsumesAttempt() throws Exception {
        final var revoked = new AtomicBoolean();
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]));
                final var transport = transport(
                        peer.uri(),
                        LIMITS,
                        () -> {
                            revoked.set(true);
                            return SECRET;
                        },
                        () -> {
                            assertTrue(revoked.get());
                            throw new IOException("Controller revoked");
                        })) {
            assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            assertTrue(peer.eof.await(2, TimeUnit.SECONDS));
            assertEquals(0, peer.requests.get());
            assertThrows(IllegalStateException.class, () -> transport.advertisement(() -> false));
        }
    }

    @Test
    void cancellationInsideFinalAuthoritySendsNoHttpBytes() throws Exception {
        final var cancelled = new AtomicBoolean();
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]));
                final var transport = transport(peer.uri(), LIMITS, () -> SECRET, () -> cancelled.set(true))) {
            assertThrows(IOException.class, () -> transport.advertisement(cancelled::get));
            assertTrue(peer.eof.await(2, TimeUnit.SECONDS));
            assertEquals(0, peer.requests.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer x\r\nX-Injected: y", "Bearer x\n", "Bearer \u00e9", "", "oversized"})
    void invalidHostCredentialsFailBeforeDispatch(final String credential) throws Exception {
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]));
                final var transport = transport(
                        peer.uri(),
                        LIMITS,
                        () -> credential.equals("oversized") ? "x".repeat(4097) : credential,
                        () -> fail("No dispatch"))) {
            final var failure = assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            assertFalse(failure.toString().contains(SECRET));
            assertTrue(peer.eof.await(2, TimeUnit.SECONDS));
            assertEquals(0, peer.requests.get());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://localhost/r.git",
                "https://user@localhost/r.git",
                "https://localhost/r.git?q=x",
                "https://localhost/r.git#x",
                "https://localhost/r.git/",
                "https://localhost/a/../r.git",
                "https://localhost/a/./r.git",
                "https://localhost/a//r.git",
                "https://localhost/r%2fgit",
                "https://localhost:0/r.git",
                "https://localhost:65536/r.git",
                "https://localhost"
            })
    void repositoryMustBeExactUnambiguousHttps(final String uri) {
        assertThrows(IllegalArgumentException.class, () -> transport(URI.create(uri), LIMITS, () -> null, () -> {}));
    }

    @ParameterizedTest
    @MethodSource("badResponses")
    void malformedAmbiguousOrUnsuccessfulRepliesNeverReplay(final String response) throws Exception {
        final var auth = new AtomicInteger();
        final var dispatch = new AtomicInteger();
        try (final var peer = Peer.response(response.getBytes(US_ASCII));
                final var transport = transport(
                        peer.uri(),
                        LIMITS,
                        () -> {
                            auth.incrementAndGet();
                            return SECRET;
                        },
                        dispatch::incrementAndGet)) {
            final var failure = assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            assertFalse(failure.toString().contains("peer-secret"));
            assertThrows(IllegalStateException.class, () -> transport.advertisement(() -> false));
            assertEquals(1, peer.connections.get());
            assertEquals(1, peer.requests.get());
            assertEquals(1, auth.get());
            assertEquals(1, dispatch.get());
        }
    }

    private static Stream<String> badResponses() {
        final var prefix = "HTTP/1.1 200 OK\r\nContent-Type: " + MEDIA + "\r\n";
        return Stream.of(
                "HTTP/1.1 302 Found\r\nLocation: https://peer-secret/\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 401 Denied\r\nWWW-Authenticate: Basic realm=peer-secret\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 100 Continue\r\n\r\n" + prefix + "Content-Length: 0\r\n\r\n",
                "HTTP/2 200 OK\r\n\r\n",
                prefix + "\r\n",
                prefix + "Content-Length: -1\r\n\r\n",
                prefix + "Content-Length: +1\r\n\r\nx",
                prefix + "Content-Length: 1, 1\r\n\r\nx",
                prefix + "Content-Length: 65537\r\n\r\n",
                prefix + "Content-Length: 99999999999999999999999999999999\r\n\r\n",
                prefix + "Content-Length: 2\r\n\r\nx",
                prefix + "Content-Length: 0\r\ncontent-length: 0\r\n\r\n",
                prefix + "Content-Length: 0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
                prefix + "Content-Length: 0\r\nContent-Encoding: gzip\r\n\r\n",
                prefix + "Content-Length: 0\r\n folded: peer-secret\r\n\r\n",
                prefix + "Bad Name: peer-secret\r\n\r\n",
                prefix + "X: a\nb\r\n\r\n",
                prefix + "X: " + "a".repeat(4096) + "\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 0\r\n\r\n",
                prefix + "Transfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n1;ext=x\r\na\r\n0\r\n\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n10001\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\nffffffffffffffff\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n-1\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n1\r\na!\r\n0\r\n\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n0\r\nX: peer-secret\r\n\r\n",
                prefix + "Transfer-Encoding: chunked\r\n\r\n" + "1\r\nx\r\n".repeat(16) + "0\r\n\r\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"deadline", "cancel", "interrupt", "close", "broken-cancellation"})
    void blockedResponseIsClosedAndDrainedWithoutRetry(final String mode) throws Exception {
        final var received = new CountDownLatch(1);
        final var cancelled = new AtomicBoolean();
        final var broken = new AtomicBoolean();
        // The deadline includes a cold TLS handshake; the peer must see the request before it expires.
        final var limit = new GitPublicationTransport.Limits(
                1024, 4096, 1024, 16, Duration.ofSeconds(mode.equals("deadline") ? 5 : 25));
        try (final var peer = new Peer(socket -> {
            socket.setSoTimeout(25_000);
            final var request = readRequest(socket.getInputStream());
            assertNotNull(request);
            received.countDown();
            assertEquals(-1, socket.getInputStream().read());
        })) {
            final var transport = transport(peer.uri(), limit, () -> null, () -> {});
            try {
                final var task = new FutureTask<>(() -> assertThrows(
                        IOException.class,
                        () -> transport.advertisement(() -> {
                            if (broken.get()) {
                                throw new IllegalStateException("Cancellation source failed");
                            }
                            return cancelled.get();
                        })));
                final var thread = Thread.ofVirtual().start(task);
                try {
                    assertTrue(received.await(10, TimeUnit.SECONDS), "TLS peer never received the request");
                    switch (mode) {
                        case "cancel" -> cancelled.set(true);
                        case "interrupt" -> thread.interrupt();
                        case "close" -> transport.close();
                        case "broken-cancellation" -> broken.set(true);
                        default -> {
                            /* The monotonic deadline closes the blocked read. */
                        }
                    }
                    task.get(10, TimeUnit.SECONDS);
                    assertTrue(peer.eof.await(5, TimeUnit.SECONDS));
                    assertThrows(IllegalStateException.class, () -> transport.advertisement(() -> false));
                    assertEquals(1, peer.connections.get());
                } finally {
                    transport.close();
                    thread.join(5000);
                    assertFalse(thread.isAlive());
                }
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void cancellationBeforeConnectAndCloseBeforeUseAreTerminal() throws Exception {
        try (final var peer = Peer.response(fixed(MEDIA, new byte[0]))) {
            try (final var transport = transport(peer)) {
                assertThrows(IOException.class, () -> transport.advertisement(() -> true));
                assertThrows(IllegalStateException.class, () -> transport.advertisement(() -> false));
            }
            final var transport = transport(peer);
            try {
                transport.close();
                assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            } finally {
                transport.close();
            }
            assertEquals(0, peer.connections.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadlineAndCancellationAlsoCloseBlockedTlsHandshake(final boolean cancel) throws Exception {
        final var accepted = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var cancelled = new AtomicBoolean();
        final var limit = new GitPublicationTransport.Limits(1024, 4096, 1024, 16, Duration.ofSeconds(cancel ? 25 : 5));
        try (final var peer = new Peer(socket -> {
            accepted.countDown();
            assertTrue(release.await(25, TimeUnit.SECONDS));
        })) {
            final var transport =
                    transport(peer.uri(), limit, () -> fail("No auth before TLS"), () -> fail("No dispatch"));
            try {
                final var task = new FutureTask<>(
                        () -> assertThrows(IOException.class, () -> transport.advertisement(cancelled::get)));
                final var thread = Thread.ofVirtual().start(task);
                try {
                    assertTrue(accepted.await(10, TimeUnit.SECONDS));
                    if (cancel) {
                        cancelled.set(true);
                    }
                    task.get(10, TimeUnit.SECONDS);
                    assertEquals(1, peer.connections.get());
                } finally {
                    release.countDown();
                    transport.close();
                    thread.join(5000);
                    assertFalse(thread.isAlive());
                }
            } finally {
                transport.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    void chunkBodyLimitIsCumulativeAndInclusive(final int ceiling) throws Exception {
        final var response = ("HTTP/1.1 200 OK\r\nContent-Type: " + MEDIA
                        + "\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n")
                .getBytes(US_ASCII);
        final var limit = new GitPublicationTransport.Limits(1024, 4096, ceiling, 16, Duration.ofSeconds(4));
        try (final var peer = Peer.response(response);
                final var transport = transport(peer.uri(), limit, () -> null, () -> {})) {
            if (ceiling == 4) {
                assertThrows(IOException.class, () -> transport.advertisement(() -> false));
            } else {
                assertArrayEquals("abcde".getBytes(US_ASCII), transport.advertisement(() -> false));
            }
        }
    }

    @Test
    void actualPreparedPostToDisposableNativeReceiverAndIndependentFreshAdvertisement() throws Exception {
        final var fixture = Files.createTempDirectory(directory, "native-");
        final var repository = fixture.resolve("receiver.git");
        run(
                fixture,
                repository,
                new byte[0],
                "init",
                "--bare",
                "--object-format=sha1",
                "--template=",
                repository.toString());
        final var emptyTree = text(run(fixture, repository, new byte[0], "mktree"));
        final var base = text(run(fixture, repository, "base\n".getBytes(US_ASCII), "commit-tree", emptyTree));
        final var blob = text(
                run(fixture, repository, "binary\0candidate\n".getBytes(US_ASCII), "hash-object", "-w", "--stdin"));
        final var subtree =
                text(run(fixture, repository, ("100644 blob " + blob + "\tfile.txt\n").getBytes(US_ASCII), "mktree"));
        final var tree =
                text(run(fixture, repository, ("040000 tree " + subtree + "\tsrc\n").getBytes(US_ASCII), "mktree"));
        final var candidate =
                text(run(fixture, repository, "candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
        final var basePack = run(
                fixture,
                repository,
                (base + '\n' + emptyTree + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--window=0",
                "--depth=0");
        final var candidatePack = run(
                fixture,
                repository,
                (candidate + '\n').getBytes(US_ASCII),
                "pack-objects",
                "--stdout",
                "--revs",
                "--window=0",
                "--depth=0");
        final GitPublicationProtocol.Request prepared;
        try (final var trustedBase = upload(fixture, basePack, "a".repeat(40), base);
                final var upload = upload(fixture, candidatePack, base, candidate);
                final var stage = GitStagingRepository.create(
                        privateDirectory(fixture, "stage"),
                        trustedBase,
                        upload,
                        base,
                        new GitPackNativeIndex(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                        PACK_LIMITS)) {
            prepared = GitPublicationProtocol.prepare(
                    REF,
                    base,
                    new GitOutboundPack(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit"))
                            .build(stage, List.of("src/"), PACK_LIMITS));
        }
        final var receiver = fixture.resolve("fresh-receiver.git");
        run(
                fixture,
                receiver,
                new byte[0],
                "init",
                "--bare",
                "--object-format=sha1",
                "--template=",
                receiver.toString());
        run(fixture, receiver, basePack, "index-pack", "--stdin", "--strict");
        run(fixture, receiver, new byte[0], "update-ref", REF, base);
        final var posts = new AtomicInteger();
        final var loseReply = new AtomicBoolean();
        try (final var peer = new Peer(socket -> {
            final var request = readRequest(socket.getInputStream());
            if (request == null) {
                return;
            }
            assertTrue(request.headers().contains("Authorization: " + SECRET + "\r\n"));
            final byte[] response;
            if (request.firstLine().startsWith("GET ")) {
                assertEquals(
                        "GET /exact/repository.git/info/refs?service=git-receive-pack HTTP/1.1", request.firstLine());
                final var advertisement = new ByteArrayOutputStream();
                advertisement.write((packet("# service=git-receive-pack\n") + "0000").getBytes(US_ASCII));
                advertisement.write(run(
                        fixture,
                        receiver,
                        new byte[0],
                        "receive-pack",
                        "--stateless-rpc",
                        "--advertise-refs",
                        receiver.toString()));
                response = fixed(MEDIA, advertisement.toByteArray());
            } else {
                posts.incrementAndGet();
                assertEquals("POST /exact/repository.git/git-receive-pack HTTP/1.1", request.firstLine());
                assertTrue(request.headers().contains("Content-Type: application/x-git-receive-pack-request\r\n"));
                assertTrue(request.headers().contains("Content-Length: " + prepared.body().length + "\r\n"));
                assertFalse(request.headers().contains("Transfer-Encoding:"));
                assertArrayEquals(prepared.body(), request.body());
                response = fixed(
                        "application/x-git-receive-pack-result",
                        run(fixture, receiver, request.body(), "receive-pack", "--stateless-rpc", receiver.toString()));
                if (loseReply.getAndSet(false)) {
                    return; // Real ref update occurred, but the client gets no acknowledgment.
                }
            }
            socket.getOutputStream().write(response);
            socket.getOutputStream().flush();
        })) {
            try (final var discovery = transport(peer)) {
                GitReceiverAdvertisement.parse(discovery.advertisement(() -> false))
                        .requireHead(REF, base);
            }
            try (final var post = transport(
                    peer.uri(),
                    LIMITS,
                    () -> SECRET,
                    () -> assertEquals(base, text(runUnchecked(fixture, receiver, "rev-parse", REF))))) {
                GitPublicationProtocol.requireAcknowledged(post.publish(prepared, () -> false), REF);
                assertThrows(IllegalStateException.class, () -> post.publish(prepared, () -> false));
            }
            try (final var observation = transport(peer)) {
                GitReceiverAdvertisement.parse(observation.advertisement(() -> false))
                        .requireHead(REF, candidate);
            }
            assertEquals(candidate, text(run(fixture, receiver, new byte[0], "rev-parse", REF)));
            assertEquals(1, posts.get());
            assertEquals(3, peer.connections.get());
            // A request larger than the configured ceiling consumes its attempt without connecting.
            final var tiny = new GitPublicationTransport.Limits(1, 4096, 4096, 16, Duration.ofSeconds(4));
            try (final var denied =
                    transport(peer.uri(), tiny, () -> fail("No credentials"), () -> fail("No authority"))) {
                assertThrows(IOException.class, () -> denied.publish(prepared, () -> false));
                assertThrows(IllegalStateException.class, () -> denied.publish(prepared, () -> false));
            }
            assertEquals(3, peer.connections.get());
            run(fixture, receiver, new byte[0], "update-ref", REF, base);
            loseReply.set(true);
            try (final var lost = transport(peer)) {
                assertThrows(IOException.class, () -> lost.publish(prepared, () -> false));
                assertThrows(IllegalStateException.class, () -> lost.publish(prepared, () -> false));
            }
            assertEquals(2, posts.get());
            assertEquals(4, peer.connections.get());
            try (final var independent = transport(peer)) {
                GitReceiverAdvertisement.parse(independent.advertisement(() -> false))
                        .requireHead(REF, candidate);
            }
            // Stale expected-old receives a Git rejection, not transport-level success evidence.
            try (final var stale = transport(peer)) {
                final var rejected = stale.publish(prepared, () -> false);
                assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(rejected, REF));
            }
            assertEquals(3, posts.get());
            assertEquals(6, peer.connections.get());
            assertEquals(candidate, text(run(fixture, receiver, new byte[0], "rev-parse", REF)));
        }
    }

    private static GitPublicationTransport transport(final Peer peer) {
        return transport(peer.uri(), LIMITS, () -> SECRET, () -> {});
    }

    private static GitPublicationTransport transport(
            final URI uri,
            final GitPublicationTransport.Limits limits,
            final Supplier<String> auth,
            final GitPublicationTransport.DispatchAuthority authority) {
        return new GitPublicationTransport(uri, tls, limits, auth, authority);
    }

    private static byte[] fixed(final String media, final byte[] body) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        bytes.write(("HTTP/1.1 200 OK\r\nContent-Type: " + media + "\r\nContent-Length: " + body.length + "\r\n\r\n")
                .getBytes(US_ASCII));
        bytes.write(body);
        return bytes.toByteArray();
    }

    private record Request(String firstLine, String headers, byte[] body) {}

    private static Request readRequest(final InputStream input) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            final var value = input.read();
            if (value == -1 && bytes.size() == 0) {
                return null;
            }
            if (value == -1) {
                throw new EOFException();
            }
            bytes.write(value);
            assertTrue(bytes.size() < 32768);
            state = value == (state % 2 == 0 ? '\r' : '\n') ? state + 1 : (value == '\r' ? 1 : 0);
        }
        final var head = bytes.toString(US_ASCII);
        final var lines = head.split("\r\n");
        int length = 0;
        for (final var line : lines) {
            if (line.startsWith("Content-Length: ")) {
                length = Integer.parseInt(line.substring(16));
            }
        }
        assertTrue(length <= 1024 * 1024);
        final var body = input.readNBytes(length);
        assertEquals(length, body.length);
        return new Request(lines[0], head, body);
    }

    @FunctionalInterface
    private interface Handler {
        void handle(SSLSocket socket) throws Exception;
    }

    private static final class Peer implements AutoCloseable {
        private final SSLServerSocket listener;
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicReference<Request> request = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final CountDownLatch eof = new CountDownLatch(1);
        private final Thread worker;
        private volatile boolean closed;
        private volatile SSLSocket active;

        private Peer(final Handler handler) throws IOException {
            listener = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            worker = Thread.ofVirtual().start(() -> {
                while (!closed) {
                    try (final var socket = (SSLSocket) listener.accept()) {
                        active = socket;
                        connections.incrementAndGet();
                        socket.setSoTimeout(5000);
                        handler.handle(socket);
                    } catch (final IOException expectedDisconnect) {
                        // Invalid TLS, rejected framing and cancellations deliberately abort the peer.
                    } catch (final Throwable problem) {
                        failure.compareAndSet(null, problem);
                    } finally {
                        active = null;
                        eof.countDown();
                    }
                }
            });
        }

        private static Peer response(final byte[] bytes) throws IOException {
            return response(bytes, true);
        }

        private static Peer response(final byte[] bytes, final boolean endOutput) throws IOException {
            final var reference = new AtomicReference<Peer>();
            final var peer = new Peer(socket -> {
                final var request = readRequest(socket.getInputStream());
                if (request == null) {
                    return;
                }
                final var owner = reference.get();
                owner.request.set(request);
                owner.requests.incrementAndGet();
                socket.getOutputStream().write(bytes);
                socket.getOutputStream().flush();
                // Truncated responses must end; successful ones demonstrate no wait for peer EOF.
                if (endOutput) {
                    socket.shutdownOutput();
                }
                while (socket.getInputStream().read() != -1) {
                    /* Drain until client closes. */
                }
            });
            reference.set(peer);
            return peer;
        }

        private URI uri() {
            return URI.create("https://localhost:" + listener.getLocalPort() + "/exact/repository.git");
        }

        @Override
        public void close() throws IOException {
            closed = true;
            final Closeable drain = () -> {
                try {
                    worker.join(6000);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while joining synthetic TLS peer", interrupted);
                }
                assertFalse(worker.isAlive());
                if (failure.get() != null) {
                    throw new AssertionError("Synthetic TLS peer failed", failure.get());
                }
            };
            final Closeable connection = () -> {
                final var socket = active;
                if (socket != null) {
                    socket.close();
                }
            };
            try (drain;
                    connection;
                    listener) {
                // Close both sockets before joining, retaining any cleanup failures as suppressed.
            }
        }
    }

    private static GitUploadQuarantine upload(
            final Path fixture, final byte[] pack, final String oldOid, final String newOid) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        bytes.write((packet(oldOid + ' ' + newOid + ' ' + REF + "\0report-status") + "0000").getBytes(US_ASCII));
        bytes.write(pack);
        return GitUploadQuarantine.receive(
                privateDirectory(fixture, "upload"), bytes.toByteArray(), REF, oldOid, PACK_LIMITS.packBytes());
    }

    private static Path privateDirectory(final Path fixture, final String prefix) throws IOException {
        return Files.createTempDirectory(
                fixture, prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static String packet(final String payload) {
        return String.format(Locale.ROOT, "%04x", payload.length() + 4) + payload;
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, US_ASCII).strip();
    }

    private static byte[] runUnchecked(final Path fixture, final Path repository, final String... args)
            throws IOException {
        try {
            return run(fixture, repository, new byte[0], args);
        } catch (final Exception failure) {
            throw new IOException("Disposable native Git check failed", failure);
        }
    }

    private static byte[] run(final Path fixture, final Path repository, final byte[] input, final String... args)
            throws Exception {
        final var command = new ArrayList<>(List.of(GIT.toString(), "--git-dir=" + repository));
        command.addAll(Arrays.asList(args));
        final var builder = new ProcessBuilder(command).directory(fixture.toFile());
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
                        "LC_ALL",
                        "C"));
        final var process = builder.start();
        final var output = new FutureTask<>(() -> process.getInputStream().readNBytes(1024 * 1024 + 1));
        final var errors = new FutureTask<>(() -> process.getErrorStream().readNBytes(4097));
        final var outThread = Thread.ofVirtual().start(output);
        final var errThread = Thread.ofVirtual().start(errors);
        try {
            try (final var stream = process.getOutputStream()) {
                stream.write(input);
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            final var bytes = output.get(5, TimeUnit.SECONDS);
            assertEquals(0, process.exitValue(), new String(errors.get(5, TimeUnit.SECONDS), US_ASCII));
            assertTrue(bytes.length <= 1024 * 1024);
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
