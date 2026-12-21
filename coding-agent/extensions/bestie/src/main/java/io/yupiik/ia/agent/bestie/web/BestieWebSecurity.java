/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.web.WebCommand;
import io.yupiik.ia.agent.web.WebServerCustomization;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;

/** Installed only by the Bestie distribution; the shared dispatcher supplies exact Host/Origin checks. */
public final class BestieWebSecurity implements WebServerCustomization {
    static final String REFRESH_PATH = "/api/bestie-session/refresh";
    private final BestieAccessCapabilities capabilities;
    private final JsonMapper mapper;
    private final List<Endpoint> endpoints;

    public BestieWebSecurity(
            final BestieAccessCapabilities capabilities,
            final List<Endpoint> managementEndpoints,
            final JsonMapper mapper) {
        this.mapper = mapper;
        this.capabilities = capabilities;
        endpoints = java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(
                                Endpoint.of(request -> "/api/pair".equals(request.path()), this::pair),
                                Endpoint.of(request -> REFRESH_PATH.equals(request.path()), this::refresh)),
                        managementEndpoints.stream())
                .toList();
    }

    @Override
    public void validate(final WebCommand.WebConf configuration) {
        if (!Set.of("127.0.0.1", "::1", "[::1]").contains(configuration.host())) {
            throw new IllegalArgumentException("Bestie web requires an explicit loopback literal binding");
        }
        if (Boolean.FALSE.equals(configuration.sandbox())) {
            throw new IllegalArgumentException("Bestie web cannot disable the required runtime sandbox");
        }
    }

    @Override
    public List<Endpoint> endpoints() {
        return endpoints;
    }

    @Override
    public Response reject(final Request request) {
        return reject(request, capabilities::permits, true);
    }

    public Response rejectManagement(final Request request, final BiPredicate<String, String> permits) {
        return reject(request, permits, false);
    }

    private Response reject(
            final Request request, final BiPredicate<String, String> permits, final boolean allowPairing) {
        final var path = request.path();
        if (!path.startsWith("/api/")) {
            return Set.of("GET", "HEAD").contains(request.method()) ? null : response(405, "method-not-allowed");
        }
        if ("null".equals(request.header("origin"))) {
            return response(403, "forbidden");
        }
        if (allowPairing && REFRESH_PATH.equals(path)) {
            if (request.query() != null && !request.query().isEmpty()) {
                return response(400, "credentials-must-not-be-in-urls");
            }
            return Set.of("POST", "DELETE").contains(request.method()) ? null : response(405, "method-not-allowed");
        }
        // Neither pairing nor bearer credentials are accepted from URL parameters.
        if (request.query() != null
                && !request.query().isEmpty()
                && (path.equals("/api/pair")
                        || request.parameters().keySet().stream()
                                .anyMatch(
                                        key -> Set.of("token", "access_token", "authorization", "credential", "pairing")
                                                .contains(key)))) {
            return response(400, "credentials-must-not-be-in-urls");
        }
        final var pairing = allowPairing && path.equals("/api/pair");
        final var rpc = path.equals("/api/rpc");
        if (pairing || rpc || Set.of("POST", "PUT", "PATCH", "DELETE").contains(request.method())) {
            if ((pairing || rpc) && !"POST".equals(request.method())) {
                return response(405, "method-not-allowed");
            }
            final var contentType = request.header("content-type");
            if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
                return response(415, "application-json-required");
            }
            final var length = request.header("content-length");
            if (length == null) {
                return response(411, "bounded-content-length-required");
            }
            try {
                final var size = Long.parseLong(length);
                if (size < 0 || size > (pairing ? 4096 : 1048576)) {
                    return response(413, "request-too-large");
                }
            } catch (final NumberFormatException invalid) {
                return response(400, "invalid-content-length");
            }
        }
        if (pairing) {
            return null;
        }
        final var operation = rpc ? "rpc" : path.startsWith("/api/sessions/") ? "stream" : "manage";
        return (permits.test(request.header("authorization"), operation)
                        || (isConfigurationPath(path) && permits.test(request.header("authorization"), "configure")))
                ? null
                : response(401, "unauthorized");
    }

    public static boolean isConfigurationPath(final String path) {
        return path.equals("/api/bestie/configuration") || path.startsWith("/api/bestie/configuration/");
    }

    private java.util.concurrent.CompletionStage<Response> pair(final Request request) {
        // Keep the handler safe when invoked directly, as well as through the production dispatcher.
        final var denied = reject(request);
        if (denied != null) {
            return completedFuture(denied);
        }
        return body(request, 4096).handle((bytes, failure) -> {
            if (failure != null) {
                return response(400, "invalid-pairing-request");
            }
            try {
                final var document =
                        BestieConfigurationDocument.parse(mapper, new String(bytes, StandardCharsets.UTF_8));
                if (!document.keySet().equals(Set.of("credential"))
                        || !(document.get("credential") instanceof String credential)) {
                    return response(400, "invalid-pairing-request");
                }
                return paired(capabilities.exchange(credential));
            } catch (final SecurityException deniedCredential) {
                return response(401, "invalid-or-expired-pairing");
            } catch (final IllegalArgumentException invalid) {
                return response(400, "invalid-pairing-request");
            } catch (final IllegalStateException unavailable) {
                return response(503, "pairing-unavailable");
            }
        });
    }

    private CompletableFuture<byte[]> body(final Request request, final int maximum) {
        final var result = new CompletableFuture<byte[]>();
        final var subscription = new AtomicReference<Flow.Subscription>();
        result.orTimeout(5, TimeUnit.SECONDS).whenComplete((value, failure) -> {
            if (failure != null && subscription.get() != null) {
                subscription.get().cancel();
            }
        });
        request.body().subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override
            public void onSubscribe(final Flow.Subscription value) {
                if (!subscription.compareAndSet(null, value) || result.isDone()) {
                    value.cancel();
                } else {
                    value.request(1);
                }
            }

            @Override
            public void onNext(final ByteBuffer value) {
                if (result.isDone()) {
                    return;
                }
                if (value.remaining() > maximum - bytes.size()) {
                    result.completeExceptionally(new IllegalArgumentException("Request exceeds bound"));
                    return;
                }
                final var chunk = new byte[value.remaining()];
                value.get(chunk);
                bytes.writeBytes(chunk);
                subscription.get().request(1);
            }

            @Override
            public void onError(final Throwable failure) {
                result.completeExceptionally(failure);
            }

            @Override
            public void onComplete() {
                result.complete(bytes.toByteArray());
            }
        });
        return result;
    }

    private java.util.concurrent.CompletionStage<Response> refresh(final Request request) {
        final var denied = reject(request);
        if (denied != null) {
            return completedFuture(denied);
        }
        final var authorization = request.header("authorization");
        if ("DELETE".equals(request.method())) {
            return completedFuture(
                    capabilities.revokeRefresh(authorization)
                            ? sessionResponse(Map.of("status", "revoked"))
                            : response(401, "invalid-or-expired-refresh"));
        }
        final var issued = capabilities.refresh(authorization);
        return completedFuture(issued == null ? response(401, "invalid-or-expired-refresh") : paired(issued));
    }

    private Response paired(final BestieAccessCapabilities.Paired paired) {
        final var result = new java.util.LinkedHashMap<String, Object>();
        result.put("accessCapability", paired.accessCapability());
        if (paired.refreshToken() == null) {
            // Standalone report viewer keeps its separate, non-renewable pairing response.
            result.put("expiresInSeconds", capabilities.accessLifetime().toSeconds());
        } else {
            result.put("refreshToken", paired.refreshToken());
        }
        if (paired.configurationCapability() != null) {
            result.put("configurationCapability", paired.configurationCapability());
        }
        return sessionResponse(result);
    }

    private Response sessionResponse(final Map<String, ?> result) {
        return Response.of()
                .status(200)
                .header("content-type", "application/json")
                .header("cache-control", "no-store")
                .header("pragma", "no-cache")
                .header("x-content-type-options", "nosniff")
                .body(mapper.toString(result))
                .build();
    }

    private Response response(final int status, final String code) {
        return Response.of()
                .status(status)
                .header("content-type", "application/json")
                .header("cache-control", "no-store")
                .header("x-content-type-options", "nosniff")
                .body(mapper.toString(Map.of("error", code)))
                .build();
    }
}
