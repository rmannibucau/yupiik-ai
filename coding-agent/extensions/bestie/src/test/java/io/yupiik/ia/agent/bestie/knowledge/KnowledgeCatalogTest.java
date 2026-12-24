/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.IncrementalAssessment;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.skills.CanonicalSkillRequest;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeCatalogTest {
    @TempDir
    Path temporary;

    private RuntimeContainer container;
    private Instance<JsonMapper> mapper;
    private Instance<SkillLocator> locator;
    private BestieJournal journal;
    private KnowledgeCatalog catalog;
    private final String claim = "Use a separate scratch directory for each independent attempt.";
    private final Instant now = Instant.ofEpochMilli(100);
    private final KnowledgePolicy.Destination destination =
            new KnowledgePolicy.Destination("provider", "account/endpoint");
    private final KnowledgePolicy.Destination other =
            new KnowledgePolicy.Destination("provider", "other-account/endpoint");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("p", "1", List.of(destination, other), true, true, 1000)));

    @BeforeEach
    void setup() throws Exception {
        container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> matches(bean.type(), JsonCodec.class)
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == Emitter.class
                                || bean.type() == BestieSkillRequests.class
                                || bean.type() == SkillLocator.class
                                || bean.type() == DefaultSkillLoader.class
                                || bean.type() == FrontmatterParser.class
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> listener.eventType() == CanonicalSkillRequest.Catalog.class
                                || listener.eventType() == CanonicalSkillRequest.Load.class;
                    }
                })
                .start();
        mapper = container.lookup(JsonMapper.class);
        locator = container.lookup(SkillLocator.class);
        journal = new BestieJournal(temporary.toRealPath().resolve("journal"));
        catalog = new KnowledgeCatalog(journal, mapper.instance());
    }

    @AfterEach
    void close() {
        if (locator != null) {
            locator.close();
        }
        if (mapper != null) {
            mapper.close();
        }
        if (container != null) {
            container.close();
        }
    }

    @Test
    void explicitOptionalKnowledgePrecedesRankedMatchesWithoutDisplacingRequiredKnowledge() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var optional = importKnowledge(
                knowledge, records, "alpha", BestieKnowledgeService.Kind.SKILL, "Inspect local fixtures.", policy);
        final var ranked = importKnowledge(
                knowledge, records, "alpha", BestieKnowledgeService.Kind.SKILL, "Prefer golden snapshots.", policy);
        final var optionalPin = knowledge.pin(
                "optional-pin",
                "optional-pin",
                "alpha",
                "golden snapshots",
                destination,
                Set.of(),
                Set.of(optional),
                512,
                now);
        assertEquals(
                List.of(optional),
                optionalPin.documents().stream()
                        .map(BestieKnowledgeService.Document::id)
                        .toList());
        final var requiredPin = knowledge.pin(
                "required-pin",
                "required-pin",
                "alpha",
                "fixtures",
                destination,
                Set.of(ranked),
                Set.of(optional),
                512,
                now);
        assertEquals(
                List.of(ranked),
                requiredPin.documents().stream()
                        .map(BestieKnowledgeService.Document::id)
                        .toList());
    }

    @Test
    void optionalSelectionNeverBypassesScopeOrDisclosureAndMissingOptionalDoesNotBlock() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var otherProject = importKnowledge(
                knowledge, records, "beta", BestieKnowledgeService.Kind.SKILL, "Inspect beta fixtures.", policy);
        final var deniedPolicy = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("denied", "1", List.of(other), true, true, 500)));
        final var denied = knowledge
                .importMarkdown(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        new BestieKnowledgeService.TrustedImport(
                                "human",
                                "selected-markdown",
                                BestieKnowledgeService.Kind.SKILL,
                                "alpha",
                                "Inspect restricted fixtures.",
                                "Only the admitted destination."),
                        deniedPolicy,
                        other,
                        now)
                .itemId();
        final var pin = knowledge.pin(
                "optional-pin",
                "optional-pin",
                "alpha",
                "fixtures",
                destination,
                Set.of(),
                Set.of(otherProject, denied, "missing"),
                24000,
                now);
        assertTrue(pin.documents().isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.pin(
                        "required-pin",
                        "required-pin",
                        "alpha",
                        "fixtures",
                        destination,
                        Set.of(denied),
                        Set.of(),
                        24000,
                        now));
    }

    @Test
    void boundAccessCrossesConcurrentAndNestedExecutorBoundariesWithoutSelectionLeakage() throws Exception {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var firstSkill = importKnowledge(
                knowledge,
                records,
                "alpha",
                BestieKnowledgeService.Kind.SKILL,
                "Read the alpha tests before editing.",
                policy);
        importKnowledge(knowledge, records, "alpha", BestieKnowledgeService.Kind.MEMORY, "Prefer alpha tests.", policy);
        final var secondSkill = importKnowledge(
                knowledge,
                records,
                "beta",
                BestieKnowledgeService.Kind.SKILL,
                "Read the beta tests before editing.",
                policy);
        importKnowledge(knowledge, records, "beta", BestieKnowledgeService.Kind.MEMORY, "Prefer beta tests.", policy);
        final var firstPin = knowledge.pin("pin-alpha", "alpha", "alpha", "", destination, Set.of(), 24000, now);
        final var secondPin = knowledge.pin("pin-beta", "beta", "beta", "", destination, Set.of(), 24000, now);
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                        configuration,
                        knowledge,
                        records,
                        Clock.fixed(now, ZoneOffset.UTC),
                        () -> BestieKnowledgeService.Mode.REVIEW);
                final var executor = Executors.newFixedThreadPool(2)) {
            final var alpha = adapter.bind(firstPin, temporary, "alpha-session", "1", policy, null);
            final var beta = adapter.bind(secondPin, temporary.resolve("beta"), "beta-session", "2", policy, null);
            final var alphaSelection = CanonicalKnowledgeAccess.Selection.canonicalRequired(alpha);
            final var betaSelection = CanonicalKnowledgeAccess.Selection.canonicalRequired(beta);
            assertEquals(List.of(firstSkill), locator.instance().skillNames(configuration, temporary, alphaSelection));
            assertEquals(
                    List.of(secondSkill), locator.instance().skillNames(configuration, beta.workdir(), betaSelection));
            final var store = new MemoryStore(configuration);
            assertThrows(IllegalArgumentException.class, () -> CanonicalKnowledgeAccess.resolve(configuration));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> alphaSelection.child("child", "3", "unresolved-profile-policy"));
            final var barrier = new CyclicBarrier(2);
            final var first = CompletableFuture.runAsync(
                            () -> {
                                rendezvous(barrier);
                                assertTrue(store.readProject(temporary, alphaSelection)
                                        .contains("Prefer alpha tests."));
                                assertTrue(assertDoesNotThrow(() -> locator.instance()
                                                .skill(configuration, firstSkill, temporary, alphaSelection))
                                        .contains("alpha tests"));
                                assertNull(assertDoesNotThrow(() -> locator.instance()
                                        .skill(configuration, secondSkill, temporary, alphaSelection)));
                                for (var i = 0; i < 16; i++) {
                                    assertTrue(
                                            alpha.memory(false, alpha.workdir()).contains("Prefer alpha tests."));
                                    assertFalse(
                                            alpha.memory(false, alpha.workdir()).contains("beta"));
                                    assertEquals(
                                            firstSkill,
                                            alpha.skills(alpha.workdir())
                                                    .getFirst()
                                                    .id());
                                    assertTrue(alpha.skill(firstSkill, alpha.workdir())
                                            .contains("alpha tests"));
                                    assertNull(alpha.skill(secondSkill, alpha.workdir()));
                                }
                            },
                            executor)
                    .thenCompose(ignored -> CompletableFuture.supplyAsync(
                            () -> alpha.child("child", "3", policy).child("nested", "4", policy), executor))
                    .thenAcceptAsync(
                            nested -> {
                                assertEquals(firstPin, nested.pin());
                                assertEquals("nested", nested.session());
                                assertEquals("4", nested.turn());
                                assertTrue(nested.memory(false, temporary).contains("alpha tests"));
                            },
                            executor);
            final var second = CompletableFuture.runAsync(
                    () -> {
                        rendezvous(barrier);
                        assertTrue(
                                store.readProject(beta.workdir(), betaSelection).contains("Prefer beta tests."));
                        assertTrue(assertDoesNotThrow(() -> locator.instance()
                                        .skill(configuration, secondSkill, beta.workdir(), betaSelection))
                                .contains("beta tests"));
                        assertNull(assertDoesNotThrow(() ->
                                locator.instance().skill(configuration, firstSkill, beta.workdir(), betaSelection)));
                        for (var i = 0; i < 16; i++) {
                            assertTrue(beta.memory(false, beta.workdir()).contains("Prefer beta tests."));
                            assertFalse(beta.memory(false, beta.workdir()).contains("alpha"));
                            assertEquals(
                                    secondSkill,
                                    beta.skills(beta.workdir()).getFirst().id());
                            assertTrue(beta.skill(secondSkill, beta.workdir()).contains("beta tests"));
                            assertNull(beta.skill(firstSkill, beta.workdir()));
                        }
                    },
                    executor);
            CompletableFuture.allOf(first, second).join();
            assertThrows(IllegalArgumentException.class, () -> alpha.memory(false, beta.workdir()));
            assertThrows(IllegalArgumentException.class, () -> alpha.write(false, "wrong project", beta.workdir()));
        }
    }

    @Test
    void retainedAsyncToolWritesUseRetainedPolicyAndEvidenceNotAmbientScope() throws Exception {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var narrow = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, 500)));
        importKnowledge(
                knowledge, records, "alpha", BestieKnowledgeService.Kind.MEMORY, "Prefer focused alpha tests.", narrow);
        final var pin = knowledge.pin("pin-alpha", "alpha", "alpha", "", destination, Set.of(), 24000, now);
        final var empty = knowledge.pin("pin-beta", "beta", "beta", "", destination, Set.of(), 24000, now);
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        final var instruction = new BestieKnowledgeService.HumanInstruction("human", "Prefer small changes.", "alpha");
        try (final var adapter = new BestieKnowledgeAdapter(
                        configuration,
                        knowledge,
                        records,
                        Clock.fixed(now, ZoneOffset.UTC),
                        () -> BestieKnowledgeService.Mode.REVIEW);
                final var executor = Executors.newSingleThreadExecutor()) {
            final var retained = adapter.bind(pin, temporary, "alpha-session", "alpha-turn", policy, instruction);
            // A tool callback uses only its explicit retained authority.
            assertEquals(
                    "saved",
                    executor.submit(() -> retained.write(false, instruction.text(), temporary))
                            .get());
            final var beta = adapter.bind(empty, temporary.resolve("beta"), "beta-session", "beta-turn", policy, null);
            assertTrue(beta.memory(false, beta.workdir()).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> CanonicalKnowledgeAccess.resolve(configuration));
            assertEquals("proposed", retained.write(false, "Prefer focused regression checks.", temporary));
            final var saved = knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(
                            BestieKnowledgeService.Kind.MEMORY, "alpha", instruction.text()));
            assertTrue(saved.humanProtected());
            assertFalse(saved.policy().permits(other, KnowledgePolicy.Use.REUSE, now));
            assertEquals(500, saved.policy().retainUntil().toEpochMilli());
            final var proposed = knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(
                            BestieKnowledgeService.Kind.MEMORY, "alpha", "Prefer focused regression checks."));
            assertFalse(proposed.humanProtected());
            assertFalse(proposed.policy().permits(other, KnowledgePolicy.Use.REUSE, now));
            assertEquals(
                    List.of("alpha-session/alpha-turn"),
                    proposed.evidence().getFirst().independenceRoots());
            assertEquals("alpha-session", retained.exposure().session());
            assertEquals(1, retained.exposure().catalogVersions().size());
            assertThrows(IllegalArgumentException.class, () -> CanonicalKnowledgeAccess.resolve(configuration));
        }
    }

    @Test
    void sameForegroundTurnRetainsProtectedRemember() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var instruction =
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project");
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                Clock.fixed(now, ZoneOffset.UTC),
                () -> BestieKnowledgeService.Mode.OFF)) {
            final var retained = adapter.bind(pin, temporary, "session", "first", policy, instruction);
            final var runtime = CanonicalKnowledgeAccess.Selection.canonicalRequired(retained);
            final var turn = runtime.turn("session", "first");
            assertDoesNotThrow(() -> turn.check(runtime, "session"));
            assertEquals("session", turn.session());
            assertEquals("first", turn.id());
            assertEquals("saved", turn.selection().access().write(false, instruction.text(), temporary));
            assertTrue(knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(
                            BestieKnowledgeService.Kind.MEMORY, "project", instruction.text()))
                    .humanProtected());
        }
    }

    @Test
    void differentForegroundTurnKeepsFixedSnapshotAndPolicyWithoutHumanWriteAuthority() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        importKnowledge(
                knowledge, records, "project", BestieKnowledgeService.Kind.MEMORY, "Original guidance.", policy);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var narrow = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("runtime", "1", List.of(destination), true, true, 500)));
        final var instruction =
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project");
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                Clock.fixed(now, ZoneOffset.UTC),
                () -> BestieKnowledgeService.Mode.REVIEW)) {
            final var retained = adapter.bind(pin, temporary, "session", "first", narrow, instruction);
            final var runtime = CanonicalKnowledgeAccess.Selection.canonicalRequired(retained);
            importKnowledge(
                    knowledge, records, "project", BestieKnowledgeService.Kind.MEMORY, "Later guidance.", policy);
            final var turn = runtime.turn("session", "second");
            final var derived = assertInstanceOf(
                    BestieKnowledgeAdapter.BoundAccess.class, turn.selection().access());
            assertSame(pin, derived.pin());
            assertEquals(temporary, derived.workdir());
            assertSame(narrow, derived.runtimePolicy());
            assertEquals("session", derived.session());
            assertEquals("second", derived.turn());
            assertEquals("second", derived.exposure().turn());
            assertEquals(
                    retained.exposure().catalogVersions(), derived.exposure().catalogVersions());
            assertTrue(derived.memory(false, temporary).contains("Original guidance."));
            assertFalse(derived.memory(false, temporary).contains("Later guidance."));
            assertThrows(IllegalArgumentException.class, () -> derived.memory(false, temporary.resolve("other")));
            assertEquals("proposed", derived.write(false, instruction.text(), temporary));
            final var proposed = knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(
                            BestieKnowledgeService.Kind.MEMORY, "project", instruction.text()));
            assertFalse(proposed.humanProtected());
            assertEquals(
                    List.of("session/second"), proposed.evidence().getFirst().independenceRoots());
            assertFalse(proposed.policy().permits(other, KnowledgePolicy.Use.REUSE, now));
            assertEquals(500, proposed.policy().retainUntil().toEpochMilli());
            // Returning to the original identity cannot restore a stripped instruction.
            assertEquals("proposed", derived.turn("session", "first").write(false, instruction.text(), temporary));
            assertFalse(knowledge.current().get(proposed.id()).humanProtected());
            assertThrows(IllegalArgumentException.class, () -> turn.check(runtime, "other-session"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> turn.check(CanonicalKnowledgeAccess.Selection.canonicalRequired(retained), "session"));
        }
    }

    @Test
    void foregroundTurnRejectsMissingOrMismatchedAuthority() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                Clock.fixed(now, ZoneOffset.UTC),
                () -> BestieKnowledgeService.Mode.OFF)) {
            final var retained = adapter.bind(pin, temporary, "session", "first", policy, null);
            final var runtime = CanonicalKnowledgeAccess.Selection.canonicalRequired(retained);
            assertThrows(IllegalArgumentException.class, () -> runtime.turn("other-session", "first"));
            assertThrows(IllegalArgumentException.class, () -> retained.turn(null, "first"));
            assertThrows(IllegalArgumentException.class, () -> retained.turn("session", null));
            assertThrows(IllegalArgumentException.class, () -> retained.turn("session", " "));
            assertThrows(NullPointerException.class, () -> runtime.turn(null, "first"));
            assertThrows(NullPointerException.class, () -> runtime.turn("session", null));
            assertThrows(IllegalArgumentException.class, () -> runtime.turn("session", ""));
            assertThrows(NullPointerException.class, () -> CanonicalKnowledgeAccess.Selection.canonicalRequired(null));
            assertThrows(IllegalArgumentException.class, () -> CanonicalKnowledgeAccess.capture(configuration));
            assertEquals(
                    "rejected: inferred learning is off",
                    runtime.turn("session", "first")
                            .selection()
                            .access()
                            .write(false, "No human directive.", temporary));
            assertTrue(knowledge.current().isEmpty());
        }
    }

    @Test
    void childrenDoNotInheritProtectedRememberAndCannotWidenTheRuntimeCeiling() throws Exception {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var narrow = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("parent", "1", List.of(destination), true, true, 500)));
        final var instruction =
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project");
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                        configuration,
                        knowledge,
                        records,
                        Clock.fixed(now, ZoneOffset.UTC),
                        () -> BestieKnowledgeService.Mode.OFF);
                final var executor = Executors.newSingleThreadExecutor()) {
            final var parent = adapter.bind(pin, temporary, "parent", "1", narrow, instruction);
            final var child = parent.child("child", "2", policy);
            final var nested = child.child("nested", "3", policy);
            assertEquals(
                    "rejected: inferred learning is off",
                    executor.submit(() -> child.write(false, instruction.text(), temporary))
                            .get());
            assertEquals(
                    "rejected: inferred learning is off",
                    executor.submit(() -> nested.write(false, instruction.text(), temporary))
                            .get());
            assertTrue(knowledge.current().isEmpty());
            assertEquals(pin, child.pin());
            assertEquals(temporary, nested.workdir());
            assertFalse(nested.producingPolicy().permits(other, KnowledgePolicy.Use.REUSE, now));
            assertEquals(500, nested.producingPolicy().retainUntil().toEpochMilli());
            assertEquals(
                    "saved",
                    executor.submit(() -> parent.write(false, instruction.text(), temporary))
                            .get());
        }
    }

    @Test
    void missingExplicitContextStillDeniesLegacyToolsAndInvalidBindingsFailBeforePromptConstruction() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        final var store = new MemoryStore(configuration);
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                Clock.fixed(now, ZoneOffset.UTC),
                () -> BestieKnowledgeService.Mode.REVIEW)) {
            adapter.bind(pin, temporary, "session", "turn", policy, null);
            assertThrows(IllegalArgumentException.class, store::readGlobal);
            assertThrows(IllegalArgumentException.class, () -> store.readProject(temporary));
            assertThrows(IllegalArgumentException.class, () -> store.canonicalWrite(false, "bypass", temporary));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> locator.instance().skillDirectories(configuration, temporary));
            assertThrows(IllegalArgumentException.class, adapter::exposure);
            assertThrows(IllegalArgumentException.class, () -> adapter.producingPolicy(policy));
            assertThrows(NullPointerException.class, () -> adapter.bind(null, temporary, "s", "t", policy, null));
            assertThrows(NullPointerException.class, () -> adapter.bind(pin, temporary, "s", "t", null, null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> adapter.bind(pin, Path.of("relative"), "s", "t", policy, null));
            assertThrows(IllegalArgumentException.class, () -> adapter.bind(pin, temporary, "", "t", policy, null));
            assertThrows(IllegalArgumentException.class, () -> adapter.bind(pin, temporary, "s", "", policy, null));
            final var denied = new KnowledgePolicy(
                    List.of(new KnowledgePolicy.Binding("denied", "1", List.of(other), true, true, 1000)));
            assertThrows(IllegalArgumentException.class, () -> adapter.bind(pin, temporary, "s", "t", denied, null));
            final var substituted = new BestieKnowledgeService.Pin(
                    pin.id(), pin.catalogRevision() + 1, pin.destination(), pin.project(), pin.documents());
            assertThrows(
                    IllegalArgumentException.class, () -> adapter.bind(substituted, temporary, "s", "t", policy, null));
        }
    }

    @Test
    void retainedPinStaysFixedAfterPublicationButForgetStillFencesIt() {
        final var records = new KnowledgeRecords(journal, mapper.instance());
        final var knowledge = new BestieKnowledgeService(records);
        final var original = importKnowledge(
                knowledge, records, "project", BestieKnowledgeService.Kind.MEMORY, "Prefer focused tests.", policy);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var configuration = mapper.instance().fromString(CodingAgentConfiguration.class, "{}");
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                Clock.fixed(now, ZoneOffset.UTC),
                () -> BestieKnowledgeService.Mode.REVIEW)) {
            final var retained = adapter.bind(pin, temporary, "s", "t", policy, null);
            importKnowledge(
                    knowledge,
                    records,
                    "project",
                    BestieKnowledgeService.Kind.MEMORY,
                    "Prefer smaller changes.",
                    policy);
            assertFalse(retained.memory(false, temporary).contains("smaller"));
            assertEquals(pin, retained.pin());
            knowledge.forget("forget", records.revision(), original);
            assertThrows(BestieJournal.JournalException.class, () -> retained.memory(false, temporary));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> retained.write(false, "Prefer small tests.", temporary));
        }
    }

    private String importKnowledge(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final String project,
            final BestieKnowledgeService.Kind kind,
            final String body,
            final KnowledgePolicy inputPolicy) {
        return knowledge
                .importMarkdown(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        new BestieKnowledgeService.TrustedImport(
                                "human", "selected-markdown", kind, project, body, "Read the neighboring tests."),
                        inputPolicy,
                        destination,
                        now)
                .itemId();
    }

    private void rendezvous(final CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (final Exception error) {
            throw new IllegalStateException(error);
        }
    }

    @Test
    void committedCatalogSurvivesRestartAndExactRetriesUseJournalReceipts() {
        seed();
        final var proposed = item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE);
        final var receipt = catalog.put("admit", 2, "item1", proposed, destination, now);
        assertEquals(receipt, catalog.put("admit", 2, "item1", proposed, destination, now));
        assertEquals(receipt.sequence(), journal.snapshot().revision());
        assertTrue(catalog.eligible("item1", destination, now));
        final var restarted = new KnowledgeCatalog(new BestieJournal(temporary.resolve("journal")), mapper.instance());
        assertEquals(catalog.get("item1"), restarted.get("item1"));
        assertTrue(restarted.eligible("item1", destination, now));
        assertEquals(receipt.sequence(), restarted.get("item1").orElseThrow().revision());
        assertFalse(restarted.eligible("absent", destination, now));
        assertFalse(restarted.eligible("item1", destination, Instant.ofEpochMilli(1000)));
        assertThrows(IllegalArgumentException.class, () -> restarted.get("../invalid"));
    }

    @Test
    void staleKnowledgeRequiresNewCommittedIndependentSupportNotCachedOrRewrappedEvidence() {
        seed();
        final var active = item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE);
        catalog.put("admit", 2, "item1", active, destination, now);
        final var stale = item(active.supportTransactions(), KnowledgeCatalog.State.STALE);
        catalog.put("invalidate", journal.snapshot().revision(), "item1", stale, destination, now);
        assertFalse(catalog.eligible("item1", destination, now));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put("restoreOld", journal.snapshot().revision(), "item1", active, destination, now));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "restoreMissing",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "notCommitted"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));

        catalog.commitSupport(
                "rewrapped",
                journal.snapshot().revision(),
                "e1copy",
                evidence("obs1", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "restoreReplay",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "rewrapped"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        catalog.commitSupport(
                "renamed",
                journal.snapshot().revision(),
                "renamed",
                evidence("renamed", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "restoreRenamed",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "renamed"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        catalog.commitSupport(
                "model",
                journal.snapshot().revision(),
                "model",
                evidence("model", List.of("modelRoot"), EvidenceRubric.Kind.MODEL_CLAIM, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "restoreModel",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "model"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        catalog.commitSupport(
                "fresh",
                journal.snapshot().revision(),
                "fresh",
                evidence("obs3", List.of("root3"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        final var restored = item(List.of("support1", "support2", "fresh"), KnowledgeCatalog.State.ACTIVE);
        final var revision = journal.snapshot().revision();
        final var receipt = catalog.put("restore", revision, "item1", restored, destination, now);
        assertEquals(receipt, catalog.put("restore", revision, "item1", restored, destination, now));
        assertTrue(catalog.eligible("item1", destination, now));
    }

    @Test
    void supportCommittedBeforeInvalidationIsNotNewEvenIfNotPreviouslySelected() {
        seed();
        catalog.commitSupport(
                "early",
                2,
                "early",
                evidence("early", List.of("root3"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        catalog.put(
                "admit",
                3,
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                destination,
                now);
        catalog.put(
                "invalidate",
                journal.snapshot().revision(),
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.STALE),
                destination,
                now);
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "restore",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "early"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        assertEquals(
                KnowledgeCatalog.State.STALE,
                catalog.get("item1").orElseThrow().item().state());
    }

    @Test
    void allSourcePolicyRestrictionsBindStoredItemEvenWhenProposedPolicyIsBroader() {
        final var restricted = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("restricted", "2", List.of(destination), true, true, 500)));
        catalog.commitSupport(
                "support1",
                0,
                "e1",
                evidence("obs1", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, restricted));
        catalog.commitSupport(
                "support2",
                1,
                "e2",
                evidence("obs2", List.of("root2"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        catalog.put(
                "admit",
                2,
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                destination,
                now);
        final var stored = catalog.get("item1").orElseThrow().item();
        assertEquals(Instant.ofEpochMilli(500), stored.policy().retainUntil());
        assertTrue(catalog.eligible("item1", destination, now));
        assertFalse(catalog.eligible("item1", other, now));
        assertFalse(catalog.eligible("item1", destination, Instant.ofEpochMilli(500)));
        final var stale = new KnowledgeCatalog.Item(
                1,
                claim,
                "personal",
                EvidenceRubric.Risk.LOW,
                stored.policy(),
                stored.supportTransactions(),
                KnowledgeCatalog.State.STALE);
        catalog.put(
                "invalidate", journal.snapshot().revision(), "item1", stale, destination, Instant.ofEpochMilli(700));
        catalog.commitSupport(
                "fresh",
                journal.snapshot().revision(),
                "fresh",
                evidence("obs3", List.of("root3"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "widen",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "support2", "fresh"), KnowledgeCatalog.State.ACTIVE),
                        other,
                        now));
    }

    @Test
    void taskExceptionEvidenceCannotEnterReusableCatalog() {
        final var exception = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("exception", "1", List.of(destination), true, false, 1000)));
        catalog.commitSupport(
                "support1",
                0,
                "e1",
                evidence("obs1", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, exception));
        catalog.commitSupport(
                "support2",
                1,
                "e2",
                evidence("obs2", List.of("root2"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "admit",
                        2,
                        "item1",
                        item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        assertTrue(catalog.get("item1").isEmpty());
    }

    @Test
    void supportIsBoundToClaimScopeAndRiskAndCannotBeDroppedOrSilentlyOverwritten() {
        seed();
        final var active = item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE);
        for (final var mismatch : List.of(
                new KnowledgeCatalog.Item(
                        1,
                        "different claim",
                        "personal",
                        EvidenceRubric.Risk.LOW,
                        policy,
                        active.supportTransactions(),
                        KnowledgeCatalog.State.ACTIVE),
                new KnowledgeCatalog.Item(
                        1,
                        claim,
                        "other-scope",
                        EvidenceRubric.Risk.LOW,
                        policy,
                        active.supportTransactions(),
                        KnowledgeCatalog.State.ACTIVE))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> catalog.put("mismatch", 2, "item1", mismatch, destination, now));
        }
        catalog.put("admit", 2, "item1", active, destination, now);
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put("overwrite", journal.snapshot().revision(), "item1", active, destination, now));
        catalog.put(
                "invalidate",
                journal.snapshot().revision(),
                "item1",
                item(active.supportTransactions(), KnowledgeCatalog.State.STALE),
                destination,
                now);
        catalog.commitSupport(
                "fresh",
                journal.snapshot().revision(),
                "fresh",
                evidence("obs3", List.of("root3"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "drop",
                        journal.snapshot().revision(),
                        "item1",
                        item(List.of("support1", "fresh"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "changeRisk",
                        journal.snapshot().revision(),
                        "item1",
                        new KnowledgeCatalog.Item(
                                1,
                                claim,
                                "personal",
                                EvidenceRubric.Risk.ELEVATED,
                                policy,
                                List.of("support1", "support2", "fresh"),
                                KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
    }

    @Test
    void contradictionsSensitiveRiskAndCorrelatedSourcesNeverAutoActivate() {
        seed();
        final var contradiction = new EvidenceRubric.Evidence(
                "contradiction",
                KnowledgeCatalog.claimDigest(claim),
                "personal",
                List.of("root3"),
                EvidenceRubric.Kind.USER_STATEMENT,
                EvidenceRubric.Polarity.CONTRADICTS,
                1,
                policy);
        catalog.commitSupport("contradiction", 2, "e3", contradiction);
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "contradicted",
                        3,
                        "item1",
                        item(List.of("support1", "support2", "contradiction"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog.put(
                        "sensitive",
                        3,
                        "item1",
                        new KnowledgeCatalog.Item(
                                1,
                                claim,
                                "personal",
                                EvidenceRubric.Risk.SENSITIVE,
                                policy,
                                List.of("support1", "support2"),
                                KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        catalog.commitSupport(
                "correlated",
                3,
                "e4",
                evidence("correlated", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        // Correlated receipts cannot amplify independence; they are not a publication vote threshold.
        assertEquals(
                1,
                new EvidenceRubric()
                        .assess(
                                EvidenceRubric.Risk.LOW,
                                List.of(
                                        evidence(
                                                "a",
                                                List.of("root1"),
                                                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                                                policy),
                                        evidence(
                                                "b",
                                                List.of("root1"),
                                                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                                                policy)),
                                now)
                        .independentSupport());
        assertEquals(4, journal.snapshot().revision());
    }

    @Test
    void novelLowRiskSourceGuidanceCanBeActiveWithoutClaimingVerification() {
        catalog.commitSupport(
                "unverifiedSupport",
                0,
                "e1",
                evidence("sourceObservation", List.of("sourceRoot"), EvidenceRubric.Kind.SOURCE_OBSERVATION, policy));
        catalog.put(
                "publishUnverified",
                1,
                "novel",
                item(List.of("unverifiedSupport"), KnowledgeCatalog.State.ACTIVE),
                destination,
                now);
        assertTrue(catalog.eligible("novel", destination, now));
        final var qualification = catalog.qualification("novel", now).orElseThrow();
        assertEquals(EvidenceRubric.Decision.UNVERIFIED, qualification.decision());
        assertEquals(0, qualification.independentSupport());
    }

    @Test
    void purgeOfSupportRevokesEligibilityAndPurgeOfLatestItemNeverResurrectsOlderVersion() {
        seed();
        catalog.put(
                "admit",
                2,
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                destination,
                now);
        final var latest = catalog.put(
                "invalidate",
                journal.snapshot().revision(),
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.STALE),
                destination,
                now);
        journal.purge("purgeItem", journal.snapshot().revision(), Set.copyOf(latest.digests()));
        assertThrows(BestieJournal.JournalException.class, () -> catalog.get("item1"));
        assertThrows(BestieJournal.JournalException.class, () -> catalog.eligible("item1", destination, now));
        final var support = journal.snapshot().entries().getFirst();
        journal.purge("purgeSupport", journal.snapshot().revision(), Set.copyOf(support.digests()));
        assertThrows(
                BestieJournal.JournalException.class,
                () -> catalog.put(
                        "newItem",
                        journal.snapshot().revision(),
                        "item2",
                        item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
    }

    @Test
    void activeEligibilityFailsClosedAfterSupportRevocationAcrossRestart() {
        seed();
        catalog.put(
                "admit",
                2,
                "item1",
                item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                destination,
                now);
        journal.purge(
                "forget",
                journal.snapshot().revision(),
                Set.copyOf(journal.snapshot().entries().getFirst().digests()));
        final var restarted = new KnowledgeCatalog(new BestieJournal(temporary.resolve("journal")), mapper.instance());
        final var failure =
                assertThrows(BestieJournal.JournalException.class, () -> restarted.eligible("item1", destination, now));
        assertEquals("revoked", failure.code());
    }

    @Test
    void revisionConflictsCannotCommitAndRecordBoundsAreEnforced() {
        seed();
        assertThrows(
                IllegalStateException.class,
                () -> catalog.put(
                        "stale",
                        1,
                        "item1",
                        item(List.of("support1", "support2"), KnowledgeCatalog.State.ACTIVE),
                        destination,
                        now));
        assertEquals(2, journal.snapshot().revision());
        assertTrue(catalog.get("item1").isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgeCatalog.Item(
                        2,
                        claim,
                        "personal",
                        EvidenceRubric.Risk.LOW,
                        policy,
                        List.of("support1"),
                        KnowledgeCatalog.State.ACTIVE));
        assertThrows(
                IllegalArgumentException.class,
                () -> item(List.of("support1", "support1"), KnowledgeCatalog.State.ACTIVE));
        assertThrows(
                IllegalArgumentException.class,
                () -> new KnowledgeCatalog.Item(
                        1,
                        "x".repeat(16385),
                        "personal",
                        EvidenceRubric.Risk.LOW,
                        policy,
                        List.of("support1"),
                        KnowledgeCatalog.State.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> item(List.of("../bad"), KnowledgeCatalog.State.ACTIVE));
    }

    @Test
    void assessmentManifestsRoundTripWithGeneratedCodecsWithoutModelOrPromptIdentity() {
        final var context =
                new IncrementalAssessment.Context("personal", "k1", "rubric1", "authorization1", policy, destination);
        final var key = new IncrementalAssessment.Key(
                new IncrementalAssessment.Source("session1", "v1", "a".repeat(64)), context);
        final var manifest = new IncrementalAssessment.Manifest(
                List.of(new IncrementalAssessment.Receipt(key, IncrementalAssessment.Outcome.NO_KNOWLEDGE, 1, 500)));
        final var json = mapper.instance().toString(manifest);
        assertEquals(manifest, mapper.instance().fromString(IncrementalAssessment.Manifest.class, json));
        assertFalse(json.contains("prompt"));
        assertFalse(json.contains("model"));
    }

    private void seed() {
        catalog.commitSupport(
                "support1",
                0,
                "e1",
                evidence("obs1", List.of("root1"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
        catalog.commitSupport(
                "support2",
                1,
                "e2",
                evidence("obs2", List.of("root2"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, policy));
    }

    private KnowledgeCatalog.Item item(final List<String> supports, final KnowledgeCatalog.State state) {
        return new KnowledgeCatalog.Item(1, claim, "personal", EvidenceRubric.Risk.LOW, policy, supports, state);
    }

    private EvidenceRubric.Evidence evidence(
            final String id,
            final List<String> roots,
            final EvidenceRubric.Kind kind,
            final KnowledgePolicy sourcePolicy) {
        return new EvidenceRubric.Evidence(
                id,
                KnowledgeCatalog.claimDigest(claim),
                "personal",
                roots,
                kind,
                EvidenceRubric.Polarity.SUPPORTS,
                1,
                sourcePolicy);
    }

    private static boolean matches(final Type type, final Class<?> expected) {
        return expected.isAssignableFrom(
                type instanceof ParameterizedType parameterized
                        ? (Class<?>) parameterized.getRawType()
                        : (Class<?>) type);
    }
}
