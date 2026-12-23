/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding.InvocationIdentity;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget.ReservationDenied;
import io.yupiik.ia.agent.core.sandbox.TaskGitCapability;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/** Worker-side fencing and dispatch reservations. Transport loss is cancellation, never an offline grant. */
public final class WorkerControl implements AutoCloseable {
    private final JsonMapper mapper;
    private final WorkerProtocol.Launch launch;
    private final Clock clock;
    private final SocketChannel channel;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final ReentrantLock requests = new ReentrantLock();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<Runnable> cancellation = new AtomicReference<>(() -> {});
    private final ScheduledExecutorService heartbeat =
            Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private volatile Instant lease;
    private long sequence;
    private long revision;
    // Guarded by requests, like the control sequence and revision.
    private boolean scopeClosed;
    // ToolCallExecution reserves and dispatches synchronously on the invocation thread.
    // Another parallel tool must never borrow this invocation's charged reservation.
    private final ThreadLocal<String> toolReservation = new ThreadLocal<>();
    private volatile boolean completed;
    private WorkerObservationBridge observations;

    void observeWith(final WorkerObservationBridge bridge) {
        observations = bridge;
    }

    public void observeTurn(final TurnObservation.Result result) {
        if (observations != null) {
            observations.failedTurn(result);
        }
    }

    public WorkerControl(final JsonMapper mapper, final WorkerProtocol.Launch launch, final Clock clock) {
        this.mapper = mapper;
        this.launch = launch;
        this.clock = clock;
        if (launch.version() != 1) {
            throw new IllegalArgumentException("Unsupported worker launch version");
        }
        revision = launch.revision();
        try {
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.connect(UnixDomainSocketAddress.of(launch.socket()));
            input = new DataInputStream(Channels.newInputStream(channel));
            output = new DataOutputStream(Channels.newOutputStream(channel));
        } catch (final IOException failure) {
            heartbeat.shutdownNow();
            throw new UncheckedIOException("Worker control unavailable", failure);
        }
    }

    /** Register before constructing any provider/tool runtime; this consumes the single-use ticket. */
    public WorkerProtocol.Reply register() {
        final var reply = exchange(WorkerProtocol.Operation.REGISTER, null, 0, 0, null);
        heartbeat.scheduleAtFixedRate(
                () -> {
                    try {
                        if (!completed && !cancelled.get()) {
                            exchange(WorkerProtocol.Operation.HEARTBEAT, null, 0, 0, null);
                        }
                    } catch (final RuntimeException lost) {
                        revokeExecution();
                    }
                },
                Math.max(1, launch.control().heartbeatIntervalMillis()),
                Math.max(1, launch.control().heartbeatIntervalMillis()),
                TimeUnit.MILLISECONDS);
        // Revoke work without acquiring the request lock; the per-exchange timeout still closes
        // blocked reads, including during the bounded accounting-only grace.
        heartbeat.scheduleAtFixedRate(
                () -> {
                    if (!completed && lease != null && !clock.instant().isBefore(lease)) {
                        revokeExecution();
                    }
                },
                Math.max(1, launch.control().authorityCheckIntervalMillis()),
                Math.max(1, launch.control().authorityCheckIntervalMillis()),
                TimeUnit.MILLISECONDS);
        return reply;
    }

    public void onCancellation(final Runnable action) {
        final var invoked = new AtomicBoolean();
        final Runnable once = () -> {
            if (invoked.compareAndSet(false, true)) {
                action.run();
            }
        };
        cancellation.set(once);
        if (cancelled.get()) {
            once.run();
        }
    }

    public boolean cancelled() {
        if (lease != null && !clock.instant().isBefore(lease)) {
            revokeExecution();
        }
        return cancelled.get();
    }

    /** Non-secret identity is available only after successful registration, while launch authority is live. */
    public InvocationIdentity invocationIdentity() {
        requests.lock();
        try {
            if (lease == null || completed || cancelled()) {
                throw new SecurityException("Worker invocation identity unavailable");
            }
            final var process = ProcessHandle.current();
            return new InvocationIdentity(
                    launch.runId(),
                    launch.attempt(),
                    launch.generation(),
                    launch.boot(),
                    process.pid(),
                    process.info().startInstant().map(Object::toString).orElseThrow());
        } finally {
            requests.unlock();
        }
    }

    /** Invoke once per actual provider dispatch, including retries and fallbacks, before transmission. */
    public String reserveRequest(final long inputTokens, final long outputTokens) {
        final var id = UUID.randomUUID().toString();
        exchange(WorkerProtocol.Operation.REQUEST, id, inputTokens, outputTokens, null);
        return id;
    }

    public void settleRequest(final String operation, final long inputTokens, final long outputTokens) {
        exchange(WorkerProtocol.Operation.SETTLE, operation, inputTokens, outputTokens, null);
    }

    /** Denied tool attempts are charged too; call before checking the tool policy. */
    public void reserveTool() {
        toolReservation.remove();
        final var reservation = UUID.randomUUID().toString();
        exchange(WorkerProtocol.Operation.TOOL, reservation, 0, 0, null);
        toolReservation.set(reservation);
    }

    /** Authenticated controller classification only, never a remote-effect completion receipt. */
    public TaskGitCapability openGit(final String session, final java.util.function.Consumer<String> registerSecret) {
        final var reply = exchange(WorkerProtocol.Operation.GIT_OPEN, session, 0, 0, null);
        final var handoff = reply.git();
        if (!"git-opened".equals(reply.code())
                || handoff == null
                || !session.equals(handoff.session())
                || !("READ_ONLY_GIT_MEDIATION".equals(handoff.mediation())
                        || "MEDIATED_GIT_PUBLICATION".equals(handoff.mediation()))) {
            revoke();
            throw new SecurityException("Private Git handoff missing");
        }
        registerSecret.accept(handoff.password());
        final var basic = java.util.Base64.getEncoder()
                .encodeToString((handoff.username() + ":" + handoff.password())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        registerSecret.accept(basic);
        registerSecret.accept("Basic " + basic);
        try {
            return new TaskGitCapability(
                    session,
                    handoff.repositories(),
                    handoff.username(),
                    handoff.password(),
                    java.nio.file.Path.of(handoff.socket()),
                    handoff.port(),
                    switch (handoff.mediation()) {
                        case "READ_ONLY_GIT_MEDIATION" -> TaskGitCapability.Authority.READ_ONLY_GIT_MEDIATION;
                        case "MEDIATED_GIT_PUBLICATION" -> TaskGitCapability.Authority.MEDIATED_GIT_PUBLICATION;
                        default -> throw new SecurityException("Invalid private Git mediation");
                    });
        } catch (final RuntimeException failure) {
            closeGit(session);
            throw failure;
        }
    }

    public void closeGit(final String session) {
        try {
            exchange(WorkerProtocol.Operation.GIT_CLOSE, session, 0, 0, null);
        } catch (final RuntimeException revoked) {
            // No reconnect/reopen. Controller lifecycle and the bounded sweep independently revoke.
        }
    }

    public void complete(final WorkerProtocol.Completion completion) {
        exchange(WorkerProtocol.Operation.COMPLETE, null, 0, 0, completion);
        heartbeat.shutdownNow();
    }

    // Shared only with the launcher; not a session ID and never an input from the model.
    static final String STARTUP_SCOPE = "startup-no-task";

    /** Only report a startup failure from before any task resource or dispatch could be opened. */
    public void startupFailedBeforeTask(final RuntimeException failure) {
        try {
            exchange(
                    WorkerProtocol.Operation.RESOURCES_CLOSED,
                    STARTUP_SCOPE,
                    0,
                    0,
                    new WorkerProtocol.Completion(null, java.util.Map.of(), true, true));
        } catch (final RuntimeException unavailable) {
            failure.addSuppressed(unavailable);
        }
    }

    /** Only the trusted runtime calls this after closing its actual qualified scope. No model fields. */
    public void resourcesClosed(final AgentWorkerRuntime.Scope scope) {
        if (scope.terminationQualified()) {
            exchange(
                    WorkerProtocol.Operation.RESOURCES_CLOSED,
                    scope.sessionId(),
                    0,
                    0,
                    new WorkerProtocol.Completion(null, java.util.Map.of(), true, scope.effectsResolved()));
        }
    }

    /** Typed inline output callback for the admitted worker factory. No paths or transaction IDs. */
    public WorkerReportProtocol.Reply submitReport(final WorkerReportProtocol.Submission submission) {
        final var reply = exchange(WorkerReportProtocol.OPERATION, null, 0, 0, null, submission);
        if (reply.report() == null) {
            revoke();
            throw new IllegalStateException("Report acknowledgment missing");
        }
        try {
            return reply.report().result();
        } catch (final RuntimeException invalid) {
            revoke();
            throw new IllegalStateException("Invalid report acknowledgment", invalid);
        }
    }

    /** One authenticated invocation; never reconnect or retry after an ambiguous acknowledgment. */
    public WorkerCustomToolProtocol.Result invokeCustom(final WorkerCustomToolProtocol.Invocation invocation) {
        final var reservation = toolReservation.get();
        toolReservation.remove();
        checkCustomPollingAuthority();
        var reply = exchange(WorkerProtocol.Operation.CUSTOM_INVOKE, reservation, 0, 0, null, null, invocation);
        while (true) {
            final var result = reply.custom();
            if (result == null) {
                revoke();
                throw new IllegalStateException("Custom tool acknowledgment unavailable");
            }
            if (!"RUNNING".equals(result.code())) {
                return result;
            }
            if (invocation.id() == null
                    || !invocation.id().equals(result.invocationId())
                    || result.output() != null
                    || result.exitCode() != null
                    || result.success()) {
                revoke();
                throw new SecurityException("Invalid pending custom tool acknowledgment");
            }
            // No request lock is held while waiting. Heartbeats and other control receipts
            // must remain live for tools whose execution outlasts an individual exchange.
            pauseCustomPoll();
            reply = exchange(
                    WorkerProtocol.Operation.CUSTOM_POLL,
                    null,
                    0,
                    0,
                    null,
                    null,
                    new WorkerCustomToolProtocol.Invocation(
                            invocation.id(), invocation.name(), invocation.revision(), null));
        }
    }

    /** One reserved status operation on the existing authenticated channel; polls never dispatch. */
    public String managedHttpsStatus(final String connection, final String operation) {
        if (connection == null
                || operation == null
                || !connection.matches("[a-z][a-z0-9-]{0,63}")
                || !operation.matches("[a-z][a-z0-9-]{0,63}")) {
            throw new IllegalArgumentException("Invalid managed HTTPS operation name");
        }
        final var reservation = toolReservation.get();
        toolReservation.remove();
        checkCustomPollingAuthority();
        if (reservation == null) {
            throw new IllegalStateException("Managed HTTPS reservation unavailable");
        }
        var reply = exchange(
                WorkerProtocol.Operation.MANAGED_HTTPS_INVOKE,
                reservation + ':' + connection + ':' + operation,
                0,
                0,
                null);
        while ("managed-https-running".equals(reply.code())) {
            pauseCustomPoll();
            reply = exchange(WorkerProtocol.Operation.MANAGED_HTTPS_POLL, null, 0, 0, null);
        }
        return reply.code();
    }

    private void checkCustomPollingAuthority() {
        if (Thread.currentThread().isInterrupted()) {
            revokeExecution();
            throw new IllegalStateException("Custom tool polling interrupted");
        }
        if (completed || cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
    }

    private void pauseCustomPoll() {
        checkCustomPollingAuthority();
        final var started = System.nanoTime();
        final var interval = TimeUnit.MILLISECONDS.toNanos(launch.control().pollIntervalMillis());
        long remaining;
        while ((remaining = interval - (System.nanoTime() - started)) > 0) {
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(100), remaining));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                revokeExecution();
                throw new IllegalStateException("Custom tool polling interrupted", interrupted);
            }
            checkCustomPollingAuthority();
        }
        checkCustomPollingAuthority();
    }

    private WorkerProtocol.Reply exchange(
            final WorkerProtocol.Operation operation,
            final String operationId,
            final long inputTokens,
            final long outputTokens,
            final WorkerProtocol.Completion completion) {
        return exchange(operation, operationId, inputTokens, outputTokens, completion, null);
    }

    private WorkerProtocol.Reply exchange(
            final WorkerProtocol.Operation operation,
            final String operationId,
            final long inputTokens,
            final long outputTokens,
            final WorkerProtocol.Completion completion,
            final WorkerReportProtocol.Submission report) {
        return exchange(operation, operationId, inputTokens, outputTokens, completion, report, null);
    }

    private WorkerProtocol.Reply exchange(
            final WorkerProtocol.Operation operation,
            final String operationId,
            final long inputTokens,
            final long outputTokens,
            final WorkerProtocol.Completion completion,
            final WorkerReportProtocol.Submission report,
            final WorkerCustomToolProtocol.Invocation custom) {
        requests.lock();
        java.util.concurrent.ScheduledFuture<?> timeout = null;
        boolean retainAccountingChannel = false;
        boolean restoreInterrupt = false;
        try {
            // After acknowledging scope closure the launcher accepts only settlement and
            // completion. Check under the exchange lock to also skip already queued heartbeats.
            if (operation == WorkerProtocol.Operation.HEARTBEAT && scopeClosed) {
                return null;
            }
            final var revoked = cancelled();
            if (completed
                    || (revoked
                            && operation != WorkerProtocol.Operation.SETTLE
                            && operation != WorkerProtocol.Operation.RESOURCES_CLOSED)) {
                retainAccountingChannel = revoked && !completed;
                throw new IllegalStateException("Worker authority revoked");
            }
            if ((lease == null) != (operation == WorkerProtocol.Operation.REGISTER)) {
                throw new IllegalStateException("Worker registration required exactly once");
            }
            // Registration has no lease/watchdog yet. Bound every exchange using elapsed
            // time too, so a silent or truncated peer cannot retain a blocked worker when
            // the accounting clock is fixed or moves backwards.
            timeout = heartbeat.schedule(
                    this::revoke, Math.max(1, launch.control().exchangeTimeoutMillis()), TimeUnit.MILLISECONDS);
            final var process = ProcessHandle.current();
            // A cancelled turn can unwind with its interrupt flag set. An interruptible
            // channel would close before sending the already-qualified scope receipt.
            // Defer only that pending interrupt; the same channel and timeout still apply.
            restoreInterrupt = operation == WorkerProtocol.Operation.RESOURCES_CLOSED && Thread.interrupted();
            WorkerProtocol.write(
                    mapper,
                    new WorkerProtocol.Request(
                            1,
                            launch.credential(),
                            launch.boot(),
                            launch.runId(),
                            launch.attempt(),
                            launch.generation(),
                            revision,
                            ++sequence,
                            UUID.randomUUID().toString(),
                            operation,
                            process.pid(),
                            process.info().startInstant().map(Object::toString).orElse(""),
                            operationId,
                            inputTokens,
                            outputTokens,
                            completion,
                            report,
                            custom),
                    output);
            final var reply = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
            if (operation != WorkerProtocol.Operation.CUSTOM_INVOKE
                    && operation != WorkerProtocol.Operation.CUSTOM_POLL
                    && reply.custom() != null) {
                throw new SecurityException("Unexpected custom tool result");
            }
            if (operation != WorkerProtocol.Operation.GIT_OPEN && reply.git() != null) {
                throw new SecurityException("Unexpected private Git handoff");
            }
            if ((operation == WorkerProtocol.Operation.SETTLE || operation == WorkerProtocol.Operation.RESOURCES_CLOSED)
                    && reply.version() == 1
                    && reply.allowed()
                    && (operation == WorkerProtocol.Operation.SETTLE ? "settled" : "resources-closed")
                            .equals(reply.code())
                    && reply.revision() >= revision
                    && reply.leaseUntil() == null
                    && reply.spec() == null
                    && reply.checkpoints() != null
                    && reply.checkpoints().isEmpty()
                    && reply.report() == null) {
                // Accounting acknowledgment, never execution authority. Keep the original lease;
                // an expiry/cancellation racing this in-flight receipt remains effective.
                revision = reply.revision();
                if (operation == WorkerProtocol.Operation.RESOURCES_CLOSED) {
                    scopeClosed = true;
                }
                return reply;
            }
            if ((operation == WorkerProtocol.Operation.SETTLE && cancelled())
                    || operation == WorkerProtocol.Operation.RESOURCES_CLOSED
                    || reply.version() != 1
                    || !reply.allowed()
                    || reply.revision() < revision
                    || reply.leaseUntil() == null) {
                // Only a well-formed denial on an established channel may retain a bounded
                // accounting-only path. Malformed replies and transport loss still close it.
                retainAccountingChannel = lease != null
                        && reply.version() == 1
                        && !reply.allowed()
                        && reply.revision() >= revision
                        && reply.leaseUntil() == null
                        && reply.spec() == null
                        && reply.checkpoints() != null
                        && reply.checkpoints().isEmpty()
                        && reply.report() == null;
                if (retainAccountingChannel) {
                    revision = reply.revision();
                    revokeExecution();
                }
                final var reason =
                        switch (reply.code()) {
                            case "revoked",
                                    "expired",
                                    "not-ready",
                                    "invalid-definition",
                                    "stale-revision",
                                    "budget-exhausted",
                                    "capacity-exhausted",
                                    "reconciliation-required",
                                    "unsupported-capability" -> reply.code();
                            case null, default -> "unavailable";
                        };
                final var diagnostic = "Worker permission denied: " + reason;
                if (operation == WorkerProtocol.Operation.REQUEST && retainAccountingChannel) {
                    throw new ReservationDenied(diagnostic);
                }
                throw new IllegalStateException(diagnostic);
            }
            final var nextLease = Instant.parse(reply.leaseUntil());
            if (cancelled() || !clock.instant().isBefore(nextLease)) {
                retainAccountingChannel = true;
                revokeExecution();
                throw new IllegalStateException("Worker lease expired");
            }
            revision = reply.revision();
            final var localLease =
                    clock.instant().plusMillis(Math.max(1, launch.control().leaseMillis()));
            lease = nextLease.isBefore(localLease) ? nextLease : localLease;
            if (operation == WorkerProtocol.Operation.COMPLETE) {
                completed = true;
            }
            return reply;
        } catch (final IOException failure) {
            revoke();
            throw new UncheckedIOException("Worker control lost", failure);
        } catch (final RuntimeException failure) {
            if (retainAccountingChannel) {
                revokeExecution();
            } else {
                revoke();
            }
            throw failure;
        } finally {
            if (timeout != null) {
                timeout.cancel(false);
            }
            requests.unlock();
            if (restoreInterrupt) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void revokeExecution() {
        if (cancelled.compareAndSet(false, true)) {
            // Never reconnect. Allow only receipts on this existing channel for a bounded grace.
            try {
                heartbeat.schedule(
                        this::revoke, Math.max(1, launch.control().cancellationGraceMillis()), TimeUnit.MILLISECONDS);
            } catch (final RejectedExecutionException closing) {
                revoke();
            } finally {
                cancellation.get().run();
            }
        }
    }

    private void revoke() {
        try {
            channel.close();
        } catch (final IOException ignored) {
            // No new authority is possible after close failure either.
        }
        if (cancelled.compareAndSet(false, true)) {
            cancellation.get().run();
        }
    }

    @Override
    public void close() {
        heartbeat.shutdownNow();
        revoke();
    }
}
