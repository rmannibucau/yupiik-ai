/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieGitHandoffModeTest {
    @TempDir
    Path home;

    @Test
    void controllerReadGrantRemainsReadOnlyAndIgnoresUnselectedWriteGrant() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            // An unselected publication grant must not classify the actual read-only bridge as writable.
            final var read = new BestieGitPolicy.Grant(
                    "v1", true, "origin", "https://127.0.0.1/repo.git", "read", true, null, null, null);
            final var write = new BestieGitPolicy.Grant(
                    "v1",
                    true,
                    "publication",
                    "https://127.0.0.1/other.git",
                    "mediated-publication",
                    false,
                    "GIT_AUTH",
                    "authorization-header",
                    new BestieGitPolicy.Publication(
                            "refs/heads/topic",
                            List.of("src/"),
                            1,
                            Instant.now().plusSeconds(300).toString(),
                            "QUALIFIED_GIT_EXPECTED_OLD"));
            @SuppressWarnings("unchecked")
            final var document = (Map<String, Object>) fixture.mapper.fromString(
                    Object.class,
                    fixture.mapper.toString(Map.of(
                            "bestie",
                            Map.of(
                                    "git",
                                    new BestieGitPolicy.Settings(true, Map.of("origin", read, "publication", write)),
                                    "executionPolicies",
                                    Map.of("policy", Map.of("gitGrants", List.of("origin", "publication")))))));
            final var policy = new BestieGitPolicy(
                    () -> new BestieConfigurationService.Resolved(document, Map.of(), null, null, null),
                    () -> {
                        throw new AssertionError("Unselected credentials must not be accessed");
                    },
                    fixture.mapper);
            final var task = fixture.mapper.fromString(TaskDefinition.class, """
                {"name":"fixture","agent":"agent","project":"project","prompt":"read git",
                 "executionPolicy":"policy","mode":"build","modelRef":"$fixture/model",
                 "restrictions":{"tools":["bash"],"gitGrants":["origin"]},
                 "limits":{"maxDuration":"PT5M","maxInvocationDuration":"PT1M","maxModelRoundsPerInvocation":1,
                           "maxRequests":1,"maxInputTokens":1,"maxOutputTokens":1,"maxToolCalls":1,
                           "maxResultBytes":1024,"maxArtifactBytes":1024}}
                """);
            final var now = Instant.now();
            final var spec = new RunSpec(
                    "definition",
                    "t1",
                    "c1",
                    task,
                    Map.of(),
                    Map.of(BestieGitPolicy.PIN, fixture.mapper.toString(policy.select(task))),
                    List.of(),
                    now.toString(),
                    null,
                    "agent-task",
                    null);
            final var run = new Run(
                    "run",
                    spec,
                    "fixture",
                    "fixture",
                    RunStatus.RUNNING,
                    1,
                    1,
                    true,
                    false,
                    "attempt",
                    "boot",
                    ProcessHandle.current().pid(),
                    now.toString(),
                    now.plusSeconds(10).toString(),
                    now.plusSeconds(60).toString(),
                    null,
                    null,
                    Map.of(),
                    null);
            try (final var session = fixture.open(spec);
                    final var service = new BestieGitService(
                            home,
                            policy,
                            new SecretRegistry(null, List.of(), null, List.of()),
                            Clock.systemUTC(),
                            null,
                            fixture.records,
                            fixture.gate,
                            new BestieGitPublicationLedger(fixture.journal, fixture.mapper, Clock.systemUTC()),
                            () -> {
                                throw new AssertionError("Read must not construct publisher");
                            })) {
                fixture.bind(session, run);
                final var handoff = service.open(run, session.id(), () -> {});
                assertEquals("READ_ONLY_GIT_MEDIATION", handoff.mediation());
                assertEquals(
                        List.of("origin"),
                        handoff.repositories().keySet().stream().toList());
            }
        }
    }
}
