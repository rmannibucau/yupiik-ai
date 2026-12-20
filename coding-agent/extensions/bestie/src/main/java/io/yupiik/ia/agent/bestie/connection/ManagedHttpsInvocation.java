/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.connection;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Controller-local admission and single-dispatch handle. Not a worker API or a durable invocation receipt. */
public final class ManagedHttpsInvocation implements AutoCloseable {
    public static final String CONTRACT = "bestie.managed-https.status.v1";
    private static final String DEFAULT_TRUST_POLICY = "jdk-default-trust/hostname-verification/direct/no-credentials";
    private static final int MAX_OPERATIONS = 32;

    private final Scope scope;
    private final Binding binding;
    private boolean used;
    private boolean closed;
    private NamedHttpsReads active;

    public ManagedHttpsInvocation(final Scope scope, final Binding binding) {
        if (scope == null || binding == null || !scope.runId.equals(binding.runId())) {
            throw denied();
        }
        this.scope = scope;
        this.binding = binding;
    }

    /** A task selection is a restriction, not a grant. Omission grants nothing; invalid explicit requests reject admission. */
    public static Scope admit(final String runId, final Selection task, final OwnerPolicy owner, final Route route) {
        if (!validBindingId(runId)) {
            throw denied();
        }
        if (task == null || task.operations().isEmpty()) {
            return new Scope(runId, Map.of());
        }
        if (owner == null || route != Route.QUALIFIED_STATUS_V1) {
            throw denied();
        }
        final var pins = new HashMap<Name, Grant>();
        for (final var name : task.operations()) {
            final var operation = owner.operations().get(name);
            if (operation == null) {
                throw denied();
            }
            pins.put(name, grant(name, owner, operation));
        }
        return new Scope(runId, pins);
    }

    /**
     * Only the two names may originate from the worker. Embedding code must authenticate the binding and supply the
     * current owner policy and independently qualified route. Empty means refused before transport dispatch.
     * Create at most one handle for an invocation and close it on cancellation or revocation.
     */
    public Optional<NamedHttpsReads.Outcome> dispatch(
            final Binding authenticated,
            final OwnerPolicy currentOwner,
            final Route currentRoute,
            final String connection,
            final String operation) {
        return dispatch(authenticated, currentOwner, currentRoute, connection, operation, null, null, null);
    }

    /**
     * Controller-local dispatch with a durable one-slot attempt ceiling. The caller still owns authentication,
     * authority revocation and the fencing of the supplied policy snapshot. No receipt proves effects or drainage.
     */
    public Optional<NamedHttpsReads.Outcome> dispatchRecorded(
            final Binding authenticated,
            final OwnerPolicy currentOwner,
            final Route currentRoute,
            final String connection,
            final String operation,
            final ManagedHttpsEvidence evidence) {
        return dispatch(
                authenticated,
                currentOwner,
                currentRoute,
                connection,
                operation,
                Objects.requireNonNull(evidence),
                null,
                null);
    }

    /** Controller path: revalidate before sending and release the dispatch fence without awaiting the peer. */
    public Optional<NamedHttpsReads.Outcome> dispatchFenced(
            final Binding authenticated,
            final OwnerPolicy currentOwner,
            final String connection,
            final String operation,
            final ManagedHttpsEvidence evidence,
            final Runnable beforeSend,
            final Runnable submitted) {
        return dispatch(
                authenticated,
                currentOwner,
                Route.QUALIFIED_STATUS_V1,
                connection,
                operation,
                Objects.requireNonNull(evidence),
                Objects.requireNonNull(beforeSend),
                Objects.requireNonNull(submitted));
    }

    private Optional<NamedHttpsReads.Outcome> dispatch(
            final Binding authenticated,
            final OwnerPolicy currentOwner,
            final Route currentRoute,
            final String connection,
            final String operation,
            final ManagedHttpsEvidence evidence,
            final Runnable beforeSend,
            final Runnable submitted) {
        final NamedHttpsReads adapter;
        final ManagedHttpsEvidence.Pending pending;
        synchronized (this) {
            if (closed
                    || used
                    || !binding.equals(authenticated)
                    || currentRoute != Route.QUALIFIED_STATUS_V1
                    || currentOwner == null
                    || !validName(connection)
                    || !validName(operation)
                    || Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            final var name = new Name(connection, operation);
            final var pin = scope.grants.get(name);
            final var target = currentOwner.operations().get(name);
            if (pin == null || target == null || !pin.equals(grant(name, currentOwner, target))) {
                return Optional.empty();
            }
            used = true;
            pending = evidence == null
                    ? null
                    : evidence.begin(binding, pin, submitted != null).orElse(null);
            if (evidence != null && pending == null) {
                return Optional.empty();
            }
            try {
                adapter = new NamedHttpsReads(Map.of(operation, target), currentOwner.transport());
            } catch (final IllegalStateException e) {
                return observe(evidence, pending, NamedHttpsReads.Outcome.FAILED);
            }
            active = adapter;
        }

        final NamedHttpsReads.Outcome outcome;
        try {
            final var observed =
                    submitted == null ? adapter.read(operation) : adapter.read(operation, beforeSend, submitted);
            synchronized (this) {
                outcome = closed ? NamedHttpsReads.Outcome.CANCELLED : observed;
            }
        } finally {
            synchronized (this) {
                shutdownActive();
            }
            if (submitted != null) {
                submitted.run(); // Idempotent fence release, including a failed submission.
            }
        }
        final var result = observe(evidence, pending, outcome);
        if (submitted != null && adapter.awaitTermination()) {
            evidence.drained(pending);
        }
        return result;
    }

    private static Optional<NamedHttpsReads.Outcome> observe(
            final ManagedHttpsEvidence evidence,
            final ManagedHttpsEvidence.Pending pending,
            final NamedHttpsReads.Outcome outcome) {
        if (evidence != null) {
            evidence.observe(pending, outcome);
        }
        return Optional.of(outcome);
    }

    @Override
    public synchronized void close() {
        closed = true;
        shutdownActive();
    }

    private void shutdownActive() {
        if (active != null) {
            active.close();
            active = null;
        }
    }

    private static Grant grant(final Name name, final OwnerPolicy owner, final NamedHttpsReads.Operation operation) {
        final var trustId = owner.transport() == null ? "" : owner.transport().trustId();
        // Keep existing pins valid for JVM-default trust only.
        final var trustPolicy = trustId.isEmpty()
                ? DEFAULT_TRUST_POLICY
                : "custom-trust/hostname-verification/direct/no-credentials:" + trustId;
        // A fixed field order, newline separators and a format version. None of the variable fields permits a newline.
        final var metadata = String.join(
                "\n",
                CONTRACT,
                trustPolicy,
                name.connection(),
                name.operation(),
                operation.target().toASCIIString(),
                Long.toString(operation.timeout().toNanos()),
                Integer.toString(operation.maxBodyBytes()));
        try {
            final var digest = MessageDigest.getInstance("SHA-256").digest(metadata.getBytes(UTF_8));
            return new Grant(CONTRACT, name, owner.revision(), HexFormat.of().formatHex(digest));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot fingerprint managed HTTPS operation");
        }
    }

    private static boolean validName(final String name) {
        return name != null && name.length() <= 64 && name.matches("[a-z][a-z0-9-]{0,63}");
    }

    static boolean validBindingId(final String id) {
        return id != null && id.length() <= 128 && id.matches("[A-Za-z0-9][A-Za-z0-9._:-]*");
    }

    private static IllegalArgumentException denied() {
        return new IllegalArgumentException("Invalid or unauthorized managed HTTPS scope");
    }

    /** This marker must be asserted by trusted embedding code, never read from task or worker data. */
    public enum Route {
        QUALIFIED_STATUS_V1,
        UNQUALIFIED
    }

    public record Name(String connection, String operation) {
        public Name {
            if (!validName(connection) || !validName(operation)) {
                throw denied();
            }
        }
    }

    public record Selection(String contract, Set<Name> operations) {
        public Selection {
            if (!CONTRACT.equals(contract) || operations == null || operations.size() > MAX_OPERATIONS) {
                throw denied();
            }
            operations = Set.copyOf(operations);
        }
    }

    /** Supply an empty map for a disabled policy, or omit disabled operations from the immutable snapshot. */
    public record OwnerPolicy(
            String revision, Map<Name, NamedHttpsReads.Operation> operations, RestrictedHttps transport) {
        public OwnerPolicy(final String revision, final Map<Name, NamedHttpsReads.Operation> operations) {
            this(revision, operations, null);
        }

        public OwnerPolicy {
            if (!validBindingId(revision) || operations == null || operations.size() > MAX_OPERATIONS) {
                throw denied();
            }
            operations = Map.copyOf(operations);
        }
    }

    /** Process is an opaque incarnation ID, not a reusable PID; session is an ID, not an authentication secret. */
    public record Binding(String runId, String attempt, long generation, String process, String session) {
        public Binding {
            if (!validBindingId(runId)
                    || !validBindingId(attempt)
                    || generation < 1
                    || !validBindingId(process)
                    || !validBindingId(session)) {
                throw denied();
            }
        }
    }

    public record Grant(String contract, Name name, String ownerRevision, String fingerprint) {}

    /** Only admission or exact narrowing can create a scope. Metadata is not itself dispatch authority. */
    public static final class Scope {
        private final String runId;
        private final Map<Name, Grant> grants;

        private Scope(final String runId, final Map<Name, Grant> grants) {
            this.runId = runId;
            this.grants = Map.copyOf(grants);
        }

        public Map<Name, Grant> grants() {
            return grants;
        }

        public Scope narrow(final Selection child) {
            if (child == null) {
                return new Scope(runId, Map.of());
            }
            final var retained = new HashMap<Name, Grant>();
            for (final var name : child.operations()) {
                final var grant = grants.get(name);
                if (grant == null) {
                    throw denied();
                }
                retained.put(name, grant);
            }
            return new Scope(runId, retained);
        }
    }
}
