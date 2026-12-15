/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.github.context.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

// State-model tests for recorded handles, not native OS descendant-containment proofs.
class AgentBrokerCleanupTest {
    @Test
    void waitsForRecordedChildDeathAfterTerminationRequest() throws Exception {
        final var process = exitedProcess();
        final var io = Executors.newVirtualThreadPerTaskExecutor();
        final var child = new ControlledChild();
        child.exit.onWait = () -> {
            assertTrue(child.killRequested.get());
            assertTrue(child.alive.get(), "termination request must not imply death");
            child.die();
        };
        try {
            final var outcome = cleanup(process, child, io, false);
            assertEquals(0, child.exit.waitEntered.getCount(), "cleanup never entered a child onExit wait");
            assertFalse(child.alive.get(), "cleanup returned while a recorded child was alive");
            assertNull(outcome.failure());
            assertFalse(outcome.interrupted());
            assertTrue(io.isTerminated());
        } finally {
            child.die();
            io.shutdownNow();
        }
    }

    @Test
    void heldAliveFailsWithinOriginalAllowanceAndPreservesInterrupt() throws Exception {
        final var process = exitedProcess();
        final var io = Executors.newVirtualThreadPerTaskExecutor();
        final var child = new ControlledChild();
        try {
            final long started = System.nanoTime();
            final var outcome = cleanup(process, child, io, true);
            final long elapsed = System.nanoTime() - started;
            assertCleanupFailed(outcome);
            assertTrue(child.killRequested.get());
            assertEquals(0, child.exit.waitEntered.getCount());
            assertTrue(child.alive.get());
            assertTrue(outcome.interrupted());
            assertTrue(elapsed >= TimeUnit.SECONDS.toNanos(2), "must use the original cleanup allowance");
            // JUnit's method watchdog bounds a broken wait; host scheduling latency is not a cleanup SLA.
            assertTrue(io.isTerminated());
            assertFalse(process.isAlive());
        } finally {
            child.die();
            io.shutdownNow();
        }
    }

    @Test
    void exceptionalExitProofFailsRatherThanReportingSuccess() throws Exception {
        final var process = exitedProcess();
        final var io = Executors.newVirtualThreadPerTaskExecutor();
        final var child = new ControlledChild();
        child.exit.completeExceptionally(new IOException("unavailable exit proof"));
        try {
            final var outcome = cleanup(process, child, io, true);
            assertCleanupFailed(outcome);
            assertEquals(0, child.exit.waitEntered.getCount());
            assertTrue(child.killRequested.get());
            assertTrue(outcome.interrupted());
            assertTrue(io.isTerminated());
            assertFalse(process.isAlive());
        } finally {
            child.die();
            io.shutdownNow();
        }
    }

    @Test
    void alreadyDeadRecordedChildSucceeds() throws Exception {
        final var process = exitedProcess();
        final var io = Executors.newVirtualThreadPerTaskExecutor();
        final var child = new ControlledChild();
        child.die();
        try {
            final var outcome = cleanup(process, child, io, false);
            assertNull(outcome.failure());
            assertFalse(outcome.interrupted());
            assertTrue(io.isTerminated());
        } finally {
            io.shutdownNow();
        }
    }

    private static Process exitedProcess() throws Exception {
        final var process = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            return process;
        } finally {
            process.destroyForcibly();
            process.getInputStream().close();
            process.getErrorStream().close();
            process.getOutputStream().close();
        }
    }

    private static Outcome cleanup(
            final Process process, final ControlledChild child, final ExecutorService io, final boolean interrupt) {
        Throwable failure = null;
        try {
            final var method = AgentBrokerSource.class.getDeclaredMethod(
                    "cleanup", Process.class, Map.class, ExecutorService.class);
            method.setAccessible(true);
            final var children = new LinkedHashMap<Long, ProcessHandle>();
            children.put(child.handle.pid(), child.handle);
            if (interrupt) {
                Thread.currentThread().interrupt();
            }
            method.invoke(null, process, children, io);
        } catch (final InvocationTargetException invocation) {
            failure = invocation.getCause();
        } catch (final ReflectiveOperationException reflection) {
            failure = reflection;
        }
        // Capture and clear only the test thread's flag, so it cannot leak into JUnit.
        return new Outcome(failure, Thread.interrupted());
    }

    private static void assertCleanupFailed(final Outcome outcome) {
        assertInstanceOf(IOException.class, outcome.failure());
        assertEquals("CLEANUP_FAILED", outcome.failure().getMessage());
    }

    private record Outcome(Throwable failure, boolean interrupted) {}

    private static final class ControlledChild {
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicBoolean killRequested = new AtomicBoolean();
        private final WaitObservedFuture exit = new WaitObservedFuture();
        private final ProcessHandle handle = (ProcessHandle) Proxy.newProxyInstance(
                ProcessHandle.class.getClassLoader(), new Class<?>[] {ProcessHandle.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "pid" -> 123L;
                        case "isAlive" -> alive.get();
                        case "destroyForcibly" -> {
                            killRequested.set(true);
                            yield true;
                        }
                        case "onExit" -> exit;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });

        private void die() {
            alive.set(false);
            exit.complete(handle);
        }
    }

    private static final class WaitObservedFuture extends CompletableFuture<ProcessHandle> {
        private final CountDownLatch waitEntered = new CountDownLatch(1);
        private Runnable onWait = () -> {};

        @Override
        public ProcessHandle get(final long timeout, final TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            waitEntered.countDown();
            onWait.run();
            return super.get(timeout, unit);
        }
    }
}
