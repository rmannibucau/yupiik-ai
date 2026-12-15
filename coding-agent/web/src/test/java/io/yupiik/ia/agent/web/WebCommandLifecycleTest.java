/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.mcp.McpManager;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class WebCommandLifecycleTest {
    private static final Pattern PROC_FIELDS = Pattern.compile("\\s+");

    @Test
    void closesListenerAndHeartbeatWithoutClosingBorrowedScheduler() throws Exception {
        final var closed = new ArrayList<String>();
        final var failure = new AtomicReference<Throwable>();
        try (final var scheduler = new Heartbeats(null)) {
            final var command = command(0, scheduler, closed, Optional.empty(), false);
            final var running = Thread.ofVirtual().start(() -> {
                try {
                    command.run();
                } catch (final Throwable error) {
                    failure.set(error);
                }
            });
            try {
                assertTrue(scheduler.started.await(5, TimeUnit.SECONDS));
            } finally {
                command.close();
                running.join(5_000);
            }
            assertFalse(running.isAlive());
            assertNull(failure.get());
            command.close();
            assertEquals(List.of("broker", "sessions"), closed);
            assertTrue(scheduler.heartbeat.isCancelled());
            assertFalse(scheduler.isShutdown());
            assertEquals("usable", scheduler.submit(() -> "usable").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void startupFailureAfterBindingReleasesListenerAndSessions() throws Exception {
        assertStartupFailureReleasesListenerAndSessions(false);
    }

    @Test
    void startupFailureWithClosedConnectionReleasesListenerAndSessions() throws Exception {
        assertStartupFailureReleasesListenerAndSessions(true);
    }

    private void assertStartupFailureReleasesListenerAndSessions(final boolean serveRequest) throws Exception {
        final var assignedPort = new AtomicReference<Integer>();
        final var startupFailure = new IllegalStateException("simulated startup output failure");
        final var closed = new ArrayList<String>();
        try (final var scheduler = new Heartbeats(null);
                final var output = new PrintStream(OutputStream.nullOutputStream()) {
                    @Override
                    public void println(final String message) {
                        final var prefix = "web UI listening on ";
                        assertTrue(message.startsWith(prefix), message);
                        final var port =
                                URI.create(message.substring(prefix.length())).getPort();
                        assertTrue(port > 0, message);
                        assertNull(assignedPort.getAndSet(port));
                        // Negative control: reuse must not hide an actually live listener.
                        assertThrows(BindException.class, () -> assertReusableBind(port));
                        if (serveRequest) {
                            requestServerClose(port);
                        }
                        throw startupFailure;
                    }
                }) {
            // The command, not a temporary socket, asks the server to allocate its port.
            final var command = command(0, scheduler, closed, Optional.empty(), false, new Stdout(output));
            assertSame(startupFailure, assertThrows(IllegalStateException.class, command::run));
            command.close();
            assertEquals(List.of("broker", "sessions"), closed);
            assertTrue(assignedPort.get() != null && assignedPort.get() > 0);
            assertListenerReleased(assignedPort.get());
            assertTrue(scheduler.heartbeat.isCancelled());
            assertFalse(scheduler.isShutdown());
            assertEquals("usable", scheduler.submit(() -> "usable").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void schedulerRejectionDuringStartupClosesResourcesBeforeBanner() throws Exception {
        final var closed = new ArrayList<String>();
        final var banner = new AtomicReference<String>();
        try (final var scheduler = new Heartbeats(() -> {});
                final var output = new PrintStream(OutputStream.nullOutputStream()) {
                    @Override
                    public void println(final String message) {
                        banner.set(message);
                    }
                }) {
            final var command = command(0, scheduler, closed, Optional.empty(), false, new Stdout(output));
            final var failure = assertThrows(RejectedExecutionException.class, command::run);
            assertEquals("simulated scheduler failure", failure.getMessage());
            assertNull(banner.get());
            assertNull(scheduler.heartbeat);
            command.close();
            assertEquals(List.of("broker", "sessions"), closed);
            assertFalse(scheduler.isShutdown());
            assertEquals("usable", scheduler.submit(() -> "usable").get(5, TimeUnit.SECONDS));
        }
    }

    private void assertListenerReleased(final int port) throws IOException {
        try {
            assertReusableBind(port);
        } catch (final IOException error) {
            try {
                error.addSuppressed(new IOException(listenerDiagnostics(port)));
            } catch (final Throwable unavailable) {
                // Best-effort diagnostics must never replace the original bind/close exception.
            }
            throw error;
        }
    }

    private String listenerDiagnostics(final int port) {
        final var diagnostic = new StringBuilder("Post-close reusable bind failed: port=")
                .append(port)
                .append(" pid=")
                .append(ProcessHandle.current().pid())
                .append("; bounded, non-atomic /proc snapshot (TCP states: 0A=LISTEN, 06=TIME_WAIT)\n");
        for (final var table : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
            diagnostic.append(table).append(':').append('\n');
            try (final var input = Files.newInputStream(Path.of(table))) {
                // Cap both input and output; never poll or retry a contested bind.
                final var bytes = input.readNBytes(256 * 1024);
                final var lines =
                        new String(bytes, StandardCharsets.US_ASCII).lines().iterator();
                int matches = 0;
                while (lines.hasNext() && matches < 32) {
                    final var line = lines.next();
                    final var fields = PROC_FIELDS.split(line.trim());
                    if (fields.length > 9 && fields[1].endsWith(":" + String.format("%04X", port))) {
                        diagnostic
                                .append("local=")
                                .append(fields[1])
                                .append(" remote=")
                                .append(fields[2])
                                .append(" state=")
                                .append(fields[3])
                                .append(" inode=")
                                .append(fields[9])
                                .append('\n');
                        matches++;
                    }
                }
                diagnostic
                        .append("matches=")
                        .append(matches)
                        .append(" (max 32; input max 262144 bytes; at cap=")
                        .append(bytes.length == 256 * 1024)
                        .append(")\n");
            } catch (final IOException | RuntimeException unavailable) {
                diagnostic
                        .append("unavailable: ")
                        .append(unavailable.getClass().getSimpleName())
                        .append('\n');
            }
        }
        diagnostic.append("/proc/self/fd socket identities (max 1024 entries):\n");
        try (final var descriptors = Files.newDirectoryStream(Path.of("/proc/self/fd"))) {
            int scanned = 0;
            int sockets = 0;
            for (final var descriptor : descriptors) {
                if (scanned++ == 1024) {
                    break;
                }
                try {
                    final var target = Files.readSymbolicLink(descriptor).toString();
                    if (target.startsWith("socket:[")) {
                        diagnostic
                                .append(descriptor.getFileName())
                                .append(" -> ")
                                .append(target)
                                .append('\n');
                        sockets++;
                    }
                } catch (final IOException | RuntimeException unavailable) {
                    // Descriptors can close during this non-atomic snapshot.
                    diagnostic.append(descriptor.getFileName()).append(" -> unavailable\n");
                }
            }
            diagnostic
                    .append("scanned=")
                    .append(Math.min(scanned, 1024))
                    .append(" sockets=")
                    .append(sockets)
                    .append(" capped=")
                    .append(scanned > 1024)
                    .append('\n');
        } catch (final IOException | RuntimeException unavailable) {
            diagnostic
                    .append("unavailable: ")
                    .append(unavailable.getClass().getSimpleName())
                    .append('\n');
        }
        return diagnostic.toString();
    }

    private void assertReusableBind(final int port) throws IOException {
        try (final var rebound = new ServerSocket()) {
            // Match the JRE HTTP listener's reuse policy: TIME_WAIT is not a leaked listener.
            // SO_REUSEADDR (not SO_REUSEPORT) still rejects a live listener, checked before failure.
            rebound.setReuseAddress(true);
            rebound.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1);
            assertEquals(port, rebound.getLocalPort());
        }
    }

    private void requestServerClose(final int port) {
        try (final var client = new Socket(InetAddress.getLoopbackAddress(), port)) {
            client.setSoTimeout(5_000);
            client.getOutputStream()
                    .write(("GET /missing.css HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            // Read through EOF before closing the client: the server is the active TCP closer,
            // leaving a closed connection on its port without leaving a listener open.
            final var response = new String(client.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.startsWith("HTTP/1.1 404"), response);
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    @Test
    void brokerDestructionFailureStillClosesSessions() {
        final var closed = new ArrayList<String>();
        try (final var scheduler = new Heartbeats(null)) {
            final var command = command(0, scheduler, closed, Optional.empty(), true);
            assertThrows(IllegalStateException.class, command::close);
            command.close();
            assertEquals(List.of("broker", "sessions"), closed);
            assertFalse(scheduler.isShutdown());
        }
    }

    @Test
    void concurrentCloseCannotMissResourcesPublishedByStartup() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var failure = new AtomicReference<Throwable>();
        final var closed = new ArrayList<String>();
        final var customization = new WebServerCustomization() {
            @Override
            public void validate(final WebCommand.WebConf conf) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("startup barrier timed out");
                    }
                } catch (final InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            }

            @Override
            public Response reject(final Request request) {
                return null;
            }
        };
        try (final var scheduler = new Heartbeats(null)) {
            final var command = command(0, scheduler, closed, Optional.of(customization), false);
            final var running = Thread.ofVirtual().start(() -> {
                try {
                    command.run();
                } catch (final Throwable error) {
                    failure.set(error);
                }
            });
            Thread closing = null;
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                closing = Thread.ofVirtual().start(command::close);
            } finally {
                release.countDown();
                if (closing != null) {
                    closing.join(5_000);
                    assertFalse(closing.isAlive());
                } else {
                    command.close();
                }
                running.join(5_000);
            }
            assertFalse(running.isAlive());
            assertNull(failure.get());
            assertTrue(scheduler.heartbeat.isCancelled());
            assertEquals(List.of("broker", "sessions"), closed);
        }
    }

    private WebCommand command(
            final int port,
            final Heartbeats scheduler,
            final List<String> closed,
            final Optional<WebServerCustomization> customization,
            final boolean failBroker) {
        return command(
                port,
                scheduler,
                closed,
                customization,
                failBroker,
                new Stdout(new PrintStream(OutputStream.nullOutputStream())));
    }

    private WebCommand command(
            final int port,
            final Heartbeats scheduler,
            final List<String> closed,
            final Optional<WebServerCustomization> customization,
            final boolean failBroker,
            final Stdout stdout) {
        final var broker = new SseBroker(null) {
            @Override
            public void close() {
                closed.add("broker");
                if (failBroker) {
                    throw new IllegalStateException("broker close failed");
                }
            }
        };
        final var sessions = new WebSessionManager(null, null, null, null, null, null, null, broker, null, null) {
            @Override
            public void close() {
                closed.add("sessions");
            }
        };
        final var mcp = new McpManager(null, null, List.of(), null, null) {
            @Override
            public void start() {
                // No integrations or model providers are needed for listener lifecycle tests.
            }
        };
        return new WebCommand(
                new WebCommand.WebConf("127.0.0.1", port, false, true, false, List.of(), 1024),
                broker,
                sessions,
                new WebRestoreSessions(),
                null,
                null,
                scheduler,
                mcp,
                new WebServerCustomization.Selection(customization),
                stdout);
    }

    private static final class Heartbeats extends ScheduledThreadPoolExecutor {
        private final CountDownLatch started = new CountDownLatch(1);
        private final Runnable beforeRejection;
        private volatile ScheduledFuture<?> heartbeat;

        private Heartbeats(final Runnable beforeRejection) {
            super(1);
            this.beforeRejection = beforeRejection;
            setRemoveOnCancelPolicy(true);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                final Runnable command, final long initialDelay, final long period, final TimeUnit unit) {
            if (beforeRejection != null) {
                beforeRejection.run();
                throw new RejectedExecutionException("simulated scheduler failure");
            }
            heartbeat = super.scheduleAtFixedRate(command, initialDelay, period, unit);
            started.countDown();
            return heartbeat;
        }
    }
}
