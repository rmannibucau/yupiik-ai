/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.bestie.bootstrap.BestieControllerProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundRoutes;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieForegroundSessionRetentionTest {
    @TempDir
    Path directory;

    @Test
    void compressionLeavesLiveHistoryAloneAndDoesNotExtendClosedHistoryExpiry() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(2);
            final var turn = session.beginTurn();
            final var text = "private-compressible-history ".repeat(100);
            f.append(session, turn, text);
            final var plain = f.store.path(session.id());
            final var gzip = Path.of(plain + ".gz");
            final var retention = f.retention();
            retention.compressRetained(RetentionRules.defaults());
            assertFalse(Files.exists(gzip));
            session.finishTurn(turn);
            session.close();
            final var original = Files.readAllBytes(plain);
            final var timing = f.timing(session.id());
            final var modified = Files.getLastModifiedTime(plain);
            retention.compressRetained(RetentionRules.defaults());
            assertFalse(Files.exists(plain));
            assertEquals(modified, Files.getLastModifiedTime(gzip));
            try (final var in = new GZIPInputStream(Files.newInputStream(gzip))) {
                assertArrayEquals(original, in.readAllBytes());
            }
            // A crash after publication but before unlink leaves both equivalent representations.
            Files.write(plain, original);
            final var stage = Path.of(gzip + ".redact-11111111-1111-1111-1111-111111111111");
            Files.writeString(stage, "interrupted stage");
            retention.compressRetained(RetentionRules.defaults());
            assertFalse(Files.exists(stage));
            assertFalse(Files.exists(plain));
            assertEquals(timing, f.timing(session.id()));
            f.advance(2);
            assertEquals(1, retention.maintain(RetentionRules.defaults(), 250).rewritten());
            assertTrue(f.sources.expired(session.sourceId()));
            try (final var in = new GZIPInputStream(Files.newInputStream(gzip))) {
                assertFalse(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains(text));
            }
        }
    }

    @Test
    void accountingPreviewJoinsActualClosureAndMatchesRealFileStoreRewriteWithoutMutatingReads() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(2);
            final var turn = session.beginTurn();
            f.append(session, turn, "private-planned");
            session.close();
            final var path = f.store.path(session.id());
            final var bytes = Files.readAllBytes(path);
            Files.write(Path.of(path + ".bak"), bytes);
            final var gzipCopy = Path.of(path + ".gz.bak");
            try (final var output = new GZIPOutputStream(Files.newOutputStream(gzipCopy))) {
                output.write(bytes);
            }
            final var gzipBytes = Files.readAllBytes(gzipCopy);
            final var beforeBytes = Files.size(path) + Files.size(Path.of(path + ".bak")) + Files.size(gzipCopy);
            f.advance(2);
            final var before = f.support.journal().snapshot();
            final var accounting = new BestieSessionAccounting(f.store, f.support.mapper());
            final var plan = f.support
                    .journal()
                    .inspect(view -> accounting.plan(
                            view, RetentionRules.defaults(), f.support.clock().instant()));
            assertEquals(1L, plan.get("pendingCleanupSessions"));
            assertEquals(
                    beforeBytes - ((Number) plan.get("retainedShellBytes")).longValue(), plan.get("reclaimableBytes"));
            assertTrue(
                    ((Number) plan.get("retainedShellBytes")).longValue() > 0,
                    "Gzip headers are not reclaimable content");
            assertEquals(before, f.support.journal().inspect(BestieJournal.Inspection::snapshot));
            assertArrayEquals(bytes, Files.readAllBytes(path));
            assertArrayEquals(bytes, Files.readAllBytes(Path.of(path + ".bak")));
            assertArrayEquals(gzipBytes, Files.readAllBytes(gzipCopy));
            assertFalse(f.sources.expired(session.sourceId()));
            assertEquals(
                    1, f.retention().maintain(RetentionRules.defaults(), 250).rewritten());
            assertEquals(
                    ((Number) plan.get("reclaimableBytes")).longValue(),
                    beforeBytes - Files.size(path) - Files.size(Path.of(path + ".bak")) - Files.size(gzipCopy));
        }
    }

    @Test
    void accountingDoesNotInferClosureFromAgeOrIgnoreImportAliasesAndUnknownCopies() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(2);
            final var turn = session.beginTurn();
            f.append(session, turn, "held-history");
            f.advance(2);
            final var accounting = new BestieSessionAccounting(f.store, f.support.mapper());
            final var live = f.support
                    .journal()
                    .inspect(view -> accounting.plan(
                            view, RetentionRules.defaults(), f.support.clock().instant()));
            assertEquals(0L, live.get("reclaimableBytes"));
            assertEquals(1L, ((Map<?, ?>) live.get("reasons")).get("live-idle-or-resource-unknown"));
            session.close();
            final var unknown = f.store.sessionDir(session.id()).resolve(session.id() + ".unknown");
            Files.writeString(unknown, "opaque");
            final var unsupported = f.support
                    .journal()
                    .inspect(view -> accounting.plan(
                            view, RetentionRules.defaults(), f.support.clock().instant()));
            assertEquals(0L, unsupported.get("reclaimableBytes"));
            assertEquals(1L, ((Map<?, ?>) unsupported.get("reasons")).get("controlled-representation-held"));
            Files.delete(unknown);
            f.sources.importHistorical(
                    KnowledgeRecords.transaction(),
                    f.records.revision(),
                    new LearningSources.Setup("import-alias-plan", "1", f.policy(30), true, true),
                    f.store.dir(),
                    session.id(),
                    directory.toString());
            final var aliased = f.support
                    .journal()
                    .inspect(view -> accounting.plan(
                            view, RetentionRules.defaults(), f.support.clock().instant()));
            assertEquals(0L, aliased.get("reclaimableBytes"));
            assertEquals(1L, ((Map<?, ?>) aliased.get("reasons")).get("import-alias-or-source-held"));
            assertFalse(f.sources.expired(session.sourceId()));
            assertTrue(Files.readString(f.store.path(session.id())).contains("held-history"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unassessedHistoryExpiresAtSevenDaysAndOnlyControlledBytesAreRedacted(final boolean learning) throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = learning ? f.open(30) : f.sessions.openNew(null, f.selection(30), null);
            final var id = session.id();
            final var source = session.sourceId();
            final var turn = session.beginTurn();
            final var before = f.timing(id);
            assertNull(before.lastAppendAt());
            f.append(session, turn, "private-unassessed");
            assertNotNull(f.timing(id).lastAppendAt());
            session.finishTurn(turn);
            session.close();
            assertNotNull(f.timing(id).closedAt());
            final var bytes = Files.readAllBytes(f.store.path(id));
            Files.write(Path.of(f.store.path(id) + ".bak"), bytes);
            Files.write(Path.of(f.store.path(id) + ".tmp-42"), bytes);
            try (final var out = new GZIPOutputStream(Files.newOutputStream(Path.of(f.store.path(id) + ".gz.bak")))) {
                out.write(bytes);
            }
            final var safety = f.records.commit(
                    KnowledgeRecords.transaction(),
                    f.records.revision(),
                    "effect-receipt",
                    "safety",
                    Map.of("state", "unknown"));
            final var pins = f.records.entries("knowledge-pin");
            f.advance(7);
            final var result = f.retention().maintain(RetentionRules.defaults(), 250);
            assertEquals(1, result.rewritten());
            assertTrue(result.held().isEmpty(), result.toString());
            assertTrue(f.sources.expired(source));
            assertFalse(Files.readString(f.store.path(id)).contains("private-unassessed"));
            assertFalse(Files.readString(Path.of(f.store.path(id) + ".bak")).contains("private-unassessed"));
            assertFalse(Files.readString(Path.of(f.store.path(id) + ".tmp-42")).contains("private-unassessed"));
            try (final var in = new GZIPInputStream(Files.newInputStream(Path.of(f.store.path(id) + ".gz.bak")))) {
                assertFalse(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("private-unassessed"));
            }
            assertEquals(pins, f.records.entries("knowledge-pin"));
            assertTrue(f.records.available(safety));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.sources.eligibility(
                            KnowledgeRecords.transaction(),
                            f.records.revision(),
                            source,
                            true,
                            "raised",
                            f.policy(30)));
            f.support.journal().checkpoint();
            f.advance(-7);
            f.store.append(id, f.entry("private-unassessed"));
            assertEquals(
                    1,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .rewritten());
            assertFalse(Files.readString(f.store.path(id)).contains("private-unassessed"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 30})
    void ownerCeilingCanBeLongerButOriginalAdmissionAndObservedShorteningNeverExtend(final int days) {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(days);
            final var id = session.id();
            final var turn = session.beginTurn();
            f.append(session, turn, "owner-ceiling");
            session.finishTurn(turn);
            session.close();
            f.advance(7);
            assertEquals(
                    0,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(days)), 250)
                            .rewritten());
            f.advance(days - 7);
            assertEquals(
                    1,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(days + 10)), 250)
                            .rewritten());
            assertTrue(f.sources.expired(session.sourceId()));
        }
    }

    @Test
    void shorteningSurvivesNewServiceClockRollbackAndOwnerRaiseWithoutReadOrRefreshOffsets() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            final var id = session.id();
            final var original = f.timing(id);
            f.advance(1);
            session.refresh(f.selection(30), null);
            f.executions
                    .foreground(session.id())
                    .turn(session.id(), session.beginTurn().id());
            f.store.load(id);
            assertEquals(original.createdAt(), f.timing(id).createdAt());
            assertEquals(original.expiresAt(), f.timing(id).expiresAt());
            session.close();
            assertEquals(
                    0,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(3)), 250)
                            .rewritten());
            f.support.journal().checkpoint();
            f.advance(-1);
            assertEquals(
                    0,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .rewritten());
            f.advance(3);
            assertEquals(
                    1,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .rewritten());
        }
    }

    @Test
    void liveIdleAndUnconfirmedResourcesAreHeldNotTerminatedByAge() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            f.advance(7);
            assertEquals(
                    Map.of("live-idle-or-resource-unknown", 1),
                    f.retention().maintain(RetentionRules.defaults(), 250).held());
            assertFalse(f.sources.expired(session.sourceId()));
            f.terminated.set(false);
            assertThrows(IllegalArgumentException.class, session::close);
            assertNull(f.timing(session.id()).closedAt());
            assertEquals(
                    0, f.retention().maintain(RetentionRules.defaults(), 250).rewritten());
        }
    }

    @Test
    void importedAliasIsReadOnlyAndUnknownLegacyTimingIsTypedHeld() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            session.close();
            f.sources.importHistorical(
                    KnowledgeRecords.transaction(),
                    f.records.revision(),
                    new LearningSources.Setup("import-alias", "1", f.policy(30), true, true),
                    f.store.dir(),
                    session.id(),
                    directory.toString());
            f.advance(7);
            assertEquals(
                    Map.of("import-alias-or-source-held", 1),
                    f.retention().maintain(RetentionRules.defaults(), 250).held());
            assertFalse(f.sources.expired(session.sourceId()));
            final var legacy = f.store.create();
            final var owner =
                    new BestieForegroundOwnership(directory, f.support.journal(), f.support.mapper()).attach(legacy);
            owner.closeVerified((id, generation) -> true);
            assertEquals(
                    1,
                    f.retention()
                            .maintain(RetentionRules.defaults(), 250)
                            .held()
                            .get("missing-trusted-timing"));
        }
    }

    @Test
    void earlierSourceDeadlineWinsAndInterruptedPhysicalCleanupDoesNotReenableLearning() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(2);
            final var turn = session.beginTurn();
            f.append(session, turn, "private-before-interruption");
            session.close();
            final var unknown = f.store.sessionDir(session.id()).resolve(session.id() + ".unknown");
            Files.writeString(unknown, "unsupported");
            f.advance(2);
            assertEquals(
                    Map.of("controlled-representation-held", 1),
                    f.retention().maintain(RetentionRules.defaults(), 250).held());
            assertTrue(f.sources.expired(session.sourceId()));
            assertTrue(Files.readString(f.store.path(session.id())).contains("private-before-interruption"));
            Files.delete(unknown);
            f.advance(-2);
            assertEquals(
                    1,
                    f.retention()
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .rewritten());
            assertFalse(Files.readString(f.store.path(session.id())).contains("private-before-interruption"));
        }
    }

    @Test
    void childClosureAndWholeGroupBudgetAreMandatory() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            final var turn = session.beginTurn();
            final var childId = "child-" + UUID.randomUUID();
            final var childTurn = UUID.randomUUID().toString();
            final var child = f.executions
                    .foreground(session.id())
                    .turn(session.id(), turn.id())
                    .child(childId, childTurn);
            final var history = f.children.open(
                    new SubagentSessionHook.Origin(session.id(), childId, childTurn, directory, f.settings, turn.id()),
                    child);
            history.append(f.entry("private-child"));
            session.close();
            f.advance(7);
            assertEquals(
                    Map.of("child-closure-or-lineage-held", 1),
                    f.retention().maintain(RetentionRules.defaults(), 250).held());
            history.close();
            final var resumed = f.sessions.resume(session.id(), f.selection(30));
            resumed.close(); // Old closed child generations remain provable after replacement.
            assertEquals(
                    Map.of("sweep-rewrite-capacity-held", 1),
                    f.retention().maintain(RetentionRules.defaults(), 1).held());
            assertEquals(
                    2, f.retention().maintain(RetentionRules.defaults(), 250).rewritten());
        }
    }

    @Test
    void refreshCanOnlyShortenPolicyExpiryAndExplicitSafetyHoldPreservesBytes() throws Exception {
        try (final var f = new Fixture(directory)) {
            assertThrows(IllegalArgumentException.class, () -> f.retention().maintain(RetentionRules.defaults(), 0));
            assertThrows(IllegalArgumentException.class, () -> f.retention().maintain(RetentionRules.defaults(), 251));
            final var session = f.open(30);
            final var original = f.timing(session.id());
            session.refresh(f.selection(2), null);
            final var shortened = f.timing(session.id());
            assertEquals(original.createdAt(), shortened.createdAt());
            assertTrue(Instant.parse(shortened.expiresAt()).isBefore(Instant.parse(original.expiresAt())));
            session.refresh(f.selection(30), null);
            assertEquals(shortened.expiresAt(), f.timing(session.id()).expiresAt());
            final var turn = session.beginTurn();
            f.append(session, turn, "safety-held");
            session.close();
            final var hold = f.records.commit(
                    KnowledgeRecords.transaction(),
                    f.records.revision(),
                    "session-retention-hold",
                    session.id(),
                    Map.of("state", "safety"));
            f.advance(2);
            final var result = f.retention().maintain(new RetentionRules(Duration.ofDays(30)), 250);
            assertEquals(Map.of("explicit-session-hold", 1), result.held());
            assertEquals(0, result.rewritten());
            assertTrue(f.sources.expired(session.sourceId()));
            assertTrue(Files.readString(f.store.path(session.id())).contains("safety-held"));
            assertTrue(f.records.available(hold));
        }
    }

    @Test
    void failedAppendCannotPublishForcedTimingAndResumeCannotReuseAnOldClosure() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            final var id = session.id();
            final var turn = session.beginTurn();
            f.failAppend.set(true);
            assertThrows(IllegalStateException.class, () -> f.append(session, turn, "not-durable"));
            assertNull(f.timing(id).lastAppendAt());
            assertTrue(f.store.load(id).isEmpty());
            f.failAppend.set(false);
            f.append(session, turn, "durable");
            session.close();
            final var original = f.timing(id);
            final var resumed = f.sessions.resume(id, f.selection(30));
            f.advance(7);
            assertEquals(
                    Map.of("live-idle-or-resource-unknown", 1),
                    f.retention().maintain(RetentionRules.defaults(), 250).held());
            assertFalse(f.sources.expired(session.sourceId()));
            resumed.close();
            assertEquals(original.createdAt(), f.timing(id).createdAt());
            assertEquals(original.expiresAt(), f.timing(id).expiresAt());
            assertEquals(2, f.timing(id).generation());
            assertEquals(
                    1, f.retention().maintain(RetentionRules.defaults(), 250).rewritten());
        }
    }

    @Test
    void actualPartialRewriteRetriesWithPermanentSourceFencesAfterRollback() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            final var turn = session.beginTurn();
            f.append(session, turn, "private-root");
            final var childId = "child-" + UUID.randomUUID();
            final var childTurn = UUID.randomUUID().toString();
            final var authority = f.executions
                    .foreground(session.id())
                    .turn(session.id(), turn.id())
                    .child(childId, childTurn);
            final var history = f.children.open(
                    new SubagentSessionHook.Origin(session.id(), childId, childTurn, directory, f.settings, turn.id()),
                    authority);
            history.append(f.entry("private-child"));
            history.close();
            session.close();
            f.advance(7);
            f.failAfterRewrite.set(true);
            final var result = f.retention().maintain(RetentionRules.defaults(), 250);
            assertEquals(1, result.rewritten());
            assertEquals(Map.of("controlled-representation-held", 1), result.held());
            assertFalse(Files.readString(f.store.path(session.id())).contains("private-root"));
            assertTrue(Files.readString(f.store.path(f.sources.all().stream()
                            .filter(r -> r.purpose() == LearningSources.Purpose.SUBAGENT)
                            .findFirst()
                            .orElseThrow()
                            .session()))
                    .contains("private-child"));
            assertTrue(f.sources.expired(session.sourceId()));
            f.support.journal().checkpoint();
            f.advance(-7);
            final var retry = f.retention().maintain(new RetentionRules(Duration.ofDays(30)), 250);
            assertEquals(2, retry.rewritten());
            assertTrue(retry.held().isEmpty(), retry.toString());
            assertFalse(Files.readString(f.store.path(f.sources.all().stream()
                            .filter(r -> r.purpose() == LearningSources.Purpose.SUBAGENT)
                            .findFirst()
                            .orElseThrow()
                            .session()))
                    .contains("private-child"));
        }
    }

    @Test
    void controllerProducerAndExistingMaintenanceActuallyPerformForegroundExpiry() throws Exception {
        try (final var f = new Fixture(directory)) {
            final var session = f.open(30);
            final var turn = session.beginTurn();
            f.append(session, turn, "maintenance-owned");
            session.close();
            final var producer = new BestieControllerProducer();
            final var foreground = producer.foregroundSessionRetention(
                    f.records, f.sources, f.store, f.gate, f.support.mapper(), f.support.clock());
            final var task = new BestieTaskSessionRetention(
                    f.records,
                    f.sources,
                    f.store,
                    f.gate,
                    f.support.mapper(),
                    f.support.clock(),
                    () -> new BestieTaskSessionRetention.Holds(f.records.revision(), Set.of()));
            final var maintenance = new BestieRoutineMaintenance(
                    f.support.journal(),
                    f.support.reports(directory, ArtifactTestSupport.budget()),
                    producer.runRetention(f.support.journal(), f.support.mapper(), f.support.clock()),
                    task,
                    foreground,
                    f.support.clock(),
                    RetentionRules::defaults);
            assertFalse(f.sources.expired(session.sourceId()), "Construction must stay model-free and lazy");
            maintenance.run();
            final var expiry = Instant.parse((String) f.records
                    .latest("foreground-retention-deadline", session.id(), Map.class)
                    .orElseThrow()
                    .get("expiresAt"));
            f.support.clock().set(expiry.minusSeconds(30).toEpochMilli());
            maintenance.run();
            assertFalse(f.sources.expired(session.sourceId()));
            assertTrue(f.store.load(session.id()).toString().contains("maintenance-owned"));
            assertEquals(expiry, maintenance.nextDeadline());
            f.support.clock().set(expiry.toEpochMilli());
            maintenance.run();
            assertTrue(f.sources.expired(session.sourceId()));
            assertFalse(f.store.load(session.id()).toString().contains("maintenance-owned"));
            f.store.append(session.id(), f.entry("maintenance-owned"));
            f.failAfterRewrite.set(true);
            f.support
                    .clock()
                    .set(f.support.clock().millis() + Duration.ofMinutes(1).toMillis());
            maintenance.run();
            assertFalse(f.failAfterRewrite.get());
            assertFalse(Files.readString(f.store.path(session.id())).contains("maintenance-owned"));
            final var retry = expiry.plus(Duration.ofMinutes(2));
            assertEquals(retry, maintenance.nextDeadline(), "Physical failure must retry without a journal change");
            f.store.append(session.id(), f.entry("maintenance-owned"));
            f.support.clock().set(retry.toEpochMilli());
            maintenance.run();
            assertFalse(Files.readString(f.store.path(session.id())).contains("maintenance-owned"));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final BestieExecutions executions = new BestieExecutions();
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final FileSessionStore store;
        private final BestieForegroundSessions sessions;
        private final ServiceAdmissionGate gate;
        private final BestieKnowledgeAdapter adapter;
        private final ChatClient client;
        private final SubagentDeliveryBus bus = new SubagentDeliveryBus();
        private final AtomicBoolean terminated = new AtomicBoolean(true);
        private final AtomicBoolean failAppend = new AtomicBoolean();
        private final AtomicBoolean failAfterRewrite = new AtomicBoolean();
        private final ChatSettings settings = new ChatSettings("p", "m", null, null);
        private final KnowledgePolicy.Destination destination;
        private final Path directory;
        private final BestieChildSessions children;

        private Fixture(final Path directory) {
            this.directory = directory;
            support = new ArtifactTestSupport(directory);
            final var mapper = support.mapper();
            final var clock = support.clock();
            final var configuration =
                    mapper.fromString(CodingAgentConfiguration.class, """
                        {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                         "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},"llm":{"maxIterations":4},
                         "pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{"mode":"AUTO"},
                         "skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},"httpClient":{},
                         "tools":{"parallelReadonly":false},
                         "sandbox":{"enabled":false,"helper":{"executable":"never-launch"},"macOs":{"experimental":false},
                           "filesystem":{"allowRead":[],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                           "network":{"allowedDomains":[]},"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                           "unix":{"socketBridges":[]}},
                         "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                           "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                        """.formatted(directory, directory));
            records = new KnowledgeRecords(support.journal(), mapper);
            sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            gate = new ServiceAdmissionGate(directory, support.journal(), mapper);
            store = new FileSessionStore(configuration, mapper, clock) {
                @Override
                public void append(final String id, final SessionEntry entry) {
                    if (failAppend.get()) {
                        throw new IllegalStateException("Scripted append refusal");
                    }
                    super.append(id, entry);
                }

                @Override
                public void redactClosedSession(final String id, final String key, final Set<String> digests)
                        throws java.io.IOException {
                    super.redactClosedSession(id, key, digests);
                    if (failAfterRewrite.compareAndSet(true, false)) {
                        throw new java.io.IOException("Scripted post-rewrite interruption");
                    }
                }
            };
            final var providers = new ProviderManager(configuration, mapper);
            final var routes = new BestieForegroundRoutes(providers, mapper);
            destination = routes.destination(settings);
            adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
            client = new ChatClient(configuration, mapper, providers, clock, null);
            final var emitter = new EventSender(new Emitter() {
                @Override
                public <T> void emit(final T event) {}
            });
            final var factory = new SessionRuntimeFactory(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    bus,
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    null,
                    store,
                    null,
                    null,
                    providers,
                    null,
                    null,
                    null,
                    null,
                    mapper,
                    emitter,
                    clock,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            sessions = new BestieForegroundSessions(
                    records,
                    knowledge,
                    sources,
                    adapter,
                    new BestieForegroundOwnership(directory, support.journal(), mapper),
                    (id, generation, selected, authority) -> factory.create(id, id, selected.workdir(), false),
                    store,
                    (id, generation) -> terminated.get(),
                    clock,
                    routes,
                    executions);
            final var profile = new BestieProductProfile(
                    directory.resolve("ordinary"),
                    directory.resolve("ordinary/configuration.json"),
                    directory,
                    directory.resolve("configuration.json"));
            final var childConfiguration =
                    new BestieConfigurationService(
                            profile,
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
                                    mapper.fromString(BestieConfiguration.class, "{\"learning\":{\"enabled\":true}}"));
                        }
                    };
            children = new BestieChildSessions(
                    records, knowledge, sources, store, mapper, clock, childConfiguration, profile, executions);
        }

        private KnowledgePolicy policy(final int days) {
            return new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "policy",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    support.clock().instant().plus(Duration.ofDays(days)).toEpochMilli())));
        }

        private BestieForegroundSessions.Selection selection(final int days) {
            return new BestieForegroundSessions.Selection(
                    directory,
                    directory.toString(),
                    destination,
                    policy(days),
                    "",
                    Set.of(),
                    24000,
                    false,
                    settings,
                    null);
        }

        private BestieForegroundSessions.Session open(final int days) {
            return sessions.openNew(
                    new LearningSources.Setup("foreground", "1", policy(days), true, false), selection(days), null);
        }

        private SessionEntry entry(final String content) {
            return support.mapper()
                    .fromString(
                            SessionEntry.class,
                            support.mapper().toString(Map.of("role", "assistant", "content", content)));
        }

        private void append(
                final BestieForegroundSessions.Session session,
                final BestieForegroundSessions.Turn turn,
                final String text) {
            session.appendEvidence(turn, entry(text));
        }

        private BestieForegroundSessionTiming timing(final String id) {
            return records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                    .orElseThrow();
        }

        private void advance(final int days) {
            support.clock().set(support.clock().millis() + Duration.ofDays(days).toMillis());
        }

        private BestieForegroundSessionRetention retention() {
            return new BestieForegroundSessionRetention(
                    records, sources, store, gate, support.mapper(), support.clock());
        }

        @Override
        public void close() {
            bus.close();
            client.close();
            adapter.close();
            support.close();
        }
    }
}
