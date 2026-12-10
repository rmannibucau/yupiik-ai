/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts.RejectionReason.ADMISSION_DENIED;
import static io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts.RejectionReason.AUTHORIZATION_LOST;
import static io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts.RejectionReason.FOREGROUND_BUSY;
import static io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts.RejectionReason.SIDE_TARGET_UNAVAILABLE;
import static io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts.Result.rejected;

import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Explicit human one-turn web entry. Construction/receipt inspection never resolves the runtime.
 * Parent composition supplies an optional lazy runtime lookup and owns its container handles and
 * shutdown. Do not inject/resolve providers when constructing management endpoints or reading pages.
 */
public final class BestieForegroundChat {
    private final BestieForegroundReceipts receipts;
    private final Supplier<Runtime> runtime;
    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private final Semaphore turns = new Semaphore(32);

    private record Active(
            BestieForegroundFrontend.Attachment attachment,
            BestieForegroundCommand.Conf input,
            String owner,
            BestieForegroundShell shell) {}

    public BestieForegroundChat(final BestieForegroundReceipts receipts, final Supplier<Runtime> runtime) {
        this.receipts = Objects.requireNonNull(receipts);
        this.runtime = Objects.requireNonNull(runtime);
    }

    /** Borrowed production authorities, never constructed from HTTP arguments. */
    public record Runtime(
            BestieForegroundFrontend frontend, BestieForegroundCommand.EntryAuthority entry, Runnable release)
            implements AutoCloseable {
        public Runtime {
            Objects.requireNonNull(frontend);
            Objects.requireNonNull(entry);
            Objects.requireNonNull(release);
        }

        @Override
        public void close() {
            release.run();
        }
    }

    /** Blocking one-turn operation; mount and GET must never call it. Retries use the identical ID/input. */
    public BestieForegroundReceipts.Result send(final String requestId, final BestieForegroundCommand.Conf input) {
        return send(requestId, input, () -> true);
    }

    public BestieForegroundReceipts.Result send(
            final String requestId, final BestieForegroundCommand.Conf input, final BooleanSupplier authorized) {
        return send(requestId, input, null, authorized);
    }

    /** Owner is a server-derived authentication binding, never a payload field. */
    public BestieForegroundReceipts.Result send(
            final String requestId,
            final BestieForegroundCommand.Conf input,
            final String owner,
            final BooleanSupplier authorized) {
        Objects.requireNonNull(authorized);
        return receipts.execute(requestId, input, () -> {
            if (!authorized.getAsBoolean()) {
                return rejected(requestId, AUTHORIZATION_LOST);
            }
            if (input.prompt() != null
                    && (input.prompt().equals("/btw")
                            || input.prompt().startsWith("/btw ")
                            || input.prompt().equals("/btw-cancel"))) {
                return side(requestId, input, owner, authorized);
            }
            if (!turns.tryAcquire()) {
                return rejected(requestId, FOREGROUND_BUSY);
            }
            try {
                return turn(requestId, input, owner, authorized);
            } finally {
                turns.release();
            }
        });
    }

    public Map<String, Object> feedback(final String requestId, final String owner) {
        final var retained = active.get("request:" + requestId);
        return retained == null || owner == null || !owner.equals(retained.owner())
                ? Map.of("status", "unavailable")
                : retained.shell().feedback();
    }

    public boolean answer(final String requestId, final String owner, final String challengeId, final String answer) {
        final var retained = active.get("request:" + requestId);
        return retained != null
                && owner != null
                && owner.equals(retained.owner())
                && retained.shell().answer(challengeId, answer);
    }

    /** Model-free durable receipt inspection, including before optional runtime availability. */
    public BestieForegroundReceipts.Result inspect(final String requestId, final BestieForegroundCommand.Conf input) {
        return receipts.inspect(requestId, input);
    }

    /** Explicit human side question/cancellation: resume targets the live session or request:<main-ID>.
     * Neither path resolves a backend, queues ordinary input, replaces the pin or replays model work.
     */
    private BestieForegroundReceipts.Result side(
            final String requestId,
            final BestieForegroundCommand.Conf input,
            final String owner,
            final BooleanSupplier authorized) {
        final var retained = input.resume() == null ? null : active.get(input.resume());
        // Legacy direct callers can share a null owner; HTTP always supplies a capability binding.
        if (retained == null
                || !Objects.equals(owner, retained.owner())
                || input.remember() != null
                || !Objects.equals(input.project(), retained.input().project())
                || !Objects.equals(input.workingDir(), retained.input().workingDir())
                || !Objects.equals(input.provider(), retained.input().provider())
                || !Objects.equals(input.model(), retained.input().model())
                || !Objects.equals(input.profile(), retained.input().profile())) {
            return rejected(requestId, SIDE_TARGET_UNAVAILABLE);
        }
        try {
            if (input.prompt().equals("/btw-cancel")) {
                retained.attachment().cancelBtw();
                return new BestieForegroundReceipts.Result(
                        requestId, "complete", retained.attachment().id(), List.of());
            }
            final var answer = retained.attachment()
                    .ask(input.prompt().substring(4).strip(), () -> !authorized.getAsBoolean())
                    .toCompletableFuture()
                    .join();
            if (!authorized.getAsBoolean()) {
                return new BestieForegroundReceipts.Result(
                        requestId, "uncertain", retained.attachment().id(), List.of());
            }
            return new BestieForegroundReceipts.Result(
                    requestId, "complete", retained.attachment().id(), List.of(answer.text()));
        } catch (final RuntimeException failure) {
            return new BestieForegroundReceipts.Result(
                    requestId, "uncertain", retained.attachment().id(), List.of());
        }
    }

    private BestieForegroundReceipts.Result turn(
            final String requestId,
            final BestieForegroundCommand.Conf input,
            final String owner,
            final BooleanSupplier authorized) {
        try (final var backend = Objects.requireNonNull(runtime.get(), "Foreground runtime unavailable")) {
            return turn(requestId, input, backend, owner, authorized);
        }
    }

    private BestieForegroundReceipts.Result turn(
            final String requestId,
            final BestieForegroundCommand.Conf input,
            final Runtime backend,
            final String owner,
            final BooleanSupplier authorized) {
        final BestieForegroundCommand.Entry trusted;
        try {
            trusted = Objects.requireNonNull(backend.entry().resolve(input));
        } catch (final IllegalArgumentException | SecurityException invalid) {
            return rejected(requestId, ADMISSION_DENIED);
        }
        if (!authorized.getAsBoolean()) {
            return rejected(requestId, AUTHORIZATION_LOST);
        }
        final var turnThread = Thread.currentThread();
        final var shell = new BestieForegroundShell(
                () -> owner != null && authorized.getAsBoolean() && !turnThread.isInterrupted());
        String sessionId = "";
        try (final var attachment = backend.frontend().open(trusted.admission(), input.resume(), shell, shell)) {
            // Use only the trusted admission; CLI Entry's terminal frontend/IO must not be used on HTTP.
            sessionId = attachment.id();
            final var retained = new Active(attachment, input, owner, shell);
            active.put("request:" + requestId, retained);
            active.put(sessionId, retained);
            try {
                final var sent = attachment
                        .submit(
                                input.prompt(),
                                () -> !authorized.getAsBoolean()
                                        || Thread.currentThread().isInterrupted())
                        .toCompletableFuture()
                        .join();
                return new BestieForegroundReceipts.Result(
                        requestId,
                        Boolean.TRUE.equals(sent) ? "complete" : "not-sent",
                        sessionId,
                        Boolean.TRUE.equals(sent) ? shell.assistantTexts() : List.of());
            } finally {
                shell.closeFeedback();
                active.remove("request:" + requestId, retained);
                active.remove(sessionId, retained);
            }
        } catch (final RuntimeException failure) {
            // Includes close failure: preserve ownership fence, never infer that a failed response was unbilled.
            return new BestieForegroundReceipts.Result(requestId, "uncertain", sessionId, List.of());
        } finally {
            shell.closeFeedback();
        }
    }
}
