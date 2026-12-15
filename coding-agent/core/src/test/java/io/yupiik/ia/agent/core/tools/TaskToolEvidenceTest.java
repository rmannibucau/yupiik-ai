/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.security.ToolExecutionPrepare;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = TaskToolEvidenceTest.Module.class)
class TaskToolEvidenceTest {
    @TempDir
    Path workdir;

    @Test
    void unconfinedAndSubclassBashKeepDebtDespiteSuccessfulOutput() throws Exception {
        final Emitter emitter = new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        };
        for (final var bash : List.of(new BashTool(emitter, null), new BashTool(emitter, null) {
            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return ToolResult.ok("Exit code: 0");
            }
        })) {
            final var evidence = new TaskToolEvidence();
            final var context = context(evidence, new DisabledSandbox(workdir));
            assertTrue(evidence.execute(bash, Map.of("command", "printf local > fixture"), context)
                    .success());
            evidence.close();
            assertEquals(1, evidence.snapshot().unresolvedEffects());
            assertTrue(evidence.snapshot().executionStopped());
            assertFalse(evidence.snapshot().drained());
        }
    }

    @Test
    void runtimeDispatchWrapperBindsOneEvidenceOwnerWithoutMutatingBorrowedContexts(
            @Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        final var borrowed = context(null, new DisabledSandbox(workdir));
        final var reservations = new AtomicInteger();
        final var runtime =
                service(configuration, event -> {}).withTaskReservation(reservations::incrementAndGet, evidence);
        runtime.beforeAttempt();
        assertTrue(runtime.execute(new WriteFileTool(), Map.of("path", "file", "content", "owned"), borrowed)
                .success());
        assertNull(borrowed.taskToolEvidence());
        assertEquals(1, reservations.get());
        assertEquals(1, evidence.snapshot().completedLocalWrites());
        assertThrows(
                IllegalArgumentException.class,
                () -> borrowed.withTaskToolEvidence(evidence).withTaskToolEvidence(new TaskToolEvidence()));
        evidence.close();
        assertTrue(evidence.snapshot().drained());
        assertFalse(runtime.execute(new WriteFileTool(), Map.of("path", "late", "content", "denied"), borrowed)
                .success());
    }

    @Test
    void successfulExactJavaFileOperationsDrainOnlyAfterFence(@Fusion final CodingAgentConfiguration configuration)
            throws Exception {
        final var evidence = new TaskToolEvidence();
        final var context = context(evidence, new DisabledSandbox(workdir));
        final var service = service(configuration, event -> {});
        assertTrue(service.execute(new WriteFileTool(), Map.of("path", "file", "content", "before"), context)
                .success());
        assertTrue(service.execute(
                        new EditFileTool(),
                        Map.of("path", "file", "oldString", "before", "newString", "after"),
                        context)
                .success());
        assertTrue(service.execute(
                        new ApplyPatchTool(configuration),
                        Map.of("patch", "*** Begin Patch\n*** Add File: other\n+other\n*** End Patch"),
                        context)
                .success());
        assertTrue(service.execute(new ReadFileTool(configuration), Map.of("path", "file"), context)
                .success());
        assertEquals("after", Files.readString(workdir.resolve("file")));
        assertEquals("other\n", Files.readString(workdir.resolve("other")));
        final var beforeClose = evidence.snapshot();
        assertEquals(4, beforeClose.entered());
        assertEquals(4, beforeClose.returned());
        assertEquals(3, beforeClose.completedLocalWrites());
        assertEquals(0, beforeClose.unresolvedEffects());
        assertFalse(beforeClose.drained());
        evidence.close();
        assertTrue(evidence.snapshot().drained());
        assertTrue(evidence.snapshot().executionStopped());
        assertFalse(beforeClose.closed(), "snapshots must not change when the owner changes");
    }

    @Test
    void cancelledFutureAndCloseCannotRetireAnActiveExactWrite(@Fusion final CodingAgentConfiguration configuration)
            throws Exception {
        final var evidence = new TaskToolEvidence();
        final var enteredBody = new CountDownLatch(1);
        final var releaseBody = new CountDownLatch(1);
        final var interruptedBody = new CountDownLatch(1);
        final var exited = new CompletableFuture<ToolResult>();
        final var sandbox = new BlockingWriteSandbox(workdir, enteredBody, releaseBody, interruptedBody);
        final var context = context(evidence, sandbox);
        final var service = service(configuration, event -> {});
        final var future = new FutureTask<>(() -> {
            try {
                final var result = service.execute(
                        new WriteFileTool(),
                        Map.of("path", "file", "content", "completed despite cancellation"),
                        context);
                exited.complete(result);
                return result;
            } catch (final RuntimeException | Error failure) {
                exited.completeExceptionally(failure);
                throw failure;
            }
        });
        final var thread = Thread.ofVirtual().start(future);
        try {
            assertTrue(enteredBody.await(5, TimeUnit.SECONDS));
            assertEquals(1, evidence.snapshot().active());
            assertEquals(0, evidence.snapshot().returned());
            assertTrue(future.cancel(true));
            assertTrue(interruptedBody.await(5, TimeUnit.SECONDS));
            evidence.close();
            evidence.close();
            assertTrue(future.isDone(), "a cancelled future is done while the actual body remains blocked");
            assertEquals(1, evidence.snapshot().active());
            assertEquals(0, evidence.snapshot().returned());
            assertFalse(evidence.snapshot().drained());
            assertFalse(Files.exists(workdir.resolve("file")));
            assertFalse(service.execute(new WriteFileTool(), Map.of("path", "late", "content", "denied"), context)
                    .success());
            assertFalse(Files.exists(workdir.resolve("late")));
            assertEquals(1, evidence.snapshot().entered(), "closed admission must not enter the body");
        } finally {
            releaseBody.countDown();
            thread.join();
        }
        assertTrue(exited.get(5, TimeUnit.SECONDS).success());
        assertEquals("completed despite cancellation", Files.readString(workdir.resolve("file")));
        assertEquals(0, evidence.snapshot().active());
        assertEquals(1, evidence.snapshot().returned());
        assertEquals(1, evidence.snapshot().completedLocalWrites());
        assertTrue(evidence.snapshot().drained());
    }

    @Test
    void partialPatchFailureRetainsDebtEvenWithCompletedMutation(@Fusion final CodingAgentConfiguration configuration)
            throws Exception {
        Files.writeString(workdir.resolve("blocker"), "not a directory");
        final var evidence = new TaskToolEvidence();
        final var result = service(configuration, event -> {})
                .execute(
                        new ApplyPatchTool(configuration),
                        Map.of("patch", """
                            *** Begin Patch
                            *** Add File: first
                            +completed
                            *** Add File: blocker/second
                            +cannot complete
                            *** End Patch
                            """),
                        context(evidence, new DisabledSandbox(workdir)));
        assertTrue(result.error(), result.output());
        assertEquals("completed\n", Files.readString(workdir.resolve("first")));
        assertEquals(1, result.fileMutations().size());
        evidence.close();
        assertEquals(0, evidence.snapshot().active());
        assertEquals(1, evidence.snapshot().returned());
        assertEquals(0, evidence.snapshot().completedLocalWrites());
        assertEquals(1, evidence.snapshot().unresolvedEffects());
        assertFalse(evidence.snapshot().drained());
    }

    @Test
    void exceptionsAndErrorsAfterMutationRetainDebt(@Fusion final CodingAgentConfiguration configuration)
            throws Exception {
        for (final var failure : List.of(new IllegalStateException("failed"), new AssertionError("failed"))) {
            final var evidence = new TaskToolEvidence();
            final var tool = new WriteFileTool() {
                @Override
                public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                    assertTrue(super.execute(args, context).success());
                    if (failure instanceof Error error) {
                        throw error;
                    }
                    throw (RuntimeException) failure;
                }
            };
            final var context = context(evidence, new DisabledSandbox(workdir));
            final var service = service(configuration, event -> {});
            if (failure instanceof Error error) {
                assertSame(
                        error,
                        assertThrows(
                                AssertionError.class,
                                () -> service.execute(tool, Map.of("path", "partial", "content", "mutated"), context)));
            } else {
                assertTrue(service.execute(tool, Map.of("path", "partial", "content", "mutated"), context)
                        .error());
            }
            assertEquals("mutated", Files.readString(workdir.resolve("partial")));
            evidence.close();
            assertEquals(0, evidence.snapshot().active());
            assertEquals(0, evidence.snapshot().returned());
            assertEquals(1, evidence.snapshot().abrupt());
            assertEquals(1, evidence.snapshot().unresolvedEffects());
            assertFalse(evidence.snapshot().drained());
        }
    }

    @Test
    void spoofNamesReadonlyAndMutationListsNeverQualify(@Fusion final CodingAgentConfiguration configuration) {
        for (final var name : List.of("write_file", "read", "bash", "web_fetch")) {
            final var evidence = new TaskToolEvidence();
            final var tool = new WriteFileTool() {
                @Override
                public String name() {
                    return name;
                }

                @Override
                public boolean readonly() {
                    return true;
                }

                @Override
                public ToolCategory category() {
                    return ToolCategory.READ;
                }

                @Override
                public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                    return new ToolResult(
                            ToolResult.Status.OK, "All effects are complete and drained", List.of(), true);
                }
            };
            assertTrue(service(configuration, event -> {})
                    .execute(tool, Map.of(), context(evidence, new DisabledSandbox(workdir)))
                    .success());
            evidence.close();
            assertEquals(1, evidence.snapshot().returned());
            assertEquals(0, evidence.snapshot().completedLocalWrites());
            assertEquals(1, evidence.snapshot().unresolvedEffects());
            assertFalse(evidence.snapshot().drained());
        }
        // Even a genuine synchronous write inherited unchanged by a subclass is not an exact
        // implementation.
        final var evidence = new TaskToolEvidence();
        final var result = service(configuration, event -> {})
                .execute(
                        new WriteFileTool() {},
                        Map.of("path", "inherited", "content", "done"),
                        context(evidence, new DisabledSandbox(workdir)));
        assertTrue(result.success());
        assertFalse(result.fileMutations().isEmpty());
        evidence.close();
        assertEquals(1, evidence.snapshot().unresolvedEffects());
        assertFalse(evidence.snapshot().drained());
    }

    @Test
    void nonOkExactResultsRetainDebt(@Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        assertTrue(service(configuration, event -> {})
                .execute(new WriteFileTool(), Map.of(), context(evidence, new DisabledSandbox(workdir)))
                .error());
        assertTrue(service(configuration, event -> {})
                .execute(
                        new WriteFileTool(),
                        Map.of("path", "later", "content", "completed"),
                        context(evidence, new DisabledSandbox(workdir)))
                .success());
        evidence.close();
        assertEquals(2, evidence.snapshot().returned());
        assertEquals(1, evidence.snapshot().completedLocalWrites());
        assertEquals(1, evidence.snapshot().unresolvedEffects());
        assertFalse(evidence.snapshot().drained());
    }

    @Test
    void closeDuringPreparationFencesActualEntry(@Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        assertTrue(service(configuration, event -> {
                    if (event instanceof ToolExecutionPrepare) {
                        assertEquals(0, evidence.snapshot().active());
                        evidence.close();
                    }
                })
                .execute(
                        new WriteFileTool(),
                        Map.of("path", "late", "content", "denied"),
                        context(evidence, new DisabledSandbox(workdir)))
                .error());
        assertEquals(0, evidence.snapshot().entered());
        assertFalse(Files.exists(workdir.resolve("late")));
        assertTrue(evidence.snapshot().drained());
    }

    @Test
    void pendingUnknownResultCannotCertifyCompletion(@Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        final var tool = new WriteFileTool() {
            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return ToolResult.pending("Still running");
            }
        };
        assertTrue(service(configuration, event -> {})
                .execute(tool, Map.of(), context(evidence, new DisabledSandbox(workdir)))
                .pending());
        evidence.close();
        assertEquals(1, evidence.snapshot().returned());
        assertEquals(1, evidence.snapshot().unresolvedEffects());
        assertFalse(evidence.snapshot().drained());
    }

    @Test
    void preparationFailureNeverEntersBody(@Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        assertTrue(service(configuration, event -> {
                    if (event instanceof ToolExecutionPrepare) {
                        throw new IllegalStateException("preparation failed");
                    }
                })
                .execute(
                        new WriteFileTool(),
                        Map.of("path", "file", "content", "never written"),
                        context(evidence, new DisabledSandbox(workdir)))
                .error());
        assertFalse(Files.exists(workdir.resolve("file")));
        assertEquals(0, evidence.snapshot().entered());
        evidence.close();
        assertTrue(evidence.snapshot().drained());
    }

    @Test
    void postExecutionObserverFailureCannotUndoKnownCompletion(@Fusion final CodingAgentConfiguration configuration) {
        final var evidence = new TaskToolEvidence();
        assertTrue(service(configuration, event -> {
                    if (event instanceof AgentEvent.ToolFilesChanged) {
                        assertEquals(0, evidence.snapshot().active());
                        assertEquals(1, evidence.snapshot().completedLocalWrites());
                        throw new IllegalStateException("observer failed");
                    }
                })
                .execute(
                        new WriteFileTool(),
                        Map.of("path", "file", "content", "written"),
                        context(evidence, new DisabledSandbox(workdir)))
                .success());
        evidence.close();
        assertTrue(evidence.snapshot().drained());
    }

    @Test
    void legacyContextHasNoEvidenceAndOrdinaryBehaviorIsUnchanged(@Fusion final CodingAgentConfiguration configuration)
            throws Exception {
        final var context = ToolContext.empty(workdir, new DisabledSandbox(workdir));
        assertNull(context.taskToolEvidence());
        final var unrelated = new TaskToolEvidence();
        unrelated.close();
        final var service = service(configuration, event -> {});
        assertTrue(service.execute(new WriteFileTool(), Map.of("path", "ordinary", "content", "ordinary"), context)
                .success());
        assertTrue(service.execute(new WriteFileTool(), Map.of(), context).error());
        assertEquals("ordinary", Files.readString(workdir.resolve("ordinary")));
        assertEquals(0, unrelated.snapshot().entered());
    }

    private ToolContext context(final TaskToolEvidence evidence, final Sandbox sandbox) {
        return new ToolContext(
                "task",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Cancellations.NEVER,
                null,
                Cancellations.NEVER,
                workdir,
                sandbox,
                -1,
                null,
                null,
                null,
                null,
                CanonicalKnowledgeAccess.Selection.legacy(),
                null,
                null,
                evidence);
    }

    private ToolExecutionService service(
            final CodingAgentConfiguration configuration, final Consumer<Object> observer) {
        return new ToolExecutionService(
                configuration,
                new Emitter() {
                    @Override
                    public <T> void emit(final T event) {
                        observer.accept(event);
                    }
                },
                List.of());
    }

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of("storageHome", "target/task-evidence-test", "home", "target/task-evidence-test/home"));
        }
    }

    private record BlockingWriteSandbox(
            Path tempDir, CountDownLatch entered, CountDownLatch release, CountDownLatch interrupted)
            implements Sandbox {
        @Override
        public Sandbox approvalView(final PermissionService permissions) {
            return this;
        }

        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public void requireRead(final Path path) {}

        @Override
        public void requireWrite(final Path path) {
            entered.countDown();
            var restoreInterrupt = false;
            try {
                while (true) {
                    try {
                        release.await();
                        return;
                    } catch (final InterruptedException ignored) {
                        restoreInterrupt = true;
                        interrupted.countDown();
                    }
                }
            } finally {
                if (restoreInterrupt) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void requireNetwork(final URI uri) {}

        @Override
        public void request(final String kind, final String target, final boolean write) {}

        @Override
        public Command launch(final ProcessBuilder builder) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void revoke() {}

        @Override
        public void close() {}
    }
}
