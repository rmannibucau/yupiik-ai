/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.BestieSkillAccess;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** Trusted child append boundary. Source setup grants eligibility, never spending or human intent. */
@ApplicationScoped
public class BestieChildSessions implements SubagentSessionHook {
    private static final String ORIGIN = "child-session-origin";
    private final KnowledgeRecords records;
    private final BestieKnowledgeService knowledge;
    private final LearningSources sources;
    private final FileSessionStore store;
    private final JsonMapper mapper;
    private final Clock clock;
    private final BestieConfigurationService configuration;
    private final ReentrantLock lock = new ReentrantLock();

    /** Inert constructor for Fusion's delegating application-scope subclass only. */
    protected BestieChildSessions() {
        records = null;
        knowledge = null;
        sources = null;
        store = null;
        mapper = null;
        clock = null;
        configuration = null;
    }

    public BestieChildSessions(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final FileSessionStore store,
            final JsonMapper mapper,
            final Clock clock,
            final BestieConfigurationService configuration,
            final BestieProductProfile profile) {
        this.records = Objects.requireNonNull(records);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.sources = Objects.requireNonNull(sources);
        this.store = Objects.requireNonNull(store);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.configuration = Objects.requireNonNull(configuration);
        Objects.requireNonNull(profile);
        require(
                store.dir().toAbsolutePath().normalize().startsWith(profile.home()),
                "Child sessions require private Bestie storage");
    }

    @Override
    public History open(final Origin origin) {
        if (origin.knowledge().access() instanceof ChildAccess child && child.gate != null) {
            return child.gate.admitted(() -> openAdmitted(origin));
        }
        return openAdmitted(origin);
    }

    private History openAdmitted(final Origin origin) {
        // A Bestie distribution must never silently accept an unsupported/legacy child capability.
        require(
                origin.knowledge().canonicalRequired() && origin.knowledge().access() instanceof ChildAccess,
                "Child evidence requires explicit Bestie child authority");
        origin.knowledge().checkActive();
        final var authority = (ChildAccess) origin.knowledge().access();
        final var access = authority.access;
        require(
                authority.parentSession == null || authority.parentSession.equals(origin.parentSession()),
                "Child immediate parent changed");
        require(
                access.session().equals(origin.session())
                        && access.turn().equals(origin.turn())
                        && access.workdir().equals(origin.workdir()),
                "Child authority identity mismatch");
        access.checkActive();
        authority.checkRoute(origin.settings());
        final var destination = access.pin().destination();
        // Re-pinning selected context for another route is not supported: deny, never legacy fallback.
        require(destination.equals(access.pin().destination()), "Child route differs from retained canonical context");
        lock.lock();
        try {
            require(authority.taskRoot == null || !authority.opened, "Task child history already opened");
            authority.opened = true;
            final var parent = parent(origin.parentSession());
            requireLive(parent, destination);
            final var identities = new LinkedHashMap<String, SourceIdentity>();
            collectIdentities(origin.parentSession(), identities);
            final var policy =
                    KnowledgePolicy.compose(Map.of("parent", parent.policy()), access.producingPolicy(), Set.of());
            require(
                    knowledge.permits(
                            sources.runtimePolicy(policy), destination, KnowledgePolicy.Use.REUSE, clock.instant()),
                    "Child disclosure policy denies destination");
            var exposure = LearningSources.Exposure.inherit(parent.inherited(), access.exposure());
            for (final var boundary : parent.boundaries().values()) {
                exposure = LearningSources.Exposure.inherit(boundary, exposure);
            }
            final var references = new ArrayList<>(exposure.inheritedReferences());
            references.add(parent.id() + "/" + parent.session());
            exposure = new LearningSources.Exposure(
                    exposure.catalogVersions(),
                    references.stream().distinct().toList(),
                    origin.session(),
                    origin.turn(),
                    false);
            final var session = Objects.requireNonNull(store.create(), "Durable child session is required");
            FileChannel channel = null;
            try {
                final var path = store.path(session);
                require(path.toRealPath().equals(path), "Unsafe child session path");
                // Retain an existing-file descriptor. SessionStore.append intentionally creates missing
                // sessions, so it cannot implement this no-resurrection producer contract. Creation,
                // identity, layout, loading and deletion remain owned by the real SessionStore.
                final var identity = identity(path);
                channel = FileChannel.open(
                        path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
                require(identity.equals(identity(path)), "Child session inode changed during open");
                final var source = parent.trackingOnly()
                        ? sources.registerForegroundTrace(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                store.dir(),
                                session,
                                parent.project(),
                                LearningSources.Purpose.SUBAGENT,
                                policy,
                                exposure)
                        : sources.registerRealSession(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                new LearningSources.Setup(
                                        parent.rootId(), parent.authorizationRevision(), policy, true, false),
                                store.dir(),
                                session,
                                parent.project(),
                                LearningSources.Purpose.SUBAGENT,
                                exposure);
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        ORIGIN,
                        claimDigest(origin.session()),
                        Map.of(
                                "session",
                                session,
                                "source",
                                source,
                                "parent",
                                origin.parentSession(),
                                "turn",
                                origin.turn(),
                                "provider",
                                origin.settings().providerId(),
                                "model",
                                origin.settings().model(),
                                "catalogRevision",
                                access.pin().catalogRevision()));
                final var owner = transcriptOwner(session, source, origin);
                identities.put(source, identity);
                final var history = new ChildHistory(
                        origin, access, parent.id(), session, source, exposure, channel, Map.copyOf(identities), owner);
                ((ChildAccess) origin.knowledge().access()).sourceActive = history::checkSources;
                ((ChildAccess) origin.knowledge().access()).invocations = history::appendInvocation;
                return history;
            } catch (final IOException | RuntimeException | Error failure) {
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (final IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                // A failed identity check is not authority to delete a possibly replaced path.
                if (failure instanceof IOException io) {
                    throw new UncheckedIOException(io);
                }
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw (Error) failure;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Explicit delegation seam for foreground/task owners. No protected remembering is delegated. */
    public static CanonicalKnowledgeAccess.Access child(
            final BestieKnowledgeAdapter.BoundAccess parent,
            final String session,
            final String turn,
            final Runnable parentActive,
            final BestieForegroundRoutes routes,
            final ServiceAdmissionGate gate) {
        parentActive.run();
        return new ChildAccess(
                parent.child(session, turn, parent.runtimePolicy()),
                parentActive,
                settings -> require(
                        routes.destination(settings).equals(parent.pin().destination()),
                        "Child route differs from retained canonical context"),
                Objects.requireNonNull(gate),
                null,
                null,
                UnaryOperator.identity());
    }

    /** Task handoff: immutable root route validator and runtime ancestry, never a provider lookup. */
    public static CanonicalKnowledgeAccess.Access child(
            final BestieKnowledgeAdapter.BoundAccess parent,
            final String session,
            final String turn,
            final Runnable parentActive,
            final Consumer<ChatSettings> route,
            final ServiceAdmissionGate gate,
            final String taskRoot,
            final UnaryOperator<SessionEntry> sanitize) {
        parentActive.run();
        return new TaskChildAccess(
                parent.child(session, turn, parent.runtimePolicy()),
                parentActive,
                route,
                Objects.requireNonNull(gate),
                taskRoot,
                parent.session(),
                Objects.requireNonNull(sanitize));
    }

    private static final class TaskChildAccess extends ChildAccess implements ServiceAdmissionGate.Bound {
        private final ServiceAdmissionGate serviceGate;

        private TaskChildAccess(
                final BestieKnowledgeAdapter.BoundAccess access,
                final Runnable parentActive,
                final Consumer<ChatSettings> route,
                final ServiceAdmissionGate gate,
                final String taskRoot,
                final String parentSession,
                final UnaryOperator<SessionEntry> sanitize) {
            super(access, parentActive, route, gate, taskRoot, parentSession, sanitize);
            this.serviceGate = gate;
        }

        @Override
        public ServiceAdmissionGate serviceGate() {
            return serviceGate;
        }
    }

    private static class ChildAccess implements BestieSkillAccess, SessionInvocationEvidence {
        private final BestieKnowledgeAdapter.BoundAccess access;
        private final Runnable parentActive;
        private final Consumer<ChatSettings> route;
        private final ServiceAdmissionGate gate;
        private final String taskRoot;
        private final String parentSession;
        private final UnaryOperator<SessionEntry> sanitize;
        private boolean opened;
        private volatile Runnable sourceActive = () -> {};
        private volatile BiConsumer<AgentEvent.SubagentInvocationChanged, String> invocations = (event, child) -> {
            throw new IllegalStateException("Child invocation history is not open");
        };

        @Override
        public void publishInvocation(final Runnable publication) {
            try (final var ignored = gate.exclusive()) {
                gate.requireOpen();
                checkActive();
                publication.run();
            }
        }

        @Override
        public void appendInvocation(final AgentEvent.SubagentInvocationChanged event, final String childSession) {
            checkActive();
            invocations.accept(event, childSession);
        }

        private ChildAccess(
                final BestieKnowledgeAdapter.BoundAccess access,
                final Runnable parentActive,
                final Consumer<ChatSettings> route,
                final ServiceAdmissionGate gate,
                final String taskRoot,
                final String parentSession,
                final UnaryOperator<SessionEntry> sanitize) {
            this.access = access;
            this.parentActive = parentActive;
            this.route = route;
            this.gate = gate;
            this.taskRoot = taskRoot;
            this.parentSession = parentSession;
            this.sanitize = Objects.requireNonNull(sanitize);
        }

        @Override
        public void checkActive() {
            parentActive.run();
            access.checkActive();
            sourceActive.run();
        }

        @Override
        public CanonicalKnowledgeAccess.Access child(final String session, final String turn, final String policy) {
            checkActive();
            return taskRoot == null
                    ? new ChildAccess(
                            access.child(session, turn, access.runtimePolicy()),
                            this::checkActive,
                            route,
                            gate,
                            null,
                            null,
                            sanitize)
                    : new TaskChildAccess(
                            access.child(session, turn, access.runtimePolicy()),
                            this::checkActive,
                            route,
                            gate,
                            taskRoot,
                            access.session(),
                            sanitize);
        }

        @Override
        public void checkRoute(final ChatSettings settings) {
            checkActive();
            route.accept(settings);
        }

        @Override
        public String memory(final boolean global, final Path workdir) {
            checkActive();
            return access.memory(global, workdir);
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            checkActive();
            return access.write(global, fact, workdir);
        }

        @Override
        public List<BestieSkillAccess.Skill> skills(final Path workdir) {
            checkActive();
            return access.skills(workdir);
        }

        @Override
        public String skill(final String id, final Path workdir) {
            checkActive();
            return access.skill(id, workdir);
        }

        @Override
        public String skillResource(final String id, final String resource, final Path workdir) {
            checkActive();
            return access.skillResource(id, resource, workdir);
        }
    }

    private LearningSources.Registration parent(final String session) {
        final var binding =
                records.latest(ORIGIN, claimDigest(session), Map.class).orElse(null);
        if (binding != null) {
            return Objects.requireNonNull(sources.get((String) binding.get("source")), "Missing child parent source");
        }
        return sources.all().stream()
                .filter(r -> r.session().equals(session)
                        && r.root().equals(store.dir().toString())
                        && (r.purpose() == LearningSources.Purpose.FOREGROUND
                                || r.purpose() == LearningSources.Purpose.TASK))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No trusted real parent learning source"));
    }

    private void requireLive(final LearningSources.Registration source, final KnowledgePolicy.Destination destination) {
        require(source != null, "Missing child source");
        if (!source.trackingOnly()) {
            final var learning = configuration.resolve().settings().learning();
            require(
                    learning != null && Boolean.TRUE.equals(learning.enabled()) && source.eligible(),
                    "Child learning source setup revoked or unavailable");
        }
        require(
                !source.historical()
                        && source.purpose() != LearningSources.Purpose.SYNTHETIC
                        && source.root().equals(store.dir().toString())
                        && Files.isRegularFile(store.path(source.session()), LinkOption.NOFOLLOW_LINKS)
                        && knowledge.permits(
                                sources.runtimePolicy(source.policy()),
                                destination,
                                KnowledgePolicy.Use.REUSE,
                                clock.instant()),
                "Child source revoked or unavailable");
    }

    private void collectIdentities(final String session, final Map<String, SourceIdentity> identities) {
        final var source = parent(session);
        require(!identities.containsKey(source.id()), "Cyclic child source lineage");
        identities.put(source.id(), identity(store.path(source.session())));
        final var binding =
                records.latest(ORIGIN, claimDigest(session), Map.class).orElse(null);
        if (binding != null) {
            collectIdentities((String) binding.get("parent"), identities);
        }
    }

    private SourceIdentity identity(final Path path) {
        try {
            require(path.toRealPath().equals(path), "Unsafe source session path");
            final var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            require(attributes.isRegularFile() && attributes.fileKey() != null, "Source inode identity unavailable");
            return new SourceIdentity(path, attributes.fileKey());
        } catch (final IOException failure) {
            throw new IllegalArgumentException("Source session unavailable", failure);
        }
    }

    private record SourceIdentity(Path path, Object key) {}

    // One-shot creation proof only. Never upgrade a legacy lineage retrospectively.
    private BestieOwnedSessionPurge.ChildOwnership transcriptOwner(
            final String session, final String source, final Origin origin) throws IOException {
        final var parentOrigin = records.latest(ORIGIN, claimDigest(origin.parentSession()), Map.class)
                .orElse(null);
        final var parentSession = parentOrigin == null ? origin.parentSession() : (String) parentOrigin.get("session");
        final var parentOwner = records.latest(
                        "child-transcript-owner", parentSession, BestieOwnedSessionPurge.ChildOwnership.class)
                .orElse(null);
        if (parentOrigin != null && parentOwner == null) {
            return null; // A legacy child lineage cannot acquire creation proof retrospectively.
        }
        final var authority = (ChildAccess) origin.knowledge().access();
        final var root = parentOwner == null ? parentSession : parentOwner.foreground();
        final var task = authority.taskRoot == null
                ? null
                : records.latest("task-transcript-owner", authority.taskRoot, BestieTaskTranscriptPurge.Ownership.class)
                        .orElse(null);
        if (authority.taskRoot != null) {
            require(
                    task != null
                            && root.equals(authority.taskRoot)
                            && (parentOwner == null || parentOwner.generation() == 0)
                            && records.latest("task-transcript-closed", root, BestieTaskTranscriptPurge.Ownership.class)
                                    .isEmpty(),
                    "Task child root creation proof unavailable");
        }
        final var state = records.latest("foreground", root, Map.class).orElse(Map.of());
        final var generation = state.get("generation") instanceof Number number ? number.longValue() : 0;
        if (task == null
                && (generation == 0
                        || !"active".equals(state.get("state"))
                        || (parentOwner != null && parentOwner.generation() != generation)
                        || records.latest("foreground-transcript-owner", root, BestieOwnedSessionPurge.Ownership.class)
                                .isEmpty())) {
            return null;
        }
        final var folder = store.sessionDir(session).toAbsolutePath().normalize();
        final var attributes = Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        require(
                folder.toRealPath().equals(folder)
                        && attributes.isDirectory()
                        && attributes.fileKey() != null
                        && Files.size(store.path(session)) == 0,
                "Child creation is not a fresh directory");
        if (task != null) {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
            require(
                    attributes
                            .fileKey()
                            .equals(Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                    .fileKey()),
                    "Task child directory changed during creation");
        }
        final var owner = new BestieOwnedSessionPurge.ChildOwnership(
                new BestieOwnedSessionPurge.Ownership(
                        claimDigest(store.dir().toString()),
                        source,
                        attributes.fileKey().toString()),
                claimDigest(origin.session()),
                root,
                task == null ? generation : 0);
        records.commit(KnowledgeRecords.transaction(), records.revision(), "child-transcript-owner", session, owner);
        return owner;
    }

    // Runtime display identity, timing and reasoning are not learning evidence. Unknown metadata
    // remains intact and therefore ineligible; it must not be laundered into ordinary conversation.
    private SessionEntry evidence(final SessionEntry entry) {
        if (entry.others() == null
                || !Set.of(Message.IDENTITY_KEY, "thinking", "reasoningItems")
                        .containsAll(entry.others().keySet())) {
            return entry;
        }
        return new SessionEntry(
                entry.at(),
                entry.role(),
                entry.content(),
                entry.toolCalls(),
                entry.toolCallId(),
                entry.name(),
                entry.event(),
                null);
    }

    private final class ChildHistory implements History {
        private final Origin origin;
        private final BestieKnowledgeAdapter.BoundAccess access;
        private final String parent;
        private final String session;
        private final String source;
        private final LearningSources.Exposure exposure;
        private final FileChannel channel;
        private final Map<String, SourceIdentity> identities;
        private final BestieOwnedSessionPurge.ChildOwnership owner;
        private final LearningSources.Registration registration;
        private boolean closed;
        private boolean descriptorClosed;
        private boolean closurePublished;

        private ChildHistory(
                final Origin origin,
                final BestieKnowledgeAdapter.BoundAccess access,
                final String parent,
                final String session,
                final String source,
                final LearningSources.Exposure exposure,
                final FileChannel channel,
                final Map<String, SourceIdentity> identities,
                final BestieOwnedSessionPurge.ChildOwnership owner) {
            this.origin = origin;
            this.access = access;
            this.parent = parent;
            this.session = session;
            this.source = source;
            this.exposure = exposure;
            this.channel = channel;
            this.identities = identities;
            this.owner = owner;
            this.registration = sources.get(source);
        }

        private void checkSources() {
            lock.lock();
            try {
                require(
                        !closed || ((ChildAccess) origin.knowledge().access()).taskRoot == null,
                        "Task child history closed");
                if (((ChildAccess) origin.knowledge().access()).taskRoot != null) {
                    final var current = sources.get(source);
                    require(
                            current != null
                                    && registration.id().equals(current.id())
                                    && registration.rootId().equals(current.rootId())
                                    && registration.root().equals(current.root())
                                    && registration.session().equals(current.session())
                                    && registration.project().equals(current.project())
                                    && registration.purpose() == current.purpose()
                                    && registration.authorizationRevision().equals(current.authorizationRevision())
                                    && registration.policy().equals(current.policy())
                                    && registration.eligible() == current.eligible()
                                    && registration.historical() == current.historical()
                                    && registration.inherited().equals(current.inherited()),
                            "Task child source registration changed");
                }
                final var destination = access.pin().destination();
                identities.forEach((id, expected) -> {
                    requireLive(sources.get(id), destination);
                    require(expected.equals(identity(expected.path())), "Source session inode changed");
                });
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void append(final SessionEntry original) {
            final var authority = (ChildAccess) origin.knowledge().access();
            if (authority.gate != null) {
                authority.gate.admitted(() -> {
                    appendAdmitted(original);
                    return null;
                });
            } else {
                appendAdmitted(original);
            }
        }

        private void appendAdmitted(final SessionEntry original) {
            lock.lock();
            try {
                require(!closed, "Child history is closed");
                origin.knowledge().checkActive();
                checkSources();
                final var entry = evidence(((ChildAccess) origin.knowledge().access()).sanitize.apply(original));
                final var destination = access.pin().destination();
                requireLive(sources.get(parent), destination);
                requireLive(sources.get(source), destination);
                final var policy = KnowledgePolicy.compose(
                        Map.of("parent", sources.get(parent).policy()), access.producingPolicy(), Set.of());
                if (entry.content() instanceof String text
                        && Set.of("user", "assistant", "tool").contains(entry.role())
                        && entry.event() == null
                        && (entry.others() == null
                                || entry.others().isEmpty()
                                || "tool".equals(entry.role()) && entry.others().equals(Map.of("is_error", true)))) {
                    // Tool-call arguments/results are derived transcript content too, but are never
                    // promoted to plain human evidence by this cleanup/exposure registration.
                    SessionEvidence.protocolEntry(entry);
                    sources.exposure(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            source,
                            LearningSources.recordDigest(entry.role(), text),
                            LearningSources.Exposure.inherit(exposure, access.exposure()),
                            policy);
                }
                final var bytes = ByteBuffer.wrap((mapper.toString(entry) + "\n").getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(false);
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                lock.unlock();
            }
        }

        private void appendInvocation(final AgentEvent.SubagentInvocationChanged event, final String childSession) {
            final var authority = (ChildAccess) origin.knowledge().access();
            try (final var ignored = authority.gate.exclusive()) {
                lock.lock();
                try {
                    require(
                            !closed
                                    && origin.session().equals(event.sessionId())
                                    && origin.workdir().equals(event.workdir()),
                            "Invocation child owner mismatch");
                    authority.checkActive();
                    final var original = SubagentInvocationHistory.entry(clock.millis(), event);
                    final var payload = new LinkedHashMap<>(original.others());
                    payload.put(
                            "sessionId", session); // Physical, creation-proven history, not the logical runtime key.
                    final var entry = authority.sanitize.apply(
                            new SessionEntry(original.at(), null, null, null, null, null, original.event(), payload));
                    sources.invocation(
                            entry,
                            source,
                            origin.session(),
                            childSession,
                            access.producingPolicy(),
                            LearningSources.Exposure.inherit(exposure, access.exposure()));
                    final var bytes = ByteBuffer.wrap((mapper.toString(entry) + "\n").getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(false);
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                } finally {
                    lock.unlock();
                }
            }
        }

        @Override
        public void close() {
            final var authority = (ChildAccess) origin.knowledge().access();
            if (authority.gate != null) {
                try (final var ignored = authority.gate.exclusive()) {
                    closeExclusive();
                }
            } else {
                closeExclusive();
            }
        }

        private void closeExclusive() {
            lock.lock();
            try {
                closed = true; // fence append even if descriptor close or publication fails
                if (!descriptorClosed) {
                    channel.close();
                    descriptorClosed = true;
                }
                if (owner != null && !closurePublished) {
                    records.commit(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            "child-transcript-closed",
                            session,
                            owner);
                    closurePublished = true;
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                lock.unlock();
            }
        }
    }
}
