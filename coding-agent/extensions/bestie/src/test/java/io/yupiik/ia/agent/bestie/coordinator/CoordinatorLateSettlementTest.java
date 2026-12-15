/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.LateSettlementProcess;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorLateSettlementTest {
    @TempDir
    Path root;

    @Test
    void deadlineReceiptAfterDeniedRequest() throws Exception {
        exercise("deadline");
    }

    @Test
    void cancellationReceiptAfterDeniedRequestKeepsReconciliationDebt() throws Exception {
        exercise("cancel");
    }

    @Test
    void revocationReceiptAfterDeniedRequest() throws Exception {
        exercise("revoke");
    }

    @Test
    void homeDrainReceiptAfterDeniedRequest() throws Exception {
        exercise("drain");
    }

    @Test
    void localLeaseExpiryDoesNotCloseAuthenticatedReceiptPath() throws Exception {
        exercise("local-expiry");
    }

    @Test
    void exhaustedRequestCountStillAllowsReceiptButNotNewWork() throws Exception {
        exercise("exhausted");
    }

    @Test
    void forgedCredentialCannotRefund() throws Exception {
        exercise("raw-credential");
    }

    @Test
    void otherAttemptCannotTransferReceipt() throws Exception {
        exercise("raw-attempt");
    }

    @Test
    void staleGenerationCannotRefund() throws Exception {
        exercise("raw-generation");
    }

    @Test
    void staleRevisionCannotRefund() throws Exception {
        exercise("raw-revision");
    }

    @Test
    void sequenceReplayCannotRefund() throws Exception {
        exercise("raw-sequence");
    }

    @Test
    void otherProcessCannotRefund() throws Exception {
        exercise("raw-process");
    }

    @Test
    void unknownOperationCannotInventSettlement() throws Exception {
        exercise("raw-unknown");
    }

    @Test
    void usageOutsideReservedBoundsRetainsFullDebt() throws Exception {
        exercise("raw-overbound");
    }

    @Test
    void negativeUsageRetainsFullDebt() throws Exception {
        exercise("raw-negative");
    }

    @Test
    void completionPayloadCannotRideSettlement() throws Exception {
        exercise("raw-payload");
    }

    @Test
    void deniedChannelCannotResumeWorkEvenIfAuthorityBecomesValidAgain() throws Exception {
        exercise("raw-resume-work");
    }

    @SuppressWarnings("try")
    private void exercise(final String mode) throws Exception {
        // A short socket path avoids UNIX-domain platform limits under JUnit's temporary directory.
        final var home = Files.createTempDirectory(Path.of("/tmp/yca-work"), "late-");
        final var barrierPath = home.resolve("barrier.sock");
        final var now = Instant.parse("2026-11-28T12:00:00Z");
        try (final var support = new ArtifactTestSupport(home);
                final var barrier = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            support.clock().set(now.toEpochMilli());
            barrier.bind(UnixDomainSocketAddress.of(barrierPath));
            final var accepted = executor.submit(barrier::accept);
            final var denied = new AtomicBoolean();
            final var task = support.mapper().fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"auditor","project":"project","prompt":"task",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                           "maxRequests":1,"maxInputTokens":100,"maxOutputTokens":20,"maxToolCalls":1,
                           "maxResultBytes":65536,"maxArtifactBytes":65536}}
                """);
            final var catalog = new CoordinatorModels.Catalog(
                    "config-v1", Map.of("audit", new CoordinatorModels.Task("task-v1", task)), Map.of());
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog current,
                        final String id,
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
                            List.of("workspace:project"));
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    if (denied.get()) {
                        throw new SecurityException("Fixture revoked");
                    }
                }
            };
            final var command = List.of(
                    Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-XX:TieredStopAtLevel=1",
                    "-cp",
                    System.getProperty("java.class.path"),
                    LateSettlementProcess.class.getName(),
                    home.toString(),
                    barrierPath.toString(),
                    now.toString(),
                    mode);
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("America/New_York", 1, 100, 20));
            try (final var workers = WorkerLauncher.create(
                            home.resolve("control"), support.mapper(), command, TestBestieEmitter.DISCARD);
                    final var coordinator = new BestieCoordinator(
                            support.journal(),
                            support.mapper(),
                            support.clock(),
                            () -> catalog,
                            authority,
                            workers,
                            new ResultSanitizer(
                                    new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                            1,
                            16,
                            null,
                            TestBestieEmitter.DISCARD)) {
                final var run = coordinator.runNow("owner", "run", "audit", "task-v1", Map.of());
                coordinator.tick();
                try (final var peer = accepted.get(10, TimeUnit.SECONDS);
                        final var input = new DataInputStream(Channels.newInputStream(peer));
                        final var output = new DataOutputStream(Channels.newOutputStream(peer))) {
                    final var ready = executor.submit(() -> input.readUTF());
                    assertFalse(ready.get(10, TimeUnit.SECONDS).isBlank());
                    final var original = coordinator.task(run.id());
                    assertEquals(RunStatus.RUNNING, original.status());
                    switch (mode) {
                        case "deadline", "local-expiry" ->
                            support.clock().set(now.plusSeconds(3600).toEpochMilli());
                        case "cancel" -> coordinator.cancel("owner", "cancel", run.id(), original.generation());
                        case "revoke" -> denied.set(true);
                        case "drain" -> {
                            try (final var exclusion = coordinator.serviceGate().exclusive()) {
                                coordinator.serviceGate().publish("drain", true, "drain-request", false);
                            }
                        }
                        case "exhausted" -> {
                            /* The sole provider request slot is already consumed. */
                        }
                        default -> {
                            assertTrue(mode.startsWith("raw-"));
                            denied.set(true);
                        }
                    }
                    final var fenced = coordinator.task(run.id());
                    output.writeUTF(mode);
                    output.flush();
                    if (mode.equals("raw-resume-work")) {
                        assertEquals(
                                "dispatch-denied",
                                executor.submit(() -> input.readUTF()).get(10, TimeUnit.SECONDS));
                        denied.set(false);
                        output.writeUTF("authority-valid-again");
                        output.flush();
                    }
                    final var done = executor.submit(() -> input.readUTF());
                    final var forged = mode.startsWith("raw-");
                    assertEquals(
                            forged ? "denied-with-full-debt" : "settled-without-authority",
                            done.get(10, TimeUnit.SECONDS));
                    final var state = ledger.state(run.id());
                    assertEquals(1, state.requests().size());
                    assertEquals(
                            forged
                                    ? new RunBudgetLedger.Reservation(100, 20, false)
                                    : new RunBudgetLedger.Reservation(10, 5, true),
                            state.requests().values().iterator().next());
                    assertEquals(0, state.toolCalls());
                    assertEquals(
                            fenced,
                            coordinator.task(run.id()),
                            "Receipt must not mutate run, lease, claims or effects");
                    assertTrue(fenced.claimsHeld());
                    if (mode.equals("cancel")) {
                        assertEquals(RunStatus.RECONCILIATION_REQUIRED, fenced.status());
                        assertTrue(fenced.cancelRequested());
                    }
                    assertFalse(coordinator.serviceWorkersKnownEmpty(), "Accounting is not backend closure evidence");
                }
                workers.onExit().get(10, TimeUnit.SECONDS);
            }
        } finally {
            try (final var files = Files.walk(home)) {
                for (final var file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }
}
