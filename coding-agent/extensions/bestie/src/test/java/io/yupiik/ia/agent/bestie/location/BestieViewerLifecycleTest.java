/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieInvocationPolicy;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieVaultService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieViewerLifecycleTest {
    @Test
    void daemonSessionsRevokeOnLogoutAndRoleChangesEvenWithManagementDisabled() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", true);
                final var client = HttpClient.newHttpClient()) {
            Files.writeString(directory.resolve("overlay.json"), """
                    {"bestie":{"jwt":{"stateless":false}}}
                    """);
            h.viewer.startDaemon();
            final var origin = h.viewer.origin();
            final var vault = h.vaults.vault();
            vault.createReportUser("Owner", "synthetic-password", Pkcs12Vault.ReportRole.ADMIN);
            final var basic = "Basic "
                    + Base64.getEncoder().encodeToString("Owner:synthetic-password".getBytes(StandardCharsets.UTF_8));
            final var login = request(client, origin, "POST", "/api/bestie-session", basic);
            assertEquals(200, login.statusCode());
            final var loginBody = BestieConfigurationDocument.parse(h.support.mapper(), login.body());
            final var first = "Bearer " + loginBody.get("token");
            final var refresh = "Bearer " + loginBody.get("refreshToken");
            final var refreshPath = "/api/bestie-session/refresh";
            assertEquals(Boolean.FALSE, loginBody.get("management"));
            assertEquals(
                    401, request(client, origin, "POST", refreshPath, first).statusCode());
            assertEquals(
                    401, request(client, origin, "GET", "/api/reports", refresh).statusCode());
            final var rotated = request(client, origin, "POST", refreshPath, refresh);
            assertEquals(200, rotated.statusCode());
            final var rotatedBody = BestieConfigurationDocument.parse(h.support.mapper(), rotated.body());
            assertEquals(loginBody.keySet(), rotatedBody.keySet());
            final var rotatedAccess = "Bearer " + rotatedBody.get("token");
            final var rotatedRefresh = "Bearer " + rotatedBody.get("refreshToken");
            assertNotEquals(first, rotatedAccess);
            assertNotEquals(refresh, rotatedRefresh);
            assertEquals(
                    401, request(client, origin, "POST", refreshPath, refresh).statusCode());
            assertEquals(
                    200, request(client, origin, "GET", "/api/reports", first).statusCode());
            assertEquals(
                    404,
                    request(client, origin, "GET", "/api/bestie/activity", first)
                            .statusCode());
            assertEquals(
                    200,
                    request(client, origin, "DELETE", refreshPath, rotatedRefresh)
                            .statusCode());
            assertEquals(
                    401, request(client, origin, "GET", "/api/reports", first).statusCode());

            assertEquals(
                    401,
                    request(client, origin, "GET", "/api/reports", rotatedAccess)
                            .statusCode());

            final var secondLogin = BestieConfigurationDocument.parse(
                    h.support.mapper(),
                    request(client, origin, "POST", "/api/bestie-session", basic)
                            .body());
            assertEquals(
                    200,
                    request(client, origin, "DELETE", "/api/bestie-session", "Bearer " + secondLogin.get("token"))
                            .statusCode());
            assertEquals(
                    401,
                    request(client, origin, "POST", refreshPath, "Bearer " + secondLogin.get("refreshToken"))
                            .statusCode());

            final var thirdLogin = BestieConfigurationDocument.parse(
                    h.support.mapper(),
                    request(client, origin, "POST", "/api/bestie-session", basic)
                            .body());
            final var identity = vault.reportIdentities().getFirst();
            vault.changeReportUserRole("Owner", Pkcs12Vault.ReportRole.VIEWER, identity.revision());
            assertEquals(
                    401,
                    request(client, origin, "POST", refreshPath, "Bearer " + thirdLogin.get("refreshToken"))
                            .statusCode());
            assertEquals(
                    401,
                    request(client, origin, "GET", "/api/bestie-session", "Bearer " + thirdLogin.get("token"))
                            .statusCode());
        }
    }

    private static HttpResponse<String> request(
            final HttpClient client,
            final URI origin,
            final String method,
            final String path,
            final String authorization)
            throws Exception {
        return client.send(
                HttpRequest.newBuilder(origin.resolve(path))
                        .header("Authorization", authorization)
                        .method(method, HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @TempDir
    Path directory;

    @Test
    void inspectionAndDisabledDaemonDoNotBindPublishOrUnlock() throws Exception {
        try (final var h = new Harness("{}", false)) {
            assertEquals(0, h.acquisitions.get());
            assertFalse(Files.exists(h.home.resolve("secrets")));
            assertEquals("readiness-unknown", h.viewer.location("probe").servingStatus());
            h.viewer.startDaemon();
            assertEquals(0, h.acquisitions.get());
            assertFalse(Files.exists(h.home.resolve("viewer-control")));
            assertFalse(Files.exists(h.home.resolve("secrets")));
            assertThrows(IllegalStateException.class, h.viewer::origin);
            assertThrows(IllegalStateException.class, h.viewer::createPairing);
            assertThrows(IllegalStateException.class, h.viewer::startDaemon);
        }
    }

    @Test
    void daemonUsesVaultUsersExactLocalhostBrowserAliasAndVerifiedLiteralDiscovery() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", true)) {
            h.vaults.vault().createReportUser("Reader", "private-password");
            final var before = h.support.journal().snapshot();
            h.viewer.startDaemon();
            final var browser = h.viewer.origin();
            assertEquals("localhost", browser.getHost());
            assertTrue(browser.getPort() > 0);
            final var discovery = awaitVerifiedLocation(h.viewer);
            assertEquals(browser.resolve("reports/probe").toString(), discovery.viewerUrl());
            assertTrue(Files.readString(h.home.resolve("viewer-control/location"))
                    .endsWith("http://127.0.0.1:" + browser.getPort() + "\n"));
            final var literal = URI.create("http://127.0.0.1:" + browser.getPort() + "/");
            assertThrows(IllegalStateException.class, h.viewer::createPairing);
            final var challenge = exchange(literal, browser.getRawAuthority(), null, null);
            assertTrue(challenge.startsWith("HTTP/1.1 401"), challenge);
            assertFalse(challenge.toLowerCase(Locale.ROOT).contains("www-authenticate: basic"), challenge);
            // The real vault KDF runs before response headers. This bound is for the test client only.
            final var authenticated = exchange(
                    literal,
                    browser.getRawAuthority(),
                    "http://" + browser.getRawAuthority(),
                    "Reader:private-password",
                    15_000);
            assertTrue(authenticated.startsWith("HTTP/1.1 200"), authenticated);
            assertTrue(
                    exchange(literal, literal.getRawAuthority(), null, "Reader:private-password")
                            .startsWith("HTTP/1.1 403"),
                    "Literal discovery must not widen browser Host admission");
            assertTrue(exchange(literal, "LOCALHOST:" + browser.getPort(), null, "Reader:private-password")
                    .startsWith("HTTP/1.1 403"));
            assertTrue(exchange(
                            literal,
                            "localhost:" + (browser.getPort() == 65535 ? 1 : browser.getPort() + 1),
                            null,
                            "Reader:private-password")
                    .startsWith("HTTP/1.1 403"));
            assertTrue(exchange(
                            literal,
                            browser.getRawAuthority(),
                            "http://localhost.invalid:" + browser.getPort(),
                            "Reader:private-password")
                    .startsWith("HTTP/1.1 403"));
            h.vaults.vault().removeReportUser("Reader");
            // Vault authentication still runs the password KDF for a removed user.
            assertTrue(
                    exchange(literal, browser.getRawAuthority(), null, "Reader:private-password", 15_000)
                            .startsWith("HTTP/1.1 401"),
                    "A removed user cannot reuse browser Basic credentials");
            assertEquals(before, h.support.journal().snapshot());
            h.viewer.close();
            h.viewer.close();
            assertEquals("readiness-unknown", h.viewer.location("probe").servingStatus());
            assertFalse(Files.exists(h.home.resolve("viewer-control/location")));
            assertThrows(IllegalStateException.class, h.viewer::startDaemon);
            assertThrows(IllegalStateException.class, h.viewer::origin);
            assertTrue(h.vaults.vault().isUnlocked(), "Viewer shutdown does not own the shared vault");
        }
    }

    @Test
    void daemonUsesTheGlobalFailureLimitOverride() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", true)) {
            Files.writeString(directory.resolve("overlay.json"), """
                    {"bestie":{"reports":{"http":{"maxFailedAuthChecksPerMinute":1,"maxConcurrentAuthChecks":2}}}}
                    """);
            // Exercise the configured limit without repeating the vault password KDF from the lifecycle test.
            final var invalid = "Reader:";
            h.viewer.startDaemon();
            final var browser = h.viewer.origin();
            final var literal = URI.create("http://127.0.0.1:" + browser.getPort() + "/");
            assertTrue(
                    exchange(literal, browser.getRawAuthority(), null, invalid).startsWith("HTTP/1.1 401"));
            assertTrue(
                    exchange(literal, browser.getRawAuthority(), null, invalid).startsWith("HTTP/1.1 429"));
            h.support.clock().set(60001);
            assertTrue(
                    exchange(literal, browser.getRawAuthority(), null, invalid).startsWith("HTTP/1.1 401"));
        }
    }

    @Test
    void enabledDaemonFailsBeforePublicationWhenUnattendedUnlockIsUnavailable() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", false)) {
            assertThrows(RuntimeException.class, h.viewer::startDaemon);
            assertEquals(1, h.acquisitions.get());
            assertFalse(Files.exists(h.home.resolve("viewer-control")));
            assertEquals("readiness-unknown", h.viewer.location("probe").servingStatus());
            assertThrows(IllegalStateException.class, h.viewer::startDaemon);
        }
    }

    @Test
    void standaloneDoesNotRequireAVaultAndKeepsPairing() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", false)) {
            h.viewer.startStandalone("http://127.0.0.1:1");
            final var origin = h.viewer.origin();
            assertEquals("127.0.0.1", origin.getHost());
            assertEquals(
                    origin.resolve("reports/probe").toString(),
                    awaitVerifiedLocation(h.viewer).viewerUrl());
            assertNotNull(h.viewer.createPairing());
            assertEquals(0, h.acquisitions.get());
            assertFalse(Files.exists(h.home.resolve("secrets")));
        }
    }

    @Test
    void bindConflictClosesFailedGenerationWithoutPublicationOrRetry() throws Exception {
        try (final var blocker = new ServerSocket()) {
            blocker.bind(new InetSocketAddress("127.0.0.1", 0));
            try (final var h = new Harness("{\"enabled\":true,\"port\":" + blocker.getLocalPort() + "}", true)) {
                assertThrows(RuntimeException.class, h.viewer::startDaemon);
                assertFalse(Files.exists(h.home.resolve("viewer-control/location")));
                assertThrows(IllegalStateException.class, h.viewer::startDaemon);
                assertFalse(blocker.isClosed(), "A failed viewer must not close another listener");
            }
        }
    }

    @Test
    void closingUnusedLifecyclePreventsAllFutureStartsWithoutUnlock() throws Exception {
        try (final var h = new Harness("{\"enabled\":true,\"port\":0}", false)) {
            h.viewer.close();
            assertThrows(IllegalStateException.class, h.viewer::startDaemon);
            assertThrows(IllegalStateException.class, () -> h.viewer.startStandalone("http://127.0.0.1:1"));
            assertEquals(0, h.acquisitions.get());
            assertFalse(Files.exists(h.home.resolve("viewer-control")));
        }
    }

    private static ReportHttpService.Location awaitVerifiedLocation(final BestieViewerLifecycle viewer)
            throws Exception {
        // A single proof attempt has its own short production deadline. Assert eventual publication
        // and a verified reply, not that a cold HTTP thread is scheduled on the first attempt.
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        var location = viewer.location("probe");
        while (!"ready".equals(location.servingStatus()) && System.nanoTime() < deadline) {
            Thread.sleep(20);
            location = viewer.location("probe");
        }
        assertEquals("ready", location.servingStatus());
        return location;
    }

    private static String exchange(final URI literal, final String host, final String origin, final String credentials)
            throws Exception {
        return exchange(literal, host, origin, credentials, 3000);
    }

    // Connect only to a literal address, while independently testing the exact browser Host/Origin.
    private static String exchange(
            final URI literal, final String host, final String origin, final String credentials, final int readTimeout)
            throws Exception {
        try (final var socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(literal.getHost(), literal.getPort()), 1000);
            socket.setSoTimeout(readTimeout);
            final var request = "GET /api/reports HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n"
                    + (origin == null ? "" : "Origin: " + origin + "\r\n")
                    + (credentials == null
                            ? ""
                            : "Authorization: Basic "
                                    + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8))
                                    + "\r\n")
                    + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            // Only status and headers are asserted; do not wait for the connection to close.
            final var headers = new StringBuilder();
            try (final var reader =
                    new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))) {
                for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (line.isEmpty()) {
                        return headers.toString();
                    }
                    headers.append(line).append('\n');
                }
            }
            throw new AssertionError("Incomplete HTTP response headers: " + headers);
        }
    }

    private final class Harness implements AutoCloseable {
        private final Path home = directory.resolve("bestie");
        private final AtomicInteger acquisitions = new AtomicInteger();
        private final ArtifactTestSupport support;
        private final BestieConfigurationTestSupport configurations;
        private final BestieVaultService vaults;
        private final BestieViewerLifecycle viewer;

        private Harness(final String http, final boolean canUnlock) throws Exception {
            Files.createDirectory(
                    home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.writeString(directory.resolve("base.json"), "{\"bestie\":{\"reports\":{\"http\":" + http + "}}}");
            support = new ArtifactTestSupport(directory);
            configurations = new BestieConfigurationTestSupport();
            vaults = BestieVaultService.standalone(
                    home.resolve("secrets"),
                    (policy, purpose) -> {
                        acquisitions.incrementAndGet();
                        assertFalse(policy.interactive());
                        return canUnlock
                                ? CompletableFuture.completedFuture("vault-password".toCharArray())
                                : CompletableFuture.failedFuture(new SecurityException("No unattended credential"));
                    },
                    new BestieInvocationPolicy(false),
                    () -> {},
                    new BestieVaultPrompts());
            final var profile = new BestieProductProfile(
                    directory.resolve("ordinary"),
                    directory.resolve("base.json"),
                    home,
                    directory.resolve("overlay.json"));
            viewer = new BestieViewerLifecycle(
                    configurations.service(profile),
                    support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                    support.mapper(),
                    new BestieManagement.Owner("private-owner"),
                    new BestieUiResources(new ClassLoader() {
                        @Override
                        public InputStream getResourceAsStream(final String name) {
                            return name.startsWith("META-INF/bestie/ui/")
                                    ? new ByteArrayInputStream(
                                            "<!doctype html><title>Viewer</title>".getBytes(StandardCharsets.UTF_8))
                                    : null;
                        }
                    }),
                    support.clock(),
                    new ViewerLocationAuthority(home),
                    vaults,
                    null);
        }

        @Override
        public void close() {
            try (support;
                    configurations;
                    vaults;
                    viewer) {
                // Reverse dependency order; the viewer never owns the shared vault or report store.
            }
        }
    }
}
