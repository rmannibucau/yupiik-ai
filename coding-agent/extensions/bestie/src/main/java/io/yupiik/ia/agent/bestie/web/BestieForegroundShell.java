/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.question.Question;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** One-turn response collector with bounded task feedback; general tool approvals remain denied. */
public final class BestieForegroundShell implements ShellFrontend, ShellIO {
    private static final int MAX_TEXT = 1024 * 1024;
    private final List<String> texts = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final BooleanSupplier authorized;
    private Challenge pending;
    private String answer;
    private boolean closed;
    private boolean waiting;
    private int challenges;
    private int characters;

    public BestieForegroundShell() {
        this(() -> false);
    }

    public BestieForegroundShell(final BooleanSupplier authorized) {
        this.authorized = Objects.requireNonNull(authorized);
    }

    private record Challenge(String id, Question question, long deadline) {}

    /** Model-free snapshot; the opaque challenge is scoped to this one live turn. */
    public Map<String, Object> feedback() {
        lock.lock();
        try {
            if (!live()) {
                return Map.of("status", "idle");
            }
            return Map.of(
                    "status", "pending",
                    "challengeId", pending.id(),
                    "prompt", pending.question().prompt(),
                    "options", pending.question().options(),
                    "expiresInMillis",
                            Math.max(0, TimeUnit.NANOSECONDS.toMillis(pending.deadline() - System.nanoTime())));
        } finally {
            lock.unlock();
        }
    }

    /** Atomic single-use answer. A stale/foreign answer cannot authorize a later question. */
    public boolean answer(final String challengeId, final String value) {
        lock.lock();
        try {
            if (!live() || !pending.id().equals(challengeId) || !("Confirm".equals(value) || "Cancel".equals(value))) {
                return false;
            }
            answer = value;
            pending = null;
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public void closeFeedback() {
        lock.lock();
        try {
            closed = true;
            pending = null;
            answer = null;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private boolean live() {
        if (closed || !authorized.getAsBoolean()) {
            closed = true;
            pending = null;
            answer = null;
            changed.signalAll();
            return false;
        }
        if (pending != null && System.nanoTime() - pending.deadline() >= 0) {
            pending = null;
            changed.signalAll();
        }
        return pending != null;
    }

    private Map<String, Object> ask(final List<Question> questions) {
        // Only the existing immutable BestieTaskTool confirmation shape is supported.
        if (questions == null || questions.size() != 1) {
            return Map.of();
        }
        final var question = questions.getFirst();
        if (question == null
                || question.id() == null
                || !question.id().startsWith("bestie-task-")
                || question.id().length() > 128
                || question.multiple()
                || !List.of("Confirm", "Cancel").equals(question.options())
                || question.prompt() == null
                || question.prompt().length() > 65536) {
            return Map.of();
        }
        lock.lock();
        try {
            live();
            if (closed || waiting || challenges >= 16) {
                return Map.of();
            }
            waiting = true;
            challenges++;
            final var challenge = new Challenge(
                    UUID.randomUUID().toString(),
                    new Question(question.id(), question.prompt(), List.copyOf(question.options()), false),
                    System.nanoTime() + TimeUnit.MINUTES.toNanos(2));
            pending = challenge;
            answer = null;
            while (live()) {
                changed.await(100, TimeUnit.MILLISECONDS);
            }
            final var result = !closed && authorized.getAsBoolean() && "Confirm".equals(answer)
                    ? Map.<String, Object>of(question.id(), "Confirm")
                    : Map.<String, Object>of();
            answer = null;
            waiting = false;
            return result;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            closed = true;
            pending = null;
            answer = null;
            waiting = false;
            return Map.of();
        } finally {
            lock.unlock();
        }
    }

    public List<String> assistantTexts() {
        lock.lock();
        try {
            return List.copyOf(texts);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void transcript(final String markdown) {
        lock.lock();
        try {
            if (markdown == null || markdown.length() > MAX_TEXT - characters || texts.size() >= 4096) {
                throw new IllegalStateException("Foreground response exceeds bound");
            }
            texts.add(markdown);
            characters += markdown.length();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void status(final String message) {}

    @Override
    public void notice(final AgentEvent.Notice.Level level, final String message) {}

    @Override
    public void error(final String message) {}

    @Override
    public void showThinking(final boolean value) {}

    @Override
    public void showToolOutput(final ToolOutputVisibility value) {}

    @Override
    public CompletionStage<Optional<String>> readLine(final String prompt) {
        return completedFuture(Optional.empty());
    }

    @Override
    public CompletionStage<Boolean> confirm(final String question) {
        return completedFuture(false);
    }

    @Override
    public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
        return completedFuture(Optional.empty());
    }

    @Override
    public ApprovalGate approvalGate() {
        return request -> ApprovalGate.Result.DENY;
    }

    @Override
    public FeedbackGate feedbackGate() {
        return this::ask;
    }
}
