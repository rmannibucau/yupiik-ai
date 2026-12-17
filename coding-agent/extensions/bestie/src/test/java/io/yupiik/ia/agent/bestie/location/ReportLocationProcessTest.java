/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// Whole-journey liveness bound for child startup, control replies and exit (including two generations).
// This does not change report expiry, navigation fencing, or HTTP request timeouts.
@Timeout(240)
class ReportLocationProcessTest {
    @Test
    void orderlyListenerCloseFencesNavigationBeforeChildJvmExits(@TempDir final Path root, final TestReporter reporter)
            throws Exception {
        exercise(root, reporter, context -> {
            try (final var child = new Child(context, "orderly")) {
                final var url = child.start();
                context.ready(url);
                context.authorizedContent(child, url);
                final var saved = Files.readString(context.source());
                assertEquals("closed", child.command("CLOSE").get("state"));
                assertTrue(child.process.isAlive(), "Listener close is proved separately from host exit");
                assertFalse(Files.exists(context.source()), "Orderly close removes its own publication");
                context.unknown();
                replace(context.source(), saved);
                context.unknown();
                child.exit();
                assertEquals(0, child.process.exitValue());
                context.unknown();
            }
        });
    }

    @Test
    void abruptChildCrashLeavesOriginalMetadataButCannotReviveNavigation(
            @TempDir final Path root, final TestReporter reporter) throws Exception {
        exercise(root, reporter, context -> {
            try (final var child = new Child(context, "crash")) {
                final var url = child.start();
                context.ready(url);
                context.authorizedContent(child, url);
                final var saved = Files.readString(context.source());
                final var inode = Files.getAttribute(context.source(), "unix:ino");
                child.write("CRASH");
                child.process.onExit().get(60, TimeUnit.SECONDS);
                assertEquals(23, child.process.exitValue(), "Runtime.halt bypasses orderly close and hooks");
                assertEquals(saved, Files.readString(context.source()));
                assertEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                context.unknown();
                // Keep the original inode allocated so replacement cannot accidentally reuse it.
                final var stale = context.source().resolveSibling("crashed-inode");
                Files.move(context.source(), stale, StandardCopyOption.ATOMIC_MOVE);
                replace(context.source(), saved);
                assertNotEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                context.unknown();
                Files.move(
                        stale, context.source(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                assertEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                context.unknown();
            }
        });
    }

    @Test
    void separateChildGenerationsAndLiveInodeReplacementFailClosedWithoutRevokingContentAuth(
            @TempDir final Path root, final TestReporter reporter) throws Exception {
        exercise(root, reporter, context -> {
            try (final var old = new Child(context, "old");
                    final var current = new Child(context, "current")) {
                final var oldUrl = old.start();
                context.ready(oldUrl);
                final var stale = Files.readString(context.source());
                final var currentUrl = current.start();
                assertNotEquals(oldUrl, currentUrl);
                assertNotEquals(old.process.pid(), current.process.pid());
                context.ready(currentUrl);
                assertEquals("closed", old.command("CLOSE").get("state"));
                context.ready(currentUrl);
                final var document = Files.readString(context.source());
                final var inode = Files.getAttribute(context.source(), "unix:ino");
                final var held = context.source().resolveSibling("held-current-inode");
                Files.move(context.source(), held, StandardCopyOption.ATOMIC_MOVE);
                replace(context.source(), document);
                assertNotEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                assertEquals(document, Files.readString(context.source()));
                context.unknown();
                context.authorizedContent(current, currentUrl);
                replace(context.source(), stale);
                context.unknown();
                assertEquals("closed", current.command("CLOSE").get("state"));
                Files.move(held, context.source(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                assertEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                context.unknown();
            }
        });
    }

    private void exercise(final Path root, final TestReporter reporter, final Exercise exercise) throws Exception {
        final var home = root.resolve("bestie");
        Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(root.resolve("configuration.json"), "{}");
        final var args = List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            final var seed = support.reports(home, ArtifactTestSupport.budget())
                    .publish(
                            "seed-process",
                            0,
                            new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                            "Title",
                            "Summary",
                            Duration.ofSeconds(1),
                            "<p>Private process content</p>".getBytes(US_ASCII));
            // Publication and time are fixtures. Parent report service, journal, owner, management and
            // location consumer use normal generated production bindings, not substituted report ports.
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new FusionModule() {
                                @Override
                                public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                    return (runtime, bean) -> {
                                        if (bean.type() == Clock.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, Clock.class, support::clock);
                                        }
                                        if (bean.type() == ChatClient.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ChatClient.class, () -> {
                                                        throw new AssertionError("Location read resolved ChatClient");
                                                    });
                                        }
                                        if (bean.type() == ProviderManager.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ProviderManager.class, () -> {
                                                        throw new AssertionError(
                                                                "Location read resolved ProviderManager");
                                                    });
                                        }
                                        return bean;
                                    };
                                }
                            })
                            .start();
                    final var management = container.lookup(BestieManagement.class);
                    final var owner = container.lookup(BestieManagement.Owner.class);
                    final var mapper = container.lookup(JsonMapper.class);
                    final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage"));
                    final var server = new BestieManagementHttpServer(
                            "127.0.0.1",
                            0,
                            management.instance(),
                            owner.instance(),
                            capabilities,
                            ReportLocationProcessFixture.resources(),
                            mapper.instance());
                    final var client = HttpClient.newBuilder()
                            .proxy(ProxySelector.of(null))
                            .connectTimeout(Duration.ofSeconds(3))
                            .build()) {
                server.start();
                final var origin = URI.create("http://127.0.0.1:" + server.port());
                final var pair = send(
                        client,
                        origin,
                        "/api/pair",
                        null,
                        mapper.instance().toString(Map.of("credential", capabilities.createPairing())),
                        null);
                assertEquals(200, pair.statusCode(), pair.body());
                final var token = (String)
                        ((Map<?, ?>) mapper.instance().fromString(Object.class, pair.body())).get("accessCapability");
                final var context =
                        new Context(home, seed.reportId(), origin, token, mapper.instance(), client, reporter);
                context.unknown();
                assertFalse(Files.exists(home.resolve("viewer-control")), "Reading must not start a viewer");
                final var before = support.journal().snapshot();
                exercise.run(context);
                assertEquals(before, support.journal().snapshot(), "Location lifecycle has no journal authority");
            }
        }
    }

    private record Context(
            Path home,
            String report,
            URI origin,
            String token,
            JsonMapper mapper,
            HttpClient client,
            TestReporter reporter) {
        private Path source() {
            return home.resolve("viewer-control/location");
        }

        private Map<?, ?> location() throws Exception {
            final var response = send(client, origin, "/api/bestie/reports", token, null, null);
            assertEquals(200, response.statusCode(), response.body());
            assertFalse(response.body().contains("Private process content"));
            if (Files.exists(source())) {
                final var parts = Files.readString(source()).split("\n");
                assertFalse(response.body().contains(parts[1]));
                assertFalse(response.body().contains(parts[2]));
            }
            final var document = (Map<?, ?>) mapper.fromString(Object.class, response.body());
            final var rows = (List<?>) document.get("rows");
            assertEquals(1, rows.size());
            final var row = (Map<?, ?>) rows.getFirst();
            assertEquals(report, row.get("id"));
            assertEquals("published", ((Map<?, ?>) row.get("fields")).get("status"));
            return (Map<?, ?>) ((Map<?, ?>) row.get("fields")).get("location");
        }

        private void ready(final String url) throws Exception {
            // Establish actual HTTP dispatch readiness independently of the bounded
            // location proof. A bound cold listener is not a completed HTTP exchange.
            // This is one ordinary unauthenticated request, not a retry of the location probe.
            assertEquals(
                    401, send(client, URI.create(url), "/", null, null, null).statusCode());
            final var location = location();
            assertEquals(report, location.get("reportId"));
            assertEquals("ready", location.get("servingStatus"));
            assertEquals(url, location.get("viewerUrl"));
            final var actual = URI.create(url);
            assertEquals("127.0.0.1", actual.getHost());
            assertNotEquals(origin.getPort(), actual.getPort());
            assertEquals("/reports/" + report, actual.getPath());
            assertNull(actual.getUserInfo());
            assertNull(actual.getQuery());
            assertNull(actual.getFragment());
        }

        private void unknown() throws Exception {
            final var location = location();
            assertEquals("readiness-unknown", location.get("servingStatus"));
            assertNull(location.get("viewerUrl"));
        }

        private void authorizedContent(final Child child, final String url) throws Exception {
            final var viewer = URI.create(url).resolve("/");
            final var path = "/api/reports/" + report + "/content";
            assertEquals(401, send(client, viewer, path, null, null, null).statusCode());
            assertEquals(401, send(client, viewer, path, token, null, null).statusCode());
            final var parts = Files.readString(source()).split("\n");
            for (final var control : List.of(parts[1], parts[2])) {
                assertEquals(
                        401, send(client, viewer, path, control, null, null).statusCode());
            }
            final var credential = (String) child.command("PAIR").get("credential");
            final var body = mapper.toString(Map.of("credential", credential));
            final var pair = send(client, viewer, "/api/pair", null, body, null);
            assertEquals(200, pair.statusCode(), pair.body());
            final var viewerToken =
                    (String) ((Map<?, ?>) mapper.fromString(Object.class, pair.body())).get("accessCapability");
            assertEquals(
                    401, send(client, viewer, "/api/pair", null, body, null).statusCode());
            assertEquals(
                    401,
                    send(client, origin, "/api/bestie/reports", viewerToken, null, null)
                            .statusCode());
            assertEquals(
                    403,
                    send(client, viewer, path, viewerToken, null, origin.toString())
                            .statusCode());
            final var content = send(client, viewer, path, viewerToken, null, null);
            assertEquals(200, content.statusCode(), content.body());
            assertTrue(content.body().contains("<p>Private process content</p>"));
            assertEquals(
                    "private, no-store, max-age=0",
                    content.headers().firstValue("cache-control").orElseThrow());
        }
    }

    private static HttpResponse<String> send(
            final HttpClient client,
            final URI origin,
            final String path,
            final String token,
            final String body,
            final String browserOrigin)
            throws Exception {
        final var request = HttpRequest.newBuilder(origin.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header(
                        "origin",
                        browserOrigin == null ? origin.getScheme() + "://" + origin.getRawAuthority() : browserOrigin);
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void replace(final Path source, final String document) throws Exception {
        final var temporary = Files.createTempFile(
                source.getParent(),
                "process-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(temporary, document);
        Files.move(temporary, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static final class Child implements AutoCloseable {
        private final Context context;
        private final Process process;
        private final BufferedReader replies;
        private final BufferedWriter commands;
        private final ExecutorService reader;

        private Child(final Context context, final String name) throws Exception {
            this.context = context;
            final var before = Files.exists(context.source()) ? Files.readString(context.source()) : null;
            final var inode = before == null ? null : Files.getAttribute(context.source(), "unix:ino");
            process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-Xmx160m",
                            "-XX:ActiveProcessorCount=2",
                            "-XX:TieredStopAtLevel=1",
                            "-XX:+UseSerialGC",
                            "--enable-native-access=ALL-UNNAMED",
                            "-cp",
                            System.getProperty("java.class.path"),
                            ReportLocationProcessFixture.class.getName(),
                            context.home().toString(),
                            context.origin().toString(),
                            context.report())
                    .redirectError(context.home().resolve(name + ".stderr").toFile())
                    .start();
            reader = Executors.newVirtualThreadPerTaskExecutor();
            replies = new BufferedReader(new InputStreamReader(process.getInputStream(), US_ASCII));
            commands = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), US_ASCII));
            try {
                final var constructed = reply();
                assertEquals("constructed", constructed.get("state"));
                assertEquals(process.pid(), ((Number) constructed.get("pid")).longValue());
                assertNotEquals(ProcessHandle.current().pid(), process.pid());
                assertEquals(
                        ProcessHandle.current().pid(),
                        process.toHandle().parent().orElseThrow().pid());
                assertEquals(
                        before,
                        Files.exists(context.source()) ? Files.readString(context.source()) : null,
                        "Construction cannot publish or replace a viewer generation");
                if (inode != null) {
                    assertEquals(inode, Files.getAttribute(context.source(), "unix:ino"));
                } else {
                    assertFalse(Files.exists(context.home().resolve("viewer-control")));
                }
                context.reporter()
                        .publishEntry(Map.of(
                                "fixture.role",
                                name,
                                "parent.pid",
                                Long.toString(ProcessHandle.current().pid()),
                                "child.pid",
                                Long.toString(process.pid())));
            } catch (final Exception | Error failure) {
                try {
                    failure.addSuppressed(new IllegalStateException("Child " + process.pid() + " stderr: "
                            + Files.readString(context.home().resolve(name + ".stderr"))));
                } finally {
                    try {
                        close();
                    } catch (final RuntimeException | Error cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        }

        private String start() throws Exception {
            final var response = command("START");
            assertEquals("started", response.get("state"));
            return (String) response.get("url");
        }

        private void write(final String command) throws Exception {
            commands.write(command);
            commands.newLine();
            commands.flush();
        }

        private Map<?, ?> command(final String command) throws Exception {
            write(command);
            return reply();
        }

        private Map<?, ?> reply() throws Exception {
            final var line = reader.submit(replies::readLine).get(60, TimeUnit.SECONDS);
            assertNotNull(line, "Child control EOF; inspect fixture stderr in the temporary home");
            return (Map<?, ?>) context.mapper().fromString(Object.class, line);
        }

        private void exit() throws Exception {
            write("EXIT");
            process.onExit().get(60, TimeUnit.SECONDS);
        }

        @Override
        @SuppressWarnings("try") // The redirected error stream still belongs to this fixture host.
        public void close() {
            try {
                try {
                    if (process.isAlive()) {
                        exit();
                    }
                } finally {
                    try {
                        if (process.isAlive()) {
                            process.destroyForcibly();
                        }
                        process.onExit().get(60, TimeUnit.SECONDS);
                    } finally {
                        try (commands;
                                replies;
                                final var errors = process.getErrorStream()) {
                            // The host has exited before its control streams are reclaimed.
                        } finally {
                            reader.shutdownNow();
                            assertTrue(reader.awaitTermination(60, TimeUnit.SECONDS), "Bounded control reader cleanup");
                        }
                    }
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted fixture cleanup", interrupted);
            } catch (final Exception failure) {
                throw new IllegalStateException("Fixture cleanup failed", failure);
            }
        }
    }

    @FunctionalInterface
    private interface Exercise {
        void run(Context context) throws Exception;
    }
}
