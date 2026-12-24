/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.events.YcaEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Timeout(15)
@Isolated("WorkerObservationBridge attaches a process-wide JUL handler")
class WorkerObservationBridgeTest {
    @TempDir
    private Path directory;

    private static final String SESSION = "s0123456789abcdef";
    private static final WorkerObservations.Correlation CORRELATION =
            new WorkerObservations.Correlation("a".repeat(64), "b".repeat(64), 3);

    @Test
    void sessionTurnProviderAndMetadataLogsReachOwnerEmitterWithoutAnyRawContent() throws Exception {
        final var emitter = new TestBestieEmitter();
        final var original = Set.of(Logger.getLogger("").getHandlers());
        final var bridge = new WorkerObservationBridge();
        try (final var journal = new JournalCapture();
                final var server = new WorkerObservationServer(
                        directory.resolve("obs.sock"),
                        emitter,
                        auth -> "c".repeat(64).equals(auth.credential()) ? CORRELATION : null)) {
            assertEquals(0, server.dropped(), "New owner transport has no dropped observations");
            try (final var scope = bridge.attach(launch("c".repeat(64)))) {
                assertNotNull(scope, "Attachment supplies the task-owned lifecycle scope");
                bridge.created(new SessionCreated(SESSION));
                bridge.opened(new SessionStartedEvent(null, SESSION, "private-session-key"));
                final var turn = UUID.randomUUID().toString();
                final var request = UUID.randomUUID().toString();
                bridge.turn(new TurnObservation(
                        SESSION, null, turn, false, TurnObservation.Phase.STARTED, null, 0, Instant.now()));
                bridge.provider(new ProviderRequestObservation(
                        request,
                        turn,
                        SESSION,
                        null,
                        "private-provider-secret",
                        "private-model-secret",
                        ProviderRequestObservation.Kind.AUXILIARY,
                        ProviderRequestObservation.Phase.STARTED,
                        null,
                        0,
                        0,
                        0,
                        0,
                        null,
                        Instant.now(),
                        0,
                        -1));
                bridge.provider(new ProviderRequestObservation(
                        request,
                        turn,
                        SESSION,
                        null,
                        "private-provider-secret",
                        "private-model-secret",
                        ProviderRequestObservation.Kind.AUXILIARY,
                        ProviderRequestObservation.Phase.COMPLETED,
                        ProviderRequestObservation.Outcome.FAILED,
                        1000,
                        2,
                        1,
                        5,
                        new Usage(4, 2, 6),
                        Instant.now(),
                        100,
                        500,
                        ProviderRequestObservation.Failure.AUTH_REQUIRED));
                final var capture = Arrays.stream(Logger.getLogger("").getHandlers())
                        .filter(handler -> !original.contains(handler))
                        .findFirst()
                        .orElseThrow();
                capture.publish(new LogRecord(Level.WARNING, "private-prompt-secret /private/path") {
                    @Override
                    public String getMessage() {
                        throw new AssertionError("Raw text must not be inspected");
                    }

                    @Override
                    public String getLoggerName() {
                        throw new AssertionError("Logger labels must not be inspected");
                    }

                    @Override
                    public Object[] getParameters() {
                        throw new AssertionError("Parameters must not be inspected");
                    }

                    @Override
                    public Throwable getThrown() {
                        throw new AssertionError("Errors must not be inspected");
                    }
                });
                bridge.usage(new AgentEvent.LlmRequestCompleted(
                        new Usage(7, 3, 10), "private-model-secret", 1, SESSION, Path.of("/private/path")));
                bridge.turn(new TurnObservation(
                        SESSION,
                        null,
                        turn,
                        false,
                        TurnObservation.Phase.COMPLETED,
                        TurnObservation.Outcome.FAILED,
                        2000,
                        Instant.now()));
                bridge.closed(new SessionEndedEvent(null, SESSION, "private-session-key"));
                await(() -> received(emitter) == 9);
                assertEquals(
                        1,
                        emitter.events().stream()
                                .filter(WorkerObservations.Received.class::isInstance)
                                .map(WorkerObservations.Received.class::cast)
                                .filter(event -> event.observation() instanceof WorkerObservations.Log)
                                .count());
                assertTrue(emitter.events().stream()
                        .filter(WorkerObservations.Received.class::isInstance)
                        .map(WorkerObservations.Received.class::cast)
                        .allMatch(event -> event.correlation().equals(CORRELATION)));
                assertTrue(emitter.events().stream().noneMatch(YcaEvent.class::isInstance));
                final var providerFacts = emitter.events().stream()
                        .filter(ProviderRequestObservation.class::isInstance)
                        .map(ProviderRequestObservation.class::cast)
                        .toList();
                assertEquals(2, providerFacts.size());
                assertNull(providerFacts.getFirst().failure());
                assertEquals(
                        ProviderRequestObservation.Failure.AUTH_REQUIRED,
                        providerFacts.getLast().failure());
                assertFalse(emitter.events().toString().contains("private-"));
                assertFalse(emitter.events().toString().contains("/private/path"));
                final var owner = " run=" + CORRELATION.runId() + " worker=" + CORRELATION.workerId() + " generation=3";
                // Other servers in the same test JVM also publish to this logger.
                final var ownerRecords = journal.records.stream()
                        .filter(record -> record.getMessage().contains(owner))
                        .toList();
                assertEquals(
                        Arrays.asList(
                                "Bestie worker SESSION_OPENED" + owner,
                                "Bestie worker PROVIDER_COMPLETED" + owner
                                        + " kind=AUXILIARY outcome=FAILED attempts=2 waits=1 requestedWaitMs=5"
                                        + " durationMs=0 failure=AUTH_REQUIRED",
                                "Bestie worker WORKER_WARNING" + owner + " (metadata only)",
                                "Bestie worker TURN_COMPLETED" + owner + " outcome=FAILED durationMs=0",
                                "Bestie worker SESSION_CLOSED" + owner),
                        ownerRecords.stream().map(LogRecord::getMessage).toList());
                assertEquals(
                        Arrays.asList(Level.INFO, Level.WARNING, Level.WARNING, Level.WARNING, Level.INFO),
                        ownerRecords.stream().map(LogRecord::getLevel).toList());
                assertTrue(ownerRecords.stream()
                        .allMatch(record -> record.getThrown() == null && record.getParameters() == null));
            }
            assertEquals(
                    original, Set.of(Logger.getLogger("").getHandlers()), "Task closure detaches the capture handler");
            final var count = received(emitter);
            bridge.created(new SessionCreated("sabcdef"));
            assertEquals(count, received(emitter), "Detached bridge does not enqueue events");
        }
    }

    @Test
    void rootLogsFromUnrelatedThreadsAreNotAttributedToTheInvocation() throws Exception {
        final var emitter = new TestBestieEmitter();
        final var bridge = new WorkerObservationBridge();
        final var invocationThreadId = Thread.currentThread().threadId();
        try (final var server =
                new WorkerObservationServer(directory.resolve("obs.sock"), emitter, auth -> CORRELATION)) {
            assertEquals(0, server.dropped(), "New owner transport has no dropped observations");
            try (final var scope = bridge.attach(launch("c".repeat(64)))) {
                assertNotNull(scope);
                bridge.opened(new SessionStartedEvent(null, SESSION, null));
                try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    executor.submit(() -> {
                                final var unrelated = new LogRecord(Level.WARNING, "Unrelated background log");
                                unrelated.setLongThreadID(invocationThreadId);
                                Logger.getLogger("").log(unrelated);
                            })
                            .get(2, TimeUnit.SECONDS);
                }
                final var owned = new LogRecord(Level.WARNING, "Invocation log");
                owned.setLongThreadID(Long.MAX_VALUE);
                Logger.getLogger("").log(owned);
                bridge.closed(new SessionEndedEvent(null, SESSION, null));
                // CLOSED is a FIFO delivery barrier: all preceding log offers have been processed.
                await(() -> emitter.events().stream()
                        .filter(WorkerObservations.Received.class::isInstance)
                        .map(WorkerObservations.Received.class::cast)
                        .anyMatch(event -> event.observation() instanceof WorkerObservations.Session session
                                && session.phase() == WorkerObservations.Kind.CLOSED));
                assertEquals(3, received(emitter), "Only OPENED, the invocation log and CLOSED are attributable");
                assertEquals(
                        1,
                        emitter.events().stream()
                                .filter(WorkerObservations.Received.class::isInstance)
                                .map(WorkerObservations.Received.class::cast)
                                .filter(event -> event.observation() instanceof WorkerObservations.Log)
                                .count());
            }
        }
    }

    @Test
    void failedTransportAndFullQueueCannotBlockEventOffersOrResourceClosure() {
        final var bridge = new WorkerObservationBridge();
        final var original = Set.of(Logger.getLogger("").getHandlers());
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            try (final var scope = bridge.attach(launch("c".repeat(64)))) {
                assertNotNull(scope, "Unavailable transport still supplies a closeable lifecycle scope");
                for (int i = 0; i < 10_000; i++) {
                    bridge.created(new SessionCreated(SESSION));
                }
            }
        });
        assertEquals(original, Set.of(Logger.getLogger("").getHandlers()));
    }

    @Test
    void forgedAuthenticationMalformedFramesAndRateFloodAreIsolatedFromAnotherConnection() throws Exception {
        final var emitter = new TestBestieEmitter();
        try (final var journal = new JournalCapture();
                final var server = new WorkerObservationServer(
                        directory.resolve("obs.sock"),
                        emitter,
                        auth -> "c".repeat(64).equals(auth.credential()) ? CORRELATION : null)) {
            assertEquals(0, server.dropped(), "New owner transport has no dropped observations");
            try (final var channel = connect();
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                writeAuth(output, "d".repeat(64));
                assertEof(channel);
            }
            assertEquals(0, received(emitter));
            try (final var channel = connect();
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                output.writeInt(WorkerObservations.MAX_FRAME + 1);
                output.flush();
                assertEof(channel);
            }
            try (final var channel = connect();
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                writeAuth(output, "c".repeat(64));
                WorkerObservations.writeFrame(output, new byte[] {(byte) 255});
                assertEof(channel);
            }
            try (final var scope = new WorkerObservationBridge().attach(launch("c".repeat(64)))) {
                assertNotNull(scope);
            }
            await(() -> journal.count("SESSION_NOT_OBSERVED") == 1);
            try (final var channel = connect();
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                writeAuth(output, "c".repeat(64));
                final var frame =
                        WorkerObservations.encode(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION));
                for (int i = 0; i < WorkerObservations.PER_SECOND + 1; i++) {
                    WorkerObservations.writeFrame(output, frame);
                }
                assertEof(channel);
            }
            final var bridge = new WorkerObservationBridge();
            try (final var scope = bridge.attach(launch("c".repeat(64)))) {
                assertNotNull(scope, "Healthy connection supplies its own lifecycle scope");
                bridge.opened(new SessionStartedEvent(null, "sabcdef", null));
                await(() -> emitter.events().stream()
                        .filter(WorkerObservations.Received.class::isInstance)
                        .map(WorkerObservations.Received.class::cast)
                        .anyMatch(event -> WorkerObservations.sessionId(CORRELATION, "sabcdef")
                                .equals(event.sessionId())));
            }
            assertEquals(1, journal.count("AUTH_REJECTED"), "Repeated bad handshakes are rate-limited");
            assertEquals(1, journal.count("FRAME_REJECTED"));
            assertEquals(1, journal.count("RATE_EXCEEDED"));
            assertTrue(journal.messages().stream()
                    .noneMatch(message -> message.contains("c".repeat(64))
                            || message.contains("d".repeat(64))
                            || message.contains(SESSION)
                            || message.contains(directory.toString())));
        }
    }

    @Test
    void listenerStartupFailureDoesNotPrintTheSocketPathOrException() {
        try (final var journal = new JournalCapture()) {
            final var path = directory.resolve("private-missing-directory").resolve("obs.sock");
            assertThrows(
                    IOException.class, () -> new WorkerObservationServer(path, new TestBestieEmitter(), a -> null));
            assertEquals(1, journal.count("LISTENER_UNAVAILABLE"));
            assertFalse(journal.messages().getFirst().contains(path.toString()));
            assertNull(journal.records.getFirst().getThrown());
        }
    }

    @Test
    void ownerDispatchWaitsWithoutATimerResumesOnObservationAndStopsWhileIdle() throws Exception {
        final var deliveries = new LinkedBlockingQueue<Thread>();
        final var emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                if (event instanceof WorkerObservations.Received) {
                    deliveries.add(Thread.currentThread());
                }
            }
        });
        final Thread dispatch;
        try (final var _ = new WorkerObservationServer(directory.resolve("obs.sock"), emitter, auth -> CORRELATION);
                final var channel = connect();
                final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
            writeAuth(output, "c".repeat(64));
            WorkerObservations.writeFrame(
                    output,
                    WorkerObservations.encode(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION)));
            dispatch = deliveries.poll(3, TimeUnit.SECONDS);
            assertNotNull(dispatch, "First observation must be delivered");
            await(() -> dispatch.getState() == Thread.State.WAITING, "Idle dispatch must wait without a timer");

            WorkerObservations.writeFrame(
                    output,
                    WorkerObservations.encode(WorkerObservations.session(WorkerObservations.Kind.CLOSED, SESSION)));
            assertSame(dispatch, deliveries.poll(3, TimeUnit.SECONDS), "An observation must wake idle dispatch");
            await(() -> dispatch.getState() == Thread.State.WAITING, "Dispatch must return to untimed idle waiting");
        }
        await(() -> !dispatch.isAlive(), "Closing the server must wake and stop idle dispatch");
    }

    @Test
    void ownerCloseHasFiniteDrainEvenWithAnUnresponsiveObserverAndPartialFrame() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var blocked = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                entered.countDown();
                try {
                    release.await();
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        final var server = new WorkerObservationServer(directory.resolve("obs.sock"), blocked, auth -> CORRELATION);
        try (final var channel = connect();
                final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
            writeAuth(output, "c".repeat(64));
            WorkerObservations.writeFrame(
                    output,
                    WorkerObservations.encode(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION)));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            output.writeInt(128);
            output.writeByte(1);
            output.flush();
            assertTimeoutPreemptively(Duration.ofSeconds(1), server::close);
            assertDisconnected(channel);
        } finally {
            release.countDown();
            server.close();
        }
    }

    private static final class JournalCapture extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(WorkerObservationJournal.class.getName());
        private final CopyOnWriteArrayList<LogRecord> records = new CopyOnWriteArrayList<>();

        private JournalCapture() {
            logger.addHandler(this);
        }

        private List<String> messages() {
            return records.stream().map(LogRecord::getMessage).toList();
        }

        private long count(final String code) {
            return messages().stream()
                    .filter(message -> message.startsWith("Bestie worker " + code))
                    .count();
        }

        @Override
        public void publish(final LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
        }
    }

    private WorkerProtocol.Launch launch(final String credential) {
        return new WorkerProtocol.Launch(
                1, directory.resolve("worker.sock").toString(), credential, "boot", "run", "attempt", 3, 1);
    }

    private SocketChannel connect() throws IOException {
        final var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        channel.connect(UnixDomainSocketAddress.of(directory.resolve("obs.sock")));
        return channel;
    }

    private void writeAuth(final DataOutputStream output, final String credential) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var auth = new DataOutputStream(bytes)) {
            auth.writeByte(1);
            auth.writeUTF("attempt");
            auth.writeUTF("boot");
            auth.writeLong(3);
            auth.writeUTF(credential);
            auth.writeLong(ProcessHandle.current().pid());
            auth.writeUTF(ProcessHandle.current()
                    .info()
                    .startInstant()
                    .map(Object::toString)
                    .orElse(""));
        }
        WorkerObservations.writeFrame(output, bytes.toByteArray());
    }

    private void assertEof(final SocketChannel channel) throws Exception {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertEquals(
                    -1,
                    executor.submit(() -> new DataInputStream(Channels.newInputStream(channel)).read())
                            .get(2, TimeUnit.SECONDS));
        }
    }

    private void assertDisconnected(final SocketChannel channel) throws Exception {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertEquals(
                    -1,
                    executor.submit(() -> {
                                try {
                                    return new DataInputStream(Channels.newInputStream(channel)).read();
                                } catch (final SocketException reset) {
                                    // Closing with an unread partial frame can reset the peer instead of sending EOF.
                                    // Only a reset is equivalent here; other socket failures remain test failures.
                                    assertEquals("Connection reset", reset.getMessage());
                                    return -1;
                                }
                            })
                            .get(2, TimeUnit.SECONDS));
        }
    }

    private long received(final TestBestieEmitter emitter) {
        return emitter.events().stream()
                .filter(WorkerObservations.Received.class::isInstance)
                .count();
    }

    private void await(final BooleanSupplier condition) throws InterruptedException {
        await(condition, "Owner delivery did not arrive within its bound");
    }

    private void await(final BooleanSupplier condition, final String message) throws InterruptedException {
        final var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
