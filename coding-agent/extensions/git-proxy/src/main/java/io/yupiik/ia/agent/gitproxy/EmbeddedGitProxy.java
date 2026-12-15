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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;

/**
 * Controller-owned, explicitly started loopback smart-HTTP transport. No bot dependency or native Git.
 * Approved upstreams must be trusted HTTPS servers; only controller credentials reach them.
 * Receive-pack requires a controller mediator as well as a write grant; it is never forwarded raw.
 * The lifecycle owner MUST close scopes on waiting, cancellation and restart, even without requests.
 */
public final class EmbeddedGitProxy implements AutoCloseable {
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern LENGTH = Pattern.compile("[0-9]{1,18}");
    private static final Pattern PATH = Pattern.compile("(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+");
    private static final Pattern ROUTE = Pattern.compile(
            "/git/([a-f0-9-]{36})/([A-Za-z0-9_-]{1,80})\\.git/(info/refs|git-upload-pack|git-receive-pack)");
    private static final Set<String> HEADERS = Set.of(
            "host",
            "authorization",
            "user-agent",
            "accept",
            "accept-encoding",
            "accept-language",
            "pragma",
            "cache-control",
            "expect",
            "content-type",
            "content-length",
            "transfer-encoding",
            "git-protocol",
            "connection");
    private final HttpServer server;
    private final HttpClient client;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, Scope> scopes = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cleanupFailed = new AtomicBoolean();
    private final AtomicInteger handlers = new AtomicInteger();
    private final AtomicInteger responses = new AtomicInteger();
    private volatile boolean serverStopped;
    private volatile boolean closeCompleted;
    private final Semaphore permits;
    private final Limits limits;
    private final Clock clock;
    private final String origin;
    private final String host;

    /** Byte ceilings are per exchange, not quotas; timeout also covers body streaming. */
    public record Limits(long requestBytes, long responseBytes, Duration timeout, int concurrency) {
        public Limits {
            if (requestBytes < 1
                    || responseBytes < 1
                    || timeout == null
                    || timeout.isNegative()
                    || timeout.isZero()
                    || timeout.compareTo(Duration.ofHours(1)) > 0
                    || concurrency < 1) {
                throw new IllegalArgumentException("Invalid Git transport limits");
            }
        }
    }

    /** Immutable exact HTTPS repository root. A read grant is the default. No credentials in this URI. */
    public record Grant(URI upstream, boolean write) {
        public Grant {
            if (upstream == null
                    || !"https".equals(upstream.getScheme())
                    || upstream.getHost() == null
                    || upstream.getRawUserInfo() != null
                    || upstream.getRawQuery() != null
                    || upstream.getRawFragment() != null
                    || upstream.getPort() == 0
                    || upstream.getPort() < -1
                    || upstream.getPort() > 65535
                    || !PATH.matcher(upstream.getRawPath()).matches()
                    || !upstream.normalize().equals(upstream)) {
                throw new IllegalArgumentException("Invalid approved Git upstream");
            }
        }

        public static Grant readOnly(final URI upstream) {
            return new Grant(upstream, false);
        }
    }

    /** Exact logical-task/session/attempt identity captured for every authority and credential lookup. */
    public record Authority(String task, String session, String attempt) {
        public Authority {
            if (task == null
                    || task.isBlank()
                    || session == null
                    || session.isBlank()
                    || attempt == null
                    || attempt.isBlank()) {
                throw new IllegalArgumentException("Missing Git invocation identity");
            }
        }
    }

    @FunctionalInterface
    public interface AuthorityCheck {
        /** Throw on any stale identity, state, policy or credential revision. Never log secrets. */
        void check(Authority authority);
    }

    @FunctionalInterface
    public interface UpstreamCredentials {
        /** Host-only full Authorization value, fetched afresh per request; null means anonymous. */
        String authorization(Authority authority, String alias, URI approvedUpstream);
    }

    @FunctionalInterface
    public interface ReceiveHandler {
        /**
         * Controller-only receive advertisement or POST, never an upstream forwarding hook.
         * Identity and exact repository come from the authenticated scope, not worker arguments.
         * Request bytes are owned by this invocation and bounded by Limits.requestBytes (empty for
         * advertisement); return content bytes bounded by Limits.responseBytes. The proxy supplies
         * the fixed Git response type, not callback-selected headers or status.
         *
         * The handler runs in the owned exchange task. Check liveness before sensitive work and
         * during long operations; it throws on cancellation, deadline, expiry or stale authority.
         * Cancellation also interrupts the handler, but is not proof of retirement and cannot undo
         * side effects. Publication policy and host credentials remain the controller's responsibility.
         * Do not retain the liveness check or spawn unowned work beyond this call.
         */
        byte[] handle(
                Authority authority,
                String alias,
                URI approvedUpstream,
                boolean advertisement,
                byte[] request,
                Runnable checkLive)
                throws Exception;
    }

    /**
     * Creates and starts one owned listener. Binding is restricted to explicit loopback addresses.
     * Null TLS context uses JDK trust; a supplied context supports controller-managed private CAs.
     * Worker Basic auth is plaintext: use only an explicitly trusted same-user loopback/bridge.
     */
    public EmbeddedGitProxy(
            final InetSocketAddress bind, final Limits limits, final Clock clock, final SSLContext upstreamTls)
            throws IOException {
        if (bind == null || bind.getAddress() == null || !bind.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("Git listener requires explicit loopback binding");
        }
        this.limits = Objects.requireNonNull(limits);
        this.clock = Objects.requireNonNull(clock);
        permits = new Semaphore(limits.concurrency());
        final var builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .connectTimeout(limits.timeout())
                .version(HttpClient.Version.HTTP_1_1);
        if (upstreamTls != null) {
            builder.sslContext(upstreamTls);
        }
        server = HttpServer.create(bind, 0);
        try {
            client = builder.build();
        } catch (final RuntimeException failure) {
            server.stop(0);
            executor.shutdownNow();
            timer.shutdownNow();
            throw new IllegalStateException("Git listener unavailable");
        }
        final var address = server.getAddress().getAddress().getHostAddress();
        host = (address.contains(":") ? "[" + address + "]" : address) + ":"
                + server.getAddress().getPort();
        origin = "http://" + host;
        try {
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        } catch (final RuntimeException failure) {
            close();
            throw new IllegalStateException("Git listener unavailable");
        }
    }

    /** Creates a fresh, immutable capability. Password is handed off once, never included in a URI. */
    public Scope open(
            final Authority authority,
            final Instant expiresAt,
            final Map<String, Grant> aliases,
            final AuthorityCheck authorityCheck,
            final UpstreamCredentials upstreamCredentials,
            final Consumer<String> privatePasswordHandoff) {
        return open(authority, expiresAt, aliases, authorityCheck, upstreamCredentials, privatePasswordHandoff, null);
    }

    /**
     * Opens a capability with an optional controller-owned receive mediator. Both receive routes
     * require a write grant and this handler; null rejects receive-pack without credential lookup.
     * Upload-pack retains the existing host-authenticated transport. No receive fallback exists.
     */
    public Scope open(
            final Authority authority,
            final Instant expiresAt,
            final Map<String, Grant> aliases,
            final AuthorityCheck authorityCheck,
            final UpstreamCredentials upstreamCredentials,
            final Consumer<String> privatePasswordHandoff,
            final ReceiveHandler receiveHandler) {
        if (closed.get()) {
            throw new IllegalStateException("Git listener closed");
        }
        if (expiresAt == null
                || !clock.instant().isBefore(expiresAt)
                || Duration.between(clock.instant(), expiresAt).compareTo(Duration.ofMinutes(15)) > 0) {
            throw new IllegalArgumentException("Git invocation expiry must be within fifteen minutes");
        }
        final var scope = new Scope(
                authority,
                expiresAt,
                aliases,
                authorityCheck,
                upstreamCredentials,
                privatePasswordHandoff,
                receiveHandler);
        scopes.put(scope.id, scope);
        if (closed.get()) {
            scope.close();
            throw new IllegalStateException("Git listener closed");
        }
        try {
            scope.expiry = timer.schedule(
                    scope::close,
                    Math.max(0, Duration.between(clock.instant(), expiresAt).toMillis()),
                    TimeUnit.MILLISECONDS);
        } catch (final RuntimeException unavailable) {
            scope.close();
            throw new IllegalStateException("Git listener unavailable");
        }
        try {
            if (scope.revoked.get()) {
                scope.cleanup(() -> scope.expiry.cancel(false));
            }
        } finally {
            scope.registrationCompleted = true;
        }
        return scope;
    }

    public final class Scope implements AutoCloseable {
        private final String id = UUID.randomUUID().toString();
        private final Authority authority;
        private final Instant expiresAt;
        private final Map<String, Grant> aliases;
        private final UpstreamCredentials upstreamCredentials;
        private final ReceiveHandler receiveHandler;
        private final InvocationCredentials credentials;
        private final AtomicBoolean revoked = new AtomicBoolean();
        private final Lock registration = new ReentrantLock();
        private final AtomicInteger handlers = new AtomicInteger();
        private final AtomicInteger responses = new AtomicInteger();
        private final AtomicInteger cleanups = new AtomicInteger();
        private final AtomicBoolean cleanupFailed = new AtomicBoolean();
        private volatile boolean registrationCompleted;
        private volatile boolean closeCompleted;
        private final Set<Active> active = ConcurrentHashMap.newKeySet();
        private volatile ScheduledFuture<?> expiry;

        private Scope(
                final Authority authority,
                final Instant expiresAt,
                final Map<String, Grant> aliases,
                final AuthorityCheck authorityCheck,
                final UpstreamCredentials upstreamCredentials,
                final Consumer<String> privatePasswordHandoff,
                final ReceiveHandler receiveHandler) {
            this.authority = Objects.requireNonNull(authority);
            this.expiresAt = Objects.requireNonNull(expiresAt);
            this.aliases = Map.copyOf(aliases);
            if (this.aliases.isEmpty()
                    || this.aliases.keySet().stream()
                            .anyMatch(a -> !ALIAS.matcher(a).matches())) {
                throw new IllegalArgumentException("Invalid Git aliases");
            }
            this.upstreamCredentials = Objects.requireNonNull(upstreamCredentials);
            this.receiveHandler = receiveHandler;
            Objects.requireNonNull(authorityCheck);
            try {
                credentials = new InvocationCredentials(
                        id,
                        () -> {
                            if (closed.get()
                                    || revoked.get()
                                    || !clock.instant().isBefore(expiresAt)) {
                                throw new IllegalStateException("Git invocation unavailable");
                            }
                            authorityCheck.check(authority);
                        },
                        privatePasswordHandoff);
            } catch (final RuntimeException unavailable) {
                throw new IllegalStateException("Git invocation unavailable");
            }
        }

        public String username() {
            return id;
        }

        public URI repository(final String alias) {
            if (!aliases.containsKey(alias)) {
                throw new IllegalArgumentException("Unknown Git alias");
            }
            return URI.create(origin + "/git/" + id + "/" + alias + ".git");
        }

        private void check() {
            try {
                credentials.check();
            } catch (final RuntimeException denied) {
                close();
                throw new IllegalStateException("Git invocation unavailable");
            }
        }

        private boolean enter() {
            registration.lock();
            try {
                if (revoked.get()) {
                    return false;
                }
                handlers.incrementAndGet();
                return true;
            } finally {
                registration.unlock();
            }
        }

        /**
         * Positive proof of permanent capability revocation and completed scope cleanup, independent
         * of listener lifetime. Includes admitted handlers through final exchange cleanup and late
         * response callbacks/bodies. Any scope cleanup failure permanently withholds proof.
         */
        public boolean resourcesDrained() {
            return revoked.get()
                    && registrationCompleted
                    && closeCompleted
                    && handlers.get() == 0
                    && responses.get() == 0
                    && cleanups.get() == 0
                    && !cleanupFailed.get();
        }

        private void failedCleanup() {
            cleanupFailed.set(true);
            EmbeddedGitProxy.this.cleanupFailed.set(true);
        }

        private void cleanup(final Runnable action) {
            try {
                action.run();
            } catch (final RuntimeException failure) {
                failedCleanup();
            }
        }

        /** Permanent revocation; best-effort cancellation cannot undo upstream side effects. */
        @Override
        public void close() {
            registration.lock();
            try {
                if (!revoked.compareAndSet(false, true)) {
                    return;
                }
            } finally {
                registration.unlock();
            }
            try {
                cleanup(() -> credentials.close());
                cleanup(() -> scopes.remove(id, this));
                final var scheduled = expiry;
                if (scheduled != null) {
                    cleanup(() -> scheduled.cancel(false));
                }
                active.forEach(Active::close);
            } finally {
                closeCompleted = true;
            }
        }
    }

    private void handle(final HttpExchange exchange) throws IOException {
        // Executor termination is required for proof: a submitted task can enter after close starts.
        handlers.incrementAndGet();
        boolean acquired = false;
        Active active = null;
        Scope scope = null;
        boolean admitted = false;
        try {
            try {
                if (closed.get()) {
                    reject(exchange, 401);
                    return;
                }
                validateHeaders(exchange);
                final var uri = exchange.getRequestURI();
                final var route = ROUTE.matcher(uri.getRawPath());
                if (uri.isAbsolute() || uri.getRawFragment() != null || !route.matches()) {
                    reject(exchange, 400);
                    return;
                }
                scope = scopes.get(route.group(1));
                admitted = scope != null && scope.enter();
                if (!admitted
                        || !scope.credentials.authenticate(
                                exchange.getRequestHeaders().getFirst("Authorization"))) {
                    if (admitted && !clock.instant().isBefore(scope.expiresAt)) {
                        scope.close();
                    }
                    reject(exchange, 401);
                    return;
                }
                scope.check();
                final var alias = route.group(2);
                final var grant = scope.aliases.get(alias);
                if (grant == null) {
                    reject(exchange, 404);
                    return;
                }
                final var discovery = "info/refs".equals(route.group(3));
                final String service;
                if (discovery
                        && "GET".equals(exchange.getRequestMethod())
                        && ("service=git-upload-pack".equals(uri.getRawQuery())
                                || "service=git-receive-pack".equals(uri.getRawQuery()))) {
                    service = uri.getRawQuery().substring("service=".length());
                } else if (!discovery && "POST".equals(exchange.getRequestMethod()) && uri.getRawQuery() == null) {
                    service = route.group(3);
                } else {
                    reject(exchange, 400);
                    return;
                }
                if ("git-receive-pack".equals(service) && (!grant.write() || scope.receiveHandler == null)) {
                    reject(exchange, 403);
                    return;
                }
                final var headers = exchange.getRequestHeaders();
                final var length = headers.getFirst("Content-Length");
                if (length != null
                        && (!LENGTH.matcher(length).matches() || Long.parseLong(length) > limits.requestBytes())) {
                    reject(exchange, 413);
                    return;
                }
                if ((discovery
                                && ((length != null && !"0".equals(length))
                                        || headers.containsKey("Transfer-Encoding")
                                        || headers.containsKey("Content-Type")))
                        || (!discovery
                                && !("application/x-" + service + "-request")
                                        .equals(headers.getFirst("Content-Type")))) {
                    reject(exchange, 400);
                    return;
                }
                acquired = permits.tryAcquire();
                if (!acquired) {
                    reject(exchange, 429);
                    return;
                }
                active = new Active(exchange, scope);
                scope.active.add(active);
                scope.check();
                active.deadline = timer.schedule(active::close, limits.timeout().toMillis(), TimeUnit.MILLISECONDS);
                if ("git-receive-pack".equals(service)) {
                    mediate(exchange, scope, active, alias, grant, discovery);
                    return;
                }
                final var target = URI.create(grant.upstream().toASCIIString() + "/" + route.group(3)
                        + (discovery ? "?service=" + service : ""));
                final var request = HttpRequest.newBuilder(target)
                        .timeout(limits.timeout())
                        .header("Accept", "application/x-" + service + (discovery ? "-advertisement" : "-result"))
                        .header("Accept-Encoding", "identity");
                final var protocol = headers.getFirst("Git-Protocol");
                if (protocol != null) {
                    request.header("Git-Protocol", protocol);
                }
                final var authorization =
                        scope.upstreamCredentials.authorization(scope.authority, alias, grant.upstream());
                if (authorization != null) {
                    if (authorization.isBlank()
                            || authorization.length() > 8192
                            || authorization.chars().anyMatch(c -> c < 32 || c > 126)) {
                        throw new IllegalStateException("Invalid upstream authentication");
                    }
                    request.header("Authorization", authorization);
                }
                final var invocation = scope;
                if (discovery) {
                    request.GET();
                } else {
                    request.header("Content-Type", "application/x-" + service + "-request");
                    final var body = new BoundedInput(exchange.getRequestBody(), limits.requestBytes(), invocation);
                    final var supplied = new AtomicBoolean();
                    request.POST(HttpRequest.BodyPublishers.ofInputStream(() -> {
                        if (!supplied.compareAndSet(false, true)) {
                            throw new IllegalStateException("Git body replay rejected");
                        }
                        return body;
                    }));
                }
                scope.check(); // after controller credential lookup, immediately before network dispatch
                active.future = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream());
                final var receiving = active;
                responses.incrementAndGet();
                invocation.responses.incrementAndGet();
                final var received = active.future.whenComplete((response, failure) -> {
                    try {
                        if (response != null) {
                            receiving.ownResponse(response.body());
                        }
                    } finally {
                        responses.decrementAndGet();
                        invocation.responses.decrementAndGet();
                    }
                });
                if (active.stopped.get()) {
                    active.future.cancel(true);
                }
                final var response = received.get();
                if (active.stopped.get()) {
                    active.response.close();
                    return;
                }
                scope.check();
                final var type = "application/x-" + service + (discovery ? "-advertisement" : "-result");
                if (response.statusCode() != 200
                        || !type.equals(
                                response.headers().firstValue("Content-Type").orElse(""))
                        || !"identity"
                                .equals(response.headers()
                                        .firstValue("Content-Encoding")
                                        .orElse("identity"))) {
                    reject(exchange, 502); // no redirect, challenge, cookies, diagnostic body or upstream headers
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", type);
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, 0);
                try (final var body = new BoundedInput(active.response, limits.responseBytes(), scope)) {
                    final var buffer = new byte[8192];
                    int read;
                    while ((read = body.read(buffer)) != -1) {
                        scope.check();
                        exchange.getResponseBody().write(buffer, 0, read);
                        exchange.getResponseBody().flush();
                    }
                }
            } catch (final Exception failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                // Never render/log exception messages: providers and HTTP exceptions can contain secrets.
                if (exchange.getResponseCode() == -1) {
                    reject(exchange, failure instanceof IllegalArgumentException ? 400 : 502);
                }
            } finally {
                if (active != null) {
                    active.mediatorThread = null;
                    active.close();
                }
                if (acquired) {
                    permits.release();
                }
            }
        } finally {
            try {
                if (admitted) {
                    scope.cleanup(exchange::close);
                } else {
                    cleanup(exchange::close);
                }
            } finally {
                if (admitted) {
                    scope.registration.lock();
                    try {
                        if (active != null) {
                            active.retired = true;
                            scope.active.remove(active);
                        }
                        scope.handlers.decrementAndGet();
                    } finally {
                        scope.registration.unlock();
                    }
                }
                handlers.decrementAndGet();
            }
        }
    }

    private void mediate(
            final HttpExchange exchange,
            final Scope scope,
            final Active active,
            final String alias,
            final Grant grant,
            final boolean discovery)
            throws Exception {
        active.mediatorThread = Thread.currentThread();
        final Runnable checkLive = () -> active.checkLive(scope);
        checkLive.run();
        final byte[] request;
        try (final var body = new BoundedInput(
                exchange.getRequestBody(), Math.min(limits.requestBytes(), Integer.MAX_VALUE - 8L), scope)) {
            request = discovery ? new byte[0] : body.readAllBytes();
        }
        checkLive.run();
        final var result =
                scope.receiveHandler.handle(scope.authority, alias, grant.upstream(), discovery, request, checkLive);
        checkLive.run();
        if (result == null || result.length > limits.responseBytes()) {
            throw new IllegalStateException("Invalid mediated Git response");
        }
        final var content = result.clone();
        exchange.getResponseHeaders()
                .set("Content-Type", "application/x-git-receive-pack-" + (discovery ? "advertisement" : "result"));
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        checkLive.run();
        exchange.sendResponseHeaders(200, content.length == 0 ? -1 : content.length);
        for (int offset = 0; offset < content.length; offset += Math.min(8192, content.length - offset)) {
            checkLive.run();
            exchange.getResponseBody().write(content, offset, Math.min(8192, content.length - offset));
        }
    }

    private void validateHeaders(final HttpExchange exchange) {
        int size = 0;
        for (final var header : exchange.getRequestHeaders().entrySet()) {
            if (!HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))
                    || header.getValue().size() != 1) {
                throw new IllegalArgumentException("Unsupported Git header");
            }
            size += header.getKey().length() + header.getValue().getFirst().length();
            if (size > 16384) {
                throw new IllegalArgumentException("Git headers too large");
            }
        }
        final var headers = exchange.getRequestHeaders();
        final var protocol = headers.getFirst("Git-Protocol");
        final var connection = headers.getFirst("Connection");
        final var expect = headers.getFirst("Expect");
        if (!host.equals(headers.getFirst("Host"))
                || (protocol != null && !"version=2".equals(protocol))
                || (expect != null && !"100-continue".equalsIgnoreCase(expect))
                || (connection != null
                        && !"keep-alive".equalsIgnoreCase(connection)
                        && !"close".equalsIgnoreCase(connection))
                || (headers.containsKey("Transfer-Encoding")
                        && (!"chunked".equalsIgnoreCase(headers.getFirst("Transfer-Encoding"))
                                || headers.containsKey("Content-Length")))) {
            throw new IllegalArgumentException("Unsupported Git headers");
        }
    }

    private static void reject(final HttpExchange exchange, final int status) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (status == 401) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"git-invocation\"");
        }
        exchange.sendResponseHeaders(status, -1);
    }

    private static final class BoundedInput extends FilterInputStream {
        private long remaining;
        private final Scope scope;

        private BoundedInput(final InputStream input, final long limit, final Scope scope) {
            super(input);
            remaining = limit;
            this.scope = scope;
        }

        @Override
        public int read() throws IOException {
            final var one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            scope.check();
            if (length == 0) {
                return 0;
            }
            final var count = in.read(bytes, offset, (int) Math.min(length, Math.min(8191, remaining) + 1));
            scope.check();
            if (count > remaining) {
                throw new IOException("Git stream limit exceeded");
            }
            if (count > 0) {
                remaining -= count;
            }
            return count;
        }
    }

    private final class Active implements AutoCloseable {
        private final HttpExchange exchange;
        private final Scope scope;
        private boolean retired;
        private final AtomicBoolean stopped = new AtomicBoolean();
        private volatile CompletableFuture<HttpResponse<InputStream>> future;
        private volatile InputStream response;
        private volatile ScheduledFuture<?> deadline;
        private volatile Thread mediatorThread;

        private Active(final HttpExchange exchange, final Scope scope) {
            this.exchange = exchange;
            this.scope = scope;
        }

        private void checkLive(final Scope scope) {
            if (stopped.get() || Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Git exchange unavailable");
            }
            scope.check();
            if (stopped.get() || Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Git exchange unavailable");
            }
        }

        private void ownResponse(final InputStream body) {
            response = new FilterInputStream(body) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } catch (final IOException | RuntimeException failure) {
                        scope.failedCleanup();
                        throw failure;
                    }
                }
            };
            if (stopped.get()) {
                // A callback can arrive after handler retirement; its response counter owns cleanup.
                closeResponse();
            }
        }

        @Override
        public void close() {
            scope.registration.lock();
            try {
                if (retired) {
                    return;
                }
                scope.cleanups.incrementAndGet();
            } finally {
                scope.registration.unlock();
            }
            try {
                closeOwned();
            } finally {
                scope.cleanups.decrementAndGet();
            }
        }

        private void closeOwned() {
            stopped.set(true);
            final var mediator = mediatorThread;
            if (mediator != null && mediator != Thread.currentThread()) {
                scope.cleanup(mediator::interrupt);
            }
            final var scheduled = deadline;
            if (scheduled != null) {
                scope.cleanup(() -> scheduled.cancel(false));
            }
            final var pending = future;
            if (pending != null) {
                scope.cleanup(() -> pending.cancel(true));
            }
            closeResponse();
            scope.cleanup(exchange::close);
        }

        private void closeResponse() {
            final var stream = response;
            if (stream != null) {
                try {
                    stream.close();
                } catch (final IOException | RuntimeException ignored) {
                    scope.failedCleanup();
                    // No diagnostics from untrusted upstreams.
                }
            }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                scopes.values().forEach(scope -> cleanup(scope::close));
                cleanup(() -> {
                    server.stop(0);
                    serverStopped = true;
                });
                cleanup(timer::shutdownNow);
                cleanup(client::shutdownNow);
                cleanup(executor::shutdownNow);
            } finally {
                closeCompleted = true;
            }
        }
    }

    /**
     * Positive, model/network-free observation of owned resource termination, not a close request.
     * Cancellation does not retire handler bodies. Executor termination closes the registration gap
     * for tasks which have not entered handle yet. Any cleanup failure permanently withholds proof.
     */
    public boolean resourcesDrained() {
        return closed.get()
                && closeCompleted
                && serverStopped
                && executor.isTerminated()
                && timer.isTerminated()
                && client.isTerminated()
                && handlers.get() == 0
                && responses.get() == 0
                && !cleanupFailed.get();
    }

    private void cleanup(final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException failure) {
            // Never retain, render or log exception messages from owned sockets or upstreams.
            cleanupFailed.set(true);
        }
    }
}
