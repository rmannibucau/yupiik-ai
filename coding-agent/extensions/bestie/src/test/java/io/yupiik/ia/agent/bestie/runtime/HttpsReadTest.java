/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.configuration.CustomCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientConfiguration;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpsReadTest {
    private static final String TOKEN = "synthetic-bearer-fixture";
    private static final String TEXT = "caf\u00e9";

    @Test
    void bearerTextReadKeepsItsOwnResponseAndAuthorityRules(@TempDir final Path temporary) throws Exception {
        final var trustStore = temporary.resolve("provider.p12");
        try (final var in = HttpsReadTest.class.getResourceAsStream("budget-provider.p12")) {
            assertNotNull(in);
            Files.copy(in, trustStore);
        }
        final var password = "changeit";
        final var store = KeyStore.getInstance("PKCS12");
        try (final var in = Files.newInputStream(trustStore)) {
            store.load(in, password.toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password.toCharArray());
        final var tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        final var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final var unexpected = new AtomicInteger();
        final var stalls = new LinkedBlockingQueue<String>();
        final var release = new CountDownLatch(1);
        final var serverThreads = Executors.newVirtualThreadPerTaskExecutor();
        try {
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.setExecutor(serverThreads);
            server.createContext("/", exchange -> {
                try (exchange) {
                    switch (exchange.getRequestURI().toASCIIString()) {
                        case "/text?view=full" -> {
                            final var authorization =
                                    exchange.getRequestHeaders().getFirst("Authorization");
                            if (!"GET".equals(exchange.getRequestMethod())
                                    || !("Bearer " + TOKEN).equals(authorization)
                                    || exchange.getRequestBody().read() != -1) {
                                exchange.sendResponseHeaders(400, -1);
                                return;
                            }
                            final var body = TEXT.getBytes(UTF_8);
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        }
                        case "/echo" -> {
                            final var body = TOKEN.getBytes(UTF_8);
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        }
                        case "/anonymous" -> {
                            if (exchange.getRequestHeaders().containsKey("Authorization")) {
                                exchange.sendResponseHeaders(400, -1);
                                return;
                            }
                            final var body = TEXT.getBytes(UTF_8);
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        }
                        case "/accepted" -> exchange.sendResponseHeaders(202, -1);
                        case "/redirect" -> {
                            exchange.getResponseHeaders().set("Location", "/unexpected");
                            exchange.sendResponseHeaders(302, -1);
                        }
                        case "/chunked" -> {
                            exchange.sendResponseHeaders(200, 0);
                            exchange.getResponseBody().write(TEXT.getBytes(UTF_8));
                        }
                        case "/slow-success" -> {
                            exchange.sendResponseHeaders(200, 0);
                            exchange.getResponseBody().flush();
                            try {
                                Thread.sleep(Duration.ofSeconds(11));
                                exchange.getResponseBody().write(TEXT.getBytes(UTF_8));
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        case "/protocol-edge", "/protocol-overflow" -> {
                            final var bytes = WorkerCustomToolProtocol.MAX_RESULT_BYTES
                                    + ("/protocol-edge"
                                                    .equals(exchange.getRequestURI()
                                                            .getPath())
                                            ? 0
                                            : 1);
                            exchange.sendResponseHeaders(200, 0);
                            exchange.getResponseBody().write("x".repeat(bytes).getBytes(UTF_8));
                        }
                        case "/timeout", "/interrupt", "/revoked", "/closed" -> {
                            exchange.sendResponseHeaders(200, 0);
                            exchange.getResponseBody().write('x');
                            exchange.getResponseBody().flush();
                            stalls.add(exchange.getRequestURI().getPath());
                            try {
                                release.await(20, SECONDS);
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        default -> {
                            unexpected.incrementAndGet();
                            exchange.sendResponseHeaders(204, -1);
                        }
                    }
                }
            });
            server.start();
            // A child gives the default-trust path a fixture truststore without mutating the test JVM.
            final var output = temporary.resolve("client.log");
            final var child = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-Djavax.net.ssl.trustStore=" + trustStore,
                            "-Djavax.net.ssl.trustStorePassword=" + password,
                            "-cp",
                            System.getProperty("java.class.path"),
                            HttpsReadTest.class.getName(),
                            Integer.toString(server.getAddress().getPort()))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertTrue(child.waitFor(30, SECONDS), "HTTPS fixture client did not exit");
                assertEquals(0, child.exitValue(), Files.readString(output));
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(5, SECONDS);
                }
            }
            final var pem = pem(store);
            customTrustAndCancellation(server.getAddress().getPort(), pem, stalls);
            assertEquals(0, unexpected.get(), "must not follow redirects or send a denied request");
        } finally {
            release.countDown();
            server.stop(0);
            serverThreads.close();
        }
    }

    private static void customTrustAndCancellation(
            final int port, final String pem, final LinkedBlockingQueue<String> stalls) throws Exception {
        final var certificates =
                new HttpClientCertificateConfiguration(false, List.of(new CustomCertificateConfiguration(pem)));
        final var config =
                new HttpClientConfiguration(Map.of(), false, false, "HTTP/1.1", 30, false, null, certificates);
        final var origin = "https://localhost:" + port;
        final Runnable authorized = () -> {};
        final var length = TEXT.getBytes(UTF_8).length;
        try (final var caller = Executors.newVirtualThreadPerTaskExecutor();
                final var transport = new RestrictedHttps(config)) {
            final var client = transport.shared();
            assertSame(client, transport.shared());
            assertFalse(transport.trustId().isEmpty());
            final var read = new HttpsRead();
            final Future<String> closing;
            try (read) {
                assertEquals(TEXT, read.get(client, origin + "/chunked", null, authorized, 25, 5, length));
                assertNull(read.get(client, origin + "/chunked", null, authorized, 25, 5, length - 1));

                final var protocolLimit = WorkerCustomToolProtocol.MAX_RESULT_BYTES;
                assertEquals(
                        "x".repeat(protocolLimit),
                        read.get(client, origin + "/protocol-edge", null, authorized, 25, 20, protocolLimit + 1));
                assertNull(read.get(client, origin + "/protocol-edge", null, authorized, 25, 20, protocolLimit - 1));
                assertNull(
                        read.get(client, origin + "/protocol-overflow", null, authorized, 25, 20, protocolLimit + 1));

                final var timed =
                        caller.submit(() -> read.get(client, origin + "/timeout", null, authorized, 25, 1, 64));
                assertEquals("/timeout", stalls.poll(5, SECONDS));
                assertNull(timed.get(3, SECONDS), "the deadline includes the stalled body");

                final var interrupted = new AtomicBoolean();
                final var interrupt = Thread.ofVirtual().start(() -> {
                    try {
                        assertNull(read.get(client, origin + "/interrupt", TOKEN, authorized, 25, 5, 64));
                        interrupted.set(Thread.currentThread().isInterrupted());
                    } finally {
                        // Clearing the flag here cannot affect another exchange on the shared client.
                        Thread.interrupted();
                    }
                });
                try {
                    assertEquals("/interrupt", stalls.poll(5, SECONDS));
                    assertEquals(TEXT, read.get(client, origin + "/anonymous", null, authorized, 25, 5, length));
                } finally {
                    interrupt.interrupt();
                    interrupt.join(2000);
                }
                assertTrue(interrupted.get(), "interrupt must stop the read and stay set");
                assertEquals(TOKEN, read.get(client, origin + "/echo", null, authorized, 25, 5, 64));

                final var revoked = new AtomicBoolean();
                final var revoking = caller.submit(() -> read.get(
                        client,
                        origin + "/revoked",
                        null,
                        () -> {
                            if (revoked.get()) {
                                throw new SecurityException("fixture authority denied");
                            }
                        },
                        25,
                        5,
                        64));
                assertEquals("/revoked", stalls.poll(5, SECONDS));
                revoked.set(true);
                assertTrue(
                        assertThrows(ExecutionException.class, () -> revoking.get(2, SECONDS))
                                        .getCause()
                                instanceof SecurityException);

                closing = caller.submit(() -> read.get(client, origin + "/closed", null, authorized, 25, 5, 64));
                assertEquals("/closed", stalls.poll(5, SECONDS));
            }
            assertNull(closing.get(2, SECONDS));
            assertNull(read.get(client, origin + "/unexpected", TOKEN, authorized, 25, 5, 64));
            try (final var otherReader = new HttpsRead()) {
                assertEquals(TOKEN, otherReader.get(client, origin + "/echo", null, authorized, 25, 5, 64));
                assertEquals(
                        TEXT,
                        otherReader.get(client, origin + "/slow-success", null, authorized, 100, 25, length),
                        "a response body may complete after ten seconds when its effective timeout is higher");
            }
        }
    }

    static String pem(final KeyStore store) throws Exception {
        final var certificate = store.getCertificate(store.aliases().nextElement());
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }

    public static void main(final String[] args) {
        final int port = Integer.parseInt(args[0]);
        ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", port)));
        final var origin = "https://localhost:" + port;
        final Runnable authorized = () -> {};
        final int length = TEXT.getBytes(UTF_8).length;
        try (final var transport = new RestrictedHttps(null);
                final var read = new HttpsRead()) {
            final var client = transport.shared();
            assertEquals("", transport.trustId());
            assertEquals(TEXT, read.get(client, origin + "/text?view=full", TOKEN, authorized, 100, 5, length));
            assertNull(read.get(client, origin + "/text?view=full", TOKEN, authorized, 100, 5, length - 1));
            assertEquals(TOKEN, read.get(client, origin + "/echo", null, authorized, 100, 5, 64));
            assertNull(read.get(client, origin + "/echo", TOKEN, authorized, 100, 5, 64));
            assertNull(read.get(client, origin + "/accepted", TOKEN, authorized, 100, 5, 64));
            assertNull(read.get(client, origin + "/redirect", TOKEN, authorized, 100, 5, 64));
            final Runnable denied = () -> {
                throw new SecurityException("fixture authority denied");
            };
            assertThrows(
                    SecurityException.class, () -> read.get(client, origin + "/unexpected", TOKEN, denied, 100, 5, 64));
        }
    }
}
