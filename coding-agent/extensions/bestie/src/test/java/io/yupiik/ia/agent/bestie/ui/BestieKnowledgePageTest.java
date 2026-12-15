/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieRememberAuthority;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePublicationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieKnowledgePageTest {
    private static final String CONFIGURATION = """
        {"provider":{"providers":[{"id":"configured","baseUrl":"http://127.0.0.1:1/v1",
          "apiKey":"not-a-real-credential","model":"model"}]},
         "bestie":{"learning":{"enabled":false,"publication":"off"},"retention":{"maxAge":"P1D"},
           "dataPolicies":{"private":{"allowedModelRefs":["$configured/model","$missing/model"]}}}}
        """;

    @AutoClose
    private final BestieConfigurationTestSupport configurations = new BestieConfigurationTestSupport();

    @TempDir
    private Path directory;

    private BestieRememberAuthority authority(final ArtifactTestSupport support) {
        return authority(support, value -> !value.contains("owner-secret"));
    }

    private BestieRememberAuthority authority(
            final ArtifactTestSupport support, final StaticReportSanitizer.SecretCheck secrets) {
        try {
            final var base = directory.resolve("base.json");
            Files.writeString(base, CONFIGURATION);
            final var home = directory.resolve("owner-home");
            Files.createDirectories(home);
            final var profile = new BestieProductProfile(directory, base, home, home.resolve("configuration.json"));
            return new BestieRememberAuthority(
                    configurations.service(profile),
                    support.mapper().fromString(CodingAgentConfiguration.class, CONFIGURATION),
                    support.mapper(),
                    secrets);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Test
    void explicitForgetUsesSharedManagementAndReplaysWithoutRecreatingKnowledge() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var management = new BestieKnowledgeManagementService(
                    records,
                    knowledge,
                    new LearningSources(records, support.mapper()),
                    () -> {},
                    new BestieOwnedSessionPurge(
                            records, new ServiceAdmissionGate(directory, support.journal(), support.mapper())));
            final var page =
                    new BestieKnowledgePage(knowledge, records, support.clock(), authority(support), management);
            final var owner = new BestieManagement.Owner("owner");
            final var saved = page.mutate(
                            owner, remember("to-forget", "Prefer focused regression tests.", "$configured/model"))
                    .toCompletableFuture()
                    .join();
            final var id = (String) saved.data().get("itemId");
            final var view = page.read(owner, id).toCompletableFuture().join();
            assertEquals(
                    List.of(BestieManagement.Action.FORGET),
                    view.rows().getFirst().actions());
            final var publication = records.entries("canonical-publication").getFirst();
            final var command = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.FORGET,
                    id,
                    view.revision(),
                    view.revision(),
                    "forget-current-human",
                    true,
                    Map.of());
            final var result = page.mutate(owner, command).toCompletableFuture().join();
            assertEquals("forgotten", result.status(), result.message());
            assertEquals(id, result.data().get("itemId"));
            assertFalse(records.available(publication));
            final var after = support.journal().snapshot();
            assertEquals(
                    result, page.mutate(owner, command).toCompletableFuture().join());
            assertEquals(after, support.journal().snapshot());
            final var details = page.read(owner, id).toCompletableFuture().join();
            assertTrue(details.rows().isEmpty()
                    || !details.rows().getFirst().fields().containsKey("body"));
            final var forged = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.FORGET,
                    id,
                    Long.toString(records.revision()),
                    Long.toString(records.revision()),
                    command.requestId(),
                    true,
                    Map.of());
            assertEquals(
                    "denied",
                    page.mutate(owner, forged).toCompletableFuture().join().status());
            assertEquals(after, support.journal().snapshot());
        }
    }

    @Test
    void forgetRejectsClientPayloadAndStaleRevisionWithoutDeletingContent() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority(support),
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            new LearningSources(records, support.mapper()),
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var owner = new BestieManagement.Owner("owner");
            final var saved = page.mutate(owner, remember("keep-human", "Prefer focused tests.", "$configured/model"))
                    .toCompletableFuture()
                    .join();
            final var id = (String) saved.data().get("itemId");
            final var revision = Long.toString(records.revision());
            final var before = support.journal().snapshot();
            final var injected = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.FORGET,
                    id,
                    revision,
                    revision,
                    "injected-forget",
                    true,
                    Map.of("purgeAll", true));
            assertEquals(
                    "denied",
                    page.mutate(owner, injected).toCompletableFuture().join().status());
            final var stale = new BestieManagement.Command(
                    "knowledge", BestieManagement.Action.FORGET, id, "0", "0", "stale-forget", true, Map.of());
            assertTrue(List.of("denied", "conflict")
                    .contains(page.mutate(owner, stale)
                            .toCompletableFuture()
                            .join()
                            .status()));
            assertEquals(before, support.journal().snapshot());
            assertEquals(
                    BestieKnowledgeService.State.ACTIVE,
                    knowledge.current().get(id).state());
        }
    }

    @Test
    void humanRememberWorksWithLearningOffAndReplaysWithoutRefreshingOrExpiringProtectedKnowledge() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            final var command = remember("save-current-human", "Prefer focused regression tests.", "$configured/model");
            final var result = page.mutate(owner, command).toCompletableFuture().join();
            assertEquals("saved", result.status(), result.message());
            final var id = (String) result.data().get("itemId");
            final var saved = knowledge.current().get(id);
            assertTrue(saved.humanProtected());
            assertEquals(BestieKnowledgeService.Qualification.EXPLICIT, saved.qualification());
            assertEquals("global", saved.scope());
            final var committed = support.journal().snapshot();
            assertEquals(
                    5,
                    committed.revision(),
                    "Intent, non-content origin witness, complete manifest, publication and receipt");
            assertEquals(
                    result, page.mutate(owner, command).toCompletableFuture().join());
            assertEquals(committed, support.journal().snapshot());
            support.clock().set(172801000);
            assertEquals(
                    result,
                    page.mutate(owner, command).toCompletableFuture().join(),
                    "Routine one-day history retention must not expire active explicit knowledge");
            assertEquals(saved, knowledge.current().get(id));
            assertEquals(committed, support.journal().snapshot());
            assertEquals(
                    "denied",
                    page.mutate(owner, remember(command.requestId(), "A substituted directive", "$configured/model"))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(committed, support.journal().snapshot());
            knowledge.forget("forget-explicit", records.revision(), id);
            final var forgotten = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(forgotten, support.journal().snapshot());
        }
    }

    @Test
    void concurrentDuplicateRememberPublishesOnceAndSettlesToTheSameDurableResult() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            final var command =
                    remember("concurrent-human", "Prefer bounded deterministic tests.", "$configured/model");
            final var start = new CountDownLatch(1);
            final var attempts = IntStream.range(0, 4)
                    .mapToObj(index -> executor.submit(() -> {
                        assertTrue(start.await(10, TimeUnit.SECONDS));
                        return page.mutate(owner, command).toCompletableFuture().join();
                    }))
                    .toList();
            start.countDown();
            for (final var attempt : attempts) {
                final var status = attempt.get(20, TimeUnit.SECONDS).status();
                assertTrue(List.of("saved", "conflict", "denied").contains(status), status);
            }
            final var settled =
                    page.mutate(owner, command).toCompletableFuture().join();
            assertEquals("saved", settled.status());
            assertEquals(1, knowledge.current().size());
            assertEquals(1, records.entries("canonical-publication").size());
            assertEquals(
                    settled, page.mutate(owner, command).toCompletableFuture().join());
        }
    }

    @Test
    void ownedTranscriptPurgeIsReportedAsIncompleteRatherThanARevisionConflict() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var sources = new LearningSources(records, support.mapper());
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "private",
                    "1",
                    List.of(new KnowledgePolicy.Destination("fixture", "account")),
                    true,
                    true,
                    100000)));
            final var root = Files.createDirectory(directory.resolve("owned-sessions"));
            final var file = Files.writeString(root.resolve("owned.jsonl"), "owned content awaiting safe cleanup\n");
            final var source = sources.registerRealSession(
                    "register",
                    records.revision(),
                    new LearningSources.Setup("foreground", "1", policy, true, false),
                    root,
                    "owned",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "owned", "turn", true));
            final var management = new BestieKnowledgeManagementService(
                    records,
                    new BestieKnowledgeService(records),
                    sources,
                    () -> {},
                    new BestieOwnedSessionPurge(
                            records, new ServiceAdmissionGate(directory, support.journal(), support.mapper())));
            final var page = new BestieKnowledgePage(
                    new BestieKnowledgeService(records), records, support.clock(), authority(support), management);
            final var revision = Long.toString(records.revision());
            final var command = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REVOKE_SOURCE,
                    "source-" + source,
                    revision,
                    revision,
                    "purge-owned",
                    true,
                    Map.of("purgeControlledCopies", true));
            final var result = page.mutate(new BestieManagement.Owner("owner"), command)
                    .toCompletableFuture()
                    .join();
            assertEquals("incomplete", result.status());
            assertEquals("owned-transcripts", result.data().get("cleanup"));
            assertEquals("unconfirmed", result.data().get("completion"));
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
            assertTrue(records.entries("learning-source-revocation").stream()
                    .anyMatch(entry -> entry.entityId().equals(source)));
            assertEquals("owned content awaiting safe cleanup\n", Files.readString(file));
        }
    }

    @Test
    void knownSecretTextAndScopeAreRejectedBeforeDurableIntent() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var page = new BestieKnowledgePage(
                    new BestieKnowledgeService(records), records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            final var before = support.journal().snapshot();
            final var body = remember("secret-body", "Remember owner-secret for later.", "$configured/model");
            assertEquals(
                    "denied",
                    page.mutate(owner, body).toCompletableFuture().join().status());
            final var scope = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REMEMBER,
                    "",
                    "0",
                    "0",
                    "secret-scope",
                    true,
                    Map.of(
                            "text",
                            "An otherwise safe preference.",
                            "scope",
                            "owner-secret",
                            "dataPolicy",
                            "private",
                            "modelRef",
                            "$configured/model"));
            assertEquals(
                    "denied",
                    page.mutate(owner, scope).toCompletableFuture().join().status());
            assertEquals(before, support.journal().snapshot());
        }
    }

    @Test
    void rememberRejectsStaleRevisionUnknownProvidersAndClientPolicyPayloadBeforeAnyWrite() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            assertEquals(
                    "denied",
                    page.mutate(owner, remember("missing", "Current human directive", "$missing/model"))
                            .toCompletableFuture()
                            .join()
                            .status());
            final var forged = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REMEMBER,
                    "",
                    "0",
                    "0",
                    "forged-policy",
                    true,
                    Map.of(
                            "text",
                            "Current human directive",
                            "scope",
                            "global",
                            "dataPolicy",
                            "private",
                            "modelRef",
                            "$configured/model",
                            "policy",
                            Map.of("unrestricted", true)));
            assertEquals(
                    "denied",
                    page.mutate(owner, forged).toCompletableFuture().join().status());
            assertEquals(0, records.revision());
            records.commit("unrelated", 0, "safety", "receipt", Map.of("status", "uncertain"));
            final var before = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, remember("stale", "Current human directive", "$configured/model"))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(before, support.journal().snapshot());
            assertTrue(knowledge.current().isEmpty());
        }
    }

    @Test
    void duplicateDuringActiveRememberDoesNotMistakeItsIntentForAbandonedWork() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var reserved = new CountDownLatch(1);
            final var publish = new CountDownLatch(1);
            final var paused = new AtomicBoolean();
            final var authority = authority(support, text -> {
                if (!records.entries("management-remember-intent").isEmpty() && paused.compareAndSet(false, true)) {
                    reserved.countDown();
                    try {
                        assertTrue(publish.await(10, TimeUnit.SECONDS));
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                return !text.contains("owner-secret");
            });
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority);
            final var owner = new BestieManagement.Owner("owner");
            final var command = remember("active-duplicate", "Retain explicit owner choices.", "$configured/model");
            final var first = executor.submit(
                    () -> page.mutate(owner, command).toCompletableFuture().join());
            try {
                assertTrue(reserved.await(10, TimeUnit.SECONDS));
                assertTrue(records.entries("canonical-publication").isEmpty());
                final var duplicate =
                        page.mutate(owner, command).toCompletableFuture().join();
                assertEquals("conflict", duplicate.status());
                assertTrue(records.entries("canonical-publication").isEmpty());
            } finally {
                publish.countDown();
            }
            final var result = first.get(10, TimeUnit.SECONDS);
            assertEquals("saved", result.status());
            assertEquals(
                    result, page.mutate(owner, command).toCompletableFuture().join());
            assertEquals(1, records.entries("canonical-publication").size());
        }
    }

    private BestieManagement.Command remember(final String requestId, final String text, final String modelRef) {
        return new BestieManagement.Command(
                "knowledge",
                BestieManagement.Action.REMEMBER,
                "",
                "0",
                "0",
                requestId,
                true,
                Map.of("text", text, "scope", "global", "dataPolicy", "private", "modelRef", modelRef));
    }

    @Test
    void canonicalInspectionHasNoInferenceMutationOrProtectedRememberAuthority() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var destination = new KnowledgePolicy.Destination("p", "exact-account-endpoint");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "source-policy", "revision-1", List.of(destination), true, true, 5000)));
            final var result = knowledge.remember(
                    "remember",
                    records.revision(),
                    new BestieKnowledgeService.HumanInstruction("owner-action", "Prefer focused tests.", "global"),
                    policy,
                    destination,
                    support.clock().instant());
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            final var before = support.journal().snapshot();
            final var summary = page.read(owner, "").toCompletableFuture().join();
            assertEquals("ready", summary.status());
            assertEquals(1, summary.rows().size());
            assertFalse(summary.rows().getFirst().fields().containsKey("body"));
            assertEquals(List.of(BestieManagement.Action.REMEMBER), summary.actions());
            assertTrue(summary.rows().getFirst().actions().isEmpty());
            final var detail = page.read(owner, result.itemId())
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst();
            assertEquals("Prefer focused tests.", detail.fields().get("body"));
            assertEquals(true, detail.fields().get("humanProtected"));
            final var command = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REMEMBER,
                    "",
                    summary.revision(),
                    summary.revision(),
                    "forged-remember",
                    false,
                    Map.of("text", "Untrusted instruction"));
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(before, support.journal().snapshot());
            support.clock().set(5000);
            assertEquals(
                    true,
                    page.read(owner, result.itemId())
                            .toCompletableFuture()
                            .join()
                            .rows()
                            .getFirst()
                            .fields()
                            .get("expired"));
            knowledge.forget("forget", records.revision(), result.itemId());
            final var forgotten = page.read(owner, result.itemId())
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst();
            assertEquals("forgotten", forgotten.fields().get("state"));
            assertFalse(forgotten.fields().containsKey("body"));
        }
    }

    @Test
    void largeCatalogIsBoundedButExactDetailAndContextStalenessRemainObservable() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "policy", "1", List.of(new KnowledgePolicy.Destination("p", "account")), true, true, 5000)));
            KnowledgePublicationTestSupport.publish(
                    records,
                    "fixture",
                    "fixture",
                    new BestieKnowledgeService.Publication(
                            "assessment",
                            IntStream.range(0, 250)
                                    .mapToObj(index -> new BestieKnowledgeService.Document(
                                            KnowledgeCatalog.claimDigest("item-" + index),
                                            BestieKnowledgeService.Kind.MEMORY,
                                            "Read focused tests.",
                                            "project",
                                            "Tests",
                                            policy,
                                            BestieKnowledgeService.Qualification.UNVERIFIED,
                                            false,
                                            BestieKnowledgeService.State.ACTIVE,
                                            List.of(),
                                            Map.of("source/record/fragment", "original-digest"),
                                            "low-risk-unverified"))
                                    .toList()),
                    Set.of());
            final var page = new BestieKnowledgePage(knowledge, records, support.clock(), authority(support));
            final var owner = new BestieManagement.Owner("owner");
            final var before = support.journal().snapshot();
            final var view = page.read(owner, "").toCompletableFuture().join();
            assertEquals(200, view.rows().size());
            assertTrue(view.message().contains("200 of 250"));
            assertEquals(
                    1,
                    page.read(owner, KnowledgeCatalog.claimDigest("item-249"))
                            .toCompletableFuture()
                            .join()
                            .rows()
                            .size());
            assertEquals(
                    "not-found",
                    page.read(owner, "missing").toCompletableFuture().join().status());
            assertEquals(before, support.journal().snapshot());
            knowledge.invalidateContext("source", Map.of());
            final var stale = page.read(owner, KnowledgeCatalog.claimDigest("item-249"))
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst();
            assertEquals("context-stale", stale.fields().get("state"));
            assertEquals("unverified", stale.fields().get("qualification"));
        }
    }

    @Test
    void markdownImportUsesExactFieldsCurrentAuthorityAndDurableTimeOnReplay() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority(support),
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            new LearningSources(records, support.mapper()),
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var owner = new BestieManagement.Owner("owner");
            final var input = Map.<String, Object>of(
                    "type",
                    "markdown",
                    "kind",
                    "SKILL",
                    "text",
                    "# Tests\nRun focused tests.",
                    "scope",
                    "owner-global",
                    "applicability",
                    "Testing",
                    "dataPolicy",
                    "private",
                    "modelRef",
                    "$configured/model");
            final var command = action(records, BestieManagement.Action.IMPORT, "new", "import-markdown", input);
            final var imported =
                    page.mutate(owner, command).toCompletableFuture().join();
            assertEquals("imported", imported.status(), imported.message());
            final var id = (String) imported.data().get("targetId");
            assertEquals(
                    BestieKnowledgeService.Kind.SKILL,
                    knowledge.current().get(id).kind());
            assertEquals(
                    BestieKnowledgeService.Qualification.UNVERIFIED,
                    knowledge.current().get(id).qualification());
            assertFalse(knowledge.current().get(id).humanProtected());
            final var before = support.journal().snapshot();
            support.clock().set(9000);
            assertEquals(
                    imported, page.mutate(owner, command).toCompletableFuture().join());
            final var reopened = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority(support),
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            new LearningSources(records, support.mapper()),
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            assertEquals(
                    imported,
                    reopened.mutate(owner, command).toCompletableFuture().join());
            assertEquals(before, support.journal().snapshot());
            final var forged = new LinkedHashMap<>(input);
            forged.put("text", "Changed content");
            assertEquals(
                    "denied",
                    page.mutate(
                                    owner,
                                    new BestieManagement.Command(
                                            "knowledge",
                                            BestieManagement.Action.IMPORT,
                                            "new",
                                            command.expectedRevision(),
                                            command.targetRevision(),
                                            command.requestId(),
                                            true,
                                            forged))
                            .toCompletableFuture()
                            .join()
                            .status());
            forged.put("path", "/etc/passwd");
            assertEquals(
                    "denied",
                    page.mutate(owner, action(records, BestieManagement.Action.IMPORT, "new", "path-injection", forged))
                            .toCompletableFuture()
                            .join()
                            .status());
            forged.remove("path");
            forged.put("text", "owner-secret");
            assertEquals(
                    "denied",
                    page.mutate(owner, action(records, BestieManagement.Action.IMPORT, "new", "secret-import", forged))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(before, support.journal().snapshot());
            knowledge.forget("forget-import", records.revision(), id);
            final var forgotten = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(forgotten, support.journal().snapshot());
        }
    }

    @Test
    void reviewUsesRetainedDocumentPolicyAndCurrentExpiryAndReplaysAfterClockAdvances() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var authority = authority(support);
            final var selection = authority.resolve(
                    "private", "$configured/model", support.clock().instant());
            final var binding = selection.policy().bindings().getFirst();
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    binding.policyId(), binding.revision(), binding.destinations(), true, true, 5000)));
            final var acceptId = KnowledgeCatalog.claimDigest("pending-accept");
            final var rejectId = KnowledgeCatalog.claimDigest("pending-reject");
            final var expireId = KnowledgeCatalog.claimDigest("pending-expire");
            KnowledgePublicationTestSupport.publish(
                    records,
                    "proposal-fixture",
                    "proposal-fixture",
                    new BestieKnowledgeService.Publication(
                            "proposal",
                            List.of(
                                    proposal(acceptId, policy),
                                    proposal(rejectId, policy),
                                    proposal(expireId, policy))),
                    Set.of());
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority,
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            new LearningSources(records, support.mapper()),
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var owner = new BestieManagement.Owner("owner");
            final var input = Map.<String, Object>of("dataPolicy", "private", "modelRef", "$configured/model");
            assertTrue(page.read(owner, acceptId)
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .actions()
                    .contains(BestieManagement.Action.ACCEPT));
            final var command = action(records, BestieManagement.Action.ACCEPT, acceptId, "accept-pending", input);
            assertEquals(
                    "accepted",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(
                    BestieKnowledgeService.State.ACTIVE,
                    knowledge.current().get(acceptId).state());
            assertEquals(
                    BestieKnowledgeService.Qualification.UNVERIFIED,
                    knowledge.current().get(acceptId).qualification());
            support.clock().set(2000);
            final var before = support.journal().snapshot();
            assertEquals(
                    "accepted",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(before, support.journal().snapshot());
            final var reject = action(records, BestieManagement.Action.REJECT, rejectId, "reject-pending", input);
            assertEquals(
                    "rejected",
                    page.mutate(owner, reject).toCompletableFuture().join().status());
            support.clock().set(3000);
            assertEquals(
                    "rejected",
                    page.mutate(owner, reject).toCompletableFuture().join().status());
            support.clock().set(5000);
            final var expired = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(
                    "denied",
                    page.mutate(
                                    owner,
                                    action(records, BestieManagement.Action.ACCEPT, expireId, "expired-review", input))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(expired, support.journal().snapshot());
        }
    }

    private BestieKnowledgeService.Document proposal(final String id, final KnowledgePolicy policy) {
        return new BestieKnowledgeService.Document(
                id,
                BestieKnowledgeService.Kind.MEMORY,
                "Use focused tests",
                "owner-global",
                "Testing",
                policy,
                BestieKnowledgeService.Qualification.UNVERIFIED,
                false,
                BestieKnowledgeService.State.PROPOSED,
                List.of(),
                Map.of(),
                "proposal");
    }

    private BestieManagement.Command action(
            final KnowledgeRecords records,
            final BestieManagement.Action action,
            final String target,
            final String request,
            final Map<String, Object> input) {
        final var revision = Long.toString(records.revision());
        return new BestieManagement.Command("knowledge", action, target, revision, revision, request, true, input);
    }

    @Test
    void historicalImportAndRevocationUseControllerMetadataAndFenceOnlyExactSource() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var authority = authority(support);
            final var sources = new LearningSources(records, support.mapper());
            final var binding = authority
                    .resolve("private", "$configured/model", support.clock().instant())
                    .policy()
                    .bindings()
                    .getFirst();
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    binding.policyId(), binding.revision(), binding.destinations(), true, true, 5000)));
            final var root = Files.createDirectories(directory.resolve("trusted-sessions"))
                    .toRealPath();
            Files.writeString(root.resolve("old.jsonl"), "Original transcript remains here\n");
            final var setup = new LearningSources.Setup("trusted-root", "owner-config", policy, true, true);
            final var template = sources.registerRealSession(
                    "register-template",
                    records.revision(),
                    setup,
                    root,
                    "current",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "current", "turn", true));
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority,
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            sources,
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var owner = new BestieManagement.Owner("owner");
            final var view = page.read(owner, "").toCompletableFuture().join();
            assertEquals("learning-source", view.rows().getFirst().fields().get("kind"));
            assertFalse(view.rows().getFirst().fields().containsKey("root"));
            final var input = Map.<String, Object>of(
                    "type",
                    "historical",
                    "templateSource",
                    "source-" + template,
                    "session",
                    "old",
                    "historicalUncertaintyAcknowledged",
                    true,
                    "dataPolicy",
                    "private",
                    "modelRef",
                    "$configured/model");
            final var refused = new LinkedHashMap<>(input);
            refused.put("historicalUncertaintyAcknowledged", false);
            final var before = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(
                                    owner,
                                    action(records, BestieManagement.Action.IMPORT, "new", "unknown-optouts", refused))
                            .toCompletableFuture()
                            .join()
                            .status());
            refused.put("historicalUncertaintyAcknowledged", true);
            refused.put("session", "../old");
            assertEquals(
                    "denied",
                    page.mutate(owner, action(records, BestieManagement.Action.IMPORT, "new", "traversal", refused))
                            .toCompletableFuture()
                            .join()
                            .status());
            refused.put("root", "/etc");
            assertEquals(
                    "denied",
                    page.mutate(
                                    owner,
                                    action(records, BestieManagement.Action.IMPORT, "new", "root-injection", refused))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(before, support.journal().snapshot());
            final var command = action(records, BestieManagement.Action.IMPORT, "new", "historical-import", input);
            final var result = page.mutate(owner, command).toCompletableFuture().join();
            assertEquals("imported", result.status(), result.message());
            final var importedId = (String) result.data().get("targetId");
            assertTrue(sources.get(importedId).historical());
            assertFalse(sources.get(importedId).inherited().independentWitness());
            support.clock().set(2000);
            assertEquals(
                    result, page.mutate(owner, command).toCompletableFuture().join());
            final var revoke = action(
                    records,
                    BestieManagement.Action.REVOKE_SOURCE,
                    "source-" + importedId,
                    "revoke-historical",
                    Map.of("purgeControlledCopies", true));
            final var revoked = page.mutate(owner, revoke).toCompletableFuture().join();
            assertEquals("incomplete", revoked.status(), revoked.message());
            final var afterRevoke = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, revoke).toCompletableFuture().join().status());
            assertEquals(afterRevoke, support.journal().snapshot());
            assertEquals("Original transcript remains here\n", Files.readString(root.resolve("old.jsonl")));
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            final var rememberInput = Map.<String, Object>of(
                    "text",
                    "Independent human directive after source revocation",
                    "scope",
                    "owner-global",
                    "dataPolicy",
                    "private",
                    "modelRef",
                    "$configured/model");
            final var remember =
                    action(records, BestieManagement.Action.REMEMBER, "new", "independent-human", rememberInput);
            assertEquals(
                    "saved",
                    page.mutate(owner, remember).toCompletableFuture().join().status());
            assertEquals(
                    "saved",
                    page.mutate(owner, remember).toCompletableFuture().join().status());
            assertTrue(knowledge.current().values().stream().anyMatch(BestieKnowledgeService.Document::humanProtected));
        }
    }

    @Test
    void authenticatedKnowledgeTransportRequiresCapabilityOriginConsentAndExactCurrentRevisions() throws Exception {
        assertTrue(BestieManagement.allowed("knowledge").contains(BestieManagement.Action.REVOKE_SOURCE));
        assertTrue(BestieManagement.Action.REVOKE_SOURCE.destructive());
        assertTrue(BestieManagement.Action.REVOKE_SOURCE.input());
        assertFalse(BestieManagement.Action.REVOKE_SOURCE.paid());
        assertTrue(BestieManagement.Action.ACCEPT.input());
        assertTrue(BestieManagement.Action.REJECT.input());
        try (final var support = new ArtifactTestSupport(directory);
                final var credentials = new BestieAccessCapabilities(support.clock(), Set.of("manage"));
                final var client = HttpClient.newHttpClient()) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority(support),
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            new LearningSources(records, support.mapper()),
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var management = new BestieManagement(Map.of("knowledge", page));
            final var adapter = new BestieManagementEndpoints(
                    management, credentials, new BestieManagement.Owner("owner"), support.mapper());
            final var security = new BestieWebSecurity(credentials, adapter.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var base = "http://127.0.0.1:" + server.port();
                final var token = credentials.pair(credentials.createPairing());
                final var input = Map.<String, Object>of(
                        "type",
                        "markdown",
                        "kind",
                        "MEMORY",
                        "text",
                        "Prefer focused tests",
                        "scope",
                        "owner-global",
                        "applicability",
                        "Tests",
                        "dataPolicy",
                        "private",
                        "modelRef",
                        "$configured/model");
                final var body = new LinkedHashMap<String, Object>(Map.of(
                        "target",
                        "new",
                        "expectedRevision",
                        "0",
                        "targetRevision",
                        "0",
                        "requestId",
                        "authenticated-import",
                        "consent",
                        true,
                        "input",
                        input));
                final var path = "/api/bestie/knowledge/actions/IMPORT";
                assertEquals(
                        401,
                        http(support.mapper(), client, base, path, null, body, base)
                                .statusCode());
                assertEquals(
                        403,
                        http(support.mapper(), client, base, path, token, body, "http://evil.test")
                                .statusCode());
                body.put("consent", false);
                assertEquals(
                        403,
                        http(support.mapper(), client, base, path, token, body, base)
                                .statusCode());
                body.put("consent", true);
                final var forged = new LinkedHashMap<>(input);
                forged.put("root", "/etc");
                body.put("input", forged);
                assertEquals(
                        "denied",
                        BestieConfigurationDocument.parse(
                                        support.mapper(),
                                        http(support.mapper(), client, base, path, token, body, base)
                                                .body())
                                .get("status"));
                assertEquals(0, records.revision());
                body.put("input", input);
                final var imported = http(support.mapper(), client, base, path, token, body, base);
                assertEquals(200, imported.statusCode(), imported.body());
                assertEquals(
                        "imported",
                        BestieConfigurationDocument.parse(support.mapper(), imported.body())
                                .get("status"));
                final var snapshot = support.journal().snapshot();
                support.clock().set(2000);
                assertEquals(
                        imported.body(),
                        http(support.mapper(), client, base, path, token, body, base)
                                .body());
                assertEquals(snapshot, support.journal().snapshot());
                body.put("requestId", "stale-authenticated-import");
                final var stale = http(support.mapper(), client, base, path, token, body, base);
                assertTrue(List.of("denied", "conflict")
                        .contains(BestieConfigurationDocument.parse(support.mapper(), stale.body())
                                .get("status")));
                assertEquals(snapshot, support.journal().snapshot());
                final var read = http(support.mapper(), client, base, "/api/bestie/knowledge", token, null, base);
                assertEquals(200, read.statusCode());
                assertTrue(
                        read.headers().firstValue("cache-control").orElseThrow().contains("no-store"));
                assertEquals(snapshot, support.journal().snapshot());
                final var currentAuthority = authority(support)
                        .resolve("private", "$configured/model", support.clock().instant());
                final var sources = new LearningSources(records, support.mapper());
                final var root = Files.createDirectories(directory.resolve("http-source"))
                        .toRealPath();
                final var source = sources.registerRealSession(
                        "http-source",
                        records.revision(),
                        new LearningSources.Setup("http-root", "owner-config", currentAuthority.policy(), true, false),
                        root,
                        "http-session",
                        "project",
                        LearningSources.Purpose.FOREGROUND,
                        new LearningSources.Exposure(List.of(), List.of(), "http-session", "turn", true));
                final var acceptId = KnowledgeCatalog.claimDigest("http-accept");
                final var rejectId = KnowledgeCatalog.claimDigest("http-reject");
                KnowledgePublicationTestSupport.publish(
                        records,
                        "http-proposals",
                        "http-proposals",
                        new BestieKnowledgeService.Publication(
                                "http-proposals",
                                List.of(
                                        proposal(acceptId, sources.get(source).policy()),
                                        proposal(rejectId, sources.get(source).policy()))),
                        Set.of());
                for (final var action : List.of("ACCEPT", "REJECT")) {
                    final var revision = Long.toString(records.revision());
                    final var review = Map.<String, Object>of(
                            "target",
                            action.equals("ACCEPT") ? acceptId : rejectId,
                            "expectedRevision",
                            revision,
                            "targetRevision",
                            revision,
                            "requestId",
                            "http-" + action,
                            "consent",
                            true,
                            "input",
                            Map.of("dataPolicy", "private", "modelRef", "$configured/model"));
                    final var reviewed = http(
                            support.mapper(),
                            client,
                            base,
                            "/api/bestie/knowledge/actions/" + action,
                            token,
                            review,
                            base);
                    assertEquals(200, reviewed.statusCode(), reviewed.body());
                    assertEquals(
                            action.equals("ACCEPT") ? "accepted" : "rejected",
                            BestieConfigurationDocument.parse(support.mapper(), reviewed.body())
                                    .get("status"));
                    final var afterReview = support.journal().snapshot();
                    support.clock().set(support.clock().instant().toEpochMilli() + 100);
                    assertEquals(
                            reviewed.body(),
                            http(
                                            support.mapper(),
                                            client,
                                            base,
                                            "/api/bestie/knowledge/actions/" + action,
                                            token,
                                            review,
                                            base)
                                    .body());
                    assertEquals(afterReview, support.journal().snapshot());
                }
                final var revision = Long.toString(records.revision());
                final var revoke = Map.<String, Object>of(
                        "target",
                        "source-" + source,
                        "expectedRevision",
                        revision,
                        "targetRevision",
                        revision,
                        "requestId",
                        "http-revoke",
                        "consent",
                        true,
                        "input",
                        Map.of("purgeControlledCopies", false));
                final var revoked = http(
                        support.mapper(),
                        client,
                        base,
                        "/api/bestie/knowledge/actions/REVOKE_SOURCE",
                        token,
                        revoke,
                        base);
                assertEquals(200, revoked.statusCode(), revoked.body());
                assertEquals(
                        "revoked",
                        BestieConfigurationDocument.parse(support.mapper(), revoked.body())
                                .get("status"));
                final var afterRevocation = support.journal().snapshot();
                assertEquals(
                        revoked.body(),
                        http(
                                        support.mapper(),
                                        client,
                                        base,
                                        "/api/bestie/knowledge/actions/REVOKE_SOURCE",
                                        token,
                                        revoke,
                                        base)
                                .body());
                assertEquals(afterRevocation, support.journal().snapshot());
            }
        }
    }

    private HttpResponse<String> http(
            final JsonMapper mapper,
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final Map<String, Object> body,
            final String origin)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path)).header("origin", origin);
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        if (body == null) {
            request.GET();
        } else {
            request.header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.toString(body)));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void revokedSourceFencesReviewAndItsCompletedReplayWithoutBlockingIndependentHumanActions() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var authority = authority(support);
            final var sources = new LearningSources(records, support.mapper());
            final var binding = authority
                    .resolve("private", "$configured/model", support.clock().instant())
                    .policy()
                    .bindings()
                    .getFirst();
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    binding.policyId(), binding.revision(), binding.destinations(), true, true, 5000)));
            final var root =
                    Files.createDirectories(directory.resolve("review-source")).toRealPath();
            final var source = sources.registerRealSession(
                    "register-review-source",
                    records.revision(),
                    new LearningSources.Setup("review-root", "owner-config", policy, true, false),
                    root,
                    "session",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "session", "turn", true));
            final var sourcePolicy = sources.get(source).policy();
            final var acceptId = KnowledgeCatalog.claimDigest("source-pending-accept");
            final var rejectId = KnowledgeCatalog.claimDigest("source-pending-reject");
            KnowledgePublicationTestSupport.publish(
                    records,
                    "source-proposals",
                    "source-proposals",
                    new BestieKnowledgeService.Publication(
                            "source-proposals",
                            List.of(proposal(acceptId, sourcePolicy), proposal(rejectId, sourcePolicy))),
                    Set.of());
            final var page = new BestieKnowledgePage(
                    knowledge,
                    records,
                    support.clock(),
                    authority,
                    new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            sources,
                            () -> {},
                            new BestieOwnedSessionPurge(
                                    records,
                                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()))));
            final var owner = new BestieManagement.Owner("owner");
            final var input = Map.<String, Object>of("dataPolicy", "private", "modelRef", "$configured/model");
            final var noConsent = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REJECT,
                    rejectId,
                    Long.toString(records.revision()),
                    Long.toString(records.revision()),
                    "no-review-consent",
                    false,
                    input);
            final var untouched = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, noConsent).toCompletableFuture().join().status());
            assertEquals(untouched, support.journal().snapshot());
            final var command = action(records, BestieManagement.Action.ACCEPT, acceptId, "accept-source", input);
            assertEquals(
                    "accepted",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            final var revoke = action(
                    records,
                    BestieManagement.Action.REVOKE_SOURCE,
                    "source-" + source,
                    "revoke-review-source",
                    Map.of("purgeControlledCopies", false));
            assertEquals(
                    "revoked",
                    page.mutate(owner, revoke).toCompletableFuture().join().status());
            final var before = support.journal().snapshot();
            assertEquals(
                    "denied",
                    page.mutate(owner, command).toCompletableFuture().join().status());
            assertEquals(
                    "denied",
                    page.mutate(
                                    owner,
                                    action(records, BestieManagement.Action.REJECT, rejectId, "reject-revoked", input))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(before, support.journal().snapshot());
            final var sourceView =
                    page.read(owner, "source-" + source).toCompletableFuture().join();
            assertEquals(true, sourceView.rows().getFirst().fields().get("revoked"));
            final var independent = action(
                    records,
                    BestieManagement.Action.IMPORT,
                    "new",
                    "independent-markdown",
                    Map.of(
                            "type",
                            "markdown",
                            "kind",
                            "MEMORY",
                            "text",
                            "Independent selected Markdown",
                            "scope",
                            "owner-global",
                            "applicability",
                            "Testing",
                            "dataPolicy",
                            "private",
                            "modelRef",
                            "$configured/model"));
            assertEquals(
                    "imported",
                    page.mutate(owner, independent).toCompletableFuture().join().status());
            assertEquals(
                    "imported",
                    page.mutate(owner, independent).toCompletableFuture().join().status());
        }
    }
}
