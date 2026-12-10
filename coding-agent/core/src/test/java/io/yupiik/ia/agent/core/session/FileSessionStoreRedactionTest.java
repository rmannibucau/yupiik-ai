/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class FileSessionStoreRedactionTest {
    @TempDir
    Path home;

    private static final String KEEP =
            "{\"at\":7,\"role\":\"system\",\"name\":\"project\",\"content\":\"/project\",\"custom\":true}\n"
                    + "{ \"role\" : \"user\", \"content\" : \"unrelated\" }\r\n\n";
    private static final String REMOVE = "{\"at\":8,\"role\":\"assistant\",\"content\":\"Derived advice\"}\n";

    @Test
    void exactTrustedEventDispositionsJoinSelectedAndUnrelatedCopiesAcrossRestart(final JsonMapper mapper)
            throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var directory = key(store, id);
        final var selected = mapper.toString(SubagentInvocationHistory.entry(
                9,
                new AgentEvent.SubagentInvocationChanged(
                        "succeeded",
                        1,
                        false,
                        "private result",
                        id,
                        "owned-child",
                        "private name",
                        home.toAbsolutePath().normalize())));
        final var unrelated = mapper.toString(SubagentInvocationHistory.entry(
                10,
                new AgentEvent.SubagentInvocationChanged(
                        "running",
                        1,
                        false,
                        "unrelated task",
                        id,
                        "other-child",
                        "other name",
                        home.toAbsolutePath().normalize(),
                        1234L,
                        new Message.Identity("local", "child-model", "worker"))));
        final var original = KEEP + REMOVE + selected + '\n' + unrelated + '\n';
        final var expected = KEEP + unrelated + '\n';
        final var copies = List.of(
                store.path(id),
                Path.of(store.path(id) + ".bak"),
                Path.of(store.path(id) + ".tmp--42"),
                Path.of(store.path(id) + ".gz"),
                Path.of(store.path(id) + ".gz.bak"),
                store.dir().resolve(id + ".jsonl"),
                store.dir().resolve(id + ".jsonl.gz"));
        for (final var copy : copies) {
            write(copy, original);
        }
        final var imported = store.dir().resolve("ordinary-import.jsonl");
        Files.writeString(imported, original);
        final var stage = Path.of(store.path(id) + ".redact-" + UUID.randomUUID());
        Files.writeString(stage, selected.substring(0, 15));
        final var selectedDigest = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(("event-v1\n" + selected).getBytes(StandardCharsets.UTF_8)));
        final var unrelatedDigest = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(("event-v1\n" + unrelated).getBytes(StandardCharsets.UTF_8)));
        assertThrows(
                IOException.class,
                () -> store.redactClosedSession(id, directory, Set.of(digest()), Map.of(selectedDigest, true)),
                "Missing unrelated disposition must hold before mutation");
        for (final var copy : copies) {
            assertEquals(original, read(copy));
        }
        assertTrue(Files.exists(stage));
        for (final var restarted : List.of(store, store(mapper))) {
            restarted.redactClosedSession(
                    id, directory, Set.of(digest()), Map.of(selectedDigest, true, unrelatedDigest, false));
            for (final var copy : copies) {
                assertEquals(expected, read(copy));
            }
            assertFalse(Files.exists(stage));
            assertEquals(original, Files.readString(imported));
            assertEquals(
                    "unrelated task",
                    restarted.subagentInvocations(id).getFirst().summary());
            assertEquals(1234L, restarted.subagentInvocations(id).getFirst().occurredAt());
            assertEquals(
                    "child-model",
                    restarted.subagentInvocations(id).getFirst().identity().model());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"running", "succeeded", "failed", "budget_exhausted", "cancelled", "continuing", "taken_over"})
    void runtimeEventWithoutTrustedExposureHoldsEveryCopyAcrossRestart(final String state, final JsonMapper mapper)
            throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        Files.writeString(store.path(id), KEEP + REMOVE);
        // The real production listener and writer, not a fixture-authored event JSON line.
        new SubagentInvocationHistory()
                .onInvocation(
                        new AgentEvent.SubagentInvocationChanged(
                                state,
                                1,
                                "budget_exhausted".equals(state),
                                "Derived advice",
                                id,
                                "synthetic-child",
                                "synthetic-private-name",
                                home.toAbsolutePath().normalize(),
                                1234L,
                                new Message.Identity("local", "child-model", "worker")),
                        store,
                        Clock.systemUTC());
        final var original = Files.readString(store.path(id));
        assertTrue(original.contains("\"event\":\"subagent-invocation-changed\""));
        assertEquals(1, store.subagentInvocations(id).size());
        final var copies = List.of(
                store.path(id),
                Path.of(store.path(id) + ".bak"),
                Path.of(store.path(id) + ".tmp--42"),
                Path.of(store.path(id) + ".gz"),
                Path.of(store.path(id) + ".gz.bak"),
                store.dir().resolve(id + ".jsonl"),
                store.dir().resolve(id + ".jsonl.gz"));
        for (final var copy : copies) {
            write(copy, original);
        }
        final var imported = store.dir().resolve("ordinary-import.jsonl");
        Files.writeString(imported, original);
        final var preset = store.sessionDir(id).resolve("preset.json");
        Files.writeString(preset, "{\"providerId\":\"local\",\"model\":\"synthetic\"}");
        final var presetBytes = Files.readAllBytes(preset);
        final var stage = Path.of(store.path(id) + ".redact-" + UUID.randomUUID());
        Files.writeString(stage, KEEP.substring(0, 20));
        // Even an exact summary/selected assistant-text match is not event exposure authority.
        for (final var restarted : List.of(store, store(mapper))) {
            for (final var selection : List.of(Set.<String>of(), Set.of(digest()))) {
                assertEquals(
                        "Unresolved transcript event exposure",
                        assertThrows(IOException.class, () -> restarted.redactClosedSession(id, key, selection))
                                .getMessage());
                for (final var copy : copies) {
                    assertEquals(original, read(copy));
                }
                assertTrue(Files.exists(stage));
                assertArrayEquals(presetBytes, Files.readAllBytes(preset));
                assertEquals(original, Files.readString(imported));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "unknown",
                "role",
                "nested-summary",
                "extra-payload",
                "duplicate-nested",
                "wrong-session",
                "fractional-invocation",
                "fractional-time",
                "nested-identity",
                "extra-identity",
                "invalid-state"
            })
    void eventSchemaAmbiguityNeverAuthorizesDeletion(final String variant, final JsonMapper mapper) throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        Files.writeString(store.path(id), KEEP + REMOVE);
        final var event = mapper.toString(SubagentInvocationHistory.entry(
                9,
                new AgentEvent.SubagentInvocationChanged(
                        "succeeded",
                        1,
                        false,
                        "Derived advice",
                        id,
                        "synthetic-child",
                        "synthetic-name",
                        home.toAbsolutePath().normalize())));
        final var invalid =
                switch (variant) {
                    case "unknown" -> event.replace("subagent-invocation-changed", "unknown-event");
                    case "role" ->
                        event.replace("\"event\":", "\"role\":\"assistant\",\"content\":\"Derived advice\",\"event\":");
                    case "nested-summary" ->
                        event.replace("\"summary\":\"Derived advice\"", "\"summary\":{\"text\":\"Derived advice\"}");
                    case "extra-payload" ->
                        event.replace("\"summary\":", "\"payload\":{\"content\":\"Derived advice\"},\"summary\":");
                    case "duplicate-nested" ->
                        event.replace(
                                "\"summary\":\"Derived advice\"",
                                "\"summary\":{\"text\":\"Derived advice\",\"text\":\"unrelated\"}");
                    case "wrong-session" -> event.replace(id, "another-session");
                    case "fractional-invocation" -> event.replace("\"invocation\":1", "\"invocation\":1.5");
                    case "fractional-time" -> event.replace("\"occurredAt\":null", "\"occurredAt\":1.5");
                    case "nested-identity" -> event.replace("\"summary\":", "\"identity\":{\"model\":{}},\"summary\":");
                    case "extra-identity" ->
                        event.replace("\"summary\":", "\"identity\":{\"unknown\":\"data\"},\"summary\":");
                    case "invalid-state" -> event.replace("succeeded", "unknown-state");
                    default -> throw new IllegalArgumentException(variant);
                };
        assertNotEquals(event, invalid);
        final var copy = Path.of(store.path(id) + ".bak");
        Files.writeString(copy, invalid + '\n');
        final var expected =
                switch (variant) {
                    case "unknown" -> "Unknown transcript record";
                    case "duplicate-nested" -> "Ambiguous transcript fields";
                    default -> "Invalid transcript event record";
                };
        assertEquals(
                expected,
                assertThrows(IOException.class, () -> store.redactClosedSession(id, key, Set.of(digest())))
                        .getMessage());
        final var invalidDigest = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(("event-v1\n" + invalid).getBytes(StandardCharsets.UTF_8)));
        assertEquals(
                expected,
                assertThrows(
                                IOException.class,
                                () -> store.redactClosedSession(id, key, Set.of(digest()), Map.of(invalidDigest, true)))
                        .getMessage(),
                "Even exact external selection cannot bypass malformed/unknown/duplicate event holds");
        assertEquals(KEEP + REMOVE, Files.readString(store.path(id)));
        assertEquals(invalid + '\n', Files.readString(copy));
    }

    @Test
    void rewritesEveryControlledCopyWithoutReserializingUnrelatedRecords(final JsonMapper mapper) throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        final var copies = List.of(
                store.path(id),
                Path.of(store.path(id) + ".bak"),
                Path.of(store.path(id) + ".tmp--42"),
                Path.of(store.path(id) + ".gz"),
                Path.of(store.path(id) + ".gz.bak"),
                store.dir().resolve(id + ".jsonl"),
                store.dir().resolve(id + ".jsonl.gz"));
        for (final var copy : copies) {
            write(copy, KEEP + REMOVE);
        }
        final var imported = store.dir().resolve("ordinary-import.jsonl");
        Files.writeString(imported, KEEP + REMOVE);
        final var preset = store.sessionDir(id).resolve("preset.json");
        Files.writeString(preset, "{\"providerId\":\"local\",\"model\":\"fixture\"}");
        final var presetBytes = Files.readAllBytes(preset);
        store.redactClosedSession(id, key, Set.of(digest()));
        for (final var copy : copies) {
            assertEquals(KEEP, read(copy));
        }
        assertArrayEquals(presetBytes, Files.readAllBytes(preset));
        assertEquals(KEEP + REMOVE, Files.readString(imported));
        // Ordinary replacement after redaction cannot recreate a backup containing removed text.
        store.replace(id, store.load(id));
        assertFalse(Files.readString(Path.of(store.path(id) + ".bak")).contains("Derived advice"));
    }

    @Test
    void restartDiscardsPartialFilteredStagingAndFinishesRemainingCopies(final JsonMapper mapper) throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        // Simulate a crash after the first atomic replacement, before rewriting its old backup.
        Files.writeString(store.path(id), KEEP);
        Files.writeString(Path.of(store.path(id) + ".bak"), KEEP + REMOVE);
        final var leftover = Path.of(store.path(id) + ".redact-" + UUID.randomUUID());
        Files.writeString(leftover, KEEP.substring(0, 20));
        assertFalse(Files.readString(leftover).contains("Derived advice"));
        final var restarted = store(mapper);
        restarted.redactClosedSession(id, key, Set.of(digest()));
        assertEquals(KEEP, Files.readString(store.path(id)));
        assertEquals(KEEP, Files.readString(Path.of(store.path(id) + ".bak")));
        assertFalse(Files.exists(leftover));
        restarted.redactClosedSession(id, key, Set.of(digest()));
        assertEquals(KEEP, Files.readString(Path.of(store.path(id) + ".bak")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "unknown",
                "short-name",
                "corrupt",
                "trailing-json",
                "duplicate-content",
                "gzip",
                "oversize",
                "oversize-stage",
                "hardlink",
                "symlink",
                "structured",
                "wrong-key"
            })
    void ambiguityDoesNotPartiallyRewrite(final String ambiguity, final JsonMapper mapper) throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        Files.writeString(store.path(id), KEEP + REMOVE);
        final var copy = Path.of(store.path(id) + ".bak");
        switch (ambiguity) {
            case "unknown" -> Files.writeString(store.sessionDir(id).resolve(id + ".txt"), REMOVE);
            case "short-name" -> Files.writeString(store.sessionDir(id).resolve("x"), REMOVE);
            case "corrupt" -> Files.writeString(copy, "{not JSON}\n");
            case "trailing-json" -> Files.writeString(copy, "{\"role\":\"user\",\"content\":\"unrelated\"}" + REMOVE);
            case "duplicate-content" ->
                Files.writeString(
                        copy, "{\"role\":\"assistant\",\"content\":\"Derived advice\",\"content\":\"unrelated\"}\n");
            case "gzip" -> Files.writeString(Path.of(store.path(id) + ".gz"), "not gzip");
            case "oversize" -> Files.write(copy, new byte[8 * 1024 * 1024 + 1]);
            case "oversize-stage" ->
                Files.write(Path.of(store.path(id) + ".redact-" + UUID.randomUUID()), new byte[8 * 1024 * 1024 + 1]);
            case "hardlink" -> Files.createLink(copy, store.path(id));
            case "symlink" -> Files.createSymbolicLink(copy, store.path(id));
            case "structured" ->
                Files.writeString(copy, "{\"role\":\"assistant\",\"content\":[{\"text\":\"Derived advice\"}]}\n");
            case "wrong-key" -> {
                /* tested by the supplied identity */
            }
            default -> throw new IllegalArgumentException(ambiguity);
        }
        assertThrows(
                IOException.class,
                () -> store.redactClosedSession(id, "wrong-key".equals(ambiguity) ? "unknown" : key, Set.of(digest())));
        assertEquals(KEEP + REMOVE, Files.readString(store.path(id)));
    }

    @Test
    void interruptedRewriteIsRetryableWithoutUnfilteredStaging(final JsonMapper mapper) throws Exception {
        final var store = store(mapper);
        final var id = store.create();
        final var key = key(store, id);
        Files.writeString(store.path(id), KEEP + REMOVE);
        Files.writeString(Path.of(store.path(id) + ".bak"), KEEP + REMOVE);
        try (final var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            worker.submit(() -> {
                        Thread.currentThread().interrupt();
                        assertThrows(IOException.class, () -> store.redactClosedSession(id, key, Set.of(digest())));
                        return null;
                    })
                    .get(10, TimeUnit.SECONDS);
        }
        try (final var files = Files.list(store.sessionDir(id))) {
            for (final var stage : files.filter(
                            path -> path.getFileName().toString().contains(".redact-"))
                    .toList()) {
                assertFalse(Files.readString(stage).contains("Derived advice"));
            }
        }
        store(mapper).redactClosedSession(id, key, Set.of(digest()));
        assertEquals(KEEP, Files.readString(store.path(id)));
        assertEquals(KEEP, Files.readString(Path.of(store.path(id) + ".bak")));
    }

    @Test
    void serializesWithLocalReplaceLock(final JsonMapper mapper) throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var configuration = configuration(mapper);
        final var store = new FileSessionStore(configuration, mapper, Clock.systemUTC()) {
            @Override
            public long now() {
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (final InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
                return super.now();
            }
        };
        final var id = store.create();
        final var key = key(store, id);
        Files.writeString(store.path(id), KEEP + REMOVE);
        try (final var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            final var append = workers.submit(() -> store.replace(id, List.of(Message.user("late unrelated"))));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            final var rewrite = workers.submit(() -> {
                store.redactClosedSession(id, key, Set.of(digest()));
                return true;
            });
            assertFalse(rewrite.isDone());
            release.countDown();
            append.get(10, TimeUnit.SECONDS);
            assertTrue(rewrite.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertFalse(Files.readString(store.path(id)).contains("Derived advice"));
        assertTrue(Files.readString(store.path(id)).contains("late unrelated"));
    }

    private FileSessionStore store(final JsonMapper mapper) {
        return new FileSessionStore(configuration(mapper), mapper, Clock.systemUTC());
    }

    private CodingAgentConfiguration configuration(final JsonMapper mapper) {
        return mapper.fromString(
                CodingAgentConfiguration.class,
                mapper.toString(Map.of("storageHome", home.toString(), "workingDir", home.toString())));
    }

    private String key(final FileSessionStore store, final String id) throws IOException {
        Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(store.sessionDir(id), PosixFilePermissions.fromString("rwx------"));
        return Files.readAttributes(store.sessionDir(id), BasicFileAttributes.class)
                .fileKey()
                .toString();
    }

    private String digest() throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest("assistant\nDerived advice".getBytes(StandardCharsets.UTF_8)));
    }

    private void write(final Path path, final String text) throws IOException {
        if (path.toString().contains(".jsonl.gz")) {
            try (final var gzip = new GZIPOutputStream(Files.newOutputStream(path))) {
                gzip.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } else {
            Files.writeString(path, text);
        }
    }

    private String read(final Path path) throws IOException {
        if (path.toString().contains(".jsonl.gz")) {
            try (final var gzip = new GZIPInputStream(Files.newInputStream(path))) {
                return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return Files.readString(path);
    }
}
