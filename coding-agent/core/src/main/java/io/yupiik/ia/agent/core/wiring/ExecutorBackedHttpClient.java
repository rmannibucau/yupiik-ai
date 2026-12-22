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
package io.yupiik.ia.agent.core.wiring;

import io.yupiik.fusion.httpclient.core.DelegatingHttpClient;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/** Builds the transport on the supplied executor and leaves HTTP exchanges to the transport. */
final class ExecutorBackedHttpClient extends DelegatingHttpClient {
    private final CompletableFuture<HttpClient> client;
    private final AtomicBoolean closed = new AtomicBoolean();

    ExecutorBackedHttpClient(final HttpClient.Builder builder, final Executor executor) {
        super(null);
        client = CompletableFuture.supplyAsync(builder::build, executor);
    }

    @Override
    public HttpClient delegate() {
        try {
            return client.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the HTTP client to build", e);
        } catch (final ExecutionException e) {
            final var cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Cannot build the HTTP client", cause);
        }
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return delegate().cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return delegate().connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return delegate().followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return delegate().proxy();
    }

    @Override
    public SSLContext sslContext() {
        return delegate().sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return delegate().sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return delegate().authenticator();
    }

    @Override
    public Version version() {
        return delegate().version();
    }

    @Override
    public Optional<Executor> executor() {
        return delegate().executor();
    }

    @Override
    public <T> HttpResponse<T> send(final HttpRequest request, final HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return delegate().send(request, handler);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
        return delegate().sendAsync(request, handler);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            final HttpRequest request,
            final HttpResponse.BodyHandler<T> handler,
            final HttpResponse.PushPromiseHandler<T> pushHandler) {
        return delegate().sendAsync(request, handler, pushHandler);
    }

    @Override
    public WebSocket.Builder newWebSocketBuilder() {
        return delegate().newWebSocketBuilder();
    }

    @Override
    public void shutdown() {
        delegate().shutdown();
    }

    @Override
    public void shutdownNow() {
        delegate().shutdownNow();
    }

    @Override
    public boolean isTerminated() {
        return delegate().isTerminated();
    }

    @Override
    public boolean awaitTermination(final Duration timeout) throws InterruptedException {
        return delegate().awaitTermination(timeout);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        final HttpClient built;
        try {
            built = client.getNow(null);
        } catch (final CompletionException ignored) {
            // A failed build produced no transport to close.
            return;
        }
        if (built == null) {
            // Do not wait for a queued build or cancel it and lose the resulting transport.
            client.thenAccept(HttpClient::close);
        } else {
            built.close();
        }
    }
}
