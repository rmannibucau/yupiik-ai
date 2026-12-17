/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.util.stream.Collectors.toMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests installed spec identity without changing generic receipt fingerprints. */
class BestieSpecIdentityTest {
    private static final String SPEC = """
        {"taskId":"git","taskRevision":"v1","configurationRevision":"c1",
         "task":{"name":"git","prompt":"read only","skills":["first","second"],
                 "restrictions":{"gitGrants":["origin"],"environment":{"A":"a","B":"b"}}},
         "inputs":{"limit":{"type":"integer","integerValue":9007199254740993}},
         "pins":{"knowledge":"k1","git":"g1","session":"s1"},
         "claims":["task:git"],"admittedAt":"2026-12-01T00:00:00Z",
         "action":"agent-task","text":"read"}
        """;
    private static final String REORDERED = SPEC.replace(
                    "\"knowledge\":\"k1\",\"git\":\"g1\",\"session\":\"s1\"",
                    "\"session\":\"s1\",\"git\":\"g1\",\"knowledge\":\"k1\"")
            .replace("\"A\":\"a\",\"B\":\"b\"", "\"B\":\"b\",\"A\":\"a\"");

    @TempDir
    private Path home;

    @Test
    void reorderedObjectsAndIndependentJvmKeepSpecIdentity() throws Exception {
        final String expected;
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            assertNotEquals(SPEC, REORDERED);
            assertEquals(mapper.fromString(Object.class, SPEC), mapper.fromString(Object.class, REORDERED));
            final var spec = mapper.fromString(RunSpec.class, SPEC);
            final var records = new KnowledgeRecords(support.journal(), mapper);
            expected = records.specFingerprint(spec);
            assertEquals(BestieConfigurationFingerprint.digest(mapper, spec), expected);
            assertEquals(KnowledgeCatalog.claimDigest(mapper.toString(spec)), records.fingerprint(spec));
            // Explicitly different wire orders, without relying on a JVM's randomized Map.copyOf order.
            assertEquals(
                    expected, BestieConfigurationFingerprint.digest(mapper, mapper.fromString(Object.class, SPEC)));
            assertEquals(
                    expected,
                    BestieConfigurationFingerprint.digest(mapper, mapper.fromString(Object.class, REORDERED)));
            assertEquals(expected, records.specFingerprint(mapper.fromString(RunSpec.class, REORDERED)));
        }
        final var input = home.resolve("reordered.json");
        Files.writeString(input, REORDERED);
        assertEquals(expected, childDigests(input).getFirst());
    }

    @Test
    void payloadChangesCannotMatchThePinnedIdentity() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            final var records = new KnowledgeRecords(support.journal(), mapper);
            final var expected = records.specFingerprint(mapper.fromString(RunSpec.class, SPEC));
            final var inputs = new ArrayList<Path>();
            final var expectedDigests = new ArrayList<String>();
            for (final var changed : changedSpecs()) {
                final var digest = records.specFingerprint(mapper.fromString(RunSpec.class, changed));
                assertNotEquals(expected, digest);
                expectedDigests.add(digest);
                inputs.add(Files.writeString(home.resolve("changed-" + inputs.size() + ".json"), changed));
            }
            assertEquals(expectedDigests, childDigests(inputs.toArray(Path[]::new)));
        }
    }

    private String[] changedSpecs() {
        return new String[] {
            SPEC.replace("read only", "write allowed"),
            SPEC.replace("\"g1\"", "\"g2\""),
            SPEC.replace("9007199254740993", "9007199254740992"),
            SPEC.replace("\"first\",\"second\"", "\"second\",\"first\""),
            SPEC.replace("\"origin\"", "\"other\"")
        };
    }

    @Test
    void privacySelectionAndAmbiguityUseTheInstalledSpecIdentity() throws Exception {
        final var input = home.resolve("privacy-spec.json");
        Files.writeString(input, REORDERED);
        final var identity = childDigests(input).getFirst();
        for (final var copies : new int[] {1, 2}) {
            try (final var support = new ArtifactTestSupport(home.resolve("privacy-" + copies))) {
                final var mapper = support.mapper();
                final var records = new KnowledgeRecords(support.journal(), mapper);
                final var coordinator = new CoordinatorRecords(support.journal(), mapper);
                final var spec = mapper.fromString(RunSpec.class, SPEC);
                final var runs = IntStream.range(0, copies)
                        .mapToObj(index -> new Run(
                                "run-" + index,
                                spec,
                                "owner",
                                "intent",
                                RunStatus.RUNNING,
                                1,
                                1,
                                true,
                                false,
                                "attempt-" + index,
                                "boot",
                                123,
                                "start",
                                null,
                                null,
                                null,
                                null,
                                Map.of("checkpoint", "private content"),
                                null))
                        .collect(toMap(Run::id, run -> run));
                coordinator.publish(records.revision(), new Commit(runs, Map.of(), Map.of(), Map.of()));
                final var revision = records.revision();
                for (final var changed : changedSpecs()) {
                    coordinator.purgeExcludedKnowledge(
                            records.revision(),
                            Set.of(records.specFingerprint(mapper.fromString(RunSpec.class, changed))));
                    assertEquals(revision, records.revision(), "Changed specs must not select these runs");
                }
                if (copies == 2) {
                    assertEquals(
                            "reconciliation-required",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> coordinator.purgeExcludedKnowledge(
                                                    records.revision(), Set.of(identity)))
                                    .code());
                    assertEquals(revision, records.revision(), "Ambiguous ownership must not publish a fence");
                } else {
                    coordinator.purgeExcludedKnowledge(records.revision(), Set.of(identity));
                    final var redacted = coordinator.read().state().runs().get("run-0");
                    assertTrue(redacted.cancelRequested());
                    assertTrue(redacted.claimsHeld(), "Privacy must not release live worker claims");
                    assertTrue(redacted.checkpoints().isEmpty());
                    assertFalse(records.entries("run-privacy-fence").isEmpty());
                }
            }
        }
    }

    private List<String> childDigests(final Path... inputs) throws Exception {
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-XX:ActiveProcessorCount=2",
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                BestieSpecIdentityTest.class.getName(),
                home.resolve("child").toString()));
        for (final var input : inputs) {
            command.add(input.toString());
        }
        final var process = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Spec identity child must exit");
            assertEquals(0, process.exitValue());
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .lines()
                    .toList();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Spec identity child must close");
            }
        }
    }

    public static void main(final String[] args) throws Exception {
        try (final var mapper =
                FixtureJsonMappers.forRecords(RunSpec.class, BestieConfigurationFingerprint.Document.class)) {
            final var records =
                    new KnowledgeRecords(new BestieJournal(Path.of(args[0]).resolve("journal")), mapper);
            for (int i = 1; i < args.length; i++) {
                System.out.println(
                        records.specFingerprint(mapper.fromString(RunSpec.class, Files.readString(Path.of(args[i])))));
            }
        }
    }
}
