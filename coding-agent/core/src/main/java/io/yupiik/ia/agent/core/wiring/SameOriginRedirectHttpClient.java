/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.wiring;

import io.yupiik.fusion.httpclient.core.DelegatingHttpClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;

/** Non-owning transport for requests with headers that must stay on the original HTTP origin. */
final class SameOriginRedirectHttpClient extends DelegatingHttpClient {
    private static final int MAX_REDIRECTS = 5;

    SameOriginRedirectHttpClient(final HttpClient delegate) {
        super(delegate);
        if (delegate.followRedirects() != Redirect.NEVER) {
            throw new IllegalArgumentException("The delegate must not follow redirects automatically");
        }
    }

    @Override
    public <T> HttpResponse<T> send(final HttpRequest request, final HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        var current = request;
        for (int remaining = MAX_REDIRECTS; ; remaining--) {
            final var hop = new Hop<T>(current, handler, remaining);
            final var response = delegate.send(current, hop);
            if (hop.next == null) {
                return response;
            }
            current = hop.next;
        }
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
        return sendAsync(request, handler, MAX_REDIRECTS, new CompletableFuture<>());
    }

    private <T> CompletableFuture<HttpResponse<T>> sendAsync(
            final HttpRequest request,
            final HttpResponse.BodyHandler<T> handler,
            final int remaining,
            final CompletableFuture<HttpResponse<T>> result) {
        if (!result.isDone()) {
            final var hop = new Hop<T>(request, handler, remaining);
            final CompletableFuture<HttpResponse<T>> exchange;
            try {
                exchange = delegate.sendAsync(request, hop);
            } catch (final RuntimeException failure) {
                result.completeExceptionally(failure);
                return result;
            }
            result.whenComplete((_, _) -> {
                if (result.isCancelled()) {
                    exchange.cancel(true);
                }
            });
            exchange.whenComplete((response, failure) -> {
                if (failure != null) {
                    result.completeExceptionally(failure);
                } else if (hop.next == null) {
                    result.complete(response);
                } else {
                    sendAsync(hop.next, handler, remaining - 1, result);
                }
            });
        }
        return result;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            final HttpRequest request,
            final HttpResponse.BodyHandler<T> handler,
            final HttpResponse.PushPromiseHandler<T> push) {
        // Do not accept requests initiated by the server through this credential transport.
        return sendAsync(request, handler);
    }

    @Override
    public void close() {
        // The producer owns the shared transport.
    }

    private static final class Hop<T> implements HttpResponse.BodyHandler<T> {
        private final HttpRequest request;
        private final HttpResponse.BodyHandler<T> handler;
        private final int remaining;
        private volatile HttpRequest next;

        private Hop(final HttpRequest request, final HttpResponse.BodyHandler<T> handler, final int remaining) {
            this.request = request;
            this.handler = handler;
            this.remaining = remaining;
        }

        @Override
        public HttpResponse.BodySubscriber<T> apply(final HttpResponse.ResponseInfo info) {
            if (remaining > 0) {
                next = redirect(request, info);
            }
            return next == null ? handler.apply(info) : HttpResponse.BodySubscribers.replacing(null);
        }
    }

    private static HttpRequest redirect(final HttpRequest request, final HttpResponse.ResponseInfo response) {
        final var status = response.statusCode();
        if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
            return null;
        }
        final var location = response.headers().firstValue("location").orElse(null);
        if (location == null || location.isBlank()) {
            return null;
        }
        final var from = request.uri();
        final URI to;
        try {
            to = from.resolve(location);
        } catch (final IllegalArgumentException invalidLocation) {
            return null;
        }
        if (to.getUserInfo() != null
                || to.getHost() == null
                || from.getHost() == null
                || !from.getHost().equalsIgnoreCase(to.getHost())
                || !from.getScheme().equalsIgnoreCase(to.getScheme())
                || port(from) != port(to)) {
            return null;
        }
        final var toGet = (status == 303 && !"HEAD".equals(request.method()))
                || ((status == 301 || status == 302) && "POST".equals(request.method()));
        final var builder = HttpRequest.newBuilder(
                request, (name, value) -> !toGet || !name.regionMatches(true, 0, "content-", 0, "content-".length()));
        return (toGet ? builder.GET() : builder).uri(to).build();
    }

    private static int port(final URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
