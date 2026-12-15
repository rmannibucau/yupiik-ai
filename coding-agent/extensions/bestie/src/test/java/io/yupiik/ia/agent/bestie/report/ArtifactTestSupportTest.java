/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArtifactTestSupportTest {
    @Test
    void discoversCoreAndBestieCodecsWithoutActivatingApplicationServices(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var content = new InboxService.Content("run", "Done", "completed", false, List.of(), List.of());
            assertEquals(
                    content,
                    support.mapper()
                            .fromString(
                                    InboxService.Content.class, support.mapper().toString(content)));
            final var entry = SessionEntry.of(0, "user", "Local test", null, null);
            final var restored = support.mapper()
                    .fromString(SessionEntry.class, support.mapper().toString(entry));
            assertEquals(entry.content(), restored.content());
            assertEquals(entry.role(), restored.role());
            assertFalse(Files.exists(directory.resolve("journal")));
            assertEquals("", support.streams().output());
            assertEquals("", support.streams().error());
        }
    }

    @Test
    void capturesAndResetsOnlyInstanceOwnedStreamsInParallel(@TempDir final Path directory) throws Exception {
        try (final var first = new ArtifactTestSupport(directory.resolve("first"));
                final var second = new ArtifactTestSupport(directory.resolve("second"));
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var firstWrite = executor.submit(() -> first.streams().capture(() -> {
                first.streams().stdout().stream().print("first output");
                first.streams().stderr().stream().print("first error");
            }));
            final var secondWrite = executor.submit(() -> second.streams().capture(() -> {
                second.streams().stdout().stream().print("second output");
                second.streams().stderr().stream().print("second error");
            }));
            assertEquals("first output", firstWrite.get());
            assertEquals("second output", secondWrite.get());
            assertEquals("first error", first.streams().error());
            assertEquals("second error", second.streams().error());
            first.streams().reset();
            assertEquals("", first.streams().output());
            assertEquals("", first.streams().error());
            assertEquals("second output", second.streams().output());
            assertEquals("second error", second.streams().error());
        }
    }
}
