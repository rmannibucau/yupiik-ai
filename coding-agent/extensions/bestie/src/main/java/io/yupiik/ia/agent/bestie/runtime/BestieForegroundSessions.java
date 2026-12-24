/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Trusted Bestie foreground entry point, not an agent loop or spending authorization.
 * All dependencies are the application's existing home-scoped authorities and session store.
 * No automatic discovery/import, ambient binding, executor submission or model call occurs here.
 * Frontends must use explicit turns and the evidence append boundary, see the integration handoff.
 */
public final class BestieForegroundSessions {
    private static final String BINDING = "foreground-runtime";
    private final KnowledgeRecords records;
    private final BestieKnowledgeService knowledge;
    private final LearningSources sources;
    private final BestieKnowledgeAdapter adapter;
    private final BestieForegroundOwnership ownership;
    private final RuntimeFactory runtimes;
    private final SessionStore store;
    private final BestieForegroundOwnership.TerminationVerifier termination;
    private final Clock clock;
    private final BestieForegroundRoutes routes;
    private final BestieExecutions executions;

    public BestieForegroundSessions(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final BestieKnowledgeAdapter adapter,
            final BestieForegroundOwnership ownership,
            final RuntimeFactory runtimes,
            final SessionStore store,
            final BestieForegroundOwnership.TerminationVerifier termination,
            final Clock clock,
            final BestieForegroundRoutes routes,
            final BestieExecutions executions) {
        this.records = Objects.requireNonNull(records);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.sources = Objects.requireNonNull(sources);
        this.adapter = Objects.requireNonNull(adapter);
        this.ownership = Objects.requireNonNull(ownership);
        this.runtimes = Objects.requireNonNull(runtimes);
        this.store = Objects.requireNonNull(store);
        this.termination = Objects.requireNonNull(termination);
        this.clock = Objects.requireNonNull(clock);
        this.routes = Objects.requireNonNull(routes);
        this.executions = Objects.requireNonNull(executions);
    }

    @FunctionalInterface
    public interface RuntimeFactory {
        SessionRuntime create(String session, long generation, Selection selection, Session.ForegroundState authority);
    }

    /** Null setup tracks lifecycle only. Non-null setup and remembering must come from trusted human input. */
    public Session openNew(
            final LearningSources.Setup setup,
            final Selection selection,
            final BestieKnowledgeService.HumanInstruction remember) {
        require(setup == null || setup.enabled(), "Foreground learning setup is not enabled");
        Objects.requireNonNull(selection);
        validateRoute(selection);
        final var id = Objects.requireNonNull(
                store instanceof FileSessionStore files ? files.createOwned() : store.create(),
                "Persistent session identity is required");
        final var createdAt = clock.instant();
        final var owner = ownership.attach(id);
        try (final var ignored = owner.admission()) {
            final var exposure = new LearningSources.Exposure(List.of(), List.of(), id, "setup", false);
            final var source = setup == null
                    ? sources.registerForegroundTrace(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            store.dir(),
                            id,
                            selection.project(),
                            LearningSources.Purpose.FOREGROUND,
                            selection.policy(),
                            exposure)
                    : sources.registerRealSession(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            setup,
                            store.dir(),
                            id,
                            selection.project(),
                            LearningSources.Purpose.FOREGROUND,
                            exposure);
            return new Session(id, source, owner, selection, remember, createdAt);
        } catch (final RuntimeException | Error failure) {
            owner.close();
            throw failure;
        }
    }

    /**
     * Resume means a replacement runtime and fresh durable pin, not mutation of old prompt/skill caches.
     * Unregistered legacy sessions and explicit historical imports are NOT foreground admission.
     * A resume never restores a previous human directive.
     */
    public Session resume(final String session, final Selection selection) {
        validateRoute(selection);
        final var owner = ownership.attach(session);
        try (final var ignored = owner.admission()) {
            final var binding = binding(session);
            require(
                    selection.workdir().toString().equals(binding.get("workdir"))
                            && selection.project().equals(binding.get("project")),
                    "Foreground project/workdir changed");
            final var source = (String) binding.get("source");
            requireSource(source, session, selection);
            return new Session(session, source, owner, selection, null, null);
        } catch (final RuntimeException | Error failure) {
            owner.close();
            throw failure;
        }
    }

    /** Routing hint for bootstrap only; resume rechecks the durable binding under ownership. */
    public ResumeScope resumeScope(final String session) {
        final var binding = binding(session);
        return new ResumeScope((String) binding.get("project"), Path.of((String) binding.get("workdir")));
    }

    public record ResumeScope(String project, Path workdir) {}

    private Map<?, ?> binding(final String session) {
        return records.latest(BINDING, session, Map.class)
                .orElseThrow(() -> new IllegalArgumentException("Session has no trusted foreground binding"));
    }

    /** Trusted routing/disclosure inputs. This is not a provider settings or paid-use consent object. */
    public record Selection(
            Path workdir,
            String project,
            KnowledgePolicy.Destination destination,
            KnowledgePolicy policy,
            String query,
            Set<String> required,
            int maxCharacters,
            Boolean sandboxOverride,
            ChatSettings settings,
            BestieForegroundRoutes.Profile profile) {
        public Selection {
            Objects.requireNonNull(workdir);
            require(workdir.isAbsolute() && workdir.normalize().equals(workdir), "Invalid foreground workdir");
            require(project != null && !project.isBlank(), "Missing foreground project");
            Objects.requireNonNull(destination);
            Objects.requireNonNull(policy);
            Objects.requireNonNull(settings);
            required = Set.copyOf(required);
            require(maxCharacters > 0 && maxCharacters <= 24000 && required.size() <= 64, "Invalid pin bounds");
        }
    }

    /** Owns the entire runtime, including idle attachment. Never share between frontends. */
    public final class Session implements AutoCloseable {
        private final String id;
        private final String source;
        private final BestieForegroundOwnership.Owner owner;
        private final ReentrantLock lock = new ReentrantLock();
        private Selection selected;
        private SessionRuntime runtime;
        private ForegroundState authority;
        private BestieExecutions.Registration registration;
        private AtomicBoolean live;
        private String initialTurn;
        private volatile Turn active;
        private SideQuestion side;
        private volatile boolean closed;
        private boolean cleanupComplete;
        private boolean closingDrained;
        private final Instant createdAt;

        private Session(
                final String id,
                final String source,
                final BestieForegroundOwnership.Owner owner,
                final Selection selection,
                final BestieKnowledgeService.HumanInstruction remember,
                final Instant createdAt) {
            this.id = id;
            this.source = source;
            this.owner = owner;
            this.createdAt = createdAt;
            constructOwned(selection, remember);
        }

        public String id() {
            return id;
        }

        public String sourceId() {
            return source;
        }

        /** Prepare on the trusted input thread BEFORE submitting any asynchronous runtime work. */
        public Turn beginTurn() {
            lock.lock();
            try {
                require(!closed && active == null && side == null, "Foreground session is closed or busy");
                requireSource(source, id, selected);
                validateRoute(selected);
                require(selected.settings().equals(runtime.chatSettings()), "Foreground route was changed in place");
                final var turn = initialTurn == null ? UUID.randomUUID().toString() : initialTurn;
                final var explicit = authority.forTurn(turn);
                owner.beginTurn();
                active = new Turn(this, runtime, turn, explicit.access);
                active.history = List.copyOf(store.load(id));
                termination.ownTurn(id, owner.generation(), active.resources);
                initialTurn = null; // identities cannot be replayed to regain protected remembering
                return active;
            } finally {
                lock.unlock();
            }
        }

        /** Explicit auxiliary request, never an ordinary turn queue or a replacement of the root pin. */
        public SideQuestion beginSideQuestion(final BestieChildSessions children) {
            lock.lock();
            try (final var ignored = owner.admission()) {
                require(!closed && side == null, "Foreground side question is closed or busy");
                authority.checkActive();
                validateRoute(selected);
                final List<Message> history;
                if (active == null) {
                    history = List.copyOf(store.load(id));
                } else {
                    // Inherit completed history and the actual persisted human prompt, never the
                    // streaming assistant body or a partially paired main tool exchange.
                    final var persisted = store.load(id);
                    final var preceding = active.history;
                    if (persisted.size() > preceding.size()
                            && "user".equals(persisted.get(preceding.size()).role())) {
                        final var context = new ArrayList<>(preceding);
                        context.add(persisted.get(preceding.size()));
                        history = List.copyOf(context);
                    } else {
                        history = preceding;
                    }
                }
                SessionEvidence.requirePairedHistory(history);
                final var childId = "btw-" + UUID.randomUUID();
                final var childTurn = UUID.randomUUID().toString();
                final var main = active;
                final var mainTurn = main == null ? null : main.id();
                final var child = authority.child(childId, childTurn);
                if (active == null) {
                    owner.beginTurn();
                }
                final var resources = new TurnToolResources();
                termination.ownTurn(id, owner.generation(), resources);
                try {
                    final var evidence = children.open(
                            new SubagentSessionHook.Origin(
                                    id, childId, childTurn, selected.workdir(), selected.settings(), mainTurn),
                            child);
                    final var drained = new AtomicBoolean();
                    resources.own(new TurnToolResources.Resource() {
                        @Override
                        public boolean terminated() {
                            return drained.get();
                        }

                        @Override
                        public void close() {
                            evidence.close();
                            drained.set(true);
                        }
                    });
                    side = new SideQuestion(runtime, child, childId, history, evidence, resources, owner.generation());
                    return side;
                } catch (final RuntimeException | Error failure) {
                    resources.close();
                    if (active == null) {
                        owner.finishTurn(termination);
                    }
                    throw failure;
                }
            } finally {
                lock.unlock();
            }
        }

        public void finishSideQuestion(final SideQuestion question) {
            lock.lock();
            try {
                require(side == question, "Foreground side question is no longer owned");
                question.resources().close();
                require(question.resources().drained(), "Foreground side question termination is unconfirmed");
                side = null;
                if (active == null && !closed) {
                    owner.finishTurn(termination);
                }
            } finally {
                lock.unlock();
            }
        }

        /** A completed model future is NOT proof of descendant/native-resource termination. */
        public void finishTurn(final Turn turn) {
            lock.lock();
            try {
                // A premature direct completion must not abandon a still-owned side question.
                require(side == null, "Foreground auxiliary resources are still owned");
                finishTurnOrClose(turn);
            } finally {
                lock.unlock();
            }
        }

        /** Frontend completion owns no further cleanup: any failure here attempts fail-closed shutdown. */
        public void finishTurnOrClose(final Turn turn) {
            lock.lock();
            try {
                try {
                    requireTurn(turn);
                    require(side == null, "Foreground auxiliary resources are still owned");
                    turn.resources.close();
                    require(turn.resources.drained(), "Foreground tool turn resources remain unconfirmed");
                    owner.finishTurn(termination);
                } catch (final RuntimeException | Error failure) {
                    try {
                        close();
                    } catch (final RuntimeException | Error cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    throw failure;
                }
                active = null;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Trusted producer boundary: use the exact entry being appended, never model-supplied lineage.
         * Persist conservative exposure BEFORE transcript visibility. If append fails, extra exposure
         * is harmless; if the journal fails, no unlabelled evidence is appended. Stores are not atomic
         * with the journal. Retry after inspecting the store, not by blindly duplicating an entry.
         */
        public void appendEvidence(final Turn turn, final SessionEntry entry) {
            // The home gate serializes publication with child evidence and purge. Do not contend
            // on the lifecycle lock: an explicit auxiliary request must not fail the main writer.
            try (final var ignored = owner.serviceGate().exclusive()) {
                owner.serviceGate().requireOpen();
                requireTurn(turn);
                requireSource(source, id, selected);
                authority.turn(id, turn.id());
                validateRoute(selected);
                final var protocol = SessionEvidence.protocolEntry(entry);
                require(
                        entry.others() == null
                                || entry.others().isEmpty()
                                || entry.others().equals(protocol.others()),
                        "Evidence must contain only trusted protocol fields");
                final var access = turn.access;
                sources.exposure(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        source,
                        LearningSources.recordDigest(entry.role(), (String) entry.content()),
                        access.exposure(),
                        access.producingPolicy());
                final var timing = records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                        .orElse(null);
                if (store instanceof FileSessionStore files && timing != null) {
                    files.appendForced(id, timing.owner().directoryKey(), protocol);
                    records.commit(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            "foreground-transcript-time",
                            id,
                            new BestieForegroundSessionTiming(
                                    timing.owner(),
                                    owner.generation(),
                                    timing.createdAt(),
                                    clock.instant().toString(),
                                    null,
                                    timing.expiresAt()));
                } else {
                    store.append(id, protocol); // Legacy/test stores acquire no fabricated forced timestamp.
                }
            }
        }

        /** Idle-only replacement. A new human instruction is bound only to the replacement's first turn. */
        public void refresh(final Selection selection, final BestieKnowledgeService.HumanInstruction remember) {
            validateRoute(selection);
            lock.lock();
            try {
                require(!closed && active == null && side == null, "Foreground session is closed or busy");
                require(
                        selected.project().equals(selection.project())
                                && selected.workdir().equals(selection.workdir()),
                        "Foreground project/workdir changed");
                requireSource(source, id, selection);
                try {
                    stopRuntime();
                    constructOwned(selection, remember);
                } catch (final RuntimeException | Error failure) {
                    closed = true;
                    owner.close();
                    throw failure;
                }
            } finally {
                lock.unlock();
            }
        }

        private void constructOwned(final Selection selection, final BestieKnowledgeService.HumanInstruction remember) {
            try (final var admission = owner.admission()) {
                owner.beginTurn(); // Construction can itself start runtime-owned resources.
                construct(selection, remember);
                owner.finishTurn(termination);
                if (!drainRegistered) {
                    owner.onDrain(this::close);
                    drainRegistered = true;
                }
            } catch (final RuntimeException | Error failure) {
                if (live != null) {
                    live.set(false);
                }
                termination.retire(id, owner.generation());
                if (runtime != null) {
                    try {
                        runtime.close();
                    } catch (final RuntimeException | Error cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                unregister();
                try {
                    owner.finishTurn(termination);
                } catch (final RuntimeException | Error uncertainty) {
                    failure.addSuppressed(uncertainty);
                }
                throw failure;
            }
        }

        // Refresh replaces the runtime, not this Session's owner or drain callback.
        private boolean drainRegistered;

        private void construct(final Selection selection, final BestieKnowledgeService.HumanInstruction remember) {
            final var registration = requireSource(source, id, selection);
            final var policy = KnowledgePolicy.compose(
                    Map.of("source", sources.runtimePolicy(registration.policy())), selection.policy(), Set.of());
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "foreground-" + UUID.randomUUID(),
                    selection.project(),
                    selection.query(),
                    selection.destination(),
                    selection.required(),
                    selection.maxCharacters(),
                    clock.instant());
            initialTurn = UUID.randomUUID().toString();
            final var access = adapter.bind(pin, selection.workdir(), id, initialTurn, policy, remember);
            access.checkActive();
            live = new AtomicBoolean(true);
            final var next = new ForegroundState(access, selection, live);
            // The durable session binding is committed before any runtime or prompt cache is constructed.
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    BINDING,
                    id,
                    Map.of(
                            "source",
                            source,
                            "pin",
                            pin.id(),
                            "project",
                            selection.project(),
                            "workdir",
                            selection.workdir().toString()));
            if (createdAt != null
                    && store instanceof FileSessionStore files
                    && records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                            .isEmpty()) {
                BestieOwnedSessionPurge.forFileStore(records, owner.serviceGate(), files)
                        .createdForeground(id, owner.generation());
                final var proof = records.latest(
                                "foreground-transcript-owner", id, BestieOwnedSessionPurge.Ownership.class)
                        .orElseThrow();
                final var expiry = registration
                                .policy()
                                .retainUntil()
                                .isBefore(selection.policy().retainUntil())
                        ? registration.policy().retainUntil()
                        : selection.policy().retainUntil();
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        "foreground-transcript-time",
                        id,
                        new BestieForegroundSessionTiming(
                                proof, owner.generation(), createdAt.toString(), null, null, expiry.toString()));
            }
            final var priorTiming = records.latest(
                            "foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                    .orElse(null);
            if (priorTiming != null) {
                final var deadline = List.of(
                                Instant.parse(priorTiming.expiresAt()),
                                registration.policy().retainUntil(),
                                selection.policy().retainUntil())
                        .stream()
                        .min(Instant::compareTo)
                        .orElseThrow();
                if (priorTiming.generation() != owner.generation()
                        || deadline.isBefore(Instant.parse(priorTiming.expiresAt()))) {
                    records.commit(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            "foreground-transcript-time",
                            id,
                            new BestieForegroundSessionTiming(
                                    priorTiming.owner(),
                                    owner.generation(),
                                    priorTiming.createdAt(),
                                    priorTiming.lastAppendAt(),
                                    null,
                                    deadline.toString()));
                }
            }
            this.registration = executions.registerForeground(next);
            SessionRuntime created = null;
            try {
                created = runtimes.create(id, owner.generation(), selection, next);
                require(
                        created.workdir().equals(selection.workdir()),
                        "Foreground runtime changed the selected workdir");
                created.loop().skipConfiguredAgentModel(true);
                require(
                        created.updateChatSettings(selection.settings(), () -> false),
                        "Foreground route admission denied");
                require(selection.settings().equals(created.chatSettings()), "Foreground route was not installed");
                BestieForegroundPresets.persist(store, id, selection.settings(), selection.profile());
            } catch (final RuntimeException | Error failure) {
                if (created != null) {
                    try {
                        created.close();
                    } catch (final RuntimeException | Error cleanup) {
                        failure.addSuppressed(cleanup);
                        throw failure;
                    }
                }
                unregister();
                throw failure;
            }
            selected = selection;
            authority = next;
            runtime = created;
        }

        /** Adds foreground eligibility/lifetime fencing without owning another backend. */
        public final class ForegroundState
                implements ServiceAdmissionGate.Bound, SessionEvidence, SessionInvocationEvidence {
            private final BestieKnowledgeAdapter.Snapshot access;
            private final Selection selection;
            private final AtomicBoolean valid;
            private final String turn;

            private ForegroundState(
                    final BestieKnowledgeAdapter.Snapshot access,
                    final Selection selection,
                    final AtomicBoolean valid) {
                this(access, selection, valid, null);
            }

            private ForegroundState(
                    final BestieKnowledgeAdapter.Snapshot access,
                    final Selection selection,
                    final AtomicBoolean valid,
                    final String turn) {
                this.access = access;
                this.selection = selection;
                this.valid = valid;
                this.turn = turn;
            }

            @Override
            public ServiceAdmissionGate serviceGate() {
                return owner.serviceGate();
            }

            public BestieKnowledgeAdapter.Snapshot access() {
                return access;
            }

            boolean supersedes(final ForegroundState previous) {
                // A higher generation can attach only after durable closure or reconciliation.
                return !previous.valid.get() && owner.generation() > previous.generation();
            }

            private long generation() {
                return owner.generation();
            }

            public void checkRoute(final ChatSettings settings) {
                checkActive();
                require(selection.settings().equals(settings), "Foreground route requires runtime replacement");
                validateRoute(selection);
            }

            @Override
            public TurnToolResources toolResources() {
                checkActive();
                final var retained = active;
                require(retained != null && retained.id().equals(turn), "Tool resources require their active turn");
                return retained.resources;
            }

            @Override
            public void publishInvocation(final Runnable publication) {
                try (final var ignored = owner.serviceGate().exclusive()) {
                    owner.serviceGate().requireOpen();
                    checkActive();
                    publication.run();
                }
            }

            @Override
            public void appendInvocation(final AgentEvent.SubagentInvocationChanged event, final String childSession) {
                try (final var ignored = owner.serviceGate().exclusive()) {
                    owner.serviceGate().requireOpen();
                    checkActive();
                    require(
                            id.equals(event.sessionId()) && selected.workdir().equals(event.workdir()),
                            "Invocation requires its active foreground owner");
                    final var retained = active;
                    require(retained != null && retained.id().equals(turn), "Invocation turn ended");
                    final var entry = SubagentInvocationHistory.entry(clock.millis(), event);
                    sources.invocation(entry, source, id, childSession, access.producingPolicy(), access.exposure());
                    final var timing = records.latest(
                                    "foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                            .orElse(null);
                    if (store instanceof FileSessionStore files && timing != null) {
                        files.appendForced(id, timing.owner().directoryKey(), entry);
                        records.commit(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                "foreground-transcript-time",
                                id,
                                new BestieForegroundSessionTiming(
                                        timing.owner(),
                                        owner.generation(),
                                        timing.createdAt(),
                                        clock.instant().toString(),
                                        null,
                                        timing.expiresAt()));
                    } else {
                        store.append(id, entry);
                    }
                }
            }

            @Override
            public Consumer<SessionEntry> evidenceAppender(final String session) {
                checkActive();
                final var retained = active;
                require(
                        retained != null && retained.id().equals(turn) && id.equals(session),
                        "Conversation append requires its active foreground turn");
                return entry -> appendEvidence(retained, entry);
            }

            public void checkActive() {
                require(valid.get(), "Foreground runtime has been replaced or closed");
                if (turn != null) {
                    final var activeTurn = active;
                    require(activeTurn != null && activeTurn.id().equals(turn), "Foreground turn has ended");
                }
                requireSource(source, id, selection);
                access.checkActive();
            }

            private ForegroundState forTurn(final String turn) {
                checkActive();
                return new ForegroundState(access.turn(id, turn), selection, valid, turn);
            }

            public ForegroundState turn(final String session, final String turn) {
                final var retained = active;
                require(
                        id.equals(session) && retained != null && retained.id().equals(turn),
                        "Foreground requires its active explicit turn");
                final var state = forTurn(turn);
                state.checkActive();
                return state;
            }

            public ForegroundState knowledgeState() {
                final var retained = active;
                return retained == null ? this : turn(id, retained.id());
            }

            public BestieChildSessions.ChildState child(final String session, final String turn) {
                checkActive();
                return BestieChildSessions.child(access, session, turn, this::checkActive, routes, owner.serviceGate());
            }

            public String write(final boolean global, final String fact, final Path workdir) {
                checkActive();
                // Runtime close may wait for this worker. Never wait for its lifecycle lock here.
                require(lock.tryLock(), "Foreground session lifecycle is busy");
                try {
                    require(
                            active != null && active.id().equals(access.turn()),
                            "Canonical writes require the active explicit foreground turn");
                    return access.write(global, fact, workdir);
                } finally {
                    lock.unlock();
                }
            }
        }

        private void requireTurn(final Turn turn) {
            require(
                    !closed && turn != null && turn.session == this && active == turn,
                    "Foreground turn is inactive or belongs to another session/runtime");
        }

        private void stopRuntime() {
            // Shutdown also owes termination proof, even for idle runtime-owned resources.
            live.set(false);
            if (active != null) {
                active.resources.close();
            }
            if (side != null) {
                side.resources().close();
            }
            termination.retire(id, owner.generation());
            runtime.close();
            require(active == null || active.resources.drained(), "Foreground tool turn resources remain unconfirmed");
            require(side == null || side.resources().drained(), "Foreground side resources remain unconfirmed");
            require(
                    termination.allResourcesTerminated(id, owner.generation()),
                    "Foreground runtime resources remain unconfirmed");
            active = null;
            unregister();
        }

        private void unregister() {
            if (registration != null) {
                registration.close();
                registration = null;
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (cleanupComplete) {
                    return;
                }
                closed = true;
                try {
                    if (!closingDrained) {
                        stopRuntime();
                        closingDrained = true;
                    }
                } catch (final RuntimeException | Error failure) {
                    try {
                        owner.close(); // A failed runtime close is not positive closure evidence.
                    } catch (final RuntimeException | Error cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    throw failure;
                }
                try (final var ignored = owner.serviceGate().exclusive()) {
                    owner.closeVerified(termination); // idle runtime also requires positive resource proof
                    require(
                            owner.serviceGate().foregroundGenerationClosed(id, owner.generation()),
                            "Foreground ownership cleanup remains unconfirmed");
                    final var timing = records.latest(
                                    "foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                            .orElse(null);
                    if (timing != null
                            && timing.generation() == owner.generation()
                            && owner.serviceGate().foregroundGenerationClosed(id, owner.generation())) {
                        records.commit(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                "foreground-transcript-time",
                                id,
                                new BestieForegroundSessionTiming(
                                        timing.owner(),
                                        owner.generation(),
                                        timing.createdAt(),
                                        timing.lastAppendAt(),
                                        clock.instant().toString(),
                                        timing.expiresAt()));
                    }
                    cleanupComplete = true;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** Immutable explicit authority. Pass id() to TurnRunner.TurnRequest, with no queued prompt. */
    public static final class Turn {
        private List<Message> history;
        private final Session session;
        private final SessionRuntime runtime;
        private final String id;
        private final BestieKnowledgeAdapter.Snapshot access;
        private final TurnToolResources resources = new TurnToolResources();

        private Turn(
                final Session session,
                final SessionRuntime runtime,
                final String id,
                final BestieKnowledgeAdapter.Snapshot access) {
            this.session = session;
            this.runtime = runtime;
            this.id = id;
            this.access = access;
        }

        public long generation() {
            return session.owner.generation();
        }

        public SessionRuntime runtime() {
            return runtime;
        }

        public String sessionId() {
            return session.id();
        }

        public String id() {
            return id;
        }

        public BestieKnowledgeService.Pin pin() {
            return access.pin();
        }
    }

    /** Owner-created, non-forgeable auxiliary capability with its independent evidence descriptor. */
    public static final class SideQuestion {
        private final SessionRuntime runtime;
        private final BestieChildSessions.ChildState knowledge;
        private final String id;
        private final List<Message> history;
        private final SubagentSessionHook.History evidence;
        private final TurnToolResources resources;
        private final long generation;

        private SideQuestion(
                final SessionRuntime runtime,
                final BestieChildSessions.ChildState knowledge,
                final String id,
                final List<Message> history,
                final SubagentSessionHook.History evidence,
                final TurnToolResources resources,
                final long generation) {
            this.runtime = runtime;
            this.knowledge = knowledge;
            this.id = id;
            this.history = List.copyOf(history);
            this.evidence = evidence;
            this.resources = resources;
            this.generation = generation;
        }

        public SessionRuntime runtime() {
            return runtime;
        }

        public BestieChildSessions.ChildState knowledge() {
            return knowledge;
        }

        public String id() {
            return id;
        }

        public List<Message> history() {
            return history;
        }

        public SubagentSessionHook.History evidence() {
            return evidence;
        }

        public TurnToolResources resources() {
            return resources;
        }

        public long generation() {
            return generation;
        }
    }

    private LearningSources.Registration requireSource(
            final String source, final String session, final Selection selection) {
        final var registration = Objects.requireNonNull(sources.get(source), "Unknown foreground source");
        require(
                (registration.eligible() || registration.trackingOnly())
                        && !registration.historical()
                        && registration.purpose() == LearningSources.Purpose.FOREGROUND
                        && registration.session().equals(session)
                        && registration.project().equals(selection.project())
                        && registration.root().equals(store.dir().toString()),
                "Foreground source is revoked, historical or bound to another session/project/root");
        require(
                knowledge.permits(
                        sources.runtimePolicy(registration.policy()),
                        selection.destination(),
                        KnowledgePolicy.Use.REUSE,
                        clock.instant()),
                "Foreground source disclosure is revoked");
        return registration;
    }

    private void validateRoute(final Selection selection) {
        require(
                routes.destination(selection.settings()).equals(selection.destination()),
                "Foreground destination does not match the shared provider/model configuration");
    }
}
