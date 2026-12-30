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
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.cli.Symbols;
import io.yupiik.ia.agent.core.cli.prompt.Prompt;
import io.yupiik.ia.agent.core.cli.prompt.PromptInterruptException;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.Question;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AnsiShellIOTest {
    @Test
    void unavailableHiddenInputDoesNotUsePlaintextOrInteractionHooks() {
        final var io = new AnsiShellIO(
                ignored -> {
                    throw new AssertionError("plaintext read");
                },
                new Symbols(true),
                () -> {
                    throw new AssertionError("interrupt");
                },
                () -> {
                    throw new AssertionError("interaction start");
                },
                stdout,
                stderr);
        assertFalse(io.hiddenInputAvailable());
        assertThrows(
                CompletionException.class,
                () -> io.readHidden("Password: ").toCompletableFuture().join());
    }

    @Test
    void hiddenInputDelegatesOnlyToHiddenSeamAndBalancesHooks() {
        final var calls = new ArrayList<String>();
        final var reads = new AtomicInteger();
        final var secret = new char[] {'x'};
        final var prompt = new Prompt() {
            @Override
            public Optional<String> readLine(final String text) {
                throw new AssertionError("plaintext read");
            }

            @Override
            public boolean hiddenInputAvailable() {
                return true;
            }

            @Override
            public Optional<char[]> readHidden(final String text) throws IOException {
                assertEquals("Password: ", text);
                return switch (reads.getAndIncrement()) {
                    case 0 -> Optional.of(secret);
                    case 1 -> throw new PromptInterruptException();
                    default -> throw new IOException("unavailable");
                };
            }
        };
        final var io = new AnsiShellIO(
                prompt,
                new Symbols(true),
                () -> calls.add("interrupt"),
                () -> calls.add("start"),
                () -> calls.add("end"),
                stdout,
                stderr);
        assertTrue(io.hiddenInputAvailable());
        assertTrue(secret
                == io.readHidden("Password: ").toCompletableFuture().join().orElseThrow());
        assertEquals(
                Optional.empty(),
                io.readHidden("Password: ").toCompletableFuture().join());
        assertThrows(
                CompletionException.class,
                () -> io.readHidden("Password: ").toCompletableFuture().join());
        assertEquals(List.of("start", "end", "start", "interrupt", "end", "start", "end"), calls);
    }

    @Test
    void confirmParsesYesNoAndInterrupt() {
        final var interrupts = new AtomicInteger();
        final var io = new AnsiShellIO(
                scripted("y", "no", new PromptInterruptException()),
                new Symbols(true),
                interrupts::incrementAndGet,
                stdout,
                stderr);

        assertTrue(io.confirm("go?").toCompletableFuture().join());
        assertFalse(io.confirm("go?").toCompletableFuture().join());
        assertFalse(io.confirm("go?").toCompletableFuture().join());
        assertEquals(1, interrupts.get());
    }

    @Test
    void interactionHooksFireAroundGates() {
        final var calls = new ArrayList<String>();
        final var io = new AnsiShellIO(
                scripted("y", "y", new PromptInterruptException()),
                new Symbols(true),
                () -> {},
                () -> calls.add("start"),
                () -> calls.add("end"),
                stdout,
                stderr);

        assertTrue(io.confirm("go?").toCompletableFuture().join());
        assertEquals(List.of("start", "end"), calls);

        assertEquals(
                ApprovalGate.Result.ALLOW_ONCE,
                io.approvalGate()
                        .approve(new ApprovalGate.Request(
                                ApprovalGate.Origin.PERMISSION, "title", "detail", "bash", Map.of())));
        assertEquals(List.of("start", "end", "start", "end"), calls);

        assertThrows(
                CompletionException.class,
                () -> io.readLine("").toCompletableFuture().join());
        assertEquals(List.of("start", "end", "start", "end"), calls);
    }

    @Test
    void pickReturnsSelectedOptionOrEmptyOnCancel() {
        final var io = new AnsiShellIO(
                scripted("2", "c", "9", new PromptInterruptException()), new Symbols(true), () -> {}, stdout, stderr);

        assertEquals(
                Optional.of("second"),
                io.pick("choose", List.of("first", "second"))
                        .toCompletableFuture()
                        .join());
        assertEquals(
                Optional.empty(),
                io.pick("choose", List.of("first", "second"))
                        .toCompletableFuture()
                        .join());
        assertEquals(
                Optional.empty(),
                io.pick("choose", List.of("first", "second"))
                        .toCompletableFuture()
                        .join());
        assertEquals(
                Optional.empty(),
                io.pick("choose", List.of("first", "second"))
                        .toCompletableFuture()
                        .join());
        assertEquals(
                Optional.empty(),
                io.pick("choose", List.of()).toCompletableFuture().join());
    }

    @Test
    void acpPickerDisplaysChoicesAndDoesNotGrantOnEnter() {
        final var io = new AnsiShellIO(scripted("", "2"), new Symbols(true), () -> {}, stdout, stderr);
        final var choices = List.of("Permit checks (allow_once)", "Do not permit checks (reject_once)", "Cancel");
        assertEquals(
                Optional.empty(),
                io.pickForAcp("peer [ACP] permission - Run checks", choices)
                        .toCompletableFuture()
                        .join());
        assertEquals(
                Optional.of(choices.get(1)),
                io.pickForAcp("peer [ACP] permission - Run checks", choices)
                        .toCompletableFuture()
                        .join());
    }

    @Test
    void approvalGateAcceptsOnceAlwaysAndDenies() {
        final var io = new AnsiShellIO(
                scripted("y", "a", "", new PromptInterruptException()), new Symbols(true), () -> {}, stdout, stderr);
        final var gate = io.approvalGate();

        assertEquals(
                ApprovalGate.Result.ALLOW_ONCE,
                gate.approve(
                        new ApprovalGate.Request(ApprovalGate.Origin.PERMISSION, "title", "detail", "bash", Map.of())));
        assertEquals(
                ApprovalGate.Result.ALLOW_SESSION,
                gate.approve(
                        new ApprovalGate.Request(ApprovalGate.Origin.PERMISSION, "title", "detail", "bash", Map.of())));
        assertEquals(
                ApprovalGate.Result.DENY,
                gate.approve(
                        new ApprovalGate.Request(ApprovalGate.Origin.PERMISSION, "title", "detail", "bash", Map.of())));
        assertEquals(
                ApprovalGate.Result.DENY,
                gate.approve(
                        new ApprovalGate.Request(ApprovalGate.Origin.PERMISSION, "title", "detail", "bash", Map.of())));
    }

    @Test
    void feedbackGateCollectsAnswersAndSupportsRestart() {
        final var io = new AnsiShellIO(scripted("1", "", "2", "c"), new Symbols(true), () -> {}, stdout, stderr);
        final var gate = io.feedbackGate();
        final var question = new Question("q1", "what?", List.of("alpha", "beta"), false);

        final Map<String, Object> answers = gate.ask(List.of(question));

        assertEquals(Map.of("q1", "alpha"), answers);
        assertNull(gate.ask(List.of(question)));
    }

    @Test
    void externalReadLineFailsWithInterruptWithoutCallingHook() {
        final var interrupts = new AtomicInteger();
        final var io = new AnsiShellIO(
                scripted(new PromptInterruptException()),
                new Symbols(true),
                interrupts::incrementAndGet,
                stdout,
                stderr);

        final var error = assertThrows(
                CompletionException.class,
                () -> io.readLine("prompt").toCompletableFuture().join());

        assertInstanceOf(PromptInterruptException.class, error.getCause());
        assertEquals(0, interrupts.get(), "the interrupt handling belongs to the caller for external reads");
    }

    private static Prompt scripted(final Object... script) {
        final Deque<Object> queue = new ArrayDeque<>(List.of(script));
        return promptText -> {
            final var next = queue.poll();
            if (next == null) {
                throw new AssertionError("no scripted input left");
            }
            if (next instanceof Throwable t) {
                throw (PromptInterruptException) t;
            }
            return Optional.of((String) next);
        };
    }

    private final ByteArrayOutputStream stdioOut = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stdioErr = new ByteArrayOutputStream();
    private final Stdout stdout = new Stdout(new PrintStream(stdioOut, true, StandardCharsets.UTF_8));
    private final Stderr stderr = new Stderr(new PrintStream(stdioErr, true, StandardCharsets.UTF_8));
}
