/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.*;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.layout.Rect;
import dev.tamboui.terminal.Frame;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.Event;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.KeyModifiers;
import dev.tamboui.tui.event.MouseButton;
import dev.tamboui.tui.event.MouseEvent;
import dev.tamboui.tui.event.MouseEventKind;
import dev.tamboui.tui.event.PasteEvent;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO.SecretForm;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ThinkTagSplitter;
import io.yupiik.ia.agent.core.shell.slash.SlashRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TuiHiddenInputTest {
    @TempDir
    private Path home;

    @Test
    void secretFormKeepsBothFieldsAndRequiresExplicitButtonActivation() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var form = new SecretForm(
                    "Secrets / Add secret",
                    "Add secret",
                    "",
                    "rev1",
                    "rev1",
                    name -> name.isEmpty() ? Optional.of("Name required") : Optional.empty());
            final var pending = fixture.env.io().readSecretForm(form).toCompletableFuture();
            fixture.ui(() -> null);
            final var storage = fixture.storage();
            assertTrue(fixture.frame(80, 20).contains("> Name:"));
            fixture.key(KeyEvent.ofKey(KeyCode.TAB));
            fixture.type("discarded-value");
            fixture.key(KeyEvent.ofKey(KeyCode.ENTER));
            assertFalse(pending.isDone());
            assertTrue(fixture.frame(80, 20).contains("> Value: [hidden]"));
            fixture.key(KeyEvent.ofKey(KeyCode.TAB));
            fixture.key(KeyEvent.ofKey(KeyCode.ENTER));
            assertArrayEquals(new char[4096], storage);
            assertTrue(fixture.frame(80, 20).contains("Name required"));
            fixture.type("TOKEN");
            fixture.key(KeyEvent.ofKey(KeyCode.TAB));
            fixture.type("private-value");
            final var frame = fixture.frame(80, 20);
            assertTrue(frame.contains("Name: TOKEN"));
            assertFalse(frame.contains("private-value"));
            fixture.key(KeyEvent.ofKey(KeyCode.TAB));
            fixture.key(KeyEvent.ofKey(KeyCode.TAB, KeyModifiers.SHIFT));
            assertTrue(fixture.frame(22, 6).contains("> Value: [hidden]"));
            fixture.key(KeyEvent.ofKey(KeyCode.TAB));
            fixture.key(KeyEvent.ofKey(KeyCode.ENTER));
            final var answer = pending.join().orElseThrow();
            assertEquals("TOKEN", answer.name());
            assertArrayEquals("private-value".toCharArray(), answer.value());
            Arrays.fill(answer.value(), '\0');
            assertArrayEquals(new char[4096], storage);
            assertEquals("", fixture.state.input.text());
        }
    }

    @Test
    void replaceIsReadOnlyAndEscDiscardsWithoutLeakingToComposer() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var form = new SecretForm(
                    "Secrets / Replace value", "Replace value", "TOKEN", "rev1", "rev2", ignored -> Optional.empty());
            final var pending = fixture.env.io().readSecretForm(form).toCompletableFuture();
            fixture.ui(() -> null);
            final var storage = fixture.storage();
            fixture.type("private-value");
            fixture.key(new PasteEvent("private-paste"));
            assertArrayEquals(new char[4096], storage);
            assertFalse(pending.isDone());
            fixture.type("erase-me");
            fixture.key(KeyEvent.ofKey(KeyCode.ESCAPE));
            assertFalse(pending.isDone());
            final var frame = fixture.frame(80, 20);
            assertTrue(frame.contains("Name: TOKEN"));
            assertTrue(frame.contains("Value cleared"));
            assertFalse(frame.contains("erase-me"));
            fixture.key(KeyEvent.ofKey(KeyCode.ESCAPE));
            assertTrue(pending.join().isEmpty());
            assertArrayEquals(new char[4096], storage);
            assertEquals("", fixture.state.input.text());
        }
    }

    @Test
    void completionCanImmediatelyRequestNextSecretAndConcurrentRequestsHaveOneWinner() throws Exception {
        try (final var fixture = new Fixture(home);
                final var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            final var start = new CountDownLatch(1);
            final var first = workers.submit(() -> {
                start.await();
                return fixture.env.io().readHidden("ignored").toCompletableFuture();
            });
            final var second = workers.submit(() -> {
                start.await();
                return fixture.env.io().readHidden("ignored").toCompletableFuture();
            });
            start.countDown();
            final var a = first.get();
            final var b = second.get();
            fixture.ui(() -> null);
            assertNotEquals(a.isCompletedExceptionally(), b.isCompletedExceptionally());
            final var winner = a.isCompletedExceptionally() ? b : a;
            final var next = winner.thenCompose(value -> {
                value.ifPresent(chars -> Arrays.fill(chars, '\0'));
                return fixture.env.io().readHidden("ignored");
            });
            fixture.key(KeyEvent.ofKey(KeyCode.ENTER));
            fixture.ui(() -> null);
            assertFalse(next.isDone());
            assertTrue(fixture.frame(120, 40).contains("Hidden input"));
            fixture.key(KeyEvent.ofKey(KeyCode.ESCAPE));
            assertTrue(next.join().isEmpty());
        }
    }

    @Test
    void realFrameContainsNoSecretAndPreservesConversationManagementAndHistories() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var rawBefore = fixture.backend.raw();
            final var history = fixture.history();
            fixture.ui(() -> {
                fixture.state.input.insert("ordinary draft");
                fixture.state.model.appendTranscript("existing conversation");
                fixture.state.managementMarkdown = "management pane";
                history.add("ordinary history");
                return null;
            });
            final var before = fixture.state.model.transcript().toString();
            final var pending =
                    fixture.env.io().readHidden("untrusted secret-label").toCompletableFuture();
            fixture.ui(() -> null); // drain the modal-open action before driving interaction
            final var storage = fixture.storage();
            fixture.type("private-value");
            fixture.key(KeyEvent.ofKey(KeyCode.BACKSPACE));
            fixture.key(KeyEvent.ofChar('e'));
            fixture.key(new MouseEvent(MouseEventKind.PRESS, MouseButton.LEFT, 5, 5, KeyModifiers.NONE));
            final var frame = fixture.frame(120, 40);
            assertTrue(frame.contains("Hidden input"));
            assertFalse(frame.contains("private-value"));
            assertFalse(frame.contains("untrusted secret-label"));
            assertFalse(fixture.frame(22, 6).contains("private-value"));
            assertEquals("ordinary draft", fixture.state.input.text());
            assertEquals(before, fixture.state.model.transcript().toString());
            assertEquals("management pane", fixture.state.managementMarkdown);
            assertEquals(List.of("ordinary history"), fixture.history().entries());
            fixture.key(KeyEvent.ofKey(KeyCode.ENTER));
            final var copy = pending.join().orElseThrow();
            assertArrayEquals("private-value".toCharArray(), copy);
            Arrays.fill(copy, '\0');
            assertArrayEquals(new char[4096], storage);
            assertFalse(fixture.frame(120, 40).contains("Hidden input"));
            assertEquals(rawBefore, fixture.backend.raw());
        }
    }

    @Test
    void refusesConcurrentInteractionsAndBalancesCompletionAndOwnerTeardown() throws Exception {
        try (final var fixture = new Fixture(home)) {
            assertTrue(fixture.env.io().hiddenInputAvailable());
            final var pending = fixture.env.io().readHidden("ignored").toCompletableFuture();
            final var completed = new AtomicInteger();
            pending.whenComplete((value, failure) -> completed.incrementAndGet());
            fixture.ui(() -> null);
            final var storage = fixture.storage();
            fixture.type("erase-me");
            assertTrue(
                    fixture.env.io().readHidden("ignored").toCompletableFuture().isCompletedExceptionally());
            assertTrue(
                    fixture.env.io().readLine("ignored").toCompletableFuture().isCompletedExceptionally());
            assertTrue(fixture.env
                    .io()
                    .pick("ignored", List.of("a"))
                    .toCompletableFuture()
                    .isCompletedExceptionally());
            fixture.ui(() -> {
                invoke(fixture.command, "awaitOwnedWork", new Class<?>[] {UiState.class}, fixture.state);
                invoke(fixture.command, "disposeTab", new Class<?>[] {UiState.class}, fixture.state);
                return null;
            });
            assertTrue(pending.join().isEmpty());
            assertArrayEquals(new char[4096], storage);
            assertEquals(1, completed.get());
            assertEquals(1, fixture.closed.get());
            assertFalse(fixture.env.io().hiddenInputAvailable());
            assertTrue(
                    fixture.env.io().readHidden("ignored").toCompletableFuture().isCompletedExceptionally());
        }
    }

    @Test
    void escapeFutureCancellationPasteAndEofReleaseModalWithoutOrdinaryInput() throws Exception {
        try (final var fixture = new Fixture(home)) {
            for (final var event : new Event[] {
                KeyEvent.ofKey(KeyCode.ESCAPE), KeyEvent.ofChar('d', KeyModifiers.CTRL), new PasteEvent("private-value")
            }) {
                final var pending = fixture.env.io().readHidden("ignored").toCompletableFuture();
                fixture.ui(() -> null);
                final var storage = fixture.storage();
                fixture.type("erase-me");
                fixture.key(event);
                assertTrue(pending.join().isEmpty());
                assertArrayEquals(new char[4096], storage);
                assertEquals("", fixture.state.input.text());
            }
            final var pending = fixture.env.io().readHidden("ignored").toCompletableFuture();
            fixture.ui(() -> null);
            final var storage = fixture.storage();
            fixture.type("erase-me");
            pending.cancel(false);
            assertArrayEquals(new char[4096], storage);
            assertFalse(fixture.frame(120, 40).contains("Hidden input"));
        }
    }

    @Test
    void existingVisibleInteractionRefusesHiddenAndStoppedRunnerDisablesCapability() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var visible = fixture.env.io().readLine("ordinary").toCompletableFuture();
            fixture.ui(() -> null);
            final var hidden = fixture.env.io().readHidden("ignored").toCompletableFuture();
            fixture.ui(() -> null);
            assertTrue(hidden.join().isEmpty());
            assertFalse(visible.isDone());
            fixture.ui(() -> {
                invoke(fixture.command, "awaitOwnedWork", new Class<?>[] {UiState.class}, fixture.state);
                return null;
            });
            assertTrue(visible.join().isEmpty());
            assertFalse(fixture.env.io().hiddenInputAvailable());
        }
    }

    private static Object invoke(final Object target, final String name, final Class<?>[] types, final Object... args) {
        try {
            final var method = target.getClass().getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(target, args);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object field(final Object target, final String name) throws Exception {
        final var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static final class Fixture implements AutoCloseable {
        private final HeadlessBackend backend = new HeadlessBackend();
        private final TuiRunner runner;
        private final TuiCommand command;
        private final UiState state;
        private final ShellEnv env;
        private final AtomicInteger closed = new AtomicInteger();
        private final CompletableFuture<Void> stopped = new CompletableFuture<>();

        private Fixture(final Path home) throws Exception {
            final var tabs = new TabManager();
            try (final var container = ConfiguringContainer.of()
                            .register(new TuiConfigurationTestModule(
                                    Map.of("yca.storageHome", home.toString(), "yca.tui.theme.name", "dark")))
                            .start();
                    final var config = container.lookup(CodingAgentConfiguration.class);
                    final var tuiConfig = container.lookup(TuiConfiguration.class)) {
                final var constructor = Arrays.stream(TuiCommand.class.getConstructors())
                        .filter(it -> it.getParameterCount() == 32)
                        .findFirst()
                        .orElseThrow();
                final var arguments = new Object[constructor.getParameterCount()];
                final var types = constructor.getParameterTypes();
                for (var i = 0; i < types.length; i++) {
                    arguments[i] = types[i] == TuiCommand.TuiConf.class
                            ? new TuiCommand.TuiConf("", "", KeyBindingPreset.STANDARD, false, "dark")
                            : types[i] == CodingAgentConfiguration.class
                                    ? config.instance()
                                    : types[i] == TuiConfiguration.class
                                            ? tuiConfig.instance()
                                            : types[i] == Clock.class
                                                    ? Clock.systemUTC()
                                                    : types[i] == TabManager.class
                                                            ? tabs
                                                            : types[i] == ThinkTagSplitter.class
                                                                    ? new ThinkTagSplitter()
                                                                    : types[i] == TuiSlashCommands.class
                                                                            ? new TuiSlashCommands(
                                                                                    tabs, Optional.empty())
                                                                            : types[i] == SlashRegistry.class
                                                                                    ? new SlashRegistry(List.of())
                                                                                    : null;
                }
                command = (TuiCommand) constructor.newInstance(arguments);
            }
            final var environment = new AtomicReference<ShellEnv>();
            final TuiSessionLifecycle lifecycle = view -> {
                environment.set(view);
                return new TuiSessionLifecycle.Session() {
                    @Override
                    public CompletionStage<ShellOutcome> submit(final String input, final BooleanSupplier cancelled) {
                        throw new AssertionError("Hidden input must not submit ordinary input");
                    }

                    @Override
                    public List<String> status() {
                        return List.of("offline");
                    }

                    @Override
                    public void close() {
                        closed.incrementAndGet();
                    }
                };
            };
            final var lifecycleField = TuiCommand.class.getDeclaredField("productLifecycle");
            lifecycleField.setAccessible(true);
            lifecycleField.set(command, lifecycle);
            runner = TuiRunner.create(TuiConfig.builder()
                    .backend(backend)
                    .mouseCapture(false)
                    .rawMode(false)
                    .alternateScreen(false)
                    .bracketedPaste(false)
                    .shutdownHook(false)
                    .tickRate(Duration.ofMillis(1))
                    .pollTimeout(Duration.ofMillis(1))
                    .build());
            state = (UiState) invoke(
                    command,
                    "newTab",
                    new Class<?>[] {TuiRunner.class, String.class, ChatSettings.class},
                    runner,
                    "test",
                    null);
            env = environment.get();
            assertFalse(env.io().hiddenInputAvailable(), "not available before interaction loop");
            final var started = new CompletableFuture<Void>();
            Thread.startVirtualThread(() -> {
                try {
                    runner.run((event, current) -> false, frame -> {
                        if (!started.isDone()) {
                            invoke(command, "render", new Class<?>[] {Frame.class, UiState.class}, frame, state);
                            started.complete(null);
                        }
                    });
                    stopped.complete(null);
                } catch (final Throwable failure) {
                    started.completeExceptionally(failure);
                    stopped.completeExceptionally(failure);
                }
            });
            started.join();
        }

        private <T> T ui(final Supplier<T> action) {
            final var result = new CompletableFuture<T>();
            runner.runLater(() -> {
                try {
                    result.complete(action.get());
                } catch (final Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            return result.join();
        }

        private void key(final Event event) {
            ui(() -> invoke(
                    command,
                    "onKey",
                    new Class<?>[] {Event.class, TuiRunner.class, UiState.class},
                    event,
                    runner,
                    state));
        }

        private void type(final String value) {
            for (final var ch : value.toCharArray()) {
                key(KeyEvent.ofChar(ch));
            }
        }

        private String frame(final int width, final int height) {
            return ui(() -> {
                final var buffer = Buffer.empty(new Rect(0, 0, width, height));
                invoke(command, "render", new Class<?>[] {Frame.class, UiState.class}, Frame.forTesting(buffer), state);
                return Arrays.stream(SelectionState.snapshot(buffer))
                        .map(row -> String.join("", row))
                        .collect(joining("\n"));
            });
        }

        private PromptHistory history() throws Exception {
            return (PromptHistory) field(command, "promptHistory");
        }

        private char[] storage() throws Exception {
            final var interaction = ((AtomicReference<?>) field(command, "hiddenInteraction")).get();
            final var input = (HiddenInput) invoke(interaction, "input", new Class<?>[0]);
            return (char[]) field(input, "characters");
        }

        @Override
        public void close() {
            ui(() -> {
                if (closed.get() == 0) {
                    invoke(command, "awaitOwnedWork", new Class<?>[] {UiState.class}, state);
                    invoke(command, "disposeTab", new Class<?>[] {UiState.class}, state);
                }
                return null;
            });
            runner.quit();
            stopped.join();
            assertFalse(env.io().hiddenInputAvailable());
            runner.close();
        }
    }
}
