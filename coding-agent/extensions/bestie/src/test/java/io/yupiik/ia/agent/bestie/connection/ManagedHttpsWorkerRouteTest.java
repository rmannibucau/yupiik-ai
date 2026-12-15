/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedHttpsWorkerRouteTest {
    @Test
    void authenticatedWorkerCanDispatchOnlyOnePinnedStatusCheck(@TempDir final Path temporary) throws Exception {
        final var root = temporary.toRealPath();
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        final var clock = Clock.systemUTC();
        final var discard = TestBestieEmitter.DISCARD;
        try (final var peer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                final var support = new ArtifactTestSupport(root);
                final var workers = WorkerLauncher.create(
                        root.resolve("control"),
                        support.mapper(),
                        List.of(
                                Path.of(System.getProperty("java.home"), "bin", "java")
                                        .toString(),
                                "-cp",
                                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                                Child.class.getName(),
                                root.toString()),
                        discard)) {
            final var mapper = support.mapper();
            final var journal = support.journal();
            final var path = root.resolve(ManagedHttpsPolicy.FILE);
            final var task = mapper.fromString(TaskDefinition.class, """
                    {"name":"Audit","agent":"auditor","project":"project","prompt":"Check status",
                    "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                    "restrictions":{"tools":["managed_https_status"]}}
                    """);
            final var catalog = new CoordinatorModels.Catalog(
                    "v1", Map.of("audit", new CoordinatorModels.Task("v1", task)), Map.of());
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog definitions,
                        final String taskId,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("model"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            Map.of(),
                            List.of());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {}
            };
            try (final var coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    clock,
                    () -> catalog,
                    authority,
                    workers,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    10,
                    null,
                    discard)) {
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> coordinator.runNow("owner", "disabled", "audit", "v1", Map.of()));
                Files.writeString(
                        path,
                        ManagedHttpsInvocation.CONTRACT + "\nowner-1\naudit\nv1\nmonitor health " + "https://127.0.0.1:"
                                + peer.getLocalPort() + "/status 4000 128\n");
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
                coordinator.runNow("owner", "admitted", "audit", "v1", Map.of());
                coordinator.tick();
                peer.setSoTimeout(12000);
                try (final var connection = peer.accept()) {
                    assertEquals(peer.getInetAddress(), connection.getInetAddress());
                    assertEquals(
                            1,
                            journal.readEntries(ManagedHttpsEvidence.RUN_PENDING)
                                    .size());
                    // Stall TLS with a synthetic TCP peer. No real trust material is configured.
                    final var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                    final var result = root.resolve("classified");
                    while ((!Files.exists(result) || Files.size(result) == 0) && System.nanoTime() < end) {
                        Thread.sleep(25);
                    }
                    assertEquals("managed-https-TIMED_OUT;duplicate-refused", Files.readString(result));
                }
                assertEquals(
                        1, journal.readEntries(ManagedHttpsEvidence.RUN_PENDING).size());
                assertEquals(
                        1, journal.readEntries(ManagedHttpsEvidence.OBSERVED).size());
            }
        }
    }

    public static final class Child {
        public static void main(final String[] args) throws Exception {
            try (final var mapper = FixtureJsonMappers.forRecords(
                            WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                    final var input = new DataInputStream(System.in);
                    final var control = new WorkerControl(
                            mapper,
                            WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input),
                            Clock.systemUTC())) {
                control.register();
                control.reserveTool();
                final var result = control.managedHttpsStatus("monitor", "health");
                control.reserveTool();
                try {
                    control.managedHttpsStatus("monitor", "health");
                    throw new AssertionError("Managed HTTPS slot was reused");
                } catch (final IllegalStateException refused) {
                    Files.writeString(Path.of(args[0]).resolve("classified"), result + ";duplicate-refused");
                }
            }
        }
    }
}
