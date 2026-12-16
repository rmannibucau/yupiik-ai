/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagementEndpoints;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.Tool;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportViewerTest {
    private static final Pattern SERVER_TIMING = Pattern.compile("auth;dur=(\\d+), report;dur=(\\d+)");

    @TempDir
    private Path directory;

    @Test
    void separatelyPairedOwnerReadsSharedReportWithExactOriginExpiryAndNoManagementAuthority() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client();
                final var management = new BestieAccessCapabilities(support.clock(), Set.of("manage"))) {
            final var reports = support.reports(directory.resolve("reports"), ArtifactTestSupport.budget());
            final var context = new ReportService.Context("task", "run", "invocation-1", "attempt", "definition-v1");
            final var reference =
                    reports.publish("publish", 0, context, "Result", "Summary", Duration.ofMillis(500), """
                    <p>Bound report content</p>
                    <details open><summary>Étapes manuelles</summary><pre><code>git status</code></pre></details>
                    """.getBytes(
                                    StandardCharsets.UTF_8));
            try (final var viewer = viewer(support, reports, true)) {
                assertNull(viewer.location(reference.reportId()).viewerUrl());
                assertThrows(IllegalStateException.class, viewer::createPairing);
                viewer.start();
                final var origin = URI.create(
                                viewer.location(reference.reportId()).viewerUrl())
                        .resolve("/");
                final var before = support.journal().snapshot();
                final var shell = send(client, origin, "reports/" + reference.reportId(), null, null, null);
                assertEquals(200, shell.statusCode());
                assertEquals(
                        "text/html; charset=utf-8",
                        shell.headers().firstValue("Content-Type").orElseThrow());
                assertFalse(shell.body().contains("Bound report content"));
                assertEquals(
                        401,
                        send(client, origin, "api/reports", null, null, null).statusCode());
                final var managementToken = management.pair(management.createPairing());
                assertEquals(
                        401,
                        send(client, origin, "api/reports", null, managementToken, null)
                                .statusCode());
                final var credential = viewer.createPairing();
                final var pairing = support.mapper().toString(Map.of("credential", credential));
                assertEquals(
                        403,
                        send(client, origin, "api/pair", pairing, null, "http://example.invalid")
                                .statusCode());
                assertEquals(
                        400,
                        send(client, origin, "api/pair?credential=" + credential, pairing, null, null)
                                .statusCode());
                final var paired = send(client, origin, "api/pair", pairing, null, null);
                assertEquals(200, paired.statusCode());
                final var pairedValue = support.mapper().fromString(Object.class, paired.body());
                if (!(pairedValue instanceof Map<?, ?> pairedDocument)) {
                    throw new AssertionError("Expected a pairing document");
                }
                final var token = (String) pairedDocument.get("accessCapability");
                assertFalse(management.permits("Bearer " + token, "manage"));
                assertEquals(
                        401,
                        send(client, origin, "api/pair", pairing, null, null).statusCode());
                assertEquals(
                        200,
                        send(client, origin, "api/reports", null, token, null).statusCode());
                final var content =
                        send(client, origin, "api/reports/" + reference.reportId() + "/content", null, token, null);
                assertEquals(200, content.statusCode());
                assertTrue(content.body().contains("Bound report content"));
                assertTrue(
                        content.body()
                                .contains(
                                        "<details><summary>Étapes manuelles</summary><pre><code>git status</code></pre></details>"));
                assertFalse(content.body().contains("<details open"));
                assertTrue(content.headers()
                        .firstValue("Cache-Control")
                        .orElseThrow()
                        .contains("no-store"));
                assertEquals(
                        "1500",
                        content.headers()
                                .firstValue("X-Bestie-Report-Expires-At")
                                .orElseThrow());
                assertEquals(before, support.journal().snapshot(), "Inspection never changes execution or usage");
                support.clock().set(1500);
                assertEquals(
                        410,
                        send(client, origin, "api/reports/" + reference.reportId() + "/content", null, token, null)
                                .statusCode());
                assertEquals(
                        410,
                        send(client, origin, "api/reports/" + reference.reportId() + "/status", null, token, null)
                                .statusCode());
            }
        }
    }

    @Test
    void daemonViewerChallengesAtTheExactLocalhostOriginAndChecksCredentialsOnEveryRequest() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client()) {
            final var reports = support.reports(directory.resolve("reports"), ArtifactTestSupport.budget());
            final var published = reports.publish(
                    "publish",
                    0,
                    new ReportService.Context("task", "run", "invocation-1", "attempt", "definition-v1"),
                    "Result",
                    "Summary",
                    Duration.ofMillis(500),
                    "<p>Published</p>".getBytes(StandardCharsets.UTF_8));
            final var account = new AtomicBoolean(true);
            try (final var viewer = new BestieReportViewer(
                    new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true, 16, 2),
                    reports,
                    support.mapper(),
                    new BestieManagement.Owner("private-owner"),
                    resources(),
                    support.clock(),
                    (user, password) -> account.get() && user.equals("reader") && password.equals("reader:password"))) {
                viewer.start();
                assertThrows(IllegalStateException.class, viewer::createPairing);
                final var deepLink =
                        URI.create(viewer.location(published.reportId()).viewerUrl());
                final var origin = deepLink.resolve("/");
                assertEquals("localhost", origin.getHost());
                final var path = deepLink.getRawPath();
                final var challenge = browser(client, origin, null, null, null);
                assertEquals(401, challenge.statusCode());
                assertTrue(challenge.headers().allValues("Server-Timing").isEmpty());
                assertEquals(
                        "Basic realm=\"Bestie reports\", charset=\"UTF-8\"",
                        challenge.headers().firstValue("WWW-Authenticate").orElseThrow());
                assertEquals(401, browser(client, deepLink, null, null, null).statusCode());
                assertEquals(
                        401,
                        browser(client, origin.resolve("api/reports"), "Bearer management", null, null)
                                .statusCode());
                assertEquals(
                        404,
                        browser(client, origin.resolve("api/pair"), null, null, null)
                                .statusCode());
                final var basic = "Basic "
                        + Base64.getEncoder().encodeToString("reader:reader:password".getBytes(StandardCharsets.UTF_8));
                assertEquals(
                        403,
                        browser(client, URI.create("http://127.0.0.1:" + origin.getPort() + path), basic, null, null)
                                .statusCode());
                assertEquals(
                        403,
                        browser(client, origin.resolve("api/reports"), basic, null, "same-site")
                                .statusCode());
                assertEquals(
                        403,
                        browser(client, deepLink, basic, "http://wrong.invalid", null)
                                .statusCode());
                final var before = support.journal().snapshot();
                assertTrue(timedGet(client, origin, basic).body().contains("data-bestie-report-auth=\"basic\""));
                timedGet(client, deepLink, basic);
                final var index = timedGet(client, origin.resolve("api/reports"), basic);
                assertEquals(200, index.statusCode());
                assertTrue(index.headers()
                        .firstValue("cache-control")
                        .orElseThrow()
                        .contains("no-store"));
                final var entries = (List<?>) support.mapper().fromString(Object.class, index.body());
                assertEquals(1, entries.size());
                final var entry = (Map<?, ?>) entries.getFirst();
                assertEquals(published.reportId(), entry.get("reportId"));
                assertEquals(published.publishedAt(), ((Number) entry.get("publishedAt")).longValue());
                assertEquals(published.expiresAt(), ((Number) entry.get("expiresAt")).longValue());
                assertNull(entry.get("source"));
                final var content = origin.resolve("api/reports/" + published.reportId() + "/content");
                assertTrue(timedGet(client, content, basic).body().contains("Published"));
                assertEquals(before, support.journal().snapshot(), "Reading an unexpired report is non-mutating");
                support.clock().set(1500);
                assertEquals(
                        "[]",
                        browser(client, origin.resolve("api/reports"), basic, null, null)
                                .body());
                final var expired = browser(client, content, basic, null, null);
                assertEquals(410, expired.statusCode());
                assertTrue(expired.headers().allValues("Server-Timing").isEmpty());
                account.set(false);
                assertEquals(
                        401,
                        browser(client, origin.resolve("api/reports"), basic, null, null)
                                .statusCode());
                for (int i = 1; i < 16; i++) {
                    assertEquals(401, browser(client, origin, basic, null, null).statusCode());
                }
                final var limited = browser(client, origin, basic, null, null);
                assertEquals(429, limited.statusCode());
                assertEquals("60", limited.headers().firstValue("Retry-After").orElseThrow());
                support.clock().set(60001);
                assertEquals(401, browser(client, origin, basic, null, null).statusCode());
            }
        }
    }

    @Test
    void daemonRejectsConcurrentChecksWithoutCountingThemAsFailures() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client();
                final var viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true, 1, 1),
                        support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                        support.mapper(),
                        new BestieManagement.Owner("private-owner"),
                        resources(),
                        support.clock(),
                        (user, password) -> {
                            entered.countDown();
                            try {
                                return release.await(10, TimeUnit.SECONDS);
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return false;
                            }
                        })) {
            viewer.start();
            final var uri = URI.create(viewer.location("probe").viewerUrl()).resolve("/api/reports");
            final var basic =
                    "Basic " + Base64.getEncoder().encodeToString("reader:password".getBytes(StandardCharsets.UTF_8));
            final var first = client.sendAsync(
                    HttpRequest.newBuilder(uri).header("Authorization", basic).build(),
                    HttpResponse.BodyHandlers.ofString());
            long blockedMillis;
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                final var blockedAt = System.nanoTime();
                final var limited = browser(client, uri, basic, null, null);
                assertEquals(429, limited.statusCode());
                assertTrue(limited.headers().allValues("Server-Timing").isEmpty());
                blockedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - blockedAt);
            } finally {
                release.countDown();
            }
            final var stages = timing(first.get(5, TimeUnit.SECONDS));
            assertTrue(stages.authMillis() >= blockedMillis, "Auth stage includes time inside the verifier");
            assertEquals(200, browser(client, uri, basic, null, null).statusCode());
        }
    }

    @Test
    void pairingAttemptsAreBoundedAndClockRollbackCannotResetTheWindow() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client();
                final var viewer = viewer(
                        support, support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()), true)) {
            viewer.start();
            final var origin = URI.create(viewer.location("probe").viewerUrl()).resolve("/");
            final var credential = viewer.createPairing();
            for (var index = 0; index < 32; index++) {
                assertEquals(
                        401,
                        send(client, origin, "api/pair", "{\"credential\":\"invalid\"}", null, null)
                                .statusCode());
            }
            final var pairing = support.mapper().toString(Map.of("credential", credential));
            assertEquals(
                    429, send(client, origin, "api/pair", pairing, null, null).statusCode());
            support.clock().set(0);
            assertEquals(
                    429, send(client, origin, "api/pair", pairing, null, null).statusCode());
            support.clock().set(60001);
            assertEquals(
                    200, send(client, origin, "api/pair", pairing, null, null).statusCode());
        }
    }

    @Test
    void disabledViewerNeverBindsOrIssuesCredentialsAndCannotRestartAfterClose() {
        try (final var support = new ArtifactTestSupport(directory);
                final var viewer = viewer(
                        support, support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()), false)) {
            assertThrows(IllegalStateException.class, viewer::start);
            assertNull(viewer.location("probe").viewerUrl());
            assertThrows(IllegalStateException.class, viewer::createPairing);
            assertThrows(IllegalStateException.class, viewer::start);
        }
    }

    @Test
    void managementChatRequiresAnAccountAndChecksPolicyBeforeDispatch() throws Exception {
        final var calls = new AtomicInteger();
        final var route = new ChatSettings("exact", "tool-model", null, null);
        final var policy = new AtomicReference<>(new BestieManagementChatEndpoints.Policy(true, true, route));
        final var accounts = Files.createDirectory(
                directory.resolve("chat-accounts"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var support = new ArtifactTestSupport(directory);
                final var vault = new Pkcs12Vault(
                        accounts,
                        (p, purpose) -> completedFuture("vault-password".toCharArray()),
                        new VaultUnlock.Policy(false),
                        () -> {});
                final var client = client()) {
            vault.unlock().toCompletableFuture().get(5, TimeUnit.SECONDS);
            vault.createReportUser("reader", "reader-password");
            final var tools = new BestieManagementChat.Operations() {
                public List<Tool> definitions(final boolean admin) {
                    assertFalse(admin);
                    return List.of();
                }

                public BestieManagementChat.ToolResult call(
                        final String name, final Map<String, Object> input, final boolean admin) {
                    throw new AssertionError("Unexpected tool call");
                }
            };
            final var chat =
                    new BestieManagementChat(support.mapper(), tools, (actual, messages, allowed, cancelled) -> {
                        assertEquals(route, actual);
                        calls.incrementAndGet();
                        return Message.assistant("No reports found.", null);
                    });
            try (final var viewer = new BestieReportViewer(
                    new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true, 16, 2),
                    support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                    support.mapper(),
                    new BestieManagement.Owner("private-owner"),
                    resources(),
                    support.clock(),
                    vault,
                    true,
                    (permits, revoke) -> List.of(),
                    permits -> new BestieManagementChatEndpoints(support.mapper(), chat, permits, policy::get)
                            .endpoint())) {
                viewer.start();
                final var origin =
                        URI.create(viewer.location("probe").viewerUrl()).resolve("/");
                final var path = "api/bestie/management-chat";
                final var uri = origin.resolve(path);
                assertEquals(401, browser(client, uri, null, null, null).statusCode());
                final var basic = "Basic "
                        + Base64.getEncoder().encodeToString("reader:reader-password".getBytes(StandardCharsets.UTF_8));
                assertEquals(401, browser(client, uri, basic, null, null).statusCode());
                final var login = client.send(
                        HttpRequest.newBuilder(origin.resolve("api/bestie-session"))
                                .header("Authorization", basic)
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, login.statusCode(), login.body());
                final var token =
                        (String) ((Map<?, ?>) support.mapper().fromString(Object.class, login.body())).get("token");
                final var bearer = "Bearer " + token;
                final var question = "{\"message\":\"Any reports?\"}";
                assertEquals(
                        "{\"available\":false}",
                        browser(client, uri, bearer, null, null).body());
                assertEquals(
                        403, send(client, origin, path, question, token, null).statusCode());
                policy.set(new BestieManagementChatEndpoints.Policy(true, false, route));
                assertEquals(200, browser(client, uri, bearer, null, null).statusCode());
                assertEquals(0, calls.get(), "Availability must not dispatch");
                assertEquals(
                        403,
                        send(client, origin, path, question, token, "http://wrong.invalid")
                                .statusCode());
                assertEquals(
                        400,
                        send(client, origin, path, "{\"message\":\"Hi\",\"model\":\"override\"}", token, null)
                                .statusCode());
                final var sent = send(client, origin, path, question, token, null);
                assertEquals(200, sent.statusCode(), sent.body());
                assertTrue(sent.body().contains("No reports found."));
                assertEquals(1, calls.get());
                policy.set(new BestieManagementChatEndpoints.Policy(false, false, route));
                assertEquals(
                        403, send(client, origin, path, question, token, null).statusCode());
                assertEquals(1, calls.get());
            }
        }
    }

    @Test
    void exactRunDetailRequiresAnAdminSessionAndEnabledManagement() throws Exception {
        final var accountHome = Files.createDirectory(
                directory.resolve("run-accounts"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var support = new ArtifactTestSupport(directory);
                final var vault = new Pkcs12Vault(
                        accountHome,
                        (p, purpose) -> completedFuture("vault-password".toCharArray()),
                        new VaultUnlock.Policy(false),
                        () -> {});
                final var client = client()) {
            vault.unlock().toCompletableFuture().get(5, TimeUnit.SECONDS);
            vault.createReportUser("reader", "reader-password");
            vault.createReportUser("admin", "admin-password", Pkcs12Vault.ReportRole.ADMIN);
            final var owner = new BestieManagement.Owner("private-owner");
            final var calls = new AtomicInteger();
            final var runs = new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner authenticated, final String target) {
                    assertEquals(owner, authenticated);
                    assertEquals("exact-run", target);
                    calls.incrementAndGet();
                    return completedFuture(new BestieManagement.View(
                            "runs",
                            "1",
                            "observed",
                            "",
                            List.of(new BestieManagement.Row(
                                    target,
                                    "1",
                                    "Run",
                                    Map.of(
                                            "workerOutcome",
                                            Map.of("status", "BLOCKED", "reason", "Synthetic private explanation")),
                                    List.of())),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner authenticated, final BestieManagement.Command command) {
                    throw new AssertionError("Unexpected mutation");
                }
            };
            for (final var enabled : List.of(true, false)) {
                try (final var viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true, 16, 2),
                        support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                        support.mapper(),
                        owner,
                        resources(),
                        support.clock(),
                        vault,
                        enabled,
                        (permits, revoke) -> new BestieManagementEndpoints(
                                        new BestieManagement(Map.of("runs", runs)),
                                        owner,
                                        support.mapper(),
                                        null,
                                        permits,
                                        revoke)
                                .endpoints())) {
                    viewer.start();
                    final var origin =
                            URI.create(viewer.location("probe").viewerUrl()).resolve("/");
                    final var uri = origin.resolve("api/bestie/runs/exact-run");
                    assertEquals(
                            enabled ? 401 : 404,
                            browser(client, uri, null, null, null).statusCode());
                    for (final var login : List.of("reader", "admin")) {
                        final var basic = "Basic "
                                + Base64.getEncoder()
                                        .encodeToString(
                                                (login + ":" + login + "-password").getBytes(StandardCharsets.UTF_8));
                        final var session = client.send(
                                HttpRequest.newBuilder(origin.resolve("api/bestie-session"))
                                        .header("Authorization", basic)
                                        .POST(HttpRequest.BodyPublishers.noBody())
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                        assertEquals(200, session.statusCode(), session.body());
                        final var token =
                                ((Map<?, ?>) support.mapper().fromString(Object.class, session.body())).get("token");
                        final var response = browser(client, uri, "Bearer " + token, null, null);
                        final var allowed = enabled && login.equals("admin");
                        assertEquals(allowed ? 200 : enabled ? 401 : 404, response.statusCode());
                        assertEquals(allowed, response.body().contains("Synthetic private explanation"));
                    }
                }
            }
            assertEquals(1, calls.get());
        }
    }

    private BestieReportViewer viewer(
            final ArtifactTestSupport support, final ReportService reports, final boolean enabled) {
        return new BestieReportViewer(
                new ReportHttpService.Configuration(enabled, "127.0.0.1", 0, null, "http://127.0.0.1:1"),
                reports,
                support.mapper(),
                new BestieManagement.Owner("private-owner"),
                resources(),
                support.clock());
    }

    private BestieUiResources resources() {
        return new BestieUiResources(new ClassLoader() {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return name.startsWith("META-INF/bestie/ui/")
                        ? new ByteArrayInputStream("<!doctype html><html><title>Empty viewer</title></html>"
                                .getBytes(StandardCharsets.UTF_8))
                        : null;
            }
        });
    }

    private HttpResponse<String> browser(
            final HttpClient client, final URI uri, final String authorization, final String origin, final String site)
            throws Exception {
        // Account-backed requests can revalidate the PKCS#12 vault under parallel test load.
        final var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        if (site != null) {
            request.header("Sec-Fetch-Site", site);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> timedGet(final HttpClient client, final URI uri, final String authorization)
            throws Exception {
        final var start = System.nanoTime();
        final var response = browser(client, uri, authorization, null, "same-origin");
        final var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        final var stages = timing(response);
        assertTrue(stages.authMillis() + stages.reportMillis() <= elapsed, "Stages fit inside the full HTTP read");
        return response;
    }

    private Timing timing(final HttpResponse<?> response) {
        assertEquals(200, response.statusCode());
        final var values = response.headers().allValues("Server-Timing");
        assertEquals(1, values.size());
        final var fields = SERVER_TIMING.matcher(values.getFirst());
        assertTrue(fields.matches(), "Expected nonnegative millisecond auth and report stages");
        return new Timing(Long.parseLong(fields.group(1)), Long.parseLong(fields.group(2)));
    }

    private record Timing(long authMillis, long reportMillis) {}

    private HttpClient client() {
        return HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final URI origin,
            final String path,
            final String body,
            final String token,
            final String browserOrigin)
            throws Exception {
        final var request = HttpRequest.newBuilder(origin.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header(
                        "Origin",
                        browserOrigin == null ? origin.getScheme() + "://" + origin.getRawAuthority() : browserOrigin);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
