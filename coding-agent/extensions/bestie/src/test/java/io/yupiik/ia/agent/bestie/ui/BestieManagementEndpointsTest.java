/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementEndpointsTest {
    @Test
    void ownerCanPreviewAndSaveAProviderInTemporaryConfiguration(@TempDir final Path directory) throws Exception {
        final var shared = Files.createDirectory(directory.resolve("shared"));
        final var home = Files.createDirectory(directory.resolve("bestie"));
        final var baseFile = shared.resolve("configuration.json");
        final var overlay = home.resolve("configuration.json");
        final var baseline = """
                {"agents":[{"name":"reader","tools":["read_file","agent_only"]}],
                 "bestie":{"executionPolicies":{"local-policy":{"tools":["read_file","policy_only"]}},
                 "tasks":{"weekly-digest":{}}}}
                """;
        Files.writeString(baseFile, baseline);
        try (final var support = new UiTestSupport(home);
                final var configuration = new BestieConfigurationTestSupport();
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"));
                final var client = HttpClient.newHttpClient()) {
            final var service = configuration.service(new BestieProductProfile(shared, baseFile, home, overlay));
            final var owner = new BestieManagement.Owner("owner");
            final var adapter = new BestieManagementEndpoints(
                    new BestieManagement(
                            Map.of(BestieTaskChoices.PAGE, new BestieTaskChoices(owner, service::resolve))),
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
                final var credentials = new BestieAccessCapabilities(support.clock(), Set.of("manage", "configure"));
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
                final var credentials = new BestieAccessCapabilities(support.clock(), Set.of("manage"));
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
        final var request = HttpRequest.newBuilder(URI.create(base + path));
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
