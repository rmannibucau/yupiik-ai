package io.yupiik.ia.agent.web;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebEndpointDispatcherTest {
    @Test
    void generatedCommandInjectsDistributionPolicyBeforeStartingIntegrations(@TempDir final Path home) {
        final WebServerCustomization policy = new WebServerCustomization() {
            @Override
            public void validate(final WebCommand.WebConf configuration) {
                throw new IllegalStateException("selected-policy");
            }

            @Override
            public Response reject(final Request request) {
                throw new AssertionError();
            }
        };
        try (final var container = ConfiguringContainer.of()
                        .register(new WebConfigurationTestModule(
                                Map.of("yca.storageHome", home.toString(), "yca.home", home.toString())))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, WebServerCustomization.class, () -> policy))
                        .start();
                final var command = container.lookup(WebCommand.class)) {
            final var error = Assertions.assertThrows(
                    IllegalStateException.class, () -> command.instance().run());
            assertEquals("selected-policy", error.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void protectsContributedEndpointsBeforeDispatchAndUsesActualPort(final boolean logged) throws Exception {
        final var dispatched = new AtomicInteger();
        final var port = new AtomicInteger();
        final var profile = new WebServerCustomization() {
            @Override
            public Response reject(final Request request) {
                return "Bearer test-capability".equals(request.header("authorization"))
                        ? null
                        : Response.of().status(401).body("unauthorized").build();
            }
        };
        final var endpoint = Endpoint.of(request -> true, request -> {
            dispatched.incrementAndGet();
            return completedFuture(
                    Response.of().status(200).body("contribution").build());
        });
        final var dispatcher =
                new WebEndpointDispatcher(List.of(endpoint), "127.0.0.1", Optional.of(profile), port::get);
        try (final var server = new JreHttpServer(
                        new JreHttpServerConfiguration("127.0.0.1", 0, true),
                        List.of(logged ? new JreAccessLogger(List.of(dispatcher)) : dispatcher));
                final var client = HttpClient.newHttpClient()) {
            server.start();
            port.set(server.port());
            final var base = "http://127.0.0.1:" + server.port();
            // Raw HTTP is deliberate: the Java client does not allow overriding its Host header.
            for (final var authority :
                    List.of("127.0.0.1:1", "127.0.0.1", "localhost:" + server.port(), "127.0.0.2:" + server.port())) {
                try (final var socket = new Socket("127.0.0.1", server.port())) {
                    socket.setSoTimeout(5000);
                    socket.getOutputStream()
                            .write(("GET /api/rpc HTTP/1.1\r\nHost: " + authority
                                            + "\r\nAuthorization: Bearer test-capability\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    final var status = new BufferedReader(
                                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                            .readLine();
                    assertEquals("403", status.split(" ")[1], authority);
                }
            }
            for (final var origin : List.of(
                    "null",
                    "http://127.0.0.1:1",
                    "https://127.0.0.1:" + server.port(),
                    "http://localhost:" + server.port(),
                    base + "/path",
                    "https://foreign.test")) {
                final var result = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/pair"))
                                .header("origin", origin)
                                .header("authorization", "Bearer test-capability")
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, result.statusCode(), origin);
            }
            assertEquals(0, dispatched.get());
            final var unauthorized = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/rpc"))
                            .header("origin", base)
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthorized.statusCode());
            assertEquals(0, dispatched.get());
            for (final var path : List.of("/pair", "/api/rpc", "/api/stream", "/", "/unknown")) {
                final var result = client.send(
                        HttpRequest.newBuilder(URI.create(base + path))
                                .header("origin", base)
                                .header("authorization", "Bearer test-capability")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, result.statusCode(), path);
            }
            assertEquals(5, dispatched.get());
            final var nonBrowser = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/rpc"))
                            .header("authorization", "Bearer test-capability")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, nonBrowser.statusCode());
            assertEquals(6, dispatched.get());
        }
    }
}
