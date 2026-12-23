/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static java.util.stream.Collectors.joining;

import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.service.ServiceControlChannel.RestorationOutcome;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/** Activated only after explicit serve acquires the existing worker/controller lifetime identity. */
public final class ServiceControlServer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(ServiceControlServer.class.getName());

    private final ServiceAdmissionGate gate;
    private final Runnable drain;
    private final BooleanSupplier existingWorkersKnownEmpty;
    private final OwnershipVerifier ownership;
    private final Semaphore capacity = new Semaphore(8);
    private final Set<SocketChannel> clients = ConcurrentHashMap.newKeySet();
    private final Set<Thread> handlers = ConcurrentHashMap.newKeySet();
    private final Set<String> requests = ConcurrentHashMap.newKeySet();
    private ExecutorService io;
    private ServerSocketChannel server;
    private String generation;
    private byte[] key;
    private Object directoryIdentity;
    private Object keyIdentity;
    private Object socketIdentity;
    private Object gateIdentity;
    private Runnable quiesce;
    private LearningBatch learning;
    private Recovery recovery;
    private BooleanSupplier restorationReady;
    private final ReentrantLock stopBoundary = new ReentrantLock();
    // Guarded by the admission lease. Never cleared, including after a partial/failed drain.
    private boolean drainStarted;
    private volatile boolean closed;

    public ServiceControlServer(
            final ServiceAdmissionGate gate, final Runnable drain, final BooleanSupplier existingWorkersKnownEmpty) {
        this(gate, drain, existingWorkersKnownEmpty, () -> {});
    }

    public ServiceControlServer(
            final ServiceAdmissionGate gate,
            final Runnable drain,
            final BooleanSupplier existingWorkersKnownEmpty,
            final OwnershipVerifier ownership) {
        this.gate = java.util.Objects.requireNonNull(gate);
        this.drain = java.util.Objects.requireNonNull(drain);
        this.existingWorkersKnownEmpty = java.util.Objects.requireNonNull(existingWorkersKnownEmpty);
        this.ownership = java.util.Objects.requireNonNull(ownership);
    }

    @FunctionalInterface
    public interface OwnershipVerifier {
        void verify() throws IOException;
    }

    /** Controller-owned synchronous operation, never an assertion of idle supplied by a peer. */
    @FunctionalInterface
    public interface LearningBatch {
        BestieLearningService.Tick run(BooleanSupplier current) throws IOException;
    }

    @FunctionalInterface
    public interface Recovery {
        /** ASCII result budget after the two nonces, separators and frame signature. */
        int MAX_RESULT_BYTES = ServiceControlChannel.MAX_FRAME_BYTES
                - ServiceControlChannel.SIGNATURE_BYTES
                - 2 * (ServiceControlChannel.NONCE_BYTES + 1);

        String run(ServiceAdmissionGate.State expected, String payload) throws IOException;
    }

    public void start(final String controllerIdentity) {
        start(controllerIdentity, () -> {});
    }

    /** The controller joins its iteration before resource closure can be attested. */
    public void start(final String controllerIdentity, final Runnable quiesce) {
        start(controllerIdentity, quiesce, current -> new BestieLearningService.Tick(0, 0, List.of("not-configured")));
    }

    public void start(final String controllerIdentity, final Runnable quiesce, final LearningBatch learning) {
        start(controllerIdentity, quiesce, learning, null);
    }

    public void start(
            final String controllerIdentity,
            final Runnable quiesce,
            final LearningBatch learning,
            final Recovery recovery) {
        start(controllerIdentity, quiesce, learning, recovery, () -> false);
    }

    public void start(
            final String controllerIdentity,
            final Runnable quiesce,
            final LearningBatch learning,
            final Recovery recovery,
            final BooleanSupplier restorationReady) {
        if (closed || server != null) {
            throw new IllegalStateException("Service control already started or closed");
        }
        try (final var ignored = gate.exclusive()) {
            ignored.verify();
            this.quiesce = java.util.Objects.requireNonNull(quiesce);
            this.learning = java.util.Objects.requireNonNull(learning);
            this.recovery = recovery;
            this.restorationReady = java.util.Objects.requireNonNull(restorationReady);
            ownership.verify();
            final var previous = gate.state();
            drainStarted = previous.closed(); // Do not repurpose an existing stop receipt.
            generation = controllerIdentity;
            final var directory = gate.home().resolve("state/service");
            final var credential = directory.resolve("key");
            // Only the controller lifetime-lock owner is allowed to replace these private names.
            if (Files.exists(credential, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                ServiceAdmissionGate.privatePath(credential, false);
                Files.delete(credential);
            }
            key = new byte[32];
            new SecureRandom().nextBytes(key);
            Files.createFile(
                    credential, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(credential, key, StandardOpenOption.WRITE);
            final var socket = directory.resolve("s");
            if (Files.exists(socket, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                ServiceAdmissionGate.privatePath(socket, false);
                Files.delete(socket);
            }
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            directoryIdentity =
                    ServiceAdmissionGate.privatePath(directory, true).fileKey();
            keyIdentity = ServiceAdmissionGate.privatePath(credential, false).fileKey();
            socketIdentity = ServiceAdmissionGate.privatePath(socket, false).fileKey();
            gateIdentity = ServiceAdmissionGate.privatePath(directory.resolve("gate.lock"), false)
                    .fileKey();
            ignored.verify();
            gate.publish(generation, previous.fenced(), previous.request(), false);
            io = Executors.newVirtualThreadPerTaskExecutor();
            io.submit(this::accept);
        } catch (final IOException | RuntimeException failure) {
            close();
            throw new IllegalStateException("Private service control activation failed", failure);
        }
    }

    private void accept() {
        try {
            while (!closed) {
                final var channel = server.accept();
                if (!capacity.tryAcquire()) {
                    channel.close();
                    continue;
                }
                clients.add(channel);
                try {
                    io.submit(() -> serve(channel));
                } catch (final java.util.concurrent.RejectedExecutionException stopping) {
                    clients.remove(channel);
                    capacity.release();
                    channel.close();
                }
            }
        } catch (final IOException stopped) {
            // Lost contact is UNKNOWN, never a drain receipt.
        }
    }

    private void serve(final SocketChannel channel) {
        handlers.add(Thread.currentThread());
        // Set only after frame authentication, challenge checks and operation decoding.
        String drainStage = null;
        try (channel) {
            final var wire = new ServiceControlChannel(channel);
            verifySource();
            // The operation is not known at challenge time; even a check must not repair the journal.
            final var before = gate.inspectState();
            if (!generation.equals(before.generation())) {
                return;
            }
            final var challenge = ServiceControlChannel.nonce();
            wire.write(key, challenge + ":" + generation + ":" + before.revision());
            final var request = wire.read(key).split(":", -1);
            if (request.length != 6
                    || !challenge.equals(request[0])
                    || !generation.equals(request[1])
                    || !Long.toString(before.revision()).equals(request[2])
                    || !request[3].matches("[a-f0-9]{64}")
                    || !request[4].matches("[a-f0-9]{64}")
                    || requests.size() >= 4096
                    || !requests.add(request[3])) {
                return;
            }
            final ServiceAdmissionGate.State response;
            BestieLearningService.Tick result = null;
            String recoveryResult = null;
            String restorationResult = null;
            final var operation = ServiceControlChannel.Operation.fromWire(request[5]);
            if (operation == ServiceControlChannel.Operation.DRAIN) {
                wire.awaitDrain();
                drainStage = "acquire-initial-admission-gate";
                try (final var ignored = gate.tryExclusive()) {
                    drainStage = "verify-initial-ownership";
                    ignored.verify();
                    verifySource();
                    drainStage = "read-initial-authority";
                    final var current = gate.state();
                    if (!current.equals(before)) {
                        logDrainFailure("authority-changed-before-fence");
                        return;
                    }
                    drainStage = "publish-admission-fence";
                    drainStarted = true;
                    gate.publish(generation, true, request[3], false);
                    drainStage = "release-initial-admission-gate";
                }
                // Do not hold OS exclusion while waiting on runtime lifecycle locks or cancellation.
                drainStage = "quiesce-controller";
                quiesce.run();
                drainStage = "drain-workers";
                drain.run();
                drainStage = "cancel-local-owners";
                gate.cancelLocalOwners();
                drainStage = "acquire-final-admission-gate";
                try (final var ignored = gate.tryExclusive()) {
                    drainStage = "verify-final-ownership";
                    ignored.verify();
                    verifySource();
                    drainStage = "read-final-authority";
                    final var current = gate.state();
                    if (!generation.equals(current.generation()) || !request[3].equals(current.request())) {
                        logDrainFailure("authority-changed-after-fence");
                        return;
                    }
                    drainStage = "verify-resource-closure";
                    final var proven = gate.foregroundClosed()
                            && existingWorkersKnownEmpty.getAsBoolean()
                            && gate.workersKnownEmpty();
                    drainStage = "publish-drain-result";
                    response = gate.publish(generation, true, request[3], proven);
                    drainStage = "release-final-admission-gate";
                }
                if (!response.closed()) {
                    logDrainFailure("resource-closure-unconfirmed");
                }
                drainStage = "send-drain-reply";
            } else if (operation == ServiceControlChannel.Operation.LEARN) {
                if (!currentLearningSource(before)) {
                    return;
                }
                wire.awaitLearning();
                result = learning.run(() -> currentLearningSource(before));
                if (!currentLearningSource(before)) {
                    return;
                }
                response = gate.state();
            } else if (operation == ServiceControlChannel.Operation.RECOVER) {
                if (recovery == null) {
                    return;
                }
                wire.awaitRecovery();
                final var payload = wire.read(key);
                final var prefix = challenge + ":" + request[3] + ":";
                if (!payload.startsWith(prefix)) {
                    return;
                }
                verifySource();
                recoveryResult = recovery.run(before, payload.substring(prefix.length()));
                verifySource();
                response = gate.inspectState();
                if (!response.equals(before)) {
                    return;
                }
            } else if (operation.restoration()) {
                wire.awaitRecovery();
                final var apply = operation == ServiceControlChannel.Operation.RESTORE_APPLY;
                final var payload = apply ? wire.read(key) : "";
                final var prefix = challenge + ":" + request[3] + ":";
                if (apply && !payload.startsWith(prefix)) {
                    return;
                }
                final var restoration = restore(before, apply, apply ? payload.substring(prefix.length()) : "");
                response = restoration.state();
                restorationResult = restoration.outcome().reason();
            } else {
                verifySource();
                response = gate.state();
                if (!response.equals(before)) {
                    return;
                }
            }
            wire.write(
                    key,
                    challenge + ":" + generation + ":" + response.revision() + ":" + request[3] + ":"
                            + request[4] + ":"
                            + response.fenced() + ":" + response.closed()
                            + (result == null ? "" : ":" + encodeLearning(result))
                            + (restorationResult == null ? "" : ":" + restorationResult));
            if (recoveryResult != null) {
                wire.write(key, request[4] + ":" + request[3] + ":" + recoveryResult);
            }
        } catch (final IOException | RuntimeException unverified) {
            // No content/credentials or peer-controlled exceptions are logged.
            if (drainStage != null) {
                logDrainFailure(drainStage);
            }
        } finally {
            handlers.remove(Thread.currentThread());
            clients.remove(channel);
            capacity.release();
        }
    }

    private Restoration restore(final ServiceAdmissionGate.State expected, final boolean apply, final String consent)
            throws IOException {
        try (final var lease = gate.tryExclusiveExisting()) {
            lease.verify();
            verifySource();
            if (!gateIdentity.equals(
                    ServiceAdmissionGate.privatePath(gate.home().resolve("state/service/gate.lock"), false)
                            .fileKey())) {
                throw new IOException("Revoked restoration exclusion inode");
            }
            if (!expected.equals(gate.inspectState())) {
                throw new IOException("Admission authority changed during restoration");
            }
            if (apply
                    && !ServiceControlClient.restorationConsent(
                                    expected.generation(),
                                    Long.toString(expected.revision()),
                                    ServiceControlClient.RESTORE_ACCEPTANCE)
                            .equals(consent)) {
                return new Restoration(expected, RestorationOutcome.STALE);
            }
            if (drainStarted || expected.closed()) {
                return new Restoration(expected, RestorationOutcome.DRAIN_STARTED);
            }
            if (!expected.fenced()) {
                return new Restoration(expected, RestorationOutcome.ALREADY_OPEN);
            }
            if (!gate.restorationResourcesClosed() || !restorationReady.getAsBoolean()) {
                return new Restoration(expected, RestorationOutcome.RESOURCES_UNCONFIRMED);
            }
            stopBoundary.lock();
            try {
                lease.verify();
                verifySource();
                return apply
                        ? new Restoration(gate.restoreAdmissions(expected), RestorationOutcome.RESTORED)
                        : new Restoration(expected, RestorationOutcome.ELIGIBLE);
            } finally {
                stopBoundary.unlock();
            }
        }
    }

    private record Restoration(ServiceAdmissionGate.State state, RestorationOutcome outcome) {}

    private static void logDrainFailure(final String stage) {
        LOGGER.warning(() -> "Bestie authenticated service drain did not complete: " + stage);
    }

    private boolean currentLearningSource(final ServiceAdmissionGate.State expected) {
        try (final var lease = gate.tryExclusive()) {
            lease.verify();
            verifySource();
            return !expected.fenced() && expected.equals(gate.state());
        } catch (final IOException | RuntimeException unavailable) {
            return false;
        }
    }

    private String encodeLearning(final BestieLearningService.Tick result) {
        final var encoder = Base64.getUrlEncoder().withoutPadding();
        final var reasons = result.reasons().stream()
                .map(reason -> encoder.encodeToString(reason.getBytes(StandardCharsets.UTF_8)))
                .collect(joining("."));
        // Keep the existing bounded frame; counts remain exact even for a large source issue list.
        return result.calls() + ":" + result.reused() + ":"
                + (reasons.length() <= 1200
                        ? reasons
                        : encoder.encodeToString("control-result-reasons-truncated".getBytes(StandardCharsets.UTF_8)));
    }

    private void verifySource() throws IOException {
        ownership.verify();
        final var directory = gate.home().resolve("state/service");
        if (closed
                || !directoryIdentity.equals(
                        ServiceAdmissionGate.privatePath(directory, true).fileKey())
                || !keyIdentity.equals(ServiceAdmissionGate.privatePath(directory.resolve("key"), false)
                        .fileKey())
                || !socketIdentity.equals(ServiceAdmissionGate.privatePath(directory.resolve("s"), false)
                        .fileKey())
                || !java.security.MessageDigest.isEqual(key, ServiceControlChannel.key(directory.resolve("key")))) {
            throw new IOException("Revoked service control source ownership");
        }
    }

    @Override
    public void close() {
        beginClose();
        IOException failure = null;
        try {
            if (server != null) {
                server.close();
            }
        } catch (final IOException unclosed) {
            failure = unclosed;
        }
        for (final var client : clients) {
            try {
                client.close();
            } catch (final IOException unclosed) {
                if (failure == null) {
                    failure = unclosed;
                } else {
                    failure.addSuppressed(unclosed);
                }
            }
        }
        if (io != null) {
            io.shutdownNow();
            if (handlers.contains(Thread.currentThread())) {
                throw new IllegalStateException("Service control handler cannot join itself; ownership retained");
            }
            try {
                if (!io.awaitTermination(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Service control handlers remain pending; ownership retained");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Service control join interrupted; ownership retained", interrupted);
            }
        }
        if (failure != null) {
            throw new UncheckedIOException(failure);
        }
        // Names and durable fence/uncertainty survive. A lost listener is not closure evidence.
    }

    void beginClose() {
        stopBoundary.lock();
        try {
            closed = true;
        } finally {
            stopBoundary.unlock();
        }
    }
}
