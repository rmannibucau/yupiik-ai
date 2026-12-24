/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Process-local owner challenge, never a model tool or a persisted password mailbox. */
@ApplicationScoped
public class BestieVaultPrompts implements VaultUnlock.HiddenInput, AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private Duration timeout;
    private CompletableFuture<char[]> pending;
    private Challenge challenge;
    private boolean closed;

    public record Challenge(String id, String purpose) {}

    public BestieVaultPrompts() {
        timeout = Duration.ofMinutes(5);
    }

    public static BestieVaultPrompts expiring(final Duration timeout) {
        Objects.requireNonNull(timeout);
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid vault input timeout");
        }
        final var prompts = new BestieVaultPrompts();
        prompts.timeout = timeout;
        return prompts;
    }

    @Override
    public CompletionStage<char[]> request(final VaultUnlock.Purpose purpose) {
        lock.lock();
        try {
            if (closed || pending != null) {
                return CompletableFuture.failedFuture(new IllegalStateException("Vault input unavailable"));
            }
            challenge = new Challenge(UUID.randomUUID().toString(), purpose.name());
            pending = new CompletableFuture<>();
            final var requested = pending;
            // Publish completion only after the challenge has been retired.
            return requested
                    .orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS)
                    .whenComplete((value, failure) -> {
                        lock.lock();
                        try {
                            if (pending == requested) {
                                pending = null;
                                challenge = null;
                            }
                        } finally {
                            lock.unlock();
                        }
                    })
                    .copy();
        } finally {
            lock.unlock();
        }
    }

    public Challenge challenge() {
        lock.lock();
        try {
            return challenge;
        } finally {
            lock.unlock();
        }
    }

    /** Only an authenticated owner endpoint may call this. Null cancels; no password is retained. */
    public void answer(final String id, final char[] password) {
        final CompletableFuture<char[]> target;
        lock.lock();
        try {
            if (closed
                    || pending == null
                    || challenge == null
                    || !challenge.id().equals(id)) {
                if (password != null) {
                    Arrays.fill(password, '\0');
                }
                throw new SecurityException("Vault challenge is no longer available");
            }
            target = pending;
            pending = null;
            challenge = null;
        } finally {
            lock.unlock();
        }
        if (password == null) {
            if (!target.completeExceptionally(
                    new java.util.concurrent.CancellationException("Vault input cancelled"))) {
                throw new SecurityException("Vault challenge is no longer available");
            }
        } else if (!target.complete(password)) {
            Arrays.fill(password, '\0');
            throw new SecurityException("Vault challenge is no longer available");
        }
    }

    public void cancel() {
        final CompletableFuture<char[]> target;
        lock.lock();
        try {
            target = pending;
            pending = null;
            challenge = null;
        } finally {
            lock.unlock();
        }
        if (target != null) {
            target.completeExceptionally(new java.util.concurrent.CancellationException("Vault input cancelled"));
        }
    }

    @Override
    @Destroy
    public void close() {
        lock.lock();
        try {
            closed = true;
        } finally {
            lock.unlock();
        }
        cancel();
    }
}
