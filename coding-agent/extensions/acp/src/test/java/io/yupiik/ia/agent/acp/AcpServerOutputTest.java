/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.SessionStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class AcpServerOutputTest {
    @Test
    void framingDiagnosticsNeverReachProtocolAndBorrowedStreamsStayOpen() throws Exception {
        final var protocol = new ByteArrayOutputStream();
        final var diagnostics = new ByteArrayOutputStream();
        try (final var mapper = CodecsTest.mapper();
                final var out = new PrintStream(protocol, true, StandardCharsets.UTF_8);
                final var err = new PrintStream(diagnostics, true, StandardCharsets.UTF_8)) {
            final var server = new AcpServer(
                    mapper,
                    null,
                    null,
                    null,
                    new SessionStore() {},
                    null,
                    null,
                    null,
                    new AcpSessionOptions(null, null, null),
                    null,
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    new AcpCommand.Conf(null, null, null, false, false, false, null, List.of(), List.of()),
                    new Stderr(err));
            server.run(new ByteArrayInputStream(new byte[] {(byte) 0xff, '\n'}), out, ChatSettings.EMPTY);
            assertEquals("", protocol.toString(StandardCharsets.UTF_8));
            assertEquals(
                    "ACP input closed or invalid framing" + System.lineSeparator(),
                    diagnostics.toString(StandardCharsets.UTF_8));
            out.print("protocol still open");
            err.print("diagnostics still open");
            assertEquals("protocol still open", protocol.toString(StandardCharsets.UTF_8));
            assertEquals(
                    "ACP input closed or invalid framing" + System.lineSeparator() + "diagnostics still open",
                    diagnostics.toString(StandardCharsets.UTF_8));
        }
    }
}
