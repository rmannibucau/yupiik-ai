/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Host-only, one-use HTTP/1.1 binary receive-pack transport. Each instance permits one advertisement
 * GET OR one prepared POST, not both. No redirects, retries, authentication challenge replay, proxy,
 * cookies, connection pool, or HTTP client global defaults. A partial write or lost reply is ambiguous:
 * this class supplies neither durable intent nor publication authority nor reconciliation.
 *
 * <p>The controller must bind the exact repository and prepared request into its authority callback,
 * durably record intent before a POST, and independently reconcile afterwards. The callback runs
 * after TLS verification and credential lookup, immediately before the first HTTP write. Denial sends
 * no HTTP bytes, but does not undo DNS/connect/TLS. Credentials and callbacks remain host-side and
 * must be nonblocking. No diagnostic includes peer bodies, headers, credentials, or repository paths.
 *
 * <p>Only status 200 with the correct Git media type, identity encoding and a single Content-Length
 * or chunked framing is accepted. Chunk extensions, trailers, interim and close-delimited responses
 * are deliberately unsupported. Header/chunk metadata, chunk count and decoded body are bounded.
 * A monotonic deadline, interruption, cancellation or close closes the raw socket first, including
 * during TLS/write/read. All owned sockets and the watcher are drained before the operation returns.
 * JDK DNS and controller callbacks cannot be forcibly interrupted; the deadline is checked again
 * after they return. Callers must close an abandoned instance.
 */
public final class GitPublicationTransport implements AutoCloseable {
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern STATUS = Pattern.compile("HTTP/1\\.[01] [2-5][0-9][0-9]( [\\x20-\\x7e]*)?");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+");
    private static final Pattern HEX = Pattern.compile("[0-9A-Fa-f]+");

    /** All limits must be positive; timeout must fit a positive int number of milliseconds. */
    public record Limits(
            int maxRequestBytes, int maxHeaderBytes, int maxResponseBytes, int maxChunks, Duration timeout) {
        public Limits {
            Objects.requireNonNull(timeout, "timeout");
            if (maxRequestBytes <= 0
                    || maxHeaderBytes <= 0
                    || maxResponseBytes <= 0
                    || maxChunks <= 0
                    || timeout.isNegative()
                    || timeout.isZero()
                    || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0
                    || timeout.toMillis() < 1) {
                throw new IllegalArgumentException("Positive finite transport limits required");
            }
        }
    }

    /** A controller-owned closure capturing task/attempt, exact repository, intent and request identity. */
    @FunctionalInterface
    public interface DispatchAuthority {
        void check() throws IOException;
    }

    private final URI repository;
    private final SSLContext tlsContext;
    private final Limits limits;
    private final Supplier<String> authorization;
    private final DispatchAuthority authority;
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final ReentrantLock ownership = new ReentrantLock();
    private volatile boolean closed;
    private Socket rawSocket;
    private Socket tlsSocket;
    private Thread watcher;

    /**
     * Exact absolute HTTPS repository URI (no userinfo/query/fragment, trailing slash, dot segments,
     * percent escapes or ambiguous separators). No normalization or repository inference occurs.
     * The supplied SSLContext must trust the intended server; HTTPS endpoint identification is always
     * enabled independently of that context. Authorization supplies a fresh full header value, or null
     * for anonymous access. It is never consulted again after a challenge or failure.
     */
    public GitPublicationTransport(
            final URI repository,
            final SSLContext tlsContext,
            final Limits limits,
            final Supplier<String> authorization,
            final DispatchAuthority authority) {
        this.repository = requireRepository(repository);
        this.tlsContext = Objects.requireNonNull(tlsContext, "tlsContext");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.authorization = Objects.requireNonNull(authorization, "authorization");
        this.authority = Objects.requireNonNull(authority, "authority");
    }

    /** GET exactly repository + /info/refs?service=git-receive-pack; returns owned binary bytes. */
    public byte[] advertisement(final BooleanSupplier cancelled) throws IOException {
        return send(Operation.ADVERTISEMENT, new byte[0], cancelled);
    }

    /** POST exactly Request.body(), with fixed Content-Length; no arbitrary upload API is exposed. */
    public byte[] publish(final GitPublicationProtocol.Request request, final BooleanSupplier cancelled)
            throws IOException {
        return send(
                Operation.PUBLICATION,
                Objects.requireNonNull(request, "request").body(),
                cancelled);
    }

    /** Read-only exact-object acquisition on a fresh one-attempt connection. */
    public byte[] fetch(final String wantedCommit, final BooleanSupplier cancelled) throws IOException {
        return send(Operation.FETCH, GitFetchProtocol.request(wantedCommit), cancelled);
    }

    private enum Operation {
        ADVERTISEMENT,
        PUBLICATION,
        FETCH
    }

    private byte[] send(final Operation operation, final byte[] payload, final BooleanSupplier cancelled)
            throws IOException {
        if (!attempted.compareAndSet(false, true)) {
            throw new IllegalStateException("Publication transport attempt already consumed");
        }
        final long started = System.nanoTime();
        final long duration = limits.timeout().toNanos();
        final var owner = Thread.currentThread();
        try {
            Objects.requireNonNull(cancelled, "cancelled");
            checkActive(cancelled, started, duration);
            // Request owns its bytes and returns a defensive copy; never re-encode or alter the pack.
            final var body = payload.clone();
            if (body.length > limits.maxRequestBytes()) {
                throw new IOException("Publication request exceeds byte ceiling");
            }
            startWatcher(owner, cancelled, started, duration);
            final var port = repository.getPort() < 0 ? 443 : repository.getPort();
            final var host = repository.getHost();
            final var socket = new Socket(Proxy.NO_PROXY);
            publishSocket(socket, false);
            socket.connect(
                    new InetSocketAddress(host, port), (int) limits.timeout().toMillis());
            socket.setSoTimeout((int) limits.timeout().toMillis());
            checkActive(cancelled, started, duration);
            final var tls = (SSLSocket) tlsContext.getSocketFactory().createSocket(socket, host, port, true);
            publishSocket(tls, true);
            final var parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setApplicationProtocols(new String[] {"http/1.1"});
            tls.setSSLParameters(parameters);
            tls.setSoTimeout((int) limits.timeout().toMillis());
            tls.startHandshake();
            checkActive(cancelled, started, duration);
            final var credential = authorization.get();
            final var head = requestHead(operation, body.length, credential);
            final var output = tls.getOutputStream();
            checkActive(cancelled, started, duration);
            authority.check();
            checkActive(cancelled, started, duration);
            output.write(head);
            output.write(body);
            output.flush();
            final var response = readResponse(new BufferedInputStream(tls.getInputStream()), operation);
            checkActive(cancelled, started, duration);
            return response;
        } finally {
            close();
        }
    }

    private byte[] requestHead(final Operation operation, final int length, final String credential)
            throws IOException {
        if (credential != null
                && (credential.isEmpty() || credential.length() > limits.maxHeaderBytes() || !printable(credential))) {
            throw new IOException("Invalid host authorization value");
        }
        final var advertisement = operation == Operation.ADVERTISEMENT;
        final var service = operation == Operation.FETCH ? "git-upload-pack" : "git-receive-pack";
        final var target =
                repository.getRawPath() + (advertisement ? "/info/refs?service=git-receive-pack" : "/" + service);
        final var head = (advertisement ? "GET " : "POST ") + target + " HTTP/1.1\r\nHost: "
                + repository.getRawAuthority() + "\r\nConnection: close\r\nAccept-Encoding: identity\r\nAccept: "
                + mediaType(operation) + "\r\n"
                + (advertisement
                        ? ""
                        : "Content-Type: application/x-" + service + "-request\r\nContent-Length: " + length + "\r\n")
                + (credential == null ? "" : "Authorization: " + credential + "\r\n") + "\r\n";
        final var bytes = head.getBytes(StandardCharsets.US_ASCII);
        if (bytes.length > limits.maxHeaderBytes()) {
            throw new IOException("Publication request headers exceed byte ceiling");
        }
        return bytes;
    }

    private byte[] readResponse(final InputStream input, final Operation operation) throws IOException {
        final var budget = new MetadataBudget(limits.maxHeaderBytes());
        final var status = line(input, budget);
        if (!STATUS.matcher(status).matches() || !status.substring(9, 12).equals("200")) {
            throw new IOException("Publication HTTP response not accepted");
        }
        final Map<String, String> headers = new HashMap<>();
        for (String line; !(line = line(input, budget)).isEmpty(); ) {
            final var colon = line.indexOf(':');
            if (colon < 1 || !TOKEN.matcher(line.substring(0, colon)).matches()) {
                throw new IOException("Malformed publication response header");
            }
            final var name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            final var value = line.substring(colon + 1).trim();
            if (headers.putIfAbsent(name, value) != null) {
                throw new IOException("Duplicate publication response header");
            }
        }
        if (!mediaType(operation).equalsIgnoreCase(headers.get("content-type"))
                || (headers.containsKey("content-encoding")
                        && !"identity".equalsIgnoreCase(headers.get("content-encoding")))) {
            throw new IOException("Unsupported publication response type or encoding");
        }
        final var length = headers.get("content-length");
        final var transfer = headers.get("transfer-encoding");
        if (transfer == null) {
            if (length == null || !DECIMAL.matcher(length).matches()) {
                throw new IOException("Publication response requires explicit framing");
            }
            final var count = boundedNumber(length, 10, limits.maxResponseBytes());
            return exact(input, count);
        }
        if (length != null || !"chunked".equalsIgnoreCase(transfer)) {
            throw new IOException("Ambiguous publication response framing");
        }
        final var body = new ByteArrayOutputStream();
        for (int chunks = 0; ; chunks++) {
            if (chunks >= limits.maxChunks()) {
                throw new IOException("Publication response exceeds chunk ceiling");
            }
            final var size = line(input, budget);
            if (!HEX.matcher(size).matches()) {
                throw new IOException("Unsupported publication response chunk");
            }
            final var count = boundedNumber(size, 16, limits.maxResponseBytes() - body.size());
            if (count == 0) {
                if (!line(input, budget).isEmpty()) {
                    throw new IOException("Publication response trailers unsupported");
                }
                return body.toByteArray();
            }
            body.write(exact(input, count));
            if (!line(input, budget).isEmpty()) {
                throw new IOException("Malformed publication chunk terminator");
            }
        }
    }

    private static int boundedNumber(final String value, final int radix, final int ceiling) throws IOException {
        int result = 0;
        for (int i = 0; i < value.length(); i++) {
            final var digit = Character.digit(value.charAt(i), radix);
            if (result > (ceiling - digit) / radix || digit > ceiling) {
                throw new IOException("Publication response exceeds byte ceiling");
            }
            result = result * radix + digit;
        }
        return result;
    }

    private static byte[] exact(final InputStream input, final int length) throws IOException {
        final var bytes = input.readNBytes(length);
        if (bytes.length != length) {
            throw new EOFException("Truncated publication response");
        }
        return bytes;
    }

    private static String line(final InputStream input, final MetadataBudget budget) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        while (true) {
            final var value = metadataByte(input, budget);
            if (value == '\r') {
                if (metadataByte(input, budget) != '\n') {
                    throw new IOException("Malformed publication response line");
                }
                return bytes.toString(StandardCharsets.US_ASCII);
            }
            if (value < 32 || value > 126) {
                throw new IOException("Invalid publication response metadata");
            }
            bytes.write(value);
        }
    }

    private static int metadataByte(final InputStream input, final MetadataBudget budget) throws IOException {
        if (budget.remaining-- <= 0) {
            throw new IOException("Publication response metadata exceeds byte ceiling");
        }
        final var value = input.read();
        if (value == -1) {
            throw new EOFException("Truncated publication response metadata");
        }
        return value;
    }

    private static final class MetadataBudget {
        private int remaining;

        private MetadataBudget(final int remaining) {
            this.remaining = remaining;
        }
    }

    private static String mediaType(final Operation operation) {
        return switch (operation) {
            case ADVERTISEMENT -> "application/x-git-receive-pack-advertisement";
            case PUBLICATION -> "application/x-git-receive-pack-result";
            case FETCH -> "application/x-git-upload-pack-result";
        };
    }

    private static URI requireRepository(final URI uri) {
        Objects.requireNonNull(uri, "repository");
        final var path = uri.getRawPath();
        if (!"https".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || uri.getRawAuthority().endsWith(":")
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || path == null
                || !path.startsWith("/")
                || path.endsWith("/")
                || !printable(uri.toString())
                || path.contains("%")
                || path.contains("\\")
                || path.contains("//")
                || !uri.normalize().equals(uri)
                || path.endsWith("/.")
                || path.endsWith("/..")) {
            throw new IllegalArgumentException("Exact unambiguous HTTPS repository URI required");
        }
        return uri;
    }

    private static boolean printable(final String value) {
        return value.chars().allMatch(c -> c >= 32 && c <= 126);
    }

    private void checkActive(final BooleanSupplier cancelled, final long started, final long duration)
            throws IOException {
        if (closed
                || Thread.currentThread().isInterrupted()
                || cancelled.getAsBoolean()
                || System.nanoTime() - started >= duration) {
            throw new IOException("Publication transport closed, cancelled or expired");
        }
    }

    private void startWatcher(
            final Thread owner, final BooleanSupplier cancelled, final long started, final long duration)
            throws IOException {
        ownership.lock();
        try {
            if (closed) {
                throw new IOException("Publication transport closed");
            }
            watcher = Thread.ofVirtual()
                    .name("git-publication-transport-deadline")
                    .unstarted(() -> {
                        try {
                            while (!closed) {
                                if (owner.isInterrupted()
                                        || cancelled.getAsBoolean()
                                        || System.nanoTime() - started >= duration) {
                                    close();
                                    return;
                                }
                                LockSupport.parkNanos(5_000_000L);
                            }
                        } catch (final RuntimeException failure) {
                            close(); // A failing cancellation source is a denial, never permission to continue.
                        }
                    });
            watcher.start();
        } finally {
            ownership.unlock();
        }
    }

    private void publishSocket(final Socket socket, final boolean tls) throws IOException {
        ownership.lock();
        try {
            if (closed) {
                socket.close();
                throw new IOException("Publication transport closed");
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

    /** Idempotent cancellation; raw socket first to avoid waiting on TLS close-notify. */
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
            // Keep ownership references: concurrent close callers must also wait for resource drain.
        } finally {
            ownership.unlock();
        }
        closeSocket(raw);
        closeSocket(tls);
        if (activeWatcher != null && activeWatcher != Thread.currentThread()) {
            activeWatcher.interrupt();
            boolean interrupted = false;
            while (activeWatcher.isAlive()) {
                try {
                    activeWatcher.join();
                } catch (final InterruptedException interruption) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void closeSocket(final Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (final IOException ignored) {
                // No retry or replay even when close fails.
            }
        }
    }
}
