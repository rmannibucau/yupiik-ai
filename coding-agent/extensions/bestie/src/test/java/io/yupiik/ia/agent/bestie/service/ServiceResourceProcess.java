/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Pipe barriers and an actual independently owned OS resource, with no provider or service manager. */
public final class ServiceResourceProcess {
    @SuppressWarnings("try") // The verifier explicitly retires resources before the owning scope exits.
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        try (final var input = new BufferedReader(new InputStreamReader(System.in))) {
            if ("resource".equals(args[1])) {
                try (final var channel = FileChannel.open(
                                home.resolve("resource.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        final var lock = channel.lock()) {
                    if (!lock.isValid()) {
                        throw new IllegalStateException("Resource ownership missing");
                    }
                    System.out.println("resource-ready");
                    if (input.readLine() == null) {
                        // Owner death is deliberately not resource termination.
                        new CountDownLatch(1).await();
                    }
                }
                System.out.println("resource-closed");
                return;
            }
            // Ownership uses scalar maps only: retain the mapper's built-ins, not application codecs.
            try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
                final var journal = new BestieJournal(home.resolve("state/journal"));
                final var ownership = new BestieForegroundOwnership(home, journal, mapper);
                try (final var owner = ownership.attach("resource-session");
                        final var resource = new Resource(home, "pending".equals(args[1]));
                        final var resources = new TurnToolResources()) {
                    resources.own(resource);
                    final var verifier = new BestieForegroundOwnership.TerminationVerifier() {
                        @Override
                        public void retire(final String session, final long generation) {
                            resources.close();
                        }

                        @Override
                        public boolean allResourcesTerminated(final String session, final long generation) {
                            return generation == owner.generation() && resources.drained();
                        }
                    };
                    owner.onDrain(() -> owner.closeVerified(verifier));
                    System.out.println("ready");
                    input.readLine();
                    resource.stop();
                    if ("pending".equals(args[1])) {
                        ownership.reconcile("resource-session", owner.generation(), verifier);
                    } else {
                        owner.closeVerified(verifier);
                    }
                }
            }
        }
    }

    private static final class Resource implements TurnToolResources.Resource {
        private final Process process;
        private final BufferedReader output;
        private final boolean pending;
        private boolean receipt;

        private Resource(final Path home, final boolean pending) throws Exception {
            this.pending = pending;
            process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java").toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-cp",
                            System.getProperty("java.class.path"),
                            ServiceResourceProcess.class.getName(),
                            home.toString(),
                            "resource")
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            output = new BufferedReader(new InputStreamReader(process.getInputStream()));
            if (!"resource-ready".equals(output.readLine())) {
                throw new IllegalStateException("Resource did not acquire its lock");
            }
            Files.writeString(home.resolve("resource.pid"), Long.toString(process.pid()));
        }

        private void stop() {
            if (receipt) {
                return;
            }
            try {
                process.getOutputStream().write('\n');
                process.getOutputStream().flush();
                receipt = "resource-closed".equals(output.readLine())
                        && process.waitFor(5, TimeUnit.SECONDS)
                        && process.exitValue() == 0;
                output.close();
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }

        @Override
        public boolean terminated() {
            // Explicit resource release acknowledgement AND direct process exit, never onExit alone.
            return receipt && !process.isAlive();
        }

        @Override
        public void close() {
            if (!pending) {
                stop();
            }
        }
    }
}
