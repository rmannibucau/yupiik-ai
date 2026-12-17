/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.learning.LearningRouteQualification;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundResources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge.Pending;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** One home and journal, real foreground/tool/descendant/idle/learning/consumer/purge chain.
 * The provider is a TEST-ONLY script, never evidence of model quality or real provider accounting.
 * Foreground exchanges use production-owned HTTP transport lifecycles with in-memory responses;
 * learning uses the real single-attempt transport to an exact-qualified loopback script.
 * Run the fixture in a private filesystem environment (umask 077); unsafe copies remain pending.
 */
@Timeout(240)
class BestieForegroundJoinedJourneyTest {
    private static final String ADVICE = "Read the neighboring test before editing.";
    private static final String PROMPT =
            "For this project, read the neighboring test before editing. Inspect fixture.txt and delegate the"
                    + " inspection.";

    @TempDir
    private Path directory;

    @Test
    void foregroundNestedBtwClosureControllerConsumerAndPurgeRestartShareOneJournal() throws Exception {
        try (final var journey = new Journey()) {
            final var home = Files.createDirectory(directory.resolve("home"));
            final var workspace = Files.createDirectory(directory.resolve("workspace"));
            Files.writeString(workspace.resolve("fixture.txt"), "actual-local-read-marker\n");
            journey.home = home;
            journey.workspace = workspace;
            journey.configure(null);
            String source;
            String document;
            String backupDigest;
            BestieKnowledgeManagementService.Receipt receipt = null;
            Pending pending = null;
            final var intent = new BestieKnowledgeManagementService.OwnerIntent(
                    "joined-purge", "explicit-test-owner-source-purge");
            final var copies = new ArrayList<Path>();
            try (final var runtime = journey.open()) {
                final var mapper = bean(runtime, JsonMapper.class);
                final var records = bean(runtime, KnowledgeRecords.class);
                final var knowledge = bean(runtime, BestieKnowledgeService.class);
                final var store = bean(runtime, FileSessionStore.class);
                final var sources = bean(runtime, LearningSources.class);
                final var controller = bean(runtime, BestieController.class);
                journey.approve(runtime);
                final var policy = journey.policy;
                final var selected = new BestieForegroundSessions.Selection(
                        workspace.toRealPath(),
                        workspace.toString(),
                        journey.destination,
                        policy,
                        "",
                        Set.of(),
                        24000,
                        null,
                        new ChatSettings("local", "literal", null, null),
                        null);
                final var setup = new LearningSources.Setup("foreground", "joined-1", policy, true, false);
                final var frontend = bean(runtime, BestieForegroundFrontend.class);
                final var resources = bean(runtime, BestieForegroundResources.class);
                assertSame(controller, bean(runtime, BestieController.class));
                assertSame(records, bean(runtime, KnowledgeRecords.class));
                assertEquals(0, journey.requests.get());
                try (final var attachment = frontend.open(
                        new BestieForegroundFrontend.Admission(setup, selected, null), null, output(), input())) {
                    journey.root = attachment.id();
                    final var pinId = (String) records.latest("foreground-runtime", attachment.id(), Map.class)
                            .orElseThrow()
                            .get("pin");
                    final var oldPin = knowledge.loadPin(pinId);
                    assertTrue(oldPin.documents().isEmpty());
                    final var oldConsumer = bean(runtime, BestieKnowledgeAdapter.class)
                            .bind(oldPin, workspace, attachment.id(), "old", policy, null);
                    final var main = attachment.submit(PROMPT, () -> false).toCompletableFuture();
                    journey.beforeMainRelease(() -> {
                        journey.mainEntered.get(15, TimeUnit.SECONDS);
                        assertFalse(resources.allResourcesTerminated(attachment.id(), 1));
                        final var deferred = controller.tick().learning();
                        assertEquals("not-due", deferred.status());
                        assertEquals(0, deferred.calls(), "Busy foreground cannot consume or execute learning");
                        assertNotNull(new CoordinatorRecords(bean(runtime, BestieJournal.class), mapper)
                                .read()
                                .state()
                                .schedules()
                                .get("@learning")
                                .pendingOccurrence());
                        assertTrue(journey.sent.isEmpty());
                        final var side = attachment
                                .ask(
                                        "Explicit human BTW: read fixture.txt while the main inspection is running.",
                                        () -> false)
                                .toCompletableFuture();
                        assertEquals(
                                "Separate side answer.",
                                side.get(15, TimeUnit.SECONDS).text());
                        assertFalse(main.isDone(), "Side actually completed while main is held at its provider call");
                        assertThrows(
                                IllegalStateException.class,
                                () -> attachment.submit("No hidden queued work", () -> false));
                        assertFalse(resources.allResourcesTerminated(attachment.id(), 1));
                    });
                    assertTrue(main.get(150, TimeUnit.SECONDS));
                    assertTrue(
                            resources.allResourcesTerminated(attachment.id(), 1),
                            "Production verifier, not a fixture Boolean");
                    assertEquals(oldPin, knowledge.loadPin(pinId));
                    assertEquals(4, journey.rootRounds.get());
                    assertEquals(3, journey.childRounds.get());
                    assertEquals(1, journey.leafRounds.get());
                    assertEquals(2, journey.sideRounds.get());
                    assertEquals(
                            4,
                            journey.openHistoryWitnesses.get(),
                            "Live append descriptors witnessed during child and leaf calls");
                    assertEquals(10, journey.requests.get());
                    assertEquals(10, journey.closedClients.get(), "Every in-memory private client was actually closed");
                    final var accounted = journey.usageEvents.stream()
                            .filter(event -> attachment.id().equals(event.sessionId()))
                            .map(AgentEvent.UsageUpdated::usage)
                            .max(Comparator.comparingInt(Usage::totalTokens))
                            .orElseThrow();
                    assertEquals(
                            20, accounted.promptTokens(), "All ten synthetic root/descendant/BTW requests, once each");
                    assertEquals(30, accounted.completionTokens());
                    assertEquals(50, accounted.totalTokens());
                    final var histories = sources.all();
                    source = histories.stream()
                            .filter(s -> s.session().equals(attachment.id()))
                            .findFirst()
                            .orElseThrow()
                            .id();
                    final var descendants = histories.stream()
                            .filter(s -> s.purpose() == LearningSources.Purpose.SUBAGENT)
                            .toList();
                    assertEquals(3, descendants.size(), "Actual child, grandchild and BTW histories");
                    final var rootMessages = store.load(attachment.id());
                    assertTrue(rootMessages.stream()
                            .anyMatch(m -> "root-read".equals(m.toolCallId())
                                    && m.content().toString().contains("actual-local-read-marker")));
                    assertFalse(rootMessages.stream().anyMatch(m -> "side-read".equals(m.toolCallId())));
                    for (final var child : descendants) {
                        assertFalse(child.boundaries().isEmpty());
                        assertFalse(child.inherited().independentWitness());
                        assertTrue(records.latest("child-transcript-closed", child.session(), Map.class)
                                .isPresent());
                        assertTrue(store.load(child.session()).stream().anyMatch(m -> "assistant".equals(m.role())));
                        assertNoOpenDescriptor(store.path(child.session()));
                    }
                    assertTrue(attachment
                            .submit("Yes, use that.", () -> false)
                            .toCompletableFuture()
                            .get(30, TimeUnit.SECONDS));
                    // Wall-clock quiet time is source eligibility only, never termination evidence.
                    for (final var registered : sources.all()) {
                        Files.setLastModifiedTime(
                                store.path(registered.session()),
                                FileTime.from(journey.clock.instant().minus(Duration.ofHours(1))));
                    }
                    final var result = controller.tick();
                    assertTrue(result.learning().calls() > 0, result.toString());
                    assertNull(journey.serverFailure.get());
                    final var learned = knowledge.current().values().stream()
                            .filter(d -> d.body().equals(ADVICE))
                            .findFirst()
                            .orElseThrow(() -> new IllegalStateException(
                                    "No candidate; tick=" + result + "; chunks=" + mapper.toString(journey.supplied)));
                    document = learned.id();
                    assertEquals(BestieKnowledgeService.State.ACTIVE, learned.state());
                    assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, learned.qualification());
                    assertFalse(learned.humanProtected());
                    assertTrue(oldConsumer.skills(workspace).isEmpty());
                    assertEquals(oldPin, knowledge.loadPin(pinId), "Old live foreground does not repin on publication");
                    final var assessed = records.readEntries("learner-assessed", BestieLearningService.Assessed.class)
                            .values();
                    assertEquals(journey.sent.size(), assessed.size());
                    assertTrue(
                            assessed.stream()
                                    .anyMatch(a -> a.chunk().sourceId().equals(source)
                                            && a.chunk().evidence().stream()
                                                    .anyMatch(e -> e.text().contains("Yes, use that."))
                                            && a.chunk().context().stream()
                                                    .anyMatch(e -> e.text().contains(PROMPT))),
                            "Positive candidate uses actual human confirmation plus its current human antecedent");
                    final var registeredRoot = sources.all().stream()
                            .filter(s -> s.id().equals(source))
                            .findFirst()
                            .orElseThrow();
                    assertTrue(registeredRoot.boundaries().containsKey(LearningSources.recordDigest("user", PROMPT)));
                    assertTrue(registeredRoot
                            .boundaries()
                            .containsKey(LearningSources.recordDigest("user", "Yes, use that.")));
                    for (final var assessment : assessed) {
                        assertTrue(journey.supplied.contains(assessment.chunk()));
                        assertNotNull(knowledge.publication(assessment.chunk().assessmentKey()));
                    }
                    assertTrue(bean(runtime, BestieJournal.class)
                            .snapshot()
                            .entries()
                            .containsAll(records.entries("learner-assessed")));
                    // A NEW actual production foreground runtime, not just a hand-created pin.
                    journey.expectedSkill = document;
                    try (final var fresh = frontend.open(
                            new BestieForegroundFrontend.Admission(setup, selected, null), null, output(), input())) {
                        assertTrue(fresh.submit("Consume the new compatible runtime snapshot.", () -> false)
                                .toCompletableFuture()
                                .get(90, TimeUnit.SECONDS));
                        final var freshPinId = (String) records.latest("foreground-runtime", fresh.id(), Map.class)
                                .orElseThrow()
                                .get("pin");
                        final var freshPin = knowledge.loadPin(freshPinId);
                        assertNotEquals(pinId, freshPinId);
                        assertTrue(freshPin.documents().stream().anyMatch(d -> d.id().equals(document)));
                        final var bound = bean(runtime, BestieKnowledgeAdapter.class)
                                .bind(freshPin, workspace, fresh.id(), "fresh", policy, null);
                        assertTrue(bound.skill(document, workspace).contains(ADVICE));
                        journey.freshConsumer = bound;
                        assertTrue(resources.allResourcesTerminated(fresh.id(), 1));
                    }
                    assertEquals(0, controller.tick().learning().calls(), "New consumer does not implicitly extract");
                    // Copies contain only actual runtime-produced transcripts, not manufactured child messages.
                    for (final var registered : sources.all()) {
                        final var file = store.path(registered.session());
                        copies.add(file);
                        final var copy = Path.of(file + ".bak");
                        Files.copy(file, copy);
                        copies.add(copy);
                    }
                }
                final var journal = bean(runtime, BestieJournal.class);
                final var dependencies = Set.copyOf(records.entries("learning-source").stream()
                        .filter(e -> e.entityId().equals(source))
                        .flatMap(e -> e.digests().stream())
                        .toList());
                final var backup = journal.createBackup(
                        "joined-before-purge",
                        records.revision(),
                        "joined-before-purge",
                        dependencies,
                        journey.clock.instant(),
                        RetentionRules.defaults(),
                        null);
                backupDigest = backup.digests().getFirst();
                final var management = bean(runtime, BestieKnowledgeManagementService.class);
                assertFalse(
                        records.entries("invocation-cleanup").isEmpty(),
                        "Real production event persistence must publish non-content cleanup lineage");
                assertFalse(
                        store.subagentInvocations(journey.root).isEmpty(),
                        "Do not suppress real invocation persistence to qualify purge");
                // Extra controlled representations of the already closed, actually executed histories.
                // Keep the original ten transcript/backup copies and all preceding execution assertions.
                for (final var file : List.copyOf(copies)) {
                    if (file.toString().endsWith(".bak")) {
                        continue;
                    }
                    final var compressed = Path.of(file + ".gz");
                    try (final var output = new GZIPOutputStream(Files.newOutputStream(compressed))) {
                        Files.copy(file, output);
                    }
                    final var compressedBackup = Path.of(file + ".gz.bak");
                    Files.copy(compressed, compressedBackup);
                    final var temporary = Path.of(file + ".tmp--42");
                    Files.copy(file, temporary);
                    final var staging = Path.of(file + ".redact-" + UUID.randomUUID());
                    Files.writeString(staging, "partial selected private event staging");
                    copies.addAll(List.of(compressed, compressedBackup, temporary, staging));
                }
                assertEquals(
                        30, copies.size(), "25 complete representations plus five partial filtered staging copies");
                try {
                    receipt = management.revokeSource(intent, records.revision(), source, true);
                    assertEquals("revoke-source", receipt.operation());
                } catch (final Pending failure) {
                    pending = failure;
                    assertTrue(records.entries("knowledge-management-receipt").isEmpty());
                    final var rootFile = store.path(journey.root);
                    assertTrue(
                            Files.readString(rootFile)
                                    .lines()
                                    .map(line -> mapper.fromString(Map.class, line))
                                    .anyMatch(row -> row.containsKey("event") && !row.containsKey("role")),
                            "Keep the actual runtime event that exposed the unsupported physical representation");
                    final var key = (String) records.latest("foreground-transcript-owner", journey.root, Map.class)
                            .orElseThrow()
                            .get("directoryKey");
                    final var unsupported = assertThrows(
                            IOException.class, () -> store.redactClosedSession(journey.root, key, Set.of()));
                    assertEquals("Unresolved transcript event exposure", unsupported.getMessage());
                }
                assertThrows(RuntimeException.class, () -> journey.freshConsumer.checkActive());
                assertTrue(knowledge.current().isEmpty());
                if (pending == null) {
                    for (final var copy : copies) {
                        if (Files.exists(copy)) {
                            try (final var input = Files.newInputStream(copy);
                                    final var decoded =
                                            copy.getFileName().toString().contains(".gz")
                                                    ? new GZIPInputStream(input)
                                                    : input) {
                                assertEquals(0, decoded.readAllBytes().length, copy.toString());
                            }
                        }
                    }
                } else {
                    assertTrue(Files.size(store.path(journey.root)) > 0, "Pending is NOT physical erasure");
                }
                assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(backupDigest));
                journal.checkpoint();
            }
            try (final var restarted = journey.open()) {
                final var records = bean(restarted, KnowledgeRecords.class);
                final var journal = bean(restarted, BestieJournal.class);
                assertTrue(
                        bean(restarted, BestieKnowledgeService.class).current().isEmpty());
                if (pending == null) {
                    assertEquals(
                            receipt,
                            bean(restarted, BestieKnowledgeManagementService.class)
                                    .revokeSource(intent, 0, source, true));
                } else {
                    final var pendingSource = source;
                    assertThrows(
                            Pending.class,
                            () -> bean(restarted, BestieKnowledgeManagementService.class)
                                    .revokeSource(intent, records.revision(), pendingSource, true));
                    assertTrue(records.entries("knowledge-management-receipt").isEmpty());
                }
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> journal.restoreBackup(
                                records.revision(), backupDigest, journey.clock.instant(), RetentionRules.defaults()));
                if (pending == null) {
                    for (final var copy : copies) {
                        if (Files.exists(copy)) {
                            try (final var input = Files.newInputStream(copy);
                                    final var decoded =
                                            copy.getFileName().toString().contains(".gz")
                                                    ? new GZIPInputStream(input)
                                                    : input) {
                                assertEquals(0, decoded.readAllBytes().length, copy.toString());
                            }
                        }
                    }
                }
                final var sent = journey.sent.size();
                assertEquals(
                        0,
                        bean(restarted, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
                assertEquals(sent, journey.sent.size());
                Files.writeString(
                        directory.resolve("joined-receipt-summary.json"),
                        bean(restarted, JsonMapper.class)
                                .toString(Map.ofEntries(
                                        Map.entry(
                                                "status",
                                                pending == null
                                                        ? "qualified-local-script-only"
                                                        : "NOT-QUALIFIED-physical-purge-pending"),
                                        Map.entry("home", journey.home.toString()),
                                        Map.entry("source", source),
                                        Map.entry("document", document),
                                        Map.entry("foregroundDispatches", journey.requests.get()),
                                        Map.entry("privateClientsClosed", journey.closedClients.get()),
                                        Map.entry("rootRounds", journey.rootRounds.get()),
                                        Map.entry("childRounds", journey.childRounds.get()),
                                        Map.entry("leafRounds", journey.leafRounds.get()),
                                        Map.entry("btwRounds", journey.sideRounds.get()),
                                        Map.entry("realHistoryDescriptorWitnesses", journey.openHistoryWitnesses.get()),
                                        Map.entry("learningDispatches", journey.sent.size()),
                                        Map.entry("exactWireQualifications", journey.qualified.size()),
                                        Map.entry("transcriptAndBackupCopies", copies.size()),
                                        Map.entry("restartExtractionCalls", 0),
                                        Map.entry("managementCompleted", pending == null),
                                        Map.entry("backend", "TEST-ONLY-provider-free-local-script"))));
            }
            System.out.println(Files.readString(directory.resolve("joined-receipt-summary.json")));
            if (pending != null) {
                throw new AssertionError(
                        "JOINED JOURNEY NOT QUALIFIED: trusted invocation lineage or controlled-copy cleanup is"
                                + " unresolved. Exclusion/backup/restart fences passed, but physical transcript/backup"
                                + " erasure and a completed management receipt remain unproven.",
                        pending);
            }
        }
    }

    @Test
    void failureBeforeNormalReleasePreservesFailureAndAllowsCleanup() throws Exception {
        try (final var journey = new Journey()) {
            final var executor = Executors.newSingleThreadExecutor();
            final var cleaned = new AtomicBoolean();
            final var original = new AssertionError("Failure before normal main release");
            try {
                final var provider = executor.submit(() -> {
                    journey.mainEntered.complete(null);
                    journey.mainRelease.join();
                });
                journey.mainEntered.get(5, TimeUnit.SECONDS);
                assertTimeout(Duration.ofSeconds(5), () -> {
                    final var observed = assertThrows(AssertionError.class, () -> {
                        try (final AutoCloseable cleanup = () -> {
                            // Guard before graceful close: even the broken fixture is safely reapable.
                            assertTrue(journey.mainRelease.isDone(), "Main must be released before cleanup");
                            executor.close();
                            cleaned.set(true);
                        }) {
                            assertNotNull(cleanup, "Cleanup guard owns the executor shutdown");
                            journey.beforeMainRelease(() -> {
                                throw original;
                            });
                        }
                    });
                    assertSame(original, observed);
                    assertEquals(0, observed.getSuppressed().length);
                    assertTrue(cleaned.get(), "Graceful cleanup completed despite the original failure");
                    assertTrue(provider.isDone());
                    assertTrue(executor.isTerminated());
                });
            } finally {
                // Independent rescue for the negative control; never leave an uninterruptible worker behind.
                journey.mainRelease.complete(null);
                executor.close();
            }
        }
    }

    @FunctionalInterface
    private interface MainChecks {
        void run() throws Exception;
    }

    private final class Journey implements AutoCloseable {
        private final MutableClock clock = new MutableClock();
        private Path home;
        private Path workspace;
        private RuntimeContainer current;
        private KnowledgePolicy policy;
        private KnowledgePolicy.Destination destination;
        private String root;
        private String expectedSkill;
        private BestieKnowledgeAdapter.BoundAccess freshConsumer;
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicInteger closedClients = new AtomicInteger();
        private final AtomicInteger rootRounds = new AtomicInteger();
        private final AtomicInteger childRounds = new AtomicInteger();
        private final AtomicInteger leafRounds = new AtomicInteger();
        private final AtomicInteger sideRounds = new AtomicInteger();
        private final AtomicInteger openHistoryWitnesses = new AtomicInteger();
        private final CompletableFuture<Void> mainEntered = new CompletableFuture<>();
        private final CompletableFuture<Void> mainRelease = new CompletableFuture<>();
        private final List<byte[]> qualified = new CopyOnWriteArrayList<>();
        private final List<byte[]> sent = new CopyOnWriteArrayList<>();
        private final List<BestieLearningService.Chunk> supplied = new CopyOnWriteArrayList<>();
        private final List<AgentEvent.UsageUpdated> usageEvents = new CopyOnWriteArrayList<>();
        private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        private final java.util.concurrent.ExecutorService serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer server;

        private Journey() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(serverExecutor);
            server.createContext("/chat/completions", exchange -> {
                try {
                    final var body = exchange.getRequestBody().readAllBytes();
                    sent.add(body);
                    assertArrayEquals(qualified.get(sent.size() - 1), body);
                    final var mapper = bean(current, JsonMapper.class);
                    final var wire = mapper.fromString(Map.class, new String(body, StandardCharsets.UTF_8));
                    final var text = (String) ((Map<?, ?>) ((List<?>) wire.get("messages")).get(1)).get("content");
                    final var chunk = mapper.fromString(
                            BestieLearningService.Chunk.class,
                            text.substring("Evidence:\n".length(), text.indexOf("\nCatalog context:\n")));
                    supplied.add(chunk);
                    // Only real human foreground evidence with antecedent context can propose the skill.
                    final var candidate = !chunk.context().isEmpty()
                            && chunk.evidence().stream().anyMatch(e -> e.text().contains("Yes, use that."));
                    final var drafts = candidate
                            ? List.of(new BestieLearningService.Draft(
                                    BestieKnowledgeService.Kind.SKILL,
                                    ADVICE,
                                    "Inspecting this project",
                                    List.of(chunk.evidence().stream()
                                            .filter(e -> e.text().contains("Yes, use that."))
                                            .findFirst()
                                            .orElseThrow()
                                            .id()),
                                    "independent",
                                    false))
                            : List.<BestieLearningService.Draft>of();
                    final var output = mapper.toString(
                            new BestieLearningService.Output(drafts, candidate ? "candidate" : "insufficient-context"));
                    final var response = mapper.toString(Map.of(
                                    "id",
                                    "test-only",
                                    "model",
                                    "literal",
                                    "choices",
                                    List.of(Map.of(
                                            "index",
                                            0,
                                            "message",
                                            Map.of("role", "assistant", "content", output),
                                            "finish_reason",
                                            "stop")),
                                    "usage",
                                    Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)))
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (final var out = exchange.getResponseBody()) {
                        out.write(response);
                    }
                } catch (final Throwable failure) {
                    serverFailure.set(failure);
                    exchange.close();
                }
            });
            server.start();
        }

        private String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions";
        }

        private void configure(final String fingerprint) throws IOException {
            Files.writeString(
                    home.resolve("configuration.json"),
                    """
                    {"workingDir":"%s","projectDir":"%s","mode":"PLAN",
                     "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                     "llm":{"maxIterations":8},"memory":{"mode":"AUTO"},"skills":{"enabled":true,"exclusiveRoots":true,"roots":[]},
                     "subagents":{"enabled":true,"maxConcurrent":3,"maxIterations":8},
                     "slashcommands":{"btw":{"tools":true,"recall":0,"maxTokens":128}},
                     "provider":{"providers":[{"id":"local","model":"literal","baseUrl":"%s","api":"COMPLETIONS",
                       "apiKey":"","contextWindow":32000,"outputTokens":1024,"timeoutSeconds":10,"maxConcurrent":4,"subagents":{"maxDepth":2}}]},
                     "bestie":{"execution":{"tempRoot":"%s","foregroundTools":["read","spawn_subagent","check_subagents","list_subagent_options"]},
                       "learning":{"enabled":true,"publication":"automatic","modelRef":"$local/literal","budgetTimezone":"UTC",
                       "schedule":{"enabled":true,"trigger":{"type":"interval","anchor":"2026-11-28T00:00:00Z","interval":"PT1H"}},
                       "limits":{"maxAttempts":16,"maxInputTokens":8192,"maxOutputTokens":1024,"maxDailyAttempts":64,
                       "maxDailyInputTokens":1000000,"maxDailyOutputTokens":1000000,"maxDailyMicros":1000000%s}}}}
                    """.formatted(
                                    workspace,
                                    workspace,
                                    endpoint(),
                                    directory.resolve("scratch"),
                                    fingerprint == null
                                            ? ""
                                            : ",\"priceUpperBound\":{\"modelRef\":\"$local/literal\",\"providerFingerprint\":\""
                                                    + fingerprint
                                                    + "\",\"currency\":\"USD\",\"maximumMicrosPerToken\":1,\"validUntil\":\"2026-12-05T00:00:00Z\"}"));
        }

        private RuntimeContainer open() {
            final var args = List.of(
                    "bestie",
                    "controller",
                    "--storageHome",
                    home.toString(),
                    "--bestie-execution-tempRoot",
                    directory.resolve("scratch").toString());
            current = ConfiguringContainer.of()
                    .register(new TestStandardStreams())
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class,
                            LearningRouteQualification.class,
                            () -> (provider, model, flavor, bytes) -> {
                                assertEquals(endpoint(), provider.baseUrl());
                                assertEquals("local", provider.id());
                                assertEquals("literal", model);
                                assertEquals(ApiFlavor.COMPLETIONS, flavor);
                                final var mapper = bean(current, JsonMapper.class);
                                assertEquals(
                                        bean(current, BestieLearningSettings.class)
                                                .review()
                                                .providerFingerprint(),
                                        BestieLearningSettings.fingerprint(provider, mapper));
                                final var wire =
                                        mapper.fromString(Map.class, new String(bytes, StandardCharsets.UTF_8));
                                assertEquals(false, wire.get("stream"));
                                assertFalse(wire.containsKey("tools"));
                                assertEquals(1024, ((Number) wire.get("max_tokens")).intValue());
                                qualified.add(bytes.clone());
                                return new LearningRouteQualification.Bounds(
                                        "TEST-ONLY-joined-loopback-literal-no-hidden-context",
                                        6000,
                                        1024,
                                        LearningRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                            }))
                    .register(new FusionModule() {
                        @Override
                        public java.util.stream.Stream<FusionListener<?>> listeners() {
                            return java.util.stream.Stream.of(new FusionListener<AgentEvent.UsageUpdated>() {
                                @Override
                                public java.lang.reflect.Type eventType() {
                                    return AgentEvent.UsageUpdated.class;
                                }

                                @Override
                                public void onEvent(
                                        final RuntimeContainer runtime, final AgentEvent.UsageUpdated event) {
                                    usageEvents.add(event);
                                }
                            });
                        }

                        @Override
                        public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                            return (runtime, bean) -> {
                                if (bean.type() == Clock.class) {
                                    return new ProvidedInstanceBean<>(DefaultScoped.class, Clock.class, () -> clock);
                                }
                                if (bean.type() == ChatClient.class) {
                                    return new ProvidedInstanceBean<>(
                                            DefaultScoped.class,
                                            ChatClient.class,
                                            () ->
                                                    new ChatClient(
                                                            bean(runtime, CodingAgentConfiguration.class),
                                                            bean(runtime, JsonMapper.class),
                                                            bean(runtime, ProviderManager.class),
                                                            clock,
                                                            null) {
                                                        @Override
                                                        public ChatClient forForegroundClient(
                                                                final ExtendedHttpClient transport) {
                                                            return new ChatClient() {
                                                                @Override
                                                                public Message stream(
                                                                        final ChatCompletionRequest request,
                                                                        final Consumer<PauseEvent> pauses,
                                                                        final Consumer<LlmStreamEvent> deltas,
                                                                        final BooleanSupplier cancelled) {
                                                                    final var response = respond(request);
                                                                    deltas.accept(new LlmStreamEvent.End(
                                                                            "stop",
                                                                            new io.yupiik.llm.client.model.Usage(
                                                                                    2L, 3L, 5L),
                                                                            null));
                                                                    return response;
                                                                }

                                                                @Override
                                                                public ChatResult chat(
                                                                        final ChatCompletionRequest request,
                                                                        final Consumer<PauseEvent> pauses,
                                                                        final BooleanSupplier cancelled) {
                                                                    return new ChatResult(
                                                                            respond(request), new Usage(2, 3, 5));
                                                                }

                                                                @Override
                                                                public void close() {
                                                                    closedClients.incrementAndGet();
                                                                    super.close();
                                                                }
                                                            };
                                                        }
                                                    });
                                }
                                return bean;
                            };
                        }
                    })
                    .start();
            return current;
        }

        private void beforeMainRelease(final MainChecks checks) throws Exception {
            try {
                checks.run();
            } finally {
                // Release before attachment/runtime cleanup, including failed assertions and timed-out BTW waits.
                mainRelease.complete(null);
            }
        }

        private void approve(final RuntimeContainer runtime) throws IOException {
            final var settings = bean(runtime, BestieLearningSettings.class);
            configure(settings.review().providerFingerprint());
            final var authorization = settings.authorization();
            assertNotNull(authorization);
            destination = authorization.destination();
            bean(runtime, BestieLearningAuthority.class)
                    .authorize(
                            "joined-consent",
                            bean(runtime, KnowledgeRecords.class).revision(),
                            "explicit-test-owner-learning-consent",
                            authorization,
                            clock.instant().plus(Duration.ofHours(12)));
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "joined-owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    clock.instant().plus(Duration.ofDays(2)).toEpochMilli())));
        }

        private Message respond(final ChatCompletionRequest request) {
            try {
                return scriptedResponse(request);
            } catch (final AssertionError failure) {
                throw new IllegalStateException(
                        "TEST-ONLY script rejected request for " + request.sessionId() + ": " + request.messages(),
                        failure);
            }
        }

        private Message scriptedResponse(final ChatCompletionRequest request) {
            requests.incrementAndGet();
            assertEquals(new ChatSettings("local", "literal", null, null), request.settings());
            assertEquals("literal", request.model());
            assertTrue(request.maxTokens() == null || (request.maxTokens() > 0 && request.maxTokens() <= 1024));
            assertEquals(
                    1024,
                    bean(current, CodingAgentConfiguration.class)
                            .provider()
                            .providers()
                            .getFirst()
                            .outputTokens());
            final var mapper = bean(current, JsonMapper.class);
            final var registry = bean(current, SubagentRegistry.class);
            if (request.sessionId().startsWith("btw-")) {
                assertTrue(request.messages().stream().anyMatch(m -> PROMPT.equals(m.content())));
                assertEquals(
                        Set.of("read"),
                        Set.copyOf(request.tools().stream()
                                .map(t -> t.function().name())
                                .toList()));
                if (sideRounds.incrementAndGet() == 1) {
                    return call("side-read", "read", Map.of("path", "fixture.txt", "limit", 2), mapper);
                }
                assertTrue(request.messages().stream()
                        .anyMatch(m -> "side-read".equals(m.toolCallId())
                                && m.content().toString().contains("actual-local-read-marker")));
                return Message.assistant("Separate side answer.", List.of());
            }
            if (request.messages().stream()
                    .anyMatch(m -> "user".equals(m.role())
                            && m.content() != null
                            && m.content().toString().contains("joined-leaf-task"))) {
                witnessOpenHistory();
                leafRounds.incrementAndGet();
                assertTrue(request.tools().isEmpty());
                return Message.assistant("Leaf inspection complete.", List.of());
            }
            if (request.messages().stream()
                    .anyMatch(m -> "user".equals(m.role())
                            && m.content() != null
                            && m.content().toString().contains("joined-child-task"))) {
                witnessOpenHistory();
                return switch (childRounds.incrementAndGet()) {
                    case 1 ->
                        call(
                                "leaf-spawn",
                                "spawn_subagent",
                                Map.of("task", "joined-leaf-task", "tools", List.of()),
                                mapper);
                    case 2 ->
                        call(
                                "leaf-collect",
                                "check_subagents",
                                Map.of(
                                        "action",
                                        "collect",
                                        "max_wait_ms",
                                        "120000",
                                        "subagent_id",
                                        registry.listAll(request.sessionId())
                                                .getFirst()
                                                .id()),
                                mapper);
                    default -> {
                        assertTrue(request.messages().stream()
                                .anyMatch(m -> "tool".equals(m.role())
                                        && m.content().toString().contains("Leaf inspection complete.")));
                        yield Message.assistant("Child inspection complete.", List.of());
                    }
                };
            }
            if (!request.sessionId().equals(root)) {
                assertNotNull(expectedSkill);
                assertTrue(
                        request.messages().getFirst().content().toString().contains(expectedSkill),
                        "New production prompt consumes published skill catalog");
                return Message.assistant("New pin consumed.", List.of());
            }
            return switch (rootRounds.incrementAndGet()) {
                case 1 -> {
                    mainEntered.complete(null);
                    mainRelease.join();
                    yield call("root-read", "read", Map.of("path", "fixture.txt", "limit", 2), mapper);
                }
                case 2 -> {
                    assertTrue(request.messages().stream()
                            .anyMatch(m -> "root-read".equals(m.toolCallId())
                                    && m.content().toString().contains("actual-local-read-marker")));
                    yield call(
                            "child-spawn",
                            "spawn_subagent",
                            Map.of("task", "joined-child-task", "tools", List.of("spawn_subagent", "check_subagents")),
                            mapper);
                }
                case 3 ->
                    call(
                            "child-collect",
                            "check_subagents",
                            Map.of(
                                    "action",
                                    "collect",
                                    "max_wait_ms",
                                    "120000",
                                    "subagent_id",
                                    registry.listAll(request.sessionId())
                                            .getFirst()
                                            .id()),
                            mapper);
                default -> {
                    assertTrue(
                            request.messages().stream()
                                    .anyMatch(m -> "tool".equals(m.role())
                                            && m.content().toString().contains("Child inspection complete.")),
                            () -> request.messages().toString());
                    yield Message.assistant("Inspection complete. " + ADVICE, List.of());
                }
            };
        }

        @Override
        public void close() {
            mainRelease.complete(null);
            server.stop(0);
            serverExecutor.close();
            assertNull(serverFailure.get());
        }

        private void witnessOpenHistory() {
            final var sessions = bean(current, FileSessionStore.class).dir();
            try (final var descriptors = Files.list(Path.of("/proc/self/fd"))) {
                assertTrue(
                        descriptors.anyMatch(fd -> {
                            try {
                                final var target = Files.readSymbolicLink(fd);
                                return target.startsWith(sessions)
                                        && target.toString().endsWith(".jsonl");
                            } catch (final IOException closedDuringInspection) {
                                return false;
                            }
                        }),
                        "Actual child history owns an open local transcript descriptor during execution");
                openHistoryWitnesses.incrementAndGet();
            } catch (final IOException unavailable) {
                throw new java.io.UncheckedIOException(unavailable);
            }
        }
    }

    private static Message call(
            final String id, final String name, final Map<String, ?> arguments, final JsonMapper mapper) {
        return Message.assistant(
                "Scripted protocol step.",
                List.of(new ToolCall(id, "function", new ToolCall.FunctionCall(name, mapper.toString(arguments)), 0)));
    }

    private static <T> T bean(final RuntimeContainer runtime, final Class<T> type) {
        try (final var handle = runtime.lookup(type)) {
            return handle.instance();
        }
    }

    private static ShellFrontend output() {
        return (ShellFrontend) Proxy.newProxyInstance(
                ShellFrontend.class.getClassLoader(),
                new Class<?>[] {ShellFrontend.class},
                (proxy, method, args) -> null);
    }

    private static ShellIO input() {
        return (ShellIO) Proxy.newProxyInstance(
                ShellIO.class.getClassLoader(), new Class<?>[] {ShellIO.class}, (proxy, method, args) -> {
                    if (method.getName().equals("confirm")) {
                        return CompletableFuture.completedStage(false);
                    }
                    return null;
                });
    }

    private static void assertNoOpenDescriptor(final Path transcript) throws IOException {
        try (final var descriptors = Files.list(Path.of("/proc/self/fd"))) {
            assertFalse(
                    descriptors.anyMatch(fd -> {
                        try {
                            return Files.readSymbolicLink(fd).equals(transcript);
                        } catch (final IOException closedDuringInspection) {
                            return false;
                        }
                    }),
                    "Child history append descriptor must be physically closed: " + transcript);
        }
    }

    private static final class MutableClock extends Clock {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.parse("2026-11-28T00:00:00Z");
        }
    }
}
