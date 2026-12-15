/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real embedded listener and synthetic loopback HTTPS upstream; no Git executable or remote provider. */
class EmbeddedGitProxyTest {
    @TempDir
    private static Path directory;

    private static SSLContext tls;
    private static final EmbeddedGitProxy.Authority ID = new EmbeddedGitProxy.Authority("task", "session", "attempt");
    private static final String HOST_AUTH = "Bearer controller-only-test-secret";

    @BeforeAll
    static void tls() throws Exception {
        final var file = directory.resolve("upstream.p12");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "local",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=IP:127.0.0.1,DNS:localhost",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        file.toString(),
                        "-storepass",
                        "test-password",
                        "-keypass",
                        "test-password",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        final var store = KeyStore.getInstance("PKCS12");
        try (final var in = Files.newInputStream(file)) {
            store.load(in, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    }

    @Test
    void realReadDiscoveryAndPostStreamOnlyControllerHeadersToExactApprovedPath() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            assertEquals(
                    200,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            assertEquals("/approved/repository.git/info/refs?service=git-upload-pack", host.upstream.target.get());
            assertEquals(HOST_AUTH, host.upstream.headers.get().getFirst("Authorization"));
            assertNull(host.upstream.headers.get().getFirst("Cookie"));
            final var payload = "0123456789".repeat(3200);
            host.upstream.result = payload;
            final var request = host.request("POST", "/git-upload-pack", payload)
                    .header("Git-Protocol", "version=2")
                    .header("Accept-Encoding", "gzip")
                    .build();
            final var response = host.client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(payload, response.body());
            assertEquals(payload, host.upstream.body.get());
            assertEquals("version=2", host.upstream.headers.get().getFirst("Git-Protocol"));
            assertEquals("identity", host.upstream.headers.get().getFirst("Accept-Encoding"));
            assertNotEquals(host.authorization(), host.upstream.headers.get().getFirst("Authorization"));
            assertEquals(
                    "no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
            assertTrue(response.headers().firstValue("Authorization").isEmpty());
            assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
            assertEquals(2, host.lookups.get());
            assertTrue(host.checks.get() > 4);
            assertFalse(host.scope.repository("repo").toString().contains(host.password.get()));
        }
    }

    @Test
    void explicitWriteGrantWithoutMediatorCannotForwardDiscoveryOrReceivePack() throws Exception {
        try (final var host = new Host(true, 65536, Duration.ofSeconds(5))) {
            assertEquals(
                    403,
                    host.send("GET", "/info/refs?service=git-receive-pack", "").statusCode());
            final var response = host.send("POST", "/git-receive-pack", "synthetic arbitrary receive-pack bytes");
            assertEquals(403, response.statusCode());
            assertEquals(0, host.lookups.get());
            assertEquals(0, host.upstream.calls.get());
        }
    }

    @Test
    void readOnlyFactoryDoesNotGrantWriteAndDeniedRequestsNeverFetchControllerCredentials() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            assertEquals(
                    403,
                    host.send("GET", "/info/refs?service=git-receive-pack", "").statusCode());
            assertEquals(403, host.send("POST", "/git-receive-pack", "0000").statusCode());
            assertEquals(0, host.lookups.get());
            assertEquals(0, host.upstream.calls.get());
        }
    }

    @Test
    void aliasesAreImmutableAndNotUrlsOrEscapablePaths() throws Exception {
        for (final var target : new String[] {
            "http://localhost/repo.git",
            "https://user:secret@localhost/repo.git",
            "https://localhost/repo.git?token=secret",
            "https://localhost/repo.git#secret",
            "https://localhost/a/../repo.git",
            "https://localhost/%2e%2e/repo.git",
            "https://localhost/a//b",
            "https://localhost/",
            "https://localhost/repo.git/",
            "https://localhost:65536/repo.git"
        }) {
            final var error = assertThrows(
                    IllegalArgumentException.class, () -> EmbeddedGitProxy.Grant.readOnly(URI.create(target)));
            assertFalse(error.getMessage().contains("secret"));
        }
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var grants = new HashMap<>(Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())));
            final var password = new AtomicReference<String>();
            try (final var scope = host.proxy.open(
                    ID,
                    host.clock.instant().plusSeconds(60),
                    grants,
                    id -> assertEquals(ID, id),
                    (id, alias, uri) -> null,
                    value -> password.set(value))) {
                grants.clear();
                assertEquals(
                        200,
                        host.client
                                .send(
                                        HttpRequest.newBuilder(URI.create(scope.repository("repo")
                                                        + "/info/refs?service=git-upload-pack"))
                                                .header("Authorization", basic(scope, password.get()))
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                assertNull(host.upstream.headers.get().getFirst("Authorization"));
            }
            for (final var alias : new String[] {"../repo", "https://evil.invalid", "a/b", "repo.git", "%2e%2e"}) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> host.proxy.open(
                                ID,
                                host.clock.instant().plusSeconds(60),
                                Map.of(alias, EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                                id -> {},
                                (id, name, uri) -> null,
                                ignored -> {}));
            }
        }
    }

    @Test
    void rejectsMethodQueryAndRawAliasEscapesBeforeUpstreamWork() throws Exception {
        try (final var host = new Host(true, 65536, Duration.ofSeconds(5))) {
            for (final var suffix : new String[] {
                "/info/refs",
                "/info/refs?service=git-upload-pack&x=1",
                "/info/refs?service=git-upload-pack&service=git-receive-pack",
                "/info/refs?service=git%2dupload-pack",
                "/info/refs?service=git-upload-pack%00",
                "/info/refs?service=other",
                "/git-upload-pack?x=1",
                "/info/refs/extra",
                "/../repo.git/info/refs?service=git-upload-pack"
            }) {
                assertEquals(400, host.send("GET", suffix, "").statusCode(), suffix);
            }
            assertEquals(400, host.send("PUT", "/git-upload-pack", "0000").statusCode());
            assertEquals(400, host.send("GET", "/git-upload-pack", "").statusCode());
            assertEquals(
                    400,
                    host.send("POST", "/info/refs?service=git-upload-pack", "0000")
                            .statusCode());
            assertEquals(
                    400,
                    host.send("POST", "/git-upload-pack?service=git-upload-pack", "0000")
                            .statusCode());
            for (final var alias : new String[] {"%72epo", "%2e%2e", "repo%2fother", "..", "repo/other"}) {
                final var uri = host.scope.repository("repo").toString().replace("/repo.git", "/" + alias + ".git");
                assertEquals(
                        400,
                        host.client
                                .send(
                                        HttpRequest.newBuilder(URI.create(uri + "/info/refs?service=git-upload-pack"))
                                                .header("Authorization", host.authorization())
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
            }
            final var unknown =
                    URI.create(host.scope.repository("repo").toString().replace("/repo.git", "/other.git")
                            + "/info/refs?service=git-upload-pack");
            assertEquals(
                    404,
                    host.client
                            .send(
                                    HttpRequest.newBuilder(unknown)
                                            .header("Authorization", host.authorization())
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(0, host.upstream.calls.get());
            assertEquals(0, host.lookups.get());
        }
    }

    @Test
    void rejectsBrowserForwardingCompressionDuplicateAndUnsupportedHeaders() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            for (final var header : Map.of(
                            "Origin",
                            "https://browser.invalid",
                            "Cookie",
                            "private-cookie",
                            "X-Forwarded-Host",
                            "evil.invalid",
                            "Content-Encoding",
                            "gzip",
                            "Git-Protocol",
                            "version=1",
                            "X-Secret",
                            HOST_AUTH)
                    .entrySet()) {
                assertEquals(
                        400,
                        host.client
                                .send(
                                        host.request("POST", "/git-upload-pack", "0000")
                                                .header(header.getKey(), header.getValue())
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode(),
                        header.getKey());
            }
            assertEquals(
                    400,
                    host.client
                            .send(
                                    host.request("POST", "/git-upload-pack", "0000")
                                            .header("Authorization", host.authorization())
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    400,
                    host.client
                            .send(
                                    host.request("POST", "/git-upload-pack", "0000")
                                            .setHeader("Content-Type", "text/plain")
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    400,
                    host.client
                            .send(
                                    host.request("GET", "/info/refs?service=git-upload-pack", "body")
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(0, host.upstream.calls.get());
        }
    }

    @Test
    void wrongPasswordsNeverInvokeAuthorityAndScopesCannotCrossTaskSessionOrAttempt() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var initialChecks = host.checks.get();
            final var rejected = host.client.send(
                    host.request("GET", "/info/refs?service=git-upload-pack", "")
                            .setHeader("Authorization", "Basic invalid")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, rejected.statusCode());
            assertEquals(
                    "Basic realm=\"git-invocation\"",
                    rejected.headers().firstValue("WWW-Authenticate").orElseThrow());
            assertEquals(initialChecks, host.checks.get());
            for (final var identity : new EmbeddedGitProxy.Authority[] {
                new EmbeddedGitProxy.Authority("other-task", "session", "attempt"),
                new EmbeddedGitProxy.Authority("task", "other-session", "attempt"),
                new EmbeddedGitProxy.Authority("task", "session", "other-attempt")
            }) {
                final var password = new AtomicReference<String>();
                try (final var fresh = host.proxy.open(
                        identity,
                        host.clock.instant().plusSeconds(60),
                        Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                        id -> assertEquals(identity, id),
                        (id, alias, uri) -> null,
                        value -> password.set(value))) {
                    assertNotEquals(host.password.get(), password.get());
                    final var uri = URI.create(fresh.repository("repo") + "/info/refs?service=git-upload-pack");
                    assertEquals(
                            401,
                            host.client
                                    .send(
                                            HttpRequest.newBuilder(uri)
                                                    .header("Authorization", host.authorization())
                                                    .GET()
                                                    .build(),
                                            HttpResponse.BodyHandlers.ofString())
                                    .statusCode());
                    assertEquals(
                            200,
                            host.client
                                    .send(
                                            HttpRequest.newBuilder(uri)
                                                    .header("Authorization", basic(fresh, password.get()))
                                                    .GET()
                                                    .build(),
                                            HttpResponse.BodyHandlers.ofString())
                                    .statusCode());
                }
            }
        }
    }

    @Test
    void observedRevocationAndExpiryArePermanentEvenIfHostStateOrClockIsRestored() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            host.allowed.set(false);
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            host.allowed.set(true);
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            assertEquals(0, host.upstream.calls.get());
        }
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var now = host.clock.now;
            host.clock.now = now.plusSeconds(61);
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            host.clock.now = now;
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> host.proxy.open(
                            ID,
                            now,
                            Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                            id -> {},
                            (id, alias, uri) -> null,
                            ignored -> fail("Expired scope handed off a password")));
            assertEquals(0, host.upstream.calls.get());
        }
    }

    @Test
    void rawHostAbsoluteTargetsUpgradeAndDuplicateHeadersAreRejected() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var repo = host.scope.repository("repo");
            final var path = repo.getRawPath() + "/info/refs?service=git-upload-pack";
            for (final var extra : new String[] {
                "Upgrade: websocket\r\n",
                "Host: evil.invalid\r\n",
                "Proxy-Authorization: Basic bad\r\n",
                "Authorization: " + host.authorization() + "\r\n",
                "Git-Protocol: version=2\r\nGit-Protocol: version=2\r\n"
            }) {
                assertEquals(400, raw(host, path, repo.getRawAuthority(), extra));
            }
            assertEquals(400, raw(host, path, "evil.invalid", ""));
            assertEquals(400, raw(host, "http://" + repo.getRawAuthority() + path, repo.getRawAuthority(), ""));
            assertEquals(0, host.upstream.calls.get());
        }
    }

    private static int raw(final Host host, final String target, final String headerHost, final String extra)
            throws Exception {
        try (final var socket =
                new Socket("127.0.0.1", host.scope.repository("repo").getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(("GET " + target + " HTTP/1.1\r\nHost: " + headerHost + "\r\nAuthorization: "
                                    + host.authorization() + "\r\nConnection: close\r\n" + extra + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            final var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            return Integer.parseInt(response.split(" ", 3)[1]);
        }
    }

    @Test
    void waitingCancelRestartNeedExplicitCloseAndContinuationAlwaysGetsFreshCredentials() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            host.scope.close(); // host observes WAITING without any request
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
            final var password = new AtomicReference<String>();
            try (final var fresh = host.proxy.open(
                    ID,
                    host.clock.instant().plusSeconds(60),
                    Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                    id -> assertEquals(ID, id),
                    (id, alias, uri) -> HOST_AUTH,
                    value -> password.set(value))) {
                assertNotEquals(host.password.get(), password.get());
                final var uri = URI.create(fresh.repository("repo") + "/info/refs?service=git-upload-pack");
                assertEquals(
                        401,
                        host.client
                                .send(
                                        HttpRequest.newBuilder(uri)
                                                .header("Authorization", host.authorization())
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                assertEquals(
                        200,
                        host.client
                                .send(
                                        HttpRequest.newBuilder(uri)
                                                .header("Authorization", basic(fresh, password.get()))
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
            }
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
        }
    }

    @Test
    void expiryTimerRevokesIdleScopeWithoutClockObservation() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var password = new AtomicReference<String>();
            try (final var scope = host.proxy.open(
                    ID,
                    host.clock.instant().plusMillis(100),
                    Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                    id -> {},
                    (id, alias, uri) -> HOST_AUTH,
                    value -> password.set(value))) {
                Thread.sleep(250); // frozen clock: only scheduled revocation can fence admission
                assertEquals(
                        401,
                        host.client
                                .send(
                                        HttpRequest.newBuilder(URI.create(scope.repository("repo")
                                                        + "/info/refs?service=git-upload-pack"))
                                                .header("Authorization", basic(scope, password.get()))
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                assertEquals(0, host.upstream.calls.get());
            }
        }
    }

    @Test
    void authorityRecheckedAfterCredentialLookupAndProviderFailuresNeverLeak() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            host.revokeAtLookup.set(true);
            final var denied = host.send("GET", "/info/refs?service=git-upload-pack", "");
            assertTrue(denied.statusCode() == 401 || denied.statusCode() == 502);
            assertEquals("", denied.body());
            assertEquals(0, host.upstream.calls.get());
            assertEquals(
                    401,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
        }
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            host.failAtLookup.set(true);
            final var denied = host.send("GET", "/info/refs?service=git-upload-pack", "");
            assertEquals(502, denied.statusCode());
            assertEquals("", denied.body());
            assertEquals(0, host.upstream.calls.get());
        }
    }

    @Test
    void invalidExpiryAndPrivateHandoffFailuresCannotLeakPasswords() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5))) {
            final var error = assertThrows(
                    IllegalStateException.class,
                    () -> host.proxy.open(
                            ID,
                            host.clock.instant().plusSeconds(60),
                            Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                            id -> {},
                            (id, alias, uri) -> null,
                            password -> {
                                throw new IllegalArgumentException(HOST_AUTH + password);
                            }));
            assertEquals("Git invocation unavailable", error.getMessage());
            assertNull(error.getCause());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> host.proxy.open(
                            ID,
                            host.clock.instant().plusSeconds(901),
                            Map.of("repo", EmbeddedGitProxy.Grant.readOnly(host.upstream.root())),
                            id -> {},
                            (id, alias, uri) -> null,
                            ignored -> fail("Long-lived credential issued")));
        }
    }

    @Test
    void redirectsChallengesAndDiagnosticBodiesAreNeverRelayed() throws Exception {
        // The client can finish reading before the server releases the request permit.
        try (final var host = new Host(false, 65536, Duration.ofSeconds(5), 8)) {
            for (final var status : new int[] {301, 302, 307, 308, 401, 403, 500}) {
                host.upstream.status = status;
                host.upstream.result = HOST_AUTH;
                final var response = host.send("GET", "/info/refs?service=git-upload-pack", "");
                assertEquals(502, response.statusCode());
                assertEquals("", response.body());
                assertTrue(response.headers().firstValue("Location").isEmpty());
                assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
                assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
            }
            assertEquals(7, host.upstream.calls.get());
            host.upstream.status = 200;
            host.upstream.badType = true;
            assertEquals(
                    502,
                    host.send("GET", "/info/refs?service=git-upload-pack", "").statusCode());
        }
    }

    @Test
    void requestAndResponseStreamsAreBoundedIncludingUnknownLengthBodies() throws Exception {
        try (final var host = new Host(false, 64, Duration.ofSeconds(5))) {
            assertEquals(
                    413, host.send("POST", "/git-upload-pack", "x".repeat(65)).statusCode());
            assertEquals(0, host.upstream.calls.get());
            final var chunked = host.request("POST", "/git-upload-pack", "")
                    .POST(HttpRequest.BodyPublishers.ofInputStream(
                            () -> new ByteArrayInputStream("x".repeat(1000).getBytes(StandardCharsets.US_ASCII))))
                    .build();
            assertEquals(
                    502,
                    host.client
                            .send(chunked, HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertTrue(host.upstream.body.get().length() <= 64);
            host.upstream.result = "y".repeat(1000);
            try {
                final var response = host.send("GET", "/info/refs?service=git-upload-pack", "");
                assertEquals(200, response.statusCode()); // committed stream can only truncate, not change status
                assertTrue(response.body().length() <= 64);
            } catch (final IOException truncated) {
                // A client may report the deliberate bounded-stream abort as a framing error.
            }
        }
    }

    @Test
    void closeCancelsActiveExchangeAndNoContinuationCanReuseIt() throws Exception {
        try (final var host = new Host(true, 65536, Duration.ofSeconds(5))) {
            host.upstream.block = true;
            final var response = host.client.send(
                    host.request("GET", "/info/refs?service=git-upload-pack", "")
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (final var body = response.body()) {
                assertEquals('x', body.read());
                host.scope.close();
                host.upstream.release.countDown();
                try {
                    assertEquals(0, body.readAllBytes().length);
                } catch (final IOException truncated) {
                    // Revocation closes the already committed stream.
                }
            }
            assertEquals(401, host.send("POST", "/git-receive-pack", "0000").statusCode());
            assertEquals(1, host.upstream.calls.get());
        }
    }

    @Test
    void deadlineAbortsStreamingAndConcurrencyIsBounded() throws Exception {
        try (final var host = new Host(false, 65536, Duration.ofMillis(1500))) {
            host.upstream.block = true;
            final var response = host.client.send(
                    host.request("GET", "/info/refs?service=git-upload-pack", "")
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (final var body = response.body()) {
                assertEquals('x', body.read());
                assertEquals(
                        429,
                        host.send("GET", "/info/refs?service=git-upload-pack", "")
                                .statusCode());
                try {
                    assertEquals(0, body.readAllBytes().length);
                } catch (final IOException truncated) {
                    // Deadline cancels a response blocked at the upstream.
                }
            }
            assertEquals(1, host.upstream.calls.get());
        }
    }

    private static String basic(final EmbeddedGitProxy.Scope scope, final String password) {
        return "Basic "
                + Base64.getEncoder()
                        .encodeToString((scope.username() + ":" + password).getBytes(StandardCharsets.US_ASCII));
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-11-30T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final class Host implements AutoCloseable {
        private final Upstream upstream = new Upstream();
        private final MutableClock clock = new MutableClock();
        private final EmbeddedGitProxy proxy;
        private final EmbeddedGitProxy.Scope scope;
        private final HttpClient client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        private final AtomicReference<String> password = new AtomicReference<>();
        private final AtomicBoolean allowed = new AtomicBoolean(true);
        private final AtomicBoolean revokeAtLookup = new AtomicBoolean();
        private final AtomicBoolean failAtLookup = new AtomicBoolean();
        private final AtomicInteger lookups = new AtomicInteger();
        private final AtomicInteger checks = new AtomicInteger();

        private Host(final boolean write, final long bytes, final Duration timeout) throws IOException {
            this(write, bytes, timeout, 1);
        }

        private Host(final boolean write, final long bytes, final Duration timeout, final int concurrentRequests)
                throws IOException {
            proxy = new EmbeddedGitProxy(
                    new InetSocketAddress("127.0.0.1", 0),
                    new EmbeddedGitProxy.Limits(bytes, bytes, timeout, concurrentRequests),
                    clock,
                    tls);
            scope = proxy.open(
                    ID,
                    clock.instant().plusSeconds(60),
                    Map.of(
                            "repo",
                            write
                                    ? new EmbeddedGitProxy.Grant(upstream.root(), true)
                                    : EmbeddedGitProxy.Grant.readOnly(upstream.root())),
                    id -> {
                        checks.incrementAndGet();
                        assertEquals(ID, id);
                        if (!allowed.get()) {
                            throw new IllegalStateException("Host revoked authority");
                        }
                    },
                    (id, alias, uri) -> {
                        assertEquals(ID, id);
                        assertEquals("repo", alias);
                        assertEquals(upstream.root(), uri);
                        lookups.incrementAndGet();
                        if (failAtLookup.get()) {
                            throw new IllegalStateException(HOST_AUTH);
                        }
                        if (revokeAtLookup.get()) {
                            allowed.set(false);
                        }
                        return HOST_AUTH;
                    },
                    value -> password.set(value));
        }

        private String authorization() {
            return basic(scope, password.get());
        }

        private HttpRequest.Builder request(final String method, final String suffix, final String body) {
            final var builder = HttpRequest.newBuilder(URI.create(scope.repository("repo") + suffix))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", authorization());
            if (!"GET".equals(method) || !body.isEmpty()) {
                builder.header(
                        "Content-Type",
                        "application/x-"
                                + (suffix.startsWith("/git-receive-pack") ? "git-receive-pack" : "git-upload-pack")
                                + "-request");
            }
            return builder.method(
                    method,
                    body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        }

        private HttpResponse<String> send(final String method, final String suffix, final String body)
                throws Exception {
            return client.send(request(method, suffix, body).build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            proxy.close();
            upstream.close();
            client.shutdownNow();
        }
    }

    private static final class Upstream implements AutoCloseable {
        private final HttpsServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<String> target = new AtomicReference<>();
        private final AtomicReference<String> body = new AtomicReference<>("");
        private final AtomicReference<Headers> headers = new AtomicReference<>();
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile String result = "0000synthetic-smart-http";
        private volatile int status = 200;
        private volatile boolean badType;
        private volatile boolean block;

        private Upstream() throws IOException {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    calls.incrementAndGet();
                    target.set(exchange.getRequestURI().toString());
                    headers.set(exchange.getRequestHeaders());
                    body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII));
                    final var discovery = exchange.getRequestURI().getRawQuery() != null;
                    final var service = exchange.getRequestURI().toString().contains("git-receive-pack")
                            ? "git-receive-pack"
                            : "git-upload-pack";
                    exchange.getResponseHeaders()
                            .set(
                                    "Content-Type",
                                    badType
                                            ? "text/plain"
                                            : "application/x-" + service + (discovery ? "-advertisement" : "-result"));
                    exchange.getResponseHeaders().set("Authorization", HOST_AUTH);
                    exchange.getResponseHeaders().set("WWW-Authenticate", HOST_AUTH);
                    exchange.getResponseHeaders().set("Set-Cookie", HOST_AUTH);
                    exchange.getResponseHeaders().set("Location", root() + "/redirect?secret=not-for-worker");
                    exchange.sendResponseHeaders(status, 0);
                    if (block) {
                        exchange.getResponseBody().write('x');
                        exchange.getResponseBody().flush();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    exchange.getResponseBody().write(result.getBytes(StandardCharsets.US_ASCII));
                } catch (final IOException cancelled) {
                    // Expected when the bounded transport cancels an upload or response.
                }
            });
            server.start();
        }

        private URI root() {
            return URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/approved/repository.git");
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
