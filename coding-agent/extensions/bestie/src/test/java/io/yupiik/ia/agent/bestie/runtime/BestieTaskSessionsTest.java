/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport.MutableClock;
import io.yupiik.ia.agent.bestie.service.BestieTaskSessionRetention;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskSessionsTest {
    @TempDir
    Path temporary;

    @Test
    void exactRoutedChildSpellingDoesNotGrantRouteOrVariantOverrides() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var task = session;
            final var child = task.child("runtime-child", "turn");
            for (final var selected :
                    List.of(new ChatSettings("p", "m", null, null), new ChatSettings("p", "$p/m", null, null))) {
                assertDoesNotThrow(() -> task.checkRoute(selected));
                assertDoesNotThrow(() -> child.checkRoute(selected));
            }
            for (final var selected : List.of(
                    new ChatSettings("other", "$p/m", null, null),
                    new ChatSettings("p", "$other/m", null, null),
                    new ChatSettings("p", "$p/other", null, null),
                    new ChatSettings("p", "other", null, null),
                    new ChatSettings("p", "$p/m", "variant", null))) {
                assertThrows(IllegalArgumentException.class, () -> task.checkRoute(selected));
                assertThrows(IllegalArgumentException.class, () -> child.checkRoute(selected));
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Explicit closure is the lifecycle event asserted before the outer cleanup.
    void freshInvocationsRegisterBeforeAppendAndClosedProofAllowsControlledRedaction() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var registration = fixture.sources.get(session.sourceId());
            assertEquals(LearningSources.Purpose.TASK, registration.purpose());
            assertEquals("tasks", registration.rootId());
            assertFalse(registration.historical());
            assertFalse(registration.inherited().independentWitness());
            assertEquals(session.id(), registration.inherited().session());
            final var title = "PR status - " + fixture.spec.admittedAt().substring(0, 10);
            assertEquals(title, fixture.store.title(session.id()));
            assertTrue(Files.size(fixture.store.path(session.id())) == 0);
            assertTrue(fixture.records
                    .latest("task-transcript-owner", session.id(), BestieTaskTranscriptPurge.Ownership.class)
                    .isPresent());
            final var locator = fixture.locator(session);
            assertThrows(IllegalStateException.class, () -> fixture.purge.requireClosed(locator, List.of(locator)));
            final var selected = session;
            assertSame(session, selected.turn(session.id(), "invocation"));
            assertThrows(IllegalArgumentException.class, () -> selected.turn(session.id(), "other"));
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "private task evidence"));
            final var digest = LearningSources.recordDigest("user", "private task evidence");
            final var current = fixture.sources.get(session.sourceId());
            assertTrue(current.boundaries().containsKey(digest));
            assertEquals(
                    "private task evidence",
                    fixture.store.load(session.id()).getFirst().content());
            assertEquals(title, fixture.store.summary(session.id()));
            assertTrue(current.policy().bindings().stream()
                    .anyMatch(binding ->
                            binding.policyId().equals(LearningSources.SOURCE_BINDING_PREFIX + session.sourceId())));
            session.close();
            final var proof = fixture.purge.requireClosed(locator, List.of(locator));
            final var backup = fixture.store.path(session.id()).resolveSibling(session.id() + ".jsonl.bak");
            Files.copy(fixture.store.path(session.id()), backup);
            try (final var ignored = fixture.gate.exclusive()) {
                fixture.store.redactClosedSession(session.id(), proof.directoryKey(), Set.of(digest));
            }
            assertTrue(fixture.store.load(session.id()).isEmpty());
            assertEquals("", Files.readString(backup));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.evidenceAppender(session.id()).accept(fixture.entry("assistant", "late")));
            fixture.clock.set(fixture.clock.millis() + Duration.ofDays(1).toMillis());
            try (final var second = fixture.open()) {
                assertNotEquals(session.id(), second.id());
                assertNotEquals(session.sourceId(), second.sourceId());
                assertEquals(title, fixture.store.title(second.id()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "disable", "revoke", "delete", "replace", "fence"})
    @SuppressWarnings("try") // The exclusion lease intentionally fences the publish operation by lifetime.
    void revokedOrChangedAuthorityNeverAppendsOrResurrects(final String mutation) throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var path = fixture.store.path(session.id());
            switch (mutation) {
                case "cancel" -> fixture.active.set(false);
                case "disable" -> fixture.enabled.set(false);
                case "revoke" ->
                    fixture.sources.eligibility(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            session.sourceId(),
                            false,
                            "revoked",
                            fixture.policy);
                case "delete" -> Files.delete(path);
                case "replace" -> {
                    Files.move(path, path.resolveSibling("original"));
                    Files.writeString(path, "");
                }
                case "fence" -> {
                    try (final var ignored = fixture.gate.exclusive()) {
                        fixture.gate.publish("generation", true, "request", false);
                    }
                }
                default -> throw new IllegalArgumentException(mutation);
            }
            assertThrows(
                    RuntimeException.class,
                    () -> session.evidenceAppender(session.id()).accept(fixture.entry("user", "not visible")));
            if (Files.exists(path)) {
                assertEquals("", Files.readString(path));
            }
            assertFalse(fixture.sources
                    .get(session.sourceId())
                    .boundaries()
                    .containsKey(LearningSources.recordDigest("user", "not visible")));
        }
    }

    @Test
    @SuppressWarnings("try") // Verify privacy cleanup after explicit closure while retaining fixture access.
    void disabledSetupKeepsPrivacyTraceWithoutLearningEligibilityOrImplicitHistoricalImport() throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.enabled.set(false);
            try (final var session = fixture.open()) {
                assertNotNull(session.sourceId());
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                session.evidenceAppender(session.id()).accept(fixture.entry("assistant", "ordinary task result"));
                assertEquals(
                        "ordinary task result",
                        fixture.store.load(session.id()).getFirst().content());
                fixture.enabled.set(true);
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                assertEquals(1, fixture.sources.all().size());
                assertEquals(
                        1, fixture.sources.get(session.sourceId()).boundaries().size());
                session.close();
                final var locator = fixture.locator(session);
                final var proof = fixture.purge.requireClosed(locator, List.of(locator));
                try (final var ignored = fixture.gate.exclusive()) {
                    fixture.store.redactClosedSession(
                            session.id(),
                            proof.directoryKey(),
                            Set.of(LearningSources.recordDigest("assistant", "ordinary task result")));
                }
                assertTrue(fixture.store.load(session.id()).isEmpty());
            }
        }
    }

    @Test
    void unknownMetadataAndForeignIdentityRemainFailClosed() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            assertThrows(IllegalArgumentException.class, () -> session.evidenceAppender("foreign"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.checkRoute(new ChatSettings("other", "m", null, null)));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.evidenceAppender(session.id())
                            .accept(SessionEntry.of(
                                    1,
                                    "assistant",
                                    "untrusted",
                                    null,
                                    null,
                                    null,
                                    Map.of("lineage", "model-authored"))));
            assertTrue(fixture.store.load(session.id()).isEmpty());
            assertTrue(fixture.sources.get(session.sourceId()).boundaries().isEmpty());
        }
    }

    @Test
    @SuppressWarnings("try") // Inspect the persisted closure receipt before fixture cleanup.
    void purgeRefusesImportedAliasesAndMissingOrMismatchedClosure() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var locator = fixture.locator(session);
            session.close();
            final var imported = new BestieOwnedSessionPurge.Locator(
                    "import",
                    locator.rootDigest(),
                    locator.session(),
                    "import-digest",
                    List.of(),
                    true,
                    LearningSources.Purpose.HISTORICAL);
            assertThrows(
                    IllegalStateException.class,
                    () -> fixture.purge.requireClosed(locator, List.of(locator, imported)));
            final var proof = fixture.records
                    .latest("task-transcript-owner", session.id(), BestieTaskTranscriptPurge.Ownership.class)
                    .orElseThrow();
            fixture.records.commit(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    "task-transcript-closed",
                    session.id(),
                    new BestieTaskTranscriptPurge.Ownership(
                            proof.rootDigest(), proof.sourceId(), "different", proof.invocation(), proof.fileKey()));
            assertThrows(IllegalStateException.class, () -> fixture.purge.requireClosed(locator, List.of(locator)));
        }
    }

    @Test
    void setupPolicyCannotBroadenWithinTheSameAuthorizationRevision() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var binding = fixture.policy.bindings().getFirst();
            fixture.setupPolicy.set(new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    binding.policyId(), binding.revision(), binding.destinations(), true, true, Long.MAX_VALUE))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.evidenceAppender(session.id()).accept(fixture.entry("user", "must not append")));
            assertTrue(fixture.store.load(session.id()).isEmpty());
            assertTrue(fixture.sources.get(session.sourceId()).boundaries().isEmpty());
        }
    }

    @Test
    @SuppressWarnings("try") // Exercise pending closure followed by a deliberate retry after actual drainage.
    void closureRemainsPendingUntilTheLiveTurnActuallyDrains() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            final var locator = fixture.locator(session);
            final var lease = session.toolResources().enter();
            try {
                assertThrows(IllegalArgumentException.class, session::close);
                assertThrows(IllegalStateException.class, () -> fixture.purge.requireClosed(locator, List.of(locator)));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> session.evidenceAppender(session.id()).accept(fixture.entry("user", "late")));
            } finally {
                lease.close();
            }
            session.close();
            assertNotNull(fixture.purge.requireClosed(locator, List.of(locator)));
        }
    }

    @Test
    void failedResourceReceiptNeverPublishesClosedOwnership() throws Exception {
        try (final var fixture = new Fixture()) {
            final var session = fixture.open();
            final var locator = fixture.locator(session);
            session.toolResources().own(new TurnToolResources.Resource() {
                @Override
                public boolean terminated() {
                    return false;
                }

                @Override
                public void close() {
                    throw new IllegalStateException("No positive drain receipt");
                }
            });
            assertThrows(IllegalArgumentException.class, session::close);
            assertThrows(IllegalStateException.class, () -> fixture.purge.requireClosed(locator, List.of(locator)));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.evidenceAppender(session.id()).accept(fixture.entry("user", "late")));
            assertTrue(fixture.records
                    .latest("task-transcript-closed", session.id(), BestieTaskTranscriptPurge.Ownership.class)
                    .isEmpty());
        }
    }

    @Test
    @SuppressWarnings("try") // Actual descriptor and resource closure are the behavior under test.
    void taskChildrenRetainRootPinsAndPurgeOnlyAfterActualRootDrain() throws Exception {
        try (final var fixture = new Fixture();
                final var root = fixture.open()) {
            final var pin = root.access().pin();
            final var policy = root.access().runtimePolicy();
            final var settings = new ChatSettings("p", "m", null, null);
            final var child = root.child("runtime-child", "child-turn");
            assertSame(fixture.gate, ((ServiceAdmissionGate.Bound) child).serviceGate());
            child.checkRoute(settings);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> child.checkRoute(new ChatSettings("p", "different", null, null)));
            try (final var first = fixture.children.open(
                    new SubagentSessionHook.Origin(
                            root.id(), "runtime-child", "child-turn", temporary.toRealPath(), settings, null),
                    child)) {
                first.append(fixture.entry("user", "child evidence"));
                final var grandchild = child.child("runtime-grandchild", "grandchild-turn");
                assertThrows(
                        IllegalArgumentException.class,
                        () -> fixture.children.open(
                                new SubagentSessionHook.Origin(
                                        root.id(),
                                        "runtime-grandchild",
                                        "grandchild-turn",
                                        temporary.toRealPath(),
                                        settings,
                                        null),
                                grandchild));
                try (final var second = fixture.children.open(
                        new SubagentSessionHook.Origin(
                                "runtime-child",
                                "runtime-grandchild",
                                "grandchild-turn",
                                temporary.toRealPath(),
                                settings,
                                null),
                        grandchild)) {
                    second.append(fixture.entry("assistant", "grandchild evidence"));
                    final var children = fixture.sources.all().stream()
                            .filter(source -> source.purpose() == LearningSources.Purpose.SUBAGENT)
                            .toList();
                    assertEquals(2, children.size());
                    for (final var source : children) {
                        assertTrue(source.eligible());
                        assertFalse(source.historical());
                        assertEquals("tasks", source.rootId());
                        assertFalse(source.inherited().independentWitness());
                        assertTrue(source.policy().bindings().containsAll(policy.bindings()));
                        assertTrue(
                                source.inherited().inheritedReferences().contains(root.sourceId() + "/" + root.id()));
                        final var owner = fixture.records
                                .latest(
                                        "child-transcript-owner",
                                        source.session(),
                                        BestieOwnedSessionPurge.ChildOwnership.class)
                                .orElseThrow();
                        assertEquals(root.id(), owner.foreground());
                        assertEquals(0, owner.generation());
                    }
                    assertSame(pin, root.access().pin());
                    assertEquals(policy, root.access().runtimePolicy());
                    assertSame(root, root.turn(root.id(), "invocation"));
                    assertEquals("runtime-child", child.access().session());
                    assertTrue(child.access()
                            .write(false, "remember this", temporary.toRealPath())
                            .startsWith("rejected:"));
                    second.close();
                    first.close();
                    final var owned =
                            BestieOwnedSessionPurge.forFileStore(fixture.records, fixture.gate, fixture.store);
                    owned.prepare("task-children", false, fixture.records.revision());
                    final var digests = fixture.records.entries("learning-source").stream()
                            .flatMap(entry -> entry.digests().stream())
                            .collect(Collectors.toSet());
                    fixture.records.purge(KnowledgeRecords.transaction(), fixture.records.revision(), digests);
                    assertThrows(BestieOwnedSessionPurge.Pending.class, () -> owned.requireComplete("task-children"));
                    final var lease = root.toolResources().enter();
                    assertThrows(IllegalArgumentException.class, root::close);
                    assertThrows(BestieOwnedSessionPurge.Pending.class, () -> owned.requireComplete("task-children"));
                    lease.close();
                    root.close();
                    // Restarted participant must use reference-only locators after source blobs are gone.
                    BestieOwnedSessionPurge.forFileStore(fixture.records, fixture.gate, fixture.store)
                            .requireComplete("task-children");
                    for (final var source : children) {
                        assertTrue(fixture.store.load(source.session()).isEmpty());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "disable", "source-revoke", "setup-change", "delete", "replace", "gate"})
    @SuppressWarnings("try")
    void taskDescendantsCannotOutliveRevokedSourceAuthority(final String mutation) throws Exception {
        try (final var fixture = new Fixture();
                final var root = fixture.open()) {
            final var child = root.child("runtime-child", "turn");
            try (final var history = fixture.children.open(
                    new SubagentSessionHook.Origin(
                            root.id(),
                            "runtime-child",
                            "turn",
                            temporary.toRealPath(),
                            new ChatSettings("p", "m", null, null),
                            null),
                    child)) {
                final var grandchild = child.child("grandchild", "turn");
                switch (mutation) {
                    case "cancel" -> fixture.active.set(false);
                    case "disable" -> fixture.enabled.set(false);
                    case "source-revoke" ->
                        fixture.sources.eligibility(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                root.sourceId(),
                                false,
                                "revoked",
                                fixture.policy);
                    case "setup-change" ->
                        fixture.setupPolicy.set(new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                "owner",
                                "2",
                                fixture.policy.bindings().getFirst().destinations(),
                                true,
                                true,
                                Long.MAX_VALUE))));
                    case "delete" -> Files.delete(fixture.store.path(root.id()));
                    case "replace" -> {
                        Files.move(fixture.store.path(root.id()), temporary.resolve("original-root"));
                        Files.writeString(fixture.store.path(root.id()), "");
                    }
                    case "gate" -> {
                        try (final var ignored = fixture.gate.exclusive()) {
                            fixture.gate.publish("generation", true, "privacy", false);
                        }
                    }
                    default -> throw new IllegalArgumentException(mutation);
                }
                assertThrows(RuntimeException.class, child::checkActive);
                assertThrows(RuntimeException.class, grandchild::checkActive);
                assertThrows(RuntimeException.class, () -> history.append(fixture.entry("user", "denied")));
                assertThrows(RuntimeException.class, () -> child.child("late", "turn"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"import-child", "import-root", "missing-root-locator", "unclosed-child", "missing-resource"})
    @SuppressWarnings("try")
    void taskChildPurgeNeverInfersMissingRootOrImportedOwnership(final String mutation) throws Exception {
        try (final var fixture = new Fixture();
                final var root = fixture.open()) {
            final var terminated = new AtomicBoolean(false);
            final var child = root.child("runtime-child", "turn");
            try (final var history = fixture.children.open(
                    new SubagentSessionHook.Origin(
                            root.id(),
                            "runtime-child",
                            "turn",
                            temporary.toRealPath(),
                            new ChatSettings("p", "m", null, null),
                            null),
                    child)) {
                history.append(fixture.entry("user", "private child"));
                final var source = fixture.sources.all().stream()
                        .filter(value -> value.purpose() == LearningSources.Purpose.SUBAGENT)
                        .findFirst()
                        .orElseThrow();
                if (mutation.startsWith("import-")) {
                    fixture.sources.importHistorical(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            new LearningSources.Setup("import", "1", fixture.policy, true, true),
                            fixture.store.dir(),
                            "import-child".equals(mutation) ? source.session() : root.id(),
                            temporary.toRealPath().toString());
                }
                if (!"unclosed-child".equals(mutation)) {
                    history.close();
                }
                if ("missing-resource".equals(mutation)) {
                    root.toolResources().own(new TurnToolResources.Resource() {
                        @Override
                        public boolean terminated() {
                            return terminated.get();
                        }

                        @Override
                        public void close() {
                            // There is deliberately no positive resource termination receipt.
                        }
                    });
                    assertThrows(IllegalArgumentException.class, root::close);
                } else {
                    root.close();
                }
                if ("missing-root-locator".equals(mutation)) {
                    final var rootDigests = fixture.records.entries("learning-source").stream()
                            .filter(entry -> fixture.records
                                    .read(entry, LearningSources.Registration.class)
                                    .session()
                                    .equals(root.id()))
                            .flatMap(entry -> entry.digests().stream())
                            .collect(Collectors.toSet());
                    fixture.records.purge(KnowledgeRecords.transaction(), fixture.records.revision(), rootDigests);
                }
                final var owned = BestieOwnedSessionPurge.forFileStore(fixture.records, fixture.gate, fixture.store);
                owned.prepare("negative", "missing-root-locator".equals(mutation), fixture.records.revision());
                final var digests = fixture.records.entries("learning-source").stream()
                        .filter(fixture.records::available)
                        .flatMap(entry -> entry.digests().stream())
                        .collect(Collectors.toSet());
                if (!digests.isEmpty()) {
                    fixture.records.purge(KnowledgeRecords.transaction(), fixture.records.revision(), digests);
                }
                assertThrows(BestieOwnedSessionPurge.Pending.class, () -> owned.requireComplete("negative"));
                assertEquals(
                        "private child",
                        fixture.store.load(source.session()).getFirst().content());
                terminated.set(true);
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void routineExpiryRewritesJsonlGzipBackupAndTmpWithoutLearningOrDeletingKnowledge() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "expired private text"));
            final var timing = fixture.records
                    .latest("task-transcript-time", session.id(), BestieTaskSessionTiming.class)
                    .orElseThrow();
            assertEquals(fixture.clock.instant().toString(), timing.lastAppendAt());
            assertNull(timing.closedAt());
            // Real activity/closure does not refresh the creation deadline; provider at=1 is irrelevant.
            fixture.clock.set(Duration.ofDays(6).toMillis());
            session.evidenceAppender(session.id()).accept(fixture.entry("assistant", "late private text"));
            session.close();
            final var path = fixture.store.path(session.id());
            final var backup = path.resolveSibling(session.id() + ".jsonl.bak");
            final var tmp = path.resolveSibling(session.id() + ".jsonl.tmp-42");
            Files.copy(path, backup);
            Files.copy(path, tmp);
            final var gzip = path.resolveSibling(session.id() + ".jsonl.gz");
            try (final var out = new GZIPOutputStream(Files.newOutputStream(gzip))) {
                out.write(Files.readAllBytes(path));
            }
            final var safety = fixture.records.commit(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    "effect-receipt",
                    "safety",
                    Map.of("state", "protected"));
            final var selected = fixture.records.commitDependent(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    "selected-knowledge",
                    "knowledge",
                    Map.of("fact", "selected durable fact"),
                    Set.of(fixture.records
                            .entries("learning-source")
                            .getLast()
                            .digests()
                            .getFirst()));
            fixture.clock.set(1000 + Duration.ofDays(7).toMillis() - 1);
            assertEquals(
                    0,
                    fixture.retention().maintain(RetentionRules.defaults(), 250).redacted());
            assertFalse(Files.readString(path).isBlank());
            fixture.clock.set(1000 + Duration.ofDays(7).toMillis());
            assertEquals(
                    1,
                    fixture.retention().maintain(RetentionRules.defaults(), 250).redacted());
            for (final var copy : List.of(path, backup, tmp)) {
                assertEquals("", Files.readString(copy));
            }
            try (final var input = new GZIPInputStream(Files.newInputStream(gzip))) {
                assertEquals(0, input.readAllBytes().length);
            }
            assertTrue(fixture.records.available(safety));
            assertTrue(fixture.records.available(selected));
            assertTrue(fixture.sources.expired(session.sourceId()));
            assertFalse(fixture.sources.get(session.sourceId()).eligible());
            fixture.clock.set(0);
            assertEquals(
                    1,
                    fixture.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .redacted());
            assertTrue(fixture.sources
                    .discover(fixture.clock.instant(), Duration.ZERO)
                    .snapshots()
                    .isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.sources.currentSnapshot(session.sourceId(), fixture.clock.instant(), Duration.ZERO));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.sources.eligibility(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            session.sourceId(),
                            true,
                            "again",
                            fixture.policy));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.sources.importHistorical(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            new LearningSources.Setup("another", "1", fixture.policy, true, true),
                            fixture.store.dir(),
                            session.id(),
                            fixture.spec.task().project()));
            // No chat client, learner, provider or qualification is constructed anywhere in this fixture.
        }
    }

    @Test
    @SuppressWarnings("try")
    void loweredDeadlineSurvivesRestartRaisedCapAndInterruptedRewrite() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "private"));
            session.close();
            assertEquals(
                    0,
                    fixture.retention()
                            .maintain(new RetentionRules(Duration.ofDays(1)), 250)
                            .redacted());
            fixture.clock.set(1000 + Duration.ofDays(1).toMillis());
            final var path = fixture.store.path(session.id());
            final var backup = path.resolveSibling(session.id() + ".jsonl.bak");
            Files.writeString(backup, "incomplete");
            assertEquals(
                    1,
                    fixture.retention().maintain(RetentionRules.defaults(), 250).held());
            assertEquals("private", fixture.store.load(session.id()).getFirst().content());
            assertTrue(fixture.sources.expired(session.sourceId()));
            // Simulate partial multi-copy progress and discardable crash staging, then reopen
            // journal/store.
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(path, "");
            Files.writeString(
                    path.resolveSibling(session.id() + ".jsonl.redact-00000000-0000-0000-0000-000000000000"), "{");
            fixture.clock.set(0);
            final var journal = new BestieJournal(temporary.toRealPath().resolve("state/journal"));
            final var records = new KnowledgeRecords(journal, fixture.mapper);
            final var sources = new LearningSources(records, fixture.mapper);
            final var gate = new ServiceAdmissionGate(temporary.toRealPath(), journal, fixture.mapper);
            final var configuration = fixture.mapper.fromString(
                    CodingAgentConfiguration.class, "{\"storageHome\":\"" + temporary.toRealPath() + "\"}");
            final var store = new FileSessionStore(configuration, fixture.mapper, fixture.clock);
            final var restarted = new BestieTaskSessionRetention(
                    records,
                    sources,
                    store,
                    gate,
                    fixture.mapper,
                    fixture.clock,
                    () -> new BestieTaskSessionRetention.Holds(
                            records.revision(), Set.of(records.specFingerprint(fixture.spec))));
            assertEquals(
                    1,
                    restarted
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .redacted());
            assertEquals("", Files.readString(backup));
            assertTrue(store.load(session.id()).isEmpty());
            assertFalse(sources.get(session.sourceId()).eligible());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "resource", "import", "directory", "missing-time", "safety", "pin", "descendant"})
    @SuppressWarnings("try")
    void routineRetentionHoldsUnknownImportedActiveAndUnresolvedSessions(final String mutation) throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "held private text"));
            final var lease =
                    "resource".equals(mutation) ? session.toolResources().enter() : null;
            try {
                if ("resource".equals(mutation)) {
                    assertThrows(IllegalArgumentException.class, session::close);
                } else if (!"active".equals(mutation)) {
                    session.close();
                }
                switch (mutation) {
                    case "import" ->
                        fixture.sources.importHistorical(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                new LearningSources.Setup("import", "1", fixture.policy, true, true),
                                fixture.store.dir(),
                                session.id(),
                                fixture.spec.task().project());
                    case "directory" -> {
                        final var folder = fixture.store.sessionDir(session.id());
                        Files.move(folder, folder.resolveSibling("original"));
                        Files.createSymbolicLink(folder, folder.resolveSibling("original"));
                    }
                    case "missing-time" -> {
                        final var timing = fixture.records
                                .latest("task-transcript-time", session.id(), BestieTaskSessionTiming.class)
                                .orElseThrow();
                        fixture.records.commit(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                "task-transcript-time",
                                session.id(),
                                new BestieTaskSessionTiming(
                                        timing.owner(),
                                        timing.createdAt(),
                                        timing.lastAppendAt(),
                                        null,
                                        timing.expiresAt()));
                    }
                    case "safety" -> fixture.retentionAllowed.set(false);
                    case "pin" ->
                        fixture.records.commit(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                "session-retention-hold",
                                session.id(),
                                Map.of("state", "pinned"));
                    case "descendant" -> {
                        final var source = fixture.sources.get(session.sourceId());
                        fixture.sources.registerRealSession(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                new LearningSources.Setup("tasks", "1", source.policy(), true, false),
                                fixture.store.dir(),
                                "unknown-child",
                                fixture.spec.task().project(),
                                LearningSources.Purpose.SUBAGENT,
                                source.inherited());
                    }
                    default -> {}
                }
                fixture.clock.set(1000 + Duration.ofDays(8).toMillis());
                final var result = fixture.retention().maintain(RetentionRules.defaults(), 250);
                assertEquals(0, result.redacted());
                assertEquals(1, result.held());
                assertFalse(fixture.sources.expired(session.sourceId()));
                assertEquals(
                        "held private text",
                        fixture.store.load(session.id()).getFirst().content());
            } finally {
                if (lease != null) {
                    lease.close();
                    session.close();
                }
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void unassessedTrackingOnlyTaskExpiresWithoutBecomingLearningEligible() throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.enabled.set(false);
            try (final var session = fixture.open()) {
                session.evidenceAppender(session.id()).accept(fixture.entry("assistant", "unassessed"));
                session.close();
                fixture.clock.set(1000 + Duration.ofDays(7).toMillis());
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                assertEquals(
                        1,
                        fixture.retention()
                                .maintain(RetentionRules.defaults(), 250)
                                .redacted());
                assertTrue(fixture.store.load(session.id()).isEmpty());
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                assertThrows(
                        IllegalArgumentException.class,
                        () -> fixture.retention().maintain(RetentionRules.defaults(), 251));
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void routineTaskChildrenNeedIndependentClosureAndOrdinaryImportsAreNeverDeleted() throws Exception {
        try (final var fixture = new Fixture();
                final var root = fixture.open()) {
            root.evidenceAppender(root.id()).accept(fixture.entry("user", "private root"));
            final var child = root.child("runtime-child", "turn");
            try (final var history = fixture.children.open(
                    new SubagentSessionHook.Origin(
                            root.id(),
                            "runtime-child",
                            "turn",
                            temporary.toRealPath(),
                            new ChatSettings("p", "m", null, null),
                            null),
                    child)) {
                history.append(fixture.entry("assistant", "private child"));
                final var childSource = fixture.sources.all().stream()
                        .filter(r -> r.purpose() == LearningSources.Purpose.SUBAGENT)
                        .findFirst()
                        .orElseThrow();
                final var imported = fixture.store.create();
                fixture.store.append(imported, fixture.entry("user", "ordinary imported text"));
                fixture.sources.importHistorical(
                        KnowledgeRecords.transaction(),
                        fixture.records.revision(),
                        new LearningSources.Setup("import", "1", fixture.policy, true, true),
                        fixture.store.dir(),
                        imported,
                        fixture.spec.task().project());
                root.close();
                fixture.clock.set(1000 + Duration.ofDays(7).toMillis());
                assertEquals(
                        1,
                        fixture.retention()
                                .maintain(RetentionRules.defaults(), 250)
                                .held());
                assertEquals(
                        "private child",
                        fixture.store.load(childSource.session()).getFirst().content());
                history.close();
                assertEquals(
                        1,
                        fixture.retention()
                                .maintain(RetentionRules.defaults(), 250)
                                .redacted());
                assertTrue(fixture.store.load(root.id()).isEmpty());
                assertTrue(fixture.store.load(childSource.session()).isEmpty());
                assertTrue(fixture.sources.expired(childSource.id()));
                assertEquals(
                        "ordinary imported text",
                        fixture.store.load(imported).getFirst().content());
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void activeHoldCannotLoseObservedShortDeadlineAfterRollbackAndCapRaise() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.open()) {
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "active"));
            fixture.retention().maintain(new RetentionRules(Duration.ofDays(1)), 250);
            fixture.clock.set(1000 + Duration.ofDays(2).toMillis());
            assertEquals(
                    1,
                    fixture.retention().maintain(RetentionRules.defaults(), 250).held());
            assertEquals("active", fixture.store.load(session.id()).getFirst().content());
            session.close();
            fixture.clock.set(0);
            assertEquals(
                    1,
                    fixture.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .redacted());
            assertTrue(fixture.store.load(session.id()).isEmpty());
        }
    }

    @Test
    @SuppressWarnings("try")
    void holdRevisionChangeDuringRevalidationNeverRewritesAndSelectionIsBounded() throws Exception {
        try (final var fixture = new Fixture();
                final var first = fixture.open();
                final var second = fixture.open()) {
            first.evidenceAppender(first.id()).accept(fixture.entry("user", "first"));
            second.evidenceAppender(second.id()).accept(fixture.entry("user", "second"));
            first.close();
            second.close();
            fixture.clock.set(1000 + Duration.ofDays(7).toMillis());
            final var calls = new AtomicInteger();
            final var retention = new BestieTaskSessionRetention(
                    fixture.records,
                    fixture.sources,
                    fixture.store,
                    fixture.gate,
                    fixture.mapper,
                    fixture.clock,
                    () -> {
                        if (calls.incrementAndGet() == 2) {
                            fixture.records.commit(
                                    KnowledgeRecords.transaction(),
                                    fixture.records.revision(),
                                    "session-retention-hold",
                                    first.id(),
                                    Map.of("state", "pinned"));
                        }
                        return new BestieTaskSessionRetention.Holds(
                                fixture.records.revision(), Set.of(fixture.records.specFingerprint(fixture.spec)));
                    });
            final var result = retention.maintain(RetentionRules.defaults(), 1);
            assertEquals(1, result.examined());
            assertEquals(1, result.held());
            assertEquals(0, result.redacted());
            assertEquals("first", fixture.store.load(first.id()).getFirst().content());
            assertEquals("second", fixture.store.load(second.id()).getFirst().content());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 30})
    @SuppressWarnings("try")
    void trustedOwnerOverrideRetainsPastSevenDaysAndExpiresAtOriginalAdmission(final int days) throws Exception {
        try (final var fixture = new Fixture(days);
                final var session = fixture.open()) {
            final var created = fixture.clock.instant();
            final var admitted = created.plus(Duration.ofDays(days));
            assertEquals(
                    admitted, fixture.sources.get(session.sourceId()).policy().retainUntil());
            assertEquals(
                    admitted.toString(),
                    fixture.records
                            .latest("task-transcript-time", session.id(), BestieTaskSessionTiming.class)
                            .orElseThrow()
                            .expiresAt());
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "owner retained"));
            session.close();
            fixture.ownerAge.set(Duration.ofDays(days + 10));
            final var raised = new RetentionRules(fixture.ownerAge.get());
            fixture.clock.set(created.plus(Duration.ofDays(8)).toEpochMilli());
            assertEquals(0, fixture.retention().maintain(raised, 250).redacted());
            assertEquals(
                    "owner retained",
                    fixture.store.load(session.id()).getFirst().content());
            fixture.clock.set(admitted.toEpochMilli() - 1);
            assertEquals(0, fixture.retention().maintain(raised, 250).redacted());
            fixture.clock.set(admitted.toEpochMilli());
            assertEquals(1, fixture.retention().maintain(raised, 250).redacted());
            assertTrue(fixture.store.load(session.id()).isEmpty());
            assertTrue(fixture.sources.expired(session.sourceId()));
        }
    }

    @Test
    @SuppressWarnings("try")
    void trustedOverrideAlsoAppliesToTrackingOnlyTasks() throws Exception {
        try (final var fixture = new Fixture(30)) {
            fixture.enabled.set(false);
            try (final var session = fixture.open()) {
                session.evidenceAppender(session.id()).accept(fixture.entry("user", "tracking only"));
                session.close();
                final var rules = new RetentionRules(Duration.ofDays(30));
                fixture.clock.set(1000 + Duration.ofDays(8).toMillis());
                assertEquals(0, fixture.retention().maintain(rules, 250).redacted());
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                fixture.clock.set(1000 + Duration.ofDays(30).toMillis());
                assertEquals(1, fixture.retention().maintain(rules, 250).redacted());
                assertTrue(fixture.sources.expired(session.sourceId()));
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void ownerOverrideCannotBroadenShorterSourceDisclosurePolicy() throws Exception {
        try (final var fixture = new Fixture(30)) {
            final var until = fixture.clock.instant().plus(Duration.ofDays(3));
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "shorter-owner",
                    "1",
                    List.of(fixture.bound.pin().destination()),
                    true,
                    true,
                    until.toEpochMilli())));
            Files.setPosixFilePermissions(fixture.store.dir(), PosixFilePermissions.fromString("rwx------"));
            try (final var session = fixture.sessions.open(
                    fixture.spec,
                    fixture.bound.child("short", "invocation", policy),
                    new ChatSettings("p", "m", null, null),
                    fixture.active::get)) {
                session.evidenceAppender(session.id()).accept(fixture.entry("user", "short disclosure"));
                session.close();
                assertEquals(
                        until.toString(),
                        fixture.records
                                .latest("task-transcript-time", session.id(), BestieTaskSessionTiming.class)
                                .orElseThrow()
                                .expiresAt());
                fixture.clock.set(until.toEpochMilli());
                assertEquals(
                        1,
                        fixture.retention()
                                .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                                .redacted());
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void shortenedOwnerOverrideRemainsFencedAfterRaiseAndClockRollback() throws Exception {
        try (final var fixture = new Fixture(30);
                final var session = fixture.open()) {
            final var created = fixture.clock.instant();
            session.evidenceAppender(session.id()).accept(fixture.entry("user", "held private text"));
            session.close();
            fixture.retentionAllowed.set(false);
            fixture.ownerAge.set(Duration.ofDays(10));
            assertEquals(
                    0,
                    fixture.retention()
                            .maintain(new RetentionRules(fixture.ownerAge.get()), 250)
                            .redacted());
            fixture.ownerAge.set(Duration.ofDays(40));
            fixture.clock.set(created.plus(Duration.ofDays(10)).toEpochMilli() - 1);
            assertEquals(
                    0,
                    fixture.retention()
                            .maintain(new RetentionRules(fixture.ownerAge.get()), 250)
                            .held());
            fixture.clock.set(created.plus(Duration.ofDays(10)).toEpochMilli());
            assertEquals(
                    1,
                    fixture.retention()
                            .maintain(new RetentionRules(fixture.ownerAge.get()), 250)
                            .held());
            fixture.clock.set(0);
            fixture.retentionAllowed.set(true);
            assertEquals(
                    1,
                    fixture.retention()
                            .maintain(new RetentionRules(fixture.ownerAge.get()), 250)
                            .redacted());
            assertTrue(fixture.sources.expired(session.sourceId()));
            assertTrue(fixture.store.load(session.id()).isEmpty());
        }
    }

    @Test
    void resourceAgeMayOnlyShortenExplicitOwnerCeiling() {
        final var rules = new RetentionRules(Duration.ofDays(30));
        assertEquals(Duration.ofDays(30), rules.effectiveAge(null));
        assertEquals(Duration.ofDays(10), rules.effectiveAge(Duration.ofDays(10)));
        assertThrows(BestieJournal.JournalException.class, () -> rules.effectiveAge(Duration.ofDays(31)));
    }

    private final class Fixture implements AutoCloseable {
        private final MutableClock clock = new MutableClock();
        private final AtomicBoolean retentionAllowed = new AtomicBoolean(true);
        private final RuntimeContainer container;
        private final JsonMapper mapper;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final BestieKnowledgeAdapter adapter;
        private final FileSessionStore store;
        private final ServiceAdmissionGate gate;
        private final KnowledgePolicy policy;
        private final BestieKnowledgeAdapter.Snapshot bound;
        private final RunSpec spec;
        private final BestieTaskSessions sessions;
        private final BestieTaskTranscriptPurge purge;
        private final BestieChildSessions children;
        private final AtomicBoolean enabled = new AtomicBoolean(true);
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicReference<KnowledgePolicy> setupPolicy = new AtomicReference<>();
        private final AtomicReference<Duration> ownerAge = new AtomicReference<>(Duration.ofDays(7));

        private Fixture() throws Exception {
            this(0);
        }

        private Fixture(final int ownerDays) throws Exception {
            container = ConfiguringContainer.of()
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean.type()
                                            .getTypeName()
                                            .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                    || bean.type() == JsonMapper.class
                                    || bean.type() == Configuration.class
                                    || bean.type() == RuntimeContainer.class
                                    || bean.type() == EventSender.class;
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            return (runtime, listener) -> false;
                        }
                    })
                    .start();
            mapper = container.lookup(JsonMapper.class).instance();
            final var root = temporary.toRealPath();
            final var configuration = mapper.fromString(
                    CodingAgentConfiguration.class,
                    "{\"storageHome\":\"" + root + "\",\"workingDir\":\"" + root
                            + "\",\"memory\":{\"mode\":\"AUTO\"},\"skills\":{\"enabled\":false}}");
            final var journal = new BestieJournal(root.resolve("state/journal"));
            records = new KnowledgeRecords(journal, mapper);
            sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            gate = new ServiceAdmissionGate(root, journal, mapper);
            store = new FileSessionStore(configuration, mapper, clock);
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            setupPolicy.set(policy);
            adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "task-pin",
                    root.toString(),
                    "",
                    destination,
                    Set.of(),
                    24000,
                    clock.instant());
            bound = adapter.bind(pin, root, "admitted", "invocation", policy, null);
            final var task = mapper.fromString(
                    TaskDefinition.class,
                    mapper.toString(Map.of("project", root.toString(), "modelRef", "$p/m", "name", "PR status")));
            spec = new RunSpec(
                    "task",
                    "1",
                    "1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    "");
            final BestieTaskSessions.SetupResolver resolver;
            if (ownerDays > 0) {
                ownerAge.set(Duration.ofDays(ownerDays));
                Files.createDirectories(store.dir());
                resolver = new BestieTaskLearningSetup(
                        () -> {
                            final var settings = mapper.fromString(
                                    BestieConfiguration.class,
                                    mapper.toString(Map.of(
                                            "retention",
                                                    Map.of(
                                                            "maxAge",
                                                            ownerAge.get().toString()),
                                            "learning",
                                                    Map.of(
                                                            "enabled",
                                                            enabled.get(),
                                                            "sources",
                                                            Map.of(
                                                                    "tasks",
                                                                    Map.of(
                                                                            "path",
                                                                            store.dir()
                                                                                    .toString(),
                                                                            "projects",
                                                                            List.of(root.toString()),
                                                                            "dataPolicy",
                                                                            "owner"))),
                                            "dataPolicies",
                                                    Map.of("owner", Map.of("allowedModelRefs", List.of("$p/m"))))));
                            return new BestieConfigurationService.Resolved(
                                    Map.of(),
                                    Map.of(),
                                    new BestieConfigurationService.Snapshot(
                                            "", "", ownerAge.get().toString(), Map.of(), Map.of(), Map.of()),
                                    null,
                                    settings);
                        },
                        store.dir(),
                        clock);
            } else {
                resolver = (run, route) ->
                        enabled.get() ? new LearningSources.Setup("tasks", "1", setupPolicy.get(), true, false) : null;
            }
            sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    mapper,
                    clock,
                    resolver,
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
            purge = new BestieTaskTranscriptPurge(records, store, gate);
            final var childProfile = new BestieProductProfile(
                    root.resolve("ordinary"),
                    root.resolve("ordinary/configuration.json"),
                    root,
                    root.resolve("configuration.json"));
            children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    new BestieConfigurationService(
                            childProfile,
                            mapper,
                            new BestieRuntimeConfiguration(
                                    configuration.storageHome(), configuration.memory(), configuration.skills())) {
                        @Override
                        public Resolved resolve() {
                            final var resolved = super.resolve();
                            return new Resolved(
                                    resolved.effective(),
                                    resolved.overlay(),
                                    resolved.snapshot(),
                                    resolved.runtimeConfiguration(),
                                    mapper.fromString(
                                            BestieConfiguration.class,
                                            mapper.toString(Map.of("learning", Map.of("enabled", enabled.get())))));
                        }
                    },
                    childProfile,
                    new BestieExecutions());
        }

        private BestieTaskSessions.Session open() throws Exception {
            final var session = sessions.open(spec, bound, new ChatSettings("p", "m", null, null), active::get);
            Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
            return session;
        }

        private SessionEntry entry(final String role, final String text) {
            return SessionEntry.of(1, role, text, null, null, null);
        }

        private BestieTaskSessionRetention retention() {
            return new BestieTaskSessionRetention(
                    records,
                    sources,
                    store,
                    gate,
                    mapper,
                    clock,
                    () -> new BestieTaskSessionRetention.Holds(
                            records.revision(),
                            retentionAllowed.get() ? Set.of(records.specFingerprint(spec)) : Set.of()));
        }

        private BestieOwnedSessionPurge.Locator locator(final BestieTaskSessions.Session session) {
            return new BestieOwnedSessionPurge.Locator(
                    session.sourceId(),
                    KnowledgeCatalog.claimDigest(store.dir().toString()),
                    session.id(),
                    "registration",
                    List.of(),
                    false,
                    LearningSources.Purpose.TASK);
        }

        @Override
        public void close() {
            adapter.close();
            container.close();
        }
    }
}
