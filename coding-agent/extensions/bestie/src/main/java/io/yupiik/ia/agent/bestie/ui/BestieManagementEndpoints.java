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
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.TaskPolicyException;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.OwnerOrphanRecovery;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Install these in BestieWebSecurity, behind the shared exact Host/Origin dispatcher, never as a second listener. */
public final class BestieManagementEndpoints {
    private static final String PREFIX = "/api/bestie/";
    private static final String ORPHAN_ACCEPTANCE = "verified-cleanup-accept-unknown-effects-no-replay";
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern RUN_GENERATION = Pattern.compile("[1-9][0-9]{0,18}");
    private final BestieManagement management;
    private final BiPredicate<String, String> permits;
    private final Consumer<String> revoke;
    private final BestieWebSecurity security;
    private final BestieManagement.Owner owner;
    private final JsonMapper mapper;
    private final Supplier<BestieConfigurationService> configuration;
    private final Supplier<Path> ownerHome;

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
        this(management, owner, mapper, configuration, capabilities::permits, capabilities::revoke);
    }

    public BestieManagementEndpoints(
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final Supplier<BestieConfigurationService> configuration,
            final BiPredicate<String, String> permits,
            final Consumer<String> revoke) {
        this(management, owner, mapper, configuration, permits, revoke, null);
    }

    public BestieManagementEndpoints(
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final Supplier<BestieConfigurationService> configuration,
            final BiPredicate<String, String> permits,
            final Consumer<String> revoke,
            final Supplier<Path> ownerHome) {
        this.configuration = configuration;
        this.ownerHome = ownerHome;
        this.mapper = mapper;
        this.management = management;
        this.permits = permits;
        this.revoke = revoke;
        this.owner = owner;
        security = new BestieWebSecurity(null, List.of(), mapper);
    }

    public List<Endpoint> endpoints() {
        return List.of(Endpoint.of(request -> request.path().startsWith(PREFIX), this::handle));
    }

    private CompletionStage<Response> handle(final Request request) {
        final var denied = security.rejectManagement(request, permits);
        if (denied != null) {
            return completedFuture(denied);
        }
        if (BestieWebSecurity.isConfigurationPath(request.path())) {
            return configuration(request);
        }
        // Defense in depth for direct adapter calls; Host/Origin remain the dispatcher's responsibility.
        if (!permits.test(request.header("authorization"), "manage")) {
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
                revoke.accept(request.header("authorization"));
                return completedFuture(response(200, Map.of("status", "revoked")));
            }
            if (path.length == 3
                    && "service".equals(path[0])
                    && "admissions".equals(path[1])
                    && ("check".equals(path[2]) || "apply".equals(path[2]))) {
                return ownerRestore(request, "apply".equals(path[2]));
            }
            if (!BestieManagement.PAGES.contains(path[0])) {
                return completedFuture(error(404, "not-found"));
            }
            if (path.length == 4
                    && "runs".equals(path[0])
                    && "unblock".equals(path[2])
                    && ("check".equals(path[3]) || "apply".equals(path[3]))) {
                return ownerUnblock(request, path[1], "apply".equals(path[3]));
            }
            if ("GET".equals(request.method())
                    && (path.length == 2 && "settings".equals(path[0]) && "draft".equals(path[1])
                            || path.length == 3
                                    && List.of("tasks", "automations").contains(path[0])
                                    && !path[1].isEmpty()
                                    && "draft".equals(path[2]))) {
                return draft(request, path[0], path.length == 3 ? path[1] : "");
            }

            if (path.length == 3
                    && "reports".equals(path[0])
                    && "GET".equals(request.method())
                    && List.of("preview", "status").contains(path[2])) {
                final var value = management.reportPreview(owner, path[1], "preview".equals(path[2]));
                return completedFuture(
                        permits.test(request.header("authorization"), "manage")
                                ? response(200, value)
                                : error(401, "unauthorized"));
            }
            if (path.length == 3
                    && "runs".equals(path[0])
                    && "correlation".equals(path[1])
                    && "GET".equals(request.method())) {
                return management
                        .runsByLogCorrelation(owner, BestieManagement.logCorrelationId(path[2]))
                        .handle((view, failure) -> failure == null ? response(200, view.json()) : failure(failure));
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
                            if (!permits.test(request.header("authorization"), "manage")) {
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
                        .exceptionally(cause -> actionFailure(path[0], path[2], cause));
            }
            return completedFuture(error(405, "method-not-allowed"));
        } catch (final RuntimeException failure) {
            return completedFuture(failure(failure));
        }
    }

    private CompletionStage<Response> ownerRestore(final Request request, final boolean apply) {
        if (!"POST".equals(request.method())) {
            return completedFuture(error(405, "method-not-allowed"));
        }
        if (!"1".equals(request.header("x-bestie-owner-restore"))) {
            return completedFuture(error(400, "owner-restore-header-required"));
        }
        if (ownerHome == null) {
            return completedFuture(error(503, "owner-restore-unavailable"));
        }
        return body(request)
                .thenApply(text -> {
                    if (!permits.test(request.header("authorization"), "manage")) {
                        return error(401, "unauthorized");
                    }
                    final var data = parse(mapper, text);
                    if (!data.keySet().equals(apply ? Set.of("generation", "revision", "acceptance") : Set.of())
                            || (apply
                                    && (!(data.get("generation") instanceof String)
                                            || !(data.get("revision") instanceof String)
                                            || !ServiceControlClient.RESTORE_ACCEPTANCE.equals(
                                                    data.get("acceptance"))))) {
                        return error(400, "invalid-owner-restore-confirmation");
                    }
                    try {
                        final var home = ownerHome.get().toAbsolutePath().normalize();
                        ServiceAdmissionGate.privatePath(home, true);
                        final var client = new ServiceControlClient(new ServiceAdmissionGate(
                                home, new BestieJournal(home.resolve("state/journal")), mapper));
                        final var result = apply
                                ? client.restoreAdmissions(
                                        (String) data.get("generation"),
                                        (String) data.get("revision"),
                                        ServiceControlClient.RESTORE_ACCEPTANCE)
                                : client.checkRestoration();
                        return response(
                                200,
                                Map.of(
                                        "status",
                                        result.status(),
                                        "reason",
                                        result.reason(),
                                        "generation",
                                        result.generation(),
                                        "revision",
                                        result.revision()));
                    } catch (final ServiceControlClient.RestorationReplyUnavailable unknown) {
                        return error(503, "operation-status-unknown-reload-do-not-replay");
                    } catch (final IllegalArgumentException invalid) {
                        return error(400, "invalid-owner-restore-confirmation");
                    } catch (final IOException | RuntimeException unavailable) {
                        return error(503, "owner-restore-unavailable");
                    }
                })
                .exceptionally(this::failure);
    }

    private CompletionStage<Response> ownerUnblock(final Request request, final String run, final boolean apply) {
        if (!"POST".equals(request.method())) {
            return completedFuture(error(405, "method-not-allowed"));
        }
        // The listener enforces exact Host/Origin. A non-simple header additionally makes this
        // request impossible to issue from a cross-origin HTML form or without CORS preflight.
        if (!"1".equals(request.header("x-bestie-owner-unblock"))) {
            return completedFuture(error(400, "owner-unblock-header-required"));
        }
        if (ownerHome == null) {
            return completedFuture(error(503, "owner-unblock-unavailable"));
        }
        if (!RUN_ID.matcher(run).matches()) {
            return completedFuture(error(400, "invalid-command"));
        }
        return body(request)
                .thenApply(text -> {
                    if (!permits.test(request.header("authorization"), "manage")) {
                        return error(401, "unauthorized");
                    }
                    final var data = parse(mapper, text);
                    if (!data.keySet()
                                    .equals(apply ? Set.of("generation", "token", "acceptance") : Set.of("generation"))
                            || !(data.get("generation") instanceof String generation)
                            || !RUN_GENERATION.matcher(generation).matches()) {
                        return error(400, "invalid-command");
                    }
                    final long exactGeneration = Long.parseLong(generation);
                    final Map<String, Object> result;
                    if (apply) {
                        if (!(data.get("token") instanceof String token)
                                || !validUnblockToken(token)
                                || !ORPHAN_ACCEPTANCE.equals(data.get("acceptance"))) {
                            return error(400, "invalid-owner-unblock-confirmation");
                        }
                        result = OwnerOrphanRecovery.apply(
                                ownerHome.get(), run, exactGeneration, token, ORPHAN_ACCEPTANCE);
                    } else {
                        result = OwnerOrphanRecovery.check(ownerHome.get(), run, exactGeneration);
                    }
                    if (!(result.get("reason") instanceof String reason)
                            || reason.isBlank()
                            || reason.length() > 1024) {
                        return error(503, "operation-status-unknown-reload-do-not-replay");
                    }
                    final var status = result.get("status");
                    if (apply && "unknown".equals(status)) {
                        return error(503, "operation-status-unknown-reload-do-not-replay");
                    }
                    if ("blocked".equals(status) || (apply && "abandoned".equals(status))) {
                        return response(
                                200,
                                Map.of("status", status, "reason", reason, "runId", run, "generation", generation));
                    }
                    if (!apply
                            && "eligible".equals(status)
                            && result.get("token") instanceof String token
                            && validUnblockToken(token)) {
                        return response(
                                200,
                                Map.of(
                                        "status",
                                        status,
                                        "reason",
                                        reason,
                                        "runId",
                                        run,
                                        "generation",
                                        generation,
                                        "token",
                                        token));
                    }
                    return error(503, "operation-status-unknown-reload-do-not-replay");
                })
                .exceptionally(this::failure);
    }

    private static boolean validUnblockToken(final String token) {
        return !token.isBlank() && token.length() <= 4096;
    }

    private CompletionStage<BestieManagement.View> taskChoices(final String pathPolicy, final String query) {
        var policy = pathPolicy;
        var agent = "";
        var modelRef = "";
        if (query.length() > 2048) {
            throw new IllegalArgumentException("Invalid task choice query");
        }
        for (final var part : query.split("&", 4)) {
            final var parameter = part.split("=", 2);
            if (parameter.length != 2 || parameter[1].isEmpty()) {
                throw new IllegalArgumentException("Invalid task choice query");
            }
            if (parameter[0].equals("target") && policy.isEmpty()) {
                policy = parameter[1];
            } else if (parameter[0].equals("agent") && agent.isEmpty()) {
                agent = parameter[1];
            } else if (parameter[0].equals("modelRef") && modelRef.isEmpty()) {
                modelRef = URLDecoder.decode(parameter[1], StandardCharsets.UTF_8);
            } else {
                throw new IllegalArgumentException("Invalid task choice query");
            }
        }
        return management.readTaskChoices(owner, policy, agent, modelRef);
    }

    private CompletionStage<Response> configuration(final Request request) {
        if (!permits.test(request.header("authorization"), "configure")) {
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
                    if (!permits.test(request.header("authorization"), "configure")) {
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

    private CompletionStage<Response> draft(final Request request, final String page, final String target) {
        if (configuration == null) {
            return completedFuture(error(503, "configuration-unavailable"));
        }
        return management
                .read(owner, page, target)
                .thenApply(view -> {
                    final var targetRevision = target.isEmpty()
                            ? (view.actions().contains(BestieManagement.Action.SAVE) ? view.revision() : null)
                            : view.rows().stream()
                                    .filter(row -> row.id().equals(target)
                                            && row.actions().contains(BestieManagement.Action.SAVE))
                                    .findFirst()
                                    .map(BestieManagement.Row::revision)
                                    .orElse(null);
                    if (!"available".equals(view.status()) || targetRevision == null) {
                        return error(404, "draft-not-available");
                    }
                    if (!permits.test(request.header("authorization"), "manage")) {
                        return error(401, "unauthorized");
                    }
                    final var input = configuration.get().managementDraft(view.revision(), page, target);
                    return permits.test(request.header("authorization"), "manage")
                            ? response(
                                    200,
                                    Map.of(
                                            "revision",
                                            view.revision(),
                                            "targetRevision",
                                            targetRevision,
                                            "input",
                                            input))
                            : error(401, "unauthorized");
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
        request.fullBody().subscribe(new Flow.Subscriber<>() {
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

    private Response actionFailure(final String page, final String action, final Throwable cause) {
        final var failure = unwrap(cause);
        if (("tasks".equals(page) && "RUN".equals(action)) || ("runs".equals(page) && "RESUME".equals(action))) {
            if (failure instanceof ServiceAdmissionGate.AdmissionsFenced) {
                return admissionRejected(AdmissionRejection.Reason.SERVICE_ADMISSIONS_FENCED);
            }
            if (failure instanceof AdmissionRejection rejection) {
                return admissionRejected(rejection.reason());
            }
        }
        return failure(failure);
    }

    private Response admissionRejected(final AdmissionRejection.Reason reason) {
        return response(
                400, Map.of("error", "admission-rejected", "reasonCode", reason.code(), "detail", reason.detail()));
    }

    private static Throwable unwrap(final Throwable cause) {
        Throwable failure = cause;
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private Response failure(final Throwable cause) {
        final var failure = unwrap(cause);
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
        if (failure instanceof TaskPolicyException policy) {
            return response(400, Map.of("error", "task-policy-rejected", "detail", policy.getMessage()));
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
