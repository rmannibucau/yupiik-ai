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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.Map;

/** Explicit local owner operations. Construction and admission do not start the controller. */
@DefaultScoped
@Command(
        name = {"bestie", "controller"},
        description = "Explicitly admit, control or execute one bounded controller iteration.")
public class BestieControllerCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieCoordinator coordinator;
    private final BestieController controller;
    private final BestieManagement.Owner owner;
    private final JsonMapper mapper;

    public BestieControllerCommand(
            final Conf options,
            final BestieCoordinator coordinator,
            final BestieController controller,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.coordinator = coordinator;
        this.controller = controller;
        this.owner = owner;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        if (options.operation() == null) {
            throw new IllegalArgumentException("controller requires --operation");
        }
        final Object result =
                switch (options.operation()) {
                    case tick -> {
                        if (!options.execute()) {
                            throw new IllegalArgumentException(
                                    "controller tick requires --execute true; it can dispatch authorized paid work");
                        }
                        yield controller.tick();
                    }
                    case run ->
                        coordinator.runNow(
                                owner.id(),
                                required(options.requestId(), "request-id"),
                                required(options.id(), "id"),
                                required(options.revision(), "revision"),
                                inputs());
                    case automation ->
                        coordinator.runAutomationNow(
                                owner.id(),
                                required(options.requestId(), "request-id"),
                                required(options.id(), "id"),
                                required(options.revision(), "revision"));
                    case cancel, resume -> {
                        if (options.generation() < 0) {
                            throw new IllegalArgumentException("control requires nonnegative --generation");
                        }
                        final var request = required(options.requestId(), "request-id");
                        final var id = required(options.id(), "id");
                        yield options.operation() == Operation.cancel
                                ? coordinator.cancel(owner.id(), request, id, options.generation())
                                : coordinator.resume(owner.id(), request, id, options.generation());
                    }
                    default -> throw new IllegalArgumentException("Unknown controller operation");
                };
        stdout.stream().println(mapper.toString(result));
    }

    private Map<String, TaskDefinition.Value> inputs() {
        if (options.inputs() == null) {
            return Map.of();
        }
        final var parsed = mapper.fromString(Inputs.class, options.inputs());
        if (parsed == null || parsed.values() == null) {
            throw new IllegalArgumentException("inputs requires a values object");
        }
        return Map.copyOf(parsed.values());
    }

    private String required(final String value, final String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("controller requires --" + name);
        }
        return value;
    }

    @io.yupiik.fusion.framework.build.api.json.JsonModel
    public record Inputs(Map<String, TaskDefinition.Value> values) {}

    @io.yupiik.fusion.framework.build.api.json.JsonModel
    public enum Operation {
        run,
        automation,
        cancel,
        resume,
        tick
    }

    @RootConfiguration("bestie.controller")
    public record Conf(
            @Property(documentation = "One of run, automation, cancel, resume or tick.")
            Operation operation,

            @Property(documentation = "Task, automation or run identity, depending on operation.")
            String id,

            @Property(documentation = "Expected task/automation revision; never replaced with the latest revision.")
            String revision,

            @Property(documentation = "Stable caller request identity for idempotent replay.")
            String requestId,

            @Property(defaultValue = "-1", documentation = "Expected run generation for cancel/resume.")
            long generation,

            @Property(documentation = "Typed JSON input envelope containing a values object.")
            String inputs,

            @Property(
                    defaultValue = "false",
                    documentation = "Explicitly permit a tick to execute already authorized work.")
            boolean execute) {}
}
