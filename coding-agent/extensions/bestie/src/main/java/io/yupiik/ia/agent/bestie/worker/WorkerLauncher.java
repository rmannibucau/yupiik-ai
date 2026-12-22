/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieControllerProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import io.yupiik.ia.agent.core.session.SessionStorageLayout;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** One private socket and one lifetime OS ownership lock per serving coordinator. No shell launch. */
@ApplicationScoped
public class WorkerLauncher implements AutoCloseable {
    private final Path directory;
    private final Emitter emitter;
    private final JsonMapper mapper;
    private final java.util.function.Supplier<List<String>> command;
    private final BackendWitness backend;
    private final DiagnosticService diagnostics;
    private final String boot;
    private final ExecutorService io;
    private final java.util.concurrent.ScheduledExecutorService deadlines;
    private final java.util.concurrent.Semaphore connectionCapacity;
    private final Set<SocketChannel> connections;
    private final ConcurrentHashMap<Process, CompletableFuture<Void>> children;
    private final ConcurrentHashMap<String, Ticket> tickets;
    private ServerSocketChannel server;
    private WorkerObservationServer observations;
    private FileChannel ownership;
    private FileLock ownerLock;
    private Object ownerIdentity;
    private volatile boolean closed;

    public WorkerLauncher(
            final BestieProductProfile profile,
            final JsonMapper mapper,
            final Emitter emitter,
            final Configuration configuration) {
        this(profile, mapper, emitter, configuration, null);
    }

    public WorkerLauncher(
            final BestieProductProfile profile,
            final JsonMapper mapper,
            final Emitter emitter,
            final Configuration configuration,
            final DiagnosticService diagnostics) {
        this(
                profile == null ? null : profile.home().resolve("control"),
                mapper,
                () -> BestieControllerProducer.workerCommand(profile, configuration),
                launch -> identity -> "yca-task-scope",
                emitter,
                diagnostics);
    }

    /** command is the same artifact's Fusion Launcher invocation, ending in the internal worker command. */
    public static WorkerLauncher create(
            final Path directory, final JsonMapper mapper, final List<String> command, final Emitter emitter) {
        return create(directory, mapper, fixedCommand(command), emitter);
    }

    /** Resolve platform execution prerequisites only at explicit launch, never for safe inspection. */
    public static WorkerLauncher create(
            final Path directory,
            final JsonMapper mapper,
            final java.util.function.Supplier<List<String>> command,
            final Emitter emitter) {
        return create(directory, mapper, command, launch -> identity -> "yca-task-scope", emitter);
    }

    /**
     * Optional additional backend verification. Production uses YCA-owned task scope evidence
     * plus the exact spawned Process exit, not a second whole-worker sandbox.
     */
    public static WorkerLauncher create(
            final Path directory,
            final JsonMapper mapper,
            final java.util.function.Supplier<List<String>> command,
            final BackendWitness backend,
            final Emitter emitter) {
        return new WorkerLauncher(java.util.Objects.requireNonNull(directory), mapper, command, backend, emitter, null);
    }

    private WorkerLauncher(
            final Path directory,
            final JsonMapper mapper,
            final java.util.function.Supplier<List<String>> command,
            final BackendWitness backend,
            final Emitter emitter,
            final DiagnosticService diagnostics) {
        this.diagnostics = diagnostics;
        // Fusion's delegating subclass calls the public constructor with null dependencies.
        // Only the real instance owns executors and runtime state.
        if (directory == null) {
            this.directory = null;
            this.emitter = null;
            this.mapper = null;
            this.command = null;
            this.backend = null;
            this.boot = null;
            this.io = null;
            this.deadlines = null;
            this.connectionCapacity = null;
            this.connections = null;
            this.children = null;
            this.tickets = null;
            return;
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.emitter = java.util.Objects.requireNonNull(emitter);
        this.mapper = mapper;
        this.command = java.util.Objects.requireNonNull(command);
        this.backend = java.util.Objects.requireNonNull(backend);
        this.boot = UUID.randomUUID().toString();
        this.io = Executors.newVirtualThreadPerTaskExecutor();
        this.deadlines =
                Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        this.connectionCapacity = new java.util.concurrent.Semaphore(128);
        this.connections = ConcurrentHashMap.newKeySet();
        this.children = new ConcurrentHashMap<>();
        this.tickets = new ConcurrentHashMap<>();
    }

    @FunctionalInterface
    public interface BackendWitness {
        /** Bind the backend's already fenced workload before Process.start may occur. Null is unknown. */
        BackendClosure bind(LaunchIdentity identity);
    }

    @FunctionalInterface
    public interface BackendClosure {
        /**
         * Optional additional bounded receipt ID for this task scope, or null when unknown.
         * Called under the home gate, after authenticated YCA scope closure and spawned worker exit.
         * The production default requires no extra kernel-wide witness or outer sandbox.
         */
        String verifyClosed(WorkerIdentity identity);
    }

    /** A backend which owns process creation, descriptors and the verified host/local mapping. */
    public interface Prelaunch extends BackendClosure, AutoCloseable {
        Process start(List<String> command) throws IOException;

        /** Positive backend proof that a failed start created no process. Unknown is the default. */
        default boolean neverStarted() {
            return false;
        }

        long hostPid();

        long localPid();

        String processStart();

        void cancel();

        @Override
        void close();
    }

    public record LaunchIdentity(Path home, String boot, String run, String attempt, long generation) {}

    public record WorkerIdentity(LaunchIdentity launch, long pid, String processStart, String scope) {}

    private static java.util.function.Supplier<List<String>> fixedCommand(final List<String> command) {
        final var frozen = List.copyOf(command);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("Worker command is required");
        }
        return () -> frozen;
    }

    public String boot() {
        return boot;
    }

    public Path home() {
        return directory.getParent();
    }

    /** Explicit start only; constructing a read/admission service starts no listener or process. */
    public void start(final Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler) {
        start(handler, ignored -> {});
    }

    public void start(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler,
            final java.util.function.Consumer<String> disconnected) {
        if (closed) {
            throw new IllegalStateException("Worker launcher closed");
        }
        if (server != null) {
            return;
        }
        try {
            Files.createDirectories(
                    directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            if (!directory.toRealPath().equals(directory)
                    || !Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------"))) {
                throw new IOException("Control directory must be private and canonical");
            }
            final var socket = directory.resolve("worker.sock");
            if (socket.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 100) {
                throw new IOException("Unsupported Unix socket path length");
            }
            final var lock = directory.resolve("owner.lock");
            ownership = FileChannel.open(
                    lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-------"));
            ownerLock = ownership.tryLock();
            if (ownerLock == null) {
                throw new IOException("A Bestie coordinator already owns this home");
            }
            ownerIdentity = ServiceAdmissionGate.privatePath(lock, false).fileKey();
            // Only the lifetime lock owner can remove a previous dead owner's socket name.
            Files.deleteIfExists(socket);
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            try {
                observations = new WorkerObservationServer(
                        directory.resolve("obs.sock"), emitter, this::authorizeObservation, diagnostics);
            } catch (final IOException | RuntimeException ignored) {
                // Observation transport failure must never change control admission or accounting.
            }
            io.submit(() -> accept(handler, disconnected));
        } catch (final IOException | RuntimeException failure) {
            close();
            throw new IllegalStateException("Bestie worker control preflight failed", failure);
        }
    }

    /** A held lock on an unlinked/replaced inode is not current controller ownership. */
    public void verifyOwnership() throws IOException {
        if (closed
                || ownerLock == null
                || !ownerLock.isValid()
                || !ownerIdentity.equals(ServiceAdmissionGate.privatePath(directory.resolve("owner.lock"), false)
                        .fileKey())) {
            throw new IOException("Revoked controller lifetime ownership");
        }
    }

    public Process launch(
            final String runId,
            final String attempt,
            final long generation,
            final long revision,
            final ServiceAdmissionGate gate) {
        return launch(runId, attempt, generation, revision, gate, null);
    }

    public Process launch(
            final String runId,
            final String attempt,
            final long generation,
            final long revision,
            final ServiceAdmissionGate gate,
            final WorkerControlConfiguration control) {
        return launch(runId, attempt, generation, revision, gate, control, null);
    }

    public Process launch(
            final String runId,
            final String attempt,
            final long generation,
            final long revision,
            final ServiceAdmissionGate gate,
            final WorkerControlConfiguration control,
            final String definitionRevision) {
        return gate.admitted(
                () -> launchAdmitted(runId, attempt, generation, revision, gate, control, definitionRevision));
    }

    private Process launchAdmitted(
            final String runId,
            final String attempt,
            final long generation,
            final long revision,
            final ServiceAdmissionGate gate,
            final WorkerControlConfiguration control,
            final String definitionRevision) {
        if (closed || server == null) {
            throw new IllegalStateException("Worker control is not ready");
        }
        if (tickets.size() >= 128) {
            throw new IllegalStateException("Worker closure reconciliation capacity exhausted");
        }
        if (!gate.home().equals(home())) {
            throw new IllegalArgumentException("Worker handoff belongs to a different home");
        }
        final var invocation = List.copyOf(command.get());
        if (invocation.isEmpty()) {
            throw new IllegalStateException("Qualified worker command is unavailable");
        }
        final var secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        final var credential = HexFormat.of().formatHex(secret);
        final var packet = new WorkerProtocol.Launch(
                1,
                directory.resolve("worker.sock").toString(),
                credential,
                boot,
                runId,
                attempt,
                generation,
                revision,
                control);
        final var ticket = new Ticket(packet, definitionRevision);
        if (tickets.putIfAbsent(attempt, ticket) != null) {
            throw new IllegalStateException("Worker attempt already launched");
        }
        var startAttempted = false;
        var spawned = false;
        try {
            ticket.handoff = gate.workerHandoff(attempt, generation);
            ticket.identity = new LaunchIdentity(gate.home(), boot, runId, attempt, generation);
            ticket.backend = backend.bind(ticket.identity);
            final Process process;
            if (ticket.backend instanceof Prelaunch prelaunch) {
                startAttempted = true;
                process = prelaunch.start(invocation);
                spawned = true;
                ticket.process = process;
                ticket.hostPid = prelaunch.hostPid();
                ticket.localPid = prelaunch.localPid();
                ticket.processStart = prelaunch.processStart();
            } else {
                final var builder = new ProcessBuilder(invocation);
                builder.environment().clear();
                // The controller starts the worker directly; YCA owns its task sandbox resources.
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                builder.redirectError(ProcessBuilder.Redirect.DISCARD);
                process = builder.start();
                spawned = true;
                ticket.process = process;
                ticket.hostPid = process.pid();
                ticket.localPid = process.pid();
                ticket.processStart =
                        process.info().startInstant().map(Object::toString).orElse("");
            }
            ticket.process = process;
            final var settled = new CompletableFuture<Void>();
            children.put(process, settled);
            process.onExit()
                    .thenRun(() -> {
                        if (joinClosure(ticket)) {
                            tickets.remove(attempt, ticket);
                            ticket.closeBackend();
                        }
                    })
                    .whenComplete((ignored, failure) -> {
                        if (failure == null) {
                            settled.complete(null);
                        } else {
                            settled.completeExceptionally(failure);
                        }
                        children.remove(process, settled);
                    });
            try (final var output = new DataOutputStream(process.getOutputStream())) {
                // Prelaunch may return a supervisor rather than the worker itself.
                if (!(ticket.backend instanceof Prelaunch)) {
                    ticket.handoff.observeSpawn(runId, boot, process);
                }
                WorkerProtocol.write(mapper, packet, output);
            }
            return process;
        } catch (final IOException | RuntimeException | Error exception) {
            try {
                final var neverStarted = !spawned
                        && (!startAttempted
                                || (ticket.backend instanceof Prelaunch prelaunch && prelaunch.neverStarted()));
                ticket.closeBackend();
                if (neverStarted) {
                    if (ticket.handoff != null) {
                        ticket.handoff.closeVerified(() -> "never-started");
                    }
                    tickets.remove(attempt, ticket);
                }
            } catch (final RuntimeException | Error cleanup) {
                exception.addSuppressed(cleanup);
            }
            // A failed pipe write can follow a successful spawn. Never imply known non-launch.
            if (exception instanceof IOException failure) {
                throw new UncheckedIOException("Worker launch requires reconciliation", failure);
            }
            if (exception instanceof RuntimeException failure) {
                throw failure;
            }
            throw (Error) exception;
        }
    }

    private void accept(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler,
            final java.util.function.Consumer<String> disconnected) {
        try {
            while (!closed) {
                final var channel = server.accept();
                if (!connectionCapacity.tryAcquire()) {
                    channel.close();
                    continue;
                }
                connections.add(channel);
                io.submit(() -> serve(channel, handler, disconnected));
            }
        } catch (final IOException ignored) {
            // EOF/shutdown grants nothing; persisted attempts are reconciled by the coordinator.
        }
    }

    private void serve(
            final SocketChannel channel,
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler,
            final java.util.function.Consumer<String> disconnected) {
        String authenticatedAttempt = null;
        try (channel;
                final var input = new DataInputStream(Channels.newInputStream(channel));
                final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
            final var first = readRequest(channel, input, WorkerControlConfiguration.defaults());
            final var ticket = tickets.get(first.attempt());
            if (ticket == null || !ticket.claim(first)) {
                return;
            }
            authenticatedAttempt = ticket.launch.attempt();
            long sequence = 0;
            long revision = ticket.launch.revision();
            boolean settlementOnly = false;
            var request = first;
            while (!closed) {
                if (!ticket.matches(request) || request.sequence() != ++sequence || request.revision() != revision) {
                    return;
                }
                if (settlementOnly
                        && request.operation() != WorkerProtocol.Operation.SETTLE
                        && request.operation() != WorkerProtocol.Operation.RESOURCES_CLOSED) {
                    return;
                }
                if (request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED) {
                    verifyOwnership();
                    if (ticket.scope != null
                            || (request.completion() != null
                                    && (request.completion().outcome() != null
                                            || !request.completion()
                                                    .checkpoints()
                                                    .isEmpty()
                                            || !request.completion().terminationQualified()))
                            || request.report() != null
                            || request.custom() != null
                            || request.inputTokens() != 0
                            || request.outputTokens() != 0
                            || request.operationId() == null
                            || !request.operationId().matches("[A-Za-z0-9_-]{1,128}")) {
                        return;
                    }

                    ticket.scope = request.operationId();
                    ticket.effectsResolved =
                            request.completion() != null && request.completion().effectsResolved();
                    if (SessionStorageLayout.isGeneratedSessionId(ticket.scope)) {
                        BestieEvents.emit(
                                emitter,
                                new BestieObservation.WorkerSessionClosed(
                                        BestieEvents.id(ticket.launch.runId()),
                                                BestieEvents.id(ticket.launch.attempt()),
                                        ticket.launch.generation(),
                                                WorkerObservations.sessionId(
                                                        new WorkerObservations.Correlation(
                                                                BestieEvents.id(ticket.launch.runId()),
                                                                BestieEvents.id(ticket.launch.attempt()),
                                                                ticket.launch.generation()),
                                                        ticket.scope)));
                    }
                    // This acknowledgment grants no lease or execution authority and is independent
                    // of completion/effect validation. Losing it cannot manufacture a backend receipt.
                    WorkerProtocol.write(
                            mapper,
                            new WorkerProtocol.Reply(
                                    1, true, "resources-closed", revision, null, null, java.util.Map.of(), null, null),
                            output);
                    request = readRequest(channel, input, ticket.launch.control());
                    continue;
                }
                // Authentication uses the exact local identity. Durable controller records use
                // only the independently kernel-bound host identity, never a worker-supplied PID.
                final var reply = ticket.cancelRequested && request.operation() != WorkerProtocol.Operation.SETTLE
                        ? new WorkerProtocol.Reply(
                                1, false, "revoked", revision, null, null, java.util.Map.of(), null, null)
                        : handler.apply(ticket.controllerRequest(request));
                if (request.operation() == WorkerProtocol.Operation.REGISTER && reply.allowed()) {
                    ticket.observationAllowed = true;
                }
                WorkerProtocol.write(mapper, reply, output);
                revision = reply.revision();
                if (request.operation() == WorkerProtocol.Operation.COMPLETE
                        || (!reply.allowed() && request.operation() == WorkerProtocol.Operation.REGISTER)) {
                    return;
                }
                // A denied dispatch cannot regain execution authority on this connection.
                // Authentication and monotonic control fencing above still apply to each receipt.
                settlementOnly |= !reply.allowed();
                request = readRequest(channel, input, ticket.launch.control());
            }
        } catch (final IOException | RuntimeException ignored) {
            // Never forward an exception containing launch content to logs.
        } finally {
            connections.remove(channel);
            connectionCapacity.release();
            if (authenticatedAttempt != null) {
                disconnected.accept(authenticatedAttempt);
            }
        }
    }

    /** Explicit bounded reconciliation; UNKNOWN entries are retained, never inferred from exit. */
    public void reconcileClosures() {
        tickets.forEach((attempt, ticket) -> {
            if (ticket.process != null && !ticket.process.isAlive() && joinClosure(ticket)) {
                tickets.remove(attempt, ticket);
                ticket.closeBackend();
            }
        });
    }

    /** Read-only veto for administrative recovery while dispatch is excluded by the admission gate. */
    public boolean noActiveOwnership() {
        return tickets != null && tickets.isEmpty() && children.isEmpty() && connections.isEmpty();
    }

    private boolean joinClosure(final Ticket ticket) {
        if (ticket.backend == null || ticket.processStart.isEmpty()) {
            return false;
        }
        // Registration precedes ALL runtime construction. A never-claimed exited ticket
        // owns no YCA task resources; this is startup evidence, not exit-only cleanup.
        if (ticket.scope == null && !ticket.claimed.get() && !ticket.process.isAlive()) {
            ticket.scope = "unregistered";
            ticket.effectsResolved = true;
        }
        if (ticket.scope == null) {
            return false;
        }
        try {
            ticket.handoff.closeVerified(ticket.launch.runId(), boot, () -> {
                try {
                    verifyOwnership();
                } catch (final IOException revoked) {
                    throw new UncheckedIOException(revoked);
                }
                if (ticket.process.isAlive()) {
                    throw new IllegalStateException("Worker still owns resources");
                }
                final var identity =
                        new WorkerIdentity(ticket.identity, ticket.hostPid, ticket.processStart, ticket.scope);
                final var receipt = ticket.backend.verifyClosed(identity);
                try {
                    verifyOwnership();
                } catch (final IOException revoked) {
                    throw new UncheckedIOException(revoked);
                }
                // The authenticated runtime receipt establishes task-resource drainage. Exit
                // joins controller-owned Process identity, not kernel-wide descendant death.
                if (receipt == null || !receipt.matches("[A-Za-z0-9_.:/-]{1,256}")) {
                    throw new IllegalStateException("Backend closure remains unknown");
                }
                try {
                    return "v2/"
                            + HexFormat.of()
                                    .formatHex(MessageDigest.getInstance("SHA-256")
                                            .digest(identity.toString()
                                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                            + "/" + ticket.process.exitValue()
                            + "/" + receipt + (ticket.effectsResolved ? "/effects-resolved" : "/effects-unknown");
                } catch (final java.security.NoSuchAlgorithmException impossible) {
                    throw new IllegalStateException(impossible);
                }
            });
            return true;
        } catch (final RuntimeException unknown) {
            // Crash, stale inode, failed verification or receipt write all retain durable handoff debt.
            return false;
        }
    }

    private WorkerProtocol.Request readRequest(
            final SocketChannel channel, final DataInputStream input, final WorkerControlConfiguration control)
            throws IOException {
        // Includes idle time until the next heartbeat and the accounting-only grace.
        // The renewable lease exceeds heartbeat cadence, independently of a short frame exchange timeout.
        final var readMillis = Math.max(control.leaseMillis(), control.cancellationGraceMillis());
        final var timeout = deadlines.schedule(
                () -> {
                    try {
                        channel.close();
                    } catch (final IOException ignored) {
                        // A timed-out frame never grants authority.
                    }
                },
                readMillis,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            return WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
        } finally {
            timeout.cancel(false);
        }
    }

    private WorkerObservationServer.Authorized authorizeObservation(final WorkerObservations.Auth auth) {
        try {
            verifyOwnership();
        } catch (final IOException revoked) {
            return null;
        }
        final var ticket = tickets.get(auth.attempt());
        if (ticket == null
                || !ticket.observationAllowed
                || !ticket.claimed.get()
                || !ticket.launch.boot().equals(auth.boot())
                || ticket.launch.generation() != auth.generation()
                || ticket.process == null
                || ticket.localPid != auth.pid()
                || ticket.processStart.isEmpty()
                || !ticket.processStart.equals(auth.processStart())
                || !MessageDigest.isEqual(
                        ticket.launch.credential().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        auth.credential().getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                || !ticket.observationClaimed.compareAndSet(false, true)) {
            return null;
        }
        final var correlation = new WorkerObservations.Correlation(
                BestieEvents.id(ticket.launch.runId()),
                BestieEvents.id(ticket.launch.attempt()),
                ticket.launch.generation());
        return new WorkerObservationServer.Authorized(
                correlation, ticket.launch.runId(), correlation.workerId(), ticket.definitionRevision);
    }

    public void cancel(final String attempt) {
        if (attempt == null) {
            return;
        }
        final var ticket = tickets.get(attempt);
        if (ticket != null && ticket.process != null) {
            if (!ticket.cancelRequested) {
                ticket.cancelRequested = true;
                // Revoke on the existing channel first, giving YCA a bounded cleanup grace.
                // Forced exit never substitutes for task-resource drainage evidence.
                deadlines.schedule(
                        () -> {
                            if (ticket.process.isAlive()) {
                                if (ticket.backend instanceof Prelaunch prelaunch) {
                                    prelaunch.cancel();
                                } else {
                                    ticket.process.descendants().forEach(ProcessHandle::destroy);
                                    ticket.process.destroy();
                                }
                            }
                        },
                        ticket.launch.control().processTerminationGraceMillis(),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    /** Snapshot of direct-child exits and their reconciliation callbacks. Not descendant proof. */
    public CompletableFuture<Void> onExit() {
        return CompletableFuture.allOf(children.values().toArray(CompletableFuture[]::new));
    }

    @Override
    @Destroy
    public void close() {
        closed = true;
        tickets.values().forEach(Ticket::closeBackend);
        children.keySet().forEach(process -> {
            if (process.isAlive()) {
                ProcessHandle.of(process.pid())
                        .ifPresent(handle -> handle.descendants().forEach(ProcessHandle::destroy));
                process.destroy();
            }
        });
        connections.forEach(channel -> {
            try {
                channel.close();
            } catch (final IOException ignored) {
                // Keep durable ownership uncertainty.
            }
        });
        if (observations != null) {
            observations.close();
        }
        try {
            if (server != null) {
                server.close();
            }
            if (ownerLock != null && ownerLock.isValid()) {
                ownerLock.release();
            }
            if (ownership != null) {
                ownership.close();
            }
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            deadlines.shutdownNow();
            io.shutdownNow();
        }
    }

    private static final class Ticket {
        private final WorkerProtocol.Launch launch;
        private final String definitionRevision;
        private final java.util.concurrent.atomic.AtomicBoolean claimed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean observationClaimed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private volatile boolean observationAllowed;
        private volatile Process process;
        private volatile String processStart = "";
        private volatile long hostPid;
        private volatile long localPid;
        private volatile String scope;
        private volatile boolean effectsResolved;
        private volatile boolean cancelRequested;
        private ServiceAdmissionGate.WorkerHandoff handoff;
        private LaunchIdentity identity;
        private BackendClosure backend;

        private Ticket(final WorkerProtocol.Launch launch, final String definitionRevision) {
            this.launch = launch;
            this.definitionRevision = definitionRevision;
        }

        private boolean claim(final WorkerProtocol.Request request) {
            return request.operation() == WorkerProtocol.Operation.REGISTER
                    && matches(request)
                    && claimed.compareAndSet(false, true)
                    && process != null
                    && localPid == request.pid()
                    && ProcessHandle.of(hostPid)
                            .map(ProcessHandle::info)
                            .flatMap(ProcessHandle.Info::startInstant)
                            .map(Object::toString)
                            .orElse("")
                            .equals(request.processStart());
        }

        private boolean matches(final WorkerProtocol.Request request) {
            return request.version() == 1
                    && launch.boot().equals(request.boot())
                    && launch.runId().equals(request.runId())
                    && launch.attempt().equals(request.attempt())
                    && launch.generation() == request.generation()
                    && process != null
                    && localPid == request.pid()
                    && processStart.equals(request.processStart())
                    && request.credential() != null
                    && MessageDigest.isEqual(
                            launch.credential().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                            request.credential().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }

        private WorkerProtocol.Request controllerRequest(final WorkerProtocol.Request request) {
            return new WorkerProtocol.Request(
                    request.version(),
                    request.credential(),
                    request.boot(),
                    request.runId(),
                    request.attempt(),
                    request.generation(),
                    request.revision(),
                    request.sequence(),
                    request.requestId(),
                    request.operation(),
                    hostPid,
                    processStart,
                    request.operationId(),
                    request.inputTokens(),
                    request.outputTokens(),
                    request.completion(),
                    request.report(),
                    request.custom());
        }

        private void closeBackend() {
            if (backend instanceof Prelaunch prelaunch) {
                prelaunch.close();
            }
        }
    }
}
