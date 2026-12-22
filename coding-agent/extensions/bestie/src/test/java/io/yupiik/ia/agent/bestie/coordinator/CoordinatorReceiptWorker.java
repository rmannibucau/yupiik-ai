/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/** Supplies trusted post-transport inputs to the coordinator. It does not prove peer authentication or OS exit. */
public class CoordinatorReceiptWorker extends WorkerLauncher {
    private final Path home;
    private final String boot = UUID.randomUUID().toString();
    private final List<Attempt> attempts = new ArrayList<>();
    private Function<WorkerProtocol.Request, WorkerProtocol.Reply> handler;
    private boolean serving;

    protected CoordinatorReceiptWorker(final Path home) {
        super(null, null, null, null);
        this.home = home;
    }

    @Override
    public Path home() {
        return home;
    }

    @Override
    public String boot() {
        return boot;
    }

    @Override
    public void start(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> callback,
            final Consumer<String> disconnected) {
        handler = callback;
        serving = true;
    }

    @Override
    public Attempt launch(
            final String runId,
            final String attempt,
            final long generation,
            final long revision,
            final ServiceAdmissionGate gate,
            final WorkerControlConfiguration control,
            final String definitionRevision) {
        final var launched = new Attempt(runId, attempt, generation, gate.workerHandoff(attempt, generation));
        attempts.add(launched);
        return launched;
    }

    List<Attempt> attempts() {
        return List.copyOf(attempts);
    }

    @Override
    public void reconcileClosures() {
        // Test inputs explicitly supply closure receipts; cancellation cannot invent one.
    }

    @Override
    public void cancel(final String attempt) {
        // No OS work to interrupt.
    }

    @Override
    public CompletableFuture<Void> onExit() {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void verifyOwnership() throws IOException {
        if (!serving) {
            throw new IOException("Fixture controller is not serving");
        }
    }

    @Override
    public void close() {
        // Keep the post-transport callback so tests can exercise coordinator rejection after close.
        serving = false;
    }

    public final class Attempt extends Process {
        private final String runId;
        private final String id;
        private final long generation;
        private final ServiceAdmissionGate.WorkerHandoff handoff;
        private Integer exit;
        private long sequence;

        private Attempt(
                final String runId,
                final String id,
                final long generation,
                final ServiceAdmissionGate.WorkerHandoff handoff) {
            this.runId = runId;
            this.id = id;
            this.generation = generation;
            this.handoff = handoff;
        }

        String runId() {
            return runId;
        }

        public WorkerProtocol.Reply send(
                final WorkerProtocol.Operation operation,
                final long revision,
                final WorkerProtocol.Completion completion,
                final WorkerReportProtocol.Submission report) {
            return send(operation, revision, generation, null, 0, 0, completion, report);
        }

        public WorkerProtocol.Reply account(
                final WorkerProtocol.Operation operation,
                final long revision,
                final boolean wrongGeneration,
                final String reservation,
                final long inputTokens,
                final long outputTokens) {
            return send(
                    operation,
                    revision,
                    wrongGeneration ? generation + 1 : generation,
                    reservation,
                    inputTokens,
                    outputTokens,
                    null,
                    null);
        }

        private WorkerProtocol.Reply send(
                final WorkerProtocol.Operation operation,
                final long revision,
                final long requestGeneration,
                final String reservation,
                final long inputTokens,
                final long outputTokens,
                final WorkerProtocol.Completion completion,
                final WorkerReportProtocol.Submission report) {
            return handler.apply(new WorkerProtocol.Request(
                    WorkerProtocol.VERSION,
                    "fixture",
                    boot,
                    runId,
                    id,
                    requestGeneration,
                    revision,
                    ++sequence,
                    "request-" + sequence,
                    operation,
                    1,
                    "fixture-process",
                    reservation,
                    inputTokens,
                    outputTokens,
                    completion,
                    report));
        }

        public void qualifiedExit(final int code, final boolean effectsResolved) {
            handoff.closeVerified(() -> "v2/" + "a".repeat(64) + "/" + code + "/fixture/"
                    + (effectsResolved ? "effects-resolved" : "effects-unknown"));
            exit = code;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            return exitValue();
        }

        @Override
        public int exitValue() {
            if (exit == null) {
                throw new IllegalThreadStateException("No explicit exit supplied");
            }
            return exit;
        }

        @Override
        public void destroy() {
            // No OS process.
        }
    }
}
