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
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TurnObservationTest {
    private static final Path ROOT = Path.of("/private/work");

    @Test
    void internalFailureReturnsBoundedCodeMetadataWithoutSendingItToTelemetry() {
        final var hidden = new UnsupportedOperationException("third cause must not appear");
        final var second = new IllegalArgumentException("secret cause message", hidden);
        final var first = new RuntimeException("another secret", second);
        final var failure = new IllegalStateException("private URL", first);
        final var frame = new StackTraceElement(getClass().getName(), "execute", "/private/source.java", 42);
        failure.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("external.Client", "invoke", "Client.java", 1), frame, frame, frame, frame
        });
        first.setStackTrace(new StackTraceElement[] {frame, frame});
        second.setStackTrace(new StackTraceElement[] {frame, frame});
        final var events = new ArrayList<Object>();
        final var result = TurnObservation.runResult(new EventSender(events::add), "s", null, false, state -> {
            state.failInternal(failure);
            return null;
        });
        final var expectedFrame = "    at " + getClass().getName() + ".execute:42";
        assertEquals(TurnObservation.Failure.INTERNAL, result.failure());
        assertEquals(
                List.of(
                        "java.lang.IllegalStateException",
                        expectedFrame,
                        expectedFrame,
                        expectedFrame,
                        "Caused by: java.lang.RuntimeException",
                        expectedFrame,
                        "Caused by: java.lang.IllegalArgumentException",
                        expectedFrame),
                result.failureExcerpt());
        assertEquals(result.failureExcerpt(), TurnFailureExcerpt.validated(result.failureExcerpt()));
        assertNull(TurnFailureExcerpt.validated(List.of("java.lang.IllegalStateException: secret")));
        assertNull(
                TurnFailureExcerpt.validated(List.of("java.lang.IllegalStateException", expectedFrame + "\nsecret")));
        assertFalse(events.toString().contains("java.lang.IllegalStateException"));
    }

    @Test
    void lockFailureKeepsTheSafeReasonAndJournalCallerRatherThanTheLockWrappers() {
        final var failure = new TestLockFailure();
        final var journal = "io.yupiik.ia.example.Journal";
        final var caller = "io.yupiik.ia.example.Records";
        failure.setStackTrace(new StackTraceElement[] {
            new StackTraceElement(journal, "acquireWriterLock", "/private/source.java", 1),
            new StackTraceElement(journal, "locked", "/private/source.java", 2),
            new StackTraceElement(journal, "readLocked", "/private/source.java", 3),
            new StackTraceElement(journal, "snapshot", "/private/source.java", 4),
            new StackTraceElement(caller, "latest", "/private/source.java", 5)
        });
        final var result = TurnObservation.runResult(null, "s", null, false, state -> {
            state.failInternal(failure);
            return null;
        });
        final var reason = "Lock acquisition: OS_DEADLOCK";
        final var callerFrame = "    at " + caller + ".latest:5";
        final var type = TestLockFailure.class.getName();
        assertEquals(TurnObservation.Failure.INTERNAL, result.failure());
        assertEquals(
                List.of(
                        type,
                        reason,
                        "    at " + journal + ".acquireWriterLock:1",
                        "    at " + journal + ".snapshot:4",
                        callerFrame),
                result.failureExcerpt());
        assertEquals(result.failureExcerpt(), TurnFailureExcerpt.validated(result.failureExcerpt()));

        final var nested = new IllegalStateException("private wrapper", failure);
        nested.setStackTrace(new StackTraceElement[0]);
        final var nestedExcerpt = TurnFailureExcerpt.capture(nested);
        assertEquals(
                List.of("java.lang.IllegalStateException", "Caused by: " + type, reason, callerFrame), nestedExcerpt);
        assertEquals(nestedExcerpt, TurnFailureExcerpt.validated(nestedExcerpt));
        assertNull(TurnFailureExcerpt.validated(List.of(type, reason + ": /private/writer.lock")));
        assertNull(TurnFailureExcerpt.validated(List.of(type, "Lock acquisition: private-token")));
        assertNull(TurnFailureExcerpt.validated(List.of(type, callerFrame, reason)));
        assertNull(TurnFailureExcerpt.validated(List.of(type, reason, "Caused by: " + type, reason)));
    }

    private static final class TestLockFailure extends IllegalStateException
            implements TurnFailureExcerpt.LockAcquisitionFailure {
        private TestLockFailure() {
            super("private provider message");
        }

        @Override
        public TurnFailureExcerpt.LockReason lockReason() {
            return TurnFailureExcerpt.LockReason.OS_DEADLOCK;
        }
    }

    @Test
    void pairsResumedTurnsAndUsesExistingTerminalFactsWithoutContent() {
        final var events = new ArrayList<Object>();
        assertEquals(
                "private answer", TurnObservation.run(new EventSender(events::add), "session", null, true, state -> {
                    state.observe(new AgentEvent.TurnDone("private answer", "session", ROOT));
                    return "private answer";
                }));
        final var started = (TurnObservation) events.getFirst();
        final var ended = (TurnObservation) events.getLast();
        assertEquals(2, events.size());
        assertEquals(started.turnId(), ended.turnId());
        assertEquals(TurnObservation.Phase.STARTED, started.phase());
        assertNull(started.outcome());
        assertTrue(ended.resumed());
        assertEquals(TurnObservation.Outcome.SUCCESS, ended.outcome());
        assertTrue(ended.durationNanos() >= 0);
        assertFalse(ended.toString().contains("private"));
    }

    @Test
    void nestedChildrenCannotCompleteTheirParent() {
        final var events = new ArrayList<Object>();
        TurnObservation.run(new EventSender(events::add), "s", null, false, state -> {
            final var parent = state.identity();
            state.observe(new AgentEvent.TurnDone("child", "s", "child", null, ROOT));
            TurnObservation.run(new EventSender(events::add), "s", "child", false, child -> {
                assertNotEquals(parent.turnId(), child.identity().turnId());
                child.observe(new AgentEvent.TurnCancelled("s", "child", null, ROOT));
                return null;
            });
            assertSame(parent, state.identity());
            return null;
        });
        assertEquals(TurnObservation.Outcome.CANCELLED, ((TurnObservation) events.get(2)).outcome());
        assertEquals(TurnObservation.Outcome.STOPPED, ((TurnObservation) events.get(3)).outcome());
    }

    @Test
    void failedAndStoppedTurnsHaveExactlyOneTerminalEvent() {
        final var events = new ArrayList<Object>();
        final var failure = new IllegalArgumentException("private error");
        assertSame(
                failure,
                assertThrows(
                        IllegalArgumentException.class,
                        () -> TurnObservation.run(new EventSender(events::add), "s", null, false, state -> {
                            throw failure;
                        })));
        assertEquals(2, events.size());
        assertEquals(TurnObservation.Outcome.FAILED, ((TurnObservation) events.getLast()).outcome());
        assertFalse(events.toString().contains("private error"));
        events.clear();
        TurnObservation.run(new EventSender(events::add), "s", null, false, state -> null);
        assertEquals(TurnObservation.Outcome.STOPPED, ((TurnObservation) events.getLast()).outcome());
    }

    @Test
    void throwingTelemetryListenerCannotChangeReturnedValue() {
        assertEquals(
                "ok",
                TurnObservation.run(
                        new EventSender(new Emitter() {
                            @Override
                            public <T> void emit(final T event) {
                                throw new IllegalStateException();
                            }
                        }),
                        "s",
                        null,
                        false,
                        state -> "ok"));
    }
}
