/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.cli.internal.CliCommand;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.ui.BestieCoordinatorPages;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.tools.custom.CustomToolExecutor;
import io.yupiik.maven.knowledge.process.ProcessService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.ParameterizedType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorCustomToolsTest {
    private static final long CONTROL_LEASE_MILLIS = 5_000;

    @TempDir
    Path directory;

    @Test
    void chargedReservationDurableReplayRevisionRevocationAndToolIsolationFailClosed() throws Exception {
        run(directory.resolve("normal"), "normal");
    }

    @Test
    void realCustomTransportRejectsCredentialGenerationSequenceAndProcessForgery() throws Exception {
        for (final var mode : List.of("credential", "generation", "replay", "pid")) {
            run(directory.resolve(mode), mode);
        }
    }

    @Test
    void workerCannotSpoofResolvedEffectsForFailedConsumedInvocations() throws Exception {
        run(directory.resolve("effects-missing"), "effects-missing");
    }

    @Test
    void completionRequiresEveryExactDurableReceiptIncludingAfterCheckpointRecovery() throws Exception {
        // Synthetic trusted receipts isolate the coordinator join from executable/protocol parsing.
        // The real executable-to-receipt path is exercised separately below.
        for (final var mode : List.of(
                "effects-accepted",
                "effects-later-only",
                "effects-malformed-acceptance",
                "effects-foreign-binding",
                "effects-purged-acceptance",
                "effects-purged-consumed")) {
            run(directory.resolve(mode), mode);
        }
    }

    @Test
    void interruptedInvocationsRespectPinnedRecoveryPolicyAndLaunchEvidence() throws Exception {
        for (final var mode : List.of(
                "effects-interrupted-unlaunched",
                "effects-interrupted-public-read",
                "effects-interrupted-auth-read",
                "effects-interrupted-manual",
                "effects-interrupted-launched",
                "effects-interrupted-strict-launched",
                "effects-interrupted-purged-launch")) {
            run(directory.resolve(mode), mode);
        }
    }

    @Test
    void recoveryCliInspectsClaimHoldersAndRequiresExplicitConsentForTheExactAttempt() throws Exception {
        run(directory.resolve("effects-interrupted-legacy"), "effects-interrupted-legacy");
    }

    @Test
    void successfulSynchronousCompletionIsDurableBeforeAcknowledgmentAndAllowsCompletion() throws Exception {
        run(directory.resolve("effects-executable"), "effects-executable");
    }

    @Test
    void businessFailureNeverAcceptsItsOwnOrPreviousInvocation() throws Exception {
        run(directory.resolve("effects-business-failure"), "effects-business-failure");
        run(directory.resolve("effects-failed-previous"), "effects-failed-previous");
    }

    @Test
    void snapLauncherFailureGetsNoReceiptAndLaterSuccessCannotClearItsDebt() throws Exception {
        run(directory.resolve("effects-snap-failure"), "effects-snap-failure");
    }

    @Test
    void longCustomCallRenewsLeasesAndAcceptsOnlyOnceBeforeFinalReply() throws Exception {
        run(directory.resolve("long-success"), "long-success");
    }

    @Test
    void configuredCoreDeadlineRemainsAuthoritativeDuringAsyncPolling() throws Exception {
        run(directory.resolve("long-timeout"), "long-timeout");
    }

    @Test
    void cancellationDoesNotWaitForCustomExecutionOrAcceptItsLateSuccess() throws Exception {
        final var warnings = new LinkedBlockingQueue<LogRecord>();
        final var logger = Logger.getLogger(BestieCoordinator.class.getName());
        final var capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                if (record.getMessage().startsWith("CUSTOM_TOOL_FAILED ")) {
                    warnings.add(record);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try {
            for (final var tool : List.of("mail", "second_mail")) {
                run(directory.resolve(tool), "mail".equals(tool) ? "long-cancel" : "long-cancel-unpolled", tool);
                final var warning = warnings.poll(5, TimeUnit.SECONDS);
                assertNotNull(warning);
                final var message = warning.getMessage();
                assertTrue(
                        message.matches("CUSTOM_TOOL_FAILED run=[0-9a-f]{64} generation=1 invocation=[0-9a-f]{64}"
                                + " tool=" + tool + " toolRevision=[0-9a-f]{64} phase=[a-z-]+ code=CANCELLED;.*"),
                        message);
                assertNull(warning.getThrown());
                assertFalse(message.contains("private-invocation-id"));
                assertTrue(warnings.isEmpty());
            }
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test
    void remainingInvocationAndTaskLifetimeFenceLateCustomSuccess() throws Exception {
        run(directory.resolve("long-deadline"), "long-deadline");
        run(directory.resolve("long-expiry"), "long-expiry");
    }

    private void run(final Path root, final String mode) throws Exception {
        run(root, mode, "mail");
    }

    private void run(final Path root, final String mode, final String tool) throws Exception {
        final var longCall = mode.startsWith("long-");
        final var unpolled = "long-cancel-unpolled".equals(mode);
        final var fenced = unpolled
                || Set.of("long-cancel", "long-deadline", "long-expiry").contains(mode);
        final var executable = Set.of(
                        "effects-executable",
                        "effects-business-failure",
                        "effects-failed-previous",
                        "effects-snap-failure")
                .contains(mode);
        Files.createDirectories(
                root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var support = new ArtifactTestSupport(root)) {
            final var mapper = support.mapper();
            final var calls = new AtomicInteger();
            final var coreClock = new AtomicLong();
            final var clockOffset = new AtomicLong();
            final var controllerClock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return Clock.offset(Clock.system(zone), Duration.ofSeconds(clockOffset.get()));
                }

                @Override
                public Instant instant() {
                    return Instant.now().plusSeconds(clockOffset.get());
                }
            };
            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var finished = new CountDownLatch(1);
            final var events = new TestBestieEmitter();
            final var raw = new HashMap<>(Map.<String, Object>of(
                    "tools",
                            Map.of(
                                    "custom",
                                    List.of(Map.of(
                                            "name",
                                            "mail",
                                            "description",
                                            "Mail reader",
                                            "jsonSchema",
                                            "{\"type\":\"object\"}",
                                            "binary",
                                            "/private/not-launched",
                                            "enabled",
                                            true,
                                            "timeoutSeconds",
                                            60,
                                            "maxInputBytes",
                                            1024,
                                            "maxOutputBytes",
                                            1024))),
                    "sandbox", Map.of("enabled", true, "trustedIntegrations", List.of("custom:mail"))));
            if (executable || longCall) {
                raw.put(
                        "sandbox",
                        Map.of(
                                "enabled",
                                true,
                                "trustedIntegrations",
                                List.of("custom:" + tool),
                                "helper",
                                Map.of("executable", "/private/not-used"),
                                "macOs",
                                Map.of("experimental", false),
                                "environment",
                                Map.of("inherit", List.of(), "set", Map.of()),
                                "unix",
                                Map.of("socketBridges", List.of()),
                                "network",
                                Map.of("allowedDomains", List.of()),
                                "filesystem",
                                Map.of(
                                        "allowRead",
                                        List.of(),
                                        "allowWrite",
                                        List.of(),
                                        "denyRead",
                                        List.of(),
                                        "denyWrite",
                                        List.of())));
                raw.put(
                        "tools",
                        Map.of(
                                "custom",
                                List.of(Map.of(
                                        "name",
                                        tool,
                                        "description",
                                        "Mail reader",
                                        "jsonSchema",
                                        "{\"type\":\"object\"}",
                                        "binary",
                                        "/bin/sh",
                                        "args",
                                        List.of(
                                                "-c",
                                                longCall
                                                        ? "printf ready > \"$2.tool-ready\"; i=0; "
                                                                + "while [ ! -f \"$2.tool-release\" ] && [ \"$i\" -lt 500 ]; do "
                                                                + "sleep 0.02; i=$((i + 1)); done; "
                                                                + "[ -f \"$2.tool-release\" ] || exit 9; "
                                                                + "printf '%s' '{\"success\":true,\"result\":\"Done\"}'"
                                                        : "if [ \"$1\" = effects-snap-failure ] && [ ! -f \"$2\" ]; then "
                                                                + "touch \"$2\"; printf '%s\\n' 'cannot set privileged capabilities: Operation not permitted' 'private-stderr' >&2; exit 27; fi; "
                                                                + "if [ \"$1\" = effects-business-failure ] || { [ \"$1\" = effects-failed-previous ] && [ ! -f \"$2\" ]; }; then "
                                                                + "touch \"$2\"; printf '%s' '{\"success\":false,\"error\":\"Mailbox access denied\",\"result\":\"Business failure\",\"data\":{\"value\":42}}'; "
                                                                + "else printf '%s' '{\"success\":true,\"result\":\"Done\",\"data\":{\"value\":42}}'; fi",
                                                "custom-fixture",
                                                mode,
                                                root.resolve("first-call").toString()),
                                        "enabled",
                                        true,
                                        "timeoutSeconds",
                                        longCall ? ("long-timeout".equals(mode) ? 30 : 120) : 60,
                                        "maxInputBytes",
                                        1024,
                                        "maxOutputBytes",
                                        1024,
                                        "outputProtocol",
                                        "simple-json"))));
            }
            if (longCall) {
                final var tools =
                        new HashMap<>(Map.<String, Object>of("custom", ((Map<?, ?>) raw.get("tools")).get("custom")));
                tools.put(
                        "workerControl",
                        Map.of(
                                "heartbeatIntervalMillis", 100,
                                // Allow for scheduling and journal I/O under the parallel CI build.
                                "leaseMillis", CONTROL_LEASE_MILLIS,
                                "exchangeTimeoutMillis", CONTROL_LEASE_MILLIS,
                                "pollIntervalMillis", 20,
                                "authorityCheckIntervalMillis", 20));
                raw.put("tools", tools);
            }
            if (mode.endsWith("-read")) {
                raw.put(
                        "tools",
                        Map.of(
                                "custom",
                                List.of(Map.of(
                                        "name",
                                        "mail",
                                        "description",
                                        "Product listing",
                                        "jsonSchema",
                                        "{\"type\":\"object\"}",
                                        "binary",
                                        "/bestie/https-read",
                                        "args",
                                        List.of("https://shop.example/products"),
                                        "readonly",
                                        true,
                                        "enabled",
                                        true,
                                        "timeoutSeconds",
                                        10,
                                        "maxInputBytes",
                                        1024,
                                        "maxOutputBytes",
                                        1024))));
            }
            final var runtime = mapper.fromString(CodingAgentConfiguration.class, mapper.toString(raw));
            final var settings = mapper.fromString(BestieConfiguration.class, "{\"customTools\":{\"enabled\":true}}");
            final var resolved = new BestieConfigurationService.Resolved(raw, Map.of(), null, null, settings);
            final var custom = new BestieCustomTools(
                    () -> resolved,
                    runtime,
                    new CustomToolCatalog(
                            runtime,
                            mapper,
                            longCall
                                    ? new CustomToolExecutor(mapper, new ProcessService()) {
                                        @Override
                                        protected long nanoTime() {
                                            return coreClock.get();
                                        }

                                        @Override
                                        public ToolResult execute(
                                                final CustomToolConfiguration config,
                                                final Map<String, Object> arguments,
                                                final ToolContext context) {
                                            calls.incrementAndGet();
                                            entered.countDown();
                                            try {
                                                if (!fenced) {
                                                    return super.execute(config, arguments, context);
                                                }
                                                // Deliberately uncooperative integration: revocation must fence even
                                                // a successful result returned after interruption/cancellation.
                                                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                                while (release.getCount() != 0) {
                                                    try {
                                                        if (!release.await(
                                                                Math.max(1, deadline - System.nanoTime()),
                                                                TimeUnit.NANOSECONDS)) {
                                                            throw new AssertionError(
                                                                    "Blocked custom fixture timed out");
                                                        }
                                                    } catch (final InterruptedException ignored) {
                                                        // Keep work blocked until the parent explicitly releases it.
                                                    }
                                                }
                                                return new ToolResult(ToolResult.Status.OK, "Done", List.of(), true);
                                            } finally {
                                                finished.countDown();
                                            }
                                        }
                                    }
                                    : executable
                                            ? new CustomToolExecutor(mapper, new ProcessService())
                                            : new CustomToolExecutor(mapper, null) {
                                                @Override
                                                public ToolResult execute(
                                                        final CustomToolConfiguration config,
                                                        final Map<String, Object> arguments,
                                                        final ToolContext context) {
                                                    calls.incrementAndGet();
                                                    throw new AssertionError(
                                                            "Rejected controller invocation reached executable");
                                                }
                                            }),
                    mapper);
            final var task = mapper.fromString(TaskDefinition.class, """
                    {"name":"Audit","agent":"auditor","project":"project","prompt":"Audit mail",
                     "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                     %s"restrictions":{"tools":["%s"]},
                     "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                               "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":3,
                               "maxResultBytes":65536,"maxArtifactBytes":100000}}
                    """.formatted(
                            // The later-only case checks claim retention even after verified exit.
                            mode.contains("-strict-")
                                            || mode.equals("effects-interrupted-legacy")
                                            || mode.equals("effects-later-only")
                                    ? "\"recovery\":{\"onUnconfirmedEffects\":\"require-reconciliation\"},"
                                    : "",
                            tool));
            final var catalog = new CoordinatorModels.Catalog(
                    "v1",
                    Map.of(
                            "audit",
                            new CoordinatorModels.Task("v1", task),
                            "independent",
                            new CoordinatorModels.Task("v1", task)),
                    Map.of());
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog definitions,
                        final String taskId,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    final var pins = new HashMap<String, String>();
                    if (mode.endsWith("-read")) {
                        pins.put(
                                "bestie.controller-custom-command.v1",
                                mapper.toString(Map.of(
                                        "operation",
                                        "https-read",
                                        "readUrl",
                                        "https://shop.example/products",
                                        "grants",
                                        mode.endsWith("public-read")
                                                ? List.of()
                                                : List.of(Map.of(
                                                        "reference",
                                                        "removed",
                                                        "revision",
                                                        "old",
                                                        "environment",
                                                        "READER_TOKEN",
                                                        "fingerprint",
                                                        "0".repeat(64))))));
                    }
                    pins.put(BestieCustomTools.PIN, mapper.toString(custom.select(definition)));
                    pins.put(
                            WorkerSessionPin.KEY,
                            mapper.toString(Map.of(
                                    "taskDirectory",
                                    root.toString(),
                                    "workspace",
                                    root.toString(),
                                    "sandbox",
                                    runtime.sandbox(),
                                    "filesystem",
                                    List.of(),
                                    "domains",
                                    mode.endsWith("-read") ? List.of("shop.example:443") : List.of(),
                                    "tools",
                                    List.of(tool))));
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
                            pins,
                            List.of());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    if (!mode.endsWith("-read")) {
                        custom.revalidate(spec);
                    }
                }
            };
            final var receiptOnly = mode.startsWith("effects-") && !executable && !mode.equals("effects-missing");
            try (final var workers = receiptOnly
                            ? new CoordinatorReceiptWorker(root) {
                                @Override
                                public void verifyOwnership() {
                                    // Trusted callback fixture without a socket or owner lock.
                                }
                            }
                            : WorkerLauncher.create(
                                    root.resolve("control"),
                                    mapper,
                                    List.of(
                                            Path.of(System.getProperty("java.home"), "bin", "java")
                                                    .toString(),
                                            "-XX:TieredStopAtLevel=1",
                                            "-cp",
                                            System.getProperty(
                                                    "surefire.test.class.path", System.getProperty("java.class.path")),
                                            CustomToolWorkerProcess.class.getName(),
                                            root.toString(),
                                            mode),
                                    TestBestieEmitter.DISCARD);
                    final var coordinator = new BestieCoordinator(
                            support.journal(),
                            mapper,
                            receiptOnly ? Clock.fixed(controllerClock.instant(), ZoneOffset.UTC) : controllerClock,
                            () -> catalog,
                            authority,
                            workers,
                            new ResultSanitizer(
                                    new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                            1,
                            20,
                            null,
                            null,
                            custom,
                            longCall ? events : TestBestieEmitter.DISCARD)) {
                if (workers instanceof CoordinatorReceiptWorker fixture) {
                    checkReceiptJoin(root, mode, support, fixture, coordinator);
                    assertEquals(0, calls.get(), "Reconciliation must never redispatch consumed invocations");
                    return;
                }
                final var run = coordinator.runNow("owner", "once", "audit", "v1", Map.of());
                coordinator.tick();
                if (longCall) {
                    try {
                        assertTrue(entered.await(20, TimeUnit.SECONDS), () -> {
                            final var failure = root.resolve("fixture-failure");
                            try {
                                return Files.exists(failure)
                                        ? "Custom worker failed before executor entry: " + Files.readString(failure)
                                        : "Custom executor never entered for " + mode;
                            } catch (final IOException unavailable) {
                                return "Custom executor never entered for " + mode + "; could not read fixture failure";
                            }
                        });
                        assertEquals(
                                1,
                                support.journal().snapshot().entries().stream()
                                        .filter(entry -> entry.kind().equals("custom-invocation"))
                                        .count(),
                                "The no-replay receipt must be durable before executor entry");
                        if (fenced) {
                            if (unpolled || "long-cancel".equals(mode)) {
                                final var cancelled = CompletableFuture.supplyAsync(() -> coordinator.cancel(
                                        "owner",
                                        "cancel",
                                        run.id(),
                                        coordinator.task(run.id()).generation()));
                                assertTrue(
                                        cancelled.get(2, TimeUnit.SECONDS).cancelRequested(),
                                        "Cancellation must return while execution is still blocked");
                            } else {
                                clockOffset.set("long-deadline".equals(mode) ? 301 : 3601);
                                if (!unpolled) {
                                    awaitFile(root, "ready");
                                }
                            }
                            assertEquals(1, finished.getCount());
                            release.countDown();
                        } else {
                            awaitFile(root, "first-call.tool-ready");
                            coreClock.set(TimeUnit.SECONDS.toNanos(60));
                            if ("long-success".equals(mode)) {
                                final var heartbeatsBefore = events.events().stream()
                                        .filter(BestieObservation.WorkerOwnerObserved.class::isInstance)
                                        .map(BestieObservation.WorkerOwnerObserved.class::cast)
                                        .filter(event -> event.heartbeatAt() != null)
                                        .count();
                                // Intentionally cross the former 3s RPC watchdog and a full unrenewed lease,
                                // but not the configured 120s core deadline.
                                final var until =
                                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONTROL_LEASE_MILLIS + 1_000);
                                final var failure = root.resolve("fixture-failure");
                                while (System.nanoTime() < until) {
                                    if (Files.exists(failure)) {
                                        fail("Worker lost authority during healthy execution: "
                                                + Files.readString(failure));
                                    }
                                    assertEquals(1, finished.getCount(), "Healthy tool ended before release");
                                    assertFalse(Files.exists(root.resolve("ready")), "Final reply arrived early");
                                    Thread.sleep(20);
                                }
                                assertTrue(
                                        events.events().stream()
                                                        .filter(BestieObservation.WorkerOwnerObserved.class::isInstance)
                                                        .map(BestieObservation.WorkerOwnerObserved.class::cast)
                                                        .filter(event -> event.heartbeatAt() != null)
                                                        .count()
                                                >= heartbeatsBefore + 4,
                                        "Real WorkerControl must renew the lease repeatedly during execution");
                                Files.writeString(root.resolve("first-call.tool-release"), "release");
                            }
                        }
                        assertTrue(finished.await(3, TimeUnit.SECONDS), "Executor did not finish");
                        if (!unpolled) {
                            awaitFile(root, "ready");
                        }
                        final var entries = support.journal().snapshot().entries();
                        final var consumed = entries.stream()
                                .filter(entry -> entry.kind().equals("custom-invocation"))
                                .toList();
                        final var accepted = entries.stream()
                                .filter(entry -> entry.kind().equals("custom-effect-acceptance"))
                                .toList();
                        assertEquals(1, consumed.size());
                        assertEquals(
                                "long-success".equals(mode) ? 1 : 0,
                                accepted.size(),
                                "Only a live successful invocation can receive acceptance before its final reply");
                        if (!accepted.isEmpty()) {
                            assertEquals(
                                    consumed.getFirst().entityId(),
                                    accepted.getFirst().entityId());
                            assertEquals(
                                    hash("custom-effect-acceptance|"
                                            + consumed.getFirst().transactionId()),
                                    accepted.getFirst().transactionId());
                            assertTrue(accepted.getFirst().sequence()
                                    > consumed.getFirst().sequence());
                        }
                        Files.writeString(root.resolve("continue"), "continue");
                        workers.onExit().get(20, TimeUnit.SECONDS);
                        if (!unpolled) {
                            assertEquals(
                                    "long-success".equals(mode)
                                            ? "Done,DUPLICATE"
                                            : "long-timeout".equals(mode) ? "TIMEOUT,DUPLICATE" : "revoked",
                                    Files.readString(root.resolve("observed")));
                        }
                        coordinator.tick();
                        assertEquals(1, calls.get(), "Polling, duplicate IDs and cancellation must never replay work");
                        assertEquals(
                                1,
                                new RunBudgetLedger(support.journal(), Clock.systemUTC())
                                        .state(run.id())
                                        .toolCalls(),
                                "Polling/replay must not introduce another charge");
                        final var settledEntries = support.journal().snapshot().entries();
                        assertEquals(
                                1,
                                settledEntries.stream()
                                        .filter(entry -> entry.kind().equals("custom-invocation"))
                                        .count());
                        assertEquals(
                                "long-success".equals(mode) ? 1 : 0,
                                settledEntries.stream()
                                        .filter(entry -> entry.kind().equals("custom-effect-acceptance"))
                                        .count());
                    } finally {
                        release.countDown();
                        Files.writeString(root.resolve("first-call.tool-release"), "release");
                    }
                    return;
                }
                if (mode.startsWith("effects-")) {
                    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!Files.exists(root.resolve("ready"))) {
                        if (Files.exists(root.resolve("fixture-failure"))) {
                            fail(Files.readString(root.resolve("fixture-failure")));
                        }
                        assertTrue(System.nanoTime() < deadline, "Worker did not reach receipt setup: " + mode);
                        Thread.sleep(10);
                    }
                    final var consumed = support.journal().snapshot().entries().stream()
                            .filter(entry -> entry.kind().equals("custom-invocation"))
                            .toList();
                    assertEquals(2, consumed.size());
                    assertEquals(
                            consumed.getFirst().entityId(), consumed.getLast().entityId());
                    assertNotEquals(
                            consumed.getFirst().transactionId(),
                            consumed.getLast().transactionId());
                    for (final var entry : consumed) {
                        assertTrue(entry.entityId().matches("[0-9a-f]{64}"));
                        assertNotEquals(entry.entityId(), entry.transactionId());
                        assertEquals(
                                mapper.fromString(
                                        Object.class,
                                        mapper.toString(Map.of(
                                                "version",
                                                2,
                                                "binding",
                                                entry.entityId(),
                                                "invocation",
                                                entry.transactionId(),
                                                "consumed",
                                                true))),
                                mapper.fromBytes(
                                        Object.class,
                                        support.journal()
                                                .readBlob(entry.digests().getFirst())));
                        final var launchId = hash("custom-launch-intent|" + entry.transactionId());
                        final var launch = support.journal().snapshot().entries().stream()
                                .filter(candidate -> launchId.equals(candidate.transactionId()))
                                .findFirst();
                        assertEquals(executable, launch.isPresent(), mode);
                        launch.ifPresent(intent -> {
                            assertEquals("custom-launch-intent", intent.kind());
                            assertEquals(entry.entityId(), intent.entityId());
                            assertTrue(intent.sequence() > entry.sequence());
                        });
                    }
                    assertEquals(
                            "effects-executable".equals(mode)
                                    ? 2
                                    : Set.of("effects-failed-previous", "effects-snap-failure")
                                                    .contains(mode)
                                            ? 1
                                            : 0,
                            support.journal().snapshot().entries().stream()
                                    .filter(entry -> entry.kind().equals("custom-effect-acceptance"))
                                    .count(),
                            "Only successful synchronous calls receive acceptance receipts before acknowledgment");
                    if (executable) {
                        for (var index = 0; index < consumed.size(); index++) {
                            final var entry = consumed.get(index);
                            final var acceptanceId = hash("custom-effect-acceptance|" + entry.transactionId());
                            final var acceptance = support.journal().snapshot().entries().stream()
                                    .filter(candidate -> acceptanceId.equals(candidate.transactionId()))
                                    .findFirst();
                            final var success = !"effects-business-failure".equals(mode)
                                    && !(index == 0
                                            && Set.of("effects-failed-previous", "effects-snap-failure")
                                                    .contains(mode));
                            assertEquals(
                                    success,
                                    acceptance.isPresent(),
                                    "Acceptance belongs only to its own successful invocation: " + mode);
                            if (success) {
                                final var receipt = acceptance.orElseThrow();
                                assertEquals("custom-effect-acceptance", receipt.kind());
                                assertEquals(entry.entityId(), receipt.entityId());
                                assertTrue(receipt.sequence() > entry.sequence());
                                assertEquals(1, receipt.digests().size());
                                assertEquals(
                                        mapper.fromString(
                                                Object.class,
                                                mapper.toString(Map.of(
                                                        "version",
                                                        1,
                                                        "binding",
                                                        entry.entityId(),
                                                        "invocation",
                                                        entry.transactionId(),
                                                        "success",
                                                        true,
                                                        "accepted",
                                                        true))),
                                        mapper.fromBytes(
                                                Object.class,
                                                support.journal()
                                                        .readBlob(receipt.digests()
                                                                .getFirst())));
                            }
                        }
                    }
                    // Exercise the journal's lossless recovery path, not disposable projections.
                    support.journal().checkpoint();
                    Files.writeString(root.resolve("continue"), "continue");
                }
                workers.onExit().get(20, TimeUnit.SECONDS);
                assertEquals(0, calls.get());
                if (mode.startsWith("effects-")) {
                    final var accepted = "effects-executable".equals(mode);
                    assertEquals(accepted ? "accepted" : "held", Files.readString(root.resolve("observed")), mode);
                    assertEquals(
                            accepted ? RunStatus.FINISHING : RunStatus.RECONCILIATION_REQUIRED,
                            coordinator.task(run.id()).status(),
                            mode);
                    if (!accepted) {
                        assertEquals(
                                "effects-unconfirmed",
                                coordinator.task(run.id()).reason(),
                                mode);
                    }
                    coordinator.tick();
                    assertFalse(coordinator.task(run.id()).status().terminal(), mode);
                    assertEquals(0, calls.get(), "Reconciliation must never redispatch consumed invocations");
                } else if ("normal".equals(mode)) {
                    assertEquals(
                            "BUDGET_EXHAUSTED,REVOKED,DUPLICATE,REVOKED,LIMIT",
                            Files.readString(root.resolve("observed")));
                    assertEquals(
                            3,
                            new RunBudgetLedger(support.journal(), Clock.systemUTC())
                                    .state(run.id())
                                    .toolCalls());
                    assertEquals(
                            2,
                            support.journal().snapshot().entries().stream()
                                    .filter(entry -> entry.kind().equals("custom-invocation"))
                                    .count());
                } else {
                    assertEquals("rejected", Files.readString(root.resolve("observed")), mode);
                    assertEquals(
                            1,
                            new RunBudgetLedger(support.journal(), Clock.systemUTC())
                                    .state(run.id())
                                    .toolCalls(),
                            mode);
                    assertEquals(
                            0,
                            support.journal().snapshot().entries().stream()
                                    .filter(entry -> entry.kind().equals("custom-invocation"))
                                    .count(),
                            mode);
                }
            }
        }
    }

    private static void checkReceiptJoin(
            final Path root,
            final String mode,
            final ArtifactTestSupport support,
            final CoordinatorReceiptWorker workers,
            final BestieCoordinator coordinator)
            throws Exception {
        final var journal = support.journal();
        final var mapper = support.mapper();
        final var admitted = coordinator.runNow("owner", "once", "audit", "v1", Map.of());
        coordinator.tick();
        final var worker = workers.attempts().getFirst();
        assertTrue(worker.send(
                        WorkerProtocol.Operation.REGISTER, journal.snapshot().revision(), null, null)
                .allowed());
        final var run =
                new CoordinatorRecords(journal, mapper).read().state().runs().get(admitted.id());
        final var binding = hash(mapper.toString(List.of(
                "custom-simple-json",
                run.id(),
                run.generation(),
                run.invocation(),
                run.attempt(),
                BestieConfigurationFingerprint.digest(mapper, run.spec()))));
        final var interrupted = mode.startsWith("effects-interrupted-");
        for (var index = 0; index < 2; index++) {
            final var invocation = hash("fixture-invocation-" + index);
            final var tracked = interrupted && index == 0 && !mode.endsWith("-legacy");
            final var consumed = journal.commit(
                    invocation,
                    journal.snapshot().revision(),
                    "custom-invocation",
                    binding,
                    mapper.toBytes(Map.of(
                            "version",
                            tracked ? 2 : 1,
                            "binding",
                            binding,
                            "invocation",
                            invocation,
                            "consumed",
                            true)));
            if (index == 0 && interrupted) {
                if (mode.endsWith("-launched") || mode.endsWith("-purged-launch") || mode.endsWith("-read")) {
                    final var launch = journal.commit(
                            hash("custom-launch-intent|" + invocation),
                            journal.snapshot().revision(),
                            "custom-launch-intent",
                            binding,
                            mapper.toBytes(Map.of(
                                    "version", 1, "binding", binding, "invocation", invocation, "launchIntent", true)));
                    if (mode.endsWith("-purged-launch")) {
                        journal.purge(
                                hash("purge-launch"), journal.snapshot().revision(), Set.copyOf(launch.digests()));
                    }
                }
                continue;
            }
            if (index == 0 && mode.equals("effects-later-only")) {
                continue;
            }
            final var receiptBinding = mode.equals("effects-foreign-binding") ? hash("different-attempt") : binding;
            final var acceptance = journal.commit(
                    hash("custom-effect-acceptance|" + invocation),
                    journal.snapshot().revision(),
                    "custom-effect-acceptance",
                    receiptBinding,
                    mapper.toBytes(Map.of(
                            "version",
                            1,
                            "binding",
                            receiptBinding,
                            "invocation",
                            invocation,
                            "success",
                            !(index == 0 && mode.equals("effects-malformed-acceptance")),
                            "accepted",
                            true)));
            if (index == 0 && mode.equals("effects-purged-acceptance")) {
                journal.purge(
                        hash("purge-acceptance"), journal.snapshot().revision(), Set.copyOf(acceptance.digests()));
            }
            if (index == 0 && mode.equals("effects-purged-consumed")) {
                journal.purge(hash("purge-consumed"), journal.snapshot().revision(), Set.copyOf(consumed.digests()));
            }
        }
        final var accepted = mode.equals("effects-accepted");
        if (accepted) {
            final var foreign = hash("unrelated-attempt");
            final var invocation = hash("unrelated-invocation");
            journal.commit(
                    invocation,
                    journal.snapshot().revision(),
                    "custom-invocation",
                    foreign,
                    mapper.toBytes(
                            Map.of("version", 1, "binding", foreign, "invocation", invocation, "consumed", true)));
        }
        journal.checkpoint();
        final var reopened = new BestieJournal(root.resolve("journal")).snapshot();
        assertEquals(journal.snapshot(), reopened);
        final var completion = new WorkerProtocol.Completion(
                new TaskOutcome(TaskOutcome.Status.COMPLETED, "Done", List.of(), List.of(), null, null, null),
                Map.of(),
                true,
                true);
        assertEquals(
                accepted,
                worker.send(WorkerProtocol.Operation.COMPLETE, reopened.revision(), completion, null)
                        .allowed(),
                mode);
        final var completed = coordinator.task(run.id());
        assertEquals(accepted ? RunStatus.FINISHING : RunStatus.RECONCILIATION_REQUIRED, completed.status(), mode);
        assertTrue(completed.claimsHeld(), mode);
        if (!accepted) {
            assertEquals("effects-unconfirmed", completed.reason(), mode);
        }
        coordinator.tick();
        assertEquals(completed, coordinator.task(run.id()), mode);
        assertEquals(1, workers.attempts().size(), mode);
        if (interrupted) {
            final var legacy = mode.endsWith("-legacy");
            if (legacy) {
                assertTrue(coordinator
                        .cancel("owner", "cancel-legacy", run.id(), run.generation())
                        .cancelRequested());
                assertTrue(coordinator
                        .acknowledgeUnknownEffects("owner", "before-exit", run.id(), run.generation())
                        .blockers()
                        .contains("worker-termination-proof-unavailable"));
            }
            assertEquals(
                    "held",
                    coordinator
                            .recoverFailedRun(run.id(), run.generation(), true)
                            .status());
            worker.qualifiedExit(1, false);
            final var allowNext = mode.equals("effects-interrupted-launched");
            final var safe =
                    allowNext || mode.endsWith("-unlaunched") || mode.endsWith("-manual") || mode.endsWith("-read");
            final var before = journal.snapshot().revision();
            final var inspection = coordinator.recoverFailedRun(run.id(), run.generation(), false);
            assertEquals(safe ? "ready" : "held", inspection.status(), mode);
            assertEquals(before, journal.snapshot().revision(), "Dry-run cannot write acceptance or release claims");
            if (mode.endsWith("-purged-launch")) {
                assertTrue(coordinator
                        .acknowledgeUnknownEffects("owner", "invalid-launch", run.id(), run.generation())
                        .blockers()
                        .contains("custom-effect-history-unverified"));
                assertEquals(before, journal.snapshot().revision());
            }
            coordinator.tick();
            final var heldRun = coordinator.task(run.id());
            assertEquals(safe ? RunStatus.FAILED : RunStatus.RECONCILIATION_REQUIRED, heldRun.status(), mode);
            assertEquals(!safe, heldRun.claimsHeld(), mode);
            assertEquals(
                    safe ? "released" : "held",
                    coordinator
                            .recoverFailedRun(run.id(), run.generation(), true)
                            .status(),
                    mode);
            coordinator.tick();
            final var after = coordinator.task(run.id());
            assertEquals(safe ? RunStatus.FAILED : RunStatus.RECONCILIATION_REQUIRED, after.status(), mode);
            assertEquals(!safe, after.claimsHeld(), mode);
            assertEquals(run.generation(), after.generation(), mode);
            assertEquals(1, workers.attempts().size(), "An interrupted invocation must never be replayed");
            assertEquals(
                    1,
                    journal.snapshot().entries().stream()
                            .filter(entry -> entry.kind().equals("custom-effect-acceptance"))
                            .count(),
                    "The other invocation stays the only acceptance");
            if (legacy) {
                final var next = coordinator.runNow("owner", "next-legacy", "audit", "v1", Map.of());
                final var owner = new BestieManagement.Owner("owner");
                final var page = new BestieCoordinatorPages(coordinator, mapper).runs();
                final var heldRevision = journal.snapshot().revision();
                final var queued = recoveryCli(
                        coordinator, owner, mapper, List.of("reconcile", "--run", next.id(), "--generation", "0"));
                assertEquals(next.id(), queued.get("runId"));
                assertEquals("blocked-by-claims", queued.get("status"));
                assertEquals("queued", queued.get("runStatus"));
                assertEquals(List.of("inspect-claim-holders"), queued.get("blockers"));
                assertFalse(((List<?>) queued.get("guidance")).isEmpty());
                final var holders = assertInstanceOf(List.class, queued.get("blockedBy"));
                assertEquals(1, holders.size());
                final var holder = assertInstanceOf(Map.class, holders.getFirst());
                assertEquals(run.id(), holder.get("runId"));
                assertEquals(run.generation(), ((Number) holder.get("generation")).longValue());
                assertEquals("reconciliation-required", holder.get("status"));
                assertEquals(after.reason(), holder.get("reason"));

                final var generation = Long.toString(run.generation());
                final var held = recoveryCli(
                        coordinator,
                        owner,
                        mapper,
                        List.of("reconcile", "--run", run.id(), "--generation", generation));
                assertEquals("held", held.get("status"));
                assertTrue(((List<?>) held.get("blockers")).contains("custom-effects-acknowledgment-required"));
                assertFalse(((List<?>) held.get("guidance")).isEmpty());

                final var ack = new ArrayList<>(List.of(
                        "acknowledge-effects",
                        "--run",
                        run.id(),
                        "--generation",
                        generation,
                        "--request-id",
                        "legacy-release"));
                final var noConsent = assertThrows(
                        IllegalArgumentException.class, () -> recoveryCli(coordinator, owner, mapper, ack));
                assertTrue(noConsent.getMessage().contains("--accept-duplicate-effects true"));
                ack.addAll(List.of("--accept-duplicate-effects", "false"));
                final var refused = assertThrows(
                        IllegalArgumentException.class, () -> recoveryCli(coordinator, owner, mapper, ack));
                assertEquals(noConsent.getMessage(), refused.getMessage());
                assertThrows(
                        SecurityException.class,
                        () -> new BestieManagement.Command(
                                "runs",
                                BestieManagement.Action.ACKNOWLEDGE_UNKNOWN_EFFECTS,
                                run.id(),
                                "observed",
                                Long.toString(run.generation()),
                                "legacy-release",
                                false,
                                Map.of()));
                assertEquals(
                        "stale-revision",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> recoveryCli(
                                                coordinator,
                                                owner,
                                                mapper,
                                                List.of(
                                                        "acknowledge-effects",
                                                        "--run",
                                                        run.id(),
                                                        "--generation",
                                                        Long.toString(run.generation() + 1),
                                                        "--request-id",
                                                        "legacy-release",
                                                        "--accept-duplicate-effects",
                                                        "true")))
                                .code());
                assertEquals(heldRevision, journal.snapshot().revision());
                assertTrue(coordinator.task(run.id()).claimsHeld());
                ack.set(ack.size() - 1, "true");
                final var released = recoveryCli(coordinator, owner, mapper, ack);
                assertEquals(run.id(), released.get("runId"));
                assertEquals(run.generation(), ((Number) released.get("generation")).longValue());
                assertEquals("released", released.get("status"));
                assertEquals("failed", released.get("runStatus"));
                assertEquals("unknown-effects-acknowledged", released.get("reason"));
                assertEquals(List.of(), released.get("blockers"));
                assertTrue(((String) released.get("warning")).contains("No work was replayed"));
                final var releasedRevision = journal.snapshot().revision();
                assertEquals(released, recoveryCli(coordinator, owner, mapper, ack));
                final var command = new BestieManagement.Command(
                        "runs",
                        BestieManagement.Action.ACKNOWLEDGE_UNKNOWN_EFFECTS,
                        run.id(),
                        "observed",
                        Long.toString(run.generation()),
                        "legacy-release",
                        true,
                        Map.of());
                assertEquals(
                        "recorded",
                        page.mutate(owner, command).toCompletableFuture().join().status());
                final var reopenedRecords = new CoordinatorRecords(new BestieJournal(root.resolve("journal")), mapper);
                final var state = reopenedRecords.read().state();
                final var receipt = state.receipts().values().stream()
                        .filter(r -> r.effectsAcknowledgment() != null)
                        .findFirst()
                        .orElseThrow();
                assertEquals(run.id(), receipt.runId());
                assertEquals(run.generation(), receipt.effectsAcknowledgment().generation());
                assertEquals(owner.id(), receipt.effectsAcknowledgment().owner());
                assertTrue(receipt.effectsAcknowledgment().unknownEffects().contains("custom-effects-unknown"));
                assertEquals(RunStatus.FAILED, state.runs().get(run.id()).status());
                assertFalse(state.runs().get(run.id()).claimsHeld());
                assertEquals(
                        "unknown-effects-acknowledged",
                        state.runs().get(run.id()).reason());
                assertEquals(
                        "unchanged",
                        coordinator
                                .acknowledgeUnknownEffects("owner", "different-request", run.id(), run.generation())
                                .status());
                assertEquals(
                        "invalid-definition",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> coordinator.acknowledgeUnknownEffects(
                                                "owner", "legacy-release", next.id(), 0))
                                .code());
                assertEquals(releasedRevision, journal.snapshot().revision());
                assertEquals(1, workers.attempts().size(), "Acknowledgment cannot dispatch or replay");
                coordinator.tick();
                assertEquals(next.id(), workers.attempts().getLast().runId());
                workers.attempts().getLast().qualifiedExit(1, true);
            }
            if (allowNext || mode.endsWith("-strict-launched")) {
                final var next = coordinator.runNow("owner", "next", "audit", "v1", Map.of());
                coordinator.tick();
                assertEquals(allowNext ? 2 : 1, workers.attempts().size());
                if (allowNext) {
                    assertEquals(next.id(), workers.attempts().getLast().runId());
                    workers.attempts().getLast().qualifiedExit(1, true);
                } else {
                    assertEquals(RunStatus.QUEUED, coordinator.task(next.id()).status());
                }
            }
        }
        if (mode.equals("effects-later-only")) {
            final var conflicting = coordinator.runNow("owner", "conflict", "audit", "v1", Map.of());
            final var independent = coordinator.runNow("owner", "independent", "independent", "v1", Map.of());
            coordinator.tick();
            assertEquals(RunStatus.QUEUED, coordinator.task(independent.id()).status());
            assertEquals(1, workers.attempts().size(), "An unverified exit still occupies the slot");

            worker.qualifiedExit(1, false);
            coordinator.tick();
            assertEquals(completed, coordinator.task(run.id()), "Unresolved effects retain the original claim");
            assertEquals(RunStatus.QUEUED, coordinator.task(conflicting.id()).status());
            assertEquals(0, coordinator.task(conflicting.id()).generation());
            assertEquals(2, workers.attempts().size());
            assertEquals(independent.id(), workers.attempts().getLast().runId());
            workers.attempts().getLast().qualifiedExit(1, true);
        }
    }

    private static Map<?, ?> recoveryCli(
            final BestieCoordinator coordinator,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final List<String> options) {
        final var args = new ArrayList<>(List.of("bestie", "runs"));
        args.addAll(options);
        final var output = new ByteArrayOutputStream();
        try (final var out = new PrintStream(output, false, StandardCharsets.UTF_8);
                final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                // Discover the generated commands, but never start real application services.
                                return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                        || bean.type() == CliAwaiter.class
                                        || bean.type() instanceof ParameterizedType type
                                                && type.getRawType() == CliCommand.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, Configuration.class, () -> key -> Optional.empty()))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, BestieCoordinator.class, () -> coordinator))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, BestieManagement.Owner.class, () -> owner))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, JsonMapper.class, () -> mapper))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Stdout.class, () -> new Stdout(out)))
                        .start();
                final var awaiter = container.lookup(CliAwaiter.class)) {
            awaiter.instance().await();
        }
        return mapper.fromString(Map.class, output.toString(StandardCharsets.UTF_8));
    }

    private static void awaitFile(final Path root, final String name) throws Exception {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(root.resolve(name))) {
            if (Files.exists(root.resolve("fixture-failure"))) {
                fail(Files.readString(root.resolve("fixture-failure")));
            }
            assertTrue(System.nanoTime() < deadline, "Fixture did not reach " + name);
            Thread.sleep(10);
        }
    }

    private static String hash(final String value) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
