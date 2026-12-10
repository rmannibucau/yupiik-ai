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
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieViewerLifecycleTest {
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
            final var discovery = h.viewer.location("probe");
            assertEquals("ready", discovery.servingStatus());
            assertEquals(browser.resolve("reports/probe").toString(), discovery.viewerUrl());
            assertTrue(Files.readString(h.home.resolve("viewer-control/location"))
                    .endsWith("http://127.0.0.1:" + browser.getPort() + "\n"));
            final var literal = URI.create("http://127.0.0.1:" + browser.getPort() + "/");
            assertThrows(IllegalStateException.class, h.viewer::createPairing);
            final var challenge = exchange(literal, browser.getRawAuthority(), null, null);
            assertTrue(challenge.startsWith("HTTP/1.1 401"), challenge);
            assertTrue(challenge.toLowerCase(Locale.ROOT).contains("www-authenticate: basic"), challenge);
            assertTrue(exchange(
                            literal,
                            browser.getRawAuthority(),
                            browser.toString().replaceAll("/$", ""),
                            "Reader:private-password")
                    .startsWith("HTTP/1.1 200"));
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
            assertTrue(
                    exchange(literal, browser.getRawAuthority(), null, "Reader:private-password")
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
            assertEquals("127.0.0.1", h.viewer.origin().getHost());
            assertEquals("ready", h.viewer.location("probe").servingStatus());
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

    // Connect only to a literal address, while independently testing the exact browser Host/Origin.
    private String exchange(final URI literal, final String host, final String origin, final String credentials)
            throws Exception {
        try (final var socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(literal.getHost(), literal.getPort()), 1000);
            socket.setSoTimeout(3000);
            final var request = "GET /api/reports HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n"
                    + (origin == null ? "" : "Origin: " + origin + "\r\n")
                    + (credentials == null
                            ? ""
                            : "Authorization: Basic "
                                    + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8))
                                    + "\r\n")
                    + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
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
                    vaults);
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
