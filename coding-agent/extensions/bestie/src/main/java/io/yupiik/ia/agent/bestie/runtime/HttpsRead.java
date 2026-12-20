/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Owner-approved, safe-to-abandon GET. No worker-controlled request fields. */
final class HttpsRead implements AutoCloseable {
    static final String CONTRACT = "https-read";
    static final String BINARY = "/bestie/https-read";
    private static final Pattern HOST = Pattern.compile("[a-z0-9.-]+[.][a-z]+");

    private final ReentrantLock lock = new ReentrantLock();
    private final Set<CompletableFuture<?>> active = new HashSet<>();
    private boolean closed;

    static boolean allowed(final String url, final List<String> domains) {
        if (url == null || url.length() > 4096) {
            return false;
        }
        try {
            final var uri = URI.create(url);
            final var host = uri.getHost();
            return "https".equals(uri.getScheme())
                    && host != null
                    && HOST.matcher(host).matches()
                    && (host.equals(uri.getRawAuthority()) || (host + ":443").equals(uri.getRawAuthority()))
                    && uri.getRawFragment() == null
                    && List.of(host + ":443").equals(domains);
        } catch (final IllegalArgumentException invalid) {
            return false;
        }
    }

    String get(
            final HttpClient client,
            final String url,
            final String token,
            final Runnable checkAuthority,
            final long authorityCheckMillis,
            final int seconds,
            final int bytes) {
        if (Thread.currentThread().isInterrupted() || seconds <= 0 || bytes < 0) {
            return null;
        }
        // The caller already combines the global and per-tool limits. An int in seconds fits in a long in nanos.
        final var timeout = Duration.ofSeconds(seconds);
        final var limit = Math.min(bytes, WorkerCustomToolProtocol.MAX_RESULT_BYTES);
        final var interval = MILLISECONDS.toNanos(Math.max(1, authorityCheckMillis));
        final HttpRequest request;
        try {
            final var target = URI.create(url);
            if (!"https".equals(target.getScheme())) {
                return null;
            }
            final var builder = HttpRequest.newBuilder(target).GET().timeout(timeout);
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
            request = builder.build();
        } catch (final IllegalArgumentException invalid) {
            return null;
        }
        checkAuthority.run();
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }

        final var timeoutNanos = timeout.toNanos();
        final var start = System.nanoTime();
        final var exchange = start(client, request, limit);
        if (exchange == null) {
            return null;
        }
        try {
            // The future completes after the bounded body, unlike a request timeout that may end at headers.
            while (!Thread.currentThread().isInterrupted()) {
                final var remaining = timeoutNanos - (System.nanoTime() - start);
                if (remaining <= 0) {
                    return null;
                }
                final HttpResponse<byte[]> response;
                try {
                    response = exchange.get(Math.min(remaining, interval), NANOSECONDS);
                } catch (final TimeoutException waiting) {
                    if (System.nanoTime() - start >= timeoutNanos) {
                        return null;
                    }
                    checkAuthority.run();
                    continue;
                } catch (final ExecutionException | CancellationException unavailable) {
                    return null;
                }
                if (response.statusCode() != 200
                        || System.nanoTime() - start >= timeoutNanos
                        || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                final var text = new String(response.body(), StandardCharsets.UTF_8);
                return token != null && text.contains(token) ? null : text;
            }
            return null;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            // Cancel only this exchange, never the shared client or a dependent future.
            exchange.cancel(true);
            lock.lock();
            try {
                active.remove(exchange);
            } finally {
                lock.unlock();
            }
        }
    }

    private CompletableFuture<HttpResponse<byte[]>> start(
            final HttpClient client, final HttpRequest request, final long limit) {
        lock.lock();
        try {
            if (closed || Thread.currentThread().isInterrupted()) {
                return null;
            }
            final var exchange = client.sendAsync(
                    request,
                    info -> HttpResponse.BodySubscribers.limiting(
                            HttpResponse.BodySubscribers.ofByteArray(), info.statusCode() == 200 ? limit : 0));
            active.add(exchange);
            return exchange;
        } catch (final RuntimeException unavailable) {
            return null;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        final List<CompletableFuture<?>> pending;
        lock.lock();
        try {
            closed = true;
            pending = List.copyOf(active);
            active.clear();
        } finally {
            lock.unlock();
        }
        pending.forEach(exchange -> exchange.cancel(true));
    }
}
