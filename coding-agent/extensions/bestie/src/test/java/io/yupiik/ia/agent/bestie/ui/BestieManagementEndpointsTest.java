/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementEndpointsTest {
    @Test
    void logCorrelationLookupIsExactAndRequiresManagementAccess(@TempDir final Path home) {
        try (final var support = new UiTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage"))) {
            final var correlation = BestieEvents.id("retained-run");
            final var lookups = new AtomicInteger();
            final var runs = new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner owner, final String id) {
                    return fail("A correlation is not a raw run ID");
                }

                @Override
                public CompletionStage<BestieManagement.View> runsByLogCorrelation(
                        final BestieManagement.Owner owner, final String id) {
                    lookups.incrementAndGet();
                    assertEquals(correlation, id);
                    return CompletableFuture.completedFuture(new BestieManagement.View(
                            "runs",
                            "2",
                            "last-recorded",
                            "Recorded only",
                            List.of(new BestieManagement.Row(
                                    "retained-run", "1", "Retained run", Map.of("logCorrelationId", id), List.of())),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner owner, final BestieManagement.Command command) {
                    return fail("A correlation lookup is read-only");
                }
            };
            final var endpoint = new BestieManagementEndpoints(
                            new BestieManagement(Map.of("runs", runs)),
                            capabilities,
                            new BestieManagement.Owner("owner"),
                            support.mapper())
                    .endpoints()
                    .getFirst();
            final var token = "Bearer " + capabilities.pair(capabilities.createPairing());
            assertEquals(
                    401,
                    endpoint.handle(correlationRequest(correlation, "invalid"))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(
                    400,
                    endpoint.handle(correlationRequest(correlation.substring(0, 63), token))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(0, lookups.get());
            assertEquals(
                    200,
                    endpoint.handle(correlationRequest(correlation, token))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(
                    200,
                    endpoint.handle(correlationRequest("run=" + correlation, token))
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(2, lookups.get());
        }
    }

    private Request correlationRequest(final String correlation, final String token) {
        return (Request) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Request.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "method" -> "GET";
                    case "path" -> "/api/bestie/runs/correlation/" + correlation;
                    case "query" -> "";
                    case "header" -> "authorization".equals(args[0]) ? token : null;
                    default -> throw new AssertionError(method.getName());
                });
    }

    @Test
    void restoresAdmissionsOnlyWithManagementAuthorityAndExactConsent(@TempDir final Path home) throws Exception {
        final var route = "/api/bestie/service/admissions/";
        try (final var support = new UiTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"));
                final var client = HttpClient.newHttpClient()) {
            final var journal = new BestieJournal(home.resolve("state/journal"));
            final var gate = new ServiceAdmissionGate(home, journal, support.mapper());
            try (final var lease = gate.exclusive()) {
                lease.verify();
                gate.publish("old", true, "request", false);
            }
            final var endpoint = new BestieManagementEndpoints(
                    new BestieManagement(Map.of()),
                    new BestieManagement.Owner("owner"),
                    support.mapper(),
                    null,
                    capabilities::permits,
                    capabilities::revoke,
                    () -> home);
            final var security = new BestieWebSecurity(capabilities, endpoint.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var controller = new ServiceControlServer(gate, () -> fail("must not drain"), () -> true);
                    final var server = new JreHttpServer(
                            new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                controller.start("live", () -> {}, current -> fail("must not learn"), null, () -> true);
                server.start();
                port.set(server.port());
                final var origin = "http://127.0.0.1:" + server.port();
                final var pair = capabilities.exchange(capabilities.createConfigurationPairing());
                final var access = pair.accessCapability();
                final var header = "x-bestie-owner-restore";
                assertEquals(
                        403,
                        send(client, origin, route + "check", access, "{}", "http://127.0.0.1:1", header)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, origin, route + "check", pair.configurationCapability(), "{}", origin, header)
                                .statusCode());
                assertEquals(
                        400,
                        send(client, origin, route + "check", access, "{}", origin)
                                .statusCode());
                assertEquals(
                        405,
                        send(client, origin, route + "check", access, null, origin, header)
                                .statusCode());
                final var check = send(client, origin, route + "check", access, "{}", origin, header);
                assertEquals(200, check.statusCode(), check.body());
                final var candidate = parse(support.mapper(), check.body());
                assertEquals("eligible", candidate.get("status"));
                assertEquals("live", candidate.get("generation"));
                final var fence = gate.state();
                final var apply = """
                        {"generation":"live","revision":"%s","acceptance":"restore-admissions-no-replay"}
                        """.formatted(candidate.get("revision"));
                assertEquals(
                        400,
                        send(
                                        client,
                                        origin,
                                        route + "apply",
                                        access,
                                        apply.replace("restore-admissions-no-replay", "yes"),
                                        origin,
                                        header)
                                .statusCode());
                assertEquals(fence, gate.state());
                final var restored = send(client, origin, route + "apply", access, apply, origin, header);
                assertEquals(200, restored.statusCode(), restored.body());
                assertEquals(
                        "restored", parse(support.mapper(), restored.body()).get("status"));
                final var after = gate.state();
                assertFalse(after.fenced());
                assertEquals(fence.generation(), after.generation());
                final var replay = send(client, origin, route + "apply", access, apply, origin, header);
                assertEquals("blocked", parse(support.mapper(), replay.body()).get("status"));
                assertEquals(after, gate.state());
            }
        }
    }

    @Test
    void ownerUnblockRequiresExactOriginManagementAuthorityAndConfirmation(@TempDir final Path home) throws Exception {
        try (final var support = new UiTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"));
                final var client = HttpClient.newHttpClient()) {
            final var homeLookups = new AtomicInteger();
            final var endpoint = new BestieManagementEndpoints(
                    new BestieManagement(Map.of()),
                    new BestieManagement.Owner("owner"),
                    support.mapper(),
                    null,
                    capabilities::permits,
                    capabilities::revoke,
                    () -> {
                        homeLookups.incrementAndGet();
                        return home;
                    });
            final var security = new BestieWebSecurity(capabilities, endpoint.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var origin = "http://127.0.0.1:" + server.port();
                final var credentials = capabilities.exchange(capabilities.createConfigurationPairing());
                final var access = credentials.accessCapability();
                final var runId = "a".repeat(64);
                final var path = "/api/bestie/runs/" + runId + "/unblock/";
                final var check = """
                        {"generation":"9223372036854775807"}
                        """;
                assertEquals(
                        405,
                        send(client, origin, path + "check", access, null, origin)
                                .statusCode());
                assertEquals(
                        403,
                        send(client, origin, path + "check", access, check, "http://127.0.0.1:1", true)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, origin, path + "check", null, check, origin, true)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, origin, path + "apply", credentials.configurationCapability(), check, origin, true)
                                .statusCode());
                final var withoutHeader = send(client, origin, path + "check", access, check, origin);
                assertEquals(400, withoutHeader.statusCode());
                assertEquals(
                        Map.of("error", "owner-unblock-header-required"),
                        parse(support.mapper(), withoutHeader.body()));
                assertEquals(
                        400,
                        send(client, origin, path + "check?generation=1", access, check, origin, true)
                                .statusCode());
                for (final var invalid : List.of(
                        "{\"generation\":1}",
                        "{\"generation\":\"01\"}",
                        "{\"generation\":\"9223372036854775808\"}",
                        "{\"generation\":\"1\",\"generation\":\"2\"}",
                        "{\"generation\":\"1\",\"runId\":\"different-run\"}",
                        "{\"generation\":\"1\",\"home\":\"other\"}")) {
                    assertEquals(
                            400,
                            send(client, origin, path + "check", access, invalid, origin, true)
                                    .statusCode());
                }
                for (final var invalid : List.of(
                        check,
                        "{\"generation\":\"1\",\"token\":\"preview\",\"acceptance\":true}",
                        "{\"generation\":\"1\",\"token\":\"preview\",\"acceptance\":\"verified-cleanup-accept-unknown-effects\"}",
                        "{\"generation\":\"1\",\"token\":\"\",\"acceptance\":\"verified-cleanup-accept-unknown-effects-no-replay\"}")) {
                    assertEquals(
                            400,
                            send(client, origin, path + "apply", access, invalid, origin, true)
                                    .statusCode());
                }
                assertEquals(0, homeLookups.get(), "Rejected requests never consult the owner home");
                final var revision = support.journal().snapshot().revision();
                final var apply = """
                        {"generation":"9223372036854775807","token":"%s",
                         "acceptance":"verified-cleanup-accept-unknown-effects-no-replay"}
                        """.formatted("b".repeat(64));
                for (final var command : Map.of("check", check, "apply", apply).entrySet()) {
                    final var blocked =
                            send(client, origin, path + command.getKey(), access, command.getValue(), origin, true);
                    assertEquals(200, blocked.statusCode(), blocked.body());
                    assertEquals(
                            "private, no-store",
                            blocked.headers().firstValue("cache-control").orElseThrow());
                    final var result = parse(support.mapper(), blocked.body());
                    assertEquals(Set.of("status", "reason", "runId", "generation"), result.keySet());
                    assertEquals("blocked", result.get("status"));
                    assertEquals(runId, result.get("runId"));
                    assertEquals("9223372036854775807", result.get("generation"));
                }
                assertEquals(2, homeLookups.get());
                assertEquals(revision, support.journal().snapshot().revision());

                final var gate = new ServiceAdmissionGate(
                        home, new BestieJournal(home.resolve("state/journal")), support.mapper());
                final var handled = new AtomicInteger();
                try (final var controller = new ServiceControlServer(gate, () -> {}, () -> true)) {
                    controller.start(
                            "fixture-controller",
                            () -> {},
                            current -> {
                                throw new AssertionError("Unexpected learning request");
                            },
                            (expected, payload) -> {
                                handled.incrementAndGet();
                                // Deterministically close the accepted socket after dispatch but before the reply.
                                assertThrows(IllegalStateException.class, controller::close);
                                return "unused";
                            });
                    final var unknown = send(client, origin, path + "apply", access, apply, origin, true);
                    assertEquals(503, unknown.statusCode(), unknown.body());
                    assertEquals(
                            "private, no-store",
                            unknown.headers().firstValue("cache-control").orElseThrow());
                    assertEquals(
                            Map.of("error", "operation-status-unknown-reload-do-not-replay"),
                            parse(support.mapper(), unknown.body()));
                    assertEquals(1, handled.get(), "The controller received exactly one apply before shutdown");
                }
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Publishing the fixture fence requires home exclusion.
    void admissionResponsesExposeOnlyTypedDetails(@TempDir final Path home) throws Exception {
        try (final var support = new UiTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage"))) {
            final var reason = AdmissionRejection.Reason.NETWORK_NOT_ALLOWED;
            final var sensitive = "network-not-allowed: token=private-value /private/workspace";
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            try (final var exclusion = gate.exclusive()) {
                gate.publish("private-generation", true, "private-drain-id", false);
            }
            final var fencedRevision = support.journal().snapshot().revision();
            final var port = new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner owner, final String target) {
                    throw new AssertionError("Unexpected read");
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner owner, final BestieManagement.Command command) {
                    return switch (command.requestId()) {
                        case "typed" -> throw new AdmissionRejection(reason);
                        case "wrapped" ->
                            CompletableFuture.failedFuture(new CompletionException(new AdmissionRejection(reason)));
                        case "raw" -> CompletableFuture.failedFuture(new IllegalArgumentException(sensitive));
                        case "fenced" -> gate.admitted(() -> fail("Fenced admission must not execute"));
                        case "not-ready" ->
                            throw new BestieJournal.JournalException(
                                    "not-ready", "Service admissions are durably fenced");
                        default -> throw new IllegalStateException(sensitive);
                    };
                }
            };
            final var endpoint = new BestieManagementEndpoints(
                            new BestieManagement(Map.of("tasks", port, "runs", port)),
                            capabilities,
                            new BestieManagement.Owner("owner"),
                            support.mapper())
                    .endpoints()
                    .getFirst();
            final var token = "Bearer " + capabilities.pair(capabilities.createPairing());
            final var expected =
                    Map.of("error", "admission-rejected", "reasonCode", reason.code(), "detail", reason.detail());
            for (final var action : List.of("tasks/actions/RUN", "runs/actions/RESUME")) {
                for (final var id : List.of("typed", "wrapped", "raw", "fenced", "not-ready", "unknown")) {
                    final var response = endpoint.handle(admissionRequest(action, token, id))
                            .toCompletableFuture()
                            .join();
                    assertEquals("unknown".equals(id) ? 503 : 400, response.status(), () -> action + "/" + id);
                    assertEquals(
                            switch (id) {
                                case "typed", "wrapped" -> expected;
                                case "raw" -> Map.of("error", "invalid-command");
                                case "fenced" ->
                                    Map.of(
                                            "error", "admission-rejected",
                                            "reasonCode", "service-admissions-fenced",
                                            "detail", AdmissionRejection.Reason.SERVICE_ADMISSIONS_FENCED.detail());
                                case "not-ready" -> Map.of("error", "operation-not-applied-or-receipt-required");
                                default -> Map.of("error", "operation-status-unknown-reload-do-not-replay");
                            },
                            parse(support.mapper(), responseText(response)));
                }
            }
            assertEquals(fencedRevision, support.journal().snapshot().revision());
        }
    }

    private Request admissionRequest(final String action, final String token, final String requestId) {
        final var bytes = ("""
                {"target":"subject","expectedRevision":"1","targetRevision":"1",
                "requestId":"%s","consent":true,"input":{}}
                """.formatted(requestId)).getBytes(StandardCharsets.UTF_8);
        final Flow.Publisher<ByteBuffer> body = subscriber -> {
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(final long count) {}

                @Override
                public void cancel() {}
            });
            subscriber.onNext(ByteBuffer.wrap(bytes));
            subscriber.onComplete();
        };
        final var headers = Map.of(
                "authorization",
                token,
                "content-type",
                "application/json",
                "content-length",
                Integer.toString(bytes.length));
        return (Request) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Request.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "method" -> "POST";
                    case "path" -> "/api/bestie/" + action;
                    case "query" -> "";
                    case "header" -> headers.get(args[0]);
                    case "fullBody" ->
                        Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {method.getReturnType()},
                                (bodyProxy, bodyMethod, bodyArgs) -> {
                                    if (!"subscribe".equals(bodyMethod.getName())) {
                                        throw new AssertionError(bodyMethod.getName());
                                    }
                                    return bodyMethod.invoke(body, bodyArgs);
                                });
                    default -> throw new AssertionError(method.getName());
                });
    }

    private String responseText(final Response response) throws Exception {
        final var result = new CompletableFuture<String>();
        final var bytes = new ByteArrayOutputStream();
        response.body().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final ByteBuffer buffer) {
                final var chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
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
        return result.get(5, TimeUnit.SECONDS);
    }

    @Test
    void ownerCanPreviewAndSaveAProviderInTemporaryConfiguration(@TempDir final Path directory) throws Exception {
        final var shared = Files.createDirectory(directory.resolve("shared"));
        final var home = Files.createDirectory(directory.resolve("bestie"));
        final var baseFile = shared.resolve("configuration.json");
        final var overlay = home.resolve("configuration.json");
        final var baseline = """
                {"agents":[{"name":"reader","tools":["read_file","agent_only"]}],
                 "bestie":{"executionPolicies":{"local-policy":{"tools":["read_file","policy_only"]}},
                 "tasks":{"weekly-digest":{"name":"Digest","prompt":"Draft line one\\nDraft line two","independentRuns":true}}}}
                """;
        Files.writeString(baseFile, baseline);
        try (final var support = new UiTestSupport(home);
                final var configuration = new BestieConfigurationTestSupport(Map.of(
                        "yca.provider.providers.length", "3",
                        "yca.provider.providers.0.id", "test",
                        "yca.provider.providers.0.model", "main+variant",
                        "yca.provider.providers.0.backgroundModelOverrides.compact.name", "tiny",
                        "yca.provider.providers.1.id", "local",
                        "yca.provider.providers.1.compaction.mode", "no_llm",
                        "yca.provider.providers.2.id", "external",
                        "yca.provider.providers.2.backgroundModelOverrides.compact.name", "$test/tiny"));
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"));
                final var client = HttpClient.newHttpClient()) {
            final var service = configuration.service(new BestieProductProfile(shared, baseFile, home, overlay));
            final var owner = new BestieManagement.Owner("owner");
            final var pages = new BestieServicePages(support.mapper(), support.journal());
            final var adapter = new BestieManagementEndpoints(
                    new BestieManagement(Map.of(
                            "tasks",
                            pages.configuration(service, "tasks"),
                            BestieTaskChoices.PAGE,
                            new BestieTaskChoices(owner, service::resolve, configuration.providers()))),
                    capabilities,
                    owner,
                    support.mapper(),
                    () -> service);
            final var security = new BestieWebSecurity(capabilities, adapter.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var origin = "http://127.0.0.1:" + server.port();
                final var path = "/api/bestie/configuration";
                final var paired = capabilities.exchange(capabilities.createConfigurationPairing());
                final var choices = "/api/bestie/task-choices";
                final var access = paired.accessCapability();
                final var taskPath = "/api/bestie/tasks/weekly-digest";
                final var observedTask = send(client, origin, taskPath, access, null, origin);
                assertEquals(200, observedTask.statusCode(), observedTask.body());
                assertFalse(observedTask.body().contains("Draft line one"));
                final var observedFields = object(object(((List<?>) parse(support.mapper(), observedTask.body())
                                        .get("rows"))
                                .getFirst())
                        .get("fields"));
                assertEquals(true, observedFields.get("permitsIndependentRuns"));
                assertEquals(List.of(), observedFields.get("independentRunsIneligibilityReasons"));
                assertEquals(
                        401,
                        send(client, origin, taskPath + "/draft", null, null, origin)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, origin, taskPath + "/draft", paired.configurationCapability(), null, origin)
                                .statusCode());
                final var taskDraft = send(client, origin, taskPath + "/draft", access, null, origin);
                assertEquals(200, taskDraft.statusCode(), taskDraft.body());
                final var draftInput =
                        object(parse(support.mapper(), taskDraft.body()).get("input"));
                assertEquals(
                        "Draft line one\nDraft line two",
                        object(draftInput.get("definition")).get("prompt"));
                final var draftDefinition = object(draftInput.get("definition"));
                assertEquals(true, draftDefinition.get("independentRuns"));
                assertFalse(draftDefinition.containsKey("independentRunsIneligibilityReasons"));
                assertEquals(
                        401, send(client, origin, choices, null, null, origin).statusCode());
                assertEquals(
                        403,
                        send(client, origin, choices, access, null, "http://other.test")
                                .statusCode());
                final var unscoped = send(client, origin, choices, access, null, origin);
                assertEquals(200, unscoped.statusCode(), unscoped.body());
                assertFalse(unscoped.body().contains("read_file"));
                assertTrue(unscoped.body().contains("weekly-digest"));
                final var scoped = send(client, origin, choices + "/local-policy", access, null, origin);
                assertEquals(200, scoped.statusCode(), scoped.body());
                assertTrue(scoped.body().contains("read_file"));
                assertTrue(scoped.body().contains("policy_only"));
                assertEquals(
                        scoped.body(),
                        send(client, origin, choices + "?target=local-policy", access, null, origin)
                                .body());
                final var narrowed =
                        send(client, origin, choices + "?target=local-policy&agent=reader", access, null, origin);
                assertEquals(200, narrowed.statusCode(), narrowed.body());
                assertTrue(narrowed.body().contains("read_file"));
                assertFalse(narrowed.body().contains("policy_only"));
                assertFalse(narrowed.body().contains("agent_only"));
                final var background = send(
                        client,
                        origin,
                        choices + "/local-policy?agent=reader&modelRef=%24test%2Fmain%2Bvariant",
                        access,
                        null,
                        origin);
                assertEquals(200, background.statusCode(), background.body());
                assertTrue(background.body().contains("Compaction: $test/main+variant"), background.body());
                assertTrue(
                        background.body().contains("\"suggestedCompactionModelRef\":\"$test/tiny\""),
                        background.body());
                assertTrue(background.body().contains("Session title: generated locally"), background.body());
                final var crossProvider =
                        send(client, origin, choices + "?modelRef=%24external%2Fmain", access, null, origin);
                assertTrue(crossProvider.body().contains("uses a different provider"), crossProvider.body());
                assertFalse(crossProvider.body().contains("suggestedCompactionModelRef"), crossProvider.body());
                assertFalse(send(client, origin, choices + "?modelRef=%24test%2Ftiny", access, null, origin)
                        .body()
                        .contains("suggestedCompactionModelRef"));
                assertTrue(send(client, origin, choices + "?modelRef=%24local%2Fmain", access, null, origin)
                        .body()
                        .contains("Compaction: local, no model call"));
                assertTrue(send(client, origin, choices + "?modelRef=%24missing%2Fmain", access, null, origin)
                        .body()
                        .contains("Select an exact task model on a configured provider"));
                assertEquals(
                        narrowed.body(),
                        send(client, origin, choices + "/local-policy?agent=reader", access, null, origin)
                                .body());
                for (final var query : List.of("?target=local-policy&agent=unknown", "?agent=reader")) {
                    final var noMatch = send(client, origin, choices + query, access, null, origin);
                    assertEquals(200, noMatch.statusCode(), noMatch.body());
                    assertFalse(noMatch.body().contains("read_file"));
                    assertFalse(noMatch.body().contains("policy_only"));
                }
                for (final var query :
                        List.of("?agent=", "?agent=reader&agent=other", "?target=local-policy&owner=other")) {
                    assertEquals(
                            400,
                            send(client, origin, choices + query, access, null, origin)
                                    .statusCode());
                }
                assertEquals(
                        400,
                        send(client, origin, choices + "?target=local-policy&target=other", access, null, origin)
                                .statusCode());
                assertEquals(
                        400,
                        send(client, origin, choices + "/actions/SAVE", access, """
                        {"target":"local-policy","expectedRevision":"r","targetRevision":"r",
                        "requestId":"choice-write","consent":true,"input":{}}
                        """, origin)
                                .statusCode());
                assertFalse(Files.exists(overlay));
                final var token = paired.configurationCapability();
                final var draft = send(client, origin, path, token, null, origin);
                assertEquals(200, draft.statusCode());
                final var revision = parse(support.mapper(), draft.body()).get("revision");
                final var payload = new LinkedHashMap<String, Object>();
                payload.put("revision", revision);
                payload.put(
                        "edits",
                        List.of(Map.of(
                                "layer",
                                "overlay",
                                "op",
                                "create",
                                "path",
                                List.of("provider", "providers", "example"),
                                "value",
                                Map.of(
                                        "model",
                                        "demo",
                                        "baseUrl",
                                        "https://example.invalid/v1",
                                        "apiFlavor",
                                        "COMPLETIONS",
                                        "apiKey",
                                        "private-demo-key"))));
                final var preview = send(
                        client,
                        origin,
                        path + "/preview",
                        token,
                        support.mapper().toString(payload),
                        origin);
                assertEquals(200, preview.statusCode(), preview.body());
                assertFalse(preview.body().contains("private-demo-key"));
                assertFalse(Files.exists(overlay));
                payload.put("confirm", true);
                final var save = send(
                        client, origin, path + "/save", token, support.mapper().toString(payload), origin);
                assertEquals(200, save.statusCode(), save.body());
                assertFalse(save.body().contains("private-demo-key"));
                assertTrue(Files.readString(overlay).contains("private-demo-key"));
                assertEquals(baseline, Files.readString(baseFile));
            }
        }
    }

    @Test
    void configurationRequiresSeparatePairingAndExplicitSaveConfirmation(@TempDir final Path home) throws Exception {
        try (final var support = new UiTestSupport(home);
                final var credentials =
                        new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"), statefulJwt());
                final var client = HttpClient.newHttpClient()) {
            final var calls = new AtomicInteger();
            final var adapter = new BestieManagementEndpoints(
                    new BestieManagement(Map.of()),
                    credentials,
                    new BestieManagement.Owner("owner"),
                    support.mapper(),
                    () -> {
                        calls.incrementAndGet();
                        throw new IllegalStateException("private diagnostic");
                    });
            final var security = new BestieWebSecurity(credentials, adapter.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var base = "http://127.0.0.1:" + server.port();
                final var path = "/api/bestie/configuration";
                final var paired = credentials.exchange(credentials.createConfigurationPairing());
                assertEquals(
                        403,
                        send(client, base, path, paired.accessCapability(), null, base)
                                .statusCode());
                final var token = paired.configurationCapability();
                final var guided = """
                        {"revision":"r","base":{},"overlay":{},"edit":{
                          "layer":"overlay","path":["bestie","reports","enabled"],"op":"set","value":true}}
                        """;
                assertEquals(
                        403,
                        send(client, base, path + "/guided", paired.accessCapability(), guided, base)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, base, "/api/bestie/runs", token, null, base)
                                .statusCode());
                assertEquals(
                        403,
                        send(client, base, path, token, null, "http://other.test")
                                .statusCode());
                assertEquals(
                        400,
                        send(
                                        client,
                                        base,
                                        path + "/save",
                                        token,
                                        "{\"revision\":\"r\",\"base\":{},\"overlay\":{},\"confirm\":false}",
                                        base)
                                .statusCode());
                assertEquals(0, calls.get());
                final var read = send(client, base, path, token, null, base);
                assertEquals(503, read.statusCode());
                assertFalse(read.body().contains("private diagnostic"));
                assertEquals(1, calls.get());
                final var guidedPreview = send(client, base, path + "/guided", token, guided, base);
                assertEquals(503, guidedPreview.statusCode()); // Reached the authorized test supplier.
                assertFalse(guidedPreview.body().contains("private diagnostic"));
                assertEquals(2, calls.get());
                credentials.revoke("Bearer " + paired.accessCapability());
                assertEquals(401, send(client, base, path, token, null, base).statusCode());
            }
        }
    }

    @Test
    void realAuthenticatedInboxTransportPreservesPresentationRevisionAndIdempotency(@TempDir final Path home)
            throws Exception {
        try (final var support = new UiTestSupport(home);
                final var credentials = new BestieAccessCapabilities(support.clock(), Set.of("manage"), statefulJwt());
                final var client = HttpClient.newHttpClient()) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            inbox.put(
                    "put1",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "Blocked", "blocked", true, List.of(), List.of()),
                    null);
            final var pages = new BestieServicePages(support.mapper(), support.journal());
            final var management = new BestieManagement(Map.of(
                    "inbox", pages.inbox(inbox),
                    "runs", pages.runs(new BestieRuns(support.journal(), support.mapper()))));
            final var adapter = new BestieManagementEndpoints(
                    management, credentials, new BestieManagement.Owner("owner"), support.mapper());
            final var security = new BestieWebSecurity(credentials, adapter.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var base = "http://127.0.0.1:" + server.port();
                final var token = credentials.pair(credentials.createPairing());
                assertEquals(
                        401,
                        send(client, base, "/api/bestie/runs", null, null, null).statusCode());
                assertEquals(
                        403,
                        send(client, base, "/api/bestie/runs", token, null, "http://evil.test")
                                .statusCode());
                final var runs = send(client, base, "/api/bestie/runs", token, null, base);
                assertEquals(200, runs.statusCode());
                assertEquals("unavailable", parse(support.mapper(), runs.body()).get("status"));
                assertEquals(List.of(), parse(support.mapper(), runs.body()).get("actions"));
                final var acknowledgment = "/api/bestie/runs/actions/ACKNOWLEDGE_UNKNOWN_EFFECTS";
                final var acknowledgmentCommand = Map.of(
                        "target",
                        "run",
                        "expectedRevision",
                        "1",
                        "targetRevision",
                        "1",
                        "requestId",
                        "acknowledgment",
                        "input",
                        Map.of());
                final var input = new HashMap<>(acknowledgmentCommand);
                input.put("consent", true);
                assertEquals(
                        401,
                        send(
                                        client,
                                        base,
                                        acknowledgment,
                                        null,
                                        support.mapper().toString(input),
                                        base)
                                .statusCode());
                assertEquals(
                        503,
                        send(
                                        client,
                                        base,
                                        acknowledgment,
                                        token,
                                        support.mapper().toString(input),
                                        base)
                                .statusCode(),
                        "A read-only Runs adapter cannot acknowledge effects");
                input.put("consent", false);
                assertEquals(
                        403,
                        send(
                                        client,
                                        base,
                                        acknowledgment,
                                        token,
                                        support.mapper().toString(input),
                                        base)
                                .statusCode());
                assertEquals(
                        503,
                        send(
                                        client,
                                        base,
                                        "/api/bestie/runs/actions/RESUME",
                                        token,
                                        support.mapper()
                                                .toString(Map.of(
                                                        "target",
                                                        "run",
                                                        "expectedRevision",
                                                        "1",
                                                        "targetRevision",
                                                        "1",
                                                        "requestId",
                                                        "forged-resume",
                                                        "consent",
                                                        true,
                                                        "input",
                                                        Map.of())),
                                        base)
                                .statusCode());
                assertEquals(1, support.journal().snapshot().revision());
                assertEquals(
                        401,
                        send(client, base, "/api/bestie/inbox", null, null, null)
                                .statusCode());
                assertEquals(
                        403,
                        send(client, base, "/api/bestie/inbox", token, null, "http://evil.test")
                                .statusCode());
                assertEquals(
                        400,
                        send(client, base, "/api/bestie/inbox?access_token=" + token, token, null, base)
                                .statusCode());
                final var listed = send(client, base, "/api/bestie/inbox", token, null, base);
                assertEquals(200, listed.statusCode(), listed.body());
                assertTrue(listed.headers()
                        .firstValue("cache-control")
                        .orElseThrow()
                        .contains("no-store"));
                assertTrue(inbox.get("owner", "item").unread(), "Listing is not an acknowledgment");
                final var shownRevision =
                        parse(support.mapper(), listed.body()).get("revision").toString();
                final var command = Map.<String, Object>of(
                        "target",
                        "item",
                        "targetRevision",
                        "1",
                        "expectedRevision",
                        shownRevision,
                        "requestId",
                        "ack1",
                        "consent",
                        false,
                        "input",
                        Map.of());
                final var path = "/api/bestie/inbox/actions/ACKNOWLEDGE";
                assertEquals(
                        200,
                        send(client, base, path, token, support.mapper().toString(command), base)
                                .statusCode());
                assertEquals(
                        200,
                        send(client, base, path, token, support.mapper().toString(command), base)
                                .statusCode());
                assertEquals(2, support.journal().snapshot().revision());
                assertFalse(inbox.get("owner", "item").unread());
                assertTrue(inbox.get("other-owner", "item").unread());
                assertTrue(inbox.get("owner", "item").content().needsAttention());
                inbox.put(
                        "put2",
                        2,
                        "item",
                        1,
                        new InboxService.Content("run", "Uncertain", "uncertain", true, List.of(), List.of()),
                        null);
                final var delayed = new LinkedHashMap<>(command);
                delayed.put("expectedRevision", "3");
                delayed.put("requestId", "delayed-ack");
                assertEquals(
                        200,
                        send(client, base, path, token, support.mapper().toString(delayed), base)
                                .statusCode());
                assertTrue(inbox.get("owner", "item").unread(), "Delayed revision N cannot acknowledge N+1");
                final var stale = new LinkedHashMap<>(command);
                stale.put("requestId", "stale-ack");
                assertEquals(
                        409,
                        send(client, base, path, token, support.mapper().toString(stale), base)
                                .statusCode());
                final var purge = new LinkedHashMap<>(command);
                purge.put("requestId", "purge");
                purge.put("expectedRevision", "4");
                assertEquals(
                        403,
                        send(
                                        client,
                                        base,
                                        "/api/bestie/inbox/actions/PURGE",
                                        token,
                                        support.mapper().toString(purge),
                                        base)
                                .statusCode());
                assertEquals(
                        400,
                        send(client, base, path, token, "{\"target\":\"item\",\"target\":\"other\"}", base)
                                .statusCode());
                assertEquals(
                        200,
                        send(client, base, "/api/bestie/knowledge", token, null, base)
                                .statusCode());
                assertTrue(send(client, base, "/api/bestie/knowledge", token, null, base)
                        .body()
                        .contains("unavailable"));
                assertEquals(
                        200,
                        send(client, base, "/api/bestie/logout", token, "{}", base)
                                .statusCode());
                assertEquals(
                        401,
                        send(client, base, "/api/bestie/inbox", token, null, base)
                                .statusCode());
            }
        }
    }

    @Test
    void consentAndCatalogFailClosed() {
        assertThrows(
                SecurityException.class,
                () -> new BestieManagement.Command(
                        "tasks", BestieManagement.Action.RUN, "task", "r1", "t1", "request", false, Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieManagement.Command(
                        "activity", BestieManagement.Action.RUN, "task", "r1", "t1", "request", true, Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieManagement.Command(
                        "tasks", BestieManagement.Action.RUN, "../task", "r1", "t1", "request", true, Map.of()));
        final var management = new BestieManagement(Map.of());
        for (final var page : BestieManagement.PAGES) {
            final var view = management
                    .read(new BestieManagement.Owner("owner"), page, "")
                    .toCompletableFuture()
                    .join();
            assertEquals("unavailable", view.status());
            assertTrue(view.actions().isEmpty());
        }
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final String body,
            final String origin)
            throws Exception {
        return send(client, base, path, token, body, origin, false);
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final String body,
            final String origin,
            final boolean ownerUnblockHeader)
            throws Exception {
        return send(client, base, path, token, body, origin, ownerUnblockHeader ? "x-bestie-owner-unblock" : null);
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final String body,
            final String origin,
            final String ownerHeader)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path));
        if (ownerHeader != null) {
            request.header(ownerHeader, "1");
        }
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        if (origin != null) {
            request.header("origin", origin);
        }
        if (body == null) {
            request.GET();
        } else {
            request.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
