/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BoundAccessCoherentReadTest {
    @Test
    void eachOperationUsesOneActualReadBoundaryForOneAndFourDocuments(@TempDir final Path directory) {
        for (final var size : List.of(1, 4)) {
            final var root = directory.resolve("items-" + size);
            try (final var fixture = new Fixture(root)) {
                final var ids = new ArrayList<String>();
                for (var i = 0; i < size; i++) {
                    ids.add(fixture.remember("Prefer focused tests " + i + "."));
                }
                final var pin = fixture.pin(Set.copyOf(ids));
                try (final var adapter = fixture.adapter()) {
                    final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                    for (final Runnable operation : List.<Runnable>of(
                            access::checkActive,
                            access::checkActive,
                            () -> assertFalse(access.memory(true, fixture.root).isBlank()),
                            () -> assertTrue(access.skills(fixture.root).isEmpty()),
                            () -> assertNull(access.skill("missing", fixture.root)),
                            () -> access.turn("session", "next"),
                            () -> access.child("child", "turn", fixture.policy))) {
                        fixture.reset();
                        operation.run();
                        System.out.println("COHERENT items=" + size + " recover=" + fixture.boundaries.get()
                                + " DirectorySync=" + fixture.syncs.get());
                        assertEquals(1, fixture.boundaries.get(), "Actual locked journal read boundary");
                        assertEquals(4, fixture.syncs.get(), "All original namespace barriers retained");
                    }
                    fixture.reset();
                    assertFalse(fixture.knowledge
                            .provenance(Set.copyOf(ids), Set.of())
                            .isEmpty());
                    assertEquals(1, fixture.boundaries.get());
                    assertEquals(4, fixture.syncs.get());
                }
            }
        }
    }

    @Test
    void retainedPinDoesNotRefreshButForgetAndPurgeFenceNextOperation(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            final var id = fixture.remember("Prefer focused tests.");
            final var pin = fixture.pin(Set.of(id));
            try (final var adapter = fixture.adapter()) {
                final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                final var original = access.memory(true, fixture.root);
                fixture.remember("Prefer separate tests.");
                assertEquals(original, access.memory(true, fixture.root), "No automatic pin refresh");
                fixture.knowledge.forget("forget", fixture.records.revision(), id);
                assertThrows(RuntimeException.class, access::checkActive);
                final var restarted = new BestieKnowledgeService(new KnowledgeRecords(
                        new BestieJournal(fixture.root.resolve("journal")), fixture.support.mapper()));
                assertThrows(RuntimeException.class, () -> restarted.usable(pin, fixture.destination, fixture.now));
            }
        }
    }

    @Test
    void pinSubstitutionAndRuntimeConjunctionFailClosed(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            final var id = fixture.remember("Prefer focused tests.");
            final var pin = fixture.pin(Set.of(id));
            final var substituted = new BestieKnowledgeService.Pin(
                    pin.id(), pin.catalogRevision(), pin.destination(), pin.project(), List.of());
            try (final var adapter = fixture.adapter()) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> adapter.bind(substituted, fixture.root, "session", "turn", fixture.policy, null));
                final var denied = fixture.policy(false);
                final var conjunction = KnowledgePolicy.compose(Map.of("allowed", fixture.policy), denied, Set.of());
                assertThrows(
                        IllegalArgumentException.class,
                        () -> adapter.bind(pin, fixture.root, "session", "turn", conjunction, null));
            }
            final var entry = fixture.records.entries("knowledge-pin").getFirst();
            fixture.records.purge("purge-pin", fixture.records.revision(), Set.copyOf(entry.digests()));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> fixture.knowledge.usable(pin, fixture.destination, fixture.now));
        }
    }

    @Test
    void updatedSourceRevocationAndExcludedMetadataAreFresh(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            final var sources = new LearningSources(fixture.records, fixture.support.mapper());
            final var sourceId = sources.registerRealSession(
                    "register",
                    fixture.records.revision(),
                    new LearningSources.Setup("root", "1", fixture.policy, true, false),
                    fixture.root,
                    "source-session",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "source-session", "turn", true));
            final var sourcePolicy = sources.get(sourceId).policy();
            final var id = fixture.knowledge
                    .remember(
                            "linked",
                            fixture.records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "owner", "Prefer focused tests.", "owner-global"),
                            sourcePolicy,
                            fixture.destination,
                            fixture.now)
                    .itemId();
            final var pin = fixture.pin(Set.of(id));
            try (final var adapter = fixture.adapter()) {
                final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                sources.eligibility("disable", fixture.records.revision(), sourceId, false, "2", fixture.policy);
                assertThrows(IllegalArgumentException.class, access::checkActive);
                sources.eligibility("enable", fixture.records.revision(), sourceId, true, "3", fixture.policy);
                access.checkActive();
                sources.revoke("revoke", fixture.records.revision(), sourceId);
                assertThrows(IllegalArgumentException.class, access::checkActive);
            }
            final var sourceEntries = fixture.records.entries("learning-source");
            final var digests =
                    sourceEntries.stream().flatMap(e -> e.digests().stream()).collect(Collectors.toSet());
            fixture.records.purge("purge-source", fixture.records.revision(), digests);
            fixture.reset();
            assertEquals(digests, fixture.knowledge.provenance(Set.of(), Set.of(sourceId)));
            assertEquals(1, fixture.boundaries.get());
            assertFalse(fixture.knowledge.permits(
                    sourcePolicy, fixture.destination, KnowledgePolicy.Use.REUSE, fixture.now));
            assertThrows(RuntimeException.class, () -> fixture.knowledge.usable(pin, fixture.destination, fixture.now));
        }
    }

    @Test
    void unknownSelectedRecordSchemaAndUnselectedCorruptionFailClosed(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory)) {
            final var pin = fixture.pin(Set.of(fixture.remember("Prefer focused tests.")));
            try (final var adapter = fixture.adapter()) {
                final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                final var unrelated = fixture.journal.commit(
                        "other", fixture.records.revision(), "unselected", "other", new byte[] {1});
                final var blob = fixture.root
                        .resolve("journal/blobs")
                        .resolve(unrelated.digests().getFirst());
                Files.write(blob, new byte[] {2});
                assertThrows(BestieJournal.JournalException.class, access::checkActive);
                Files.write(blob, new byte[] {1});
                access.checkActive();
                fixture.journal.commit(
                        "unknown",
                        fixture.records.revision(),
                        "learning-source-revocation",
                        "unknown",
                        "{\"sourceId\":{},\"policyIds\":[]}".getBytes(StandardCharsets.UTF_8));
                assertThrows(RuntimeException.class, access::checkActive);
            }
        }
    }

    @Test
    void unknownFuturePublicationSchemaFailsClosed(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            final var pin = fixture.pin(Set.of(fixture.remember("Prefer focused tests.")));
            try (final var adapter = fixture.adapter()) {
                final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                final var publication = new BestieKnowledgeService.Publication("future-schema", pin.documents());
                final var json =
                        fixture.support.mapper().toString(publication).replace("\"ACTIVE\"", "\"FUTURE_STATE\"");
                assertTrue(json.contains("FUTURE_STATE"));
                for (final var document : pin.documents()) {
                    fixture.records.commit(
                            KnowledgeCatalog.claimDigest("future-origin-" + document.id()),
                            fixture.records.revision(),
                            "canonical-origin",
                            document.id(),
                            KnowledgeCatalog.claimDigest(json));
                }
                KnowledgePublicationTestSupport.manifest(
                        fixture.records,
                        "future",
                        KnowledgeCatalog.claimDigest(json),
                        pin.documents().stream()
                                .map(BestieKnowledgeService.Document::id)
                                .sorted()
                                .toList());
                fixture.journal.commit(
                        "future",
                        fixture.records.revision(),
                        "canonical-publication",
                        "future",
                        json.getBytes(StandardCharsets.UTF_8));
                assertThrows(RuntimeException.class, access::checkActive);
            }
        }
    }

    @Test
    void secondJvmPublicationFencesNextCallWithoutRefreshingRetainedPin(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory)) {
            final var id = fixture.remember("Prefer focused tests.");
            final var pin = fixture.pin(Set.of(id));
            try (final var adapter = fixture.adapter()) {
                final var access = adapter.bind(pin, fixture.root, "session", "turn", fixture.policy, null);
                access.checkActive();
                final var output = directory.resolve("second-jvm.log");
                final var process = new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java")
                                        .toString(),
                                "-Xmx128m",
                                "-cp",
                                System.getProperty("java.class.path"),
                                ExternalWriter.class.getName(),
                                fixture.root.resolve("journal").toString(),
                                id)
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
                try {
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Second JVM must exit");
                    assertEquals(0, process.exitValue(), () -> {
                        try {
                            return Files.readString(output);
                        } catch (final IOException failure) {
                            throw new IllegalStateException(failure);
                        }
                    });
                } finally {
                    if (process.isAlive()) {
                        process.destroyForcibly().waitFor();
                    }
                }
                fixture.reset();
                assertThrows(IllegalArgumentException.class, access::checkActive);
                assertEquals(1, fixture.boundaries.get());
            }
        }
    }

    /** Separate process entry point uses the public journal contract, not in-process cache invalidation. */
    public static final class ExternalWriter {
        public static void main(final String[] args) {
            final var journal = new BestieJournal(Path.of(args[0]));
            final var json = "{\"assessment\":\"external-reject\",\"documents\":[{\"id\":\"" + args[1]
                    + "\",\"kind\":\"MEMORY\",\"body\":\"\",\"scope\":\"owner-global\","
                    + "\"applicability\":\"\",\"policy\":{\"bindings\":[]},\"qualification\":\"EXPLICIT\","
                    + "\"humanProtected\":true,\"state\":\"REJECTED\",\"evidence\":[],\"dependencies\":{},"
                    + "\"reason\":\"external-rejection\"}]}";
            final var digest = KnowledgeCatalog.claimDigest(json);
            journal.commit(
                    "external-origin",
                    journal.snapshot().revision(),
                    "canonical-origin",
                    args[1],
                    ("\"" + digest + "\"").getBytes(StandardCharsets.UTF_8));
            journal.commit(
                    "external-manifest",
                    journal.snapshot().revision(),
                    "canonical-publication-manifest",
                    digest,
                    ("{\"publicationDigest\":\"" + digest + "\",\"documentIds\":[\"" + args[1] + "\"]}")
                            .getBytes(StandardCharsets.UTF_8));
            journal.commit(
                    "external-reject",
                    journal.snapshot().revision(),
                    "canonical-publication",
                    "external",
                    json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Path root;
        private final ArtifactTestSupport support;
        private final AtomicInteger syncs = new AtomicInteger();
        private final AtomicInteger boundaries = new AtomicInteger();
        private final BestieJournal journal;
        private final KnowledgeRecords records;
        private final BestieKnowledgeService knowledge;
        private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
        private final KnowledgePolicy policy = policy(true);
        private final Instant now;

        private Fixture(final Path directory) {
            root = directory.toAbsolutePath().normalize();
            support = new ArtifactTestSupport(root.resolve("fixture"));
            now = support.clock().instant();
            journal = new BestieJournal(root.resolve("journal"), path -> {
                syncs.incrementAndGet();
                if (path.equals(root)
                        && StackWalker.getInstance()
                                .walk(frames -> frames.anyMatch(
                                        frame -> frame.getClassName().equals(BestieJournal.class.getName())
                                                && frame.getMethodName().equals("locked")))) {
                    boundaries.incrementAndGet();
                }
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            records = new KnowledgeRecords(journal, support.mapper());
            knowledge = new BestieKnowledgeService(records);
        }

        private KnowledgePolicy policy(final boolean reuse) {
            return new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "policy", "revision", List.of(destination), true, reuse, Long.MAX_VALUE)));
        }

        private String remember(final String body) {
            return knowledge
                    .remember(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    KnowledgeRecords.transaction(), body, "owner-global"),
                            policy,
                            destination,
                            now)
                    .itemId();
        }

        private BestieKnowledgeService.Pin pin(final Set<String> ids) {
            return knowledge.pin(KnowledgeRecords.transaction(), "pin", "project", "", destination, ids, 24000, now);
        }

        private BestieKnowledgeAdapter adapter() {
            return new BestieKnowledgeAdapter(
                    support.mapper().fromString(CodingAgentConfiguration.class, "{}"),
                    knowledge,
                    records,
                    support.clock(),
                    () -> BestieKnowledgeService.Mode.REVIEW);
        }

        private void reset() {
            boundaries.set(0);
            syncs.set(0);
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
