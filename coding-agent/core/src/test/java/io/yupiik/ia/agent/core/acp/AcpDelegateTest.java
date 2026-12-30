/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.notifications.NotificationService;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeTestSupport;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ShellSession;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.shell.slash.AcpShell;
import io.yupiik.ia.agent.core.shell.slash.AcpStatusCommands;
import io.yupiik.ia.agent.core.shell.slash.ArgCompletion;
import io.yupiik.ia.agent.core.shell.slash.CompletionEngine;
import io.yupiik.ia.agent.core.shell.slash.ConfigCommands;
import io.yupiik.ia.agent.core.shell.slash.SlashRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpDelegateTest {
    @Test
    void settlesOnlyKnownToolsBeforeTurnDoneEvenWhenTheReplyArrivesFirst(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        for (final var scenario : List.of("late-tools", "late-tools-eof")) {
            try (final var conversation =
                            new Conversation(mapper, Files.createDirectory(root.resolve(scenario)), "normal", null);
                    final var delegate = conversation.delegate()) {
                assertTrue(conversation.run(delegate, scenario));
                final var events = conversation.events;
                final var started = events.stream()
                        .filter(AgentEvent.ToolStarted.class::isInstance)
                        .map(AgentEvent.ToolStarted.class::cast)
                        .toList();
                final var finished = events.stream()
                        .filter(AgentEvent.ToolFinished.class::isInstance)
                        .map(AgentEvent.ToolFinished.class::cast)
                        .toList();
                assertEquals(3, started.size());
                assertEquals(
                        List.of(
                                started.get(1).ordinal(),
                                started.get(0).ordinal(),
                                started.get(2).ordinal()),
                        finished.stream().map(AgentEvent.ToolFinished::ordinal).toList());
                assertTrue(finished.stream().allMatch(tool -> "Run command".equals(tool.name()) && !tool.pending()));
                assertEquals(
                        List.of(true, false, false),
                        finished.stream().map(AgentEvent.ToolFinished::success).toList());
                assertEquals("terminal output", finished.getFirst().output());
                assertEquals(
                        "The ACP tool did not report a final status.\npartial output",
                        finished.getLast().output());
                final var mutation = events.stream()
                        .filter(AgentEvent.ToolFilesChanged.class::isInstance)
                        .map(AgentEvent.ToolFilesChanged.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertEquals(started.get(1).name(), mutation.name());
                assertEquals(started.get(1).ordinal(), mutation.ordinal());
                assertTrue(events.indexOf(mutation) < events.indexOf(finished.getFirst()));
                final var done = new AgentEvent.TurnDone("done", conversation.id, conversation.runtime.workdir());
                assertTrue(events.indexOf(done) > events.indexOf(finished.getLast()), events::toString);
                assertFalse(events.toString().contains("late transcript"));

                final var transcript = new ConversationTranscript(mapper);
                events.forEach(transcript::onEvent);
                final var rendered = transcript.markdown("", "");
                assertTrue(rendered.contains("terminal output"), rendered);
                assertTrue(rendered.contains("did not report a final status"), rendered);
                if ("late-tools".equals(scenario)) {
                    final var offset = events.size();
                    assertTrue(conversation.run(delegate, "after-late-tools"));
                    assertEquals(
                            List.of("Completion only"),
                            events.subList(offset, events.size()).stream()
                                    .filter(AgentEvent.ToolFinished.class::isInstance)
                                    .map(AgentEvent.ToolFinished.class::cast)
                                    .map(AgentEvent.ToolFinished::name)
                                    .toList());
                }
            }
        }
    }

    @Test
    void idleFeedbackAndCommandChangesAreSessionScopedAndNotConversationContent(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        try (final var conversation = new Conversation(mapper, root, "normal", null);
                final var delegate = conversation.delegate()) {
            conversation.store.title(conversation.id, "My local title");
            assertTrue(conversation.runtime.selectAcpProvider("peer", () -> delegate, () -> false));
            assertTrue(conversation.run(delegate, "idle-feedback"));

            final var cwd = conversation.runtime.workdir();
            final var title = new AgentEvent.Notice(
                    AgentEvent.Notice.Level.INFO,
                    "peer [ACP] - Remote title: Remote &lt;topic&gt; REDACTED",
                    conversation.id,
                    cwd);
            awaitEvent(conversation.events, title);
            assertTrue(conversation.events.contains(new AgentEvent.Notice(
                    AgentEvent.Notice.Level.ERROR,
                    "peer [ACP] - Idle &lt;error&gt;: REDACTED &#91;x&#93;(https://example.com)",
                    conversation.id,
                    cwd)));
            assertEquals(Set.of("next"), delegate.commands());
            // Selection, binding installation, then the command-only update with no option change.
            assertEquals(
                    3,
                    conversation.events.stream()
                            .filter(AgentEvent.AcpControlsChanged.class::isInstance)
                            .count());

            assertTrue(conversation.run(delegate, "//next"));
            awaitEvent(
                    conversation.events,
                    new AgentEvent.Notice(
                            AgentEvent.Notice.Level.WARN, "peer [ACP] - Commands cleared", conversation.id, cwd));
            assertTrue(delegate.commands().isEmpty());
            assertEquals(
                    4,
                    conversation.events.stream()
                            .filter(AgentEvent.AcpControlsChanged.class::isInstance)
                            .count());
            assertEquals(
                    3,
                    conversation.events.stream()
                            .filter(AgentEvent.Notice.class::isInstance)
                            .count());
            assertTrue(conversation.frontend.notices.isEmpty(), "Idle feedback must not use the turn frontend");
            assertTrue(conversation.events.stream()
                    .noneMatch(event -> event instanceof AgentEvent.TitleChanged || event instanceof AgentEvent.Error));
            assertFalse(conversation.events.toString().contains("late transcript"));
            assertEquals("My local title", conversation.store.title(conversation.id));
            assertEquals(
                    List.of("idle-feedback", "done", "//next", "next done"),
                    conversation.store.load(conversation.id).stream()
                            .map(message -> message.content().toString())
                            .toList());
        }
    }

    private static void awaitEvent(final List<AgentEvent> events, final AgentEvent expected)
            throws InterruptedException {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!events.contains(expected) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(events.contains(expected), () -> "Waiting for " + expected + "; received " + events);
    }

    @Test
    void feedbackIsLiveSafeAndSeparateFromTheCanonicalReply(@TempDir final Path root, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var conversation = new Conversation(mapper, root, "feedback", null);
                final var delegate = conversation.delegate()) {
            assertTrue(conversation.run(delegate, "feedback"), "An error-severity notice is not a turn failure");
            assertEquals(
                    List.of("feedback", "Canonical <reply>"),
                    conversation.store.load(conversation.id).stream()
                            .map(message -> message.content().toString())
                            .toList());
            final var events = conversation.events;
            final var notices = conversation.frontend.notices;
            assertTrue(notices.stream()
                    .anyMatch(n -> n.startsWith("ERROR:peer [ACP] - Still")
                            && n.contains("&lt;now&gt;")
                            && n.contains("REDACTED")
                            && !n.contains("![x]")));
            assertTrue(notices.contains("INFO:peer [ACP] - Future notice"));
            assertEquals(
                    1,
                    notices.stream()
                            .filter(n -> n.endsWith("Image not displayed."))
                            .count());
            assertEquals(
                    1,
                    notices.stream()
                            .filter(n -> n.endsWith("Remote context compacted."))
                            .count());
            assertTrue(events.stream().noneMatch(AgentEvent.Error.class::isInstance));
            assertTrue(events.toString().contains("Canonical &lt;reply&gt;"));
            for (final var status : List.of(
                    "Plan: 0/1 complete - Next: Check tests",
                    "Plan: 0/1 complete - Check tests",
                    "Plan: 1/1 complete",
                    "Plan cleared",
                    "Subagent Reviewer: Running",
                    "Subagent Reviewer: Completed",
                    "Compacting remote context",
                    "Read: Pending",
                    "Read: Running")) {
                assertTrue(
                        events.contains(new AgentEvent.Status(
                                "peer [ACP] - " + status, conversation.id, conversation.runtime.workdir())),
                        status);
            }
            final var finished = events.stream()
                    .filter(AgentEvent.ToolFinished.class::isInstance)
                    .map(AgentEvent.ToolFinished.class::cast)
                    .toList();
            assertEquals(3, finished.size());
            assertTrue(finished.get(0).success());
            assertEquals("", finished.get(0).output());
            assertFalse(finished.get(1).success());
            assertTrue(finished.get(1).output().contains("Resource link not opened"));
            assertTrue(finished.get(1).output().contains("Remote terminal output not attached"));
            assertTrue(finished.get(1).output().contains("Remote subagent session"));
            assertTrue(finished.get(2).output().contains("did not report a final status"));
            final var mutations = events.stream()
                    .filter(AgentEvent.ToolFilesChanged.class::isInstance)
                    .map(AgentEvent.ToolFilesChanged.class::cast)
                    .toList();
            assertEquals(1, mutations.size());
            assertEquals(finished.get(1).ordinal(), mutations.getFirst().ordinal());
            final var diff = mutations.getFirst().files().getFirst();
            assertEquals(conversation.runtime.workdir().resolve("edited.txt"), diff.path());
            assertEquals("REDACTED", diff.content().newText());
            assertFalse(Files.exists(diff.path()), "Reported diffs never write files");
            final var feedback = events.toString() + notices;
            assertFalse(feedback.contains("private "), feedback);
            assertFalse(feedback.contains("registered-secret"), feedback);
            assertFalse(feedback.contains("\u001b"), feedback);
        }
    }

    @Test
    void distinguishesStopReasonsAndDoesNotExposePeerErrors(@TempDir final Path root, @Fusion final JsonMapper mapper)
            throws Exception {
        for (final var reason : List.of("max_tokens", "max_turn_requests", "refusal", "cancelled", "prompt-error")) {
            try (final var conversation =
                            new Conversation(mapper, Files.createDirectory(root.resolve(reason)), "normal", null);
                    final var delegate = conversation.delegate()) {
                assertFalse(conversation.run(delegate, reason));
                assertTrue(
                        conversation.store.load(conversation.id).stream().noneMatch(m -> "assistant".equals(m.role())));
                switch (reason) {
                    case "cancelled" ->
                        assertTrue(conversation.events.stream().anyMatch(AgentEvent.TurnCancelled.class::isInstance));
                    case "prompt-error" -> {
                        final var error = conversation.events.stream()
                                .filter(AgentEvent.Error.class::isInstance)
                                .map(AgentEvent.Error.class::cast)
                                .findFirst()
                                .orElseThrow();
                        assertEquals("The ACP peer reported an internal error (JSON-RPC -32603).", error.message());
                        assertFalse(conversation.events.toString().contains("private"));
                    }
                    default -> {
                        final var hint =
                                switch (reason) {
                                    case "max_tokens" -> "token limit";
                                    case "max_turn_requests" -> "per-turn model request limit";
                                    default -> "refused";
                                };
                        assertTrue(conversation.frontend.notices.stream()
                                .anyMatch(n -> n.startsWith("WARN:") && n.contains(hint)));
                    }
                }
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Explicitly close the selected delegate while its runtime is still in use.
    void shellUsesOnlyExplicitChoicesOnTheSelectedBinding(@TempDir final Path root, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var conversation = new Conversation(mapper, root, "shell-controls", null);
                final var delegate = conversation.delegate()) {
            final var runtime = conversation.runtime;
            final var nativeMode = runtime.permissions().mode();
            assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
            final var slash = new SlashRegistry(List.of(
                    new ConfigCommands(null, null, null, null, null, null, null),
                    new AcpStatusCommands(null, null, null)));
            final Function<String, ShellOutcome> dispatch = text ->
                    slash.dispatch(text, conversation.env).toCompletableFuture().join();

            assertTrue(runtime.acpControls().options().isEmpty());
            assertThrows(IllegalStateException.class, () -> runtime.setAcpOption("collaboration_mode", "plan"));
            assertEquals(new ShellOutcome.Status("Managed by peer (ACP)"), dispatch.apply("/mode"));
            assertEquals(new ShellOutcome.Status("Managed by peer (ACP)"), dispatch.apply("/variant"));
            assertTrue(conversation.peer.frames().isEmpty(), "Control discovery must not start a peer");
            assertTrue(conversation.run(delegate, "first"));

            assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/acp config"));
            assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/acp config peer-color"));
            final var modes = assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/mode"));
            assertTrue(modes.markdown().contains("default: Default"));
            assertTrue(modes.markdown().contains("plan: Plan"));
            assertFalse(modes.markdown().contains("Auto review"));
            assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/model"));
            final var variant = assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/variant"));
            assertTrue(variant.markdown().contains("(reasoning\\_effort): low"));
            assertTrue(variant.markdown().contains("high: high"));
            assertEquals("Default", AcpShell.controlLabel(runtime, runtime.acpControls(), "mode"));
            assertEquals("Auto review", AcpShell.controlLabel(runtime, runtime.acpControls(), "_approval_mode"));
            final var help = assertInstanceOf(ShellOutcome.Transcript.class, dispatch.apply("/help"));
            assertTrue(help.markdown().contains("/variant"));
            assertFalse(help.markdown().contains("/reasoning"));
            assertEquals(
                    new ShellOutcome.Status("unknown command /reasoning - type /help"),
                    dispatch.apply("/reasoning high"));
            assertTrue(conversation
                    .peer
                    .frames("method", "session/set_config_option")
                    .isEmpty());

            final var completion = new CompletionEngine(slash, new ArgCompletion.Env() {
                @Override
                public boolean acpSelected() {
                    return runtime.acpSelected();
                }

                @Override
                public AcpControls acpControls() {
                    return runtime.acpControls();
                }

                @Override
                public List<String> variants() {
                    return List.of("native-variant");
                }
            });
            assertEquals(
                    List.of("default", "plan"), completion.suggest("/mode ", 6).items());
            assertEquals(List.of("large"), completion.suggest("/model lar", 10).items());
            assertEquals(
                    List.of("high"), completion.suggest("/model large hi", 15).items());
            assertTrue(completion.suggest("/model unknown ", 15).empty());
            assertTrue(completion.suggest("/reasoning ", 11).empty());
            assertEquals(List.of("/variant"), completion.suggest("/var", 4).items());
            assertEquals(
                    List.of("high", "low"), completion.suggest("/variant ", 9).items());
            assertTrue(completion.suggest("/variant high ", 14).empty());
            final var option = "/acp config peer-c";
            assertEquals(
                    List.of("config peer-color"),
                    completion.suggest(option, option.length()).items());
            final var value = "/acp config peer-color b";
            assertEquals(
                    List.of("config peer-color blue"),
                    completion.suggest(value, value.length()).items());

            assertInstanceOf(ShellOutcome.Error.class, dispatch.apply("/mode build"));
            assertInstanceOf(ShellOutcome.Error.class, dispatch.apply("/mode agent"));
            assertInstanceOf(ShellOutcome.Error.class, dispatch.apply("/model large unknown"));
            assertInstanceOf(ShellOutcome.Status.class, dispatch.apply("/model large high"));
            assertInstanceOf(ShellOutcome.Status.class, dispatch.apply("/acp config peer-color blue"));
            assertInstanceOf(ShellOutcome.Status.class, dispatch.apply("/mode plan"));
            assertInstanceOf(ShellOutcome.Status.class, dispatch.apply("/acp config mode agent"));
            assertEquals(nativeMode, runtime.permissions().mode());
            assertEquals(
                    List.of("large", "high", "agent", "plan", "blue"),
                    runtime.acpControls().options().stream()
                            .map(AcpControls.Option::value)
                            .toList());
            assertEquals(
                    List.of("peer-model", "reasoning_effort", "peer-color", "collaboration_mode", "mode"),
                    conversation.peer.frames("method", "session/set_config_option").stream()
                            .map(frame -> AcpWire.object(frame.get("params")).get("configId"))
                            .toList());

            assertTrue(runtime.selectNativeProvider(() -> true, () -> false));
            assertTrue(runtime.acpControls().options().isEmpty());
            assertThrows(IllegalStateException.class, () -> runtime.setAcpOption(delegate, "peer-model", "small"));
            assertEquals(
                    List.of("build", "plan"), completion.suggest("/mode ", 6).items());
            assertEquals(
                    List.of("native-variant"),
                    completion.suggest("/variant ", 9).items());
            assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
            delegate.close();
            assertTrue(runtime.acpControls().options().isEmpty());
            assertThrows(IllegalStateException.class, () -> runtime.setAcpOption("peer-model", "small"));
        }
    }

    @Test
    void previewsAndStagesOnlyModelAndVariantBeforeFirstPrompt(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        try (final var conversation = new Conversation(mapper, root, "options-normal", null);
                final var delegate = conversation.delegate()) {
            final var runtime = conversation.runtime;
            assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
            AcpTransportFixture.await(() -> runtime.acpControls().isPreview()
                    && conversation.events.stream()
                                    .filter(AgentEvent.AcpControlsChanged.class::isInstance)
                                    .count()
                            >= 2);
            assertEquals(
                    List.of("initialize", "session/options"),
                    conversation.peer.frames().stream()
                            .filter(frame -> frame.containsKey("method"))
                            .map(frame -> frame.get("method"))
                            .toList());
            assertEquals(
                    Map.of("cwd", runtime.workdir().toRealPath().toString()),
                    conversation
                            .peer
                            .frames("method", "session/options")
                            .getFirst()
                            .get("params"));
            assertEquals(
                    List.of("model", "thought_level"),
                    runtime.acpControls().options().stream()
                            .map(AcpControls.Option::category)
                            .toList());
            assertThrows(AcpClient.Failure.class, () -> runtime.setAcpOption("collaboration_mode", "plan"));
            assertThrows(AcpClient.Failure.class, () -> runtime.setAcpOption("peer-model", "invented"));
            // Choose in reverse order; setup must still use peer order.
            runtime.setAcpOption(delegate, "reasoning_effort", "high");
            runtime.setAcpOption(delegate, "peer-model", "large");
            assertEquals(
                    List.of("large", "high"),
                    runtime.acpControls().options().stream()
                            .map(AcpControls.Option::value)
                            .toList());
            assertEquals(
                    2,
                    conversation.peer.frames().stream()
                            .filter(frame -> frame.containsKey("method"))
                            .count(),
                    "Staging must not send a request");

            assertTrue(conversation.run(delegate, "first"));
            assertEquals(
                    List.of(
                            Map.of("configId", "peer-model", "value", "large"),
                            Map.of("configId", "reasoning_effort", "value", "high")),
                    AcpWire.object(conversation
                                    .peer
                                    .frames("method", "session/new")
                                    .getFirst()
                                    .get("params"))
                            .get("configOptions"));
            assertFalse(runtime.acpControls().isPreview());
            assertEquals("large", runtime.acpControls().options().getFirst().value());
            assertEquals(List.of("first"), conversation.prompts());
        }
    }

    @Test
    void ignoresStalledOrStalePreviewWithoutBlockingFirstPrompt(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        for (final var scenario : List.of("options-stalled", "options-reselect", "options-error", "shell-controls")) {
            try (final var conversation =
                            new Conversation(mapper, Files.createDirectory(root.resolve(scenario)), scenario, null);
                    final var delegate = conversation.delegate()) {
                final var runtime = conversation.runtime;
                assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
                if (!"shell-controls".equals(scenario)) {
                    AcpTransportFixture.await(() -> !conversation
                            .peer
                            .frames("method", "session/options")
                            .isEmpty());
                }
                if ("options-reselect".equals(scenario)) {
                    assertTrue(runtime.selectNativeProvider(() -> true, () -> false));
                    assertTrue(runtime.acpControls().options().isEmpty());
                    assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
                    AcpTransportFixture.await(() -> conversation
                                    .peer
                                    .frames("method", "session/options")
                                    .size()
                            == 2);
                }
                assertTrue(conversation.run(delegate, "first"), scenario);
                assertEquals(List.of("first"), conversation.prompts());
                assertFalse(runtime.acpControls().isPreview());
                assertEquals("small", runtime.acpControls().options().getFirst().value());
                assertFalse(AcpWire.object(conversation
                                .peer
                                .frames("method", "session/new")
                                .getFirst()
                                .get("params"))
                        .containsKey("configOptions"));
                if ("shell-controls".equals(scenario)) {
                    assertTrue(conversation
                            .peer
                            .frames("method", "session/options")
                            .isEmpty());
                }
            }
        }
    }

    @Test
    void retriesSetupWithoutSettingsOnlyAfterDefiniteRejection(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        for (final var scenario : List.of("options-reject", "options-early-reject", "options-ambiguous")) {
            try (final var conversation =
                            new Conversation(mapper, Files.createDirectory(root.resolve(scenario)), scenario, null);
                    final var delegate = conversation.delegate()) {
                final var runtime = conversation.runtime;
                assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
                AcpTransportFixture.await(() -> runtime.acpControls().isPreview());
                runtime.setAcpOption("peer-model", "large");
                final var rejected = "options-reject".equals(scenario);
                assertEquals(rejected, conversation.run(delegate, "first"), scenario);
                final var setups = conversation.peer.frames("method", "session/new").stream()
                        .map(frame -> AcpWire.object(frame.get("params")))
                        .toList();
                assertEquals(rejected ? 2 : 1, setups.size(), scenario);
                assertTrue(setups.getFirst().containsKey("configOptions"));
                if (rejected) {
                    assertFalse(setups.getLast().containsKey("configOptions"));
                    assertEquals(
                            "small", runtime.acpControls().options().getFirst().value());
                    assertEquals(List.of("first"), conversation.prompts());
                } else {
                    assertTrue(conversation.prompts().isEmpty());
                }
                assertFalse(runtime.acpControls().isPreview());
            }
        }
    }

    @Test
    void setupSettingsAreCapabilityGatedOnTheActualGeneration(@TempDir final Path root, @Fusion final JsonMapper mapper)
            throws Exception {
        final var initial = List.of(Map.<String, Object>of("configId", "peer-model", "value", "large"));
        try (final var capable = new AcpTransportFixture(
                        mapper, Files.createDirectory(root.resolve("capable")), "options-resume");
                final var legacy = new AcpTransportFixture(
                        mapper, Files.createDirectory(root.resolve("legacy")), "shell-controls");
                final var restored = capable.registry.restore("local", "peer", root, "saved", initial);
                final var fresh = legacy.registry.acquire("local", "peer", root, initial)) {
            assertEquals("large", restored.controls().options().getFirst().value());
            assertEquals(
                    initial,
                    AcpWire.object(capable.frames("method", "session/resume")
                                    .getFirst()
                                    .get("params"))
                            .get("configOptions"));
            assertTrue(capable.frames("method", "session/new").isEmpty());
            assertEquals("small", fresh.controls().options().getFirst().value());
            assertFalse(AcpWire.object(
                            legacy.frames("method", "session/new").getFirst().get("params"))
                    .containsKey("configOptions"));
        }
    }

    @Test
    void sharesOnlyInterveningTurnsAndKeepsInstructionsAndEnvelopeOutOfUserEntries(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        final var answers = new ArrayList<String>();
        final var io = new Picker(options -> CompletableFuture.completedFuture(Optional.of(answers.removeFirst())));
        try (final var conversation = new Conversation(mapper, root, "normal", io);
                final var delegate = conversation.delegate()) {
            assertTrue(conversation.peer.frames().isEmpty());
            assertTrue(conversation.run(delegate, "first"));
            assertEquals(Set.of("hello"), delegate.commands());
            conversation.append("user", "native question");
            conversation.append("assistant", "native reply");

            assertFalse(conversation.run(delegate, "//hello args"));
            answers.add("Cancel");
            assertFalse(conversation.run(delegate, "declined"));
            assertEquals(List.of("first"), conversation.prompts());

            answers.addAll(List.of("Review", "Continue"));
            delegate.instructions("Reviewed skill");
            assertTrue(conversation.run(delegate, "second"));
            assertTrue(conversation.run(delegate, "//hello args"));
            assertTrue(conversation.run(delegate, "third"));
            final var sent = conversation.prompts();
            assertEquals(4, sent.size());
            assertTrue(sent.get(1).contains("native question"));
            assertTrue(sent.get(1).contains("native reply"));
            assertTrue(sent.get(1).contains("Instructions only:\nReviewed skill\n\nsecond"));
            assertFalse(sent.get(1).contains("first"));
            assertEquals(List.of("/hello args", "third"), sent.subList(2, 4));
            final var history = conversation.store.load(conversation.id);
            assertEquals(
                    List.of("first", "native question", "second", "//hello args", "third"),
                    history.stream()
                            .filter(message -> "user".equals(message.role()))
                            .map(message -> message.content().toString())
                            .toList());
            assertEquals(1, conversation.peer.frames("method", "session/new").size());
        }
    }

    @Test
    void restoresWithResumeOrLoadWithoutReplayingTranscriptOrPermission(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        for (final var capability : List.of("resume", "load")) {
            final var io = new Picker(options -> {
                throw new AssertionError("Historical replay must not open a picker: " + options);
            });
            try (final var conversation =
                    new Conversation(mapper, Files.createDirectory(root.resolve(capability)), capability, io)) {
                try (final var original = conversation.delegate()) {
                    assertTrue(conversation.run(original, "first"));
                }
                conversation.peer.restart();
                try (final var restored = conversation.delegate()) {
                    assertTrue(conversation.runtime.selectAcpProvider("peer", () -> restored, () -> false));
                    assertTrue(conversation.run(restored, "second"));
                    assertEquals(Set.of("hello"), restored.commands());
                }
                assertEquals(List.of("first", "second"), conversation.prompts());
                assertTrue(conversation.frontend.notices.isEmpty(), "Replay must not surface old notices");
                assertTrue(conversation.events.stream().noneMatch(AgentEvent.Notice.class::isInstance));
                assertEquals(
                        1, conversation.peer.frames("method", "session/new").size());
                assertEquals(
                        1,
                        conversation
                                .peer
                                .frames("method", "session/" + capability)
                                .size());
                assertEquals(
                        List.of("first", "first", "second", "second"),
                        conversation.store.load(conversation.id).stream()
                                .map(message -> message.content().toString())
                                .toList());
            }
        }
    }

    @Test
    void selectsOpaqueOptionAndRequiresSeparatePersistentConfirmation(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        final var answers = new ArrayList<>(List.of(0, 1, 0, 0));
        final var questions = new ArrayList<List<String>>();
        final var io = new Picker(options -> {
            questions.add(options);
            return CompletableFuture.completedFuture(Optional.of(options.get(answers.removeFirst())));
        });
        final var notifications = new CopyOnWriteArrayList<String>();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var conversation = new Conversation(
                        mapper,
                        root,
                        "persistent",
                        io,
                        cfg -> new RecordingNotifications(cfg, executor, notifications));
                final var delegate = conversation.delegate()) {
            assertTrue(conversation.run(delegate, "permission"));
            assertTrue(conversation.run(delegate, "permission"));
            assertEquals(4, questions.size());
            assertEquals(List.of("1. Allow (allow_always)", "2. Allow (allow_once)", "Cancel"), questions.getFirst());
            assertEquals(List.of("Grant persistently", "Cancel"), questions.get(1));
            final var decisions = conversation.peer.frames().stream()
                    .map(frame -> frame.get("result"))
                    .filter(Map.class::isInstance)
                    .map(AcpWire::object)
                    .map(result -> result.get("outcome"))
                    .filter(Map.class::isInstance)
                    .map(AcpWire::object)
                    .toList();
            assertEquals(
                    List.of(Map.of("outcome", "cancelled"), Map.of("outcome", "selected", "optionId", "always-opaque")),
                    decisions);
            assertEquals(
                    List.of(
                            "approval:peer:ACP",
                            "end:peer:peer [ACP]: Completed",
                            "approval:peer:ACP",
                            "end:peer:peer [ACP]: Completed"),
                    notifications);
        }
    }

    @Test
    void stopCancelsLiveAndLatePermissionsAndRequiresExplicitRecovery(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        final var opened = new CompletableFuture<Void>();
        final var response = new CompletableFuture<Optional<String>>();
        final var cancel = new AtomicBoolean();
        final var io = new Picker(options -> {
            if (options.contains("Review")) {
                return CompletableFuture.completedFuture(Optional.of("Cancel"));
            }
            opened.complete(null);
            return response;
        });
        try (final var conversation = new Conversation(mapper, root, "quarantine", io);
                final var delegate = conversation.delegate()) {
            final var result = new CompletableFuture<Boolean>();
            final var worker = Thread.startVirtualThread(() -> {
                try {
                    result.complete(delegate.run(conversation.request("permission"), cancel::get));
                } catch (final Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            try {
                opened.get(5, TimeUnit.SECONDS);
                cancel.set(true);
                assertFalse(result.get(5, TimeUnit.SECONDS));
                assertFalse(response.complete(Optional.of("1. Allow (allow_once)")));
                assertFalse(conversation.run(delegate, "next"));
                final var outcomes = conversation.peer.frames().stream()
                        .map(frame -> frame.get("result"))
                        .filter(Map.class::isInstance)
                        .map(AcpWire::object)
                        .map(frame -> frame.get("outcome"))
                        .filter(Map.class::isInstance)
                        .map(AcpWire::object)
                        .toList();
                assertEquals(List.of(Map.of("outcome", "cancelled"), Map.of("outcome", "cancelled")), outcomes);
                assertEquals(List.of("permission"), conversation.prompts());
            } finally {
                worker.interrupt();
            }
        }
    }

    @Test
    void interruptedTurnPersistsCancellationAfterPeerAcknowledgesCancel(
            @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        final var opened = new CompletableFuture<Void>();
        final var permission = new CompletableFuture<Optional<String>>();
        final var io = new Picker(options -> {
            if (options.contains("Review")) {
                return CompletableFuture.completedFuture(Optional.of("Continue"));
            }
            opened.complete(null);
            return permission;
        });
        try (final var conversation = new Conversation(mapper, root, "normal", io);
                final var delegate = conversation.delegate()) {
            final var result = new FutureTask<>(() -> {
                assertFalse(delegate.run(conversation.request("permission"), () -> false));
                assertTrue(Thread.currentThread().isInterrupted(), "The caller must still see the interrupt");
                return null;
            });
            final var worker = Thread.startVirtualThread(result);
            try {
                opened.get(5, TimeUnit.SECONDS);
                worker.interrupt();
                result.get(5, TimeUnit.SECONDS);

                assertEquals(
                        1, conversation.peer.frames("method", "session/cancel").size());
                final var history = conversation.store.load(conversation.id);
                assertEquals(1, history.size(), "Cancellation must be committed to the local transcript");
                final var entry = history.getFirst();
                assertEquals("system", entry.role());
                assertEquals("permission", entry.content());
                assertEquals(
                        "cancelled",
                        AcpWire.object(entry.others().get(SessionStore.ACP_TURN_KEY))
                                .get("status"));

                assertTrue(conversation.run(delegate, "next"));
                assertEquals(List.of("permission", "next"), conversation.prompts());
                assertEquals(
                        2, conversation.peer.frames("method", "session/new").size());
            } finally {
                result.cancel(true);
            }
        }
    }

    private record Picker(Function<List<String>, CompletionStage<Optional<String>>> answer) implements ShellIO {
        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            throw new AssertionError("Unexpected text input");
        }

        @Override
        public CompletionStage<Boolean> confirm(final String question) {
            throw new AssertionError("Unexpected binary approval");
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
            return answer.apply(options);
        }

        @Override
        public ApprovalGate approvalGate() {
            throw new AssertionError("Remote permissions must never use local approval policy");
        }

        @Override
        public FeedbackGate feedbackGate() {
            throw new AssertionError("Unexpected native feedback gate");
        }
    }

    private static final class Conversation implements AutoCloseable {
        private final AcpTransportFixture peer;
        private final SessionStore store;
        private final SessionRuntime runtime;
        private final ShellEnv env;
        private final List<AgentEvent> events = new CopyOnWriteArrayList<>();
        private final QuietFrontend frontend = new QuietFrontend();
        private final String id;

        private Conversation(final JsonMapper mapper, final Path root, final String scenario, final ShellIO io)
                throws Exception {
            this(mapper, root, scenario, io, null);
        }

        private Conversation(
                final JsonMapper mapper,
                final Path root,
                final String scenario,
                final ShellIO io,
                final Function<CodingAgentConfiguration, NotificationService> notifications)
                throws Exception {
            peer = new AcpTransportFixture(mapper, root, scenario);
            store = peer.store();
            id = store.create();
            final var cwd = Files.createDirectory(root.resolve("work"));
            final var config = peer.configuration();
            final var loop = notifications == null ? null : new TestLoop(cwd, notifications.apply(config));
            runtime = SessionRuntimeTestSupport.withEvents(
                    loop,
                    new PermissionService(config, cwd),
                    cwd,
                    new SecretRedactor() {
                        @Override
                        public String redact(final String text, final String sessionId) {
                            return text.replace("registered-secret", "REDACTED");
                        }
                    },
                    new EventSender(null) {
                        @Override
                        public <T> void emit(final T event) {
                            if (event instanceof AgentEvent agentEvent) {
                                events.add(agentEvent);
                            }
                        }
                    });

            env = new ShellEnv(frontend, io, new ShellSession().sessionId(id).runtime(runtime), null);
        }

        private AcpDelegate delegate() {
            return new AcpDelegate(peer.client(), peer.registry, store, runtime);
        }

        private TurnRunner.TurnRequest request(final String text) {
            return new TurnRunner.TurnRequest(null, env, id, null, text, null, () -> false);
        }

        private boolean run(final AcpDelegate delegate, final String text) throws Exception {
            final var turn = new FutureTask<>(() -> delegate.run(request(text), () -> false));
            Thread.startVirtualThread(turn);
            try {
                return turn.get(10, TimeUnit.SECONDS);
            } finally {
                turn.cancel(true);
            }
        }

        private void append(final String role, final String text) {
            store.append(id, SessionEntry.of(store.now(), role, text, null, null, null, null));
        }

        private List<String> prompts() {
            return peer.frames("method", "session/prompt").stream()
                    .map(frame -> AcpWire.object(frame.get("params")))
                    .map(params -> AcpWire.object(((List<?>) params.get("prompt")).getFirst())
                            .get("text")
                            .toString())
                    .toList();
        }

        @Override
        public void close() {
            peer.close();
        }
    }

    private static final class TestLoop extends AgentLoop {
        private final NotificationService notifications;

        private TestLoop(final Path cwd, final NotificationService notifications) {
            super(cwd, new DisabledSandbox(cwd));
            this.notifications = notifications;
        }

        @Override
        public NotificationService notificationService() {
            return notifications;
        }
    }

    private static final class RecordingNotifications extends NotificationService {
        private final List<String> events;

        private RecordingNotifications(
                final CodingAgentConfiguration config, final ExecutorService executor, final List<String> events) {
            super(config, executor);
            this.events = events;
        }

        @Override
        public void onApprovalRequired(
                final String id,
                final String title,
                final String tool,
                final String source,
                final ApprovalGate.Origin origin,
                final BooleanSupplier closed) {
            events.add("approval:" + title + ':' + tool);
            throw new IllegalStateException("A failing notification must not affect permission selection");
        }

        @Override
        public void onTurnEnd(
                final String id,
                final String title,
                final String model,
                final String provider,
                final boolean success,
                final String body,
                final BooleanSupplier closed) {
            events.add("end:" + provider + ':' + body);
        }
    }

    private static final class QuietFrontend implements ShellFrontend {
        private final List<String> notices = new CopyOnWriteArrayList<>();

        @Override
        public void status(final String message) {}

        @Override
        public void notice(final AgentEvent.Notice.Level level, final String message) {
            notices.add(level + ":" + message);
        }

        @Override
        public void transcript(final String markdown) {}

        @Override
        public void error(final String message) {}

        @Override
        public void showThinking(final boolean value) {}

        @Override
        public void showToolOutput(final ToolOutputVisibility value) {}
    }
}
