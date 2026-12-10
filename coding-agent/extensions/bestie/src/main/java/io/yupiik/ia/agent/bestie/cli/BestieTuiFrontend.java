/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy.Binding;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundProjects.Catalog;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.shell.slash.ArgCompletion;
import io.yupiik.ia.agent.core.shell.slash.CompletionEngine;
import io.yupiik.ia.agent.tui.TuiCommand;
import io.yupiik.ia.agent.tui.TuiSessionLifecycle;
import io.yupiik.ia.agent.tui.TuiUiContribution;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bestie session owner plugged into the shared full-screen engine, never the ordinary YCA runtime. */
public final class BestieTuiFrontend {
    private static final List<String> COMMANDS = List.of(
            "/send",
            "/btw",
            "/menu",
            "/manage",
            "/management",
            "/status",
            "/provider",
            "/model",
            "/profile",
            "/agent",
            "/project",
            "/resume",
            "/help",
            "/quit");
    private static final String HELP = "Enter sends an explicit human prompt; /send <prompt> also works. /btw"
            + " <question>, /manage [page], /status, /provider <id>, /model <literal>, /profile <name>, /resume <id>,"
            + " /project (new chat only), /menu, /help, /quit. Navigation never sends a prompt. Route selection is"
            + " allowed before the first send only. Esc"
            + " cancels; closing waits for the trusted foreground completion and drainage.";
    private static final String CUSTOM_PROJECT = "Custom absolute directory...";
    private static final String CUSTOM_PROJECT_PROMPT = "Enter an absolute project directory (Esc cancels)";
    private final Supplier<Runtime> runtime;
    private final Supplier<Optional<Catalog>> projects;
    private final TuiCommand screen;
    private final TuiUiContribution management;
    private final CompletionEngine completion;

    public BestieTuiFrontend(
            final Supplier<Runtime> runtime,
            final Supplier<Optional<Catalog>> projects,
            final TuiCommand screen,
            final TuiUiContribution management) {
        this.runtime = Objects.requireNonNull(runtime);
        this.projects = Objects.requireNonNull(projects);
        this.screen = Objects.requireNonNull(screen);
        this.management = Objects.requireNonNull(management);
        final var pages = ArgCompletion.wholeArgument(
                "pages",
                ignored -> this.management.pages().stream()
                        .map(TuiUiContribution.Page::id)
                        .toList());
        completion = new CompletionEngine(
                () -> COMMANDS,
                command -> switch (command) {
                    case "manage", "management" -> pages;
                    default -> ArgCompletion.NONE;
                },
                null);
    }

    /** Borrowed foreground authorities; lookup remains lazy until explicit human input. */
    public record Runtime(
            BestieForegroundFrontend frontend, BestieForegroundCommand.EntryAuthority entry, Runnable release)
            implements AutoCloseable {
        public Runtime {
            Objects.requireNonNull(frontend);
            Objects.requireNonNull(entry);
            Objects.requireNonNull(release);
        }

        @Override
        public void close() {
            release.run();
        }
    }

    public void run(final BestieTuiCommand.Conf options) {
        Objects.requireNonNull(options);
        screen.run(view -> new Session(options, view), management);
    }

    private final class Session implements TuiSessionLifecycle.Session {
        private final BestieTuiCommand.Conf options;
        private final ShellEnv view;
        private Runtime active;
        private BestieForegroundFrontend.Attachment attachment;
        private BestieForegroundFrontend.Admission admitted;
        private String resume;
        private String provider;
        private String model;
        private String profile;
        private String chosenProject;
        private volatile boolean failed;
        private boolean closed;

        private Session(final BestieTuiCommand.Conf options, final ShellEnv view) {
            this.options = options;
            this.view = view;
            resume = options.resume();
            provider = options.provider();
            model = options.model();
            profile = options.profile();
        }

        @Override
        public CompletionEngine.Suggestion complete(final String line, final int cursor) {
            return completion.suggest(line, cursor);
        }

        @Override
        public CompletionStage<ShellOutcome> submit(final String input, final BooleanSupplier cancelled) {
            if (closed) {
                throw new IllegalStateException("Bestie session is closed");
            }
            final var line = input.strip();
            if (line.equals("/btw") || line.startsWith("/btw ")) {
                return askBtw(line.substring(4).strip(), cancelled)
                        .thenApply(answer -> ShellOutcome.transcript(answer.text()));
            }
            if (line.equals("/quit")) {
                return completed(ShellOutcome.quit());
            }
            if (line.equals("/help")) {
                return completed(ShellOutcome.transcript("\n\n" + HELP + "\n"));
            }
            if (line.equals("/status")) {
                return completed(ShellOutcome.transcript("\n\n" + String.join("\n\n", status()) + "\n"));
            }
            if (line.equals("/menu")) {
                return manage("");
            }
            if (line.equals("/project")) {
                if (attachment != null || resume != null || failed) {
                    return completed(ShellOutcome.error("Project selection is only available for a new chat"));
                }
                return projects.get()
                        .map(catalog -> pickProject(catalog, cancelled, project -> {
                            chosenProject = project;
                            return completed(ShellOutcome.status("Project selected for the new chat; nothing sent"));
                        }))
                        .orElseGet(() -> completed(ShellOutcome.error("No foreground project picker is configured")));
            }
            if (line.equals("/manage")
                    || line.startsWith("/manage ")
                    || line.equals("/management")
                    || line.startsWith("/management ")) {
                return manage(line.substring(line.indexOf(' ') < 0 ? line.length() : line.indexOf(' ') + 1)
                        .strip());
            }
            for (final var command : List.of("/provider ", "/model ", "/profile ", "/agent ", "/resume ")) {
                if (line.startsWith(command)) {
                    if (attachment != null || failed) {
                        return completed(
                                ShellOutcome.error("Leave and reopen to replace a live or failed foreground pin"));
                    }
                    final var value = line.substring(command.length()).strip();
                    if (value.isEmpty()) {
                        return completed(ShellOutcome.error("An exact selection is required"));
                    }
                    switch (command) {
                        case "/provider " -> {
                            if (!Objects.equals(provider, value)) {
                                model = null; // never inherit a different provider's model
                            }
                            provider = value;
                        }
                        case "/model " -> model = value;
                        case "/profile ", "/agent " -> profile = value;
                        case "/resume " -> {
                            resume = value;
                            chosenProject = null;
                            provider = null;
                            model = null;
                            profile = null;
                        }
                        default -> throw new IllegalStateException(command);
                    }
                    return completed(ShellOutcome.status("Selection saved locally; nothing sent"));
                }
            }
            if (line.startsWith("/") && !line.startsWith("/send ")) {
                return completed(ShellOutcome.error("Unsupported command; nothing sent. " + HELP));
            }
            final var prompt = line.startsWith("/send ") ? line.substring(6).strip() : line;
            if (prompt.isBlank()) {
                return completed(ShellOutcome.error("An explicit human prompt is required"));
            }
            if (failed) {
                return completed(ShellOutcome.error("Foreground failed; leave and reopen. No automatic retry."));
            }
            final var requestedProject = chosenProject == null ? options.project() : chosenProject;
            if (attachment == null && resume == null && requestedProject == null) {
                final var catalog = projects.get();
                if (catalog.isPresent()) {
                    return pickProject(catalog.get(), cancelled, project -> {
                        chosenProject = project;
                        return send(prompt, project, cancelled);
                    });
                }
            }
            return send(prompt, requestedProject, cancelled);
        }

        private CompletionStage<ShellOutcome> pickProject(
                final Catalog catalog,
                final BooleanSupplier cancelled,
                final Function<String, CompletionStage<ShellOutcome>> selected) {
            final var labels = new LinkedHashMap<String, String>();
            for (final var project : catalog.projects()) {
                final var label = project.id() + " - " + project.path();
                if (project.id().equals(catalog.defaultProject())) {
                    // ShellIO initially highlights the first row. Keep every other choice available.
                    final var defaultFirst = label + " (default)";
                    labels.putFirst(defaultFirst, project.id());
                } else {
                    labels.put(label, project.id());
                }
            }
            if (catalog.allowCustomProjectDir()) {
                labels.put(CUSTOM_PROJECT, null);
            }
            if (labels.isEmpty()) {
                return completed(ShellOutcome.error("No foreground projects are available; nothing sent"));
            }
            return view.io()
                    .pick("Project for new chat", List.copyOf(labels.keySet()))
                    .thenCompose(choice -> {
                        if (choice.isEmpty() || cancelled.getAsBoolean()) {
                            return completed(ShellOutcome.none());
                        }
                        final var label = choice.get();
                        if (!labels.containsKey(label)) {
                            return completed(ShellOutcome.error("Unknown project selection; nothing sent"));
                        }
                        if (!CUSTOM_PROJECT.equals(label)) {
                            return selected.apply(labels.get(label));
                        }
                        // The shared full-screen input uses the ordinary editor for readLine; show its intent
                        // explicitly.
                        view.frontend().status(CUSTOM_PROJECT_PROMPT);
                        return view.io().readLine(CUSTOM_PROJECT_PROMPT).thenCompose(path -> {
                            if (path.isEmpty() || cancelled.getAsBoolean()) {
                                return completed(ShellOutcome.none());
                            }
                            final var value = path.get().strip();
                            final boolean absolute;
                            try {
                                absolute = Path.of(value).isAbsolute();
                            } catch (final InvalidPathException ignored) {
                                return completed(
                                        ShellOutcome.error("Enter a valid absolute project directory; nothing sent"));
                            }
                            // Admission, not the picker, resolves and authorizes the directory.
                            return absolute
                                    ? selected.apply(value)
                                    : completed(ShellOutcome.error(
                                            "Enter a valid absolute project directory; nothing sent"));
                        });
                    });
        }

        private CompletionStage<ShellOutcome> send(
                final String prompt, final String project, final BooleanSupplier cancelled) {
            try {
                if (active == null) {
                    active = Objects.requireNonNull(runtime.get());
                }
                final var trusted = active.entry()
                        .resolve(new BestieForegroundCommand.Conf(
                                prompt,
                                true,
                                attachment == null ? resume : attachment.id(),
                                project,
                                options.workingDir(),
                                provider,
                                model,
                                null,
                                profile));
                if (attachment == null) {
                    admitted = trusted.admission();
                    attachment = active.frontend().open(admitted, resume, conversationView(), view.io());
                    view.session().sessionId(attachment.id());
                    view.frontend().status("Bestie foreground session " + attachment.id());
                } else {
                    checkUnchanged(admitted, trusted.admission());
                }
                view.transcript().startUserTurn(prompt);
                return attachment.submit(prompt, cancelled).handle((sent, failure) -> {
                    if (failure != null) {
                        failed = true;
                        throw new IllegalStateException("Foreground prompt failed; no automatic retry", failure);
                    }
                    if (!Boolean.TRUE.equals(sent)) {
                        failed = true;
                        throw new IllegalStateException("Foreground prompt was not sent; no automatic retry");
                    }
                    return ShellOutcome.none();
                });
            } catch (final RuntimeException failure) {
                failed = true;
                throw failure;
            }
        }

        private ShellFrontend conversationView() {
            return new ShellFrontend() {
                private volatile boolean streamed;

                @Override
                public void beginTurn() {
                    streamed = false;
                    view.frontend().beginTurn();
                }

                @Override
                public void onEvent(final AgentEvent event) {
                    if (event.subagentId() == null) {
                        if (event instanceof AgentEvent.TextReset) {
                            streamed = false;
                        } else if (event instanceof AgentEvent.TextDelta delta
                                && !delta.delta().isEmpty()) {
                            streamed = true;
                        }
                    }
                    view.frontend().onEvent(event);
                }

                @Override
                public void status(final String message) {
                    view.frontend().status(message);
                }

                @Override
                public void notice(final AgentEvent.Notice.Level level, final String message) {
                    view.frontend().notice(level, message);
                }

                @Override
                public void transcript(final String markdown) {
                    // Streaming is already in the view; non-streaming providers still need the
                    // attachment's verified final echo. Neither path appends persistent evidence.
                    if (!streamed) {
                        view.frontend().transcript(markdown);
                    }
                }

                @Override
                public void error(final String message) {
                    view.frontend().error(message);
                }

                @Override
                public void showThinking(final boolean value) {
                    view.frontend().showThinking(value);
                }

                @Override
                public void showToolOutput(final ToolOutputVisibility value) {
                    view.frontend().showToolOutput(value);
                }
            };
        }

        private CompletionStage<ShellOutcome> manage(final String requested) {
            final var pages = management.pages();
            final CompletionStage<Optional<String>> selected = requested.isEmpty()
                    ? view.io()
                            .pick(
                                    management.title() + " navigation - arrows to select, Enter to open, Esc to close",
                                    pages.stream()
                                            .map(TuiUiContribution.Page::label)
                                            .toList())
                    : CompletableFuture.completedStage(Optional.of(requested));
            return selected.thenCompose(choice -> choice.flatMap(value -> pages.stream()
                            .filter(page ->
                                    page.id().equals(value) || page.label().equals(value))
                            .findFirst())
                    .map(page -> page.action().open(view))
                    .orElseGet(() -> completed(
                            requested.isEmpty()
                                    ? ShellOutcome.none()
                                    : ShellOutcome.error("Unknown Bestie management page; nothing sent or changed"))));
        }

        @Override
        public CompletionStage<BtwAnswerer.BtwAnswer> askBtw(final String question, final BooleanSupplier cancelled) {
            if (closed || failed || attachment == null) {
                throw new IllegalStateException("Open a foreground conversation before asking BTW");
            }
            return attachment.ask(question, cancelled);
        }

        @Override
        public List<String> status() {
            final var selected = admitted == null ? null : admitted.selection().settings();
            return List.of(
                    "Bestie",
                    "Canonical foreground - conversation only",
                    "session: " + (attachment == null ? resume == null ? "new (not opened)" : resume : attachment.id()),
                    "project: "
                            + (admitted != null
                                    ? admitted.selection().project()
                                    : Objects.toString(
                                            chosenProject == null ? options.project() : chosenProject,
                                            resume == null ? "on first send" : "saved scope on send")),
                    "provider: "
                            + (selected == null
                                    ? Objects.toString(provider, "saved route on send")
                                    : selected.providerId()),
                    "model: " + (selected == null ? Objects.toString(model, "saved route on send") : selected.model()),
                    failed ? "Failed - no retry" : "Only explicit human input dispatches",
                    "/menu - navigation; /manage <page> - open directly",
                    "/help - commands",
                    "Esc - cancel; /quit - close");
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            final var borrowed = active;
            try (borrowed) {
                if (attachment != null) {
                    attachment.close();
                }
            }
        }
    }

    private CompletionStage<ShellOutcome> completed(final ShellOutcome outcome) {
        return CompletableFuture.completedStage(outcome);
    }

    private void checkUnchanged(
            final BestieForegroundFrontend.Admission original, final BestieForegroundFrontend.Admission current) {
        final var before = original.selection();
        final var after = current.selection();
        final var oldSetup = original.setup();
        final var newSetup = current.setup();
        if ((oldSetup == null) != (newSetup == null)
                || (oldSetup != null
                        && (!oldSetup.rootId().equals(newSetup.rootId())
                                || !oldSetup.authorizationRevision().equals(newSetup.authorizationRevision())))
                || !before.policy().bindings().stream()
                        .map(Binding::revision)
                        .toList()
                        .equals(after.policy().bindings().stream()
                                .map(Binding::revision)
                                .toList())
                || !before.project().equals(after.project())
                || !before.workdir().equals(after.workdir())
                || !before.destination().equals(after.destination())
                || !Objects.equals(before.settings(), after.settings())
                || !Objects.equals(before.profile(), after.profile())) {
            throw new IllegalStateException(
                    "Foreground settings changed; leave and reopen rather than replacing a live pin");
        }
    }
}
