/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding.InvocationIdentity;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.BestieSkillAccess;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** One fresh durable conversation per real invocation. Never imports or resumes evidence. */
public final class BestieTaskSessions {
    private static final Pattern TITLE_CONTROL_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]+");
    private final KnowledgeRecords records;
    private final BestieKnowledgeService knowledge;
    private final LearningSources sources;
    private final FileSessionStore store;
    private final ServiceAdmissionGate gate;
    private final JsonMapper mapper;
    private final Clock clock;
    private final SetupResolver setups;
    private final PersistentContentSecrets secrets;

    public BestieTaskSessions(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final FileSessionStore store,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock,
            final SetupResolver setups,
            final SecretRedactor redactor) {
        this.records = Objects.requireNonNull(records);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.sources = Objects.requireNonNull(sources);
        this.store = Objects.requireNonNull(store);
        this.gate = Objects.requireNonNull(gate);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.setups = Objects.requireNonNull(setups);
        this.secrets = new PersistentContentSecrets(
                Objects.requireNonNull(Objects.requireNonNull(redactor).registry()));
        require(
                store.dir().toAbsolutePath().normalize().startsWith(gate.home()),
                "Task storage must be private Bestie storage");
    }

    /** Trusted configuration resolver, never task inputs or provider metadata. Null means no learning eligibility. */
    @FunctionalInterface
    public interface SetupResolver {
        LearningSources.Setup resolve(RunSpec spec, KnowledgePolicy.Destination destination);

        /** Owner-selected global ceiling, independent of learning eligibility. */
        default Duration retentionAge() {
            return Duration.ofDays(7);
        }
    }

    public Session open(
            final RunSpec spec,
            final BestieKnowledgeAdapter.BoundAccess parent,
            final ChatSettings settings,
            final BooleanSupplier active) {
        return gate.admitted(() -> {
            require(active.getAsBoolean(), "Task authority revoked");
            parent.checkActive();
            require(parent.pin().project().equals(spec.task().project()), "Task project changed");
            final var destination = parent.pin().destination();
            final var setup = setups.resolve(spec, destination);
            final var id = store.create();
            FileChannel channel = null;
            try {
                final var path = store.path(id);
                require(path.toRealPath().equals(path), "Unsafe task transcript path");
                final var directory = identity(store.sessionDir(id), true);
                Files.setPosixFilePermissions(store.sessionDir(id), PosixFilePermissions.fromString("rwx------"));
                require(
                        directory.equals(identity(store.sessionDir(id), true)),
                        "Task directory changed during creation");
                final var file = identity(path, false);
                require(Files.size(path) == 0, "Task creation must be empty");
                channel = FileChannel.open(
                        path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
                require(file.equals(identity(path, false)), "Task transcript changed during open");
                var access = parent.child(id, "invocation", parent.runtimePolicy());
                final String source;
                if (setup != null) {
                    require(
                            setup.enabled() && !setup.historicalUncertaintyAcknowledged(),
                            "Task setup must authorize new conversations");
                    final var policy = KnowledgePolicy.compose(
                            Map.of("setup", setup.policy()), access.producingPolicy(), Set.of());
                    require(
                            knowledge.permits(policy, destination, KnowledgePolicy.Use.REUSE, clock.instant()),
                            "Task disclosure denied");
                    source = sources.registerRealSession(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            new LearningSources.Setup(
                                    setup.rootId(), setup.authorizationRevision(), policy, true, false),
                            store.dir(),
                            id,
                            spec.task().project(),
                            LearningSources.Purpose.TASK,
                            access.exposure());
                    access = access.child(id, "invocation", sources.get(source).policy());
                } else {
                    source = sources.registerOwnedTaskTrace(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            store.dir(),
                            id,
                            spec.task().project(),
                            access.producingPolicy(),
                            access.exposure());
                }
                final var proof = new BestieTaskTranscriptPurge.Ownership(
                        claimDigest(store.dir().toString()),
                        source,
                        directory,
                        BestieConfigurationFingerprint.digest(mapper, spec),
                        file);
                records.commit(KnowledgeRecords.transaction(), records.revision(), "task-transcript-owner", id, proof);
                final var now = clock.instant();
                final var age = setups.retentionAge();
                require(age != null && !age.isNegative() && !age.isZero(), "Invalid task retention age");
                final var ceiling = now.plus(age);
                final var expiry = access.producingPolicy().retainUntil().isBefore(ceiling)
                        ? access.producingPolicy().retainUntil()
                        : ceiling;
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        "task-transcript-time",
                        id,
                        new BestieTaskSessionTiming(proof, now.toString(), null, null, expiry.toString()));
                storeTitle(id, spec, now);
                return new Session(id, source, access, settings, active, channel, proof, spec, setup);
            } catch (final IOException | RuntimeException | Error failure) {
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (final IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                // No append has been exposed. Never delete by path after an identity failure.
                if (failure instanceof IOException io) {
                    throw new UncheckedIOException(io);
                }
                if (failure instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) failure;
            }
        });
    }

    private void storeTitle(final String id, final RunSpec spec, final Instant now) {
        final var date = (spec.admittedAt() == null ? now : Instant.parse(spec.admittedAt()))
                .atOffset(ZoneOffset.UTC)
                .toLocalDate();
        final var name = spec.task().name();
        final var label = name == null || name.isBlank() ? spec.taskId() : name;
        final var title = TITLE_CONTROL_CHARACTERS
                .matcher(secrets.redact(label + " - " + date))
                .replaceAll(" ")
                .strip();
        try {
            store.title(id, title);
        } catch (final UncheckedIOException ignored) {
            // Display metadata is optional; a title write must not block a task invocation.
        }
    }

    private static String identity(final Path path, final boolean directory) throws IOException {
        require(path.toRealPath().equals(path), "Aliased task storage");
        final var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        require(
                (directory ? attributes.isDirectory() : attributes.isRegularFile()) && attributes.fileKey() != null,
                "Task inode identity unavailable");
        return attributes.fileKey().toString();
    }

    // Sanitize decoded values, not JSON bytes: escaped/structured secrets must be removed too.
    // This projection alone is used for both evidence locators and durable serialization.
    private SessionEntry sanitize(final SessionEntry entry) {
        final var calls = entry.toolCalls() == null
                ? null
                : entry.toolCalls().stream()
                        .map(call -> {
                            final var function = call.function();
                            if (function == null || function.arguments() == null) {
                                return call;
                            }
                            final var arguments = mapper.toString(
                                    sanitizeValue(mapper.fromString(Object.class, function.arguments())));
                            return new ToolCall(
                                    call.id(),
                                    call.type(),
                                    new ToolCall.FunctionCall(function.name(), arguments),
                                    call.index());
                        })
                        .toList();
        final var structured = new SessionEntry(
                entry.at(),
                entry.role(),
                entry.content(),
                calls,
                entry.toolCallId(),
                entry.name(),
                entry.event(),
                entry.others());
        return mapper.fromString(
                SessionEntry.class,
                mapper.toString(sanitizeValue(mapper.fromString(Object.class, mapper.toString(structured)))));
    }

    private Object sanitizeValue(final Object value) {
        if (value instanceof String text) {
            return secrets.redact(text);
        }
        if (value instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> {
                final var safeKey = secrets.redact((String) key);
                require(!result.containsKey(safeKey), "Secret redaction collided with evidence metadata");
                result.put(safeKey, sanitizeValue(item));
            });
            return result;
        }
        if (value instanceof List<?> list) {
            final var result = new ArrayList<Object>(list.size());
            list.forEach(item -> result.add(sanitizeValue(item)));
            return result;
        }
        return value;
    }

    public final class Session
            implements AutoCloseable,
                    BestieSkillAccess,
                    SessionEvidence,
                    SessionInvocationEvidence,
                    ServiceAdmissionGate.Bound {
        private final String id;
        private final String source;
        private final BestieKnowledgeAdapter.BoundAccess access;
        private final ChatSettings settings;
        private final BooleanSupplier active;
        private final FileChannel channel;
        private final BestieTaskTranscriptPurge.Ownership proof;
        private final RunSpec spec;
        private final LearningSources.Setup setup;
        private final TurnToolResources resources = new TurnToolResources();
        private boolean closed;
        private boolean published;

        private Session(
                final String id,
                final String source,
                final BestieKnowledgeAdapter.BoundAccess access,
                final ChatSettings settings,
                final BooleanSupplier active,
                final FileChannel channel,
                final BestieTaskTranscriptPurge.Ownership proof,
                final RunSpec spec,
                final LearningSources.Setup setup) {
            this.id = id;
            this.source = source;
            this.access = access;
            this.settings = settings;
            this.active = active;
            this.channel = channel;
            this.proof = proof;
            this.spec = spec;
            this.setup = setup;
        }

        public String id() {
            return id;
        }

        public String sourceId() {
            return source;
        }

        /** Trusted factory only: join this freshly created root to the authenticated worker launch. */
        public void bindGit(final InvocationIdentity invocation) {
            gate.admitted(() -> {
                checkActive();
                require(
                        invocation != null
                                && invocation.generation() > 0
                                && invocation.pid() > 0
                                && invocation.run() != null
                                && !invocation.run().isBlank()
                                && invocation.attempt() != null
                                && !invocation.attempt().isBlank()
                                && invocation.boot() != null
                                && !invocation.boot().isBlank()
                                && invocation.processStart() != null
                                && !invocation.processStart().isBlank(),
                        "Git invocation identity unavailable");
                final var view = records.readView(
                        Set.of(BestieGitSessionBinding.KIND, "task-transcript-owner", "task-transcript-closed"));
                require(
                        view.entries("task-transcript-closed").stream()
                                .noneMatch(e -> e.entityId().equals(id)),
                        "Git task root closed");
                final var owner = view.entries("task-transcript-owner").reversed().stream()
                        .filter(e -> e.entityId().equals(id))
                        .findFirst()
                        .orElseThrow();
                require(
                        proof.equals(view.read(owner, BestieTaskTranscriptPurge.Ownership.class)),
                        "Git task root owner changed");
                for (final var entry : view.entries(BestieGitSessionBinding.KIND)) {
                    require(!entry.entityId().equals(id), "Git task root already bound");
                    require(
                            !view.read(entry, BestieGitSessionBinding.class)
                                    .invocation()
                                    .equals(invocation),
                            "Git invocation already bound");
                }
                records.commit(
                        KnowledgeRecords.transaction(),
                        view.snapshot().revision(),
                        BestieGitSessionBinding.KIND,
                        id,
                        new BestieGitSessionBinding(1, invocation, id, proof));
                return null;
            });
        }

        public BestieKnowledgeAdapter.BoundAccess access() {
            return access;
        }

        @Override
        public ServiceAdmissionGate serviceGate() {
            return gate;
        }

        @Override
        public TurnToolResources toolResources() {
            return resources;
        }

        @Override
        public boolean requiresExplicitTurn() {
            return true;
        }

        @Override
        public CanonicalKnowledgeAccess.Access turn(final String session, final String turn) {
            require(id.equals(session) && "invocation".equals(turn), "Task evidence identity mismatch");
            checkActive();
            return this;
        }

        @Override
        public void checkActive() {
            gate.admitted(() -> {
                require(!closed && active.getAsBoolean(), "Task evidence authority closed");
                access.checkActive();
                if (setup != null) {
                    final var current = setups.resolve(spec, access.pin().destination());
                    require(
                            current != null
                                    && current.enabled()
                                    && !current.historicalUncertaintyAcknowledged()
                                    && current.rootId().equals(setup.rootId())
                                    && current.authorizationRevision().equals(setup.authorizationRevision())
                                    && current.policy().equals(setup.policy()),
                            "Task source setup changed");
                }
                final var registration = sources.get(source);
                require(
                        registration != null
                                && registration.eligible() == (setup != null)
                                && !registration.historical()
                                && registration.purpose() == LearningSources.Purpose.TASK
                                && registration.session().equals(id)
                                && registration
                                        .authorizationRevision()
                                        .equals(setup == null ? "tracking-only" : setup.authorizationRevision())
                                && registration
                                        .policy()
                                        .bindings()
                                        .containsAll(access.runtimePolicy().bindings())
                                && (setup == null
                                        ? registration
                                                .policy()
                                                .permits(
                                                        access.pin().destination(),
                                                        KnowledgePolicy.Use.REUSE,
                                                        clock.instant())
                                        : knowledge.permits(
                                                registration.policy(),
                                                access.pin().destination(),
                                                KnowledgePolicy.Use.REUSE,
                                                clock.instant())),
                        "Task learning source revoked");
                try {
                    require(
                            proof.directoryKey().equals(identity(store.sessionDir(id), true))
                                    && proof.fileKey().equals(identity(store.path(id), false)),
                            "Task transcript inode changed");
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
                return null;
            });
        }

        @Override
        public void checkRoute(final ChatSettings selected) {
            // Child routing retains an explicit $provider/model reference in settings. Accept only
            // that exact spelling of this pinned route, never an alias or another provider.
            final var routed = new ChatSettings(
                    settings.providerId(),
                    "$" + settings.providerId() + "/" + settings.model(),
                    settings.variant(),
                    settings.sampling());
            require(settings.equals(selected) || routed.equals(selected), "Task route changed");
            checkActive();
        }

        @Override
        public CanonicalKnowledgeAccess.Access child(final String session, final String turn, final String policy) {
            return BestieChildSessions.child(
                    access,
                    session,
                    turn,
                    this::checkActive,
                    this::checkRoute,
                    gate,
                    id,
                    BestieTaskSessions.this::sanitize);
        }

        @Override
        public void publishInvocation(final Runnable publication) {
            gate.admitted(() -> {
                checkActive();
                publication.run();
                return null;
            });
        }

        @Override
        public void appendInvocation(final AgentEvent.SubagentInvocationChanged event, final String childSession) {
            gate.admitted(() -> {
                checkActive();
                require(
                        id.equals(event.sessionId()) && access.workdir().equals(event.workdir()),
                        "Task invocation owner mismatch");
                final var entry = sanitize(SubagentInvocationHistory.entry(clock.millis(), event));
                sources.invocation(entry, source, id, childSession, access.producingPolicy(), access.exposure());
                try {
                    final var bytes = ByteBuffer.wrap((mapper.toString(entry) + "\n").getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(false);
                    final var timing = records.latest("task-transcript-time", id, BestieTaskSessionTiming.class)
                            .orElseThrow();
                    records.commit(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            "task-transcript-time",
                            id,
                            new BestieTaskSessionTiming(
                                    proof, timing.createdAt(), clock.instant().toString(), null, timing.expiresAt()));
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
                return null;
            });
        }

        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            require(id.equals(session), "Task evidence session mismatch");
            return entry -> gate.admitted(() -> {
                checkActive();
                final var original = SessionEvidence.protocolEntry(entry);
                require(
                        entry.others() == null
                                || entry.others().isEmpty()
                                || entry.others().equals(original.others()),
                        "Unknown task evidence metadata");
                final var protocol = SessionEvidence.protocolEntry(sanitize(original));
                if (source != null) {
                    sources.exposure(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            source,
                            LearningSources.recordDigest(protocol.role(), (String) protocol.content()),
                            access.exposure(),
                            access.producingPolicy());
                }
                try {
                    final var bytes =
                            ByteBuffer.wrap((mapper.toString(protocol) + "\n").getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(false);
                    final var timing = records.latest("task-transcript-time", id, BestieTaskSessionTiming.class)
                            .orElseThrow();
                    records.commit(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            "task-transcript-time",
                            id,
                            new BestieTaskSessionTiming(
                                    proof, timing.createdAt(), clock.instant().toString(), null, timing.expiresAt()));
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
                return null;
            });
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
        public String skill(final String skill, final Path workdir) {
            checkActive();
            return access.skill(skill, workdir);
        }

        @Override
        public String skillResource(final String id, final String resource, final Path workdir) {
            checkActive();
            return access.skillResource(id, resource, workdir);
        }

        /** Stop append authority immediately without publishing a closure/termination receipt. */
        public void fence() {
            try (final var ignored = gate.exclusive()) {
                ignored.verify();
                closed = true;
                try {
                    resources.close();
                } finally {
                    try {
                        channel.close();
                    } catch (final IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        /** Transcript closure only, not a claim of provider, sandbox or task termination. Retry publication safely. */
        @Override
        public void close() {
            try (final var ignored = gate.exclusive()) {
                ignored.verify();
                fence();
                require(!channel.isOpen() && resources.drained(), "Task transcript resources not drained");
                if (!published) {
                    records.commit(
                            KnowledgeRecords.transaction(), records.revision(), "task-transcript-closed", id, proof);
                    final var timing = records.latest("task-transcript-time", id, BestieTaskSessionTiming.class)
                            .orElseThrow();
                    if (timing.closedAt() == null) {
                        records.commit(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                "task-transcript-time",
                                id,
                                new BestieTaskSessionTiming(
                                        proof,
                                        timing.createdAt(),
                                        timing.lastAppendAt(),
                                        clock.instant().toString(),
                                        timing.expiresAt()));
                    }
                    published = true;
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }
}
