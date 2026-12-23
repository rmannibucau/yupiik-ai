/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.SessionStorageLayout;
import io.yupiik.ia.agent.gitproxy.EmbeddedGitProxy;
import io.yupiik.ia.agent.gitproxy.GitPackPreflight;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;

/** Controller-owned logical-run listeners and one-shot invocation capabilities. Construction is inert. */
public final class BestieGitService implements AutoCloseable {
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final String MEDIATED_EFFECTS = "git-mediated-effects";
    private final Path home;
    private final BestieGitPolicy policy;
    private final SecretRegistry secrets;
    private final Clock clock;
    private final SSLContext upstreamTls;
    private final KnowledgeRecords records;
    private final ServiceAdmissionGate gate;
    private final BestieGitPublicationLedger publications;
    private final Supplier<BestieGitPublisher> publisher;
    private final Map<String, Owner> owners = new ConcurrentHashMap<>();
    private final Map<String, Invocation> invocations = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweep = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("bestie-git-revocation").factory());
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    // Written under the home gate. Neither flag is admission or durable drain authority.
    private boolean fenceCompleted;
    private volatile boolean localCloseComplete;

    public BestieGitService(
            final Path home,
            final BestieGitPolicy policy,
            final SecretRegistry secrets,
            final Clock clock,
            final SSLContext upstreamTls,
            final KnowledgeRecords records,
            final ServiceAdmissionGate gate,
            final BestieGitPublicationLedger publications,
            final Supplier<BestieGitPublisher> publisher) {
        this.home = home;
        this.policy = policy;
        this.secrets = secrets;
        this.clock = clock;
        this.upstreamTls = upstreamTls;
        this.records = Objects.requireNonNull(records);
        this.gate = Objects.requireNonNull(gate);
        this.publications = Objects.requireNonNull(publications);
        this.publisher = Objects.requireNonNull(publisher);
        if (!home.toAbsolutePath().normalize().equals(gate.home())) {
            throw new IllegalArgumentException("Git service requires the shared home gate");
        }
    }

    /** Private IPC only: never put this record in a durable run, observation or diagnostic. */
    @JsonModel
    public record Handoff(
            String session,
            Map<String, String> repositories,
            String username,
            String password,
            String socket,
            int port,
            String mediation) {
        public Handoff {
            repositories = Map.copyOf(repositories);
        }

        @Override
        public String toString() {
            return "GitHandoff[private]";
        }
    }

    public Handoff open(final Run run, final String session, final Runnable liveAuthority) {
        return gate.admitted(() -> openAdmitted(run, session, liveAuthority));
    }

    /**
     * Trusted private-home owner entry, not worker authority or an invocation continuation.
     * Only the existing logical-run operation can be observed. Expired invocation/publication
     * budgets are not renewed: this independent, bounded read cannot dispatch a publication.
     * Confirmation deliberately does not settle controller resources, effects or worker termination.
     */
    public BestieGitReconciliation reconcile(
            final CoordinatorRecords coordinator, final String runId, final String operation) {
        if (runId == null
                || operation == null
                || !SESSION.matcher(runId).matches()
                || !SESSION.matcher(operation).matches()) {
            throw new IllegalArgumentException("Git reconciliation requires an exact run and operation");
        }
        try (final var lease = gate.tryExclusive()) {
            lease.verify();
            gate.requireOpen();
            try {
                ServiceAdmissionGate.privatePath(home, true);
                final var run = coordinator.read().state().runs().get(runId);
                if (run == null || !runId.equals(run.id())) {
                    throw new SecurityException("Git reconciliation run unavailable");
                }
                policy.revalidate(run.spec());
                final var pin = policy.retained(run.spec());
                final var account = publications.inspect(runId);
                final var existing =
                        account == null ? null : account.publications().get(operation);
                if (existing == null || existing.state() == BestieGitPublicationLedger.State.RESERVED) {
                    throw new SecurityException("Git reconciliation requires an existing dispatched operation");
                }
                final var intent = existing.intent();
                final var selected = pin.grants().get(intent.repository());
                if (selected == null
                        || selected.grant().anonymous()
                        || selected.grant().publication() == null
                        || !selected.grant().publication().ref().equals(intent.ref())
                        || !selected.grant().publication().allowance().equals(account.limits())) {
                    throw new SecurityException("Git reconciliation selection changed");
                }
                final var grant = selected.grant();
                final var repository = new BestieGitPublisher.Repository(
                        intent.repository(),
                        URI.create(grant.upstream()),
                        intent.ref(),
                        selectionFingerprint(pin),
                        BestieGitPublisher.ReceiverContract.QUALIFIED_GIT_EXPECTED_OLD);
                // Same exact binding used by the publisher, including original URI and full selection.
                // Check before even an idempotent receipt return (which does not invoke the publisher).
                final var binding = KnowledgeCatalog.claimDigest(repository.authorityFingerprint()
                        + '\n'
                        + repository.id()
                        + '\n'
                        + repository.uri().toASCIIString()
                        + '\n'
                        + repository.ref()
                        + '\n'
                        + repository.receiverContract().name());
                if (!binding.equals(intent.authorityFingerprint())) {
                    throw new SecurityException("Git reconciliation repository authority changed");
                }
                final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                final Runnable check = () -> {
                    gate.requireOpen();
                    if (closed.get()
                            || Thread.currentThread().isInterrupted()
                            || System.nanoTime() >= deadline
                            || !run.equals(coordinator.read().state().runs().get(runId))) {
                        throw new SecurityException("Git reconciliation authority changed or expired");
                    }
                    policy.revalidate(run.spec());
                    final var current = publications.inspect(runId);
                    if (current == null
                            || !current.limits().equals(account.limits())
                            || !current.publications().containsKey(operation)
                            || !current.publications().get(operation).intent().equals(intent)) {
                        throw new SecurityException("Git reconciliation intent changed");
                    }
                };
                final Supplier<String> authorization = () -> {
                    check.run();
                    final var value = policy.authorization(run.spec(), grant.alias(), repository.uri());
                    if (value == null || value.isBlank()) {
                        throw new SecurityException("Git reconciliation requires authentication");
                    }
                    secrets.registerMandatoryValues(value);
                    return value;
                };
                // Validate credentials even when returning an already durable successful receipt.
                authorization.get();
                if (existing.state() == BestieGitPublicationLedger.State.CONFIRMED) {
                    return new BestieGitReconciliation(1, existing, true);
                }
                final var result = publisher
                        .get()
                        .reconcile(
                                repository,
                                intent,
                                new GitPackPreflight.Limits(
                                        16 * 1024 * 1024 - 1024,
                                        4096,
                                        16 * 1024 * 1024,
                                        64 * 1024 * 1024,
                                        Duration.ofNanos(Math.max(1, deadline - System.nanoTime()))),
                                authorization,
                                (exact, mutation) -> {
                                    if (mutation || !repository.equals(exact)) {
                                        throw new SecurityException("Git reconciliation is read-only");
                                    }
                                    check.run();
                                },
                                () -> closed.get()
                                        || Thread.currentThread().isInterrupted()
                                        || System.nanoTime() >= deadline);
                return new BestieGitReconciliation(1, result, false);
            } catch (final IOException failure) {
                throw new UncheckedIOException(
                        "Git publication observation unavailable; existing debt retained", failure);
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException("Git reconciliation owner gate unavailable", failure);
        }
    }

    private Handoff openAdmitted(final Run run, final String session, final Runnable liveAuthority) {
        if (closed.get()
                || session == null
                || !SESSION.matcher(session).matches()
                || !clock.instant().isBefore(Instant.parse(run.invocationDeadline()))) {
            throw new SecurityException("Git invocation unavailable");
        }
        liveAuthority.run();
        checkSession(run, session);
        policy.revalidate(run.spec());
        final var pin = policy.retained(run.spec());
        if (pin.grants().isEmpty()) {
            throw new SecurityException("Git selection is empty");
        }
        if (pin.grants().values().stream()
                .map(s -> s.grant().publication())
                .filter(Objects::nonNull)
                .anyMatch(p -> !clock.instant().isBefore(Instant.parse(p.deadline())))) {
            throw new SecurityException("Git publication deadline expired");
        }

        final var owner = owners.computeIfAbsent(run.id(), ignored -> new Owner());
        final var receipts = resourceReceipts();
        if (owner.retired
                || receipts.containsKey(run.attempt())
                || effectReceipts().containsKey(run.attempt())
                || receipts.values().stream()
                        .anyMatch(r -> r.invocation().run().equals(run.id())
                                && (!attemptDrained(r.invocation().attempt(), receipts)
                                        || !effectsResolved(r.invocation(), null)))
                || effectReceipts().values().stream()
                        .anyMatch(
                                r -> r.invocation().run().equals(run.id()) && !effectsResolved(r.invocation(), null))) {
            throw new SecurityException("Git resources unavailable or not drained");
        }
        if (!owner.attempts.add(run.attempt())) {
            closeAttempt(run.attempt());
            throw new SecurityException("Git invocation already bound");
        }
        final var invocation = new Invocation(run, session, liveAuthority, pin);
        invocations.put(run.attempt(), invocation);
        try {
            // Both debts precede all allocation and capability authority. Never backfill effect proof
            // from a resource receipt, including after a partial commit/allocation failure.
            invocation.persistEffect(BestieGitReadOnlyReceipt.State.PENDING);
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    BestieGitResourceReceipt.KIND,
                    run.attempt(),
                    new BestieGitResourceReceipt(1, invocation.identity, false));
            if (owner.proxy == null) {
                owner.proxy = new EmbeddedGitProxy(
                        new InetSocketAddress("127.0.0.1", 0),
                        new EmbeddedGitProxy.Limits(16 * 1024 * 1024, 64 * 1024 * 1024, Duration.ofSeconds(30), 8),
                        clock,
                        upstreamTls);
            }
            final var aliases = invocation.grants;
            final var password = new String[1];
            invocation.scope = owner.proxy.open(
                    new EmbeddedGitProxy.Authority(run.id(), session, run.attempt()),
                    Instant.parse(run.invocationDeadline()),
                    aliases,
                    identity -> invocation.check(),
                    (identity, alias, upstream) -> {
                        invocation.check();
                        final var value = policy.authorization(run.spec(), alias, upstream);
                        if (value != null) {
                            secrets.registerMandatoryValues(value);
                        }
                        return value;
                    },
                    value -> {
                        secrets.registerMandatoryValues(value);
                        password[0] = value;
                    },
                    invocation::receive);
            invocation.persistEffect(BestieGitReadOnlyReceipt.State.PENDING);
            final var repositories = new HashMap<String, String>();
            aliases.keySet()
                    .forEach(alias -> repositories.put(
                            alias, invocation.scope.repository(alias).toString()));
            final var port = URI.create(repositories.values().iterator().next()).getPort();
            invocation.relay = new PrivateGitRelay(home, port);
            // Allocation proof is independent of permission to hand the capability to the worker.
            // A final authority denial must still allow these retained resources to prove cleanup.
            invocation.allocated = true;
            invocation.check();
            final var basic = Base64.getEncoder()
                    .encodeToString((invocation.scope.username() + ":" + password[0]).getBytes(StandardCharsets.UTF_8));
            secrets.registerMandatoryValues(basic, "Basic " + basic);
            if (started.compareAndSet(false, true)) {
                sweep.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.SECONDS);
            }
            return new Handoff(
                    session,
                    repositories,
                    invocation.scope.username(),
                    password[0],
                    invocation.relay.socket().toString(),
                    port,
                    aliases.values().stream().anyMatch(EmbeddedGitProxy.Grant::write)
                            ? "MEDIATED_GIT_PUBLICATION"
                            : "READ_ONLY_GIT_MEDIATION");
        } catch (final IOException failure) {
            invocation.close();
            closeAttempt(run.attempt());
            throw new UncheckedIOException("Git invocation unavailable", failure);
        } catch (final RuntimeException | Error failure) {
            invocation.close();
            closeAttempt(run.attempt());
            throw failure;
        }
    }

    /** One coherent durable join on every call. Excluded/missing latest records never fall back to history. */
    private void checkSession(final Run run, final String session) {
        final var view = records.readView(Set.of(
                BestieGitSessionBinding.KIND,
                "task-transcript-owner",
                "task-transcript-closed",
                "child-transcript-owner",
                "learning-source",
                "learning-source-revocation",
                "learning-source-expired"));
        final var binding =
                view.read(latest(view, BestieGitSessionBinding.KIND, session), BestieGitSessionBinding.class);
        final var expected = new BestieGitSessionBinding.InvocationIdentity(
                run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
        if (binding.version() != 1
                || !expected.equals(binding.invocation())
                || !session.equals(binding.session())
                || !SessionStorageLayout.isGeneratedSessionId(session)
                || expected.generation() <= 0
                || expected.pid() <= 0
                || expected.run() == null
                || expected.run().isBlank()
                || expected.attempt() == null
                || expected.attempt().isBlank()
                || expected.boot() == null
                || expected.boot().isBlank()
                || expected.processStart() == null
                || expected.processStart().isBlank()
                || view.entries("task-transcript-closed").stream()
                        .anyMatch(e -> e.entityId().equals(session))
                || view.entries("child-transcript-owner").stream()
                        .anyMatch(e -> e.entityId().equals(session))) {
            throw new SecurityException("Git task root binding unavailable");
        }
        final var owner =
                view.read(latest(view, "task-transcript-owner", session), BestieTaskTranscriptPurge.Ownership.class);
        if (!owner.equals(binding.owner())
                || !records.specFingerprint(run.spec()).equals(owner.invocation())) {
            throw new SecurityException("Git task root owner changed");
        }
        final var source =
                view.read(latest(view, "learning-source", owner.sourceId()), LearningSources.Registration.class);
        if (!owner.sourceId().equals(source.id())
                || !session.equals(source.session())
                || source.historical()
                || source.purpose() != LearningSources.Purpose.TASK
                || !Objects.equals(run.spec().task().project(), source.project())
                || source.root() == null
                || !owner.rootDigest().equals(KnowledgeCatalog.claimDigest(source.root()))
                || source.policy() == null
                || !clock.instant().isBefore(source.policy().retainUntil())
                || view.entries("learning-source-revocation").stream()
                        .anyMatch(e -> e.entityId().equals(source.id()))
                || view.entries("learning-source-expired").stream()
                        .anyMatch(e -> e.entityId().equals(source.id()))) {
            throw new SecurityException("Git task root source unavailable");
        }
        try {
            final var root = Path.of(source.root());
            final var directory = root.resolve(session);
            final var file = directory.resolve(session + ".jsonl");
            if (!root.isAbsolute()
                    || !root.normalize().startsWith(gate.home())
                    || !directory.toRealPath().equals(directory)
                    || !file.toRealPath().equals(file)) {
                throw new SecurityException("Git task root storage changed");
            }
            final var dirAttributes =
                    Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            final var fileAttributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!dirAttributes.isDirectory()
                    || !fileAttributes.isRegularFile()
                    || dirAttributes.fileKey() == null
                    || fileAttributes.fileKey() == null
                    || !dirAttributes.fileKey().toString().equals(owner.directoryKey())
                    || !fileAttributes.fileKey().toString().equals(owner.fileKey())) {
                throw new SecurityException("Git task root storage changed");
            }
        } catch (final IOException failure) {
            throw new SecurityException("Git task root storage unavailable", failure);
        }
    }

    private BestieJournal.Entry latest(final KnowledgeRecords.ReadView view, final String kind, final String id) {
        return view.entries(kind).reversed().stream()
                .filter(e -> e.entityId().equals(id))
                .findFirst()
                .orElseThrow(() -> new SecurityException("Git task root proof unavailable"));
    }

    public void closeAttempt(final String attempt) {
        exclusive(() -> {
            if (attempt != null) {
                final var invocation = invocations.get(attempt);
                if (invocation != null) {
                    invocation.close();
                    effectsResolved(invocation.identity, invocation.selectionFingerprint);
                }
            }
            return null;
        });
    }

    /** Worker IPC closure is bound to the exact retained capability, not just an attempt label. */
    public void closeInvocation(final Run run, final String session) {
        exclusive(() -> {
            final var invocation = run.attempt() == null ? null : invocations.get(run.attempt());
            if (invocation == null
                    || !invocation.identity.equals(identity(run))
                    || !invocation.session.equals(session)) {
                throw new SecurityException("Git invocation closure identity changed");
            }
            closeAttempt(run.attempt());
            return null;
        });
    }

    public void closeRun(final String run) {
        exclusive(() -> {
            retireRun(run);
            invocations.values().stream()
                    .filter(i -> i.run.id().equals(run))
                    .forEach(i -> effectsResolved(i.identity, i.selectionFingerprint));
            return null;
        });
    }

    private void retireRun(final String run) {
        final var owner = owners.computeIfAbsent(run, ignored -> new Owner());
        owner.retired = true;
        invocations.values().stream().filter(i -> i.run.id().equals(run)).forEach(Invocation::close);
        if (owner.proxy != null) {
            owner.proxy.close();
        }
    }

    /** Missing local handles cannot settle persisted controller-resource debt after a restart. */
    public boolean attemptResourcesDrained(final String attempt) {
        return exclusive(() -> attemptDrained(attempt, resourceReceipts()));
    }

    /** Claim release must also match the exact worker identity, not merely an attempt label. */
    public boolean attemptResourcesDrained(final Run run) {
        return exclusive(() -> {
            final var receipts = resourceReceipts();
            final var receipt = receipts.get(run.attempt());
            final var invocation = run.attempt() == null ? null : invocations.get(run.attempt());
            return (invocation == null || (identity(run).equals(invocation.identity) && invocation.drained()))
                    && (receipt == null
                            || receipt.invocation()
                                    .equals(new BestieGitSessionBinding.InvocationIdentity(
                                            run.id(),
                                            run.attempt(),
                                            run.generation(),
                                            run.boot(),
                                            run.pid(),
                                            run.processStart())))
                    && attemptDrained(run.attempt(), receipts);
        });
    }

    private boolean attemptDrained(final String attempt, final Map<String, BestieGitResourceReceipt> receipts) {
        final var receipt = receipts.get(attempt);
        if (receipt == null || receipt.drained()) {
            return true;
        }
        final var invocation = invocations.get(attempt);
        if (invocation == null || !receipt.invocation().equals(invocation.identity) || !invocation.drained()) {
            return false;
        }
        records.commit(
                KnowledgeRecords.transaction(),
                records.revision(),
                BestieGitResourceReceipt.KIND,
                attempt,
                new BestieGitResourceReceipt(1, invocation.identity, true));
        return true;
    }

    /** Positive proof includes listener tasks and, after fencing, the revocation executor. */
    public boolean resourcesDrained() {
        return exclusive(() -> {
            localCloseComplete = false; // Newly observed missing/revoked proof invalidates the shortcut.
            final var receipts = resourceReceipts();
            boolean drained = true;
            for (final var attempt : receipts.keySet()) {
                drained &= attemptDrained(attempt, receipts);
            }
            final var complete = drained && localResourcesDrained();
            if (complete && closed.get() && fenceCompleted) {
                // Fencing prevents further allocation. Only redundant local teardown may use this
                // terminal fact; every resource/effect/authority query still performs its gated join.
                try {
                    final var effects = effectReceipts();
                    // Join every known identity, including resource-only history with absent effect proof.
                    localCloseComplete = Stream.concat(
                                    Stream.concat(
                                            receipts.values().stream().map(BestieGitResourceReceipt::invocation),
                                            invocations.values().stream().map(invocation -> invocation.identity)),
                                    effects.values().stream().map(BestieGitReadOnlyReceipt::invocation))
                            .distinct()
                            .allMatch(expected -> {
                                final var invocation = invocations.get(expected.attempt());
                                return effectsResolved(
                                        expected,
                                        invocation == null ? null : invocation.selectionFingerprint,
                                        effects.get(expected.attempt()));
                            });
                } catch (final RuntimeException unavailable) {
                    // This additional join is not resource authority. Unreadable effect debt only
                    // disables redundant local close; preserve the resource query's existing result.
                    localCloseComplete = false;
                }
            }
            return complete;
        });
    }

    /** In-memory half of the owner-orphan check; the caller holds the admission gate and inspects durable receipts. */
    public boolean localResourcesDrained() {
        return invocations.values().stream().allMatch(Invocation::drained)
                && owners.values().stream().allMatch(o -> o.proxy == null || o.proxy.resourcesDrained())
                && (!started.get() || (closed.get() && sweep.isTerminated()));
    }

    private Map<String, BestieGitResourceReceipt> resourceReceipts() {
        final var view = records.readView(Set.of(BestieGitResourceReceipt.KIND));
        final var latest = new HashMap<String, BestieJournal.Entry>();
        view.entries(BestieGitResourceReceipt.KIND).forEach(e -> latest.put(e.entityId(), e));
        final var result = new HashMap<String, BestieGitResourceReceipt>();
        latest.forEach((attempt, entry) -> {
            final var receipt = view.read(entry, BestieGitResourceReceipt.class);
            if (!attempt.equals(receipt.invocation().attempt())) {
                throw new SecurityException("Git resource receipt identity changed");
            }
            result.put(attempt, receipt);
        });
        return result;
    }

    /** Only actual read-only grants plus positive scope AND relay drain can settle controller effects. */
    public boolean attemptEffectsResolved(final Run run) {
        return exclusive(() -> attemptEffectsResolved(run, true));
    }

    private boolean attemptEffectsResolved(final Run run, final boolean recordClosure) {
        if (run.attempt() == null) {
            return true; // An invocation cannot be opened without an attempt identity.
        }
        final var selected = run.spec().pins().containsKey(BestieGitPolicy.PIN)
                ? selectionFingerprint(policy.retained(run.spec()))
                : null;
        final var receipts = effectReceipts();
        if (selected == null && receipts.containsKey(run.attempt())) {
            return false;
        }
        final var receipt = receipts.get(run.attempt());
        if (receipt != null
                && receipt.state() == BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY
                && selected != null
                && policy.retained(run.spec()).grants().values().stream()
                        .anyMatch(s -> s.grant().publication() != null)) {
            return false; // A durable read-only label cannot certify a pinned write scope, even after
            // restart.
        }
        return effectsResolved(identity(run), selected, receipt, recordClosure);
    }

    private boolean effectsResolved(final BestieGitSessionBinding.InvocationIdentity expected, final String selection) {
        return effectsResolved(expected, selection, effectReceipts().get(expected.attempt()));
    }

    private boolean effectsResolved(
            final BestieGitSessionBinding.InvocationIdentity expected,
            final String selection,
            final BestieGitReadOnlyReceipt receipt) {
        return effectsResolved(expected, selection, receipt, true);
    }

    /** Recovery observes durable local Git evidence; it never confirms, dispatches or replays publication. */
    public boolean attemptEffectsRecordedAsResolved(final Run run) {
        return exclusive(() -> attemptEffectsResolved(run, false));
    }

    private boolean effectsResolved(
            final BestieGitSessionBinding.InvocationIdentity expected,
            final String selection,
            final BestieGitReadOnlyReceipt receipt,
            final boolean recordClosure) {
        final var invocation = invocations.get(expected.attempt());
        if (receipt == null) {
            // No Git ever opened is vacuously safe. OPENED/resource-only history is not proof.
            return invocation == null && !resourceReceipts().containsKey(expected.attempt());
        }
        if (!expected.equals(receipt.invocation())
                || (selection != null && !selection.equals(receipt.selectionFingerprint()))) {
            return false;
        }
        final var mediated = records.readView(Set.of(MEDIATED_EFFECTS));
        final var settled = mediated.entries(MEDIATED_EFFECTS).reversed().stream()
                .filter(e -> e.entityId().equals(expected.attempt()))
                .findFirst();
        if (settled.isPresent()) {
            final var proof = mediated.read(settled.get(), MediatedEffects.class);
            final var resources = resourceReceipts().get(expected.attempt());
            return proof.version() == 1
                    && proof.receipt().equals(receipt)
                    && resources != null
                    && resources.invocation().equals(expected)
                    && resources.drained()
                    && (invocation == null || invocation.drained())
                    && publicationsResolved(expected.run());
        }
        if (invocation != null
                && (!expected.equals(invocation.identity)
                        || !invocation.session.equals(receipt.session())
                        || !invocation.selectionFingerprint.equals(receipt.selectionFingerprint())
                        || invocation.scope == null
                        || !invocation.scope.username().equals(receipt.scopeUsername())
                        || invocation.grants.isEmpty()
                        || !invocation.drained())) {
            return false;
        }
        if (receipt.state() == BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY) {
            return invocation == null || invocation.grants.values().stream().noneMatch(EmbeddedGitProxy.Grant::write);
        }
        if (invocation == null || !recordClosure) {
            return false; // Lost PENDING handles remain debt, even if resource cleanup was recorded.
        }
        if (invocation.grants.values().stream().anyMatch(EmbeddedGitProxy.Grant::write)) {
            // A write-capable listener can never produce a RESOLVED_READ_ONLY certificate.
            // Retire the owned handlers first; then independently join durable publication proof.
            if (!publicationsResolved(expected.run()) || !attemptDrained(expected.attempt(), resourceReceipts())) {
                return false;
            }
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    MEDIATED_EFFECTS,
                    expected.attempt(),
                    new MediatedEffects(1, receipt));
            return true;
        }
        invocation.persistEffect(BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY);
        return true;
    }

    @JsonModel
    public record MediatedEffects(int version, BestieGitReadOnlyReceipt receipt) {}

    private boolean publicationsResolved(final String run) {
        final var account = publications.inspect(run);
        return account == null
                || account.publications().values().stream()
                        .allMatch(p -> p.state() == BestieGitPublicationLedger.State.CONFIRMED);
    }

    private Map<String, BestieGitReadOnlyReceipt> effectReceipts() {
        final var view = records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
        final var latest = new HashMap<String, BestieJournal.Entry>();
        view.entries(BestieGitReadOnlyReceipt.KIND).forEach(e -> latest.put(e.entityId(), e));
        final var result = new HashMap<String, BestieGitReadOnlyReceipt>();
        latest.forEach((attempt, entry) -> {
            final var receipt = view.read(entry, BestieGitReadOnlyReceipt.class);
            if (!attempt.equals(receipt.invocation().attempt())) {
                throw new SecurityException("Git effect receipt identity changed");
            }
            result.put(attempt, receipt);
        });
        return result;
    }

    private static BestieGitSessionBinding.InvocationIdentity identity(final Run run) {
        return new BestieGitSessionBinding.InvocationIdentity(
                run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
    }

    private static Map<String, EmbeddedGitProxy.Grant> actualGrants(final BestieGitPolicy.Pin pin) {
        final var grants = new HashMap<String, EmbeddedGitProxy.Grant>();
        pin.grants()
                .values()
                .forEach(selected -> grants.put(
                        selected.grant().alias(),
                        new EmbeddedGitProxy.Grant(
                                URI.create(selected.grant().upstream()),
                                selected.grant().publication() != null)));
        return Map.copyOf(grants);
    }

    private static String selectionFingerprint(final BestieGitPolicy.Pin pin) {
        final var actual = selectionFingerprint(actualGrants(pin));
        if (pin.grants().values().stream().noneMatch(s -> s.grant().publication() != null)) {
            return actual; // Preserve the established read-only receipt format.
        }
        final var canonical = new StringBuilder(actual).append('\n');
        pin.grants().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> canonical
                        .append(e.getKey())
                        .append(':')
                        .append(e.getValue())
                        .append('\n'));
        return KnowledgeCatalog.claimDigest(canonical.toString());
    }

    private static String selectionFingerprint(final Map<String, EmbeddedGitProxy.Grant> grants) {
        final var canonical = new StringBuilder("git-actual-grants-v1\n");
        grants.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            final var upstream = entry.getValue().upstream().toASCIIString();
            canonical
                    .append(entry.getKey().length())
                    .append(':')
                    .append(entry.getKey())
                    .append(':')
                    .append(upstream.length())
                    .append(':')
                    .append(upstream)
                    .append(':')
                    .append(entry.getValue().write())
                    .append('\n');
        });
        return KnowledgeCatalog.claimDigest(canonical.toString());
    }

    private <T> T exclusive(final Supplier<T> action) {
        try (final var lease = gate.exclusive()) {
            lease.verify();
            return action.get();
        } catch (final IOException failure) {
            throw new UncheckedIOException("Git ownership unavailable", failure);
        }
    }

    private void sweep() {
        invocations.forEach((attempt, invocation) -> {
            if (invocation.revoked.get()) {
                exclusive(() -> effectsResolved(invocation.identity, invocation.selectionFingerprint));
                return; // Retain closure debt for observation; do not reauthorize retired work.
            }
            try {
                invocation.check();
            } catch (final RuntimeException stale) {
                closeAttempt(attempt);
            }
        });
    }

    /** Revokes every current listener without making a resource/effect completion claim. */
    public void fenceAll() {
        exclusive(() -> {
            localCloseComplete = false;
            fenceCompleted = false;
            closed.set(true);
            sweep.shutdownNow();
            IllegalStateException cleanupFailure = null;
            for (final var run : Set.copyOf(owners.keySet())) {
                try {
                    retireRun(run);
                } catch (final RuntimeException | Error failure) {
                    if (cleanupFailure == null) {
                        cleanupFailure = new IllegalStateException("Git owner retirement failed", failure);
                    } else {
                        cleanupFailure.addSuppressed(failure);
                    }
                }
            }
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
            // Effect receipt failures must never leave another owner's listener or scope live.
            invocations.values().forEach(i -> effectsResolved(i.identity, i.selectionFingerprint));
            fenceCompleted = true;
            return null;
        });
    }

    @Override
    public void close() {
        if (localCloseComplete) {
            // The authenticated drain client can retain the external gate through stop/removal.
            // Reclosing already-fenced, positively drained resources must not wait on that lease.
            return;
        }
        fenceAll();
    }

    private static final class Owner {
        private final Set<String> attempts = ConcurrentHashMap.newKeySet();
        private EmbeddedGitProxy proxy;
        private boolean retired;
    }

    private final class Invocation implements AutoCloseable {
        private final Run run;
        private final String session;
        private final Runnable authority;
        private final BestieGitSessionBinding.InvocationIdentity identity;
        private final Map<String, EmbeddedGitProxy.Grant> grants;
        private final BestieGitPolicy.Pin pin;
        private final ReentrantLock receiveLock = new ReentrantLock();
        private final Map<String, String> advertisedBases = new HashMap<>();
        private final String selectionFingerprint;
        private final AtomicBoolean revoked = new AtomicBoolean();
        private boolean allocated;
        private boolean cleanupFailed;
        private volatile EmbeddedGitProxy.Scope scope;
        private volatile PrivateGitRelay relay;

        private Invocation(
                final Run run, final String session, final Runnable authority, final BestieGitPolicy.Pin pin) {
            this.run = run;
            this.session = session;
            this.authority = authority;
            this.pin = pin;
            this.grants = actualGrants(pin);
            this.selectionFingerprint = selectionFingerprint(pin);
            this.identity = new BestieGitSessionBinding.InvocationIdentity(
                    run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
        }

        private byte[] receive(
                final EmbeddedGitProxy.Authority binding,
                final String alias,
                final URI upstream,
                final boolean advertisement,
                final byte[] request,
                final Runnable checkLive)
                throws IOException {
            if (!receiveLock.tryLock()) {
                throw new SecurityException("Git publication already active");
            }
            try {
                // Private openAdmitted wiring: checkLive also reaches this invocation's check()
                // through the proxy scope credentials, in addition to checking exchange liveness.
                checkLive.run();
                if (!new EmbeddedGitProxy.Authority(run.id(), session, run.attempt()).equals(binding)) {
                    throw new SecurityException("Git publication identity changed");
                }
                final var selected = pin.grants().entrySet().stream()
                        .filter(e -> e.getValue().grant().alias().equals(alias)
                                && URI.create(e.getValue().grant().upstream()).equals(upstream))
                        .findFirst()
                        .orElseThrow(() -> new SecurityException("Git publication alias changed"));
                final var publication = selected.getValue().grant().publication();
                if (publication == null) {
                    throw new SecurityException("Git publication not admitted");
                }
                final var repository = new BestieGitPublisher.Repository(
                        selected.getKey(),
                        upstream,
                        publication.ref(),
                        selectionFingerprint,
                        BestieGitPublisher.ReceiverContract.QUALIFIED_GIT_EXPECTED_OLD);
                final var timeout = Duration.between(clock.instant(), Instant.parse(publication.deadline()));
                final var invocationTime = Duration.between(clock.instant(), Instant.parse(run.invocationDeadline()));
                final var remaining = timeout.compareTo(invocationTime) < 0 ? timeout : invocationTime;
                if (remaining.isNegative() || remaining.isZero()) {
                    throw new SecurityException("Git publication deadline expired");
                }
                final var deadline = System.nanoTime()
                        + (remaining.compareTo(Duration.ofSeconds(30)) > 0
                                ? Duration.ofSeconds(30).toNanos()
                                : remaining.toNanos());
                final BestieGitPublisher.Authority authority = (exact, mutation) -> {
                    checkLive.run();
                    if (!repository.equals(exact) || !clock.instant().isBefore(Instant.parse(publication.deadline()))) {
                        throw new SecurityException("Git publication authority changed");
                    }
                    bounds(deadline);
                };
                final Supplier<String> authorization = () -> {
                    checkLive.run();
                    final var value = policy.authorization(run.spec(), alias, upstream);
                    if (value != null) {
                        secrets.registerMandatoryValues(value);
                    }
                    return value;
                };
                final var transaction = publisher.get();
                if (advertisement) {
                    final var observed = transaction.advertisement(
                            repository, bounds(deadline), authorization, authority, revoked::get);
                    advertisedBases.put(alias, observed.expectedOld());
                    return observed.body();
                }
                final var expectedOld = advertisedBases.remove(alias);
                if (expectedOld == null) {
                    throw new SecurityException("Git publication requires fresh advertisement");
                }
                final var prepared = transaction.prepare(
                        repository,
                        run.id(),
                        UUID.randomUUID().toString(),
                        expectedOld,
                        request,
                        publication.allowPathPrefixes(),
                        bounds(deadline),
                        authorization,
                        authority,
                        revoked::get);
                var result = transaction.publish(
                        prepared, publication.allowance(), bounds(deadline), authorization, authority, revoked::get);
                if (result.state() != BestieGitPublicationLedger.State.CONFIRMED) {
                    result = transaction.reconcile(
                            repository, prepared.intent(), bounds(deadline), authorization, authority, revoked::get);
                }
                if (result.state() != BestieGitPublicationLedger.State.CONFIRMED) {
                    throw new IOException("Git publication requires reconciliation");
                }
                final var response = new ByteArrayOutputStream();
                packet(response, "unpack ok\n");
                packet(response, "ok " + publication.ref() + "\n");
                response.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
                return response.toByteArray();
            } finally {
                receiveLock.unlock();
            }
        }

        private GitPackPreflight.Limits bounds(final long deadline) throws IOException {
            final var remaining = deadline - System.nanoTime();
            if (remaining <= 0 || Thread.currentThread().isInterrupted() || revoked.get()) {
                throw new IOException("Git publication cancelled or expired");
            }
            return new GitPackPreflight.Limits(
                    16 * 1024 * 1024 - 1024, 4096, 16 * 1024 * 1024, 64 * 1024 * 1024, Duration.ofNanos(remaining));
        }

        private void packet(final ByteArrayOutputStream output, final String line) {
            final var bytes = line.getBytes(StandardCharsets.US_ASCII);
            final var length = Integer.toHexString(bytes.length + 4);
            output.writeBytes(("0".repeat(4 - length.length()) + length).getBytes(StandardCharsets.US_ASCII));
            output.writeBytes(bytes);
        }

        private void persistEffect(final BestieGitReadOnlyReceipt.State state) {
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    BestieGitReadOnlyReceipt.KIND,
                    run.attempt(),
                    new BestieGitReadOnlyReceipt(
                            1,
                            identity,
                            session,
                            selectionFingerprint,
                            scope == null ? null : scope.username(),
                            state));
        }

        private boolean drained() {
            return allocated
                    && revoked.get()
                    && !cleanupFailed
                    && relay != null
                    && relay.resourcesDrained()
                    && scope != null
                    && scope.resourcesDrained();
        }

        private void check() {
            gate.admitted(() -> {
                checkAdmitted();
                return null;
            });
        }

        private void checkAdmitted() {
            if (closed.get()
                    || revoked.get()
                    || invocations.get(run.attempt()) != this
                    || session.isBlank()
                    || !clock.instant().isBefore(Instant.parse(run.invocationDeadline()))) {
                throw new SecurityException("Git authority revoked");
            }
            authority.run();
            checkSession(run, session);
            policy.revalidate(run.spec());
        }

        @Override
        public void close() {
            revoked.set(true);
            final var bridge = relay;
            if (bridge != null) {
                cleanup(bridge::close);
            }
            final var capability = scope;
            if (capability != null) {
                cleanup(capability::close);
            }
        }

        private void cleanup(final Runnable action) {
            try {
                action.run();
            } catch (final RuntimeException failure) {
                cleanupFailed = true;
            }
        }
    }
}
