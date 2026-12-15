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
import java.util.Objects;

/** Bestie foreground conversation in the shared production full-screen TUI engine. */
@DefaultScoped
@Command(
        name = {"bestie", "tui"},
        description = "Open a conversation-only Bestie terminal with model-free management navigation.")
public class BestieTuiCommand implements Runnable {
    private final Conf options;
    private final BestieTuiFrontend frontend;

    public BestieTuiCommand(final Conf options, final BestieTuiFrontend frontend) {
        this.options = Objects.requireNonNull(options);
        this.frontend = Objects.requireNonNull(frontend);
    }

    @Override
    public void run() {
        frontend.run(options);
    }

    @RootConfiguration("bestie.tui")
    public record Conf(
            @Property(
                    documentation =
                            "Bridge-owned session to resume on first explicit /send; history is never replayed.")
            String resume,

            @Property(
                    documentation =
                            "Foreground project ID, or an absolute directory when the owner allows custom"
                                    + " directories. If omitted, new chats with a foreground catalog offer a picker on first send.")
            String project,

            @Property(value = "working-dir", documentation = "Real project working directory.")
            String workingDir,

            @Property(documentation = "Exact configured provider identity; resume uses its saved route.")
            String provider,

            @Property(documentation = "Exact literal model; no implicit fallback.")
            String model,

            @Property(documentation = "Exact owner-configured persona-only profile; restored on resume when omitted.")
            String profile) {}
}
