/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.gitproxy.GitPublicationProtocol;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Controller-owned publication accounting, not write authority or a publisher. All reservations,
 * including uncertain ones, consume the original logical run's allowance. Callers must separately
 * hold repository/ref claims, validate staged objects, reauthorize and enforce expected-head writes.
 * No method dispatches Git or accepts worker/model proof of remote completion.
 */
public final class BestieGitPublicationLedger {
    private static final String KIND = "git-publication-ledger";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern OBJECT = Pattern.compile("[a-f0-9]{40}");
    private static final Pattern REF = Pattern.compile("refs/heads/[A-Za-z0-9][A-Za-z0-9_/-]{0,190}");
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;

    public BestieGitPublicationLedger(final BestieJournal journal, final JsonMapper mapper, final Clock clock) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Exact non-secret identity. Initial slice supports SHA-1 branches, not tags or deletion. */
    @JsonModel
    public record Intent(
            String run,
            String operation,
            String repository,
            String ref,
            String expectedOld,
            String candidate,
            String tree,
            String authorityFingerprint,
            String requestDigest,
            int requestBytes) {
        public Intent {
            require(id(run) && id(operation) && id(repository));
            require(ref != null && REF.matcher(ref).matches() && !ref.contains("//") && !ref.endsWith("/"));
            require(object(expectedOld) && object(candidate) && object(tree));
            require(!expectedOld.equals("0".repeat(40))
                    && !candidate.equals("0".repeat(40))
                    && !candidate.equals(expectedOld));
            require(!tree.equals("0".repeat(40)));
            require(authorityFingerprint != null
                    && DIGEST.matcher(authorityFingerprint).matches());
            require(requestDigest != null && DIGEST.matcher(requestDigest).matches());
            require(requestBytes > 0 && requestBytes <= 16 * 1024 * 1024 + 1024);
        }

        /** Bind all local validated request metadata; this does not establish trusted base provenance. */
        public static Intent prepared(
                final String run,
                final String operation,
                final String repository,
                final String authorityFingerprint,
                final GitPublicationProtocol.Request request) {
            Objects.requireNonNull(request);
            final var candidate = request.outbound().candidate();
            return new Intent(
                    run,
                    operation,
                    repository,
                    request.ref(),
                    request.expectedOld(),
                    candidate.candidate(),
                    candidate.candidateTree(),
                    authorityFingerprint,
                    request.bodyDigest(),
                    request.body().length);
        }
    }

    /** Immutable admitted allowance. Reconfiguration cannot reset or widen an existing run. */
    @JsonModel
    public record Limits(int publications, String deadline) {
        public Limits {
            require(publications > 0 && publications <= 128 && deadline != null);
            require(Instant.parse(deadline).toString().equals(deadline));
        }
    }

    @JsonModel
    public enum State {
        RESERVED,
        UNCERTAIN,
        CONFIRMED
    }

    @JsonModel
    public record Publication(Intent intent, State state) {
        public Publication {
            Objects.requireNonNull(intent);
            Objects.requireNonNull(state);
        }
    }

    @JsonModel
    public record Account(
            int version, String run, Limits limits, boolean expired, Map<String, Publication> publications) {
        public Account {
            require(version == 2 && id(run) && limits != null && publications != null);
            publications = Map.copyOf(publications);
            require(publications.size() <= limits.publications());
            publications.forEach((key, value) -> require(value != null
                    && key.equals(value.intent().operation())
                    && run.equals(value.intent().run())));
        }
    }

    public Account inspect(final String run) {
        return load(run).account();
    }

    /** Commit intent and reserve one allowance atomically, before any upstream mutation. */
    public Publication reserve(final Intent intent, final Limits limits, final long expectedRevision) {
        Objects.requireNonNull(intent);
        Objects.requireNonNull(limits);
        final var loaded = load(intent.run());
        final var previous = loaded.account();
        final var values = new LinkedHashMap<String, Publication>();
        if (previous != null) {
            require(previous.limits().equals(limits));
            values.putAll(previous.publications());
            final var existing = values.get(intent.operation());
            if (existing != null) {
                require(existing.intent().equals(intent));
                return existing; // replay never grants dispatch permission
            }
            requireActive(loaded, expectedRevision);
        }
        require(clock.instant().isBefore(Instant.parse(limits.deadline())) && values.size() < limits.publications());
        // Independent unresolved operations on the same ref must reconcile first.
        require(values.values().stream()
                .noneMatch(p -> p.state() != State.CONFIRMED
                        && p.intent().repository().equals(intent.repository())
                        && p.intent().ref().equals(intent.ref())));
        final var reserved = new Publication(intent, State.RESERVED);
        values.put(intent.operation(), reserved);
        persist(loaded, expectedRevision, new Account(2, intent.run(), limits, false, values));
        return reserved;
    }

    /**
     * Grants permission for ONE caller-owned dispatch only after UNCERTAIN is durable. A thrown
     * commit, restart or repeated call never returns permission. There is deliberately no resume or
     * reset operation: even a crash before transmission requires independent reconciliation.
     * The supplied body must come from the validated prepared request used to construct the intent;
     * this accounting boundary verifies exact bytes, not Git semantics or base provenance.
     * Revalidate policy/credentials at the actual transport boundary as well.
     */
    public Dispatch begin(final Intent expected, final byte[] preparedBody, final long expectedRevision) {
        Objects.requireNonNull(expected);
        Objects.requireNonNull(preparedBody);
        require(preparedBody.length == expected.requestBytes());
        final var body = preparedBody.clone();
        require(digest(body).equals(expected.requestDigest()));
        final var run = expected.run();
        final var operation = expected.operation();
        final var loaded = load(run);
        final var account = Objects.requireNonNull(loaded.account(), "Missing publication account");
        requireActive(loaded, expectedRevision);
        final var publication = publication(account, operation);
        require(publication.intent().equals(expected));
        require(publication.state() == State.RESERVED);
        final var values = new LinkedHashMap<>(account.publications());
        values.put(operation, new Publication(publication.intent(), State.UNCERTAIN));
        persist(loaded, expectedRevision, new Account(2, run, account.limits(), false, values));
        return new Dispatch(publication.intent(), body);
    }

    /**
     * Single-consumption local handoff, not a transport or a remote write grant. The controller must
     * still reauthorize and use a qualified one-attempt transport. Consuming or losing the handoff
     * does not settle uncertainty; it can never be recreated after begin commits.
     */
    public static final class Dispatch {
        private final Intent intent;
        private final byte[] body;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private Dispatch(final Intent intent, final byte[] body) {
            this.intent = intent;
            this.body = body;
        }

        public Intent intent() {
            return intent;
        }

        public byte[] takeBody() {
            require(consumed.compareAndSet(false, true));
            return body.clone();
        }
    }

    private static String digest(final byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException("Required SHA-256 unavailable", error);
        }
    }

    /**
     * Trusted controller reconciliation boundary: supply an independently observed exact ref,
     * commit and tree, never the push response or worker output alone. A mismatching observation
     * leaves the intent uncertain. Confirmation does not refund allowances or prove task drainage.
     */
    public Publication confirm(
            final String run,
            final String operation,
            final String observedRef,
            final String observedCommit,
            final String observedTree,
            final long expectedRevision) {
        final var loaded = load(run);
        final var account = Objects.requireNonNull(loaded.account(), "Missing publication account");
        final var publication = publication(account, operation);
        final var intent = publication.intent();
        require(intent.ref().equals(observedRef)
                && intent.candidate().equals(observedCommit)
                && intent.tree().equals(observedTree));
        require(publication.state() != State.RESERVED);
        if (publication.state() == State.CONFIRMED) {
            return publication;
        }
        final var confirmed = new Publication(intent, State.CONFIRMED);
        final var values = new LinkedHashMap<>(account.publications());
        values.put(operation, confirmed);
        persist(loaded, expectedRevision, new Account(2, run, account.limits(), account.expired(), values));
        return confirmed;
    }

    private void requireActive(final Loaded loaded, final long expectedRevision) {
        final var account = loaded.account();
        require(!account.expired());
        if (!clock.instant().isBefore(Instant.parse(account.limits().deadline()))) {
            // Once observed, expiry survives rollback and a fresh controller instance.
            persist(
                    loaded,
                    expectedRevision,
                    new Account(2, account.run(), account.limits(), true, account.publications()));
            throw new IllegalStateException("Git publication deadline expired");
        }
    }

    private Publication publication(final Account account, final String operation) {
        require(id(operation));
        return Objects.requireNonNull(account.publications().get(operation), "Missing publication intent");
    }

    private Loaded load(final String run) {
        require(id(run));
        final var view = journal.readView(Set.of(KIND));
        BestieJournal.Entry latest = null;
        for (final var entry : view.snapshot().entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(KIND)
                    && entry.entityId().equals(run)) {
                latest = entry;
            }
        }
        if (latest == null) {
            return new Loaded(view.snapshot().revision(), null);
        }
        final var bytes = view.content().get(latest);
        // Never reinterpret purged/unknown safety state as a fresh allowance.
        require(bytes != null);
        final var account = mapper.fromBytes(Account.class, bytes);
        require(account != null && account.run().equals(run));
        return new Loaded(view.snapshot().revision(), account);
    }

    private void persist(final Loaded loaded, final long expectedRevision, final Account account) {
        require(loaded.revision() == expectedRevision);
        // A unique transaction ID matters: idempotent commit replay MUST NOT grant begin twice
        // to callers that concurrently observed RESERVED at the same revision.
        journal.commit(
                UUID.randomUUID().toString(),
                expectedRevision,
                KIND,
                account.run(),
                mapper.toString(account).getBytes(UTF_8));
    }

    private record Loaded(long revision, Account account) {}

    private static boolean id(final String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static boolean object(final String value) {
        return value != null && OBJECT.matcher(value).matches();
    }

    private static void require(final boolean condition) {
        if (!condition) {
            throw new IllegalStateException("Git publication requires reconciliation or renewed admission");
        }
    }
}
