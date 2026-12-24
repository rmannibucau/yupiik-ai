/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieControllerProducer;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessions;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskRetentionSpecIdentityTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void productionSupplierUsesAdmittedIdentityAndHonorsEqualHeldSpec(
            final boolean equalSpecHeld, @TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var created = support.clock().instant();
            final var configuration = mapper.fromString(
                    CodingAgentConfiguration.class,
                    mapper.toString(Map.of("storageHome", directory.toString(), "workingDir", directory.toString())));
            final var records = new KnowledgeRecords(support.journal(), mapper);
            final var sources = new LearningSources(records, mapper);
            final var gate = new ServiceAdmissionGate(directory, support.journal(), mapper);
            final var store = new FileSessionStore(configuration, mapper, support.clock());
            final var knowledge = new BestieKnowledgeService(records);
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    created.plus(Duration.ofDays(30)).toEpochMilli())));
            final var task = mapper.fromString(
                    TaskDefinition.class, mapper.toString(Map.of("project", directory.toString(), "modelRef", "$p/m")));
            // Equal-hash keys keep the reversed ordering observable even after RunSpec's Map.copyOf.
            final var pins = new LinkedHashMap<String, String>();
            pins.put("Aa", "pin-a");
            pins.put("BB", "pin-b");
            final var reversedPins = new LinkedHashMap<String, String>();
            reversedPins.put("BB", "pin-b");
            reversedPins.put("Aa", "pin-a");
            final var candidate = new RunSpec(
                    "task", "1", "1", task, Map.of(), pins, List.of(), created.toString(), null, "agent-task", "");
            final var persisted = new RunSpec(
                    "task",
                    "1",
                    "1",
                    task,
                    Map.of(),
                    reversedPins,
                    List.of(),
                    created.toString(),
                    null,
                    "agent-task",
                    "");
            final var decoded = mapper.fromBytes(RunSpec.class, mapper.toBytes(persisted));
            final var admitted =
                    records.fingerprint(candidate).equals(records.fingerprint(decoded)) ? persisted : candidate;
            assertEquals(admitted, persisted);
            assertNotEquals(
                    new ArrayList<>(candidate.pins().keySet()),
                    new ArrayList<>(persisted.pins().keySet()));
            assertNotEquals(records.fingerprint(candidate), records.fingerprint(persisted));
            assertEquals(records.specFingerprint(admitted), records.specFingerprint(persisted));

            try (final var adapter =
                    testAdapter(knowledge, records, support.clock(), () -> BestieKnowledgeService.Mode.OFF)) {
                final var pin = knowledge.pin(
                        KnowledgeRecords.transaction(),
                        "task-pin",
                        directory.toString(),
                        "",
                        destination,
                        Set.of(),
                        24000,
                        created);
                final var bound = adapter.bind(pin, directory, "admitted", "invocation", policy, null);
                final var sessions = new BestieTaskSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        gate,
                        mapper,
                        support.clock(),
                        (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                        new SecretRedactor(
                                new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                                new SecretSessionModes()),
                        new BestieExecutions());
                final String sessionId;
                final String sourceId;
                try (final var session =
                        sessions.open(admitted, bound, new ChatSettings("p", "m", null, null), () -> true)) {
                    sessionId = session.id();
                    sourceId = session.sourceId();
                    Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
                    session.evidenceAppender(session.id())
                            .accept(SessionEntry.of(1, "user", "private-task-content", null, null, null));
                }
                assertEquals(
                        records.specFingerprint(admitted),
                        records.latest("task-transcript-time", sessionId, BestieTaskSessionTiming.class)
                                .orElseThrow()
                                .owner()
                                .invocation());

                final var terminal = run("terminal", persisted, false);
                final var runs = new LinkedHashMap<String, Run>();
                runs.put(terminal.id(), terminal);
                if (equalSpecHeld) {
                    runs.put("held", run("held", candidate, true));
                }
                final var coordinator = new CoordinatorRecords(support.journal(), mapper);
                coordinator.publish(
                        records.revision(),
                        new Commit(
                                runs,
                                Map.of(),
                                Map.of(),
                                Map.of(terminal.id(), new TerminalTransition(1, created.toString()))));
                final var inbox = new InboxService(
                        support.journal(), mapper, support.clock(), support.scanner(), Duration.ofDays(7));
                final var delivery = new BestieRunDelivery(
                        support.journal(), mapper, inbox, support.clock(), TestBestieEmitter.DISCARD);
                assertEquals(
                        BestieRunDelivery.Status.DELIVERED,
                        delivery.deliver(terminal.id()).status());
                final var producer = new BestieControllerProducer();
                final var runRetention = producer.runRetention(support.journal(), mapper, support.clock());
                final var holds = runRetention.currentHolds();
                assertFalse(holds.runs().contains(terminal.id()));
                assertEquals(equalSpecHeld, holds.runs().contains("held"));
                final var loadedSpec =
                        coordinator.read().state().runs().get(terminal.id()).spec();
                assertEquals(admitted, loadedSpec);
                assertNotEquals(records.fingerprint(admitted), records.fingerprint(loadedSpec));
                if (equalSpecHeld) {
                    final var heldSpec =
                            coordinator.read().state().runs().get("held").spec();
                    assertEquals(loadedSpec, heldSpec);
                    assertNotEquals(records.fingerprint(loadedSpec), records.fingerprint(heldSpec));
                }
                final var retention = producer.taskSessionRetention(
                        support.journal(), records, sources, store, gate, mapper, support.clock(), runRetention);
                support.clock().set(created.plus(Duration.ofDays(7)).toEpochMilli());
                final var result = retention.maintain(RetentionRules.defaults(), 250);
                assertEquals(1, result.examined(), result.toString());
                assertEquals(equalSpecHeld ? 0 : 1, result.redacted(), result.toString());
                assertEquals(equalSpecHeld ? 1 : 0, result.held(), result.toString());
                assertEquals(!equalSpecHeld, sources.expired(sourceId));
                assertEquals(
                        equalSpecHeld, Files.readString(store.path(sessionId)).contains("private-task-content"));
            }
        }
    }

    private Run run(final String id, final RunSpec spec, final boolean held) {
        return new Run(
                id,
                spec,
                "test",
                id,
                held ? RunStatus.RUNNING : RunStatus.SUCCEEDED,
                1,
                1,
                held,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                held
                        ? null
                        : new TaskOutcome(
                                TaskOutcome.Status.COMPLETED, "summary", List.of(), List.of(), null, null, null),
                Map.of(),
                null);
    }
}
