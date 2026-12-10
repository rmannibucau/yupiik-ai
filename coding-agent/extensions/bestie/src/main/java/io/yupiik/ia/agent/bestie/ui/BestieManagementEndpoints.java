/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Install these in BestieWebSecurity, behind the shared exact Host/Origin dispatcher, never as a second listener. */
public final class BestieManagementEndpoints {
    private static final String PREFIX = "/api/bestie/";
    private final BestieManagement management;
    private final BestieAccessCapabilities capabilities;
    private final BestieWebSecurity security;
    private final BestieManagement.Owner owner;
    private final JsonMapper mapper;
    private final Supplier<BestieConfigurationService> configuration;

    public BestieManagementEndpoints(
            final BestieManagement management,
            final BestieAccessCapabilities capabilities,
            final BestieManagement.Owner owner,
            final JsonMapper mapper) {
        this(management, capabilities, owner, mapper, null);
    }

    public BestieManagementEndpoints(
            final BestieManagement management,
            final BestieAccessCapabilities capabilities,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final Supplier<BestieConfigurationService> configuration) {
        this.configuration = configuration;
        this.mapper = mapper;
        this.management = management;
        this.capabilities = capabilities;
        this.owner = owner;
        security = new BestieWebSecurity(capabilities, List.of(), mapper);
    }

    public List<Endpoint> endpoints() {
        return List.of(Endpoint.of(request -> request.path().startsWith(PREFIX), this::handle));
    }

    private CompletionStage<Response> handle(final Request request) {
        final var denied = security.reject(request);
        if (denied != null) {
            return completedFuture(denied);
        }
        if (BestieWebSecurity.isConfigurationPath(request.path())) {
            return configuration(request);
        }
        // Defense in depth for direct adapter calls; Host/Origin remain the dispatcher's responsibility.
        if (!capabilities.permits(request.header("authorization"), "manage")) {
            return completedFuture(error(401, "unauthorized"));
        }
        final var query = request.query();
        final var path = request.path().substring(PREFIX.length()).split("/", -1);
        try {
            if (query != null && !query.isEmpty()) {
                if (!request.method().equals("GET")
                        || !BestieTaskChoices.PAGE.equals(path[0])
                        || path.length > 2
                        || (path.length == 2 && path[1].isEmpty())) {
                    return completedFuture(error(400, "query-not-supported"));
                }
                return taskChoices(path.length == 2 ? path[1] : "", query)
                        .handle((view, failure) -> failure == null ? response(200, view.json()) : failure(failure));
            }
            if (path.length == 1 && path[0].equals("logout") && request.method().equals("POST")) {
                capabilities.revoke(request.header("authorization"));
                return completedFuture(response(200, Map.of("status", "revoked")));
            }
            if (!BestieManagement.PAGES.contains(path[0])) {
                return completedFuture(error(404, "not-found"));
            }
            if ((path.length == 1 || path.length == 2) && request.method().equals("GET")) {
                return management
                        .read(owner, path[0], path.length == 2 ? path[1] : "")
                        .handle((view, failure) -> failure == null ? response(200, view.json()) : failure(failure));
            }
            if (path.length == 3
                    && path[1].equals("actions")
                    && request.method().equals("POST")) {
                return body(request)
                        .thenCompose(text -> {
                            // Recheck expiry/revocation after reading a possibly delayed body.
                            if (!capabilities.permits(request.header("authorization"), "manage")) {
                                return completedFuture(error(401, "unauthorized"));
                            }
                            final var data = parse(mapper, text);
                            if (!data.keySet()
                                            .equals(Set.of(
                                                    "target",
                                                    "expectedRevision",
                                                    "targetRevision",
                                                    "requestId",
                                                    "consent",
                                                    "input"))
                                    || !(data.get("consent") instanceof Boolean consent)) {
                                throw new IllegalArgumentException("Invalid management command");
                            }
                            final var command = new BestieManagement.Command(
                                    path[0],
                                    BestieManagement.Action.valueOf(path[2]),
                                    string(data, "target"),
                                    string(data, "expectedRevision"),
                                    string(data, "targetRevision"),
                                    string(data, "requestId"),
                                    consent,
                                    object(data.get("input")));
                            return management.mutate(owner, command).thenApply(result -> response(200, result.json()));
                        })
                        .exceptionally(this::failure);
            }
            return completedFuture(error(405, "method-not-allowed"));
        } catch (final RuntimeException failure) {
            return completedFuture(failure(failure));
        }
    }

    private CompletionStage<BestieManagement.View> taskChoices(final String pathPolicy, final String query) {
        var policy = pathPolicy;
        var agent = "";
        for (final var part : query.split("&", 3)) {
            final var parameter = part.split("=", 2);
            if (parameter.length != 2 || parameter[1].isEmpty()) {
                throw new IllegalArgumentException("Invalid task choice query");
            }
            if (parameter[0].equals("target") && policy.isEmpty()) {
                policy = parameter[1];
            } else if (parameter[0].equals("agent") && agent.isEmpty()) {
                agent = parameter[1];
            } else {
                throw new IllegalArgumentException("Invalid task choice query");
            }
        }
        return management.readTaskChoices(owner, policy, agent);
    }

    private CompletionStage<Response> configuration(final Request request) {
        if (!capabilities.permits(request.header("authorization"), "configure")) {
            return completedFuture(error(403, "configuration-pairing-required"));
        }
        if (configuration == null) {
            return completedFuture(error(503, "configuration-unavailable"));
        }
        if (request.query() != null && !request.query().isEmpty()) {
            return completedFuture(error(400, "query-not-supported"));
        }
        final var path = request.path();
        if (path.equals(PREFIX + "configuration") && "GET".equals(request.method())) {
            try {
                return completedFuture(response(200, configuration.get().configurationDraft()));
            } catch (final RuntimeException failure) {
                return completedFuture(configurationFailure(failure));
            }
        }
        final var save = path.equals(PREFIX + "configuration/save");
        final var guided = path.equals(PREFIX + "configuration/guided");
        if ((!save && !guided && !path.equals(PREFIX + "configuration/preview")) || !"POST".equals(request.method())) {
            return completedFuture(error(405, "method-not-allowed"));
        }
        return body(request)
                .thenApply(text -> {
                    if (!capabilities.permits(request.header("authorization"), "configure")) {
                        return error(403, "configuration-pairing-required");
                    }
                    final var data = parse(mapper, text);
                    final var expectedKeys = new HashSet<>(Set.of("revision"));
                    final var raw = data.containsKey("base") || data.containsKey("overlay");
                    if (raw) {
                        expectedKeys.addAll(Set.of("base", "overlay"));
                    }
                    if (save) {
                        expectedKeys.add("confirm");
                    }
                    if (guided) {
                        expectedKeys.add("edit");
                    } else if (data.containsKey("edits")) {
                        expectedKeys.add("edits");
                    }
                    if (!data.keySet().equals(expectedKeys) || (save && !Boolean.TRUE.equals(data.get("confirm")))) {
                        return error(400, "invalid-configuration-request");
                    }
                    final var service = configuration.get();
                    final var revision = string(data, "revision");
                    final var base = raw ? object(data.get("base")) : null;
                    final var overlay = raw ? object(data.get("overlay")) : null;
                    if (guided) {
                        return response(
                                200,
                                service.previewGuidedConfiguration(revision, base, overlay, object(data.get("edit"))));
                    }
                    final List<Map<String, Object>> edits;
                    if (data.containsKey("edits")) {
                        if (!(data.get("edits") instanceof List<?> list) || list.size() > 128) {
                            return error(400, "invalid-configuration-request");
                        }
                        edits = list.stream().map(item -> object(item)).toList();
                    } else {
                        edits = List.of();
                    }
                    return response(
                            200,
                            save
                                    ? service.saveConfiguration(revision, base, overlay, edits)
                                    : service.previewConfiguration(revision, base, overlay, edits));
                })
                .exceptionally(this::configurationFailure);
    }

    private Response configurationFailure(final Throwable cause) {
        final var failure = cause instanceof CompletionException && cause.getCause() != null ? cause.getCause() : cause;
        if (failure instanceof IllegalStateException
                && "Stale Bestie configuration revision".equals(failure.getMessage())) {
            return error(409, "stale-configuration-revision");
        }
        return failure(failure);
    }

    private String string(final Map<String, Object> data, final String key) {
        if (!(data.get(key) instanceof String value)) {
            throw new IllegalArgumentException("String required");
        }
        return value;
    }

    private CompletableFuture<String> body(final Request request) {
        final var result = new CompletableFuture<String>();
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
                if (value.remaining() > 1048576 - bytes.size()) {
                    result.completeExceptionally(new IllegalArgumentException("Request too large"));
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
                result.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return result;
    }

    private Response failure(final Throwable cause) {
        Throwable failure = cause;
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof SecurityException) {
            return error(403, "consent-or-authority-required");
        }
        if (failure instanceof BestieManagement.UnavailableException) {
            return error(503, "adapter-unavailable");
        }
        if (failure instanceof BestieJournal.JournalException journal) {
            return error(
                    switch (journal.code()) {
                        case "stale-revision" -> 409;
                        case "not-found" -> 404;
                        case "expired", "revoked" -> 410;
                        case "capacity-exhausted" -> 503;
                        default -> 400;
                    },
                    "operation-not-applied-or-receipt-required");
        }
        if (failure instanceof IllegalArgumentException) {
            return error(400, "invalid-command");
        }
        // Do not expose parser exceptions, prompts, filenames, secrets or raw service failures.
        return error(503, "operation-status-unknown-reload-do-not-replay");
    }

    private Response error(final int status, final String code) {
        return response(status, Map.of("error", code));
    }

    private Response response(final int status, final Map<String, Object> value) {
        return Response.of()
                .status(status)
                .header("content-type", "application/json")
                .header("cache-control", "private, no-store")
                .header("pragma", "no-cache")
                .header("x-content-type-options", "nosniff")
                .header("referrer-policy", "no-referrer")
                .body(mapper.toString(value))
                .build();
    }
}
