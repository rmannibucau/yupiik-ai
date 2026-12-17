/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieOwnedSessionPurgeTest {
    @TempDir
    Path home;

    private final Instant now = Instant.ofEpochMilli(100);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("fixture", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, 100000)));

    @Test
    void derivedOwnedTextStaysHonestlyPendingAfterExclusionsAndRestart() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, support.mapper());
            final var item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction("human", "Prefer narrow tests.", "project"),
                            policy,
                            destination,
                            now)
                    .itemId();
            final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(item), 24000, now);
            final var root = Files.createDirectory(home.resolve("sessions"));
            final var file = root.resolve("owned.jsonl");
            final var bytes = "{\"role\":\"user\",\"content\":\"unrelated\"}\n"
                    + "{\"role\":\"assistant\",\"content\":\"Derived advice\"}\n";
            Files.writeString(file, bytes);
            final var source = sources.registerRealSession(
                    "register",
                    records.revision(),
                    setup(),
                    root,
                    "owned",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    empty("owned"));
            final var digest = LearningSources.recordDigest("assistant", "Derived advice");
            sources.exposure(
                    "exposure",
                    records.revision(),
                    source,
                    digest,
                    new LearningSources.Exposure(
                            List.of(item + "@" + pin.catalogRevision()), List.of(), "owned", "turn", false),
                    policy);
            final var exposureEntry = records.entries("learning-source").getLast();
            // An import may share the same physical root. Neither registration nor path grants deletion.
            sources.importHistorical(
                    "import",
                    records.revision(),
                    new LearningSources.Setup("import-root", "1", policy, true, true),
                    root,
                    "owned",
                    "project");
            final var callbacks = new AtomicInteger();
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var management = new BestieKnowledgeManagementService(
                    records,
                    knowledge,
                    sources,
                    callbacks::incrementAndGet,
                    new BestieOwnedSessionPurge(records, gate));
            final var owner = new BestieKnowledgeManagementService.OwnerIntent("forget", "owner-forget");
            final var failure =
                    assertThrows(IllegalStateException.class, () -> management.forget(owner, records.revision(), item));
            assertTrue(failure.getMessage().contains("pending"));
            assertEquals(1, callbacks.get(), "The report cleanup callback is retained even on transcript refusal");
            assertFalse(records.available(exposureEntry), "Privacy exclusions must win over cleanup refusal");
            assertThrows(RuntimeException.class, () -> knowledge.loadPin(pin.id()));
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
            assertEquals(bytes, Files.readString(file));
            final var manifests =
                    records.readEntries("owned-session-purge-manifest", BestieOwnedSessionPurge.Manifest.class);
            assertEquals(1, manifests.size());
            assertTrue(manifests.values().iterator().next().locators().stream()
                    .anyMatch(locator -> locator.sourceId().equals(source)
                            && locator.recordDigests().contains(digest)));
            final var serialized =
                    support.mapper().toString(manifests.values().iterator().next());
            assertFalse(serialized.contains("Derived advice"));
            assertFalse(serialized.contains("Prefer narrow tests."));
            assertFalse(serialized.contains(root.toString()));
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var restarted = new BestieKnowledgeManagementService(
                    restored,
                    new BestieKnowledgeService(restored),
                    new LearningSources(restored, support.mapper()),
                    callbacks::incrementAndGet,
                    new BestieOwnedSessionPurge(
                            restored,
                            new ServiceAdmissionGate(
                                    home, new BestieJournal(home.resolve("journal")), support.mapper())));
            assertThrows(IllegalStateException.class, () -> restarted.forget(owner, restored.revision(), item));
            assertEquals(1, restored.entries("owned-session-purge-manifest").size());
            assertTrue(restored.entries("knowledge-management-receipt").isEmpty());
            assertEquals(bytes, Files.readString(file));
            final var restoredSources = new LearningSources(restored, support.mapper());
            final var independent = restoredSources.registerRealSession(
                    "independent-register",
                    restored.revision(),
                    new LearningSources.Setup("independent", "1", policy, true, false),
                    root,
                    "other",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    empty("other"));
            final var callbacksBeforeRevocation = callbacks.get();
            final var revoke = new BestieKnowledgeManagementService.OwnerIntent("independent-revoke", "owner-revoke");
            final var receipt = restarted.revokeSource(revoke, restored.revision(), independent, false);
            assertEquals("revoke-source", receipt.operation());
            assertEquals(receipt, restarted.revokeSource(revoke, 0, independent, false));
            assertFalse(restoredSources.get(independent).eligible());
            assertEquals(
                    callbacksBeforeRevocation,
                    callbacks.get(),
                    "An authority-only revocation does not claim erasure or depend on unrelated pending cleanup");
            assertThrows(IllegalStateException.class, () -> restarted.forget(owner, restored.revision(), item));
        }
    }

    @Test
    void historicalSourcePurgeStaysPendingWithoutOpeningOrDeletingEvenAnOwnedLookingPath() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var sources = new LearningSources(records, support.mapper());
            final var root = Files.createDirectory(home.resolve("sessions"));
            final var file = root.resolve("imported.jsonl.gz");
            Files.writeString(file, "not even valid gzip - read-only import\n");
            final var source = sources.importHistorical(
                    "import",
                    records.revision(),
                    new LearningSources.Setup("import-root", "1", policy, true, true),
                    root,
                    "imported",
                    "project");
            final var management = new BestieKnowledgeManagementService(
                    records,
                    new BestieKnowledgeService(records),
                    sources,
                    () -> {},
                    new BestieOwnedSessionPurge(
                            records, new ServiceAdmissionGate(home, support.journal(), support.mapper())));
            final var owner = new BestieKnowledgeManagementService.OwnerIntent("purge", "owner-purge");
            assertThrows(
                    BestieOwnedSessionPurge.Pending.class,
                    () -> management.revokeSource(owner, records.revision(), source, true));
            assertThrows(
                    BestieOwnedSessionPurge.Pending.class,
                    () -> management.revokeSource(owner, records.revision(), source, true));
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
            assertEquals("not even valid gzip - read-only import\n", Files.readString(file));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyMutationWithoutCleanupLocatorsCannotAcknowledgeCompletion(final boolean completed) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction("human", "Prefer narrow tests.", "project"),
                            policy,
                            destination,
                            now)
                    .itemId();
            final var owner = new BestieKnowledgeManagementService.OwnerIntent("legacy-forget", "owner-forget");
            final var id = KnowledgeCatalog.claimDigest(owner.requestId());
            records.commit(
                    KnowledgeCatalog.claimDigest("intent:" + id),
                    records.revision(),
                    "knowledge-management-intent",
                    id,
                    new BestieKnowledgeManagementService.Intent(
                            "forget",
                            item,
                            records.fingerprint(List.of(item)),
                            KnowledgeCatalog.claimDigest(owner.authenticatedAction())));
            knowledge.forget(KnowledgeCatalog.claimDigest("manage:" + owner.requestId()), records.revision(), item);
            if (completed) {
                records.commit(
                        KnowledgeCatalog.claimDigest("receipt:" + id),
                        records.revision(),
                        "knowledge-management-receipt",
                        id,
                        new BestieKnowledgeManagementService.Receipt(id, "forget", item, records.revision()));
            }
            final var management = new BestieKnowledgeManagementService(
                    records,
                    knowledge,
                    new LearningSources(records, support.mapper()),
                    () -> {},
                    new BestieOwnedSessionPurge(
                            records, new ServiceAdmissionGate(home, support.journal(), support.mapper())));
            assertThrows(IllegalStateException.class, () -> management.forget(owner, records.revision(), item));
            assertEquals(
                    completed ? 1 : 0,
                    records.entries("knowledge-management-receipt").size());
        }
    }

    @Test
    void manifestCapacityRefusesCompletionButDoesNotBlockExclusions() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var sources = new LearningSources(records, support.mapper());
            final var boundaries = new LinkedHashMap<String, LearningSources.Exposure>();
            for (var i = 0; i < 4096; i++) {
                boundaries.put(KnowledgeCatalog.claimDigest("record-" + i), empty("owned"));
            }
            final var source = sources.registerRealSession(
                    "register",
                    records.revision(),
                    setup(),
                    home.resolve("sessions"),
                    "owned",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    empty("owned"));
            final var original = sources.get(source);
            // Two bounded historical versions exceed this participant's aggregate locator budget.
            for (var i = 0; i < 2; i++) {
                records.commit(
                        "version-" + i,
                        records.revision(),
                        "learning-source",
                        source,
                        new LearningSources.Registration(
                                source,
                                original.rootId(),
                                original.root(),
                                original.session(),
                                original.project(),
                                original.purpose(),
                                "version-" + i,
                                original.policy(),
                                true,
                                false,
                                original.inherited(),
                                boundaries));
            }
            final var management = new BestieKnowledgeManagementService(
                    records,
                    new BestieKnowledgeService(records),
                    sources,
                    () -> {},
                    new BestieOwnedSessionPurge(
                            records, new ServiceAdmissionGate(home, support.journal(), support.mapper())));
            assertThrows(
                    IllegalStateException.class,
                    () -> management.revokeSource(
                            new BestieKnowledgeManagementService.OwnerIntent("purge", "owner-purge"),
                            records.revision(),
                            source,
                            true));
            assertFalse(records.exclusions().isEmpty());
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
            assertTrue(records.readEntries("owned-session-purge-manifest", BestieOwnedSessionPurge.Manifest.class)
                    .values()
                    .iterator()
                    .next()
                    .overflow());
        }
    }

    private LearningSources.Setup setup() {
        return new LearningSources.Setup("owned-root", "1", policy, true, false);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "closed",
                "nested",
                "restart",
                "active-child",
                "active-root",
                "uncertain-root",
                "import-alias",
                "unknown",
                "replaced-directory",
                "resumed-root",
                "missing-closure"
            })
    @SuppressWarnings("try") // Exercise explicit closure/idempotency before the final resource cleanup.
    void creationProvenChildRequiresDescriptorAndExactRootGenerationClosure(final String scenario) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, support.mapper());
            final var configuration = support.mapper()
                    .fromString(CodingAgentConfiguration.class, """
                        {"storageHome":"%s","workingDir":"%s","memory":{"mode":"AUTO"},"skills":{"enabled":false},
                         "provider":{"providers":[{"id":"p","model":"m","contextWindow":32000,"outputTokens":1024}]}}
                        """.formatted(home.resolve("store"), home));
            final var store = new FileSessionStore(configuration, support.mapper(), support.clock());
            final var routes =
                    new BestieForegroundRoutes(new ProviderManager(configuration, support.mapper()), support.mapper());
            final var settings = new ChatSettings("p", "m", null, null);
            final var destination = routes.destination(settings);
            final var policy = new KnowledgePolicy(List.of(
                    new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, Long.MAX_VALUE)));
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var purge = BestieOwnedSessionPurge.forFileStore(records, gate, store);
            final var parent = store.create();
            final var parentSource = sources.registerRealSession(
                    "parent",
                    records.revision(),
                    new LearningSources.Setup("parent", "1", policy, true, false),
                    store.dir(),
                    parent,
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    empty(parent));
            records.commit(
                    "parent-binding", records.revision(), "foreground-runtime", parent, Map.of("source", parentSource));
            final var ownership = new BestieForegroundOwnership(home, support.journal(), support.mapper());
            try (final var owner = ownership.attach(parent);
                    final var adapter = new BestieKnowledgeAdapter(
                            configuration,
                            knowledge,
                            records,
                            support.clock(),
                            () -> BestieKnowledgeService.Mode.OFF)) {
                purge.createdForeground(parent, owner.generation());
                owner.beginTurn();
                final var pin =
                        knowledge.pin("child-pin", "child-pin", "project", "", destination, Set.of(), 24000, now);
                final var bound = adapter.bind(pin, home, parent, "turn", policy, null);
                Files.writeString(home.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
                final var childProfile = new BestieProductProfile(
                        home.resolve("ordinary"),
                        home.resolve("ordinary/configuration.json"),
                        home,
                        home.resolve("configuration.json"));
                final var hook = new BestieChildSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        support.mapper(),
                        support.clock(),
                        new BestieConfigurationService(
                                childProfile,
                                support.mapper(),
                                new BestieRuntimeConfiguration(
                                        configuration.storageHome(), configuration.memory(), configuration.skills())),
                        childProfile);
                final var selection = CanonicalKnowledgeAccess.Selection.canonicalRequired(BestieChildSessions.child(
                        bound, "child-runtime", "child-turn", bound::checkActive, routes, gate));
                try (final var history = hook.open(new SubagentSessionHook.Origin(
                        parent, "child-runtime", "child-turn", home, settings, selection))) {
                    final var child = sources.all().getLast();
                    final var file = store.path(child.session());
                    final var permissions = PosixFilePermissions.fromString("rwx------");
                    Files.setPosixFilePermissions(store.dir(), permissions);
                    Files.setPosixFilePermissions(store.sessionDir(child.session()), permissions);
                    store.append(child.session(), SessionEntry.of(1, "user", "unrelated", null, null));
                    final var unrelated = Files.readString(file);
                    history.append(SessionEntry.of(2, "assistant", "child private advice", null, null));
                    final var raw = Files.readString(file);
                    final var backup = Path.of(file + ".bak");
                    Files.writeString(backup, raw);
                    final var proof = records.latest(
                                    "child-transcript-owner",
                                    child.session(),
                                    BestieOwnedSessionPurge.ChildOwnership.class)
                            .orElseThrow();
                    assertEquals(parent, proof.foreground());
                    assertEquals(owner.generation(), proof.generation());
                    assertTrue(records.entries("child-transcript-closed").isEmpty());
                    final String nestedSession;
                    if ("nested".equals(scenario)) {
                        final var nestedSelection = selection.child("nested-runtime", "nested-turn", null);
                        try (final var nested = hook.open(new SubagentSessionHook.Origin(
                                "child-runtime", "nested-runtime", "nested-turn", home, settings, nestedSelection))) {
                            nestedSession = sources.all().getLast().session();
                            Files.setPosixFilePermissions(store.sessionDir(nestedSession), permissions);
                            nested.append(SessionEntry.of(3, "assistant", "nested private advice", null, null));
                            Files.writeString(
                                    Path.of(store.path(nestedSession) + ".bak"),
                                    Files.readString(store.path(nestedSession)));
                            final var nestedProof = records.latest(
                                            "child-transcript-owner",
                                            nestedSession,
                                            BestieOwnedSessionPurge.ChildOwnership.class)
                                    .orElseThrow();
                            assertEquals(parent, nestedProof.foreground());
                            assertEquals(owner.generation(), nestedProof.generation());
                        }
                    } else {
                        nestedSession = null;
                    }
                    if (!"active-child".equals(scenario)) {
                        history.close();
                        history.close();
                        assertEquals(
                                nestedSession == null ? 1 : 2,
                                records.entries("child-transcript-closed").size());
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> history.append(SessionEntry.of(3, "assistant", "late", null, null)));
                    }
                    if ("uncertain-root".equals(scenario)) {
                        owner.close();
                    } else if (!"active-root".equals(scenario)) {
                        owner.closeVerified((session, generation) -> true);
                    }
                    switch (scenario) {
                        case "import-alias" ->
                            sources.importHistorical(
                                    "child-import",
                                    records.revision(),
                                    new LearningSources.Setup("import", "1", policy, true, true),
                                    store.dir(),
                                    child.session(),
                                    "project");
                        case "unknown", "restart" -> Files.writeString(Path.of(file + ".unknown"), "unknown copy");
                        case "replaced-directory" -> {
                            final var directory = store.sessionDir(child.session());
                            Files.move(directory, directory.resolveSibling("retired-child"));
                            Files.createDirectory(directory);
                            Files.writeString(file, raw);
                            Files.setPosixFilePermissions(directory, permissions);
                        }
                        case "resumed-root" -> {
                            try (final var resumed = ownership.attach(parent)) {
                                resumed.closeVerified((session, generation) -> true);
                            }
                        }
                        case "missing-closure" ->
                            records.commit(
                                    "wrong-closure",
                                    records.revision(),
                                    "child-transcript-closed",
                                    child.session(),
                                    new BestieOwnedSessionPurge.ChildOwnership(
                                            proof.transcript(), proof.origin(), parent, proof.generation() + 1));
                        default -> {
                            /* lifecycle qualification above */
                        }
                    }
                    final var intent = new BestieKnowledgeManagementService.OwnerIntent("child-purge", "owner-purge");
                    final var management =
                            new BestieKnowledgeManagementService(records, knowledge, sources, () -> {}, purge);
                    if ("closed".equals(scenario) || "nested".equals(scenario)) {
                        assertEquals(
                                "revoke-source",
                                management
                                        .revokeSource(intent, records.revision(), child.id(), true)
                                        .operation());
                        assertEquals(unrelated, Files.readString(file));
                        assertEquals(unrelated, Files.readString(backup));
                        if (nestedSession != null) {
                            assertEquals("", Files.readString(store.path(nestedSession)));
                            assertEquals("", Files.readString(Path.of(store.path(nestedSession) + ".bak")));
                        }
                    } else {
                        assertThrows(
                                BestieOwnedSessionPurge.Pending.class,
                                () -> management.revokeSource(intent, records.revision(), child.id(), true));
                        assertEquals(raw, Files.readString(file));
                        assertTrue(
                                records.entries("knowledge-management-receipt").isEmpty());
                        assertFalse(records.exclusions().isEmpty());
                        if ("restart".equals(scenario)) {
                            Files.delete(Path.of(file + ".unknown"));
                            final var restored =
                                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
                            final var restarted = new BestieKnowledgeManagementService(
                                    restored,
                                    new BestieKnowledgeService(restored),
                                    new LearningSources(restored, support.mapper()),
                                    () -> {},
                                    BestieOwnedSessionPurge.forFileStore(
                                            restored,
                                            new ServiceAdmissionGate(
                                                    home, new BestieJournal(home.resolve("journal")), support.mapper()),
                                            store));
                            assertEquals(
                                    "revoke-source",
                                    restarted
                                            .revokeSource(intent, restored.revision(), child.id(), true)
                                            .operation());
                            assertEquals(unrelated, Files.readString(file));
                            assertEquals(unrelated, Files.readString(backup));
                            assertEquals(
                                    1,
                                    restored.entries("owned-session-purge-manifest")
                                            .size());
                        }
                    }
                }
            }
        }
    }

    @Test
    void qualifiedClosedForegroundRewritesAllControlledCopiesAndRetryDoesNotRepeatEffects() throws Exception {
        try (final var fixture = new OwnedFixture(LearningSources.Purpose.FOREGROUND, true)) {
            fixture.owner.closeVerified((session, generation) -> true);
            final var raw = Files.readString(fixture.store.path(fixture.session));
            final var backup = Path.of(fixture.store.path(fixture.session) + ".bak");
            final var temporary = Path.of(fixture.store.path(fixture.session) + ".tmp--7");
            final var compressed = Path.of(fixture.store.path(fixture.session) + ".gz");
            final var compressedBackup = Path.of(fixture.store.path(fixture.session) + ".gz.bak");
            Files.writeString(backup, raw);
            Files.writeString(temporary, raw);
            for (final var copy : List.of(compressed, compressedBackup)) {
                try (final var gzip = new GZIPOutputStream(Files.newOutputStream(copy))) {
                    gzip.write(raw.getBytes(StandardCharsets.UTF_8));
                }
            }
            final var imported = fixture.store.dir().resolve("ordinary-import.jsonl");
            Files.writeString(imported, raw);
            fixture.sources.importHistorical(
                    "ordinary-import",
                    fixture.records.revision(),
                    new LearningSources.Setup("ordinary-import", "1", policy, true, true),
                    fixture.store.dir(),
                    "ordinary-import",
                    "project");
            final var receipt = fixture.management.forget(fixture.intent, fixture.records.revision(), fixture.item);
            for (final var copy : List.of(fixture.store.path(fixture.session), backup, temporary)) {
                assertEquals(fixture.unrelated, Files.readString(copy));
            }
            for (final var copy : List.of(compressed, compressedBackup)) {
                try (final var gzip = new GZIPInputStream(Files.newInputStream(copy))) {
                    assertEquals(fixture.unrelated, new String(gzip.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertEquals(raw, Files.readString(imported));
            final var publications =
                    fixture.records.entries("canonical-publication").size();
            assertEquals(receipt, fixture.management.forget(fixture.intent, 0, fixture.item));
            final var restored =
                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), fixture.support.mapper());
            final var restarted = new BestieKnowledgeManagementService(
                    restored,
                    new BestieKnowledgeService(restored),
                    new LearningSources(restored, fixture.support.mapper()),
                    fixture.callbacks::incrementAndGet,
                    BestieOwnedSessionPurge.forFileStore(
                            restored,
                            new ServiceAdmissionGate(
                                    home, new BestieJournal(home.resolve("journal")), fixture.support.mapper()),
                            fixture.store));
            assertEquals(receipt, restarted.forget(fixture.intent, 0, fixture.item));
            assertEquals(1, fixture.callbacks.get());
            assertEquals(publications, restored.entries("canonical-publication").size());
            assertTrue(new LearningSources(restored, fixture.support.mapper())
                    .all().stream()
                            .noneMatch(source -> source.id().equals(fixture.source)
                                    && source.boundaries()
                                            .containsKey(LearningSources.recordDigest("assistant", "Derived advice"))));
        }
    }

    @Test
    void frozenEventInputsPreserveEarlierUnrelatedEventThroughForgetAndRestart() throws Exception {
        try (final var fixture = new OwnedFixture(LearningSources.Purpose.FOREGROUND, true)) {
            final var mapper = fixture.support.mapper();
            final var earlier = SubagentInvocationHistory.entry(
                    3,
                    new AgentEvent.SubagentInvocationChanged(
                            "running",
                            1,
                            false,
                            "unrelated earlier task",
                            fixture.session,
                            "runtime-child",
                            "earlier name",
                            home.toAbsolutePath().normalize()));
            try (final var exclusion = fixture.gate.exclusive()) {
                exclusion.verify();
                fixture.sources.invocation(
                        earlier,
                        fixture.source,
                        fixture.session,
                        "not-opened-runtime-child",
                        policy,
                        empty(fixture.session));
                fixture.store.append(fixture.session, earlier);
            }
            final var earlierLocator = fixture.records
                    .readEntries("invocation-cleanup", LearningSources.InvocationLocator.class)
                    .values()
                    .iterator()
                    .next();
            final var later = fixture.knowledge
                    .remember(
                            "later-remember",
                            fixture.records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "later-human", "A later independent instruction.", "project"),
                            policy,
                            destination,
                            now)
                    .itemId();
            final var pin = fixture.knowledge.pin(
                    "later-pin", "later-pin", "project", "", destination, Set.of(later), 24000, now);
            final var exposure = new LearningSources.Exposure(
                    List.of(later + "@" + pin.catalogRevision()), List.of(), fixture.session, "later-turn", false);
            final var selected = SubagentInvocationHistory.entry(
                    4,
                    new AgentEvent.SubagentInvocationChanged(
                            "succeeded",
                            1,
                            false,
                            "later derived result",
                            fixture.session,
                            "runtime-child",
                            "later name",
                            home.toAbsolutePath().normalize()));
            try (final var exclusion = fixture.gate.exclusive()) {
                exclusion.verify();
                fixture.sources.exposure(
                        "later-exposure",
                        fixture.records.revision(),
                        fixture.source,
                        LearningSources.recordDigest("assistant", "Later derived advice"),
                        exposure,
                        policy);
                fixture.store.append(
                        fixture.session, SessionEntry.of(4, "assistant", "Later derived advice", null, null));
                fixture.sources.invocation(
                        selected, fixture.source, fixture.session, "not-opened-runtime-child", policy, exposure);
                fixture.store.append(fixture.session, selected);
            }
            final var selectedLocator = fixture
                    .records
                    .readEntries("invocation-cleanup", LearningSources.InvocationLocator.class)
                    .values()
                    .stream()
                    .filter(locator -> !locator.equals(earlierLocator))
                    .findFirst()
                    .orElseThrow();
            assertFalse(
                    earlierLocator.sources().containsAll(selectedLocator.sources()),
                    "An earlier event must not acquire a future source/context dependency");
            assertFalse(mapper.toString(selectedLocator).contains("later derived result"));
            fixture.owner.closeVerified((session, generation) -> true);
            final var raw = Files.readString(fixture.store.path(fixture.session));
            final var backup = Path.of(fixture.store.path(fixture.session) + ".bak");
            final var compressed = Path.of(fixture.store.path(fixture.session) + ".gz");
            final var temporary = Path.of(fixture.store.path(fixture.session) + ".tmp--7");
            Files.writeString(backup, raw);
            Files.writeString(temporary, raw);
            try (final var output = new GZIPOutputStream(Files.newOutputStream(compressed))) {
                output.write(raw.getBytes(StandardCharsets.UTF_8));
            }
            final var imported = fixture.store.dir().resolve("ordinary-import.jsonl");
            Files.writeString(imported, raw);
            final var intent = new BestieKnowledgeManagementService.OwnerIntent("forget-later-event", "owner-forget");
            final var receipt = fixture.management.forget(intent, fixture.records.revision(), later);
            final var expected = fixture.unrelated + mapper.toString(earlier) + "\n";
            for (final var copy : List.of(fixture.store.path(fixture.session), backup, temporary)) {
                assertEquals(expected, Files.readString(copy));
            }
            try (final var input = new GZIPInputStream(Files.newInputStream(compressed))) {
                assertEquals(expected, new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            assertEquals(raw, Files.readString(imported));
            assertTrue(earlierLocator.sources().stream().noneMatch(fixture.records.exclusions()::contains));
            assertTrue(selectedLocator.sources().stream().anyMatch(fixture.records.exclusions()::contains));
            fixture.support.journal().checkpoint();
            final var journal = new BestieJournal(home.resolve("journal"));
            final var restored = new KnowledgeRecords(journal, mapper);
            final var restarted = new BestieKnowledgeManagementService(
                    restored,
                    new BestieKnowledgeService(restored),
                    new LearningSources(restored, mapper),
                    fixture.callbacks::incrementAndGet,
                    BestieOwnedSessionPurge.forFileStore(
                            restored, new ServiceAdmissionGate(home, journal, mapper), fixture.store));
            assertEquals(receipt, restarted.forget(intent, 0, later));
            assertEquals(expected, Files.readString(fixture.store.path(fixture.session)));
            assertEquals(raw, Files.readString(imported));
        }
    }

    @Test
    void interruptedPhysicalRewriteRestartsFromManifestWithoutSourceBlobOrExtraction() throws Exception {
        try (final var fixture = new OwnedFixture(LearningSources.Purpose.FOREGROUND, true)) {
            fixture.owner.closeVerified((session, generation) -> true);
            final var raw = Files.readString(fixture.store.path(fixture.session));
            final var backup = Path.of(fixture.store.path(fixture.session) + ".bak");
            Files.writeString(backup, raw);
            // Fail before physical mutation, but AFTER independent manifest and privacy exclusions.
            final var unknown = fixture.store.sessionDir(fixture.session).resolve(fixture.session + ".unknown");
            Files.writeString(unknown, "unsupported");
            assertThrows(
                    BestieOwnedSessionPurge.Pending.class,
                    () -> fixture.management.forget(fixture.intent, fixture.records.revision(), fixture.item));
            assertTrue(fixture.sources.all().stream()
                    .noneMatch(source -> source.id().equals(fixture.source)
                            && source.boundaries()
                                    .containsKey(LearningSources.recordDigest("assistant", "Derived advice"))));
            // Crash window: one controlled copy is replaced, backup still old, staging only partly written.
            Files.delete(unknown);
            Files.writeString(fixture.store.path(fixture.session), fixture.unrelated);
            final var stage = Path.of(fixture.store.path(fixture.session) + ".redact-" + UUID.randomUUID());
            Files.writeString(stage, fixture.unrelated.substring(0, 12));
            final var restored =
                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), fixture.support.mapper());
            final var restarted = new BestieKnowledgeManagementService(
                    restored,
                    new BestieKnowledgeService(restored),
                    new LearningSources(restored, fixture.support.mapper()),
                    () -> {},
                    BestieOwnedSessionPurge.forFileStore(
                            restored,
                            new ServiceAdmissionGate(
                                    home, new BestieJournal(home.resolve("journal")), fixture.support.mapper()),
                            fixture.store));
            assertEquals(
                    "forget",
                    restarted
                            .forget(fixture.intent, restored.revision(), fixture.item)
                            .operation());
            assertEquals(fixture.unrelated, Files.readString(backup));
            assertEquals(fixture.unrelated, Files.readString(fixture.store.path(fixture.session)));
            assertFalse(Files.exists(stage));
            assertEquals(1, restored.entries("owned-session-purge-manifest").size());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "active",
                "uncertain",
                "legacy",
                "import-alias",
                "task",
                "child",
                "unknown",
                "corrupt",
                "hardlink",
                "symlink",
                "wrong-root"
            })
    void fileBackendStillRefusesUnqualifiedRepresentations(final String reason) throws Exception {
        final var purpose =
                switch (reason) {
                    case "task" -> LearningSources.Purpose.TASK;
                    case "child" -> LearningSources.Purpose.SUBAGENT;
                    default -> LearningSources.Purpose.FOREGROUND;
                };
        try (final var fixture = new OwnedFixture(purpose, !"legacy".equals(reason))) {
            final var file = fixture.store.path(fixture.session);
            final var raw = Files.readString(file);
            if ("uncertain".equals(reason)) {
                fixture.owner.close();
            } else if (!"active".equals(reason)) {
                fixture.owner.closeVerified((session, generation) -> true);
            }
            switch (reason) {
                case "import-alias" ->
                    fixture.sources.importHistorical(
                            "alias",
                            fixture.records.revision(),
                            new LearningSources.Setup("import-alias", "1", policy, true, true),
                            fixture.store.dir(),
                            fixture.session,
                            "project");
                case "unknown" -> Files.writeString(Path.of(file + ".unknown"), raw);
                case "corrupt" -> Files.writeString(Path.of(file + ".bak"), "bad JSON\n");
                case "hardlink" -> Files.createLink(Path.of(file + ".bak"), file);
                case "symlink" -> Files.createSymbolicLink(Path.of(file + ".bak"), file);
                case "wrong-root" ->
                    fixture.records.commit(
                            "wrong-owner",
                            fixture.records.revision(),
                            "foreground-transcript-owner",
                            fixture.session,
                            new BestieOwnedSessionPurge.Ownership("wrong-root", fixture.source, "unknown"));
                default -> {
                    /* lifecycle/purpose qualification above */
                }
            }
            assertThrows(
                    BestieOwnedSessionPurge.Pending.class,
                    () -> fixture.management.forget(fixture.intent, fixture.records.revision(), fixture.item));
            assertTrue(fixture.records.entries("knowledge-management-receipt").isEmpty());
            assertEquals(raw, Files.readString(file));
        }
    }

    @Test
    void physicalRewriteWaitsForCrossProcessAdmissionLease() throws Exception {
        try (final var fixture = new OwnedFixture(LearningSources.Purpose.FOREGROUND, true)) {
            fixture.owner.closeVerified((session, generation) -> true);
            final var raw = Files.readString(fixture.store.path(fixture.session));
            final var ready = home.resolve("gate-ready");
            final var child = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-XX:+UseSerialGC",
                            "-cp",
                            System.getProperty("java.class.path"),
                            getClass().getName(),
                            home.toString(),
                            ready.toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try (final var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(Files.exists(ready), "Child must acquire the real OS admission lease");
                final var rewrite = workers.submit(
                        () -> fixture.management.forget(fixture.intent, fixture.records.revision(), fixture.item));
                try {
                    assertThrows(TimeoutException.class, () -> rewrite.get(200, TimeUnit.MILLISECONDS));
                    assertEquals(raw, Files.readString(fixture.store.path(fixture.session)));
                    assertTrue(fixture.records
                            .entries("knowledge-management-receipt")
                            .isEmpty());
                } finally {
                    child.getOutputStream().close();
                }
                assertTrue(child.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
                assertEquals("forget", rewrite.get(20, TimeUnit.SECONDS).operation());
                assertEquals(fixture.unrelated, Files.readString(fixture.store.path(fixture.session)));
            } finally {
                child.getOutputStream().close();
                child.destroyForcibly();
                assertTrue(child.waitFor(20, TimeUnit.SECONDS));
            }
        }
    }

    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        try (final var mapper = TestJsonMappers.forModels(key -> Optional.empty(), Object.class);
                final var lease = new ServiceAdmissionGate(home, new BestieJournal(home.resolve("journal")), mapper)
                        .exclusive()) {
            lease.verify();
            Files.writeString(Path.of(args[1]), "ready");
            System.in.read();
        }
    }

    private final class OwnedFixture implements AutoCloseable {
        private final ArtifactTestSupport support = new ArtifactTestSupport(home);
        private final KnowledgeRecords records = new KnowledgeRecords(support.journal(), support.mapper());
        private final LearningSources sources = new LearningSources(records, support.mapper());
        private final BestieKnowledgeService knowledge = new BestieKnowledgeService(records);
        private final ServiceAdmissionGate gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
        private final FileSessionStore store = new FileSessionStore(
                support.mapper()
                        .fromString(
                                CodingAgentConfiguration.class,
                                support.mapper()
                                        .toString(Map.of(
                                                "storageHome",
                                                home.resolve("store").toString(),
                                                "workingDir",
                                                home.toString()))),
                support.mapper(),
                support.clock());
        private final String session = store.create();
        private final BestieForegroundOwnership.Owner owner =
                new BestieForegroundOwnership(home, support.journal(), support.mapper()).attach(session);
        private final AtomicInteger callbacks = new AtomicInteger();
        private final BestieOwnedSessionPurge transcripts = BestieOwnedSessionPurge.forFileStore(records, gate, store);
        private final BestieKnowledgeManagementService management = new BestieKnowledgeManagementService(
                records, knowledge, sources, callbacks::incrementAndGet, transcripts);
        private final BestieKnowledgeManagementService.OwnerIntent intent =
                new BestieKnowledgeManagementService.OwnerIntent("forget-qualified", "owner-forget");
        private final String item;
        private final String source;
        private final String unrelated;

        private OwnedFixture(final LearningSources.Purpose purpose, final boolean creationProof) throws Exception {
            Files.setPosixFilePermissions(
                    store.dir(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(
                    store.sessionDir(session), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction("human", "Prefer narrow tests.", "project"),
                            policy,
                            destination,
                            now)
                    .itemId();
            source = sources.registerRealSession(
                    "register", records.revision(), setup(), store.dir(), session, "project", purpose, empty(session));
            records.commit("binding", records.revision(), "foreground-runtime", session, Map.of("source", source));
            if (creationProof) {
                transcripts.createdForeground(session, owner.generation());
            }
            final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(item), 24000, now);
            try (final var ignored = gate.exclusive()) {
                assertNotNull(ignored);
                store.append(session, SessionEntry.of(1, "user", "unrelated", null, null));
                unrelated = Files.readString(store.path(session));
                sources.exposure(
                        "exposure",
                        records.revision(),
                        source,
                        LearningSources.recordDigest("assistant", "Derived advice"),
                        new LearningSources.Exposure(
                                List.of(item + "@" + pin.catalogRevision()), List.of(), session, "turn", false),
                        policy);
                store.append(session, SessionEntry.of(2, "assistant", "Derived advice", null, null));
            }
        }

        @Override
        public void close() {
            try {
                owner.close();
            } finally {
                support.close();
            }
        }
    }

    private LearningSources.Exposure empty(final String session) {
        return new LearningSources.Exposure(List.of(), List.of(), session, "setup", false);
    }
}
