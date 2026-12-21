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

/** No default mutation. Activation requires both a named action and --apply. */
@DefaultScoped
@Command(
        name = {"bestie", "service", "control"},
        description =
                "Inspect/status, enable, disable, start, safely stop, or resume admissions for the owned user service.")
public class BestieServiceControlCommand implements Runnable {
    private final Conf options;
    private final ServiceLifecycle lifecycle;
    private final Stdout stdout;

    public BestieServiceControlCommand(final Conf options, final ServiceLifecycle lifecycle, final Stdout stdout) {
        this.options = options;
        this.lifecycle = lifecycle;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        try {
            final var action = options.action();
            if (options.machine() && (action != Operation.status || options.apply())) {
                throw new IllegalArgumentException("--machine is only supported for read-only status");
            }
            if (action == Operation.inspect) {
                stdout.stream().println(lifecycle.inspect());
                return;
            }
            if (action == Operation.status) {
                final var status = lifecycle.status();
                if (options.machine()) {
                    stdout.stream().println(machineStatus(status));
                } else {
                    stdout.stream().println(status);
                }
                return;
            }
            if (action == null) {
                throw new IllegalArgumentException("Expected inspect/status/start/stop/enable/disable/resume");
            }
            if (!options.apply()) {
                stdout.stream().println("Dry run: " + action + "; no manager or drain operation performed.");
                stdout.stream().println(lifecycle.inspect());
                return;
            }
            switch (action) {
                case start -> stdout.stream().println(lifecycle.start());
                case stop -> lifecycle.stop();
                case enable -> lifecycle.enable();
                case disable -> lifecycle.disable();
                case resume -> {
                    lifecycle.resume();
                    stdout.stream().println("Service admissions reopened; the service was not started.");
                }
                default -> throw new IllegalArgumentException("Unsupported action");
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String machineStatus(final ServiceLifecycle.Inspection status) {
        return "bestie-service-status-v1 installed=" + status.installed() + " enabled=" + status.enabled()
                + " active=" + status.active() + " ready="
                + status.coordinator().ready() + " degraded="
                + status.coordinator().degraded();
    }

    @io.yupiik.fusion.framework.build.api.json.JsonModel
    public enum Operation {
        inspect,
        status,
        start,
        stop,
        enable,
        disable,
        resume
    }

    @RootConfiguration("bestie.service.control")
    public record Conf(
            @Property(
                    defaultValue = "io.yupiik.ia.agent.bestie.cli.BestieServiceControlCommand.Operation.inspect",
                    documentation =
                            "inspect/status/start/stop/enable/disable/resume; start activates, resume only reopens a verified closed fence.")
            Operation action,

            @Property(defaultValue = "false", documentation = "Explicitly authorize a named mutating action.")
            boolean apply,

            @Property(
                    defaultValue = "false",
                    documentation = "For read-only status, emit one versioned machine record.")
            boolean machine) {
        public Conf(final Operation action, final boolean apply) {
            this(action, apply, false);
        }
    }
}
