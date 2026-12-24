/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieKnowledgeConfiguration.SkillJarRegistration;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.JournalReadEvents;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.maven.MavenConfiguration;
import io.yupiik.ia.agent.maven.MavenResolver;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import io.yupiik.ia.agent.skillsjar.SkillsJarConfiguration;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BoundAccessCoherentReadTest {
    @Test
    void canonicalSkillsJarsAreScopedAndReadOnlyFromTheLocalRepository(@TempDir final Path directory) throws Exception {
        final var repository = directory.resolve("repository");
        final var jar = repository.resolve("example/check/1/check-1.jar");
        Files.createDirectories(jar.getParent());
        try (final var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (final var entry : Map.of(
                            "checks/instructions.md",
                                    "---\nname: check\ndescription: Check things\n---\nRun the checks!\n",
                            "checks/examples/demo.md", "Example input",
                            "other/SKILL.md", "---\nname: other\ndescription: Another skill\n---\nDo not read.\n")
                    .entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        final var catalog = Map.of(
                "global", new SkillJarRegistration("example:check:1", "checks/instructions.md", true, null),
                "scoped",
                        new SkillJarRegistration("example:check:1", "checks/instructions.md", false, List.of("audit")),
                "disabled", new SkillJarRegistration("example:check:1", "other/SKILL.md", null, null),
                "missing", new SkillJarRegistration("example:missing:1", "SKILL.md", true, null));
        try (final var fixture = new Fixture(directory);
                final var http = HttpClient.newHttpClient();
                final var adapter = new BestieKnowledgeAdapter(
                        fixture.support.mapper().fromString(CodingAgentConfiguration.class, "{}"),
                        fixture.knowledge,
                        fixture.records,
                        fixture.support.clock(),
                        () -> BestieKnowledgeService.Mode.OFF,
                        () -> catalog,
                        new MavenResolver(new MavenConfiguration(repository.toString(), List.of()), http),
                        new SkillJar(
                                new SkillsJarConfiguration(SkillsJarConfiguration.DEFAULT_MAX_ENTRY_BYTES),
                                new FrontmatterParser()))) {
            final var pin = fixture.pin(Set.of());
            final var revision = fixture.records.revision();
            final var foreground = adapter.bind(pin, fixture.root, "foreground", "turn", fixture.policy, null);
            final var task = adapter.bind(pin, fixture.root, "task", "turn", fixture.policy, null, "audit");
            final var otherTask = adapter.bind(pin, fixture.root, "other", "turn", fixture.policy, null, "other");
            assertEquals(
                    List.of("jar:global"),
                    foreground.skills(fixture.root).stream()
                            .map(skill -> skill.id())
                            .toList());
            assertEquals(foreground.skills(fixture.root), otherTask.skills(fixture.root));
            assertEquals(
                    List.of("jar:global", "jar:scoped"),
                    task.skills(fixture.root).stream().map(skill -> skill.id()).toList());
            assertEquals("Check things", task.skills(fixture.root).getFirst().description());
            assertEquals(
                    "Run the checks!", task.skill("jar:scoped", fixture.root).strip());
            assertNull(task.skill("jar:disabled", fixture.root));
            assertNull(task.skill("jar:missing", fixture.root));
            assertNull(foreground.skillResource("jar:scoped", "examples/demo.md", fixture.root));
            assertNull(task.skillResource("jar:scoped", "../other/SKILL.md", fixture.root));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> task.skillResource("jar:scoped", "examples/demo.md", fixture.root.resolve("other")));
            for (final var access :
                    List.of(task, task.turn("task", "next"), task.child("child", "turn", fixture.policy))) {
                assertEquals("Example input", access.skillResource("jar:scoped", "examples/demo.md", fixture.root));
            }
            Files.delete(jar);
            assertTrue(task.skills(fixture.root).isEmpty());
            assertNull(task.skill("jar:global", fixture.root));
            assertNull(task.skillResource("jar:global", "examples/demo.md", fixture.root));
            assertEquals(revision, fixture.records.revision(), "Reading a local SkillsJar must not publish knowledge");
        }
    }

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
                        fixture.reads.reset();
                        operation.run();
                        assertEquals(1, fixture.reads.count(), "Actual locked journal read boundary");
                    }
                    fixture.reads.reset();
                    assertFalse(fixture.knowledge
                            .provenance(Set.copyOf(ids), Set.of())
                            .isEmpty());
                    assertEquals(1, fixture.reads.count());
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
            fixture.reads.reset();
            assertEquals(digests, fixture.knowledge.provenance(Set.of(), Set.of(sourceId)));
            assertEquals(1, fixture.reads.count());
            assertFalse(fixture.knowledge.permits(
                    sourcePolicy, fixture.destination, KnowledgePolicy.Use.REUSE, fixture.now));
            assertThrows(RuntimeException.class, () -> fixture.knowledge.usable(pin, fixture.destination, fixture.now));
        }
    }

    @Test
    void unknownSelectedRecordSchemaFailsClosedDespiteIgnoringDormantContent(@TempDir final Path directory)
            throws Exception {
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
                access.checkActive();
                assertThrows(BestieJournal.JournalException.class, fixture.journal::verifyIntegrity);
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
                fixture.reads.reset();
                assertThrows(IllegalArgumentException.class, access::checkActive);
                assertEquals(1, fixture.reads.count());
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
        private final JournalReadEvents reads;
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
            reads = new JournalReadEvents(root);
            journal = new BestieJournal(root.resolve("journal"));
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

        @Override
        public void close() {
            try (reads) {
                support.close();
            }
        }
    }
}
