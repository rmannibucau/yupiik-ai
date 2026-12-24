/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.maven;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.maven.MavenConfiguration.Repository;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MavenResolverTest {
    private static final String GAV = "org.example:demo:1.0";
    private static final String ARTIFACT = "org/example/demo/1.0/demo-1.0.jar";

    @TempDir
    Path repository;

    @Test
    void fusionBindsLocalRepositoryAndOrderedRepositories() {
        final var values = Map.of(
                "yca.maven.localRepository",
                repository.toString(),
                "yca.maven.repositories.length",
                "2",
                "yca.maven.repositories.0.id",
                "internal",
                "yca.maven.repositories.0.url",
                "https://example.test/one/",
                "yca.maven.repositories.0.includes",
                "org/example",
                "yca.maven.repositories.0.allowCredentialsOverHttp",
                "true",
                "yca.maven.repositories.1.url",
                "https://example.test/two/",
                "yca.maven.settingsXml",
                repository.resolve("settings.xml").toString(),
                "yca.maven.maxDownloadBytes",
                "4294967296");
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new SimpleMavenResolverModule())
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ConfigurationSource.class, () -> values::get))
                        .start();
                final var config = container.lookup(MavenConfiguration.class)) {
            assertEquals(repository.toString(), config.instance().localRepository());
            assertEquals(
                    List.of(
                            new Repository(
                                    "internal", "https://example.test/one/", null, List.of("org/example"), null, true),
                            new Repository(null, "https://example.test/two/")),
                    config.instance().repositories());
            assertEquals(
                    repository.resolve("settings.xml").toString(),
                    config.instance().settingsXml());
            assertEquals(4294967296L, config.instance().maxDownloadBytes());
        }
    }

    @Test
    void fusionDefaultsToLocalOnly() {
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new SimpleMavenResolverModule())
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ConfigurationSource.class, () -> key -> null))
                        .start();
                final var config = container.lookup(MavenConfiguration.class)) {
            assertEquals(
                    Path.of(System.getProperty("user.home", "."), ".m2", "repository")
                            .toString(),
                    config.instance().localRepository());
            assertTrue(config.instance().repositories().isEmpty());
            assertEquals(100L * 1024 * 1024, config.instance().maxDownloadBytes());
            assertEquals(
                    System.getProperty("yca.maven.settingsXml"),
                    config.instance().settingsXml());
            assertEquals(
                    Path.of(System.getProperty("user.home", "."), ".m2", "settings.xml")
                            .toString(),
                    new MavenConfiguration(repository.toString(), List.of()).settingsXml());
        }
    }

    @Test
    void followsRedirectsWhenEnabledOnTheSuppliedClient() throws Exception {
        final var jar = jarFixture();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()) {
            server.createContext("/" + ARTIFACT, exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Location", "/release.jar");
                    exchange.sendResponseHeaders(302, -1);
                }
            });
            server.createContext("/release.jar", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, jar.length);
                    exchange.getResponseBody().write(jar);
                }
            });
            server.start();
            final var configuration = new MavenConfiguration(
                    repository.toString(),
                    List.of(new Repository(
                            null, "http://127.0.0.1:" + server.getAddress().getPort())));
            final var resolver = new MavenResolver(configuration, client);
            assertArrayEquals(jar, Files.readAllBytes(resolver.resolve(GAV)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localUsesOnlyExactJarPaths() throws Exception {
        try (final var client = HttpClient.newHttpClient()) {
            final var resolver =
                    new MavenResolver(new MavenConfiguration(repository.toString(), List.of(), null, 1), client);
            assertThrows(NoSuchFileException.class, () -> resolver.local(GAV));
            assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            for (final var invalid : List.of(
                    "org..example:a:1",
                    "../example:a:1",
                    "org.example:..:1",
                    "org.example:a:%2e%2e",
                    "org.example:a:1/2",
                    "org.example:a:[1,2)",
                    "org.example:a:RELEASE",
                    "org.example:a:LATEST",
                    "org.example:a:jar:1",
                    "org.example:a:")) {
                assertThrows(IllegalArgumentException.class, () -> resolver.local(invalid), invalid);
                assertThrows(IllegalArgumentException.class, () -> resolver.resolve(invalid), invalid);
            }
            final var artifact = repository.resolve(ARTIFACT);
            Files.createDirectories(artifact.getParent());
            Files.write(artifact, jarFixture());
            assertEquals(artifact, resolver.local(GAV));
            assertEquals(artifact, resolver.resolve(GAV));
        }
    }

    @Test
    void orderedHttpFallbackCachesExactArtifactButLocalNeverDownloads() throws Exception {
        final var jar = jarFixture();
        final var requests = new ConcurrentLinkedQueue<String>();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newHttpClient()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    final var path = exchange.getRequestURI().getPath();
                    requests.add(exchange.getRequestMethod() + ' ' + path);
                    if (path.equals("/first/" + ARTIFACT)) {
                        final var bytes = "<html>not an artifact</html>".getBytes(UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } else if (path.equals("/second/" + ARTIFACT)) {
                        exchange.sendResponseHeaders(200, jar.length);
                        exchange.getResponseBody().write(jar);
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                    }
                }
            });
            server.start();
            final var base = "http://127.0.0.1:" + server.getAddress().getPort();
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            repository.toString(),
                            List.of(
                                    new Repository("skip", base + "/skip", null, List.of("org/examples"), null, false),
                                    new Repository(
                                            "exclude",
                                            base + "/exclude",
                                            null,
                                            List.of("org/example"),
                                            List.of("./org/example/demo/"),
                                            false),
                                    new Repository(null, base + "/first", null, List.of("org/./example/"), null, false),
                                    new Repository(null, base + "/second/")),
                            null,
                            jar.length),
                    client);
            assertThrows(NoSuchFileException.class, () -> resolver.local(GAV));
            assertTrue(requests.isEmpty());
            final var artifact = resolver.resolve(GAV);
            assertEquals(repository.resolve(ARTIFACT), artifact);
            assertArrayEquals(jar, Files.readAllBytes(artifact));
            assertEquals(artifact, resolver.resolve(GAV));
            assertEquals(List.of("GET /first/" + ARTIFACT, "GET /second/" + ARTIFACT), new ArrayList<>(requests));
            try (final var files = Files.list(artifact.getParent())) {
                assertEquals(List.of(artifact), files.toList());
            }
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oversizedDownloadsNeverPublishAnArtifact(final boolean chunked) throws Exception {
        final var jar = jarFixture();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newHttpClient()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, chunked ? 0 : jar.length);
                    exchange.getResponseBody().write(jar);
                }
            });
            server.start();
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            repository.toString(),
                            List.of(new Repository(
                                    null,
                                    "http://127.0.0.1:" + server.getAddress().getPort())),
                            null,
                            jar.length - 1),
                    client);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertEquals(1, failure.getSuppressed().length);
            assertNoArtifactOrPartialDownload();
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unreadableJarsNeverPublishAnArtifact(final boolean truncated) throws Exception {
        final var jar = jarFixture();
        final var bytes =
                truncated ? Arrays.copyOf(jar, jar.length / 2) : "<html>not an artifact</html>".getBytes(UTF_8);
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newHttpClient()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            repository.toString(),
                            List.of(new Repository(
                                    null,
                                    "http://127.0.0.1:" + server.getAddress().getPort()))),
                    client);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("Downloaded Maven artifact is not a readable JAR", failure.getSuppressed()[0].getMessage());
            assertNoArtifactOrPartialDownload();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedResponsesNeverPublishAnArtifact() throws Exception {
        final var jar = jarFixture();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newHttpClient()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(206, jar.length);
                    exchange.getResponseBody().write(jar);
                }
            });
            server.start();
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            repository.toString(),
                            List.of(new Repository(
                                    null,
                                    "http://127.0.0.1:" + server.getAddress().getPort()))),
                    client);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertEquals(1, failure.getSuppressed().length);
            assertTrue(failure.getSuppressed()[0].getMessage().contains("HTTP 206"));
            assertNoArtifactOrPartialDownload();
        } finally {
            server.stop(0);
        }
    }

    private void assertNoArtifactOrPartialDownload() throws IOException {
        final var artifact = repository.resolve(ARTIFACT);
        assertFalse(Files.exists(artifact));
        try (final var files = Files.list(artifact.getParent())) {
            assertTrue(files.findAny().isEmpty());
        }
    }

    static byte[] jarFixture() throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var jar = new JarOutputStream(bytes)) {
            jar.putNextEntry(new JarEntry("artifact.txt"));
            jar.write("test artifact".getBytes(UTF_8));
            jar.closeEntry();
        }
        return bytes.toByteArray();
    }
}
