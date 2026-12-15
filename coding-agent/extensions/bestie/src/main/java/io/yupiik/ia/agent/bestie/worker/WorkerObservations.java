/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.Usage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.regex.Pattern;

/** Independent, closed binary observation contract. Never encode an event, hook or control record. */
public final class WorkerObservations {
    public static final int MAX_FRAME = 1024;
    public static final int QUEUE_CAPACITY = 256;
    public static final int PER_SECOND = 64;
    private static final Pattern SESSION = Pattern.compile("s[0-9a-f]{1,127}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final int FAILED_PROVIDER_OUTCOME = ProviderRequestObservation.Outcome.FAILED.ordinal() + 1;

    private WorkerObservations() {}

    public enum Kind {
        CREATED,
        OPENED,
        CLOSED,
        TURN,
        PROVIDER,
        USAGE,
        LOG
    }

    public enum Severity {
        DEBUG,
        INFO,
        WARNING,
        ERROR
    }

    /** Auth is transport-only and must never be emitted, logged or retained in a queued item. */
    public record Auth(String attempt, String boot, long generation, String credential, long pid, String processStart) {
        @Override
        public String toString() {
            return "WorkerObservationAuthentication[redacted]";
        }
    }

    public record Correlation(String runId, String workerId, long generation) {}
    /** Owner-owned correlation plus the reconstructed immutable observation (no wire authentication). */
    public record Received(Correlation correlation, String sessionId, Object observation) {}
    /** No YcaEvent: replaying hooks in the owner would execute them a second time. */
    public record Session(String sessionId, Kind phase) {}
    /** Metadata only. The message, parameters, logger/source names and thrown exception are never read. */
    public record Log(String sessionId, Severity severity) {}

    public record Item(
            Kind kind,
            String session,
            String turn,
            String request,
            boolean auxiliary,
            boolean completed,
            boolean resumed,
            int outcome,
            long duration,
            int attempts,
            int waits,
            long waitMillis,
            Usage usage,
            Severity severity,
            long occurredAtMillis,
            long measuredWaitNanos,
            long firstOutputNanos,
            Failure failure) {
        public Item(
                final Kind kind,
                final String session,
                final String turn,
                final String request,
                final boolean auxiliary,
                final boolean completed,
                final boolean resumed,
                final int outcome,
                final long duration,
                final int attempts,
                final int waits,
                final long waitMillis,
                final Usage usage,
                final Severity severity,
                final long occurredAtMillis,
                final long measuredWaitNanos,
                final long firstOutputNanos) {
            this(
                    kind,
                    session,
                    turn,
                    request,
                    auxiliary,
                    completed,
                    resumed,
                    outcome,
                    duration,
                    attempts,
                    waits,
                    waitMillis,
                    usage,
                    severity,
                    occurredAtMillis,
                    measuredWaitNanos,
                    firstOutputNanos,
                    null);
        }

        public Item {
            if (kind == null
                    || session == null
                    || !SESSION.matcher(session).matches()
                    || (turn != null && !UUID.matcher(turn).matches())
                    || (request != null && !UUID.matcher(request).matches())
                    || duration < 0
                    || duration > 604_800_000_000_000L
                    || attempts < 0
                    || attempts > 1_000_000
                    || waits < 0
                    || waits > 1_000_000
                    || waitMillis < 0
                    || waitMillis > 604_800_000L
                    || (occurredAtMillis != 0
                            && (occurredAtMillis < 946_684_800_000L || occurredAtMillis > 4_102_444_800_000L))
                    || measuredWaitNanos < -1
                    || measuredWaitNanos > 604_800_000_000_000L
                    || firstOutputNanos < -1
                    || firstOutputNanos > 604_800_000_000_000L
                    || (kind != Kind.TURN && kind != Kind.PROVIDER && occurredAtMillis != 0)
                    || ((kind == Kind.TURN || kind == Kind.PROVIDER) && occurredAtMillis == 0)
                    || (kind != Kind.PROVIDER && (measuredWaitNanos != -1 || firstOutputNanos != -1))
                    || (failure != null
                            && (kind != Kind.PROVIDER || !completed || outcome != FAILED_PROVIDER_OUTCOME))) {
                throw new IllegalArgumentException("Invalid observation");
            }
            if (kind == Kind.TURN
                    ? turn == null
                            || request != null
                            || auxiliary
                            || attempts != 0
                            || waits != 0
                            || waitMillis != 0
                            || usage != null
                            || severity != null
                            || outcome < 0
                            || outcome > 4
                            || (!completed && (outcome != 0 || duration != 0))
                            || (completed && outcome == 0)
                    : kind == Kind.PROVIDER
                            ? request == null
                                    || resumed
                                    || severity != null
                                    || outcome < 0
                                    || outcome > 3
                                    || (!completed
                                            && (outcome != 0
                                                    || duration != 0
                                                    || attempts != 0
                                                    || waits != 0
                                                    || waitMillis != 0
                                                    || usage != null))
                                    || (completed && outcome == 0)
                                    || (!auxiliary && usage != null)
                            : kind == Kind.USAGE
                                    ? turn != null
                                            || request != null
                                            || auxiliary
                                            || completed
                                            || resumed
                                            || outcome != 0
                                            || duration != 0
                                            || attempts != 0
                                            || waits != 0
                                            || waitMillis != 0
                                            || usage == null
                                            || severity != null
                                    : turn != null
                                            || request != null
                                            || auxiliary
                                            || completed
                                            || resumed
                                            || outcome != 0
                                            || duration != 0
                                            || attempts != 0
                                            || waits != 0
                                            || waitMillis != 0
                                            || usage != null
                                            || ((kind == Kind.LOG) != (severity != null))) {
                throw new IllegalArgumentException("Invalid observation shape");
            }
            if (usage != null
                    && (usage.promptTokens() < 0
                            || usage.completionTokens() < 0
                            || usage.totalTokens() < 0
                            || usage.cacheReadTokens() < 0
                            || usage.cacheWriteTokens() < 0
                            || usage.reasoningTokens() < 0
                            || usage.generationTimeMs() < 0
                            || usage.generationTimeMs() > 604_800_000L
                            || usage.contextInputTokens() < 0
                            || usage.cacheReadTokens() > Integer.MAX_VALUE
                            || usage.cacheWriteTokens() > Integer.MAX_VALUE)) {
                throw new IllegalArgumentException("Invalid observation usage");
            }
        }
    }

    /** Never export a worker-controlled ID verbatim, even when its syntax resembles a generated ID. */
    public static String sessionId(final Correlation correlation, final String workerSession) {
        return "s"
                + BestieEvents.id(correlation.runId() + ":" + correlation.workerId() + ":" + correlation.generation()
                        + ":" + workerSession);
    }

    public static Item session(final Kind kind, final String session) {
        return new Item(kind, session, null, null, false, false, false, 0, 0, 0, 0, 0, null, null, 0, -1, -1);
    }

    public static byte[] encode(final Item item) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var out = new DataOutputStream(bytes)) {
            out.writeByte(item.kind().ordinal());
            out.writeUTF(item.session());
            out.writeUTF(item.turn() == null ? "" : item.turn());
            out.writeUTF(item.request() == null ? "" : item.request());
            out.writeBoolean(item.auxiliary());
            out.writeBoolean(item.completed());
            out.writeBoolean(item.resumed());
            out.writeByte(item.outcome());
            out.writeLong(item.duration());
            out.writeInt(item.attempts());
            out.writeInt(item.waits());
            out.writeLong(item.waitMillis());
            out.writeBoolean(item.usage() != null);
            if (item.usage() != null) {
                final var u = item.usage();
                out.writeInt(u.promptTokens());
                out.writeInt(u.completionTokens());
                out.writeInt(u.totalTokens());
                out.writeLong(u.cacheReadTokens());
                out.writeLong(u.cacheWriteTokens());
                out.writeInt(u.reasoningTokens());
                out.writeLong(u.generationTimeMs());
                out.writeInt(u.contextInputTokens());
            }
            out.writeByte(item.severity() == null ? 0 : item.severity().ordinal() + 1);
            out.writeLong(item.occurredAtMillis());
            out.writeLong(item.measuredWaitNanos());
            out.writeLong(item.firstOutputNanos());
            // Only classified failures extend the original frame. No trailer means no classification.
            if (item.failure() != null) {
                out.writeByte(failureCode(item.failure()));
            }
        }
        return bytes.toByteArray();
    }

    public static Item decode(final byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_FRAME) {
            throw new IOException("Invalid observation frame");
        }
        try (final var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var kind = Kind.values()[in.readUnsignedByte()];
            final var session = in.readUTF();
            final var turn = in.readUTF();
            final var request = in.readUTF();
            final var auxiliary = flag(in);
            final var completed = flag(in);
            final var resumed = flag(in);
            final var outcome = in.readUnsignedByte();
            final var duration = in.readLong();
            final var attempts = in.readInt();
            final var waits = in.readInt();
            final var wait = in.readLong();
            final var usage = flag(in)
                    ? new Usage(
                            in.readInt(),
                            in.readInt(),
                            in.readInt(),
                            in.readLong(),
                            in.readLong(),
                            in.readInt(),
                            in.readLong(),
                            in.readInt())
                    : null;
            final var severity = in.readUnsignedByte();
            final var occurredAtMillis = in.readLong();
            final var measuredWaitNanos = in.readLong();
            final var firstOutputNanos = in.readLong();
            final var remaining = in.available();
            if (remaining > 1) {
                throw new IOException("Trailing observation fields");
            }
            final var failure = remaining == 0 ? null : decodeFailure(in.readUnsignedByte());
            return new Item(
                    kind,
                    session,
                    turn.isEmpty() ? null : turn,
                    request.isEmpty() ? null : request,
                    auxiliary,
                    completed,
                    resumed,
                    outcome,
                    duration,
                    attempts,
                    waits,
                    wait,
                    usage,
                    severity == 0 ? null : Severity.values()[severity - 1],
                    occurredAtMillis,
                    measuredWaitNanos,
                    firstOutputNanos,
                    failure);
        } catch (final RuntimeException invalid) {
            throw new IOException("Invalid observation", invalid);
        }
    }
    // Wire IDs are stable and independent of the order of the core enum.
    private static int failureCode(final Failure failure) {
        return switch (failure) {
            case AUTH_REQUIRED -> 1;
            case REQUEST_SETUP -> 2;
            case TRANSPORT -> 3;
            case HTTP_AUTH -> 4;
            case HTTP_REJECTED -> 5;
            case HTTP_THROTTLED -> 6;
            case HTTP_SERVER -> 7;
            case RESPONSE_PROTOCOL -> 8;
            case BUDGET_DENIED -> 9;
            case UNKNOWN -> 10;
        };
    }

    private static Failure decodeFailure(final int code) throws IOException {
        return switch (code) {
            case 1 -> Failure.AUTH_REQUIRED;
            case 2 -> Failure.REQUEST_SETUP;
            case 3 -> Failure.TRANSPORT;
            case 4 -> Failure.HTTP_AUTH;
            case 5 -> Failure.HTTP_REJECTED;
            case 6 -> Failure.HTTP_THROTTLED;
            case 7 -> Failure.HTTP_SERVER;
            case 8 -> Failure.RESPONSE_PROTOCOL;
            case 9 -> Failure.BUDGET_DENIED;
            case 10 -> Failure.UNKNOWN;
            default -> throw new IOException("Invalid observation failure code");
        };
    }

    private static boolean flag(final DataInputStream in) throws IOException {
        final var flag = in.readUnsignedByte();
        if (flag > 1) {
            throw new IOException("Invalid observation flag");
        }
        return flag == 1;
    }

    public static byte[] readFrame(final DataInputStream input) throws IOException {
        return readBody(input, input.readInt());
    }

    /** The authenticated connection may be idle; a partial frame still has a finite read deadline. */
    public static byte[] readFrame(final DataInputStream input, final int firstByte) throws IOException {
        return readBody(
                input,
                (firstByte << 24)
                        | (input.readUnsignedByte() << 16)
                        | (input.readUnsignedByte() << 8)
                        | input.readUnsignedByte());
    }

    private static byte[] readBody(final DataInputStream input, final int size) throws IOException {
        if (size <= 0 || size > MAX_FRAME) {
            throw new IOException("Invalid observation frame");
        }
        final var bytes = input.readNBytes(size);
        if (bytes.length != size) {
            throw new IOException("Truncated observation frame");
        }
        return bytes;
    }

    public static void writeFrame(final DataOutputStream output, final byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_FRAME) {
            throw new IOException("Invalid observation frame");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
        output.flush();
    }
}
