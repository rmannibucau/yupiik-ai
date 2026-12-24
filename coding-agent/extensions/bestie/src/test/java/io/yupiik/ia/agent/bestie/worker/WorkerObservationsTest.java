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
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.YcaEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WorkerObservationsTest {
    private static final String SESSION = "s0123456789abcdef";
    private static final String TURN = "11111111-1111-1111-1111-111111111111";
    private static final String REQUEST = "22222222-2222-2222-2222-222222222222";
    private static final WorkerObservations.Correlation CORRELATION =
            new WorkerObservations.Correlation("a".repeat(64), "b".repeat(64), 3);

    @Test
    void closedBinaryProjectionRejectsUnknownEnumsTrailingFieldsTruncationAndOversizedFrames() throws Exception {
        final var item = WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION);
        final var bytes = WorkerObservations.encode(item);
        assertEquals(item, WorkerObservations.decode(bytes));
        final var unknown = bytes.clone();
        unknown[0] = (byte) 127;
        assertThrows(IOException.class, () -> WorkerObservations.decode(unknown));
        final var severity = bytes.clone();
        severity[severity.length - 25] = 127;
        assertThrows(IOException.class, () -> WorkerObservations.decode(severity));
        assertThrows(IOException.class, () -> WorkerObservations.decode(Arrays.copyOf(bytes, bytes.length - 1)));
        assertThrows(IOException.class, () -> WorkerObservations.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        for (final var size : new int[] {0, -1, WorkerObservations.MAX_FRAME + 1, Integer.MAX_VALUE}) {
            final var frame = new ByteArrayOutputStream();
            try (final var out = new DataOutputStream(frame)) {
                out.writeInt(size);
            }
            assertThrows(
                    IOException.class,
                    () -> WorkerObservations.readFrame(
                            new DataInputStream(new ByteArrayInputStream(frame.toByteArray()))));
        }
        assertThrows(
                IOException.class,
                () -> WorkerObservations.writeFrame(
                        new DataOutputStream(new ByteArrayOutputStream()), new byte[WorkerObservations.MAX_FRAME + 1]));
    }

    @Test
    void classifiedFailuresUseOneStableAllowlistedByteAndLegacyFramesStillDecode() throws Exception {
        final var unclassified = provider(true, 3, 100);
        final var legacy = WorkerObservations.encode(unclassified);
        assertNull(WorkerObservations.decode(legacy).failure());
        assertEquals(unclassified, WorkerObservations.decode(legacy));

        final var failures = List.of(
                Failure.AUTH_REQUIRED,
                Failure.REQUEST_SETUP,
                Failure.TRANSPORT,
                Failure.HTTP_AUTH,
                Failure.HTTP_REJECTED,
                Failure.HTTP_THROTTLED,
                Failure.HTTP_SERVER,
                Failure.RESPONSE_PROTOCOL,
                Failure.BUDGET_DENIED,
                Failure.UNKNOWN);
        for (int i = 0; i < failures.size(); i++) {
            final var extended = withTrailer(legacy, i + 1);
            final var classified = WorkerObservations.decode(extended);
            assertEquals(failures.get(i), classified.failure());
            assertArrayEquals(extended, WorkerObservations.encode(classified));
        }

        for (final var invalid : new int[] {0, 11, 255}) {
            assertThrows(IOException.class, () -> WorkerObservations.decode(withTrailer(legacy, invalid)));
        }
        assertThrows(IOException.class, () -> WorkerObservations.decode(withTrailer(withTrailer(legacy, 1), 2)));
        for (final var nonFailure : List.of(
                WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION),
                turn(true),
                provider(false, 0, 0),
                provider(true, 1, 100),
                provider(true, 2, 100))) {
            final var bytes = WorkerObservations.encode(nonFailure);
            assertThrows(IOException.class, () -> WorkerObservations.decode(withTrailer(bytes, 1)));
        }
    }

    private static byte[] withTrailer(final byte[] bytes, final int code) {
        final var extended = Arrays.copyOf(bytes, bytes.length + 1);
        extended[bytes.length] = (byte) code;
        return extended;
    }

    @Test
    void fieldsAreOpaqueLineageClosedEnumsAndBoundedNumbersNotArbitraryLabelsOrContent() {
        assertFalse(new WorkerObservations.Auth(
                        "attempt-secret", "boot-secret", 3, "credential-secret", 123, "process-secret")
                .toString()
                .contains("secret"));
        for (final var invalid :
                List.of("/private/workspace", "s" + "a".repeat(128), "session-secret", "sabcdef\nsecret")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> WorkerObservations.session(WorkerObservations.Kind.OPENED, invalid));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerObservations.Item(
                        WorkerObservations.Kind.TURN,
                        SESSION,
                        "prompt-secret",
                        null,
                        false,
                        false,
                        false,
                        0,
                        0,
                        0,
                        0,
                        0,
                        null,
                        null,
                        0,
                        -1,
                        -1));
        assertThrows(IllegalArgumentException.class, () -> provider(false, 0, -1));
        assertThrows(IllegalArgumentException.class, () -> provider(true, 4, 1));
        assertThrows(IllegalArgumentException.class, () -> provider(true, 1, Long.MAX_VALUE));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerObservations.Item(
                        WorkerObservations.Kind.USAGE,
                        SESSION,
                        null,
                        null,
                        false,
                        false,
                        false,
                        0,
                        0,
                        0,
                        0,
                        0,
                        new Usage(-1, 0, 0),
                        null,
                        0,
                        -1,
                        -1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerObservations.Item(
                        WorkerObservations.Kind.LOG,
                        SESSION,
                        TURN,
                        null,
                        false,
                        false,
                        false,
                        0,
                        0,
                        0,
                        0,
                        0,
                        null,
                        WorkerObservations.Severity.ERROR,
                        0,
                        -1,
                        -1));
    }

    @Test
    void ownerReconstructsImmutableCoreFactsAndOwnCorrelationWithoutHookReplay() {
        final var received = new ArrayList<WorkerObservations.Received>();
        final var receiver = new WorkerObservationReceiver(CORRELATION, received::add);
        assertFalse(receiver.accept(turn(false), 1)); // no session authorization yet
        assertTrue(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.CREATED, SESSION), 1));
        assertTrue(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION), 1));
        assertTrue(receiver.accept(turn(false), 1));
        assertTrue(receiver.accept(provider(false, 0, 0), 1));
        assertTrue(receiver.accept(provider(true, 1, 100), 1));
        assertTrue(receiver.accept(turn(true), 1));
        assertTrue(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.CLOSED, SESSION), 1));
        assertFalse(receiver.accept(turn(false), 1));
        assertTrue(received.stream().allMatch(event -> event.correlation().equals(CORRELATION)));
        final var provider = received.stream()
                .map(WorkerObservations.Received::observation)
                .filter(ProviderRequestObservation.class::isInstance)
                .map(ProviderRequestObservation.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals("worker", provider.providerId());
        assertEquals("worker", provider.model());
        assertNotEquals(REQUEST, provider.requestId(), "Owner namespaces worker lineage by its own attempt");
        assertDoesNotThrow(() -> UUID.fromString(provider.requestId()));
        final var emitter = new TestBestieEmitter();
        received.forEach(event -> WorkerObservationReceiver.emit(emitter, event));
        assertEquals(
                7,
                emitter.events().stream()
                        .filter(WorkerObservations.Received.class::isInstance)
                        .count());
        assertEquals(
                1,
                emitter.events().stream()
                        .filter(SessionCreated.class::isInstance)
                        .count());
        assertEquals(
                2,
                emitter.events().stream()
                        .filter(TurnObservation.class::isInstance)
                        .count());
        assertEquals(
                2,
                emitter.events().stream()
                        .filter(ProviderRequestObservation.class::isInstance)
                        .count());
        assertTrue(emitter.events().stream().noneMatch(YcaEvent.class::isInstance));
    }

    @Test
    void duplicateUnknownOrMismatchedLineageAndRateExcessAreDropped() {
        final var received = new ArrayList<WorkerObservations.Received>();
        final var receiver = new WorkerObservationReceiver(CORRELATION, received::add);
        assertTrue(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION), 1));
        assertFalse(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION), 1));
        assertFalse(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, "sdeadbeef"), 1));
        assertFalse(receiver.accept(turn(true), 1));
        assertFalse(receiver.accept(provider(false, 0, 0), 1));
        assertTrue(receiver.accept(turn(false), 1));
        assertFalse(receiver.accept(turn(false), 1));
        assertTrue(receiver.accept(turn(true), 1));
        assertFalse(receiver.accept(turn(true), 1));
        assertFalse(receiver.accept(turn(false), 1));
        for (int i = 0; i < WorkerObservations.PER_SECOND; i++) {
            receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION), 1);
        }
        assertTrue(receiver.rateExceeded());
        assertFalse(receiver.accept(WorkerObservations.session(WorkerObservations.Kind.CLOSED, SESSION), 1));
        assertTrue(
                receiver.accept(WorkerObservations.session(WorkerObservations.Kind.CLOSED, SESSION), 1_000_000_001L));
        assertFalse(receiver.rateExceeded());
    }

    @Test
    void queueIsCappedAndDropIsObservableWithoutWaitingForConsumers() {
        final var queue = new ObservationQueue<Integer>();
        for (int i = 0; i < WorkerObservations.QUEUE_CAPACITY; i++) {
            assertTrue(queue.offer(i));
        }
        assertFalse(queue.offer(999));
        assertEquals(1, queue.dropped());
        for (int i = 0; i < WorkerObservations.QUEUE_CAPACITY; i++) {
            assertEquals(i, queue.poll());
        }
        assertNull(queue.poll());
        assertTrue(queue.offer(5));
        queue.clear();
        assertNull(queue.poll());
    }

    @Test
    void correlationObserverFailureDoesNotSuppressCoreFactOrEscapeDelivery() {
        final var delivered = new ArrayList<Object>();
        final var emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                if (event instanceof WorkerObservations.Received) {
                    throw new IllegalStateException("not-exported-secret");
                }
                delivered.add(event);
            }
        });
        final var fact = new SessionCreated(SESSION);
        assertDoesNotThrow(() ->
                WorkerObservationReceiver.emit(emitter, new WorkerObservations.Received(CORRELATION, SESSION, fact)));
        assertEquals(List.of(fact), delivered);
    }

    @Test
    void timedFactsCannotOmitTheirSourceTimestamp() {
        for (final var item : List.of(turn(false), provider(false, 0, 0))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new WorkerObservations.Item(
                            item.kind(),
                            item.session(),
                            item.turn(),
                            item.request(),
                            item.auxiliary(),
                            item.completed(),
                            item.resumed(),
                            item.outcome(),
                            item.duration(),
                            item.attempts(),
                            item.waits(),
                            item.waitMillis(),
                            item.usage(),
                            item.severity(),
                            0,
                            item.measuredWaitNanos(),
                            item.firstOutputNanos()));
        }
    }

    @Test
    void sourceTimesMeasuredWaitsAndFirstOutputSurviveTheClosedProjectionAndIdsAreNeverRaw() throws Exception {
        final var time = Instant.now().toEpochMilli();
        final var item = new WorkerObservations.Item(
                WorkerObservations.Kind.PROVIDER,
                SESSION,
                TURN,
                REQUEST,
                true,
                true,
                false,
                1,
                1000,
                2,
                1,
                5,
                new Usage(2, 1, 3),
                null,
                time,
                100,
                500);
        assertEquals(item, WorkerObservations.decode(WorkerObservations.encode(item)));
        final var received = new ArrayList<WorkerObservations.Received>();
        final var receiver = new WorkerObservationReceiver(CORRELATION, received::add);
        receiver.accept(WorkerObservations.session(WorkerObservations.Kind.OPENED, SESSION), 1);
        receiver.accept(turn(false), 1);
        receiver.accept(provider(false, 0, 0), 1);
        assertTrue(receiver.accept(item, 1));
        final var reconstructed = assertInstanceOf(
                ProviderRequestObservation.class, received.getLast().observation());
        assertEquals(time, reconstructed.occurredAt().toEpochMilli());
        assertEquals(100, reconstructed.measuredWaitNanos());
        assertEquals(500, reconstructed.firstOutputNanos());
        assertFalse(received.toString().contains(SESSION));
        assertFalse(received.toString().contains(TURN));
        assertFalse(received.toString().contains(REQUEST));
        assertNotEquals(
                WorkerObservations.sessionId(CORRELATION, SESSION),
                WorkerObservations.sessionId(
                        new WorkerObservations.Correlation("a".repeat(64), "c".repeat(64), 3), SESSION));
    }

    private WorkerObservations.Item turn(final boolean completed) {
        return new WorkerObservations.Item(
                WorkerObservations.Kind.TURN,
                SESSION,
                TURN,
                null,
                false,
                completed,
                false,
                completed ? 1 : 0,
                completed ? 100 : 0,
                0,
                0,
                0,
                null,
                null,
                Instant.now().toEpochMilli(),
                -1,
                -1);
    }

    private WorkerObservations.Item provider(final boolean completed, final int outcome, final long duration) {
        return new WorkerObservations.Item(
                WorkerObservations.Kind.PROVIDER,
                SESSION,
                TURN,
                REQUEST,
                true,
                completed,
                false,
                outcome,
                duration,
                completed ? 2 : 0,
                completed ? 1 : 0,
                completed ? 10 : 0,
                completed ? new Usage(5, 2, 7) : null,
                null,
                Instant.now().toEpochMilli(),
                -1,
                -1);
    }
}
