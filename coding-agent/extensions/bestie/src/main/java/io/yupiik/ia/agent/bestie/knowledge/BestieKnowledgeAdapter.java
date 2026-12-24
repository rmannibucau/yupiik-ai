/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.ia.agent.bestie.configuration.BestieKnowledgeConfiguration.SkillJarRegistration;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.maven.MavenResolver;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Runtime adapter, not a runtime factory. New integrations retain {@link BoundAccess} explicitly.
 * The registered resolver always fails closed: runtime, prompt, tool and child paths must
 * receive explicit access rather than resolve ambient authority.
 */
public final class BestieKnowledgeAdapter implements AutoCloseable {
    private final BestieKnowledgeService knowledge;
    private final KnowledgeRecords records;
    private final Clock clock;
    private final CanonicalKnowledgeAccess.Registration registration;
    private final Supplier<BestieKnowledgeService.Mode> publicationMode;
    private final Supplier<Map<String, SkillJarRegistration>> skillJars;
    private final MavenResolver mavenResolver;
    private final SkillJar archive;

    public BestieKnowledgeAdapter(
            final CodingAgentConfiguration configuration,
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final Supplier<BestieKnowledgeService.Mode> publicationMode) {
        this(configuration, knowledge, records, clock, publicationMode, Map::of, null, null);
    }

    public BestieKnowledgeAdapter(
            final CodingAgentConfiguration configuration,
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final Supplier<BestieKnowledgeService.Mode> publicationMode,
            final Supplier<Map<String, SkillJarRegistration>> skillJars,
            final MavenResolver mavenResolver,
            final SkillJar archive) {
        this.knowledge = knowledge;
        this.records = records;
        this.clock = clock;
        this.publicationMode = publicationMode;
        this.skillJars = skillJars;
        this.mavenResolver = mavenResolver;
        this.archive = archive;
        registration = CanonicalKnowledgeAccess.install(configuration, this::current);
    }

    /**
     * Bind trusted admission inputs before prompt construction. The immutable capability crosses
     * executor boundaries without a scoped binding and never selects another pin or workdir.
     * A refreshed pin requires a new runtime with matching prompt/skill caches.
     * The instruction must come from authenticated runtime input, never model/tool arguments.
     * The caller owns this adapter and its services until all retained accesses have drained.
     */
    public BoundAccess bind(
            final BestieKnowledgeService.Pin pin,
            final Path workdir,
            final String session,
            final String turn,
            final KnowledgePolicy runtimePolicy,
            final BestieKnowledgeService.HumanInstruction validatedRemember) {
        return bind(pin, workdir, session, turn, runtimePolicy, validatedRemember, null);
    }

    /** The task ID is trusted admission input; null selects only globally enabled SkillsJars. */
    public BoundAccess bind(
            final BestieKnowledgeService.Pin pin,
            final Path workdir,
            final String session,
            final String turn,
            final KnowledgePolicy runtimePolicy,
            final BestieKnowledgeService.HumanInstruction validatedRemember,
            final String taskId) {
        return bindRetained(
                pin,
                workdir,
                session,
                turn,
                runtimePolicy,
                validatedRemember,
                new BestieSkillJars(skillJars.get(), taskId, mavenResolver, archive));
    }

    private BoundAccess bindRetained(
            final BestieKnowledgeService.Pin pin,
            final Path workdir,
            final String session,
            final String turn,
            final KnowledgePolicy runtimePolicy,
            final BestieKnowledgeService.HumanInstruction validatedRemember,
            final BestieSkillJars jars) {
        Objects.requireNonNull(pin, "Canonical knowledge pin is required");
        Objects.requireNonNull(workdir, "Canonical working directory is required");
        Objects.requireNonNull(runtimePolicy, "Canonical runtime policy is required");
        require(workdir.isAbsolute() && workdir.normalize().equals(workdir), "Invalid real working directory");
        require(session != null && !session.isBlank(), "Canonical session is required");
        require(turn != null && !turn.isBlank(), "Canonical turn is required");
        final var access =
                new BoundAccess(new Scope(pin, workdir, session, turn, runtimePolicy, validatedRemember, jars));
        access.documents(workdir); // reject missing/substituted pins before constructing a prompt
        return access;
    }

    /** Persist at evidence boundaries, conservatively including uncited selected knowledge. */
    public LearningSources.Exposure exposure() {
        return current().exposure();
    }

    /** Disclosure lineage is separate from independence; bind this conjunction to produced evidence. */
    public KnowledgePolicy producingPolicy(final KnowledgePolicy ceiling) {
        return KnowledgePolicy.compose(Map.of("retained", current().producingPolicy()), ceiling, Set.of());
    }

    private BoundAccess current() {
        throw new IllegalArgumentException("not-ready: explicit Bestie canonical knowledge access is required");
    }

    @Override
    public void close() {
        registration.close();
    }

    private record Scope(
            BestieKnowledgeService.Pin pin,
            Path workdir,
            String session,
            String turn,
            KnowledgePolicy runtimePolicy,
            BestieKnowledgeService.HumanInstruction remember,
            BestieSkillJars jars) {}

    /** Immutable retained authority; operations use this selection, never ambient scoped state. */
    public final class BoundAccess implements BestieSkillAccess {
        private final Scope selected;

        private BoundAccess(final Scope selected) {
            this.selected = selected;
        }

        public BestieKnowledgeService.Pin pin() {
            return selected.pin();
        }

        public Path workdir() {
            return selected.workdir();
        }

        public String session() {
            return selected.session();
        }

        public String turn() {
            return selected.turn();
        }

        public KnowledgePolicy runtimePolicy() {
            return selected.runtimePolicy();
        }
        /** Retain the runtime snapshot, but never carry human intent into another turn. */
        @Override
        public BoundAccess turn(final String session, final String turn) {
            require(selected.session().equals(session), "Canonical session mismatch");
            return bindRetained(
                    selected.pin(),
                    selected.workdir(),
                    session,
                    turn,
                    selected.runtimePolicy(),
                    selected.turn().equals(turn) ? selected.remember() : null,
                    selected.jars());
        }

        /** Cached prompts cannot keep using a snapshot after any retained input is revoked. */
        @Override
        public void checkActive() {
            require(
                    documents(selected.workdir()).size()
                            == selected.pin().documents().size(),
                    "Canonical knowledge snapshot requires refresh after revocation");
        }

        public boolean permitsCompaction(final KnowledgePolicy.Destination destination) {
            checkActive();
            return knowledge.permitsCompaction(selected.pin(), destination, clock.instant(), selected.runtimePolicy());
        }

        /**
         * Delegate the SAME pin/workdir with an intersected ceiling and new evidence identity.
         * Children, including nested children, never inherit a protected-remember directive.
         */
        public BoundAccess child(final String session, final String turn, final KnowledgePolicy ceiling) {
            return bindRetained(
                    selected.pin(),
                    selected.workdir(),
                    session,
                    turn,
                    KnowledgePolicy.compose(Map.of("parent", selected.runtimePolicy()), ceiling, Set.of()),
                    null,
                    selected.jars());
        }

        /** Retain all selected knowledge as exposure, even if a model omits its citations. */
        public LearningSources.Exposure exposure() {
            return new LearningSources.Exposure(
                    selected.pin().documents().stream()
                            .map(d -> d.id() + "@" + selected.pin().catalogRevision())
                            .toList(),
                    List.of(),
                    selected.session(),
                    selected.turn(),
                    false);
        }

        /** All retained inputs AND the runtime ceiling participate, irrespective of ambient context. */
        public KnowledgePolicy producingPolicy() {
            final var dependencies = new LinkedHashMap<String, KnowledgePolicy>();
            selected.pin().documents().forEach(d -> dependencies.put(d.id(), d.policy()));
            return KnowledgePolicy.compose(dependencies, selected.runtimePolicy(), Set.of());
        }

        private List<BestieKnowledgeService.Document> documents(final Path workdir) {
            require(workdir == null || workdir.equals(selected.workdir()), "Canonical workdir mismatch");
            return knowledge.usable(
                    selected.pin(), selected.pin().destination(), clock.instant(), selected.runtimePolicy());
        }

        @Override
        public String memory(final boolean global, final Path workdir) {
            return documents(workdir).stream()
                    .filter(d -> d.kind() == BestieKnowledgeService.Kind.MEMORY)
                    .filter(d -> global == d.scope().equals("owner-global"))
                    .map(d -> "- [" + d.qualification() + "; " + d.id() + "] " + d.body())
                    .collect(Collectors.joining("\n"));
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            documents(workdir); // enforce scope, pin and current disclosure
            final var target = global ? "owner-global" : selected.pin().project();
            final var directive = selected.remember();
            if (directive != null
                    && directive.text().equals(fact)
                    && directive.scope().equals(target)) {
                final var policy = producingPolicy();
                return knowledge
                        .remember(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                directive,
                                policy,
                                selected.pin().destination(),
                                clock.instant())
                        .outcome()
                        .name()
                        .toLowerCase(java.util.Locale.ROOT)
                        .replace('_', '-');
            }
            // Tool arguments cannot establish human intent, source support, or protected status.
            final var mode = Objects.requireNonNull(publicationMode.get(), "Publication mode is required");
            if (mode == BestieKnowledgeService.Mode.OFF) {
                return "rejected: inferred learning is off";
            }
            final var id = BestieKnowledgeService.identity(BestieKnowledgeService.Kind.MEMORY, target, fact);
            final var old = knowledge.current().get(id);
            if (old != null) {
                return switch (old.state()) {
                    case ACTIVE -> "already-known";
                    case PROPOSED -> "proposed";
                    default -> "rejected";
                };
            }
            final var policy = producingPolicy();
            final var sourceReference = selected.session() + "/" + selected.turn();
            final var evidence = new EvidenceRubric.Evidence(
                    sourceReference,
                    KnowledgeCatalog.claimDigest(fact),
                    target,
                    List.of(sourceReference),
                    EvidenceRubric.Kind.MODEL_CLAIM,
                    EvidenceRubric.Polarity.SUPPORTS,
                    clock.millis(),
                    policy);
            final var publication = knowledge.publish(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    "tool-" + KnowledgeRecords.transaction(),
                    List.of(new BestieKnowledgeService.Candidate(
                            BestieKnowledgeService.Kind.MEMORY,
                            fact,
                            target,
                            "Model inference; requires source review",
                            policy,
                            List.of(evidence),
                            dependencies(),
                            EvidenceRubric.Risk.LOW,
                            false)),
                    mode,
                    selected.pin().destination(),
                    clock.instant());
            return publication.documents().isEmpty() ? "rejected" : "proposed";
        }

        /** Actual selected context is lineage even when model output supplies no citations. */
        private Map<String, String> dependencies() {
            final var dependencies = new LinkedHashMap<String, String>();
            for (final var document : selected.pin().documents()) {
                document.dependencies().forEach((key, value) -> {
                    final var previous = dependencies.putIfAbsent(key, value);
                    require(previous == null || previous.equals(value), "Conflicting retained context dependencies");
                });
                dependencies.put(document.id(), records.fingerprint(document));
            }
            return Map.copyOf(dependencies);
        }

        @Override
        public List<BestieSkillAccess.Skill> skills(final Path workdir) {
            final var skills = new ArrayList<>(documents(workdir).stream()
                    .filter(d -> d.kind() == BestieKnowledgeService.Kind.SKILL)
                    .map(d -> new BestieSkillAccess.Skill(d.id(), "[" + d.qualification() + "] " + d.applicability()))
                    .toList());
            if (permitsSkillJars()) {
                skills.addAll(selected.jars().skills());
            }
            return List.copyOf(skills);
        }

        @Override
        public String skill(final String id, final Path workdir) {
            return documents(workdir).stream()
                    .filter(d -> d.kind() == BestieKnowledgeService.Kind.SKILL && d.id().equals(id))
                    .map(d -> "[" + d.qualification() + "; " + d.id() + "]\nApplicability: " + d.applicability() + "\n"
                            + d.body())
                    .findFirst()
                    .orElseGet(() -> permitsSkillJars() ? selected.jars().skill(id) : null);
        }

        @Override
        public String skillResource(final String id, final String resource, final Path workdir) {
            documents(workdir);
            return permitsSkillJars() ? selected.jars().resource(id, resource) : null;
        }

        private boolean permitsSkillJars() {
            return selected.jars().enabled()
                    && knowledge.permits(
                            selected.runtimePolicy(),
                            selected.pin().destination(),
                            KnowledgePolicy.Use.REUSE,
                            clock.instant());
        }
    }
}
