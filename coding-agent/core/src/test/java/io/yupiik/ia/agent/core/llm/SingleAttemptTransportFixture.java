/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** JDK-only fixture: compile this exact source and the two production transport classes for native evidence. */
public final class SingleAttemptTransportFixture {
    private static final byte[] BODY = "{\"synthetic\":\"exact body\"}".getBytes(StandardCharsets.UTF_8);

    private SingleAttemptTransportFixture() {}

    public static void main(final String[] args) throws Exception {
        // Optional synthetic PKCS12, generated locally with keytool, never a provider credential.
        final var tls = args.length == 0 ? null : tls(Path.of(args[0]));
        run(tls);
        System.out.println("PASS single-attempt transport: " + (tls == null ? "HTTP" : "HTTP+HTTPS"));
    }

    public static void run(final SSLContext tls) throws Exception {
        for (final var secure : tls == null ? new boolean[] {false} : new boolean[] {false, true}) {
            for (final var response : new String[] {
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nSet-Cookie: first=one; Expires=Wed, 21 Oct 2037 07:28:00 GMT\r\n"
                        + "set-cookie: second=two\r\nSet-Cookie2: first=one; Version=1\r\nset-cookie2: second=two; Version=1\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n\u00c3\u00a9", // Valid UTF-8 bytes, not ASCII.
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n\u00c3(", // Invalid UTF-8 must not be repaired.
                "", // Entire request accepted; response lost. Must not replay.
                "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nx",
                "HTTP/1.1 307 Redirect\r\nLocation: /replay\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 429 Limited\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 8388609\r\n\r\n",
                "HTTP/1.1 100 Continue\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 0\r\n\r\n"
            }) {
                exchange(response, secure ? tls : null);
            }
        }
        cancelledNeverConnects();
        refusedConnectIsConsumed();
        if (tls != null) {
            tlsFailureDoesNotReconnectOrDowngrade(tls);
            tlsFailureDoesNotReconnectOrDowngrade(null);
        }
    }

    private static void tlsFailureDoesNotReconnectOrDowngrade(final SSLContext tls) throws Exception {
        // 127.0.0.2 is Linux loopback, but is deliberately absent from the synthetic certificate SAN.
        final var host = tls == null ? "127.0.0.1" : "127.0.0.2";
        try (final var listener = ServerSocketChannel.open();
                final var executor = Executors.newSingleThreadExecutor()) {
            listener.bind(new InetSocketAddress(host, 0));
            final var port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
            final var observed = executor.submit(() -> {
                try (final var accepted = listener.accept();
                        final var socket = tls == null
                                ? accepted.socket()
                                : tls.getSocketFactory().createSocket(accepted.socket(), host, port, true)) {
                    socket.setSoTimeout(3000);
                    if (socket instanceof SSLSocket secure) {
                        secure.setUseClientMode(false);
                        try {
                            secure.startHandshake();
                            check(secure.getInputStream().read() == -1, "HTTP sent despite wrong TLS identity");
                        } catch (final IOException rejected) {
                            // Client must reject the trusted certificate's wrong endpoint identity.
                        }
                    } else {
                        check(socket.getInputStream().read() == 22, "TLS endpoint received plaintext HTTP");
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                    return true;
                }
            });
            final var request = request("https://" + host + ':' + port + "/exact%2Fpath");
            final var attempt = new SingleAttemptTaskTransport();
            try {
                attempt.send(request, BODY, null, Clock.systemUTC());
                throw new AssertionError("TLS failure accepted");
            } catch (final SSLException expected) {
                // No HTTP request was sent and no plaintext/alternate-connection fallback is allowed.
            }
            check(observed.get(5, TimeUnit.SECONDS), "No TLS handshake observed");
            try {
                attempt.send(request, BODY, null, Clock.systemUTC());
                throw new AssertionError("TLS attempt reused");
            } catch (final IllegalStateException expected) {
                // Consumed even before the HTTP write.
            }
            listener.configureBlocking(false);
            try (final var extra = listener.accept()) {
                check(extra == null, "TLS failure reconnected/downgraded");
            }
        }
    }

    private static void exchange(final String response, final SSLContext tls) throws Exception {
        try (final var listener = ServerSocketChannel.open();
                final var executor = Executors.newSingleThreadExecutor()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            final var address = (InetSocketAddress) listener.getLocalAddress();
            final var request =
                    request((tls == null ? "http" : "https") + "://127.0.0.1:" + address.getPort() + "/exact%2Fpath");
            final var observed = executor.submit(() -> {
                try (final var accepted = listener.accept();
                        final var socket = tls == null
                                ? accepted.socket()
                                : tls.getSocketFactory()
                                        .createSocket(accepted.socket(), "127.0.0.1", address.getPort(), true)) {
                    socket.setSoTimeout(3000); // Failure bound only; no test sleeps or absence waits.
                    if (socket instanceof SSLSocket secure) {
                        secure.setUseClientMode(false);
                        secure.startHandshake();
                    }
                    final var input = socket.getInputStream();
                    final var head = new ByteArrayOutputStream();
                    int end = 0;
                    while (end != 0x0d0a0d0a && head.size() < 32768) {
                        final var value = input.read();
                        check(value >= 0, "Incomplete request headers");
                        head.write(value);
                        end = (end << 8) | value;
                    }
                    final var text = head.toString(StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
                    check(text.startsWith("post /exact%2fpath http/1.1\r\n"), "Exact endpoint changed");
                    check(text.contains("content-length: " + BODY.length + "\r\n"), "Bad request framing");
                    check(text.contains("authorization: bearer synthetic\r\n"), "Static credential changed");
                    check(Arrays.equals(BODY, input.readNBytes(BODY.length)), "Exact body changed");
                    if (!response.isEmpty()) {
                        socket.getOutputStream().write(response.getBytes(StandardCharsets.ISO_8859_1));
                        socket.getOutputStream().flush();
                        socket.shutdownOutput();
                        // Peer closes after response or failure. Any second request on this socket fails.
                        check(input.read() == -1, "More than one request on one connection");
                    }
                    return true;
                }
            });
            final var attempt = new SingleAttemptTaskTransport();
            try {
                final var reply = attempt.send(request, BODY, () -> false, Clock.systemUTC());
                final var expected = Integer.parseInt(response.substring(9, 12));
                check(reply.statusCode() == expected, "Wrong status");
                check(reply.previousResponse().isEmpty(), "Redirect history");
                if (response.contains("Set-Cookie:")) {
                    check(
                            reply.headers()
                                    .allValues("Set-Cookie")
                                    .equals(List.of("first=one; Expires=Wed, 21 Oct 2037 07:28:00 GMT", "second=two")),
                            "Set-Cookie field values were lost, joined or reordered");
                    check(
                            reply.headers()
                                    .allValues("Set-Cookie2")
                                    .equals(List.of("first=one; Version=1", "second=two; Version=1")),
                            "Set-Cookie2 field values were lost, joined or reordered");
                }
                if (expected == 200) {
                    check(
                            (response.endsWith("\u00c3\u00a9") ? "\u00e9" : "ok").equals(reply.body()),
                            "Unsupported framing or body encoding accepted");
                }
            } catch (final IOException failure) {
                check(
                        response.isEmpty()
                                || response.endsWith("\u00c3(")
                                || response.contains("Length: 4")
                                || response.contains("Length: 8388609")
                                || response.contains("100 Continue")
                                || response.contains("gzip")
                                || response.contains("Length: 0\r\nContent-Length"),
                        "Unexpected transport failure: " + failure);
            }
            check(observed.get(5, TimeUnit.SECONDS), "No observed request");
            try {
                attempt.send(request, BODY, null, Clock.systemUTC());
                throw new AssertionError("Attempt reused");
            } catch (final IllegalStateException expected) {
                // Capability consumed after success and after every failure.
            }
            listener.configureBlocking(false);
            try (final var extra = listener.accept()) {
                check(extra == null, "Transport reconnected/replayed");
            }
        }
    }

    private static void cancelledNeverConnects() throws Exception {
        try (final var listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            final var attempt = new SingleAttemptTaskTransport();
            final var address = (InetSocketAddress) listener.getLocalAddress();
            final var request = request("http://127.0.0.1:" + address.getPort() + "/exact%2Fpath");
            try {
                attempt.send(request, BODY, () -> true, Clock.systemUTC());
                throw new AssertionError("Cancellation ignored");
            } catch (final IOException expected) {
                // No socket was opened.
            }
            listener.configureBlocking(false);
            try (final var extra = listener.accept()) {
                check(extra == null, "Cancelled operation connected");
            }
        }
    }

    private static void refusedConnectIsConsumed() throws Exception {
        final int port;
        try (final var listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
        }
        final var attempt = new SingleAttemptTaskTransport();
        final var request = request("http://127.0.0.1:" + port + "/exact%2Fpath");
        try {
            attempt.send(request, BODY, null, Clock.systemUTC());
            throw new AssertionError("Refused connection succeeded");
        } catch (final IOException expected) {
            // Failure cannot mint another attempt.
        }
        try {
            attempt.send(request, BODY, null, Clock.systemUTC());
            throw new AssertionError("Refused attempt reused");
        } catch (final IllegalStateException expected) {
            // Expected.
        }
    }

    private static HttpRequest request(final String uri) {
        return HttpRequest.newBuilder(URI.create(uri))
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer synthetic")
                .POST(HttpRequest.BodyPublishers.ofByteArray(BODY))
                .build();
    }

    private static SSLContext tls(final Path file) throws Exception {
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "synthetic".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "synthetic".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        // Isolated fixture process only; no application/JUnit global state is changed.
        SSLContext.setDefault(context);
        return context;
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
