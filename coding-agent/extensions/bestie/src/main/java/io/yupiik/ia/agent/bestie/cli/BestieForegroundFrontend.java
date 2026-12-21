/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundResources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellSession;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Trusted frontend facade. Opening is model-free; only explicit human submit dispatches a turn. */
public final class BestieForegroundFrontend {
    private final BestieForegroundSessions sessions;
    private final TurnRunner turns;
    private final SessionStore store;
    private final BestieForegroundResources resources;
    private final BtwAnswerer answerer;
    private final SubagentSessionHook children;
    private final JsonMapper mapper;

    public BestieForegroundFrontend(
            final BestieForegroundSessions sessions,
            final TurnRunner turns,
            final SessionStore store,
            final BestieForegroundResources resources,
            final BtwAnswerer answerer,
            final SubagentSessionHook children) {
        this(sessions, turns, store, resources, answerer, children, null);
    }

    public BestieForegroundFrontend(
            final BestieForegroundSessions sessions,
            final TurnRunner turns,
            final SessionStore store,
            final BestieForegroundResources resources,
            final BtwAnswerer answerer,
            final SubagentSessionHook children,
            final JsonMapper mapper) {
        this.sessions = Objects.requireNonNull(sessions);
        this.turns = Objects.requireNonNull(turns);
        this.store = Objects.requireNonNull(store);
        this.resources = resources;
        this.answerer = answerer;
        this.children = children;
        this.mapper = mapper;
    }

    /** Inputs come from authenticated entry authority. A null setup is not eligible for inferred learning. */
    public record Admission(
            LearningSources.Setup setup,
            BestieForegroundSessions.Selection selection,
            BestieKnowledgeService.HumanInstruction remember) {
        public Admission {
            Objects.requireNonNull(selection);
        }
    }

    public Attachment open(
            final Admission admission, final String resume, final ShellFrontend frontend, final ShellIO io) {
        if (resume != null && admission.remember() != null) {
            throw new IllegalArgumentException(
                    "Resume cannot restore or introduce a human directive; use idle refresh");
        }
        final var session = resume == null
                ? sessions.openNew(admission.setup(), admission.selection(), admission.remember())
                : sessions.resume(resume, admission.selection());
        try {
            return new Attachment(session, frontend, io);
        } catch (final RuntimeException | Error failure) {
            try {
                session.close();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public final class Attachment implements AutoCloseable {
        private final BestieForegroundSessions.Session session;
        private final ShellEnv env;
        private final ReentrantLock lock = new ReentrantLock();
        private boolean busy;
        private volatile boolean closed;
        private boolean sideBusy;
        private AtomicBoolean sideCancellation;
        private Runnable pendingMain;

        private Attachment(
                final BestieForegroundSessions.Session session, final ShellFrontend frontend, final ShellIO io) {
            this.session = session;
            env = new ShellEnv(
                    Objects.requireNonNull(frontend),
                    Objects.requireNonNull(io),
                    new ShellSession().sessionId(session.id()),
                    new ConversationTranscript(mapper));
        }

        public String id() {
            return session.id();
        }

        /** Invoke on the authenticated input thread for this prompt only, not for replay or queued input. */
        public CompletionStage<Boolean> submit(final String prompt, final BooleanSupplier cancelled) {
            Objects.requireNonNull(cancelled);
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException("An explicit human prompt is required");
            }
            if (prompt.equals("/btw") || prompt.startsWith("/btw ")) {
                return ask(prompt.substring(4).strip(), cancelled).thenApply(answer -> {
                    env.frontend().transcript(answer.text());
                    return true;
                });
            }
            lock.lock();
            try {
                if (closed || busy || sideBusy) {
                    throw new IllegalStateException("Foreground attachment is closed or busy");
                }
                busy = true;
                try {
                    final var turn = session.beginTurn();
                    final var runtime = turn.runtime();
                    env.session().runtime(runtime);
                    runtime.permissions().setGate(env.io().approvalGate());
                    runtime.feedback().setGate(env.io().feedbackGate());
                    final var history = store.load(session.id());
                    final var result = new CompletableFuture<Boolean>();
                    turns.submit(new TurnRunner.TurnRequest(
                                    runtime.loop(),
                                    env,
                                    session.id(),
                                    null,
                                    prompt,
                                    () -> history,
                                    () -> closed || cancelled.getAsBoolean(),
                                    null,
                                    turn.knowledge()))
                            .whenComplete((sent, failure) -> complete(turn, sent, failure, result, history.size()));
                    return result.minimalCompletionStage();
                } catch (final RuntimeException | Error failure) {
                    busy = false;
                    closeAfterFailure(failure);
                    throw failure;
                }
            } finally {
                lock.unlock();
            }
        }

        /** Only explicit human input may call this path, even when the main input is busy. */
        public CompletionStage<BtwAnswerer.BtwAnswer> ask(final String question, final BooleanSupplier cancelled) {
            Objects.requireNonNull(cancelled);
            if (question == null || question.isBlank() || question.length() > 16384) {
                throw new IllegalArgumentException("An explicit bounded BTW question is required");
            }
            lock.lock();
            try {
                if (closed || sideBusy) {
                    throw new IllegalStateException("Foreground side question is closed or busy");
                }
                if (resources == null || answerer == null || children == null) {
                    throw new IllegalStateException("unsupported-capability: canonical foreground BTW");
                }
                final var side = session.beginSideQuestion(children);
                sideBusy = true;
                final var cancellation = new AtomicBoolean();
                sideCancellation = cancellation;
                final var result = new CompletableFuture<BtwAnswerer.BtwAnswer>();
                try {
                    resources
                            .askSideQuestion(
                                    session.id(),
                                    side,
                                    answerer,
                                    question,
                                    () -> closed || cancellation.get() || cancelled.getAsBoolean())
                            .whenComplete((answer, failure) -> finishSide(side, answer, failure, result));
                } catch (final RuntimeException | Error failure) {
                    finishSide(side, null, failure, result);
                }
                return result.minimalCompletionStage();
            } finally {
                lock.unlock();
            }
        }

        /** Cancellation fences this auxiliary operation only; it never cancels the main loop. */
        public void cancelBtw() {
            lock.lock();
            try {
                if (sideCancellation != null) {
                    sideCancellation.set(true);
                }
            } finally {
                lock.unlock();
            }
        }

        private void finishSide(
                final BestieForegroundSessions.SideQuestion side,
                final BtwAnswerer.BtwAnswer answer,
                final Throwable failure,
                final CompletableFuture<BtwAnswerer.BtwAnswer> result) {
            lock.lock();
            try {
                Throwable problem = failure;
                try {
                    session.finishSideQuestion(side);
                } catch (final RuntimeException | Error termination) {
                    if (problem == null) {
                        problem = termination;
                    } else {
                        problem.addSuppressed(termination);
                    }
                    // Retain the side's debt without cancelling a still-running main turn.
                    // Its eventual completion/attachment close must independently prove drainage.
                }
                sideBusy = false;
                sideCancellation = null;
                if (problem == null) {
                    result.complete(answer);
                } else {
                    result.completeExceptionally(problem);
                }
                if (pendingMain != null) {
                    final var completion = pendingMain;
                    pendingMain = null;
                    completion.run();
                }
            } finally {
                lock.unlock();
            }
        }

        private void complete(
                final BestieForegroundSessions.Turn turn,
                final Boolean sent,
                final Throwable failure,
                final CompletableFuture<Boolean> result,
                final int previous) {
            lock.lock();
            try {
                if (sideBusy) {
                    pendingMain = () -> complete(turn, sent, failure, result, previous);
                    return;
                }
                Throwable problem = failure;
                var turnFinished = false;
                try {
                    session.finishTurnOrClose(turn); // Independent trusted verifier, not inference from this callback.
                    turnFinished = true;
                    if (problem == null && Boolean.TRUE.equals(sent)) {
                        final var messages = store.load(session.id());
                        for (var i = previous; i < messages.size(); i++) {
                            final var message = messages.get(i);
                            if ("assistant".equals(message.role())
                                    && message.content() instanceof String text
                                    && (message.toolCalls() == null
                                            || message.toolCalls().isEmpty())) {
                                env.frontend().transcript(text);
                            }
                        }
                    }
                } catch (final RuntimeException | Error termination) {
                    if (problem == null) {
                        problem = termination;
                    } else {
                        problem.addSuppressed(termination);
                    }
                }
                busy = false;
                if (problem == null) {
                    result.complete(sent);
                } else {
                    if (turnFinished) {
                        closeAfterFailure(problem);
                    } else {
                        // finishTurnOrClose owns fail-closed cleanup, including validation failures.
                        // Detach here, but leave a later explicit Session.close free to retry debt.
                        closed = true;
                        env.session().runtime(null);
                    }
                    result.completeExceptionally(problem);
                }
            } finally {
                lock.unlock();
            }
        }

        public void refresh(final Admission admission) {
            lock.lock();
            try {
                if (closed || busy || sideBusy) {
                    throw new IllegalStateException("Foreground attachment is closed or busy");
                }
                session.refresh(admission.selection(), admission.remember());
                env.session().runtime(null);
            } finally {
                lock.unlock();
            }
        }

        private void closeAfterFailure(final Throwable failure) {
            try {
                close();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (!closed) {
                    closed = true;
                    session.close();
                    env.session().runtime(null);
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
