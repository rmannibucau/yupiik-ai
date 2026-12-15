/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.github.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.github.model.TaskState;
import io.yupiik.ia.agent.github.store.TaskStore;
import io.yupiik.ia.agent.github.support.BotJsonMapper;
import io.yupiik.ia.agent.github.support.BotTestConfiguration;
import io.yupiik.ia.agent.github.support.TaskFixtures;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BotMaintenanceTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final String OLD =
            NOW.minus(Duration.ofHours(24)).minusSeconds(1).toString();

    @TempDir
    Path home;

    @Test
    void maintenanceExpiresOnlyPastTheCutoffAndSkipsTheWorkerLease() throws Exception {
        try (final var json = BotJsonMapper.create(key -> Optional.empty())) {
            final var conf = BotTestConfiguration.home(home);
            final var store = new TaskStore(conf, json);
            final var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            final var diagnostics = new TaskDiagnostics(home, json, clock);
            final var maintenance = new BotMaintenance(store, clock, diagnostics, conf);
            final var expired = publishing(store, "expired", Map.of());
            final var busy = publishing(store, "busy", Map.of());
            final var boundary = publishing(
                    store,
                    "boundary",
                    Map.of("createdAt", NOW.minus(Duration.ofHours(24)).toString()));
            final var recent = publishing(store, "recent", Map.of("createdAt", NOW.toString()));
            final var recentStage = publishing(store, "recent stage", Map.of("publishingStagedAt", NOW.toString()));
            final var missingStage = publishing(store, "missing stage", Map.of("publishingStagedAt", ""));
            final var recentAttempt = publishing(
                    store,
                    "recent attempt",
                    Map.of("kind", "fix", "startedAt", NOW.toString(), "fixTarget", Map.of("headSha", "a".repeat(40))));
            final var malformed = publishing(store, "malformed", Map.of("createdAt", "not an instant"));
            final var record = home.resolve(diagnostics.capture(
                    store.transaction(state -> state.task(expired).document()), "publication", null, null));
            final var before = Files.readString(home.resolve("state.json"));
            assertEquals(0, maintenance.purge(Duration.ofDays(7), true));
            assertEquals(before, Files.readString(home.resolve("state.json")));
            assertFalse(Files.exists(home.resolve("task-" + expired + ".lock")));
            try (final var channel = FileChannel.open(
                            home.resolve("task-" + busy + ".lock"),
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE);
                    final var lease = channel.lock()) {
                assertTrue(lease.isValid());
                assertEquals(0, maintenance.purge(Duration.ofDays(7)));
                assertEquals(
                        TaskState.publishing,
                        store.transaction(state -> state.task(busy).state()));
            }
            final var failed = store.transaction(state -> state.task(expired).document());
            assertEquals(TaskState.failed, failed.state());
            assertEquals(NOW.toString(), failed.completedAt());
            assertEquals("UnpublishedTaskExpired", failed.lastError());
            assertNull(failed.result());
            assertTrue(Files.exists(record));
            assertEquals(expired, store.transaction(state -> state.receipts().get("expired")));
            assertEquals(0, maintenance.purge(Duration.ofDays(7)));
            assertEquals(
                    TaskState.failed,
                    store.transaction(state -> state.task(busy).state()));
            for (final var id : List.of(boundary, recent, recentStage, missingStage, recentAttempt, malformed)) {
                assertEquals(
                        TaskState.publishing,
                        store.transaction(state -> state.task(id).state()),
                        id);
            }
        }
    }

    @Test
    void legacyWrongBaseExpiresLocallyButEveryWriteClaimAndUnknownProtocolIsPreserved() throws Exception {
        try (final var json = BotJsonMapper.create(key -> Optional.empty())) {
            final var conf = BotTestConfiguration.home(home);
            final var store = new TaskStore(conf, json);
            final var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            final var maintenance = new BotMaintenance(store, clock, new TaskDiagnostics(home, json, clock), conf);
            final var attempt = Files.createDirectory(home.resolve("retained-attempt"));
            final var legacyFields = Map.<String, Object>of(
                    "kind",
                    "fix",
                    "startedAt",
                    OLD,
                    "attemptDirectory",
                    attempt.toString(),
                    "fixTarget",
                    Map.of("headSha", "a".repeat(40)));
            final var safe = publishing(store, "legacy", legacyFields);
            wrongBaseResult(store, safe);

            final var protectedTasks = new HashMap<String, Map<String, Object>>();
            for (final var evidence : List.of(
                    Map.of("publicationIntent", "marker"),
                    Map.of("publicationFailure", true),
                    Map.of("reviewIntent", "marker"),
                    Map.of("reviewIntentSha", "head"),
                    Map.of("discussionPublishIntent", "marker"),
                    Map.of("discussionPublishedUrl", "url"),
                    Map.of("commentUrl", "url"),
                    Map.of("reviewUrl", "url"),
                    Map.of("prUrl", "url"),
                    Map.of("forkProvisionIntent", Map.of("upstream", "owner/repo")),
                    Map.of("strictSolvePublication", Map.of("refIntent", true)),
                    Map.of("fixPublication", Map.of("cas", Map.of("intent", true))),
                    Map.of("fixPublication", Map.of("tree", Map.of("intent", true))),
                    Map.of("fixPublication", "malformed"),
                    Map.of("unknownLegacyClaim", true))) {
                final var fields = new HashMap<>(legacyFields);
                fields.putAll(evidence);
                final var id = publishing(store, "protected-" + protectedTasks.size(), fields);
                wrongBaseResult(store, id);
                protectedTasks.put(
                        id,
                        store.transaction(
                                state -> TaskFixtures.map(state.task(id).document())));
            }
            final var compatibility = publishing(
                    store,
                    "compatibility",
                    Map.of("kind", "solve", "startedAt", OLD, "strictSolveBaseSha", "a".repeat(40)));
            final var existingPr = publishing(store, "prior PR", Map.of("result", Map.of("prUrl", "url")));
            final var existingReview = publishing(store, "prior review", Map.of("result", Map.of("reviewId", 1)));

            assertEquals(0, maintenance.purge(Duration.ofDays(7)));
            final var rejected = store.transaction(state -> state.task(safe).document());
            assertEquals(TaskState.failed, rejected.state());
            assertEquals("LegacyFixWrongBase", rejected.lastError());
            assertEquals(attempt.toString(), rejected.attemptDirectory());
            assertTrue(Files.isDirectory(attempt));
            assertNull(rejected.publicationIntent());
            assertEquals(safe, store.transaction(state -> state.receipts().get("legacy")));
            for (final var id : List.of(compatibility, existingPr, existingReview)) {
                assertEquals(
                        TaskState.publishing,
                        store.transaction(state -> state.task(id).state()),
                        id);
            }
            for (final var entry : protectedTasks.entrySet()) {
                assertEquals(
                        entry.getValue(),
                        store.transaction(state ->
                                TaskFixtures.map(state.task(entry.getKey()).document())),
                        entry.getKey());
            }
        }
    }

    private static String publishing(final TaskStore store, final String receipt, final Map<String, Object> fields) {
        final var data = new HashMap<String, Object>();
        data.put("kind", "help");
        data.put("createdAt", OLD);
        data.put("result", Map.of("summary", "staged"));
        data.putAll(fields);
        return store.transaction(state -> {
            final var id = state.enqueue(receipt, TaskFixtures.task(data));
            state.task(id).state(TaskState.publishing);
            if (!"".equals(data.get("publishingStagedAt"))) {
                state.task(id).recovery().put("publishingStagedAt", data.getOrDefault("publishingStagedAt", OLD));
            } else {
                state.task(id).recovery().remove("publishingStagedAt");
            }
            if (data.containsKey("startedAt")) {
                state.task(id).attempts(1);
            }
            return id;
        });
    }

    private static void wrongBaseResult(final TaskStore store, final String id) {
        store.transaction(state -> {
            state.task(id)
                    .result(TaskFixtures.result(Map.of(
                            "taskId", id, "summary", "Legacy fix", "strictSolve", Map.of("baseSha", "b".repeat(40)))));
            return null;
        });
    }

    @Test
    void purgesOnlyExpiredCleanTerminalTasksAndKeepsReceipts() throws Exception {
        try (final var json = BotJsonMapper.create(key -> Optional.empty())) {
            final var store = new TaskStore(BotTestConfiguration.home(home), json);
            final var now = Instant.parse("2026-11-11T00:00:00Z");
            store.transaction(state -> {
                for (final var status : List.of("done", "failed", "running", "publishing", "pending")) {
                    final var id = state.enqueue(
                            status,
                            TaskFixtures.task(Map.of(
                                    "completedAt", now.minus(Duration.ofDays(8)).toString())));
                    state.task(id).state(TaskState.valueOf(status));
                }
                final var retained = state.enqueue(
                        "secret-bearing",
                        TaskFixtures.task(Map.of(
                                "completedAt",
                                now.minus(Duration.ofDays(8)).toString(),
                                "attemptDirectory",
                                "/private/attempt")));
                state.task(retained).state(TaskState.done);
                final var fresh = state.enqueue("fresh", TaskFixtures.task(Map.of("completedAt", now.toString())));
                state.task(fresh).state(TaskState.done);
                return null;
            });
            final var clock = Clock.fixed(now, ZoneOffset.UTC);
            final var diagnostics = new TaskDiagnostics(home, json, clock);
            final var tasks = store.transaction(state -> state.list());
            for (final var task : tasks) {
                diagnostics.capture(task, "execution", new IllegalStateException("private"), 1);
            }
            final var originalState = Files.readString(home.resolve("state.json"));
            final var originalDiagnostics = new HashMap<String, String>();
            for (final var task : tasks) {
                originalDiagnostics.put(task.id(), diagnostics.read(task.id()));
            }
            final var purgedIds = store.transaction(state ->
                    List.of(state.receipts().get("done"), state.receipts().get("failed")));
            final var maintenance = new BotMaintenance(store, clock, diagnostics, BotTestConfiguration.home(home));
            assertEquals(2, maintenance.purge(Duration.ofDays(7), true));
            assertEquals(originalState, Files.readString(home.resolve("state.json")));
            for (final var task : tasks) {
                assertEquals(originalDiagnostics.get(task.id()), diagnostics.read(task.id()));
            }
            assertEquals(2, maintenance.purge(Duration.ofDays(7)));
            for (final var task : tasks) {
                if (purgedIds.contains(task.id())) {
                    assertFalse(Files.exists(home.resolve("diagnostics").resolve(task.id())));
                } else {
                    assertEquals(originalDiagnostics.get(task.id()), diagnostics.read(task.id()));
                }
            }
            assertEquals(5, store.transaction(state -> state.list().size()).intValue());
            assertEquals(7, store.transaction(state -> state.receipts().size()).intValue());
            final var receipt = store.transaction(state -> state.enqueue("done", TaskFixtures.task(Map.of())));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> store.transaction(
                            state -> TaskFixtures.map(state.task(receipt).document())));
            assertThrows(IllegalArgumentException.class, () -> maintenance.purge(Duration.ZERO));
        }
    }

    @Test
    void failedPrivateDeletionKeepsTaskAndReceiptsForAnotherPurge() throws Exception {
        try (final var json = BotJsonMapper.create(key -> Optional.empty())) {
            final var store = new TaskStore(BotTestConfiguration.home(home), json);
            final var now = Instant.parse("2026-11-11T00:00:00Z");
            final var clock = Clock.fixed(now, ZoneOffset.UTC);
            final var id = store.transaction(state -> {
                final var created = state.enqueue(
                        "expired",
                        TaskFixtures.task(Map.of(
                                "completedAt", now.minus(Duration.ofDays(8)).toString())));
                state.task(created).state(TaskState.failed);
                return created;
            });
            final var other = store.transaction(state -> state.enqueue("other", TaskFixtures.task(Map.of())));
            final var diagnostics = new TaskDiagnostics(home, json, clock);
            final var record = home.resolve(diagnostics.capture(
                    store.transaction(state -> state.task(id).document()), "execution", null, 1));
            diagnostics.capture(store.transaction(state -> state.task(other).document()), "execution", null, 2);
            final var otherDiagnostic = diagnostics.read(other);
            final var originalState = Files.readString(home.resolve("state.json"));
            final var saved = home.resolve("saved-diagnostic.json");
            Files.move(record, saved);
            Files.createDirectory(record);
            final var maintenance = new BotMaintenance(store, clock, diagnostics, BotTestConfiguration.home(home));
            assertThrows(UncheckedIOException.class, () -> maintenance.purge(Duration.ofDays(7)));
            assertEquals(originalState, Files.readString(home.resolve("state.json")));
            assertEquals(
                    TaskState.failed, store.transaction(state -> state.task(id).state()));
            assertEquals(otherDiagnostic, diagnostics.read(other));

            Files.delete(record);
            Files.move(saved, record);
            assertEquals(1, maintenance.purge(Duration.ofDays(7)));
            assertFalse(Files.exists(record.getParent()));
            assertEquals("[]", diagnostics.read(id));
            assertEquals(otherDiagnostic, diagnostics.read(other));
            assertEquals(
                    other, store.transaction(state -> state.list().getFirst().id()));
            assertEquals(id, store.transaction(state -> state.receipts().get("expired")));
            assertEquals(2, store.transaction(state -> state.receipts().size()).intValue());
        }
    }
}
