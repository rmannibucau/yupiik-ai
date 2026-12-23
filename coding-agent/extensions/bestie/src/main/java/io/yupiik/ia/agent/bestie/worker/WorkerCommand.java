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
        } catch (final IOException | RuntimeException failure) {
            // CLI launchers can print uncaught exceptions, even outside the controller's discarded stderr.
            throw new IllegalStateException("worker-launch-packet-rejected");
        }
        try (final var control = new WorkerControl(mapper, packet, Clock.systemUTC())) {
            final var admission = control.register();
            // Everything before invocation is control/observation setup. Once the trusted runtime
            // is entered, only it can attest that its task resources were never opened or drained.
            boolean invoked = false;
            try {
                if (admission.spec() == null) {
                    throw new IllegalStateException("Admitted immutable specification required");
                }
                final WorkerProtocol.Completion completion;
                try (final var bridge = container.lookup(WorkerObservationBridge.class);
                        final var observations = bridge.instance().attach(packet)) {
                    final var observer = bridge.instance();
                    control.observeWith(observer);
                    try (final var runtime = container.lookup(WorkerRuntime.class)) {
                        final var worker = runtime.instance();
                        invoked = true;
                        completion = worker.execute(admission.spec(), admission.checkpoints(), control);
                    } catch (final RuntimeException failure) {
                        observer.executionFailed(failure);
                        throw failure;
                    }
                    try {
                        control.complete(completion);
                    } catch (final RuntimeException failure) {
                        observer.completionFailed(failure);
                        throw failure;
                    }
                }
            } catch (final RuntimeException failure) {
                if (!invoked) {
                    control.startupFailedBeforeTask(failure);
                }
                throw failure;
            }
        } catch (final RuntimeException failure) {
            // Never attach decode, transport, configuration, task, or provider exceptions to CLI output.
            throw new IllegalStateException("worker-execution-failed");
        }
    }

    @RootConfiguration("bestie.worker")
    public record Conf() {}
}
