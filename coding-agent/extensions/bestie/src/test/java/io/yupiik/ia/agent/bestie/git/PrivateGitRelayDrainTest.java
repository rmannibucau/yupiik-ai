/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(10)
class PrivateGitRelayDrainTest {
    @TempDir
    private Path home;

    @Test
    void livePartialBidirectionalRelayThenActualDrain() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var server = upstream();
                final var relay = relay(server);
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var client = connect(relay)) {
            final var sibling = Files.writeString(home.resolve("sibling"), "not relay owned");
            final var peer = executor.submit(() -> {
                try (final var upstream = server.accept()) {
                    assertEquals(17, readByte(upstream));
                    upstream.write(ByteBuffer.wrap(new byte[] {23}));
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    assertEquals(-1, upstream.read(ByteBuffer.allocate(1)));
                }
                return null;
            });
            try {
                client.write(ByteBuffer.wrap(new byte[] {17}));
                assertEquals(23, readByte(client));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(relay.resourcesDrained());
                final var endpoint = relay.socket();
                retire(relay);
                retire(relay);
                release.countDown();
                peer.get(5, TimeUnit.SECONDS);
                awaitDrained(relay);
                assertFalse(Files.exists(endpoint));
                assertFalse(Files.exists(endpoint.getParent()));
                assertEquals("not relay owned", Files.readString(sibling));
                assertTrue(Files.isDirectory(home));
                assertEquals(-1, client.read(ByteBuffer.allocate(1)));
                assertThrows(IOException.class, () -> connect(relay));
                retire(relay);
                assertTrue(relay.resourcesDrained());
                // The bytes above deliberately are not a Git protocol exchange or an effect receipt.
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void replacedEndpointCannotBeDeletedOrProveDrain() throws Exception {
        try (final var server = upstream();
                final var relay = relay(server)) {
            final var endpoint = relay.socket();
            final var original = endpoint.resolveSibling("original");
            Files.move(endpoint, original);
            try (final var replacement = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                replacement.bind(UnixDomainSocketAddress.of(endpoint));
                retire(relay);
                retire(relay);
                assertFalse(relay.resourcesDrained());
                assertTrue(Files.exists(endpoint));
                assertTrue(Files.exists(original));
                assertTrue(Files.isDirectory(endpoint.getParent()));
                // Even removing the replacement later cannot discharge sticky identity failure.
                Files.delete(endpoint);
                Files.move(original, endpoint);
                retire(relay);
                assertFalse(relay.resourcesDrained());
                assertTrue(Files.exists(endpoint));
            }
        }
    }

    @Test
    void replacedDirectoryCannotBeDeletedOrProveDrain() throws Exception {
        try (final var server = upstream();
                final var relay = relay(server)) {
            final var directory = relay.socket().getParent();
            final var retained = home.resolve("retained");
            Files.move(directory, retained);
            Files.createDirectory(directory);
            final var marker = Files.writeString(directory.resolve("marker"), "replacement");
            retire(relay);
            retire(relay);
            assertFalse(relay.resourcesDrained());
            assertEquals("replacement", Files.readString(marker));
            assertTrue(Files.exists(retained.resolve("bridge")));
        }
    }

    @Test
    void failedDirectoryUnlinkIsStickyNotFabricatedDrain() throws Exception {
        try (final var server = upstream();
                final var relay = relay(server)) {
            final var extra = Files.writeString(relay.socket().resolveSibling("extra"), "held");
            retire(relay);
            assertFalse(relay.resourcesDrained());
            assertFalse(Files.exists(relay.socket()));
            assertTrue(Files.exists(extra));
            Files.delete(extra);
            retire(relay);
            assertFalse(relay.resourcesDrained());
            assertTrue(Files.isDirectory(relay.socket().getParent()));
        }
    }

    @Test
    void upstreamReadFailureDoesNotCreateCleanupDebt() throws Exception {
        try (final var server = upstream();
                final var relay = relay(server);
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var client = connect(relay)) {
            final var disconnected = new CountDownLatch(1);
            final var peer = executor.submit(() -> {
                try (final var upstream = server.accept()) {
                    assertEquals(31, readByte(upstream));
                    upstream.setOption(StandardSocketOptions.SO_LINGER, 0);
                }
                disconnected.countDown();
                return null;
            });
            client.write(ByteBuffer.wrap(new byte[] {31}));
            assertTrue(disconnected.await(5, TimeUnit.SECONDS));
            peer.get(5, TimeUnit.SECONDS);
            final var eof = executor.submit(() -> client.read(ByteBuffer.allocate(1)));
            assertEquals(-1, eof.get(5, TimeUnit.SECONDS));
            assertFalse(relay.resourcesDrained());
            retire(relay);
            awaitDrained(relay);
        }
    }

    @Test
    void concurrentConnectAndCloseCannotLeaveAnAcceptedChannelBehind() throws Exception {
        try (final var server = upstream();
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int attempt = 0; attempt < 64; attempt++) {
                try (final var relay = relay(server)) {
                    final var start = new CountDownLatch(1);
                    final var connected = new CountDownLatch(1);
                    final var release = new CountDownLatch(1);
                    final var connecting = executor.submit(() -> {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        try (final var client = connect(relay)) {
                            assertTrue(client.isConnected());
                            connected.countDown();
                            // Keep the caller-owned peer live during drain observation. A queued Unix
                            // connection need not have been accepted; only accepted handles are relay-owned.
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                        } catch (final IOException admissionClosed) {
                            // Closing the listener won the race.
                        }
                        return null;
                    });
                    try {
                        start.countDown();
                        assertTrue(connected.await(5, TimeUnit.SECONDS));
                        retire(relay);
                        awaitDrained(relay);
                    } finally {
                        release.countDown();
                    }
                    connecting.get(5, TimeUnit.SECONDS);
                    assertFalse(Files.exists(relay.socket().getParent()));
                }
            }
        }
    }

    // Explicit retirement is the operation under test; the enclosing resource is the cleanup backstop.
    private static void retire(final PrivateGitRelay relay) {
        relay.close();
    }

    private PrivateGitRelay relay(final ServerSocketChannel server) throws IOException {
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        return new PrivateGitRelay(home.toRealPath(), ((InetSocketAddress) server.getLocalAddress()).getPort());
    }

    private static ServerSocketChannel upstream() throws IOException {
        final var server = ServerSocketChannel.open();
        try {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            return server;
        } catch (final IOException | RuntimeException failure) {
            server.close();
            throw failure;
        }
    }

    private static SocketChannel connect(final PrivateGitRelay relay) throws IOException {
        return SocketChannel.open(UnixDomainSocketAddress.of(relay.socket()));
    }

    private static int readByte(final SocketChannel channel) throws IOException {
        final var buffer = ByteBuffer.allocate(1);
        assertEquals(1, channel.read(buffer));
        return Byte.toUnsignedInt(buffer.array()[0]);
    }

    private static void awaitDrained(final PrivateGitRelay relay) {
        // Same bounded observation pattern as EmbeddedGitProxyDrainTest; no production wait API.
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!relay.resourcesDrained() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue(relay.resourcesDrained(), "Owned relay resources did not positively terminate");
    }
}
