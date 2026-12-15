/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.io.DataInputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/** Local protocol fixture: no model, provider, sandbox daemon or external service. */
public final class CompletionRecoveryWorkerProcess {
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        final var mode = args[1];
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var input = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            try (final var control = new WorkerControl(mapper, launch, Clock.systemUTC())) {
                control.register();
                final var reservation = control.reserveRequest(20, 10);
                final var independent = mode.startsWith("independent-");
                if (!mode.equals("independent-unsettled")) {
                    control.settleRequest(reservation, 12, 4);
                }
                if (!mode.endsWith("missing-cleanup")) {
                    final var scope = new ClosedScope(home, !independent && !mode.equals("uncertain-effects"));
                    scope.close();
                    control.resourcesClosed(scope);
                }
                if (mode.equals("read-failure")) {
                    return;
                }
                control.complete(new WorkerProtocol.Completion(
                        new TaskOutcome(
                                mode.equals("waiting") ? TaskOutcome.Status.WAITING : TaskOutcome.Status.COMPLETED,
                                "Durably accepted",
                                List.of(),
                                List.of(),
                                independent ? null : "checkpoint",
                                mode.equals("waiting") ? "Wait for next evaluation" : null,
                                mode.equals("waiting")
                                        ? Clock.systemUTC()
                                                .instant()
                                                .plusSeconds(120)
                                                .toString()
                                        : null),
                        independent ? Map.of() : Map.of("checkpoint", "Resume from accepted checkpoint"),
                        true,
                        !independent));
            }
        }
        if (mode.endsWith("nonzero")) {
            System.exit(7);
        }
    }

    private static final class ClosedScope implements AgentWorkerRuntime.Scope {
        private final FileChannel resource;
        private final boolean effects;

        private ClosedScope(final Path home, final boolean effects) throws Exception {
            this.resource =
                    FileChannel.open(home.resolve("scope"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            this.effects = effects;
        }

        @Override
        public SessionRuntime runtime() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String sessionId() {
            return "completion-recovery-scope";
        }

        @Override
        public String prompt(final Map<String, String> previous) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, String> checkpoints() {
            return Map.of();
        }

        @Override
        public void cancel() {}

        @Override
        public boolean terminationQualified() {
            return !resource.isOpen();
        }

        @Override
        public boolean effectsResolved() {
            return effects;
        }

        @Override
        public void close() {
            try {
                resource.close();
            } catch (final java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
    }
}
