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
package io.yupiik.ia.agent.core.shell.slash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.MetricsConfiguration;
import io.yupiik.ia.agent.core.configuration.MetricsDisplayMode;
import io.yupiik.ia.agent.core.configuration.ModelVariantConfiguration;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.ModelsResponse;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ShellSession;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = ConfigurationTestModule.class)
class ConfigCommandsTest {
    @Fusion
    private CodingAgentConfiguration configuration;

    @TempDir
    private static Path eventWorkdir;

    @TempDir
    private static Path testWorkdir;

    private final ConfigCommands commands = new ConfigCommands(null, null, null, null, null, null, null);

    private ShellOutcome run(final String arg, final ShellSession session, final ConversationTranscript transcript) {
        final var cmd = commands.commands().stream()
                .filter(c -> c.spec().name().equals("/metrics"))
                .findFirst()
                .orElseThrow();
        return cmd.action()
                .apply(arg, new ShellEnv(null, null, session, transcript))
                .toCompletableFuture()
                .join();
    }

    private static ShellSession session() {
        return new ShellSession();
    }

    private ShellSession sessionWithUsage(final UsageTracker usage) {
        return new ShellSession()
                .runtime(new SessionRuntime(
                        null,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        usage,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
    }

    /** A session whose per-tab selection is backed by a minimal agent loop (geometry-free). */
    private ShellSession sessionWithLoop() {
        return new ShellSession()
                .runtime(new SessionRuntime(
                        new AgentLoop(testWorkdir, new DisabledSandbox(testWorkdir)) {},
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
    }

    /** A ChatClient stub exposing a fixed model and variant set for the /variant command. */
    private static ChatClient variantClient() {
        return new ChatClient() {
            @Override
            public String model(final ChatSettings settings) {
                return "test-model";
            }

            @Override
            public List<ModelVariantConfiguration> variants(final ChatSettings settings, final String model) {
                return List.of(
                        new ModelVariantConfiguration("fast", null, null, null, null, null, null),
                        new ModelVariantConfiguration("balanced", null, null, null, null, null, null));
            }

            @Override
            public List<ModelVariantConfiguration> variants(final ChatSettings settings) {
                return variants(settings, model(settings));
            }
        };
    }

    private ShellOutcome runVariant(final String arg, final ShellSession session) {
        final var cmd = new ConfigCommands(null, variantClient(), null, null, null, null, null)
                .commands().stream()
                        .filter(c -> c.spec().name().equals("/variant"))
                        .findFirst()
                        .orElseThrow();
        return cmd.action()
                .apply(
                        arg,
                        new ShellEnv(
                                null,
                                new ShellIO() {
                                    @Override
                                    public CompletionStage<Optional<String>> readLine(final String prompt) {
                                        return CompletableFuture.completedFuture(Optional.empty());
                                    }

                                    @Override
                                    public CompletionStage<Boolean> confirm(final String question) {
                                        return CompletableFuture.completedFuture(false);
                                    }

                                    @Override
                                    public CompletionStage<Optional<String>> pick(
                                            final String title, final List<String> options) {
                                        return CompletableFuture.completedFuture(Optional.empty());
                                    }

                                    @Override
                                    public ApprovalGate approvalGate() {
                                        return request -> ApprovalGate.Result.DENY;
                                    }

                                    @Override
                                    public FeedbackGate feedbackGate() {
                                        throw new AssertionError("no feedback expected");
                                    }
                                },
                                session,
                                new ConversationTranscript()))
                .toCompletableFuture()
                .join();
    }

    @Test
    void defaultPrintsConfigAndNoTurnYet() {
        final var outcome = run("", session(), new ConversationTranscript());
        assertEquals(
                "metrics: showPerTurn=true showSessionTotals=true displayMode=COMPACT\n(no turn yet)",
                ((ShellOutcome.Status) outcome).message());
    }

    @Test
    void modelPickerWaitsForTheAsyncCatalogAndHonorsRefresh() {
        for (final var argument : List.of("", "refresh=false", "refresh=true")) {
            try (final var client = new ModelClient()) {
                final var picked = new ArrayList<String>();
                final var result = modelCommand(client)
                        .action()
                        .apply(
                                argument,
                                new ShellEnv(null, modelIO(picked), sessionWithLoop(), new ConversationTranscript()))
                        .toCompletableFuture();
                assertFalse(result.isDone(), "the catalog lookup must not block the slash caller");
                assertTrue(picked.isEmpty());
                assertEquals(List.of("refresh=true".equals(argument)), client.refreshes);
                client.catalog.complete(
                        new ModelsResponse(List.of(new ModelsResponse.Model("fresh-model", null, null))));
                assertEquals(List.of("fresh-model"), picked);
                assertTrue(result.join() instanceof ShellOutcome.Status);
            }
        }
    }

    @Test
    void modelRefreshCompletesBeforeApplyingModelVariantAndSampling() {
        try (final var client = new ModelClient()) {
            final var session = sessionWithLoop();
            final var initial = session.chatSettings();
            final var result = modelCommand(client)
                    .action()
                    .apply(
                            "refresh=true other-model fast temp=0.5",
                            new ShellEnv(null, modelIO(new ArrayList<>()), session, new ConversationTranscript()))
                    .toCompletableFuture();
            assertFalse(result.isDone());
            assertEquals(initial, session.chatSettings());
            client.catalog.complete(new ModelsResponse(List.of()));
            final var message = ((ShellOutcome.Status) result.join()).message();
            assertEquals("other-model", session.chatSettings().model());
            assertEquals("fast", session.chatSettings().variant());
            assertTrue(message.contains("temp=0.5"), message);
            assertEquals(List.of(true), client.refreshes);
        }
    }

    @Test
    void explicitModelWithoutRefreshDoesNotListModels() {
        for (final var argument : List.of("other-model fast temp=0.5", "other-model fast temp=0.5 refresh=false")) {
            try (final var client = new ModelClient()) {
                final var session = sessionWithLoop();
                final var result = modelCommand(client)
                        .action()
                        .apply(
                                argument,
                                new ShellEnv(null, modelIO(new ArrayList<>()), session, new ConversationTranscript()))
                        .toCompletableFuture()
                        .join();
                assertTrue(result instanceof ShellOutcome.Status);
                assertEquals("other-model", session.chatSettings().model());
                assertEquals("fast", session.chatSettings().variant());
                assertTrue(client.refreshes.isEmpty());
            }
        }
    }

    @Test
    void refreshWithSamplingOnlyPreservesTheCurrentModelAndVariant() {
        try (final var client = new ModelClient()) {
            final var session = sessionWithLoop();
            session.runtime()
                    .updateChatSettings(
                            ChatSettings.EMPTY.withModel("current-model").withVariant("fast"),
                            modelIO(new ArrayList<>()).settingsUpdateCancellation());
            final var result = modelCommand(client)
                    .action()
                    .apply(
                            "temp=0.5 refresh=true",
                            new ShellEnv(null, modelIO(new ArrayList<>()), session, new ConversationTranscript()))
                    .toCompletableFuture();
            assertFalse(result.isDone());
            assertNull(session.chatSettings().sampling());
            client.catalog.complete(new ModelsResponse(List.of()));
            assertTrue(result.join() instanceof ShellOutcome.Status);
            assertEquals("current-model", session.chatSettings().model());
            assertEquals("fast", session.chatSettings().variant());
            assertEquals(Optional.of(0.5), session.chatSettings().sampling().get(ChatClient.SamplingField.TEMPERATURE));
        }
    }

    @Test
    void invalidRefreshIsRejectedWithoutFetchingOrChangingModels() {
        try (final var client = new ModelClient()) {
            final var session = sessionWithLoop();
            final var initial = session.chatSettings();
            for (final var argument : List.of("refresh=", "refresh=yes", "other-model refresh=1")) {
                assertEquals(
                        ShellOutcome.error("usage: /model ... [refresh=true|false]"),
                        modelCommand(client)
                                .action()
                                .apply(argument, new ShellEnv(null, null, session, new ConversationTranscript()))
                                .toCompletableFuture()
                                .join());
            }
            assertEquals(initial, session.chatSettings());
            assertTrue(client.refreshes.isEmpty());
        }
    }

    @Test
    void failedRefreshDoesNotApplySelectionOrOpenPicker() {
        for (final var argument : List.of("refresh=true", "other-model fast temp=0.5 refresh=true")) {
            try (final var client = new ModelClient()) {
                final var session = sessionWithLoop();
                final var initial = session.chatSettings();
                final var result = modelCommand(client)
                        .action()
                        .apply(argument, new ShellEnv(null, null, session, new ConversationTranscript()))
                        .toCompletableFuture();
                client.catalog.completeExceptionally(new CompletionException(new IOException("catalog unavailable")));
                assertEquals(ShellOutcome.error("cannot list models: catalog unavailable"), result.join());
                assertEquals(initial, session.chatSettings());
            }
        }
    }

    @Test
    void modelCompletionRecognizesRefreshWithoutFetching() {
        final var completion = commands.commands().stream()
                .filter(c -> c.spec().name().equals("/model"))
                .findFirst()
                .orElseThrow()
                .completion();
        final var env = new ArgCompletion.Env() {
            @Override
            public List<String> models() {
                return List.of("test-model");
            }

            @Override
            public List<String> variants(final String model) {
                assertEquals("test-model", model);
                return List.of("fast");
            }
        };
        assertEquals(
                List.of("refresh=false", "refresh=true"),
                completion.complete("", "refresh=", env).items());
        assertEquals(
                List.of("test-model"),
                completion.complete("refresh=true", "", env).items());
        assertEquals(
                List.of("fast"),
                completion.complete("refresh=true test-model", "", env).items());
    }

    private SlashCommand modelCommand(final ChatClient client) {
        final var service = new AgentSessionService(null, null, null, null, null, null, null, null, null, null, null);
        return new ConfigCommands(service, client, null, null, null, null, null)
                .commands().stream()
                        .filter(c -> c.spec().name().equals("/model"))
                        .findFirst()
                        .orElseThrow();
    }

    private ShellIO modelIO(final List<String> picked) {
        return new ShellIO() {
            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                throw new AssertionError("no line input expected");
            }

            @Override
            public CompletionStage<Boolean> confirm(final String question) {
                throw new AssertionError("no confirmation expected");
            }

            @Override
            public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
                assertEquals("model", title);
                picked.addAll(options);
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public ApprovalGate approvalGate() {
                return request -> ApprovalGate.Result.DENY;
            }

            @Override
            public FeedbackGate feedbackGate() {
                throw new AssertionError("no feedback expected");
            }
        };
    }

    private static class ModelClient extends ChatClient {
        private final CompletableFuture<ModelsResponse> catalog = new CompletableFuture<>();
        private final List<Boolean> refreshes = new ArrayList<>();

        @Override
        public CompletableFuture<ModelsResponse> modelsAsync(final ChatSettings settings, final boolean refresh) {
            refreshes.add(refresh);
            return catalog;
        }

        @Override
        public String model(final ChatSettings settings) {
            return settings.model() == null ? "test-model" : settings.model();
        }

        @Override
        public SamplingOverride sampling(final ChatSettings settings) {
            return settings.sampling();
        }

        @Override
        public String resolvedVariant(final ChatSettings settings) {
            return settings.variant();
        }

        @Override
        public ModelVariantConfiguration implicitVariant(final ChatSettings settings) {
            return null;
        }

        @Override
        public List<ModelVariantConfiguration> variants(final ChatSettings settings) {
            return List.of();
        }
    }

    @Test
    void defaultPrintsLastTurnValues() {
        final var transcript = new ConversationTranscript();
        transcript.onEvent(new AgentEvent.TurnMetrics(3, 120, 300, 500, 5, 1500, "session-1", eventWorkdir));
        final var outcome = run("", session(), transcript);
        assertEquals(
                "metrics: showPerTurn=true showSessionTotals=true displayMode=COMPACT\n"
                        + "3 LLM (120ms think) · 5 tools (300ms/500ms) · 1.5s",
                ((ShellOutcome.Status) outcome).message());
    }

    @Test
    void defaultSurfacesCachedTokensWithTheShareOfPrompt() {
        final var transcript = new ConversationTranscript();
        transcript.onEvent(new AgentEvent.TurnMetrics(2, 120, 300, 500, 3, 1500, "session-1", eventWorkdir));
        transcript.onEvent(new AgentEvent.UsageUpdated(
                new Usage(4000, 800, 4800, 1200, 0),
                42000,
                55.0,
                4000,
                1.05,
                "m",
                "s1",
                null,
                null,
                AgentEvent.UsageUpdated.Quota.NONE,
                eventWorkdir));
        final var outcome = run("", session(), transcript);
        assertEquals(
                "metrics: showPerTurn=true showSessionTotals=true displayMode=COMPACT\n"
                        + "2 LLM (120ms think) · 3 tools (300ms/500ms) · cached 1.2k (30%) · 1.5s",
                ((ShellOutcome.Status) outcome).message());
    }

    @Test
    void defaultAppendsSessionTotalsWhenRequestsRan() {
        final var usage = new UsageTracker(null, null, null, null);
        usage.record(new Usage(100, 50, 150));
        final var outcome = run("", sessionWithUsage(usage), new ConversationTranscript());
        assertEquals(
                "metrics: showPerTurn=true showSessionTotals=true displayMode=COMPACT\n"
                        + "(no turn yet) · session: 1 LLM calls",
                ((ShellOutcome.Status) outcome).message());
    }

    @Test
    void showAndHideToggleTheWholeDisplay() {
        final var session = session();
        run("hide", session, new ConversationTranscript());
        assertFalse(session.metrics().showPerTurn());
        assertFalse(session.metrics().showSessionTotals());
        run("show", session, new ConversationTranscript());
        assertTrue(session.metrics().showPerTurn());
        assertTrue(session.metrics().showSessionTotals());
    }

    @Test
    void compactAndFullSwitchTheModeOnly() {
        final var session = session();
        session.metrics(new MetricsConfiguration(false, false, MetricsDisplayMode.COMPACT));
        run("full", session, new ConversationTranscript());
        assertEquals(MetricsDisplayMode.FULL, session.metrics().displayMode());
        assertFalse(session.metrics().showPerTurn(), "the display toggles must be preserved");
        assertFalse(session.metrics().showSessionTotals(), "the display toggles must be preserved");
        run("compact", session, new ConversationTranscript());
        assertEquals(MetricsDisplayMode.COMPACT, session.metrics().displayMode());
    }

    @Test
    void sessionTokenRequiresOnOrOff() {
        final var session = session();
        assertEquals(
                "usage: /metrics session on|off",
                ((ShellOutcome.Status) run("session", session, new ConversationTranscript())).message());
        assertEquals(
                "usage: /metrics session on|off",
                ((ShellOutcome.Status) run("session foo", session, new ConversationTranscript())).message());
        run("session on", session, new ConversationTranscript());
        assertTrue(session.metrics().showSessionTotals());
        run("session off", session, new ConversationTranscript());
        assertFalse(session.metrics().showSessionTotals());
    }

    @Test
    void unknownTokenReportsUsage() {
        final var outcome = run("bogus", session(), new ConversationTranscript());
        assertEquals(
                "usage: /metrics [show|hide|compact|full|session on|off]", ((ShellOutcome.Status) outcome).message());
    }

    @Test
    void variantArgSetsTheVariantOfTheCurrentModel() {
        final var session = sessionWithLoop();
        final var outcome = runVariant("fast", session);
        assertEquals("fast", session.chatSettings().variant(), "the named variant is selected");
        assertTrue(((ShellOutcome.Status) outcome).message().contains("[variant fast]"));
    }

    @Test
    void variantDefaultClearsTheSelectionAndSampling() {
        final var session = sessionWithLoop();
        session.runtime().updateChatSettings(session.chatSettings().withVariant("fast"));
        final var outcome = runVariant("default", session);
        assertNull(session.chatSettings().variant(), "default clears the forced variant");
        assertNull(session.chatSettings().sampling());
        assertTrue(((ShellOutcome.Status) outcome).message().contains("[variant default]"));
    }

    @Test
    void variantStatusReportsModelAndActiveVariant() {
        final var session = sessionWithLoop();
        final var outcome = runVariant("balanced", session);
        final var message = ((ShellOutcome.Status) outcome).message();
        assertTrue(message.contains("model: test-model"), message);
        assertTrue(message.contains("[variant balanced]"), message);
    }
}
