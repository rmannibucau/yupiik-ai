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

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.acp.AcpDelegate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.llm.CodexLoginService;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The single turn execution path shared by every shell: maven-index gating
 * through {@link ShellIO#confirm}, history loading, begin/end turn
 * notifications, busy tracking and the agent loop invocation. Shells only
 * build a {@link TurnRequest} and chain on the returned stage - CLI joins it,
 * TUI chains it on the UI thread. The loop to run is carried by the request
 * (not injected): each session owns its own {@link AgentLoop} so concurrent
 * tabs keep their per-turn state, permissions and metrics apart.
 */
@ApplicationScoped
public class TurnRunner {
    private final MavenRepositoryKnowledgeService mavenKnowledgeService;
    private final ExecutorService executor;
    private final AgentSessionService agentSessionService;
    private final SubagentRegistry subagentRegistry;
    private final CodexLoginService codexLoginService;

    public TurnRunner(
            final MavenRepositoryKnowledgeService mavenKnowledgeService,
            final ExecutorService executor,
            final AgentSessionService agentSessionService,
            final SubagentRegistry subagentRegistry,
            final CodexLoginService codexLoginService) {
        this.mavenKnowledgeService = mavenKnowledgeService;
        this.executor = executor;
        this.agentSessionService = agentSessionService;
        this.subagentRegistry = subagentRegistry;
        this.codexLoginService = codexLoginService;
    }

    public TurnRunner(
            final MavenRepositoryKnowledgeService mavenKnowledgeService,
            final ExecutorService executor,
            final AgentSessionService agentSessionService,
            final SubagentRegistry subagentRegistry) {
        this(mavenKnowledgeService, executor, agentSessionService, subagentRegistry, null);
    }

    public TurnRunner(
            final MavenRepositoryKnowledgeService mavenKnowledgeService,
            final ExecutorService executor,
            final AgentSessionService agentSessionService) {
        this(mavenKnowledgeService, executor, agentSessionService, null, null);
    }

    protected TurnRunner() {
        this.mavenKnowledgeService = null;
        this.executor = null;
        this.agentSessionService = null;
        this.subagentRegistry = null;
        this.codexLoginService = null;
    }

    /**
     * A turn to run: {@code prompt == null} means a resume (re-runs the agent
     * loop on the persisted history without sending any message).
     *
     * @param queuedPrompt a shell-owned queue. Native turns poll between loop iterations;
     *                     ACP submits each queued prompt as a distinct turn on the admitted route.
     */
    public record TurnRequest(
            AgentLoop loop,
            ShellEnv env,
            String sessionId,
            String agentName,
            String prompt,
            Supplier<List<Message>> history,
            BooleanSupplier cancelled,
            Supplier<String> queuedPrompt,
            String turnId) {

        /** Ordinary shells need not supply an explicit turn ID. */
        public TurnRequest(
                final AgentLoop loop,
                final ShellEnv env,
                final String sessionId,
                final String agentName,
                final String prompt,
                final Supplier<List<Message>> history,
                final BooleanSupplier cancelled,
                final Supplier<String> queuedPrompt) {
            this(loop, env, sessionId, agentName, prompt, history, cancelled, queuedPrompt, null);
        }

        public TurnRequest {
            if (turnId != null) {
                if (turnId.isBlank()) {
                    throw new IllegalArgumentException("Explicit turn ID must not be blank");
                }
                if (loop != env.session().runtime().loop()
                        || !Objects.equals(sessionId, env.session().sessionId())) {
                    throw new IllegalArgumentException("Turn loop does not belong to the session runtime");
                }
                if (env.session().runtime().isClosed()) {
                    throw new IllegalStateException("Session is closed");
                }
                if (queuedPrompt != null) {
                    throw new IllegalArgumentException(
                            "Explicit canonical turns require separate requests, not queued prompts");
                }
            }
        }

        public TurnRequest(
                final AgentLoop loop,
                final ShellEnv env,
                final String sessionId,
                final String agentName,
                final String prompt,
                final Supplier<List<Message>> history,
                final BooleanSupplier cancelled) {
            this(loop, env, sessionId, agentName, prompt, history, cancelled, null);
        }
    }

    /**
     * Runs the admitted turn. Returns {@code false} when the native index gate declined the send
     * or the selected ACP delegate reported an unsuccessful turn.
     */
    public CompletionStage<Boolean> submit(final TurnRequest request) {
        final var runtime = request.env().session().runtime();
        final SessionRuntime.TurnAdmission admission;
        try {
            admission = runtime.admitTurn();
        } catch (final IllegalStateException rejected) {
            return CompletableFuture.failedStage(rejected);
        }
        try {
            final var delegate = admission.delegate();
            if (delegate != null && request.prompt() == null) {
                final var message = "Local resume is not available for ACP; send a new prompt instead.";
                request.env().frontend().notice(AgentEvent.Notice.Level.WARN, message);
                admission.close();
                return CompletableFuture.failedStage(new IllegalStateException(message));
            }
            final var run = delegate == null ? mavenKnowledgeService.currentIndex(runtime.workdir()) : null;
            final var result = run == null || !run.inFlight()
                    ? execute(request, runtime, delegate)
                    : request.env()
                            .io()
                            .confirm("maven knowledge index still running (" + run.doneCount() + "/" + run.total()
                                    + ") - send the prompt anyway?")
                            .thenCompose(sendAnyway -> Boolean.TRUE.equals(sendAnyway)
                                    ? execute(request, runtime, null)
                                    : CompletableFuture.completedStage(Boolean.FALSE));
            // Completion of the underlying turn releases the route even if a shell cancels its own waiter.
            final var completion = new CompletableFuture<Boolean>();
            result.whenComplete((ran, failure) -> {
                admission.close();
                if (failure == null) {
                    completion.complete(ran);
                } else {
                    completion.completeExceptionally(failure);
                }
            });
            return completion;
        } catch (final RuntimeException | Error failure) {
            admission.close();
            throw failure;
        }
    }

    private CompletionStage<Boolean> execute(
            final TurnRequest request, final SessionRuntime runtime, final AcpDelegate delegate) {
        if (runtime.isClosed()) {
            return CompletableFuture.failedStage(new IllegalStateException("Session is closed"));
        }
        final var env = request.env();
        final var loop = request.loop();
        // a turn always carries a real probe (a shell with no interrupt flag passes
        // Cancellations.NEVER): asserted here, at the boundary between the shell and the loop
        final var cancelled = Objects.requireNonNull(request.cancelled(), "cancelled");
        final var history = delegate == null ? request.history().get() : null;
        env.frontend().beginTurn();
        env.session().busy(true);
        final var done = new CompletableFuture<Boolean>();
        final Runnable task = () -> {
            final var cancellation = new TurnCancellation(
                    () -> runtime.isClosed() || cancelled.getAsBoolean(), request.sessionId(), delegate == null);
            Throwable failure = null;
            var ran = true;
            try {
                if (delegate == null) {
                    runTurnOrLogin(request, loop, history, cancellation, env);
                } else {
                    ran = runDelegatedTurns(request, delegate, cancellation);
                }
            } catch (final Throwable t) {
                failure = t;
            } finally {
                cancellation.close();
                // an interrupt also stops the sub-agents this session spawned: their probe is
                // latched here, while the flag still reads true - a child polling after the next
                // turn reset it would otherwise never see the cancel
                if (delegate == null && subagentRegistry != null && cancellation.getAsBoolean()) {
                    subagentRegistry.cancelByParentSession(request.sessionId());
                }
                // a mode switch queued while the turn was running is applied now, before the next turn
                // can start: the current turn kept its own mode and permissions throughout
                final var pending = env.session().pendingMode();
                env.session().pendingMode(null);
                if (delegate == null && pending != null && !pending.isBlank() && agentSessionService != null) {
                    try {
                        final var result = agentSessionService.setMode(
                                pending,
                                env.session().sessionId(),
                                env.session().runtime());
                        env.frontend().notice(AgentEvent.Notice.Level.INFO, result.message());
                    } catch (final RuntimeException e) {
                        env.frontend().notice(AgentEvent.Notice.Level.ERROR, "mode switch failed: " + e.getMessage());
                    }
                }
                env.session().busy(false);
                try {
                    env.frontend().endTurn();
                } catch (final RuntimeException | Error endFailure) {
                    if (failure == null) {
                        failure = endFailure;
                    } else if (failure != endFailure) {
                        failure.addSuppressed(endFailure);
                    }
                }
                // completing last so awaiters observe the turn fully finished
                if (failure == null) {
                    done.complete(ran);
                } else {
                    done.completeExceptionally(failure);
                }
            }
        };
        try {
            executor.execute(task);
        } catch (final RuntimeException | Error rejected) {
            env.session().busy(false);
            try {
                env.frontend().endTurn();
            } catch (final RuntimeException | Error cleanup) {
                if (rejected != cleanup) {
                    rejected.addSuppressed(cleanup);
                }
            }
            throw rejected;
        }
        return done;
    }

    private boolean runDelegatedTurns(
            final TurnRequest request, final AcpDelegate delegate, final BooleanSupplier cancellation) {
        final var env = request.env();
        final var queue = request.queuedPrompt();
        var next = new TurnRequest(
                request.loop(),
                env,
                request.sessionId(),
                request.agentName(),
                request.prompt(),
                request.history(),
                cancellation,
                null,
                request.turnId());
        var success = true;
        RuntimeException failure = null;
        while (true) {
            try {
                success &= delegate.run(next, cancellation);
            } catch (final RuntimeException e) {
                // Never retry a failed send. Each queued prompt was separately requested by the user.
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
            final var prompt = queue == null || cancellation.getAsBoolean() ? null : queue.get();
            if (prompt == null) {
                break;
            }
            env.frontend().endTurn();
            env.frontend().beginTurn();
            next = new TurnRequest(
                    request.loop(),
                    env,
                    request.sessionId(),
                    request.agentName(),
                    prompt,
                    request.history(),
                    cancellation);
        }
        if (failure != null) {
            throw failure;
        }
        return success;
    }

    /** A scoped watcher wakes blocking tools as well as code which polls the turn probe. */
    private final class TurnCancellation implements BooleanSupplier, AutoCloseable {
        private final BooleanSupplier source;
        private final Thread worker = Thread.currentThread();
        private final boolean nativeTurn;
        private final AtomicBoolean latched = new AtomicBoolean();
        private final CountDownLatch finished = new CountDownLatch(1);
        private final Thread watcher;

        private TurnCancellation(final BooleanSupplier source, final String sessionId, final boolean nativeTurn) {
            this.source = source;
            this.nativeTurn = nativeTurn;
            watcher = Thread.ofVirtual().name("turn-cancellation").start(() -> {
                try {
                    while (!finished.await(50, TimeUnit.MILLISECONDS)) {
                        if (getAsBoolean()) {
                            if (nativeTurn && subagentRegistry != null) {
                                subagentRegistry.cancelByParentSession(sessionId);
                            }
                            worker.interrupt();
                            return;
                        }
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        @Override
        public boolean getAsBoolean() {
            if (source.getAsBoolean() || !nativeTurn && worker.isInterrupted()) {
                latched.set(true);
            }
            return latched.get();
        }

        @Override
        public void close() {
            finished.countDown();
            var interrupted = Thread.interrupted();
            // Join before returning the worker to its executor: a late watcher must never
            // interrupt another task, nor interrupt the endTurn/next-turn callbacks.
            while (watcher.isAlive()) {
                try {
                    watcher.join();
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted && !latched.get()) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Runs a turn, auto-completing the interactive Codex login on first use and retrying once. */
    private void runTurnOrLogin(
            final TurnRequest request,
            final AgentLoop loop,
            final List<Message> history,
            final BooleanSupplier cancelled,
            final ShellEnv env) {
        var codexRetried = false;
        while (true) {
            try {
                runTurnBody(request, loop, history, cancelled);
                return;
            } catch (final CodexNotAuthenticatedException notAuthed) {
                if (codexRetried || codexLoginService == null) {
                    throw notAuthed;
                }
                codexRetried = true;
                codexLoginService.signIn(
                        notAuthed.provider(),
                        false,
                        url -> {
                            env.frontend().openExternalUrl(url);
                            env.frontend()
                                    .transcript("Sign in to use this Codex provider: authorize at\n\n<" + url
                                            + ">\n\nWaiting for authorization; you can close the tab when done...");
                        },
                        _ -> cancelled.getAsBoolean());
                // login completed: retry the turn body once
            }
        }
    }

    /** The raw agent-loop invocation for one turn (prompt or resume). */
    private void runTurnBody(
            final TurnRequest request,
            final AgentLoop loop,
            final List<Message> history,
            final BooleanSupplier cancelled)
            throws CodexNotAuthenticatedException {
        if (request.prompt() == null) {
            if (request.turnId() == null) {
                loop.resume(request.agentName(), request.sessionId(), history, cancelled, request.queuedPrompt());
            } else {
                loop.resume(
                        request.agentName(),
                        request.sessionId(),
                        history,
                        cancelled,
                        request.queuedPrompt(),
                        null,
                        request.turnId());
            }
        } else {
            if (request.turnId() == null) {
                loop.run(
                        request.prompt(),
                        request.agentName(),
                        request.sessionId(),
                        history,
                        cancelled,
                        request.queuedPrompt());
            } else {
                loop.run(
                        request.prompt(),
                        request.agentName(),
                        request.sessionId(),
                        history,
                        cancelled,
                        request.queuedPrompt(),
                        null,
                        request.turnId());
            }
        }
    }
}
