package io.yupiik.ia.agent.web;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebApplicationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void generatedApplicationWiringGuardsEveryEndpoint(final boolean logging, @TempDir final Path home)
            throws Exception {
        final var errors = home.resolve("stderr.log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-XX:+UseSerialGC",
                        "-Dyca.home=" + home,
                        "-Dyca.storageHome=" + home.resolve("state"),
                        "-Dyca.configuration.json=" + home.resolve("configuration.json"),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        "io.yupiik.fusion.framework.api.main.CliLauncher",
                        "web",
                        "--port",
                        "0",
                        "--host",
                        "0.0.0.0",
                        "--accessLogEnabled",
                        Boolean.toString(logging),
                        "--openBrowser",
                        "false")
                .directory(home.toFile())
                .redirectError(errors.toFile())
                .start();
        final var reader = process.inputReader(StandardCharsets.UTF_8);
        try (final var http = HttpClient.newHttpClient()) {
            final var listening = new CompletableFuture<String>();
            Thread.ofVirtual().start(() -> {
                try {
                    listening.complete(reader.readLine());
                } catch (final Exception error) {
                    listening.completeExceptionally(error);
                }
            });
            final var banner = listening.get(20, TimeUnit.SECONDS);
            assertNotNull(banner, () -> readErrors(errors));
            assertTrue(banner.startsWith("web UI listening on "), () -> banner + "\n" + readErrors(errors));
            final var base = banner.substring("web UI listening on ".length()).replace("0.0.0.0", "127.0.0.1");
            for (final var path : new String[] {"api/rpc", "api/stream", "sample.txt", "unknown"}) {
                for (final var invalid : new String[] {"host", "origin"}) {
                    final var request = HttpRequest.newBuilder(URI.create(base + path))
                            .header(invalid, invalid.equals("host") ? "attacker.test" : "https://attacker.test");
                    if (path.equals("api/rpc")) {
                        request.header("content-type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"sessions.list\",\"params\":{}}"));
                    }
                    final var denied = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(403, denied.statusCode(), path + " " + invalid + " " + denied.body());
                }
            }
            // A configured non-loopback host must survive BOTH the outer guard and static handler.
            final var asset = http.send(
                    HttpRequest.newBuilder(URI.create(base + "sample.txt"))
                            .header("host", "0.0.0.0:" + URI.create(base).getPort())
                            .header(
                                    "origin",
                                    "http://0.0.0.0:" + URI.create(base).getPort())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, asset.statusCode(), asset.body());
            final var stream = http.send(
                    HttpRequest.newBuilder(URI.create(base + "api/stream")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, stream.statusCode(), stream.body());
            final var result = http.send(
                    HttpRequest.newBuilder(URI.create(base + "api/rpc"))
                            .header("content-type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"sessions.list\",\"params\":{}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, result.statusCode(), result.body());
            assertTrue(result.body().contains("\"result\""), result.body());
            final var activity = http.send(
                    HttpRequest.newBuilder(URI.create(base + "api/rpc"))
                            .header("content-type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"sessions.activity\",\"params\":{}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, activity.statusCode(), activity.body());
            assertTrue(activity.body().contains("\"result\":[]"), activity.body());
        } finally {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
            reader.close();
        }
    }

    private String readErrors(final Path errors) {
        try {
            return Files.readString(errors);
        } catch (final Exception error) {
            return error.toString();
        }
    }
}
