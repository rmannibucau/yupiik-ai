/*
 * Copyright (c) 2026 Yupiik SAS - https://www.yupiik.com
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTool;
import io.yupiik.ia.agent.core.question.UserFeedbackService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTaskToolPersistenceTest {
    @Test
    void confirmationPersistsThroughRealAdapterButCannotOverwriteConcurrentRevision(@TempDir final Path home)
            throws Exception {
        final var base = "{}";
        Files.writeString(home.resolve("configuration.json"), base);
        try (final var configurations = new BestieConfigurationTestSupport();
                final var services = new UiTestSupport(home)) {
            final var config = configurations.service(new BestieProductProfile(
                    home,
                    home.resolve("configuration.json"),
                    home.resolve("bestie"),
                    home.resolve("bestie/configuration.json")));
            final var port =
                    new BestieServicePages(services.mapper(), services.journal()).configuration(config, "tasks");
            final var owner = new BestieManagement.Owner("owner");
            final var management = new BestieManagement(Map.of("tasks", port));
            final var tool = new BestieTaskTool(services.mapper(), () -> management, () -> owner);
            final var feedback = new UserFeedbackService();
            final var confirmations = new AtomicInteger();
            final var context = new ToolContext(
                    "session",
                    null,
                    null,
                    null,
                    feedback,
                    null,
                    null,
                    null,
                    null,
                    () -> false,
                    null,
                    () -> false,
                    home,
                    new DisabledSandbox(home));
            final var initial = port.read(owner, "").toCompletableFuture().join();
            final var input = Map.<String, Object>of(
                    "operation",
                    "save",
                    "page",
                    "tasks",
                    "target",
                    "audit",
                    "expected_revision",
                    initial.revision(),
                    "target_revision",
                    initial.revision(),
                    "request_id",
                    "save-audit",
                    "input",
                    services.mapper().toString(Map.of("definition", Map.of("enabled", false))));
            feedback.setGate(questions -> Map.of(questions.getFirst().id(), "Cancel"));
            assertTrue(tool.execute(input, context).output().contains("\"cancelled\":true"));
            assertEquals(initial.revision(), config.resolve().snapshot().revision());
            feedback.setGate(questions -> {
                confirmations.incrementAndGet();
                return Map.of(questions.getFirst().id(), "Confirm");
            });
            final var persisted = tool.execute(input, context);
            assertTrue(persisted.success(), persisted.output());
            final var saved = port.read(owner, "audit").toCompletableFuture().join();
            assertEquals("audit", saved.rows().getFirst().id());
            assertEquals(false, saved.rows().getFirst().fields().get("enabled"));
            assertNotEquals(initial.revision(), saved.revision());
            assertEquals(base, Files.readString(home.resolve("configuration.json")));
            assertTrue(Files.isRegularFile(home.resolve("bestie/configuration.json")));

            // A genuine concurrent edit while the human is considering the proposed SAVE.
            feedback.setGate(questions -> {
                confirmations.incrementAndGet();
                port.mutate(
                                owner,
                                new BestieManagement.Command(
                                        "tasks",
                                        BestieManagement.Action.SAVE,
                                        "concurrent",
                                        saved.revision(),
                                        saved.revision(),
                                        "save-concurrent",
                                        true,
                                        Map.of("definition", Map.of("enabled", false))))
                        .toCompletableFuture()
                        .join();
                return Map.of(questions.getFirst().id(), "Confirm");
            });
            final var stale = Map.<String, Object>of(
                    "operation",
                    "save",
                    "page",
                    "tasks",
                    "target",
                    "stale",
                    "expected_revision",
                    saved.revision(),
                    "target_revision",
                    saved.revision(),
                    "request_id",
                    "stale-save",
                    "input",
                    services.mapper().toString(Map.of("definition", Map.of("enabled", false))));
            assertFalse(tool.execute(stale, context).success());
            assertTrue(port.read(owner, "stale")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            assertEquals(
                    "concurrent",
                    port.read(owner, "concurrent")
                            .toCompletableFuture()
                            .join()
                            .rows()
                            .getFirst()
                            .id());
            assertEquals(2, confirmations.get());
            assertFalse(
                    saved.rows().getFirst().actions().contains(BestieManagement.Action.RUN),
                    "Persistence alone must not claim coordinator admission or execution");
        }
    }
}
