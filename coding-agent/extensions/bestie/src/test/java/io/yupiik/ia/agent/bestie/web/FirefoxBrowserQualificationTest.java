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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagementEndpoints;
import io.yupiik.ia.agent.bestie.ui.BestieReportUsersPage;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Explicit real-browser qualification; no application bootstrap, paid calls or native services. */
@EnabledIfSystemProperty(named = "bestie.browser", matches = "true")
class FirefoxBrowserQualificationTest {
    @TempDir
    private Path directory;

    @Test
    void realFirefoxPackagedManagementAndViewer() throws Exception {
        final var ui = Path.of(System.getProperty("bestie.browser.ui")).toAbsolutePath();
        assertFalse(
                Files.exists(ui.resolve("META-INF/bestie/ui/viewer.html")), "Only the shared shell should be built");
        final var mutations = new AtomicInteger();
        final var activityReads = new AtomicInteger();
        // A fresh result per attempt: never accept or overwrite a preceding browser result.
        final var resultFile = Files.createTempDirectory(
                        Path.of("target"),
                        "firefox-qualification-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                .resolve("result.json")
                .toAbsolutePath();
        final var owner = new BestieManagement.Owner("browser-fixture-owner");
        final var accounts = Files.createDirectory(
                directory.resolve("accounts"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var ownerVault = vault(accounts);
                final var daemonVault = vault(accounts)) {
            ownerVault.unlock().toCompletableFuture().get(5, TimeUnit.SECONDS);
            ownerVault.createReportUser("browser-reader", "reader-fixture-only");
            daemonVault.unlock().toCompletableFuture().get(5, TimeUnit.SECONDS);
            qualify(ui, resultFile, owner, ownerVault, daemonVault, mutations, activityReads);
        }
    }

    private Pkcs12Vault vault(final Path accounts) throws Exception {
        return new Pkcs12Vault(
                accounts,
                (policy, purpose) -> completedFuture("vault-fixture-only".toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {});
    }

    private void qualify(
            final Path ui,
            final Path resultFile,
            final BestieManagement.Owner owner,
            final Pkcs12Vault ownerVault,
            final Pkcs12Vault daemonVault,
            final AtomicInteger mutations,
            final AtomicInteger activityReads)
            throws Exception {
        final var management = new BestieManagement(Map.of(
                "report-users",
                BestieReportUsersPage.standalone(owner, () -> ownerVault, Runnable::run, ignored -> {}),
                "tasks",
                new BestieManagement.Port() {
                    @Override
                    public CompletionStage<BestieManagement.View> read(
                            final BestieManagement.Owner selected, final String target) {
                        assertEquals(owner, selected);
                        return completedFuture(new BestieManagement.View(
                                "tasks", "browser-revision", "ready", "Browser fixture", List.of(), List.of()));
                    }

                    @Override
                    public CompletionStage<BestieManagement.Result> mutate(
                            final BestieManagement.Owner selected, final BestieManagement.Command command) {
                        assertEquals(owner, selected);
                        mutations.incrementAndGet();
                        throw new SecurityException("Qualification fixture is read only");
                    }
                },
                "activity",
                new BestieManagement.Port() {
                    @Override
                    public CompletionStage<BestieManagement.View> read(
                            final BestieManagement.Owner selected, final String target) {
                        assertEquals(owner, selected);
                        final var revision = Integer.toString(activityReads.incrementAndGet());
                        return completedFuture(new BestieManagement.View(
                                "activity",
                                revision,
                                "partial",
                                "Persisted fixture, not live readiness",
                                List.of(new BestieManagement.Row(
                                        "activity",
                                        revision,
                                        "Activity and storage monitoring",
                                        Map.of(
                                                "refreshIntervalMillis",
                                                1000,
                                                "committedRevision",
                                                revision,
                                                "work",
                                                Map.of("status", "last-recorded", "waiting", 2),
                                                "storage",
                                                List.of(Map.of(
                                                        "category",
                                                        "workspaces",
                                                        "status",
                                                        "partial",
                                                        "observedBytes",
                                                        12))),
                                        List.of())),
                                List.of()));
                    }

                    @Override
                    public CompletionStage<BestieManagement.Result> mutate(
                            final BestieManagement.Owner selected, final BestieManagement.Command command) {
                        mutations.incrementAndGet();
                        throw new SecurityException("Activity fixture is read only");
                    }
                }));
        try (final var support = new ArtifactTestSupport(directory);
                final var loader = new URLClassLoader(new URL[] {ui.toUri().toURL()}, null);
                final var capabilities =
                        new BestieAccessCapabilities(support.clock(), Set.of("manage", "rpc", "stream"));
                final var server = new BestieManagementHttpServer(
                        "127.0.0.1",
                        0,
                        management,
                        owner,
                        capabilities,
                        new BestieUiResources(loader),
                        support.mapper())) {
            final var now = System.currentTimeMillis();
            support.clock().set(now);
            final var reports = new ReportService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 300000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("reports"));
            final var context = new ReportService.Context("task", "run", "invocation", "attempt", "v1");
            // Exercise the production sanitizer as well as the real browser boundary.
            final var hostile = "<p style='background-color:#165c35'>QUALIFIED_STATIC_REPORT</p>"
                    + "<script>parent.document.body.dataset.compromised='yes'</script>"
                    + "<form action='http://127.0.0.1:1/leak'><input name=leak></form>"
                    + "<img src='http://127.0.0.1:1/leak' onerror='parent.compromised=true'>"
                    + "<a href='http://127.0.0.1:1/leak' target=_top>escape</a>"
                    + "<a href='https://github.com/acme/demo/pull/42' target=_top rel=opener>Review PR</a>";
            final var expiry = reports.publish(
                    "publish-expiry",
                    0,
                    context,
                    "Expiry",
                    "Summary",
                    Duration.ofSeconds(60),
                    hostile.getBytes(StandardCharsets.UTF_8));
            final var revoked = reports.publish(
                    "publish-revocation",
                    support.journal().snapshot().revision(),
                    new ReportService.Context("task", "run", "invocation-2", "attempt", "v1"),
                    "Revocation",
                    "Summary",
                    Duration.ofMinutes(5),
                    hostile.getBytes(StandardCharsets.UTF_8));
            server.start();
            final var base = "http://127.0.0.1:" + server.port();
            try (final var viewer = new BestieReportViewer(
                            new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, base),
                            reports,
                            support.mapper(),
                            owner,
                            new BestieUiResources(loader),
                            support.clock());
                    final var basicViewer = new BestieReportViewer(
                            new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true),
                            reports,
                            support.mapper(),
                            owner,
                            new BestieUiResources(loader),
                            support.clock(),
                            (user, password) ->
                                    user.equals("timing-reader") && password.equals("timing-fixture-only"));
                    final var daemon = new BestieReportViewer(
                            new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, null, true),
                            reports,
                            support.mapper(),
                            owner,
                            new BestieUiResources(loader),
                            support.clock(),
                            daemonVault,
                            true,
                            (permits, revoke) -> new BestieManagementEndpoints(
                                            management, owner, support.mapper(), null, permits, revoke)
                                    .endpoints())) {
                viewer.start();
                basicViewer.start();
                daemon.start();
                final var process = new ProcessBuilder(
                                System.getProperty("bestie.browser.node", "node"),
                                "src/test/browser/firefox-qualification.mjs",
                                directory.toString())
                        .redirectErrorStream(true)
                        .start();
                try (final var input = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8)) {
                    input.println(support.mapper()
                            .toString(Map.of(
                                    "management",
                                    base,
                                    "managementPairing",
                                    capabilities.createPairing(),
                                    "viewer",
                                    viewer.location(expiry.reportId()).viewerUrl(),
                                    "basicViewer",
                                    basicViewer.location(expiry.reportId()).viewerUrl(),
                                    "daemon",
                                    daemon.location(expiry.reportId()).viewerUrl(),
                                    "viewerPairing",
                                    viewer.createPairing(),
                                    "secondPairing",
                                    viewer.createPairing(),
                                    "revokedId",
                                    revoked.reportId(),
                                    "now",
                                    now,
                                    "result",
                                    resultFile.toString())));
                    final var completed = new CompletableFuture<Void>();
                    Thread.ofVirtual().start(() -> {
                        try (final var output = new BufferedReader(
                                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = output.readLine()) != null) {
                                switch (line) {
                                    case "STATE" -> input.println(mutations.get());
                                    case "EXPIRE" -> {
                                        support.clock().set(now + 60000);
                                        input.println("OK");
                                    }
                                    case "REMOVE" -> {
                                        reports.remove(
                                                "browser-remove",
                                                support.journal().snapshot().revision(),
                                                revoked.reportId());
                                        input.println("OK");
                                    }
                                    default -> System.out.println(line);
                                }
                            }
                            completed.complete(null);
                        } catch (final Throwable failure) {
                            completed.completeExceptionally(failure);
                        }
                    });
                    assertTrue(process.waitFor(100, TimeUnit.SECONDS), "Browser harness deadline exceeded");
                    completed.get(5, TimeUnit.SECONDS);
                    assertEquals(0, process.exitValue(), "Real Firefox harness failed (see browser output)");
                    final var result =
                            (Map<?, ?>) support.mapper().fromString(Object.class, Files.readString(resultFile));
                    assertEquals("passed", result.get("functionality"), "Browser assertions did not pass");
                    final var cleanup = (Map<?, ?>) result.get("cleanup");
                    assertEquals("passed", cleanup.get("status"), "Owned browser-resource cleanup did not pass");
                    assertEquals(List.of(), cleanup.get("failures"));
                    assertEquals("passed", result.get("status"));
                    assertEquals("not-attested-by-browser-harness", result.get("containment"));
                    assertEquals(
                            0, mutations.get(), "Foreign-origin/forged requests must not reach mutation authority");
                } finally {
                    if (process.isAlive()) {
                        process.destroy();
                        if (!process.waitFor(5, TimeUnit.SECONDS)) {
                            process.destroyForcibly();
                            assertTrue(
                                    process.waitFor(5, TimeUnit.SECONDS), "Node process cleanup remains unconfirmed");
                        }
                    }
                }
            }
        }
    }
}
