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

import static io.yupiik.ia.agent.maven.MavenResolverTest.jarFixture;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.maven.MavenConfiguration.Repository;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenSettingsResolutionTest {
    private static final String GAV = "org.example:demo:1.0";
    private static final String ARTIFACT = "org/example/demo/1.0/demo-1.0.jar";

    @TempDir
    Path directory;

    @Test
    void scopesInterpolatedCredentialsAndNeverFollowsRedirects() throws Exception {
        final var jar = jarFixture();
        final var env = System.getenv("PATH");
        final var requests = new ConcurrentLinkedQueue<Request>();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final var property = "test.maven.settingsResolution.password";
        final var password = "test-$1\\value";
        final var previous = System.setProperty(property, password);
        final var base = "http://127.0.0.1:" + server.getAddress().getPort();
        try (final var client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    final var path = exchange.getRequestURI().getPath();
                    final var headers = exchange.getRequestHeaders();
                    requests.add(
                            new Request(path, headers.getFirst("Authorization"), headers.getFirst("X-Test-Token")));
                    if (path.startsWith("/private/")) {
                        exchange.getResponseHeaders().set("Location", base + "/redirect");
                        exchange.sendResponseHeaders(302, -1);
                    } else if (path.equals("/public=repo/" + ARTIFACT)) {
                        exchange.sendResponseHeaders(200, jar.length);
                        exchange.getResponseBody().write(jar);
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                    }
                }
            });
            server.start();
            final var settings = writeSettings("""
                    <settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"><servers>
                      <server><id>private</id><username>demo</username><password>${%s}</password>
                        <configuration><httpHeaders><property>
                          <name>X-Test-Token</name><value>prefix-${env.PATH}-suffix</value>
                        </property></httpHeaders></configuration>
                      </server>
                      <server><id>not-used</id><password>${unused.password}</password></server>
                    </servers></settings>
                    """.formatted(property));
            final var config = new MavenConfiguration(
                    directory.resolve("repo").toString(),
                    List.of(
                            new Repository(
                                    "denied", base + "/denied", Map.of("X-Test-Token", "not-sent"), null, null, false),
                            new Repository("private", base + "/private", null, null, null, true),
                            new Repository(
                                    "unmatched",
                                    base + "/unmatched",
                                    Map.of("X-Test-Token", "configured"),
                                    null,
                                    null,
                                    true),
                            new Repository(null, base + "/public=repo")),
                    settings.toString());
            try (final var container = ConfiguringContainer.of()
                            .disableAutoDiscovery(true)
                            .register(new SimpleMavenResolverModule())
                            .register(
                                    new ProvidedInstanceBean<>(
                                            ApplicationScoped.class, MavenConfiguration.class, () -> config) {
                                        @Override
                                        public int priority() {
                                            return super.priority() + 1;
                                        }
                                    })
                            .register(
                                    new ProvidedInstanceBean<>(ApplicationScoped.class, HttpClient.class, () -> client))
                            .start();
                    final var resolver = container.lookup(MavenResolver.class);
                    final var sameResolver = container.lookup(MavenResolver.class);
                    final var cipherer = container.lookup(MavenCipherer.class);
                    final var sameCipherer = container.lookup(MavenCipherer.class)) {
                assertSame(resolver.instance(), sameResolver.instance());
                assertSame(cipherer.instance(), sameCipherer.instance());
                assertArrayEquals(jar, Files.readAllBytes(resolver.instance().resolve(GAV)));
            }
            assertEquals(
                    List.of(
                            new Request(
                                    "/private/" + ARTIFACT,
                                    "Basic " + Base64.getEncoder().encodeToString(("demo:" + password).getBytes(UTF_8)),
                                    "prefix-" + env + "-suffix"),
                            new Request("/unmatched/" + ARTIFACT, null, "configured"),
                            new Request("/public=repo/" + ARTIFACT, null, null)),
                    List.copyOf(requests));
        } finally {
            server.stop(0);
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void localReadsAndCacheHitsIgnoreInvalidSettingsButRemoteLookupRejectsDoctype() throws Exception {
        final var settings = writeSettings("""
                <!DOCTYPE settings [<!ENTITY notAllowed SYSTEM "file:///not-read">]>
                <settings>&notAllowed;</settings>
                """);
        try (final var client = HttpClient.newHttpClient()) {
            final var repository = directory.resolve("repo");
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            repository.toString(),
                            List.of(new Repository("private", "http://127.0.0.1:1")),
                            settings.toString()),
                    client);
            assertThrows(NoSuchFileException.class, () -> resolver.local(GAV));
            final var artifact = repository.resolve(ARTIFACT);
            Files.createDirectories(artifact.getParent());
            Files.write(artifact, jarFixture());
            assertEquals(artifact, resolver.local(GAV));
            assertEquals(artifact, resolver.resolve(GAV));
            Files.delete(artifact);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("Cannot read Maven settings.xml", failure.getSuppressed()[0].getMessage());
            assertFalse(diagnostics(failure).contains("notAllowed"));
        }
    }

    @Test
    void unreadableSettingsSkipNamedRepositoriesAndStillAllowAnonymousFallback() throws Exception {
        final var jar = jarFixture();
        final var requests = new ConcurrentLinkedQueue<Request>();
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var client = HttpClient.newHttpClient()) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    final var headers = exchange.getRequestHeaders();
                    requests.add(new Request(
                            exchange.getRequestURI().getPath(),
                            headers.getFirst("Authorization"),
                            headers.getFirst("X-Test-Token")));
                    exchange.sendResponseHeaders(200, jar.length);
                    exchange.getResponseBody().write(jar);
                }
            });
            server.start();
            final var base = "http://127.0.0.1:" + server.getAddress().getPort();
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            directory.resolve("repo").toString(),
                            List.of(
                                    new Repository("first", base + "/private1"),
                                    new Repository("second", base + "/private2"),
                                    new Repository(null, base + "/public")),
                            writeSettings("<settings>").toString()),
                    client);
            assertArrayEquals(jar, Files.readAllBytes(resolver.resolve(GAV)));
            assertEquals(List.of(new Request("/public/" + ARTIFACT, null, null)), List.copyOf(requests));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidHeaderDoesNotExposeSecretInDiagnostics() throws Exception {
        final var settings = writeSettings("""
                <settings><servers><server><id>private</id>
                  <configuration><httpHeaders><property>
                    <name>Authorization</name><value>Bearer fake-secret&#13;invalid</value>
                  </property></httpHeaders></configuration>
                </server></servers></settings>
                """);
        try (final var client = HttpClient.newHttpClient()) {
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            directory.resolve("repo").toString(),
                            List.of(new Repository("private", "http://127.0.0.1:1")),
                            settings.toString()),
                    client);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertEquals("Invalid Maven repository request", failure.getSuppressed()[0].getMessage());
            assertFalse(diagnostics(failure).contains("fake-secret"));
        }
    }

    @Test
    void refusesToSendTokenOverNonLoopbackHttp() throws Exception {
        final var settings = writeSettings("""
                <settings><servers><server><id>private</id>
                  <configuration><httpHeaders><property>
                    <name>Authorization</name><value>Bearer fake-secret</value>
                  </property></httpHeaders></configuration>
                </server></servers></settings>
                """);
        try (final var client = HttpClient.newHttpClient()) {
            final var resolver = new MavenResolver(
                    new MavenConfiguration(
                            directory.resolve("repo").toString(),
                            List.of(new Repository("private", "http://example.invalid")),
                            settings.toString()),
                    client);
            final var failure = assertThrows(NoSuchFileException.class, () -> resolver.resolve(GAV));
            assertTrue(failure.getSuppressed()[0].getMessage().contains("require HTTPS"));
            assertFalse(diagnostics(failure).contains("fake-secret"));
        }
    }

    private Path writeSettings(final String xml) throws IOException {
        return Files.writeString(directory.resolve("settings.xml"), xml);
    }

    private static String diagnostics(final Throwable failure) {
        final var output = new StringWriter();
        failure.printStackTrace(new PrintWriter(output));
        return output.toString();
    }

    private record Request(String path, String authorization, String token) {}
}
