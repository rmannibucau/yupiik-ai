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
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.IOException;
import java.io.UncheckedIOException;

@DefaultScoped
@Command(
        name = {"bestie", "service", "remove"},
        description = "Explicitly drain and remove an owned user service, preserving all Bestie data/workspaces.")
public class BestieServiceRemoveCommand implements Runnable {
    private final Conf options;
    private final ServiceLifecycle lifecycle;
    private final Stdout stdout;

    public BestieServiceRemoveCommand(final Conf options, final ServiceLifecycle lifecycle, final Stdout stdout) {
        this.options = options;
        this.lifecycle = lifecycle;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        try {
            if (!options.apply()) {
                stdout.stream()
                        .println("Dry run: removal requires fenced admissions and trusted worker/descendant/ownership"
                                + " drain.");
                stdout.stream().println(lifecycle.inspect());
                return;
            }
            lifecycle.remove();
            stdout.stream().println("Owned service removed; Bestie data, workspaces and recovery backups preserved.");
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @RootConfiguration("bestie.service.remove")
    public record Conf(
            @Property(
                    defaultValue = "false",
                    documentation = "Explicitly authorize drain, stop, disable and owned unit removal.")
            boolean apply) {}
}
