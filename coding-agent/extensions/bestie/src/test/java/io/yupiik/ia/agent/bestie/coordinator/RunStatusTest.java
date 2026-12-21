/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunStatusTest {
    @TempDir
    Path root;

    @Test
    void classificationPreservesUncertainAndContinuationStates() {
        final var active =
                Set.of(RunStatus.PREPARING, RunStatus.RUNNING, RunStatus.FINISHING, RunStatus.CANCELLATION_PENDING);
        final var terminal = Set.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED);
        for (final var status : RunStatus.values()) {
            assertEquals(active.contains(status), status.active(), status.name());
            assertEquals(terminal.contains(status), status.terminal(), status.name());
        }
    }

    @Test
    void generatedFusionCodecsPreserveAllDurableAndProjectionWireNames() {
        try (final var json = new Json()) {
            for (final var status : RunStatus.values()) {
                final var literal = "\"" + status.toJsonString() + "\"";
                assertEquals(literal, json.mapper.toString(status));
                assertEquals(status, json.mapper.fromString(RunStatus.class, literal));
                final var run = run(json.mapper, status);
                assertEquals(
                        status,
                        json.mapper
                                .fromString(CoordinatorModels.Run.class, json.mapper.toString(run))
                                .status());
                assertTrue(json.mapper.toString(run).contains("\"status\":" + literal));
                final var view = new CoordinatorModels.RunView(
                        "run", "task", "v1", "manual", status, 7, 1, true, false, null, null, null, null);
                assertTrue(json.mapper.toString(view).contains("\"status\":" + literal));
                assertEquals(view, json.mapper.fromString(CoordinatorModels.RunView.class, json.mapper.toString(view)));
            }
            assertEquals("\"cancellation-pending\"", json.mapper.toString(RunStatus.CANCELLATION_PENDING));
            assertEquals("\"reconciliation-required\"", json.mapper.toString(RunStatus.RECONCILIATION_REQUIRED));
        }
    }

    @Test
    void unknownNullAndMissingDurableStatusFailClosed() {
        try (final var json = new Json()) {
            for (final var invalid : List.of("\"future-state\"", "\"RUNNING\"", "\"\"", "null")) {
                assertThrows(
                        RuntimeException.class,
                        () -> json.mapper.fromString(CoordinatorModels.Run.class, "{\"status\":" + invalid + "}"));
                assertThrows(
                        RuntimeException.class,
                        () -> json.mapper.fromString(CoordinatorModels.RunView.class, "{\"status\":" + invalid + "}"));
            }
            assertThrows(RuntimeException.class, () -> json.mapper.fromString(CoordinatorModels.Run.class, "{}"));
            assertThrows(RuntimeException.class, () -> json.mapper.fromString(CoordinatorModels.RunView.class, "{}"));
            assertThrows(RuntimeException.class, () -> json.mapper.fromString(RunStatus.class, "\"future-state\""));
        }
    }

    @Test
    void typedCancellationPreservesTerminalEffectsAndUncertainClaimsDurably() {
        try (final var json = new Json()) {
            for (final var status : RunStatus.values()) {
                {
                    final var journal = new BestieJournal(root.resolve(status.name()));
                    seed(journal, json.mapper, run(json.mapper, status));
                    try (final var coordinator = coordinator(journal, json.mapper)) {
                        final var next = coordinator.cancel("cli", "cancel", "run", 7);
                        final var uncertain = status.active() || status == RunStatus.RECONCILIATION_REQUIRED;
                        assertEquals(
                                status.terminal() || status == RunStatus.FINISHING
                                        ? status
                                        : uncertain ? RunStatus.RECONCILIATION_REQUIRED : RunStatus.CANCELLED,
                                next.status());
                        assertEquals(status.terminal() || uncertain, next.claimsHeld());
                        assertEquals(7, next.generation());
                        assertEquals(next, coordinator.cancel("cli", "cancel", "run", 7));
                        assertEquals(
                                next,
                                new CoordinatorRecords(journal, json.mapper)
                                        .observe()
                                        .runs()
                                        .getFirst());
                        assertTrue(json.mapper
                                .toString(next)
                                .contains("\"status\":\"" + next.status().toJsonString() + "\""));
                    }
                }
            }
        }
    }

    @Test
    void cancellationReceiptReplayUsesOneFreshPrivacyAwareRecovery() throws Exception {
        try (final var json = new Json()) {
            final var syncs = new AtomicInteger();
            final var directory = root.resolve("journal");
            final var journal = new BestieJournal(directory, path -> {
                syncs.incrementAndGet();
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            seed(journal, json.mapper, run(json.mapper, RunStatus.SUCCEEDED));
            try (final var coordinator = coordinator(journal, json.mapper)) {
                final var cancelled = coordinator.cancel("cli", "cancel", "run", 7);
                assertFalse(cancelled.cancelRequested(), "Cancellation cannot undo a completed effect");
                final var unrelated = journal.commit(
                        "unrelated", journal.snapshot().revision(), "unrelated", "other", new byte[] {1});
                final var fence =
                        journal.commit("privacy", unrelated.sequence(), "run-privacy-fence", "run", new byte[] {2});

                syncs.set(0);
                final var replay = coordinator.cancel("cli", "cancel", "run", 7);
                assertEquals(4, syncs.get(), "One recovery retains all four namespace syncs");
                assertEquals(RunStatus.SUCCEEDED, replay.status());
                assertTrue(replay.cancelRequested(), "Replay must observe a fence written after cancellation");
                assertEquals(fence.sequence(), journal.snapshot().revision());
                assertEquals(
                        "invalid-definition",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> coordinator.cancel("cli", "cancel", "run", 6))
                                .code());

                final var blob =
                        directory.resolve("blobs").resolve(unrelated.digests().getFirst());
                Files.write(blob, new byte[] {3});
                try {
                    final var afterTampering = coordinator.cancel("cli", "cancel", "run", 7);
                    assertEquals(RunStatus.SUCCEEDED, afterTampering.status());
                    assertTrue(afterTampering.cancelRequested());
                    assertEquals(fence.sequence(), journal.snapshot().revision());
                    assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
                } finally {
                    Files.write(blob, new byte[] {1});
                }
            }
        }
    }

    @Test
    void typedContinuationChecksGenerationAndRequeuesWithoutAdvancingAttempt() {
        try (final var json = new Json()) {
            for (final var status : List.of(RunStatus.WAITING, RunStatus.BLOCKED, RunStatus.RECONCILIATION_REQUIRED)) {
                {
                    final var journal = new BestieJournal(root.resolve(status.name()));
                    seed(journal, json.mapper, run(json.mapper, status));
                    try (final var coordinator = coordinator(journal, json.mapper)) {
                        assertEquals(
                                "stale-revision",
                                assertThrows(
                                                BestieJournal.JournalException.class,
                                                () -> coordinator.resume("cli", "stale", "run", 6))
                                        .code());
                        if (status == RunStatus.RECONCILIATION_REQUIRED) {
                            assertEquals(
                                    "not-ready",
                                    assertThrows(
                                                    BestieJournal.JournalException.class,
                                                    () -> coordinator.resume("cli", "resume", "run", 7))
                                            .code());
                            assertEquals(status, coordinator.task("run").status());
                        } else {
                            final var resumed = coordinator.resume("cli", "resume", "run", 7);
                            assertEquals(RunStatus.QUEUED, resumed.status());
                            assertEquals(7, resumed.generation());
                            assertEquals(1, resumed.invocation());
                            assertTrue(resumed.claimsHeld());
                            assertEquals(resumed, coordinator.resume("cli", "resume", "run", 7));
                        }
                    }
                }
            }
        }
    }

    @Test
    void waitingResumeRequiresValidDueTimeWithoutConsumingJournalOrReceipt() {
        try (final var json = new Json()) {
            for (final var time : List.of("2026-11-26T00:00:00.000000001Z", "invalid", "missing")) {
                final var journal = new BestieJournal(root.resolve(
                        time.equals("invalid") ? "invalid" : time.equals("missing") ? "missing" : "future"));
                final var original = json.mapper.toString(run(json.mapper, RunStatus.WAITING));
                final var seeded = json.mapper.fromString(
                        CoordinatorModels.Run.class,
                        original.replace(
                                "\"nextEligible\":\"2026-11-26T00:00:00Z\"",
                                "\"nextEligible\":" + (time.equals("missing") ? "null" : "\"" + time + "\"")));
                seed(journal, json.mapper, seeded);
                final var before = journal.snapshot();
                try (final var coordinator = coordinator(journal, json.mapper)) {
                    assertEquals(
                            "not-ready",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> coordinator.resume("cli", "resume", "run", 7))
                                    .code());
                    assertEquals(RunStatus.WAITING, coordinator.task("run").status());
                    assertEquals(before, journal.snapshot());
                }
            }
        }
    }

    private CoordinatorModels.Run run(final JsonMapper mapper, final RunStatus status) {
        return mapper.fromString(CoordinatorModels.Run.class, """
            {"id":"run","spec":{"taskId":"task","inputs":{},"pins":{},"claims":["workspace"],
              "budget":{"expiresAt":"2026-12-01T00:00:00Z","maxInvocations":3}},
             "source":"manual","status":"%s","generation":7,"invocation":1,"claimsHeld":true,"checkpoints":{},
             "nextEligible":"%s"}
            """.formatted(
                status.toJsonString(), status == RunStatus.BLOCKED ? "2026-11-30T00:00:00Z" : "2026-11-26T00:00:00Z"));
    }

    private void seed(final BestieJournal journal, final JsonMapper mapper, final CoordinatorModels.Run run) {
        journal.commit(
                "seed",
                0,
                "coordinator",
                "runtime",
                mapper.toBytes(new CoordinatorModels.State(Map.of(run.id(), run), Map.of(), Map.of())));
    }

    private BestieCoordinator coordinator(final BestieJournal journal, final JsonMapper mapper) {
        final var authority = new AdmissionAuthority() {
            @Override
            public Pin authorize(
                    final CoordinatorModels.Catalog catalog,
                    final String taskId,
                    final TaskDefinition task,
                    final Map<String, TaskDefinition.Value> inputs) {
                throw new AssertionError("Seeded control operations must not admit work");
            }

            @Override
            public void revalidate(final CoordinatorModels.RunSpec spec) {}
        };
        return new BestieCoordinator(
                journal,
                mapper,
                Clock.fixed(Instant.parse("2026-11-26T00:00:00Z"), ZoneOffset.UTC),
                () -> new CoordinatorModels.Catalog("v1", Map.of(), Map.of()),
                authority,
                WorkerLauncher.create(
                        root.resolve("control"), mapper, List.of("unused-worker"), TestBestieEmitter.DISCARD),
                new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                1,
                64,
                null,
                TestBestieEmitter.DISCARD);
    }

    private static final class Json implements AutoCloseable {
        private final RuntimeContainer container;
        private final Instance<JsonMapper> handle;
        private final JsonMapper mapper;

        private Json() {
            final var codecs = new FusionModule() {
                @Override
                public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                    return (runtime, bean) ->
                            bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                            && bean.type().getTypeName().contains("io.yupiik.ia.agent.bestie.")
                                    || bean.type() == JsonMapper.class
                                    || bean.type() == Configuration.class
                                    || bean.type() == Emitter.class
                                    || bean instanceof ProvidedInstanceBean<?>;
                }

                @Override
                public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                    return (runtime, listener) -> false;
                }
            };
            container = ConfiguringContainer.of().register(codecs).start();
            handle = container.lookup(JsonMapper.class);
            mapper = handle.instance();
        }

        @Override
        public void close() {
            handle.close();
            container.close();
        }
    }
}
