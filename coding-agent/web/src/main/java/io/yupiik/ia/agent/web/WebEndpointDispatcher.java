/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations.
 */
package io.yupiik.ia.agent.web;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.IntSupplier;

/** The single production dispatch boundary, also covering unmatched paths and contributed endpoints. */
public final class WebEndpointDispatcher implements Endpoint {
    private final List<Endpoint> endpoints;
    private final String host;
    private final Optional<WebServerCustomization> customization;
    private final IntSupplier port;

    public WebEndpointDispatcher(
            final List<Endpoint> endpoints,
            final String host,
            final Optional<WebServerCustomization> customization,
            final IntSupplier port) {
        this.endpoints = endpoints.stream()
                .sorted(Comparator.comparingInt(Endpoint::priority).reversed())
                .toList();
        this.host = host;
        this.customization = customization;
        this.port = port;
    }

    @Override
    public boolean matches(final Request request) {
        return true;
    }

    @Override
    public int priority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public CompletionStage<Response> handle(final Request request) {
        final var rejected = HttpOriginGuard.rejectIfForeign(request, host);
        if (rejected != null) {
            return completedFuture(rejected);
        }
        if (customization.isPresent()) {
            final var selected = customization.orElseThrow();
            if (selected.exactOrigin() && !sameOrigin(request)) {
                return completedFuture(
                        Response.of().status(403).body("forbidden").build());
            }
            final var denied = selected.reject(request);
            if (denied != null) {
                return completedFuture(denied);
            }
        }
        return endpoints.stream()
                .filter(it -> it.matches(request))
                .findFirst()
                .map(it -> it.handle(request))
                .orElseGet(() -> completedFuture(
                        Response.of().status(404).body("Not Found").build()));
    }

    private boolean sameOrigin(final Request request) {
        try {
            final var target = URI.create(request.scheme() + "://" + request.header("host"));
            final var actualPort = port.getAsInt();
            final var literalHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            final var expected = URI.create(request.scheme() + "://" + literalHost + ":" + actualPort);
            if (actualPort <= 0
                    || target.getHost() == null
                    || !target.getHost().equalsIgnoreCase(expected.getHost())
                    || target.getUserInfo() != null
                    || target.getRawQuery() != null
                    || target.getRawFragment() != null
                    || target.getRawPath() != null && !target.getRawPath().isEmpty()
                    || effectivePort(target) != actualPort) {
                return false;
            }
            final var value = request.header("origin");
            if (value == null) {
                return true; // non-browser clients still require distribution authentication
            }
            final var origin = URI.create(value);
            return origin.getHost() != null
                    && origin.getUserInfo() == null
                    && origin.getRawQuery() == null
                    && origin.getRawFragment() == null
                    && (origin.getRawPath() == null || origin.getRawPath().isEmpty())
                    && origin.getScheme().equalsIgnoreCase(request.scheme())
                    && origin.getHost().equalsIgnoreCase(target.getHost())
                    && effectivePort(origin) == actualPort
                    && effectivePort(target) == actualPort;
        } catch (final IllegalArgumentException error) {
            return false;
        }
    }

    private int effectivePort(final URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
