/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.service.ServiceControlChannel.RestorationOutcome;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/** Model-free reader/client. Construction and missing-peer inspection neither provision nor listen. */
public final class ServiceControlClient implements ServiceLifecycle.DrainController, ServiceLifecycle.HealthProbe {
    public static final String RESTORE_ACCEPTANCE = "restore-admissions-no-replay";
    private final ServiceAdmissionGate gate;

    public ServiceControlClient(final ServiceAdmissionGate gate) {
        this.gate = java.util.Objects.requireNonNull(gate);
    }

    /** No offline fallback, provisioning, service activation, or automatic retry after uncertain contact. */
    public BestieLearningService.Tick learn() throws IOException {
        return exchange(ServiceControlChannel.Operation.LEARN).learning();
    }

    public String recover(final String payload) throws IOException {
        return exchange(ServiceControlChannel.Operation.RECOVER, payload).payload();
    }

    public Restoration checkRestoration() throws IOException {
        return restoration(exchange(ServiceControlChannel.Operation.RESTORE_CHECK));
    }

    public Restoration restoreAdmissions(final String generation, final String revision, final String acceptance)
            throws IOException {
        if (!generation.matches("[A-Za-z0-9_-]{1,64}")
                || !revision.matches("[1-9][0-9]{0,18}")
                || Long.parseLong(revision) <= 0
                || !RESTORE_ACCEPTANCE.equals(acceptance)) {
            throw new IllegalArgumentException("Invalid admission restoration confirmation");
        }
        return restoration(exchange(
                ServiceControlChannel.Operation.RESTORE_APPLY, restorationConsent(generation, revision, acceptance)));
    }

    static String restorationConsent(final String generation, final String revision, final String acceptance) {
        return generation + ":" + revision + ":" + acceptance;
    }

    private Restoration restoration(final Reply reply) throws IOException {
        final var outcome = RestorationOutcome.fromWire(reply.payload());
        return new Restoration(
                outcome.status(),
                outcome.reason(),
                reply.state().generation(),
                Long.toString(reply.state().revision()));
    }

    public record Restoration(String status, String reason, String generation, String revision) {}

    /** The restoration may have committed; never redispatch on loss of its current reply. */
    public static final class RestorationReplyUnavailable extends IOException {
        private RestorationReplyUnavailable(final Exception cause) {
            super("Current admission restoration reply unavailable after possible dispatch", cause);
        }
    }

    /** The recovery payload may have reached the controller, but no current reply was verified. */
    public static final class RecoveryReplyUnavailable extends IOException {
        private RecoveryReplyUnavailable(final Exception cause) {
            super("Current recovery reply unavailable after possible dispatch", cause);
        }
    }

    @Override
    public ServiceLifecycle.Health observe() {
        try {
            final var state = exchange(ServiceControlChannel.Operation.STATUS).state();
            return new ServiceLifecycle.Health(
                    !state.fenced(),
                    state.fenced(),
                    state.fenced() ? "draining: admissions fenced" : "authenticated controller ready");
        } catch (final IOException | RuntimeException unknown) {
            return new ServiceLifecycle.Health(
                    false, true, "unknown: controller identity or current proof unavailable");
        }
    }

    @Override
    public ServiceLifecycle.DrainLease stopAdmissionsAndDrain(final Path home) throws IOException {
        if (!gate.home().equals(home)) {
            throw new IOException("Wrong service home");
        }
        ServiceAdmissionGate.privatePath(gate.home().resolve("state/service"), true);
        final var gatePath = gate.home().resolve("state/service/gate.lock");
        final var gateIdentity =
                ServiceAdmissionGate.privatePath(gatePath, false).fileKey();
        final var current = gate.state();
        // A journal-backed closed fence survives controller shutdown. Never turn lost contact
        // into proof: every other state still requires the authenticated live DRAIN exchange.
        final var receipt = current.revision() > 0
                        && !current.generation().isEmpty()
                        && !current.request().isEmpty()
                        && current.fenced()
                        && current.closed()
                ? current
                : exchange(ServiceControlChannel.Operation.DRAIN).state();
        final ServiceAdmissionGate.Lease exclusion;
        try {
            exclusion = gate.tryExclusive();
        } catch (final UncheckedIOException failure) {
            throw failure.getCause();
        } catch (final RuntimeException busy) {
            throw new IOException("Service gate busy; drain refused", busy);
        }
        try {
            if (!gateIdentity.equals(
                    ServiceAdmissionGate.privatePath(gatePath, false).fileKey())) {
                throw new IOException("Service gate replaced; drain refused");
            }
            validate(receipt);
            exclusion.verify();
            return new ServiceLifecycle.DrainLease() {
                private boolean closed;

                @Override
                public ServiceLifecycle.DrainEvidence currentEvidence() throws IOException {
                    if (closed) {
                        throw new IOException("Drain lease closed; durable fence remains held");
                    }
                    validate(receipt);
                    exclusion.verify();
                    return new ServiceLifecycle.DrainEvidence(true, true, true, true, true, true);
                }

                @Override
                public void close() {
                    if (!closed) {
                        closed = true;
                        exclusion.close();
                    }
                }
            };
        } catch (final IOException | RuntimeException failure) {
            exclusion.close();
            throw failure;
        }
    }

    private void validate(final ServiceAdmissionGate.State receipt) throws IOException {
        if (!receipt.equals(gate.state())
                || receipt.revision() <= 0
                || receipt.generation().isEmpty()
                || receipt.request().isEmpty()
                || !receipt.fenced()
                || !receipt.closed()
                || !gate.workersKnownEmpty()
                || !gate.foregroundClosed()) {
            throw new IOException("Unconfirmed service drain: worker descendant backend cannot attest prior handoffs or"
                    + " foreground owner is active, unreachable or unverified; durable fence and"
                    + " ownership retained");
        }
    }

    private Reply exchange(final ServiceControlChannel.Operation operation) throws IOException {
        return exchange(operation, null);
    }

    private Reply exchange(final ServiceControlChannel.Operation operation, final String payload) throws IOException {
        final var directory = gate.home().resolve("state/service");
        ServiceAdmissionGate.privatePath(directory, true);
        final var credential = directory.resolve("key");
        final var socket = directory.resolve("s");
        final var keyIdentity =
                ServiceAdmissionGate.privatePath(credential, false).fileKey();
        final var socketIdentity =
                ServiceAdmissionGate.privatePath(socket, false).fileKey();
        final var key = ServiceControlChannel.key(credential);
        var recoveryMayHaveDispatched = false;
        var restorationMayHaveDispatched = false;
        try (final var channel = ServiceControlChannel.connect(socket)) {
            final var wire = new ServiceControlChannel(channel);
            final var hello = wire.read(key).split(":", -1);
            if (hello.length != 3 || !hello[0].matches("[a-f0-9]{64}")) {
                throw new IOException("Invalid controller challenge");
            }
            final var inspect = operation == ServiceControlChannel.Operation.RECOVER || operation.restoration();
            final var before = inspect ? gate.inspectState() : gate.state();
            if (!before.generation().equals(hello[1])
                    || !Long.toString(before.revision()).equals(hello[2])) {
                throw new IOException("Stale controller generation or revision");
            }
            final var request = ServiceControlChannel.nonce();
            final var challenge = ServiceControlChannel.nonce();
            wire.write(key, String.join(":", hello[0], hello[1], hello[2], request, challenge, operation.wireValue()));
            if (operation == ServiceControlChannel.Operation.DRAIN) {
                wire.awaitDrain();
            } else if (operation == ServiceControlChannel.Operation.LEARN) {
                wire.awaitLearning();
            } else if (operation == ServiceControlChannel.Operation.RECOVER) {
                wire.awaitRecovery();
                // A failed write does not prove that the controller missed the payload.
                recoveryMayHaveDispatched = true;
                wire.write(key, hello[0] + ":" + request + ":" + payload);
            } else if (operation.restoration()) {
                wire.awaitRecovery();
                if (operation == ServiceControlChannel.Operation.RESTORE_APPLY) {
                    restorationMayHaveDispatched = true;
                    wire.write(key, hello[0] + ":" + request + ":" + payload);
                }
            }
            final var reply = wire.read(key).split(":", -1);
            if (reply.length
                            != (operation == ServiceControlChannel.Operation.LEARN
                                    ? 10
                                    : operation.restoration() ? 8 : 7)
                    || !hello[0].equals(reply[0])
                    || !hello[1].equals(reply[1])
                    || !request.equals(reply[3])
                    || !challenge.equals(reply[4])
                    || !keyIdentity.equals(
                            ServiceAdmissionGate.privatePath(credential, false).fileKey())
                    || !socketIdentity.equals(
                            ServiceAdmissionGate.privatePath(socket, false).fileKey())
                    || !java.security.MessageDigest.isEqual(key, ServiceControlChannel.key(credential))) {
                throw new IOException("Revoked, replaced or forged controller proof");
            }
            final var after = inspect ? gate.inspectState() : gate.state();
            if (!after.generation().equals(reply[1])
                    || !Long.toString(after.revision()).equals(reply[2])
                    || !Boolean.toString(after.fenced()).equals(reply[5])
                    || !Boolean.toString(after.closed()).equals(reply[6])
                    || (operation == ServiceControlChannel.Operation.DRAIN && !request.equals(after.request()))) {
                throw new IOException("Controller receipt no longer current");
            }
            if (operation == ServiceControlChannel.Operation.LEARN) {
                if (after.fenced() || !after.equals(before)) {
                    throw new IOException("Learning controller authority revoked");
                }
                try {
                    final var calls = Integer.parseInt(reply[7]);
                    final var reused = Integer.parseInt(reply[8]);
                    if (calls < 0 || reused < 0) {
                        throw new IllegalArgumentException("Negative learning counts");
                    }
                    final var reasons = reply[9].isEmpty()
                            ? List.<String>of()
                            : Arrays.stream(reply[9].split("\\.", -1))
                                    .map(value ->
                                            new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8))
                                    .toList();
                    return new Reply(after, new BestieLearningService.Tick(calls, reused, reasons), null);
                } catch (final IllegalArgumentException malformed) {
                    throw new IOException("Invalid learning receipt", malformed);
                }
            }
            if (operation == ServiceControlChannel.Operation.RECOVER) {
                if (!after.equals(before)) {
                    throw new IOException("Recovery controller authority changed");
                }
                final var result = wire.read(key);
                final var prefix = challenge + ":" + request + ":";
                if (!result.startsWith(prefix) || !after.equals(gate.inspectState())) {
                    throw new IOException("Recovery controller authority changed");
                }
                return new Reply(after, null, result.substring(prefix.length()));
            }
            if (operation.restoration()) {
                final var valid =
                        switch (RestorationOutcome.fromWire(reply[7])) {
                            case RESTORED ->
                                operation == ServiceControlChannel.Operation.RESTORE_APPLY
                                        && before.fenced()
                                        && !before.closed()
                                        && !after.fenced()
                                        && !after.closed()
                                        && after.request().isEmpty()
                                        && after.revision() > before.revision();
                            case ELIGIBLE ->
                                operation == ServiceControlChannel.Operation.RESTORE_CHECK
                                        && before.fenced()
                                        && !before.closed()
                                        && after.equals(before);
                            case STALE, DRAIN_STARTED, ALREADY_OPEN, RESOURCES_UNCONFIRMED -> after.equals(before);
                        };
                if (!valid) {
                    throw new IOException("Unverified admission restoration receipt");
                }
                return new Reply(after, null, reply[7]);
            }
            return new Reply(after, null, null);
        } catch (final IOException | RuntimeException failure) {
            if (restorationMayHaveDispatched) {
                throw new RestorationReplyUnavailable(failure);
            }
            if (recoveryMayHaveDispatched) {
                throw new RecoveryReplyUnavailable(failure);
            }
            if (failure instanceof UncheckedIOException unchecked) {
                throw unchecked.getCause();
            }
            throw failure;
        }
    }

    private record Reply(ServiceAdmissionGate.State state, BestieLearningService.Tick learning, String payload) {}
}
