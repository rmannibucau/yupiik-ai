/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.buffer.DiffResult;
import dev.tamboui.layout.Position;
import dev.tamboui.layout.Rect;
import dev.tamboui.layout.Size;
import dev.tamboui.terminal.Backend;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.PasteEvent;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ShellRegistry;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.shell.ThinkTagSplitter;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.shell.slash.SlashRegistry;
import io.yupiik.ia.agent.core.wiring.AutoLogConfigurer;
import io.yupiik.ia.agent.tui.KeyBindingPreset;
import io.yupiik.ia.agent.tui.TabManager;
import io.yupiik.ia.agent.tui.ToolOutputFormat;
import io.yupiik.ia.agent.tui.TuiCommand;
import io.yupiik.ia.agent.tui.TuiConfiguration;
import io.yupiik.ia.agent.tui.TuiRunnerFactory;
import io.yupiik.ia.agent.tui.TuiSessionLifecycle;
import io.yupiik.ia.agent.tui.TuiSlashCommands;
import io.yupiik.ia.agent.tui.TuiUiContribution;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Real full-screen runner and key events, no terminal, transport, sleeps or global stream capture. */
final class BestieTerminalFixture {
    private final CompletableFuture<TuiRunner> started = new CompletableFuture<>();
    private final AtomicReference<CompletableFuture<ShellOutcome>> submission = new AtomicReference<>();
    private final Buffer buffer;
    private final int width;
    private final int height = 36;
    private final CompletableFuture<Void> painted = new CompletableFuture<>();
    private volatile String screen = "";
    private final List<ScreenWaiter> screenWaiters = new CopyOnWriteArrayList<>();
    private final List<String> operations = new CopyOnWriteArrayList<>();
    private Runnable beforeCompletion = () -> {};

    private record ScreenWaiter(String text, CompletableFuture<Void> ready) {}

    BestieTerminalFixture(final int width) {
        this.width = width;
        buffer = Buffer.empty(new Rect(0, 0, width, height));
    }

    TuiCommand command(
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ExecutorService executor,
            final Clock clock) {
        final var ui = new TuiConfiguration(
                null, "#9d7cd8", "#fab283", "#7fd88f", "#f5a742", "#e06c75", "#b896d8", "#eeeeee", "#808080", -1.0,
                0.22, 0.14, 0.85, "#484848", "#606060", "#141414", "auto", "auto", 4000L, 3500L, true, "ascii", "auto",
                "auto", List.of(), null, null, false, 3, 10, "", 0.8, "#ff5555", null, null);
        final var tabs = new TabManager();
        final var slash = new TuiSlashCommands(tabs, Optional.empty());
        final var factory = new TuiRunnerFactory() {
            @Override
            public TuiRunner create(final TuiCommand.TuiConf conf, final boolean hideCursor) throws Exception {
                final var runner = TuiRunner.create(TuiConfig.builder()
                        .backend(backend())
                        .mouseCapture(false)
                        .rawMode(false)
                        .alternateScreen(false)
                        .bracketedPaste(false)
                        .shutdownHook(false)
                        .tickRate(Duration.ofMillis(1))
                        .pollTimeout(Duration.ofMillis(1))
                        .build());
                started.complete(runner);
                return runner;
            }
        };
        return new TuiCommand(
                new TuiCommand.TuiConf(
                        "",
                        "",
                        KeyBindingPreset.STANDARD,
                        false,
                        false,
                        "dark",
                        List.of("MUST NOT REPLAY STARTUP INPUT"),
                        null),
                ui,
                configuration,
                new ShellRegistry(null),
                null,
                null,
                null,
                null,
                null,
                new SpeakerLabels(configuration, null),
                new AutoLogConfigurer(configuration),
                null,
                executor,
                null,
                null,
                null,
                null,
                new ThinkTagSplitter(),
                factory,
                slash,
                new SlashRegistry(List.of(slash)),
                clock,
                null,
                new ToolOutputFormat(mapper),
                null,
                tabs,
                null,
                null,
                null,
                mapper,
                null,
                null) {
            @Override
            public void run(final TuiSessionLifecycle lifecycle, final TuiUiContribution contribution) {
                super.run(view -> wrap(lifecycle.newSession(view)), contribution);
            }
        };
    }

    private TuiSessionLifecycle.Session wrap(final TuiSessionLifecycle.Session session) {
        return new TuiSessionLifecycle.Session() {
            @Override
            public CompletionStage<BtwAnswerer.BtwAnswer> askBtw(
                    final String question, final BooleanSupplier cancelled) {
                final var result = submission.get();
                operations.add("BTW accepted: " + question);
                return session.askBtw(question, cancelled).whenComplete((answer, failure) -> {
                    operations.add("BTW settled: " + (failure == null ? "answer" : failure));
                    if (failure == null) {
                        result.complete(ShellOutcome.none());
                    } else {
                        result.completeExceptionally(failure);
                    }
                });
            }

            @Override
            public CompletionStage<ShellOutcome> submit(final String input, final BooleanSupplier cancelled) {
                final var result = submission.get();
                operations.add("Submit accepted: " + input);
                // Observe the consumer's completion boundary, not just the session's result.
                // Until this callback returns, the TUI can still reject the next input as busy
                // and its outcome application may not even have been queued ahead of barrier().
                final var observed = new CompletableFuture<ShellOutcome>() {
                    @Override
                    public CompletableFuture<ShellOutcome> whenComplete(
                            final BiConsumer<? super ShellOutcome, ? super Throwable> action) {
                        return super.whenComplete((outcome, failure) -> {
                            beforeCompletion.run();
                            try {
                                action.accept(outcome, failure);
                            } finally {
                                operations.add("TUI completion observed: " + (failure == null ? outcome : failure));
                                if (failure == null) {
                                    result.complete(outcome);
                                } else {
                                    result.completeExceptionally(failure);
                                }
                            }
                        });
                    }
                };
                try {
                    session.submit(input, cancelled).whenComplete((outcome, failure) -> {
                        if (failure == null) {
                            observed.complete(outcome);
                        } else {
                            observed.completeExceptionally(failure);
                        }
                    });
                    return observed;
                } catch (final RuntimeException | Error failure) {
                    operations.add("Submit threw: " + failure);
                    result.completeExceptionally(failure);
                    throw failure;
                }
            }

            @Override
            public List<String> status() {
                return session.status();
            }

            @Override
            public void close() {
                session.close();
            }
        };
    }

    void awaitReady(final CompletableFuture<Void> running) throws Exception {
        // Harness liveness allowance under concurrent JVM startup, not a UI latency assertion.
        CompletableFuture.anyOf(painted, running).get(60, TimeUnit.SECONDS);
    }

    void beforeCompletion(final Runnable action) {
        beforeCompletion = action;
    }

    void input(final String text) throws Exception {
        final var done = inputAsync(text);
        final ShellOutcome outcome;
        try {
            outcome = done.get(60, TimeUnit.SECONDS);
        } catch (final TimeoutException failure) {
            throw new TimeoutException("No TUI completion for " + text + "\n" + diagnostics());
        }
        if (!(outcome instanceof ShellOutcome.Quit)) {
            barrier();
        }
    }

    void key(final KeyCode key) {
        started.join().dispatch(KeyEvent.ofKey(key));
    }

    void awaitScreen(final String text) throws Exception {
        final var ready = new CompletableFuture<Void>();
        final var waiter = new ScreenWaiter(text, ready);
        screenWaiters.add(waiter);
        try {
            if (screen.contains(text)) {
                ready.complete(null);
            }
            ready.get(60, TimeUnit.SECONDS);
        } finally {
            screenWaiters.remove(waiter);
        }
    }

    CompletableFuture<ShellOutcome> inputAsync(final String text) throws Exception {
        final var done = new CompletableFuture<ShellOutcome>();
        submission.set(done);
        type(text);
        return done;
    }

    void type(final String text) throws Exception {
        final var runner = started.get(60, TimeUnit.SECONDS);
        operations.add("Typed: " + text);
        runner.dispatch(new PasteEvent(text));
        runner.dispatch(KeyEvent.ofKey(KeyCode.ENTER));
    }

    void barrier() throws Exception {
        final var barrier = new CompletableFuture<Void>();
        started.get(60, TimeUnit.SECONDS).runLater(() -> barrier.complete(null));
        barrier.get(60, TimeUnit.SECONDS);
    }

    void quit() {
        final var runner = started.getNow(null);
        if (runner != null) {
            runner.quit();
        }
    }

    String screen() {
        return screen;
    }

    String diagnostics() {
        return String.join("\n", operations) + "\nScreen:\n" + screen;
    }

    private Backend backend() {
        return new Backend() {
            @Override
            public Size size() {
                return new Size(width, height);
            }

            @Override
            public void draw(final DiffResult diff) {
                for (var i = 0; i < diff.size(); i++) {
                    buffer.set(diff.getX(i), diff.getY(i), diff.getCell(i));
                }
                final var text = new StringBuilder();
                for (var y = 0; y < height; y++) {
                    for (var x = 0; x < width; x++) {
                        final var cell = buffer.get(x, y);
                        text.append(cell.isEmpty() ? " " : cell.symbol());
                    }
                    text.append('\n');
                }
                screen = text.toString();
                screenWaiters.forEach(waiter -> {
                    if (screen.contains(waiter.text())) {
                        waiter.ready().complete(null);
                    }
                });
                painted.complete(null);
            }

            @Override
            public void flush() {}

            @Override
            public void writeRaw(final String text) {}

            @Override
            public void clear() {}

            @Override
            public void showCursor() {}

            @Override
            public void hideCursor() {}

            @Override
            public Position getCursorPosition() {
                return Position.ORIGIN;
            }

            @Override
            public void setCursorPosition(final Position position) {}

            @Override
            public void enterAlternateScreen() {}

            @Override
            public void leaveAlternateScreen() {}

            @Override
            public void enableRawMode() {}

            @Override
            public void disableRawMode() {}

            @Override
            public void onResize(final Runnable callback) {}

            @Override
            public int read(final int timeoutMillis) {
                return -2;
            }

            @Override
            public int peek(final int timeoutMillis) {
                return -2;
            }

            @Override
            public void close() {}
        };
    }
}
