/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.codegraph.helper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.io.Stderr;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StructuralCodeGraphHelperMainTest {
    @Test
    void usageGoesOnlyToTheBorrowedDiagnosticStreamWithoutClosingIt() {
        final var bytes = new ByteArrayOutputStream();
        try (final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            assertEquals(2, StructuralCodeGraphHelperMain.run(new String[0], new Stderr(stream)));
            assertTrue(bytes.toString(StandardCharsets.UTF_8).startsWith("usage: <out.bin> <file>..."));
            stream.print("still-open");
            assertTrue(bytes.toString(StandardCharsets.UTF_8).endsWith("still-open"));
        }
    }
}
