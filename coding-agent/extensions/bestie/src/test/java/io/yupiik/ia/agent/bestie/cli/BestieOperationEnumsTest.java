/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieOperationEnumsTest {
    @TempDir
    Path directory;

    @Test
    void generatedEnumSupportPreservesExactLowercaseWireTokensAndRejectsUnknownOperations() {
        try (final var artifacts = new ArtifactTestSupport(directory)) {
            final var mapper = artifacts.mapper();
            for (final var type : List.of(
                    BestieControllerCommand.Operation.class,
                    BestieLearningConsentCommand.Operation.class,
                    BestieServiceControlCommand.Operation.class)) {
                for (final var operation : type.getEnumConstants()) {
                    final var json = "\"" + operation.name() + "\"";
                    assertEquals(json, mapper.toString(operation));
                    assertEquals(operation, mapper.fromString(type, json));
                }
                assertThrows(IllegalArgumentException.class, () -> mapper.fromString(type, "\"unknown\""));
                assertThrows(IllegalArgumentException.class, () -> mapper.fromString(type, "\"START\""));
            }
            assertEquals(
                    "{\"action\":\"grant\"}",
                    mapper.toString(Map.of("action", BestieLearningConsentCommand.Operation.grant)));
        }
    }

    @Test
    void missingControllerAndServiceOperationsCannotReachPrivilegedDependencies() {
        try (final var streams = new TestStandardStreams()) {
            final var controller = new BestieControllerCommand(
                    new BestieControllerCommand.Conf(null, null, null, null, -1, null, true),
                    null,
                    null,
                    null,
                    null,
                    streams.stdout());
            assertEquals(
                    "controller requires --operation",
                    assertThrows(IllegalArgumentException.class, controller::run)
                            .getMessage());
            final var service = new BestieServiceControlCommand(
                    new BestieServiceControlCommand.Conf(null, true), null, streams.stdout());
            assertEquals(
                    "Expected inspect/status/start/stop/enable/disable/resume",
                    assertThrows(IllegalArgumentException.class, service::run).getMessage());
        }
    }
}
