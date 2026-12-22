/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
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
package io.yupiik.ia.agent.core.wiring;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.httpclient.core.DelegatingHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.httpclient.core.listener.RequestListener;
import io.yupiik.fusion.httpclient.core.listener.impl.CurlLoggerListener;
import io.yupiik.fusion.httpclient.core.listener.impl.SetUserAgent;
import io.yupiik.fusion.httpclient.core.request.UnlockedHttpRequest;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.NativeProviderConfiguration;
import io.yupiik.ia.agent.core.llm.UnixProviderHttpClient;
import io.yupiik.ia.agent.core.mcp.SessionMcpHttpClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

@DefaultScoped
public class HttpClientProducer {
    public SessionCapableClient httpClient(
            final CodingAgentConfiguration configuration,
            final NativeProviderConfiguration nativeProviderConfiguration) {
        return httpClient(configuration, nativeProviderConfiguration, ForkJoinPool.commonPool());
    }

    @Bean
    @ApplicationScoped
    public SessionCapableClient httpClient(
            final CodingAgentConfiguration configuration,
            final NativeProviderConfiguration nativeProviderConfiguration,
            final ExecutorService executor) {
        final var cfg = configuration.httpClient();
        if (cfg.disableTlsCheck()
                && System.getProperty("jdk.internal.httpclient.disableHostnameVerification") == null) {
            System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");
        }
        final var builder = HttpClient.newBuilder()
                .version(version(cfg.version()))
                .connectTimeout(Duration.ofSeconds(cfg.connectTimeoutSeconds() <= 0 ? 30 : cfg.connectTimeoutSeconds()))
                .followRedirects(HttpClient.Redirect.NORMAL);
        if (cfg.enableCookies()) {
            builder.cookieHandler(new CookieManager());
        }
        final var proxy = cfg.proxy();
        if (proxy != null && proxy.host() != null && !proxy.host().isBlank()) {
            final var noProxyHosts = proxy.noProxyHosts() == null ? List.<String>of() : proxy.noProxyHosts();
            final var address = InetSocketAddress.createUnresolved(proxy.host(), proxy.port());
            builder.proxy(proxySelector(address, noProxyHosts));
            if (proxy.user() != null && !proxy.user().isBlank()) {
                builder.authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        if (getRequestorType() == RequestorType.PROXY) {
                            return new PasswordAuthentication(
                                    proxy.user(), (proxy.password() == null ? "" : proxy.password()).toCharArray());
                        }
                        return null;
                    }
                });
            }
        }
        if (cfg.disableTlsCheck()) {
            builder.sslContext(trustAllSslContext());
            builder.sslParameters(new SSLParameters() {
                {
                    setEndpointIdentificationAlgorithm(null);
                }
            });
        } else if (hasCertificates(cfg.certificates())) {
            builder.sslContext(certificateSslContext(cfg.certificates()));
        }
        final var listeners = new ArrayList<RequestListener<?>>();
        if (cfg.headers() != null && !cfg.headers().isEmpty()) {
            listeners.add(new SetHeader(cfg.headers(), true));
        }
        listeners.add(
                new SetUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
                        + " Chrome/124.0.0.0 Safari/537.36"));
        if (cfg.debug()) {
            listeners.add(new CurlLoggerListener(
                    new CurlLoggerListener.Configuration(Logger.getLogger("yca.http")).setLogPayload(true)));
        }
        final var base = new ExecutorBackedHttpClient(builder, executor);
        try {
            final var transport = new OpenCodeHttpClient(
                    UnixProviderHttpClient.fromConfiguration(base, nativeProviderConfiguration),
                    hasCertificates(cfg.certificates()) ? certificateKeyStore(cfg.certificates()) : null);
            final var sessionListeners = new ArrayList<RequestListener<?>>();
            if (cfg.headers() != null && !cfg.headers().isEmpty()) {
                sessionListeners.add(new SetHeader(cfg.headers(), false));
            }
            sessionListeners.add(
                    new SetUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
                            + " Chrome/124.0.0.0 Safari/537.36"));
            return new SessionCapableClient(transport, base, listeners, sessionListeners, cfg.debug());
        } catch (final RuntimeException | Error e) {
            base.close(); // A failed provider/configuration wrapper must not orphan its transport.
            throw e;
        }
    }

    /** A direct HTTPS transport factory. Only the shared client is owned by this factory. */
    public static final class RestrictedHttps implements AutoCloseable {
        private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
        private final SSLContext tls;
        private final String trustId;
        private final boolean debug;
        private final Duration sharedConnectTimeout;
        private final ReentrantLock lock = new ReentrantLock();
        private HttpClient shared;
        private boolean closed;

        public RestrictedHttps(final HttpClientConfiguration config) {
            this(config, DEFAULT_CONNECT_TIMEOUT);
        }

        /** Sets the shared client's connection timeout; isolated clients use their own timeout. */
        public RestrictedHttps(final HttpClientConfiguration config, final Duration sharedConnectTimeout) {
            this(configuredTrust(config), config != null && config.debug(), sharedConnectTimeout);
        }

        private RestrictedHttps(final Trust trust, final boolean debug, final Duration sharedConnectTimeout) {
            this.debug = debug;
            this.sharedConnectTimeout = Objects.requireNonNull(sharedConnectTimeout, "sharedConnectTimeout");
            if (sharedConnectTimeout.isZero() || sharedConnectTimeout.isNegative()) {
                throw new IllegalArgumentException("Shared HTTPS connection timeout must be positive");
            }
            try {
                tls = SSLContext.getInstance("TLS");
                tls.init(
                        new KeyManager[0], trust.manager() == null ? null : new TrustManager[] {trust.manager()}, null);
                trustId = trust.id();
            } catch (final GeneralSecurityException e) {
                throw new IllegalStateException("Cannot initialize restricted HTTPS trust", e);
            }
        }

        /**
         * For existing trusted X.509 managers whose accepted issuers describe their trust anchors
         * and which honor JSSE HTTPS endpoint identification. Null uses JVM trust.
         */
        public static RestrictedHttps forTrustManagers(final TrustManager[] managers) {
            final var trust = managers == null
                    ? new Trust(null, TrustMode.JVM)
                    : new Trust(x509Manager(managers), TrustMode.MANAGERS);
            return new RestrictedHttps(trust, false, DEFAULT_CONNECT_TIMEOUT);
        }

        /** An empty ID for JVM defaults; otherwise a fingerprint of the trust mode and anchors. */
        public String trustId() {
            return trustId;
        }

        public HttpClient shared() {
            lock.lock();
            try {
                checkOpen();
                if (shared == null) {
                    shared = new RestrictedClient(builder(sharedConnectTimeout).build(), debug);
                }
                return shared;
            } finally {
                lock.unlock();
            }
        }

        /** Creates a caller-owned HTTP/1.1 client with an independent connection pool and lifecycle. */
        public HttpClient isolated(final Duration timeout) {
            lock.lock();
            try {
                checkOpen();
                return new RestrictedClient(
                        builder(timeout).version(HttpClient.Version.HTTP_1_1).build(), debug);
            } finally {
                lock.unlock();
            }
        }

        private HttpClient.Builder builder(final Duration timeout) {
            final var parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            return HttpClient.newBuilder()
                    .sslContext(tls)
                    .sslParameters(parameters)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(timeout);
        }

        private void checkOpen() {
            if (closed) {
                throw new IllegalStateException("Restricted HTTPS transport is closed");
            }
        }

        @Override
        public void close() {
            final HttpClient owned;
            lock.lock();
            try {
                closed = true;
                owned = shared;
                shared = null;
            } finally {
                lock.unlock();
            }
            if (owned != null) {
                owned.close();
            }
        }

        private static Trust configuredTrust(final HttpClientConfiguration config) {
            final var certificates = config == null ? null : config.certificates();
            if (certificates == null || (certificates.importGlobalCertificate() && !hasCertificates(certificates))) {
                return new Trust(null, TrustMode.JVM);
            }
            try {
                final var managers = certificateTrustManagers(certificateKeyStore(certificates, true));
                return new Trust(
                        x509Manager(managers),
                        certificates.importGlobalCertificate() ? TrustMode.GLOBAL_AND_CUSTOM : TrustMode.CUSTOM_ONLY);
            } catch (final GeneralSecurityException e) {
                throw new IllegalStateException("Cannot initialize restricted HTTPS trust", e);
            }
        }

        private static X509TrustManager x509Manager(final TrustManager[] managers) {
            return Arrays.stream(managers)
                    .filter(X509TrustManager.class::isInstance)
                    .map(X509TrustManager.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("An X.509 trust manager is required"));
        }

        private enum TrustMode {
            JVM,
            CUSTOM_ONLY,
            GLOBAL_AND_CUSTOM,
            MANAGERS
        }

        private record Trust(X509TrustManager manager, TrustMode mode) {
            private String id() throws GeneralSecurityException {
                if (manager == null) {
                    return "";
                }
                final var sha256 = MessageDigest.getInstance("SHA-256");
                final var hex = HexFormat.of();
                final var anchors = new TreeSet<String>();
                for (final var certificate : manager.getAcceptedIssuers()) {
                    anchors.add(hex.formatHex(sha256.digest(certificate.getEncoded())));
                }
                sha256.update(mode.name().getBytes(StandardCharsets.US_ASCII));
                sha256.update((byte) 0);
                anchors.forEach(anchor -> sha256.update(hex.parseHex(anchor)));
                return hex.formatHex(sha256.digest());
            }
        }

        private static final class RestrictedClient extends DelegatingHttpClient {
            private static final Logger HTTP_LOGGER = Logger.getLogger("yca.http");
            private final boolean debug;

            private RestrictedClient(final HttpClient delegate, final boolean debug) {
                super(delegate);
                this.debug = debug;
            }

            @Override
            public <T> HttpResponse<T> send(final HttpRequest request, final HttpResponse.BodyHandler<T> handler)
                    throws IOException, InterruptedException {
                requireHttps(request);
                final HttpResponse<T> response;
                try {
                    response = delegate.send(request, handler);
                } catch (final IOException | InterruptedException | RuntimeException e) {
                    log(null);
                    throw e;
                }
                log(response);
                return response;
            }

            @Override
            public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                    final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
                return sendAsync(request, handler, null);
            }

            @Override
            public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                    final HttpRequest request,
                    final HttpResponse.BodyHandler<T> handler,
                    final HttpResponse.PushPromiseHandler<T> pushHandler) {
                requireHttps(request);
                final var future = delegate.sendAsync(request, handler, pushHandler);
                if (debug) {
                    future.whenComplete((response, error) -> log(response));
                }
                // Return the JDK future so cancellation still reaches the exchange.
                return future;
            }

            private static void requireHttps(final HttpRequest request) {
                if (!"https".equalsIgnoreCase(request.uri().getScheme())) {
                    throw new IllegalArgumentException("Restricted transport requires HTTPS");
                }
            }

            private void log(final HttpResponse<?> response) {
                if (debug) {
                    HTTP_LOGGER.info(() -> response == null
                            ? "Restricted HTTPS exchange failed"
                            : "Restricted HTTPS status " + response.statusCode());
                }
            }

            @Override
            public WebSocket.Builder newWebSocketBuilder() {
                throw new UnsupportedOperationException("Restricted transport does not support WebSockets");
            }

            @Override
            public void shutdown() {
                delegate.shutdown();
            }

            @Override
            public void shutdownNow() {
                delegate.shutdownNow();
            }

            @Override
            public boolean awaitTermination(final Duration timeout) throws InterruptedException {
                return delegate.awaitTermination(timeout);
            }

            @Override
            public boolean isTerminated() {
                return delegate.isTerminated();
            }

            @Override
            public void close() {
                delegate.close();
            }
        }
    }

    private static ExtendedHttpClient providerVaultClient(
            final HttpClient transport,
            final List<RequestListener<?>> defaults,
            final boolean debug,
            final Set<String> secretHeaderNames) {
        final var listeners = new ArrayList<>(defaults);
        if (debug) {
            final var masked = new HashSet<>(CurlLoggerListener.Configuration.DEFAULT_SENSITIVE_HEADERS);
            masked.addAll(secretHeaderNames);
            listeners.add(new CurlLoggerListener(new CurlLoggerListener.Configuration(Logger.getLogger("yca.http"))
                    .setSensitiveHeaders(masked)
                    // The server can echo credentials in response bodies, headers or errors.
                    .setLogPayload(true, false)));
        }
        return new ExtendedHttpClient(new ExtendedHttpClientConfiguration()
                .setDelegate(new SameOriginRedirectHttpClient(transport))
                .setRequestListeners(listeners));
    }

    public static final class SessionCapableClient extends ExtendedHttpClient {
        private final HttpClient transport;
        private final HttpClient base;
        private final List<RequestListener<?>> sessionListeners;
        private final boolean debug;
        private final ReentrantLock lock = new ReentrantLock();
        private HttpClient sessionTransport;
        private boolean closed;

        private SessionCapableClient(
                final HttpClient transport,
                final HttpClient base,
                final List<RequestListener<?>> listeners,
                final List<RequestListener<?>> sessionListeners,
                final boolean debug) {
            super(new ExtendedHttpClientConfiguration().setDelegate(transport).setRequestListeners(listeners));
            this.transport = transport;
            this.base = base;
            this.sessionListeners = List.copyOf(sessionListeners);
            this.debug = debug;
        }

        public ExtendedHttpClient openSession(final Set<String> secretHeaderNames) {
            return new SessionMcpHttpClient(noRedirectTransport(), sessionListeners, debug, secretHeaderNames);
        }

        public ExtendedHttpClient forProviderVault(
                final Set<String> secretHeaderNames, final HttpClient dedicatedTransport) {
            return providerVaultClient(
                    dedicatedTransport == null ? noRedirectTransport() : dedicatedTransport,
                    sessionListeners,
                    debug,
                    secretHeaderNames);
        }

        private HttpClient noRedirectTransport() {
            lock.lock();
            try {
                if (closed) {
                    throw new IllegalStateException("HTTP client is closed");
                }
                if (sessionTransport == null) {
                    if (base.followRedirects() == HttpClient.Redirect.NEVER) {
                        sessionTransport = base;
                    } else {
                        final var builder = HttpClient.newBuilder()
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .version(base.version())
                                .sslContext(base.sslContext())
                                .sslParameters(base.sslParameters());
                        base.connectTimeout().ifPresent(builder::connectTimeout);
                        base.proxy().ifPresent(builder::proxy);
                        base.authenticator().ifPresent(builder::authenticator);
                        base.cookieHandler().ifPresent(builder::cookieHandler);
                        base.executor().ifPresent(builder::executor);
                        sessionTransport = builder.build();
                    }
                }
                return sessionTransport;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            final HttpClient ownedSession;
            lock.lock();
            try {
                if (closed) {
                    return;
                }
                closed = true;
                ownedSession = sessionTransport != base ? sessionTransport : null;
                sessionTransport = null;
            } finally {
                lock.unlock();
            }
            // Never hold the publication lock across listener callbacks or transport shutdown.
            try {
                super.close();
            } finally {
                try {
                    if (ownedSession != null) {
                        // Session SSE bodies can remain open indefinitely; graceful close alone
                        // would wait for the remote server rather than release owned resources.
                        ownedSession.shutdownNow();
                        ownedSession.close();
                    }
                } finally {
                    transport.close();
                }
            }
        }
    }

    private static HttpClient.Version version(final String value) {
        if (value != null
                && value.trim()
                        .toUpperCase(Locale.ROOT)
                        .replace('-', '_')
                        .replace('/', '_')
                        .contains("HTTP_2")) {
            return HttpClient.Version.HTTP_2;
        }
        return HttpClient.Version.HTTP_1_1;
    }

    private static boolean hasCertificates(final HttpClientCertificateConfiguration certificates) {
        return certificates != null
                && certificates.custom() != null
                && !certificates.custom().isEmpty();
    }

    /**
     * A proxy selector honoring the configured no-proxy hosts. With an empty list it behaves
     * exactly like {@link ProxySelector#of(InetSocketAddress)} (the historical behavior):
     * every URI resolves to the single configured proxy, and {@link Proxy#NO_PROXY} otherwise
     * (blank-host URI which carries no proxy concept).
     */
    private static ProxySelector proxySelector(final InetSocketAddress proxy, final List<String> noProxyHosts) {
        if (noProxyHosts.isEmpty()) {
            return ProxySelector.of(proxy);
        }
        final var noProxyMatchers = noProxyMatchers(noProxyHosts);
        return new ProxySelector() {
            @Override
            public List<Proxy> select(final URI uri) {
                final var host = uri.getHost();
                if (host == null || matchesNoProxyMatchers(host, noProxyMatchers)) {
                    return List.of(Proxy.NO_PROXY);
                }
                return List.of(new Proxy(Proxy.Type.HTTP, proxy));
            }

            @Override
            public void connectFailed(final URI uri, final SocketAddress sa, final IOException ioe) {
                // nothing to do, matching ProxySelector.of
            }
        };
    }

    /**
     * Case-insensitive no-proxy matching. An entry is one of: {@code *} (everything),
     * {@code .domain} (the domain itself and any sub-domain), {@code *.domain} (any
     * sub-domain, not the domain itself), or an exact host. A single {@code *} can appear
     * anywhere in a pattern ({@code *corp*}); blank entries are ignored.
     */
    static boolean matchesNoProxy(final String host, final List<String> entries) {
        return matchesNoProxyMatchers(host, noProxyMatchers(entries));
    }

    private static boolean matchesNoProxyMatchers(final String host, final List<Predicate<String>> matchers) {
        final var h = host.toLowerCase(Locale.ROOT);
        return matchers.stream().anyMatch(matcher -> matcher.test(h));
    }

    private static List<Predicate<String>> noProxyMatchers(final List<String> entries) {
        final var matchers = new ArrayList<Predicate<String>>();
        for (final var raw : entries) {
            final var entry = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
            if (entry.isEmpty()) {
                continue;
            }
            if ("*".equals(entry)) {
                matchers.add(host -> true);
                continue;
            }
            final var dotSuffix = entry.startsWith(".");
            final var core = dotSuffix ? entry.substring(1) : entry;
            final var glob = entry.indexOf('*') < 0 ? null : noProxyGlob(entry);
            matchers.add(host -> host.equals(core)
                    || (dotSuffix && host.endsWith("." + core))
                    || (glob != null && glob.matcher(host).matches()));
        }
        return List.copyOf(matchers);
    }

    private static Pattern noProxyGlob(final String pattern) {
        final var regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            final var c = pattern.charAt(i);
            regex.append(c == '*' ? ".*" : Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.toString());
    }

    /** Builds an SSL context trusting the JVM global trust store (optional) plus the configured PEMs. */
    private static SSLContext certificateSslContext(final HttpClientCertificateConfiguration certificates) {
        try {
            final var ctx = SSLContext.getInstance("TLS");
            ctx.init(null, certificateTrustManagers(certificateKeyStore(certificates)), new SecureRandom());
            return ctx;
        } catch (final Exception e) {
            throw new IllegalStateException("Cannot build custom-certificates SSL context", e);
        }
    }

    private static TrustManager[] certificateTrustManagers(final KeyStore keyStore) throws GeneralSecurityException {
        final var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        return tmf.getTrustManagers();
    }

    private static KeyStore certificateKeyStore(final HttpClientCertificateConfiguration certificates) {
        return certificateKeyStore(certificates, false);
    }

    private static KeyStore certificateKeyStore(
            final HttpClientCertificateConfiguration certificates, final boolean strict) {
        try {
            final var keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            if (certificates.importGlobalCertificate()) {
                importGlobalTrustStore(keyStore, strict);
            }
            final var factory = CertificateFactory.getInstance("X.509");
            final var custom = certificates.custom();
            if (custom != null) {
                for (int i = 0; i < custom.size(); i++) {
                    final var pem = custom.get(i).pem();
                    if (pem == null || pem.isBlank()) {
                        if (strict) {
                            throw new IllegalArgumentException("Empty PEM certificate");
                        }
                        continue;
                    }
                    final var body = pemBody(pem);
                    final var bytes = strict
                            ? Base64.getDecoder()
                                    .decode(PEM_WHITESPACE.matcher(body).replaceAll(""))
                            : Base64.getMimeDecoder().decode(body);
                    final var input = new ByteArrayInputStream(bytes);
                    final var certificate = (X509Certificate) factory.generateCertificate(input);
                    if (strict && input.available() != 0) {
                        throw new IllegalArgumentException("Unexpected data after PEM certificate");
                    }
                    keyStore.setCertificateEntry("custom-" + i, certificate);
                }
            }
            return keyStore;
        } catch (final Exception e) {
            throw new IllegalStateException("Cannot build custom-certificates SSL context", e);
        }
    }

    /**
     * Seeds {@code keyStore} with the JVM global trust store: {@code javax.net.ssl.trustStore}
     * when set and loadable, else the JDK cacerts (falling back from the default password to
     * an empty one). In non-strict mode failures to load the global store are ignored.
     */
    private static void importGlobalTrustStore(final KeyStore keyStore, final boolean strict) throws Exception {
        try {
            final var props = System.getProperties();
            final var configured = props.getProperty("javax.net.ssl.trustStore");
            final var path = configured == null || configured.isBlank()
                    ? Path.of(System.getProperty("java.home"), "lib", "security", "cacerts")
                    : Path.of(configured);
            if (!Files.isReadable(path)) {
                if (strict) {
                    throw new IOException("Cannot read the JVM global trust store");
                }
                return;
            }
            final var type = props.getProperty("javax.net.ssl.trustStoreType", KeyStore.getDefaultType());
            final var source = KeyStore.getInstance(type);
            final var password = props.getProperty("javax.net.ssl.trustStorePassword", "changeit");
            try (final var in = Files.newInputStream(path)) {
                try {
                    source.load(in, password.toCharArray());
                } catch (final IOException wrong) {
                    try (final var retry = Files.newInputStream(path)) {
                        source.load(retry, new char[0]);
                    }
                }
            }
            final var aliases = source.aliases();
            while (aliases.hasMoreElements()) {
                final var alias = aliases.nextElement();
                if (source.isCertificateEntry(alias)) {
                    keyStore.setCertificateEntry("global-" + alias, source.getCertificate(alias));
                }
            }
        } catch (final Exception e) {
            if (strict) {
                throw e;
            }
            LOGGER.warning("Cannot import the JVM global trust store: " + e.getMessage());
        }
    }

    private static String pemBody(final String pem) {
        final var matcher = PEM_BEGIN.matcher(pem);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Missing PEM begin certificate marker");
        }
        final var end = matcher.end();
        final var closing = pem.indexOf("-----END CERTIFICATE-----", end);
        if (closing < 0) {
            throw new IllegalArgumentException("Missing PEM end certificate marker");
        }
        return pem.substring(end, closing);
    }

    private static final Logger LOGGER = Logger.getLogger(HttpClientProducer.class.getName());
    private static final Pattern PEM_BEGIN = Pattern.compile("-----BEGIN CERTIFICATE-----\\s*", Pattern.DOTALL);
    private static final Pattern PEM_WHITESPACE = Pattern.compile("\\s+");

    private static SSLContext trustAllSslContext() {
        final var tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(final X509Certificate[] chain, final String authType) {}

            @Override
            public void checkServerTrusted(final X509Certificate[] chain, final String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            final var ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {tm}, new SecureRandom());
            return ctx;
        } catch (final Exception e) {
            throw new IllegalStateException("Cannot build trust-all SSL context", e);
        }
    }

    private record SetHeader(Map<String, String> headers, boolean overwrite) implements RequestListener<Void> {
        private SetHeader {
            final var normalized = new LinkedHashMap<String, String>();
            for (final var e : headers.entrySet()) {
                normalized.put(headerName(e.getKey()), e.getValue());
            }
            headers = Map.copyOf(normalized);
        }

        private static String headerName(final String key) {
            final var sb = new StringBuilder(key.length());
            boolean upper = true;
            for (final char c : key.toCharArray()) {
                if (c == '-' || c == '_') {
                    upper = true;
                    sb.append('-');
                } else if (upper) {
                    sb.append(Character.toUpperCase(c));
                    upper = false;
                } else {
                    sb.append(Character.toLowerCase(c));
                }
            }
            return sb.toString();
        }

        @Override
        public State<Void> before(final long count, final HttpRequest request) {
            final var map = request.headers().map();
            final var newMap = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
            newMap.putAll(map);
            headers.forEach((k, v) -> {
                if (overwrite) {
                    newMap.put(k, List.of(v));
                } else {
                    newMap.putIfAbsent(k, List.of(v));
                }
            });
            return new State<>(
                    new UnlockedHttpRequest(
                            request.bodyPublisher(),
                            request.method(),
                            request.timeout(),
                            request.expectContinue(),
                            request.uri(),
                            request.version(),
                            HttpHeaders.of(newMap, (k, v) -> true)),
                    null);
        }
    }
}
