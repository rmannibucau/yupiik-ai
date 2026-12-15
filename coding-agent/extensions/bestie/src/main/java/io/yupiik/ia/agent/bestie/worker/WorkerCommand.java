/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;

/** Internal entry point through the existing Fusion CLI Launcher; deliberately no main method. */
@DefaultScoped
@Command(
        name = {"bestie", "worker"},
        description = "Internal authenticated Bestie worker; not a task submission interface.")
public class WorkerCommand implements Runnable {
    private final JsonMapper mapper;
    private final RuntimeContainer container;

    public WorkerCommand(final Conf conf, final JsonMapper mapper, final RuntimeContainer container) {
        this.mapper = mapper;
        this.container = container;
    }

    @Override
    public void run() {
        final WorkerProtocol.Launch packet;
        try (final var input = new DataInputStream(System.in)) {
            packet = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
        } catch (final IOException failure) {
            throw new UncheckedIOException("Private launch packet required", failure);
        }
        try (final var control = new WorkerControl(mapper, packet, Clock.systemUTC())) {
            final var admission = control.register();
            if (admission.spec() == null) {
                throw new IllegalStateException("Admitted immutable specification required");
            }
            // Lazy lookup is intentional: unauthenticated invocations cannot even construct a runtime.
            final WorkerProtocol.Completion completion;
            try (final var bridge = container.lookup(WorkerObservationBridge.class);
                    final var observations = bridge.instance().attach(packet)) {
                try (final var runtime = container.lookup(WorkerRuntime.class)) {
                    completion = runtime.instance().execute(admission.spec(), admission.checkpoints(), control);
                }
            }
            control.complete(completion);
        }
    }

    @RootConfiguration("bestie.worker")
    public record Conf() {}
}
