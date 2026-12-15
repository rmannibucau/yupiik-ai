/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/**
 * One operation, one socket connect, at most one HTTP request. Works without JDK HTTP client internals
 * or native/JVM retry properties. A failed/partial write, EOF, TLS failure, status or parse error never
 * reconnects or replays. This is NOT exactly-once delivery/billing: a lost reply remains ambiguous.
 *
 * <p>Deliberately small HTTP/1.1 subset: buffered UTF-8, fixed-length or chunked uncompressed response,
 * at most 32 KiB response headers and 8 MiB body. Compressed, interim and close-delimited
 * replies fail closed, without another send. Cancellation and the request deadline close owned sockets
 * even during blocked I/O; DNS itself can remain blocked. No connection pool, proxy, cookies,
 * authenticator, redirects or TLS early data.
 */
public final class SingleAttemptTaskTransport implements AutoCloseable {
    static final class InvalidResponse extends IOException {
        InvalidResponse(final String message) {
            super(message);
        }

        InvalidResponse(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    private static final int MAX_HEADERS = 32768;
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final Pattern STATUS = Pattern.compile("HTTP/1\\.[01] [2-5][0-9][0-9]( .*)?");
    private static final Pattern LENGTH = Pattern.compile("[0-9]+");
    private static final Pattern CHUNK_LENGTH = Pattern.compile("[0-9a-fA-F]{1,8}");
    private static final Pattern LINES = Pattern.compile("\r\n");
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final ReentrantLock ownership = new ReentrantLock();
    private volatile boolean closed;
    private Socket rawSocket;
    private Socket tlsSocket;
    private Thread watcher;

    public HttpResponse<String> send(
            final HttpRequest request, final byte[] body, final BooleanSupplier cancelled, final Clock clock)
            throws IOException {
        // Consume the capability even on invalid input/cancellation. Reusing it is never a retry API.
        if (!attempted.compareAndSet(false, true)) {
            throw new IllegalStateException("Task transport attempt already consumed");
        }
        try {
            TaskTransportQualification.requireSupported(request);
            final var payload = body.clone();
            final var uri = request.uri();
            final var secure = "https".equals(uri.getScheme());
            final var port = uri.getPort() < 0 ? (secure ? 443 : 80) : uri.getPort();
            final var timeout =
                    Math.max(1, Math.toIntExact(request.timeout().orElseThrow().toMillis()));
            final var head = requestHead(request, payload.length, port);
            checkCancelled(cancelled);
            final var deadline = clock.instant().plus(request.timeout().orElseThrow());
            final var owner = Thread.currentThread();
            ownership.lock();
            try {
                checkOpen();
                watcher = Thread.ofVirtual().name("task-transport-cancellation").unstarted(() -> {
                    try {
                        while (!closed) {
                            if (owner.isInterrupted()
                                    || (cancelled != null && cancelled.getAsBoolean())
                                    || !clock.instant().isBefore(deadline)) {
                                close();
                                return;
                            }
                            LockSupport.parkNanos(10_000_000L);
                        }
                    } catch (final RuntimeException failure) {
                        // A broken cancellation source must fail closed.
                        close();
                    }
                });
                watcher.start();
            } finally {
                ownership.unlock();
            }
            // Exactly one connect call. DNS itself is not interruptible by socket close.
            try (final var socket = new Socket(Proxy.NO_PROXY)) {
                publish(socket, false);
                socket.connect(new InetSocketAddress(uri.getHost(), port), timeout);
                socket.setSoTimeout(timeout);
                if (secure) {
                    final SSLContext context;
                    try {
                        context = SSLContext.getDefault();
                    } catch (final NoSuchAlgorithmException unavailable) {
                        throw new IOException("Default TLS context unavailable", unavailable);
                    }
                    final var tls =
                            (SSLSocket) context.getSocketFactory().createSocket(socket, uri.getHost(), port, true);
                    publish(tls, true);
                    final var parameters = tls.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    parameters.setApplicationProtocols(new String[] {"http/1.1"});
                    tls.setSSLParameters(parameters);
                    tls.setSoTimeout(timeout);
                    tls.startHandshake();
                    return exchange(tls, request, head, payload, cancelled, Optional.of(tls.getSession()));
                }
                return exchange(socket, request, head, payload, cancelled, Optional.empty());
            }
        } finally {
            close();
        }
    }

    private void publish(final Socket socket, final boolean tls) throws IOException {
        ownership.lock();
        try {
            if (closed) {
                socket.close();
                throw new IOException("Task transport closed");
            }
            if (tls) {
                tlsSocket = socket;
            } else {
                rawSocket = socket;
            }
        } finally {
            ownership.unlock();
        }
    }

    @Override
    public void close() {
        final Socket raw;
        final Socket tls;
        final Thread activeWatcher;
        ownership.lock();
        try {
            closed = true;
            raw = rawSocket;
            tls = tlsSocket;
            activeWatcher = watcher;
            rawSocket = null;
            tlsSocket = null;
            watcher = null;
        } finally {
            ownership.unlock();
        }
        if (activeWatcher != null && activeWatcher != Thread.currentThread()) {
            activeWatcher.interrupt();
        }
        // Raw first: never wait for TLS close-notify on blocked network I/O.
        closeSocket(raw);
        closeSocket(tls);
    }

    private void closeSocket(final Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (final IOException ignored) {
                // Ownership is relinquished even when the socket reports a close failure.
            }
        }
    }

    private void checkOpen() throws IOException {
        if (closed) {
            throw new IOException("Task transport closed");
        }
    }

    private HttpResponse<String> exchange(
            final Socket socket,
            final HttpRequest request,
            final byte[] head,
            final byte[] body,
            final BooleanSupplier cancelled,
            final Optional<SSLSession> session)
            throws IOException {
        checkCancelled(cancelled);
        final var output = socket.getOutputStream();
        output.write(head);
        output.write(body);
        output.flush();
        // There is no path back to connect/write, including after an ambiguous partial response.
        final var input = new BufferedInputStream(socket.getInputStream());
        final var raw = readHeaders(input);
        final var lines = LINES.split(raw, -1);
        if (!STATUS.matcher(lines[0]).matches()) {
            throw new InvalidResponse("Unsupported task response status");
        }
        final var status = Integer.parseInt(lines[0].substring(9, 12));
        final var headers = new LinkedHashMap<String, List<String>>();
        for (int i = 1; i < lines.length; i++) {
            final var line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            final var colon = line.indexOf(':');
            if (colon <= 0 || Character.isWhitespace(line.charAt(0))) {
                throw new InvalidResponse("Malformed task response header");
            }
            final var name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            final var value = line.substring(colon + 1).trim();
            // Preserve each cookie field separately; joining would change its syntax (e.g. Expires).
            if ("set-cookie".equals(name) || "set-cookie2".equals(name)) {
                headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            } else if (headers.putIfAbsent(name, List.of(value)) != null) {
                throw new InvalidResponse("Duplicate task response header");
            }
        }
        if (headers.containsKey("content-encoding")
                && !headers.get("content-encoding").equals(List.of("identity"))) {
            throw new InvalidResponse("Unsupported task response framing/encoding");
        }
        final byte[] bytes;
        if (headers.containsKey("transfer-encoding")) {
            if (headers.containsKey("content-length")
                    || !"chunked"
                            .equalsIgnoreCase(headers.get("transfer-encoding").getFirst())) {
                throw new InvalidResponse("Unsupported task transfer encoding");
            }
            bytes = readChunks(input, cancelled);
        } else {
            bytes = readFixedBody(input, headers.get("content-length"));
        }
        checkCancelled(cancelled);
        return new Response(
                status,
                request,
                HttpHeaders.of(headers, (name, value) -> true),
                StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(bytes))
                        .toString(),
                session);
    }

    private byte[] readFixedBody(final InputStream input, final List<String> values) throws IOException {
        final int length;
        try {
            if (values == null || !LENGTH.matcher(values.getFirst()).matches()) {
                throw new NumberFormatException();
            }
            length = Integer.parseInt(values.getFirst());
        } catch (final NumberFormatException invalid) {
            throw new InvalidResponse("Task response requires a single Content-Length", invalid);
        }
        if (length > MAX_BODY) {
            throw new InvalidResponse("Task response exceeds byte ceiling");
        }
        return readExact(input, length);
    }

    private byte[] readChunks(final InputStream input, final BooleanSupplier cancelled) throws IOException {
        final var body = new ByteArrayOutputStream();
        for (int chunks = 0; chunks < MAX_HEADERS; chunks++) {
            checkCancelled(cancelled);
            final var line = new StringBuilder();
            int next;
            while ((next = input.read()) != '\r') {
                if (next < 0 || line.length() >= 8) {
                    throw new InvalidResponse("Malformed task response chunk size");
                }
                line.append((char) next);
            }
            if (input.read() != '\n' || !CHUNK_LENGTH.matcher(line).matches()) {
                throw new InvalidResponse("Malformed task response chunk size");
            }
            final var size = Long.parseLong(line.toString(), 16);
            if (size > MAX_BODY - body.size()) {
                throw new InvalidResponse("Task response exceeds byte ceiling");
            }
            if (size == 0) {
                requireCrlf(input); // Trailers are not used as accounting evidence.
                return body.toByteArray();
            }
            body.writeBytes(readExact(input, (int) size));
            requireCrlf(input);
        }
        throw new InvalidResponse("Task response exceeds chunk count ceiling");
    }

    private void requireCrlf(final InputStream input) throws IOException {
        if (input.read() != '\r' || input.read() != '\n') {
            throw new InvalidResponse("Malformed task response chunk framing");
        }
    }

    private byte[] readExact(final InputStream input, final int length) throws IOException {
        final var bytes = input.readNBytes(length);
        if (bytes.length != length) {
            throw new EOFException("Truncated task response");
        }
        return bytes;
    }

    private byte[] requestHead(final HttpRequest request, final int length, final int port) {
        final var uri = request.uri();
        final var path = uri.getRawPath();
        final var head = new StringBuilder("POST ")
                .append(path == null || path.isEmpty() ? "/" : path)
                .append(" HTTP/1.1\r\nHost: ")
                .append(uri.getHost())
                .append(':')
                .append(port)
                .append("\r\nConnection: close\r\nContent-Length: ")
                .append(length)
                .append("\r\nAccept-Encoding: identity\r\n");
        request.headers().map().forEach((name, values) -> {
            for (final var value : values) {
                head.append(name).append(": ").append(value).append("\r\n");
            }
        });
        return head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    private String readHeaders(final InputStream input) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        int end = 0;
        while (bytes.size() < MAX_HEADERS) {
            final var value = input.read();
            if (value < 0) {
                throw new EOFException("Missing task response headers");
            }
            if (value > 126 || (value < 32 && value != '\r' && value != '\n' && value != '\t')) {
                throw new InvalidResponse("Unsupported task response header bytes");
            }
            bytes.write(value);
            end = (end << 8) | value;
            if (end == 0x0d0a0d0a) {
                return bytes.toString(StandardCharsets.US_ASCII);
            }
        }
        throw new InvalidResponse("Task response headers exceed byte ceiling");
    }

    private void checkCancelled(final BooleanSupplier cancelled) throws IOException {
        checkOpen();
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) {
            throw new IOException("Task transport cancelled");
        }
    }

    private record Response(
            int statusCode, HttpRequest request, HttpHeaders headers, String body, Optional<SSLSession> sslSession)
            implements HttpResponse<String> {
        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
