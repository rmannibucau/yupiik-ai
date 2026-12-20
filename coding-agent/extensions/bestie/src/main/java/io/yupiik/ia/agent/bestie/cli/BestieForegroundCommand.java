/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import java.util.Objects;

/** Explicit one-prompt local frontend. Not a task launch, learner, or coordinator command. */
@DefaultScoped
@Command(
        name = {"bestie", "cli"},
        description =
                "Send one foreground prompt with --send true, using a configured project and model route. No background task is launched.")
public class BestieForegroundCommand implements Runnable {
    private final Conf options;
    private final BestieForegroundFrontend frontend;
    private final EntryAuthority entry;

    public BestieForegroundCommand(
            final Conf options, final BestieForegroundFrontend frontend, final EntryAuthority entry) {
        this.options = Objects.requireNonNull(options);
        this.frontend = Objects.requireNonNull(frontend);
        this.entry = Objects.requireNonNull(entry);
    }

    /** Owning local composition authenticates input, resolves project/policy/setup and supplies ordinary terminal IO. */
    @FunctionalInterface
    public interface EntryAuthority {
        Entry resolve(Conf input);
    }

    public record Entry(BestieForegroundFrontend.Admission admission, ShellFrontend frontend, ShellIO io) {
        public Entry {
            Objects.requireNonNull(admission);
            Objects.requireNonNull(frontend);
            Objects.requireNonNull(io);
        }
    }

    @Override
    public void run() {
        if (!options.send() || options.prompt() == null || options.prompt().isBlank()) {
            throw new IllegalArgumentException(
                    "bestie cli requires --send true and a non-blank --prompt for each turn. "
                            + "See bestie cli --help for setup options.");
        }
        final var trusted = Objects.requireNonNull(entry.resolve(options));
        // The prompt and remember directive are authenticated input, never history replay or tool arguments.
        try (final var attachment =
                frontend.open(trusted.admission(), options.resume(), trusted.frontend(), trusted.io())) {
            trusted.frontend().status("Bestie foreground session " + attachment.id());
            final var sent = attachment
                    .submit(options.prompt(), Thread.currentThread()::isInterrupted)
                    .toCompletableFuture()
                    .join();
            if (!Boolean.TRUE.equals(sent)) {
                trusted.frontend().status("Foreground prompt was not sent");
            }
        }
    }

    @RootConfiguration("bestie.cli")
    public record Conf(
            @Property(
                    documentation =
                            "Non-blank human prompt for this turn; no tools by default. Never replayed on resume.")
            String prompt,

            @Property(
                    documentation = "Set --send true to authorize a real model turn, not a setup check.",
                    defaultValue = "false")
            boolean send,

            @Property(
                    documentation = "Bestie foreground session ID from a previous turn; keeps its project and workdir.")
            String resume,

            @Property(
                    documentation = "Foreground-enabled project ID (or configured default for a new session). "
                            + "An absolute custom project directory requires bestie.foreground.allowCustomProjectDir.")
            String project,

            @Property(
                    value = "working-dir",
                    documentation = "With bestie.foreground, an existing directory relative to the selected project "
                            + "(e.g. src); omit for the project root on a new session.")
            String workingDir,

            @Property(documentation = "Exact configured provider ID allowed by the foreground data policy.")
            String provider,

            @Property(documentation = "Exact model ID without the $provider/ prefix; policy uses $provider/model.")
            String model,

            @Property(documentation = "Optional explicit human remember directive, validated by trusted entry.")
            String remember,

            @Property(
                    documentation =
                            "Exact owner-configured persona-only agent profile; restored on resume when omitted.")
            String profile) {}
}
