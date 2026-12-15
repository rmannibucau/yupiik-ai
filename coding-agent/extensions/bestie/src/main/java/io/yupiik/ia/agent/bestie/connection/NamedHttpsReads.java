/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.connection;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;

/** Standalone status-only reads. Construction and lifecycle belong to trusted code, not the caller of {@link #read(String)}. */
public final class NamedHttpsReads implements AutoCloseable {
    private static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private final Map<String, Operation> operations;
    private final HttpClient client;

    public NamedHttpsReads(final Map<String, Operation> operations) {
        this(operations, null);
    }

    NamedHttpsReads(final Map<String, Operation> operations, final TrustManager[] trustManagers) {
        if (operations == null || operations.isEmpty() || operations.size() > 32) {
            throw invalidConfiguration();
        }
        final var copy = new HashMap<String, Operation>();
        operations.forEach((name, operation) -> {
            if (name == null || !name.matches("[a-z][a-z0-9-]{0,63}") || operation == null) {
                throw invalidConfiguration();
            }
            copy.put(name, operation);
        });
        this.operations = Map.copyOf(copy);
        try {
            final var tls = SSLContext.getInstance("TLS");
            tls.init(new KeyManager[0], trustManagers, null);
            final var parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            client = HttpClient.newBuilder()
                    .sslContext(tls)
                    .sslParameters(parameters)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(MAX_TIMEOUT)
                    .build();
        } catch (final GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("Cannot initialize managed HTTPS client");
        }
    }

    public Outcome read(final String name) {
        return read(name, () -> {});
    }

    Outcome read(final String name, final Runnable started) {
        final long start = System.nanoTime();
        final var operation = name == null || name.length() > 64 ? null : operations.get(name);
        if (operation == null) {
            return Outcome.UNKNOWN_OPERATION;
        }
        if (Thread.currentThread().isInterrupted()) {
            return Outcome.CANCELLED;
        }

        final long timeout = operation.timeout().toNanos();
        final var rejection = new AtomicReference<Outcome>();
        CompletableFuture<HttpResponse<Void>> exchange = null;
        try {
            final var request = HttpRequest.newBuilder(operation.target())
                    .timeout(operation.timeout())
                    .GET()
                    .build();
            if (timeout - (System.nanoTime() - start) <= 0) {
                return Outcome.TIMED_OUT;
            }
            exchange = client.sendAsync(request, response -> {
                final var denied = classify(response.statusCode());
                rejection.set(denied);
                return new DiscardBody(operation.maxBodyBytes(), rejection, denied);
            });
            started.run();
            final long remaining = timeout - (System.nanoTime() - start);
            if (remaining <= 0) {
                return Outcome.TIMED_OUT;
            }
            exchange.get(remaining, NANOSECONDS);
            if (Thread.currentThread().isInterrupted()) {
                return Outcome.CANCELLED;
            }
            if (System.nanoTime() - start >= timeout) {
                return Outcome.TIMED_OUT;
            }
            final var refused = rejection.get();
            return refused == null ? Outcome.SUCCEEDED : refused;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.CANCELLED;
        } catch (final TimeoutException e) {
            return Outcome.TIMED_OUT;
        } catch (final ExecutionException e) {
            final var refused = rejection.get();
            if (refused != null) {
                return refused;
            }
            return e.getCause() instanceof HttpTimeoutException ? Outcome.TIMED_OUT : Outcome.FAILED;
        } catch (final RuntimeException e) {
            return Outcome.FAILED;
        } finally {
            if (exchange != null && !exchange.isDone()) {
                exchange.cancel(true);
            }
        }
    }

    @Override
    public void close() {
        // Request shutdown without waiting indefinitely or claiming resource drainage.
        client.shutdownNow();
    }

    boolean awaitTermination() {
        try {
            return client.awaitTermination(Duration.ofSeconds(1));
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Outcome classify(final int status) {
        if (status >= 200 && status < 300) {
            return null;
        }
        return status >= 300 && status < 400 ? Outcome.REDIRECT_DENIED : Outcome.RESPONSE_DENIED;
    }

    private static IllegalArgumentException invalidConfiguration() {
        return new IllegalArgumentException("Invalid managed HTTPS operation configuration");
    }

    public enum Outcome {
        SUCCEEDED,
        UNKNOWN_OPERATION,
        REDIRECT_DENIED,
        RESPONSE_DENIED,
        BODY_LIMIT_EXCEEDED,
        TIMED_OUT,
        CANCELLED,
        FAILED
    }

    public record Operation(URI target, Duration timeout, int maxBodyBytes) {
        public Operation {
            if (target == null
                    || !"https".equals(target.getScheme())
                    || target.getHost() == null
                    || target.getRawUserInfo() != null
                    || target.getRawQuery() != null
                    || target.getRawFragment() != null
                    || target.getPort() == 0
                    || target.getPort() > 65535
                    || !target.getRawAuthority()
                            .equals(target.getHost() + (target.getPort() == -1 ? "" : ":" + target.getPort()))
                    || target.toASCIIString().length() > 2048
                    || !target.getRawPath().matches("/[A-Za-z0-9._~/-]*")
                    || target.getRawPath().contains("//")
                    || !target.normalize().equals(target)
                    || timeout == null
                    || timeout.isZero()
                    || timeout.isNegative()
                    || timeout.compareTo(MAX_TIMEOUT) > 0
                    || maxBodyBytes < 0
                    || maxBodyBytes > MAX_BODY_BYTES) {
                throw invalidConfiguration();
            }
        }

        @Override
        public String toString() {
            return "Managed HTTPS operation";
        }
    }

    private static final class DiscardBody implements HttpResponse.BodySubscriber<Void> {
        private final CompletableFuture<Void> body = new CompletableFuture<>();
        private final AtomicReference<Outcome> rejection;
        private final Outcome deniedStatus;
        private Flow.Subscription subscription;
        private int remaining;

        private DiscardBody(final int limit, final AtomicReference<Outcome> rejection, final Outcome deniedStatus) {
            remaining = limit;
            this.rejection = rejection;
            this.deniedStatus = deniedStatus;
        }

        @Override
        public CompletionStage<Void> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            this.subscription = subscription;
            if (deniedStatus == null) {
                subscription.request(1);
            } else {
                refuse(deniedStatus);
            }
        }

        @Override
        public void onNext(final List<ByteBuffer> buffers) {
            for (final var buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    refuse(Outcome.BODY_LIMIT_EXCEEDED);
                    return;
                }
                remaining -= buffer.remaining();
            }
            subscription.request(1);
        }

        @Override
        public void onError(final Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(null);
        }

        private void refuse(final Outcome reason) {
            rejection.set(reason);
            try {
                subscription.cancel();
            } finally {
                body.completeExceptionally(new IOException("Managed HTTPS response refused"));
            }
        }
    }
}
