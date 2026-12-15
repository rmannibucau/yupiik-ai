/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerOperationTest {
    @TempDir
    Path directory;

    @Test
    void versionOneWireNamesRoundTripThroughGeneratedCodecsAndFrames() throws Exception {
        final var wireNames = List.of(
                "register",
                "heartbeat",
                "request",
                "settle",
                "tool",
                "resources_closed",
                "complete",
                "report_submit",
                "git_open",
                "git_close",
                "custom_invoke",
                "custom_poll",
                "managed_https_invoke",
                "managed_https_poll");
        assertEquals(
                wireNames,
                Arrays.stream(WorkerProtocol.Operation.values())
                        .map(WorkerProtocol.Operation::toJsonString)
                        .toList());
        assertEquals(WorkerProtocol.Operation.REPORT_SUBMIT, WorkerReportProtocol.OPERATION);
        assertEquals(1, WorkerProtocol.VERSION);
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            for (final var wireName : wireNames) {
                final var operation = WorkerProtocol.Operation.fromJsonString(wireName);
                assertEquals(wireName, operation.toJsonString());
                assertEquals('"' + wireName + '"', mapper.toString(operation));
                assertEquals(operation, mapper.fromString(WorkerProtocol.Operation.class, '"' + wireName + '"'));
                final var request = request(operation);
                final var json = mapper.toString(request);
                assertTrue(json.contains("\"operation\":\"" + wireName + "\""), json);
                assertEquals(request, mapper.fromString(WorkerProtocol.Request.class, json));
                final var bytes = new ByteArrayOutputStream();
                try (final var output = new DataOutputStream(bytes)) {
                    WorkerProtocol.write(mapper, request, output);
                }
                try (final var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                    final var decoded = WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
                    assertEquals(request, decoded);
                    assertEquals("arbitrary-operation-id", decoded.operationId());
                    assertEquals(-1, input.read());
                }
            }
        }
    }

    @Test
    void unknownOperationNamesAreRejectedWithoutNormalizingOrEchoingUntrustedInput() {
        for (final var value : List.of(
                "",
                "unknown-secret",
                "REGISTER",
                "register ",
                "report-submit",
                "reportSubmit",
                "CUSTOM_POLL",
                "custom-poll",
                "customPoll",
                "custom_poll ")) {
            final var failure =
                    assertThrows(IllegalArgumentException.class, () -> WorkerProtocol.Operation.fromJsonString(value));
            assertEquals("Unsupported worker operation", failure.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> WorkerProtocol.Operation.fromJsonString(null));
        assertThrows(NullPointerException.class, () -> request(null));
    }

    @Test
    void adversarialOperationValuesCannotProduceAControlRequest() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            for (final var operation : List.of(
                    "\"unknown-secret\"",
                    "\"REGISTER\"",
                    "\"report-submit\"",
                    "\"CUSTOM_POLL\"",
                    "\"custom-poll\"",
                    "\"customPoll\"",
                    "\"custom_poll \"",
                    "\"register \"",
                    "\"\"",
                    "null",
                    "0",
                    "true",
                    "{}",
                    "[]")) {
                final var json = "{\"version\":1,\"operation\":" + operation + "}";
                assertThrows(RuntimeException.class, () -> mapper.fromString(WorkerProtocol.Request.class, json), json);
                final var bytes = new ByteArrayOutputStream();
                try (final var output = new DataOutputStream(bytes)) {
                    final var payload = json.getBytes(StandardCharsets.UTF_8);
                    output.writeInt(payload.length);
                    output.write(payload);
                }
                try (final var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                    assertThrows(
                            RuntimeException.class,
                            () -> WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input),
                            json);
                }
            }
            assertThrows(
                    RuntimeException.class, () -> mapper.fromString(WorkerProtocol.Request.class, "{\"version\":1}"));
        }
    }

    private WorkerProtocol.Request request(final WorkerProtocol.Operation operation) {
        return new WorkerProtocol.Request(
                1,
                "credential",
                "boot",
                "run",
                "attempt",
                1,
                2,
                3,
                "request-id",
                operation,
                42,
                "2026-11-28T00:00:00Z",
                "arbitrary-operation-id",
                10,
                5,
                null,
                null);
    }
}
