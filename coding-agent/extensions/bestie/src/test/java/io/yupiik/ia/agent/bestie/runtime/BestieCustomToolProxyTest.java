/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolDiagnosticException;
import io.yupiik.ia.agent.core.tools.custom.CustomToolDescriptor;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCustomToolProxyTest {
    @TempDir
    Path directory;

    @Test
    void forwardsArgumentsPinnedRevisionAndSingleInvocationWithoutPrivateSettings() {
        final var calls = new AtomicInteger();
        final var observed = new AtomicReference<WorkerCustomToolProtocol.Invocation>();
        final var descriptor = descriptor();
        final var proxy = new BestieCustomToolProxy(descriptor, invocation -> {
            calls.incrementAndGet();
            observed.set(invocation);
            return new WorkerCustomToolProtocol.Result("{\"ok\":true}", null, null, true, invocation.id());
        });
        try (final var sandbox = sandbox()) {
            final var arguments = Map.<String, Object>of("message", "exact-value");
            assertEquals(
                    "{\"ok\":true}",
                    proxy.execute(arguments, ToolContext.empty(directory, sandbox))
                            .output());
            assertEquals(1, calls.get());
            assertEquals(arguments, observed.get().arguments());
            assertEquals("mail", observed.get().name());
            assertEquals("pinned-revision", observed.get().revision());
            assertNotNull(observed.get().id());
            assertEquals(descriptor.schema(), proxy.schema());
            assertEquals("custom:mail", proxy.sandboxIntegrationId());
            assertEquals(ToolCategory.CUSTOM, proxy.category());
        }
    }

    @Test
    void finiteDiagnosticRetainsNumericExitWithoutControllerExceptionOrStderr() {
        try (final var sandbox = sandbox()) {
            final var context = ToolContext.empty(directory, sandbox);
            final var exit = new BestieCustomToolProxy(
                    descriptor(), invocation -> new WorkerCustomToolProtocol.Result(null, "EXIT_NONZERO", 27));
            final var diagnostic = assertThrows(ToolDiagnosticException.class, () -> exit.execute(Map.of(), context));
            assertEquals("EXIT_NONZERO: process exited with status 27", diagnostic.getMessage());
            assertEquals(diagnostic.getMessage(), diagnostic.detail());
            final var snap = new BestieCustomToolProxy(
                    descriptor(), invocation -> new WorkerCustomToolProtocol.Result(null, "SNAP_CONFINEMENT", 27));
            final var hint = assertThrows(ToolDiagnosticException.class, () -> snap.execute(Map.of(), context));
            assertEquals(
                    "SNAP_CONFINEMENT: process reported a possible Snap launcher confinement failure (exit status 27)"
                            + "; check executable compatibility with the controller service sandbox",
                    hint.getMessage());
            assertEquals(hint.getMessage(), hint.detail());
            final var malicious = new BestieCustomToolProxy(
                    descriptor(), invocation -> new WorkerCustomToolProtocol.Result(null, "secret-stderr", 27));
            assertEquals(
                    "INVOCATION_FAILED: could not invoke executable or receive its result",
                    assertThrows(ToolDiagnosticException.class, () -> malicious.execute(Map.of(), context))
                            .getMessage());
        }
    }

    @Test
    void transportFailureIsNeverRetriedOrSwallowed() {
        final var calls = new AtomicInteger();
        final var proxy = new BestieCustomToolProxy(descriptor(), invocation -> {
            calls.incrementAndGet();
            throw new IllegalStateException("private controller path /secret and stderr");
        });
        try (final var sandbox = sandbox()) {
            final var failure = assertThrows(
                    ToolDiagnosticException.class,
                    () -> proxy.execute(Map.of(), ToolContext.empty(directory, sandbox)));
            assertEquals("INVOCATION_FAILED: could not invoke executable or receive its result", failure.getMessage());
            assertFalse(failure.detail().contains("secret"));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void cancellationBeforeDispatchAndDuringAcknowledgmentNeverReturnsSuccess() {
        final var cancelled = new AtomicBoolean(true);
        final var calls = new AtomicInteger();
        final var proxy = new BestieCustomToolProxy(descriptor(), invocation -> {
            calls.incrementAndGet();
            cancelled.set(true);
            return new WorkerCustomToolProtocol.Result("{}", null, null, true, invocation.id());
        });
        try (final var sandbox = sandbox()) {
            final var context = new ToolContext(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    cancelled::get,
                    null,
                    null,
                    directory,
                    sandbox);
            assertTrue(assertThrows(ToolDiagnosticException.class, () -> proxy.execute(Map.of(), context))
                    .getMessage()
                    .startsWith("CANCELLED:"));
            assertEquals(0, calls.get());
            cancelled.set(false);
            assertTrue(assertThrows(ToolDiagnosticException.class, () -> proxy.execute(Map.of(), context))
                    .getMessage()
                    .startsWith("CANCELLED:"));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void explicitControllerReceiptQualifiesOnlyItsOwnCallAndRequiresMatchingInvocation() {
        try (final var sandbox = sandbox()) {
            for (final var success : new boolean[] {true, false}) {
                final var evidence = new TaskToolEvidence();
                final var proxy = new BestieCustomToolProxy(
                        descriptor(),
                        invocation -> new WorkerCustomToolProtocol.Result(
                                "Readable feedback", null, null, success, invocation.id()));
                final var context = ToolContext.empty(directory, sandbox).withTaskToolEvidence(evidence);
                final var result = evidence.execute(proxy, Map.of(), context);
                assertEquals(success, result.success());
                assertEquals(success, result.customCompleted());
                assertEquals("Readable feedback", result.output());
                evidence.close();
                assertEquals(success, evidence.snapshot().drained());
            }
            final var evidence = new TaskToolEvidence();
            final var context = ToolContext.empty(directory, sandbox).withTaskToolEvidence(evidence);
            final var failed = new BestieCustomToolProxy(
                    descriptor(),
                    invocation -> new WorkerCustomToolProtocol.Result(
                            "Application failure feedback", null, null, false, invocation.id()));
            final var qualified = new BestieCustomToolProxy(
                    descriptor(),
                    invocation -> new WorkerCustomToolProtocol.Result("{}", null, null, true, invocation.id()));
            assertFalse(evidence.execute(failed, Map.of(), context).success());
            assertTrue(evidence.execute(qualified, Map.of(), context).success());
            evidence.close();
            assertEquals(1, evidence.snapshot().unresolvedEffects(), "a later receipt cannot clear earlier debt");
            assertFalse(evidence.snapshot().drained());
            final var wrongInvocation = new BestieCustomToolProxy(
                    descriptor(),
                    invocation -> new WorkerCustomToolProtocol.Result("{}", null, null, true, "other-invocation"));
            assertThrows(
                    ToolDiagnosticException.class,
                    () -> wrongInvocation.execute(Map.of(), ToolContext.empty(directory, sandbox)));
            final var missingBinding = new BestieCustomToolProxy(
                    descriptor(), invocation -> new WorkerCustomToolProtocol.Result("{}", null, null));
            assertThrows(
                    ToolDiagnosticException.class,
                    () -> missingBinding.execute(Map.of(), ToolContext.empty(directory, sandbox)));
        }
    }

    private Sandbox sandbox() {
        return new Sandbox() {
            public Sandbox approvalView(final PermissionService permissions) {
                return this;
            }

            public boolean enabled() {
                return false;
            }

            public Path tempDir() {
                return directory;
            }

            public void requireRead(final Path path) {
                throw new SecurityException();
            }

            public void requireWrite(final Path path) {
                throw new SecurityException();
            }

            public void requireNetwork(final URI uri) {
                throw new SecurityException();
            }

            public void request(final String kind, final String target, final boolean write) {
                throw new SecurityException();
            }

            public Command launch(final ProcessBuilder builder) {
                throw new SecurityException();
            }

            public void revoke() {}

            public void close() {}
        };
    }

    private CustomToolDescriptor descriptor() {
        return new CustomToolDescriptor(
                "mail", "Read admitted mail", Map.of("type", "object"), true, "pinned-revision");
    }
}
