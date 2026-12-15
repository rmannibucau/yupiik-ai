/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ai.mcp.client;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.mcp.protocol.MCPProtocol;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** OAuth for a trusted remote MCP resource. The caller owns consent UI and secure credential storage. */
public final class McpOAuth {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern BEARER_TOKEN = Pattern.compile("[a-zA-Z0-9._~+/-]+=*");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?:^|,)\\s*([\\w-]+)\\s++(?!=)");
    private static final Pattern HEADER_PART = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"|[^\"]+");
    private static final Pattern AUTH_PARAMETER =
            Pattern.compile("\\s*([\\w-]+)\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^,\\s]+))\\s*(?:,|$)");
    private static final Pattern QUOTED_ESCAPE = Pattern.compile("\\\\(.)");
    private final URI server;
    private final URI discoveryResource;
    private final List<URI> trustedOrigins;
    private final boolean allowLoopbackAuthorization;
    private final ScopeChallenge scopeChallenge;
    private final JsonMapper mapper;
    private final String clientId;
    private final String clientSecret;
    private final URI clientIssuer;
    private final URI clientMetadataDocument;
    private final List<String> scopes;
    private final Store store;
    private final Duration timeout;
    private final long responseLimit;
    private final HttpClient http;
    private String rejected;
    private Credentials rejectedRefresh;

    public McpOAuth(
            final URI server,
            final JsonMapper mapper,
            final String clientId,
            final List<String> scopes,
            final Store store,
            final Duration timeout,
            final long responseLimit) {
        this(server, mapper, clientId, scopes, store, timeout, responseLimit, new Configuration());
    }

    public McpOAuth(
            final URI server,
            final JsonMapper mapper,
            final String clientId,
            final List<String> scopes,
            final Store store,
            final Duration timeout,
            final long responseLimit,
            final Configuration configuration) {
        this.server = Objects.requireNonNull(server);
        this.mapper = Objects.requireNonNull(mapper);
        // Older configurations used a URL directly as the public client ID.
        final var legacyDocument = configuration.clientSecret == null
                && clientId != null
                && clientId.regionMatches(true, 0, "https://", 0, 8);
        this.clientId = legacyDocument || clientId == null || clientId.isBlank() ? null : clientId;
        this.clientMetadataDocument = configuration.clientMetadataDocument != null
                ? configuration.clientMetadataDocument
                : legacyDocument ? URI.create(clientId) : null;
        this.clientSecret = configuration.clientSecret;
        this.clientIssuer = configuration.clientIssuer;
        this.scopes = scopes == null ? List.of() : List.copyOf(scopes);
        this.store = Objects.requireNonNull(store);
        this.timeout = Objects.requireNonNull(timeout);
        if (timeout.isNegative() || timeout.toMillis() == 0 || responseLimit <= 0) {
            throw new IllegalArgumentException("MCP OAuth HTTP limits must be positive");
        }
        this.responseLimit = responseLimit;
        this.discoveryResource = configuration.resource == null ? server : configuration.resource;
        this.trustedOrigins = configuration.trustedOrigins;
        this.allowLoopbackAuthorization = configuration.allowLoopbackAuthorization;
        this.scopeChallenge = configuration.scopeChallenge;
        try {
            endpoint(server);
            if ((clientSecret != null && (clientSecret.isBlank() || clientIssuer == null))
                    || (clientIssuer != null && (this.clientId == null || clientIssuer.getRawQuery() != null))) {
                throw new IllegalArgumentException(
                        "MCP OAuth client credentials require a registered ID and HTTPS issuer");
            }
            if (clientIssuer != null) {
                authorizationUri(clientIssuer.toString());
            }
            if (clientMetadataDocument != null) {
                validateDocumentId(clientMetadataDocument);
            }
            validateResource(endpoint(discoveryResource));
            for (final var trusted : trustedOrigins) {
                endpoint(trusted);
                if (!"https".equalsIgnoreCase(trusted.getScheme())
                        || !trusted.getRawPath().isEmpty()
                        || trusted.getRawQuery() != null) {
                    throw new IOException("Expected an HTTPS origin");
                }
            }
        } catch (final IOException e) {
            throw new IllegalArgumentException("OAuth requires an HTTPS MCP URL (or literal loopback HTTP)");
        }
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build();
    }

    public interface Store {
        Credentials load() throws IOException;

        void save(Credentials credentials) throws IOException;

        /** Recheck and rotate a credential. Shared stores should serialize this transaction. */
        default Credentials refresh(final Credentials expected, final Refresh exchange)
                throws IOException, InterruptedException {
            final var current = load();
            if (!expected.equals(current)) {
                return current;
            }
            final var fresh = exchange.apply(current);
            save(fresh);
            return fresh;
        }
    }

    @FunctionalInterface
    public interface Refresh {
        Credentials apply(Credentials current) throws IOException, InterruptedException;
    }

    public static final class Configuration {
        private String clientSecret;
        private URI clientIssuer;
        private URI clientMetadataDocument;

        /** Bind a pre-registered public client ID to its issuer. */
        public Configuration setClientIssuer(final URI issuer) {
            clientIssuer = Objects.requireNonNull(issuer);
            return this;
        }

        /** Use an operator-published HTTPS document when no pre-registered client is configured. */
        public Configuration setClientMetadataDocument(final URI document) {
            clientMetadataDocument = Objects.requireNonNull(document);
            return this;
        }

        /** Use client_secret_basic with a pre-registered client at the pinned HTTPS issuer. */
        public Configuration setClientSecret(final String secret, final URI issuer) {
            clientSecret = Objects.requireNonNull(secret);
            clientIssuer = Objects.requireNonNull(issuer);
            return this;
        }

        private URI resource;
        private List<URI> trustedOrigins = List.of();
        private boolean allowLoopbackAuthorization;
        private ScopeChallenge scopeChallenge = new ScopeChallenge();

        public Configuration setScopeChallenge(final ScopeChallenge value) {
            scopeChallenge = Objects.requireNonNull(value);
            return this;
        }

        public Configuration setResource(final URI value) {
            resource = value;
            return this;
        }

        public Configuration setTrustedOrigins(final List<URI> value) {
            trustedOrigins = List.copyOf(value);
            return this;
        }

        /** Test-only opt-in for a local MCP server and local authorization server. */
        public Configuration setAllowLoopbackAuthorization(final boolean value) {
            allowLoopbackAuthorization = value;
            return this;
        }
    }

    /** Generate public client metadata for publication at exactly the given HTTPS URL. */
    public static Map<String, Object> clientMetadataDocument(
            final URI clientId, final String name, final List<URI> redirects) {
        validateDocumentId(clientId);
        if (name == null || name.isBlank() || redirects == null || redirects.isEmpty()) {
            throw new IllegalArgumentException("MCP client metadata requires a name and at least one callback URI");
        }
        try {
            for (final var redirect : redirects) {
                validateRedirect(redirect);
            }
        } catch (final IOException e) {
            throw new IllegalArgumentException("Invalid MCP OAuth callback URI");
        }
        return Map.of(
                "client_id", clientId.toString(),
                "client_name", name,
                "redirect_uris", redirects.stream().map(URI::toString).toList(),
                "grant_types", List.of("authorization_code", "refresh_token"),
                "response_types", List.of("code"),
                "token_endpoint_auth_method", "none");
    }

    private static void validateDocumentId(final URI id) {
        try {
            if (id == null
                    || !"https".equalsIgnoreCase(id.getScheme())
                    || endpoint(id).getRawPath().isEmpty()
                    || "/".equals(id.getRawPath())
                    || !id.toASCIIString().equals(id.toString())) {
                throw new IOException("Invalid client metadata URL");
            }
        } catch (final IOException e) {
            throw new IllegalArgumentException("MCP client metadata URL must be an HTTPS URL with a document path");
        }
    }

    /** Shares pending scope elevation between the transport and an explicit consent action. */
    public static final class ScopeChallenge {
        private final Map<String, Integer> attempts = new LinkedHashMap<>();
        private Pending pending;

        private record Pending(String operation, List<String> scopes) {}

        private synchronized Pending snapshot() {
            return pending;
        }

        private synchronized boolean offer(final String operation, final List<String> value) {
            if (value.isEmpty()
                    || value.size() > 64
                    || attempts.getOrDefault(operation, 0) >= 3
                    || (!attempts.containsKey(operation) && attempts.size() >= 64)) {
                return false;
            }
            pending = new Pending(operation, value);
            return true;
        }

        public synchronized void clear() {
            pending = null;
            attempts.clear();
        }

        private synchronized void accepted(final Pending value) {
            if (attempts.containsKey(value.operation()) || attempts.size() < 64) {
                attempts.merge(value.operation(), 1, Integer::sum);
            }
            if (pending == value) {
                pending = null;
            }
        }

        private synchronized void succeeded(final String operation) {
            attempts.remove(operation);
            if (pending != null && pending.operation().equals(operation)) {
                pending = null;
            }
        }
    }

    public record Credentials(
            String issuer,
            String resource,
            String tokenEndpoint,
            String clientId,
            String accessToken,
            String refreshToken,
            long expiresAt,
            List<String> requestedScopes,
            List<String> grantedScopes) {
        public Credentials {
            requestedScopes = requestedScopes == null ? List.of() : List.copyOf(requestedScopes);
            grantedScopes = grantedScopes == null ? requestedScopes : List.copyOf(grantedScopes);
        }

        public Credentials(
                final String issuer,
                final String resource,
                final String tokenEndpoint,
                final String clientId,
                final String accessToken,
                final String refreshToken,
                final long expiresAt,
                final List<String> requestedScopes) {
            this(
                    issuer,
                    resource,
                    tokenEndpoint,
                    clientId,
                    accessToken,
                    refreshToken,
                    expiresAt,
                    requestedScopes,
                    null);
        }

        public Credentials(
                final String issuer,
                final String resource,
                final String tokenEndpoint,
                final String clientId,
                final String accessToken,
                final String refreshToken,
                final long expiresAt) {
            this(issuer, resource, tokenEndpoint, clientId, accessToken, refreshToken, expiresAt, List.of());
        }

        @Override
        public String toString() {
            return "McpOAuth.Credentials[redacted]";
        }
    }

    @FunctionalInterface
    public interface Browser {
        /** Present the URI, validate returned state, and return the decoded callback fields. */
        Response authorize(URI authorization, String state) throws IOException, InterruptedException;
    }

    public record Response(String code, String issuer, boolean denied) {
        @Override
        public String toString() {
            return "McpOAuth.Response[redacted]";
        }
    }

    private static void validateRedirect(final URI redirect) throws IOException {
        if (!("http".equalsIgnoreCase(redirect.getScheme())
                && "localhost".equals(redirect.getHost())
                && redirect.getRawUserInfo() == null
                && redirect.getRawFragment() == null
                && redirect.getRawQuery() == null
                && redirect.getPort() > 0
                && redirect.getPort() <= 65535
                && redirect.normalize().equals(redirect))) {
            endpoint(redirect);
        }
    }

    public void login(final URI redirect, final Browser browser) throws IOException, InterruptedException {
        validateRedirect(redirect);
        final var challenge = challenge();
        final var metadata = resourceMetadata(challenge);
        final var resource = resource(metadata);
        final var issuers = strings(metadata.get("authorization_servers"));
        if (issuers.isEmpty()) {
            throw new IOException("MCP OAuth resource does not advertise an authorization server");
        }
        final var previous = store.load();
        // Migrate older public registrations only from a grant that already records its issuer.
        final var boundIssuer = clientIssuer != null
                ? clientIssuer.toString()
                : clientId != null && previous != null && clientId.equals(previous.clientId())
                        ? previous.issuer()
                        : null;
        if (clientId != null && boundIssuer == null) {
            throw new IOException("MCP OAuth pre-registered client requires its authorization server issuer");
        }
        if (boundIssuer != null && !issuers.contains(boundIssuer)) {
            throw new IOException("MCP OAuth resource does not advertise the configured issuer");
        }
        final var issuer = authorizationUri(boundIssuer == null ? issuers.getFirst() : boundIssuer);
        if (issuer.getRawQuery() != null) {
            throw new IOException("Invalid MCP OAuth issuer");
        }
        final var authorizationServer = authorizationMetadata(issuer);
        if (!issuer.toString().equals(authorizationServer.get("issuer"))
                || !strings(authorizationServer.get("code_challenge_methods_supported"))
                        .contains("S256")) {
            throw new IOException("MCP OAuth requires a matching issuer with PKCE S256 support");
        }
        final var authorizationEndpoint =
                issuerEndpoint(issuer, required(authorizationServer, "authorization_endpoint"));
        final var tokenEndpoint = issuerEndpoint(issuer, required(authorizationServer, "token_endpoint"));
        final var methods = strings(authorizationServer.get("token_endpoint_auth_methods_supported"));
        if (!methods.isEmpty() && !methods.contains(clientSecret == null ? "none" : "client_secret_basic")) {
            throw new IOException(
                    "MCP OAuth authorization server does not advertise the configured authentication method");
        }
        if (clientSecret != null && !sameOrigin(clientIssuer, tokenEndpoint)) {
            throw new IOException("MCP OAuth client secret requires a token endpoint on the pinned issuer origin");
        }
        final var challengedScope = parameter(challenge, "scope");
        final var initialScopes = challengedScope != null
                ? challengedScope
                : (!scopes.isEmpty()
                        ? String.join(" ", scopes)
                        : String.join(" ", strings(metadata.get("scopes_supported"))));
        final var upgrade = scopeChallenge.snapshot();
        final var requestedScopes = new LinkedHashSet<>(scopeTokens(initialScopes));
        if (upgrade != null) {
            if (previous != null
                    && issuer.toString().equals(previous.issuer())
                    && resource.toString().equals(previous.resource())) {
                requestedScopes.clear();
                requestedScopes.addAll(previous.requestedScopes());
                requestedScopes.addAll(upgrade.scopes());
            }
        }
        final var scope = String.join(" ", requestedScopes);
        final String id;
        if (clientId != null) {
            id = clientId;
        } else if (clientMetadataDocument != null
                && Boolean.TRUE.equals(authorizationServer.get("client_id_metadata_document_supported"))) {
            id = clientMetadataDocument.toString();
        } else {
            if (!(authorizationServer.get("registration_endpoint") instanceof String registrationUrl)
                    || registrationUrl.isBlank()) {
                throw new IOException("MCP OAuth has no usable registration method; configure a registered client ID"
                        + " or a client metadata document supported by the issuer");
            }
            final var registration = issuerEndpoint(issuer, registrationUrl);
            final var request = new LinkedHashMap<String, Object>(Map.of(
                    "client_name",
                    "YCA MCP client",
                    "application_type",
                    "http".equalsIgnoreCase(redirect.getScheme())
                                    || List.of("127.0.0.1", "[::1]", "localhost")
                                            .contains(redirect.getHost())
                            ? "native"
                            : "web",
                    "redirect_uris",
                    List.of(redirect.toString()),
                    "response_types",
                    List.of("code"),
                    "grant_types",
                    List.of("authorization_code", "refresh_token"),
                    "token_endpoint_auth_method",
                    "none"));
            if (!scope.isBlank()) {
                request.put("scope", scope);
            }
            final var registered =
                    json(post(registration, "application/json", mapper.toString(request)), "registration");
            if (registered.get("client_secret") != null
                    || (registered.get("token_endpoint_auth_method") != null
                            && !"none".equals(registered.get("token_endpoint_auth_method")))) {
                throw new IOException("MCP OAuth registration did not return a public client");
            }
            id = required(registered, "client_id");
        }
        final var state = random();
        final var verifier = random();
        final var parameters = new LinkedHashMap<>(Map.of(
                "response_type",
                "code",
                "client_id",
                id,
                "redirect_uri",
                redirect.toString(),
                "resource",
                resource.toString(),
                "state",
                state,
                "code_challenge_method",
                "S256",
                "code_challenge",
                challengeFor(verifier)));
        if (!scope.isBlank()) {
            parameters.put("scope", scope);
        }
        final var response = browser.authorize(
                URI.create(authorizationEndpoint
                        + (authorizationEndpoint.getRawQuery() == null ? "?" : "&")
                        + form(parameters)),
                state);
        final var supportsIssuer =
                Boolean.TRUE.equals(authorizationServer.get("authorization_response_iss_parameter_supported"));
        if (response == null
                || (response.issuer() == null
                        ? supportsIssuer
                        : !issuer.toString().equals(response.issuer()))) {
            throw new IOException("MCP OAuth authorization response issuer does not match the discovered issuer");
        }
        if (response.denied()) {
            throw new IOException("MCP OAuth authorization was denied");
        }
        final var code = response.code();
        if (code == null || code.isBlank()) {
            throw new IOException("MCP OAuth authorization did not return a code");
        }
        synchronized (this) {
            final var credentials = token(
                    new Credentials(
                            issuer.toString(),
                            resource.toString(),
                            tokenEndpoint.toString(),
                            id,
                            null,
                            null,
                            0,
                            List.copyOf(requestedScopes)),
                    Map.of(
                            "grant_type",
                            "authorization_code",
                            "code",
                            code,
                            "redirect_uri",
                            redirect.toString(),
                            "code_verifier",
                            verifier));
            store.save(credentials);
            rejected = null;
            rejectedRefresh = null;
            if (upgrade != null) {
                scopeChallenge.accepted(upgrade);
            }
        }
    }

    URI server() {
        return server;
    }

    synchronized String accessToken() throws IOException, InterruptedException {
        return accessToken(store.load(), true);
    }

    private String accessToken(final Credentials cached, final boolean canRefresh)
            throws IOException, InterruptedException {
        if (cached == null) {
            throw new IOException("MCP OAuth login required");
        }
        validateResource(endpoint(cached.resource()));
        if (clientId != null && !clientId.equals(cached.clientId())) {
            throw new IOException("MCP OAuth client configuration changed; sign in again");
        }
        if (clientIssuer != null && !clientIssuer.toString().equals(cached.issuer())) {
            throw new IOException("MCP OAuth issuer configuration changed; sign in again");
        }
        final var now = System.currentTimeMillis();
        if (Objects.equals(rejected, cached.accessToken())
                || cached.expiresAt() <= now
                || (cached.refreshToken() != null && cached.expiresAt() - now <= 30_000)) {
            if (cached.refreshToken() == null) {
                throw new IOException("MCP OAuth login required; no refresh token is available");
            }
            if (!canRefresh || cached.equals(rejectedRefresh)) {
                throw new IOException("MCP OAuth login required; refresh credentials are no longer usable");
            }
            final Credentials fresh;
            try {
                fresh = store.refresh(cached, current -> {
                    final var metadata = resourceMetadata(challenge());
                    if (!resource(metadata).toString().equals(current.resource())
                            || !strings(metadata.get("authorization_servers")).contains(current.issuer())) {
                        throw new IOException("MCP OAuth resource or issuer changed; sign in again");
                    }
                    return token(
                            current, Map.of("grant_type", "refresh_token", "refresh_token", current.refreshToken()));
                });
            } catch (final EndpointFailure failure) {
                if (!failure.invalidGrant) {
                    throw failure;
                }
                rejectedRefresh = cached;
                throw new IOException("MCP OAuth login required; the authorization server rejected the refresh token");
            }
            rejected = null;
            rejectedRefresh = null;
            if (fresh == null
                    || !Objects.equals(cached.issuer(), fresh.issuer())
                    || !Objects.equals(cached.resource(), fresh.resource())
                    || !Objects.equals(cached.clientId(), fresh.clientId())) {
                throw new IOException("MCP OAuth credentials changed; reconnect before refreshing");
            }
            if (fresh.expiresAt() <= now) {
                return accessToken(fresh, false);
            }
            return bearer(fresh.accessToken());
        }
        return bearer(cached.accessToken());
    }

    synchronized void rejected(final String token) {
        rejected = token;
    }

    boolean insufficientScope(final String operation, final List<String> headers) {
        return headers.stream()
                .flatMap(header -> bearerChallenges(header).stream())
                .filter(it -> "insufficient_scope".equals(parameter(it, "error")))
                .anyMatch(it -> scopeChallenge.offer(operation, scopeTokens(parameter(it, "scope"))));
    }

    void scopeSatisfied(final String operation) {
        scopeChallenge.succeeded(operation);
    }

    private static List<String> scopeTokens(final String value) {
        return value == null || value.isBlank()
                ? List.of()
                : List.of(value.strip().split(" +"));
    }

    private Credentials token(final Credentials credentials, final Map<String, String> grant)
            throws IOException, InterruptedException {
        final var endpoint = issuerEndpoint(authorizationUri(credentials.issuer()), credentials.tokenEndpoint());
        final var fields = new LinkedHashMap<>(grant);
        if (clientSecret == null) {
            fields.put("client_id", credentials.clientId());
        } else if (!clientIssuer.toString().equals(credentials.issuer())
                || !clientId.equals(credentials.clientId())
                || !sameOrigin(clientIssuer, endpoint)) {
            throw new IOException("MCP OAuth stored credentials do not match the configured client or issuer");
        }
        fields.put("resource", credentials.resource());
        final var request = postRequest(endpoint, "application/x-www-form-urlencoded", form(fields));
        if (clientSecret != null) {
            final var basic = URLEncoder.encode(clientId, StandardCharsets.UTF_8) + ":"
                    + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
            request.header(
                    "Authorization",
                    "Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.US_ASCII)));
        }
        final var response = send(request.build());
        if (response.statusCode() != 200) {
            throw endpointFailure("token request", response);
        }
        final var data = json(response);
        if (!"Bearer".equalsIgnoreCase(required(data, "token_type"))) {
            throw new IOException("Unsupported MCP OAuth token type");
        }
        final var access = bearer(required(data, "access_token"));
        final var refresh =
                data.get("refresh_token") instanceof String str && !str.isBlank() ? str : credentials.refreshToken();
        long expires = Long.MAX_VALUE;
        if (data.get("expires_in") != null) {
            try {
                final var seconds = Long.parseLong(data.get("expires_in").toString());
                if (seconds <= 0) {
                    throw new NumberFormatException();
                }
                expires = Math.addExact(System.currentTimeMillis(), Math.multiplyExact(seconds, 1_000));
            } catch (final ArithmeticException | NumberFormatException e) {
                throw new IOException("Invalid MCP OAuth token lifetime");
            }
        }
        return new Credentials(
                credentials.issuer(),
                credentials.resource(),
                credentials.tokenEndpoint(),
                credentials.clientId(),
                access,
                refresh,
                expires,
                credentials.requestedScopes(),
                data.get("scope") instanceof String granted ? scopeTokens(granted) : credentials.grantedScopes());
    }

    private String challenge() throws IOException, InterruptedException {
        final var version = MCPProtocol.STATELESS_VERSIONS.getFirst();
        final var discovery = probe(
                request(discoveryResource)
                        .header(MCPProtocol.METHOD_HEADER, "server/discover")
                        .header("MCP-Protocol-Version", version),
                mapper.toString(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        1,
                        "method",
                        "server/discover",
                        "params",
                        Map.of(
                                "_meta",
                                Map.of(
                                        MCPProtocol.PROTOCOL_VERSION_META, version,
                                        MCPProtocol.CLIENT_INFO_META, Map.of("name", "yca", "version", "1.0.0"),
                                        MCPProtocol.CLIENT_CAPABILITIES_META, Map.of())))));
        return discovery.isEmpty() ? probe(request(discoveryResource), """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                "capabilities":{},"clientInfo":{"name":"yca","version":"1.0.0"}}}
                """) : discovery;
    }

    private String probe(final HttpRequest.Builder builder, final String message)
            throws IOException, InterruptedException {
        final var response = send(
                builder.header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(message))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        response.body().close(); // Only the challenge headers are needed, even if the server opened an SSE stream.
        if (response.statusCode() != 401) {
            return "";
        }
        final var challenges = response.headers().allValues("WWW-Authenticate").stream()
                .flatMap(header -> bearerChallenges(header).stream())
                .toList();
        return challenges.stream()
                .filter(it -> parameter(it, "resource_metadata") != null)
                .findFirst()
                .orElseGet(() -> challenges.stream()
                        .filter(it -> parameter(it, "scope") != null)
                        .findFirst()
                        .orElse(challenges.isEmpty() ? "" : challenges.getFirst()));
    }

    private Map<?, ?> resourceMetadata(final String challenge) throws IOException, InterruptedException {
        final var link = parameter(challenge, "resource_metadata");
        if (link != null) {
            return validateResourceMetadata(
                    json(
                            request(trustedEndpoint(discoveryResource, endpoint(link)))
                                    .GET()
                                    .build(),
                            "resource metadata"),
                    discoveryResource.toString());
        }
        final var origin = origin(discoveryResource);
        final var path = discoveryResource.getRawPath();
        final var root = origin + "/.well-known/oauth-protected-resource";
        if (!path.isEmpty()) {
            final var response = send(request(endpoint(root + path)).GET().build());
            if (response.statusCode() == 200) {
                return validateResourceMetadata(json(response), discoveryResource.toString());
            }
        }
        return validateResourceMetadata(json(request(endpoint(root)).GET().build(), "resource metadata"), origin);
    }

    private Map<?, ?> validateResourceMetadata(final Map<?, ?> metadata, final String expected) throws IOException {
        if (!expected.equals(metadata.get("resource"))) {
            throw new IOException("MCP OAuth metadata resource does not match the discovery resource URI");
        }
        if (metadata.containsKey("signed_metadata")) {
            throw new IOException("MCP OAuth does not support signed resource metadata");
        }
        return metadata;
    }

    private Map<?, ?> authorizationMetadata(final URI issuer) throws IOException, InterruptedException {
        final var origin = origin(issuer);
        final var raw = issuer.getRawPath();
        final var path = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        return discover(
                List.of(
                        origin + "/.well-known/oauth-authorization-server" + path,
                        origin + "/.well-known/openid-configuration" + path,
                        origin + path + "/.well-known/openid-configuration"),
                "issuer metadata");
    }

    private Map<?, ?> discover(final List<String> urls, final String operation)
            throws IOException, InterruptedException {
        for (final var url : urls.stream().distinct().toList()) {
            final var response = send(request(endpoint(url)).GET().build());
            if (response.statusCode() == 200) {
                return json(response);
            }
        }
        throw new IOException("MCP OAuth could not discover " + operation);
    }

    private URI resource(final Map<?, ?> metadata) throws IOException {
        final var resource = endpoint(required(metadata, "resource"));
        validateResource(resource);
        return resource;
    }

    private void validateResource(final URI resource) throws IOException {
        final var path = resource.getRawPath();
        if (!sameOrigin(server, resource)
                || resource.getRawQuery() != null
                || (!server.getRawPath().equals(path)
                        && !server.getRawPath().startsWith(path.endsWith("/") ? path : path + "/"))) {
            throw new IOException("MCP OAuth metadata does not identify this resource");
        }
    }

    private URI authorizationUri(final String value) throws IOException {
        final var uri = endpoint(value);
        if (!"https".equalsIgnoreCase(uri.getScheme())
                && !(allowLoopbackAuthorization && "http".equalsIgnoreCase(server.getScheme()))) {
            throw new IOException("MCP OAuth authorization endpoints must use HTTPS");
        }
        return uri;
    }

    private URI issuerEndpoint(final URI issuer, final String url) throws IOException {
        return trustedEndpoint(issuer, authorizationUri(url));
    }

    private URI trustedEndpoint(final URI owner, final URI target) throws IOException {
        if (!sameOrigin(owner, target) && trustedOrigins.stream().noneMatch(it -> sameOrigin(it, target))) {
            throw new IOException("MCP OAuth metadata points to an untrusted origin");
        }
        return target;
    }

    private static URI endpoint(final String url) throws IOException {
        try {
            return endpoint(URI.create(url));
        } catch (final IllegalArgumentException | NullPointerException e) {
            throw new IOException("Invalid MCP OAuth endpoint");
        }
    }

    private static URI endpoint(final URI uri) throws IOException {
        if (uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || uri.getPort() > 65535
                || !uri.normalize().equals(uri)
                || !("https".equalsIgnoreCase(uri.getScheme())
                        || ("http".equalsIgnoreCase(uri.getScheme())
                                && List.of("127.0.0.1", "[::1]").contains(uri.getHost())))) {
            throw new IOException("Invalid or insecure MCP OAuth endpoint");
        }
        return uri;
    }

    private static String origin(final URI uri) {
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static boolean sameOrigin(final URI a, final URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
    }

    private static int port(final URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private Map<?, ?> json(final HttpRequest request, final String operation) throws IOException, InterruptedException {
        final var response = send(request);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw endpointFailure(operation, response);
        }
        return json(response);
    }

    private Map<?, ?> json(final HttpResponse<byte[]> response) throws IOException {
        try {
            if (mapper.fromString(Object.class, new String(response.body(), StandardCharsets.UTF_8))
                    instanceof Map<?, ?> doc) {
                return doc;
            }
        } catch (final RuntimeException e) {
            // Do not leak credentials from the remote response or parser diagnostics.
        }
        throw new IOException("Invalid MCP OAuth JSON response");
    }

    private EndpointFailure endpointFailure(final String operation, final HttpResponse<byte[]> response) {
        String reason = null;
        try {
            if (json(response).get("error") instanceof String code) {
                reason = switch (code) {
                    case "invalid_redirect_uri" -> "invalid_redirect_uri: the provider rejected the callback URI.";
                    case "invalid_client_metadata" ->
                        "invalid_client_metadata: the provider rejected the client registration fields.";
                    case "invalid_software_statement", "unapproved_software_statement" ->
                        "The provider rejected the software statement required for registration.";
                    case "invalid_scope" -> "invalid_scope: the provider rejected the requested scopes.";
                    case "invalid_client" ->
                        "invalid_client: the provider rejected the client identity or authentication method.";
                    case "invalid_grant" ->
                        "invalid_grant: the provider rejected the authorization code or refresh token.";
                    case "invalid_request" -> "invalid_request: the provider found a missing or invalid request field.";
                    default -> null;
                };
            }
        } catch (final IOException ignored) {
            // A proxy can return HTML or an empty body. Keep the original status in that case.
        }
        return new EndpointFailure(operation, response.statusCode(), reason);
    }

    /** Safe to display: contains only a client-defined operation, status, and allowlisted explanation. */
    public static final class EndpointFailure extends IOException {
        private static final long serialVersionUID = 1L;
        private final boolean invalidGrant;

        private EndpointFailure(final String operation, final int status, final String reason) {
            super("MCP OAuth " + operation + " failed (HTTP " + status + ")."
                    + (reason == null ? "" : " " + reason)
                    + ("registration".equals(operation) && (status == 401 || status == 403)
                            ? " The provider refused dynamic registration; configure a provider-approved public client ID."
                            : ("registration".equals(operation) && status == 400 && reason == null
                                    ? " The provider supplied no recognized OAuth error code; check its public-client and callback registration requirements."
                                    : "")));
            invalidGrant = status == 400 && reason != null && reason.startsWith("invalid_grant:");
        }
    }

    private HttpResponse<byte[]> send(final HttpRequest request) throws IOException, InterruptedException {
        return send(
                request, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), responseLimit));
    }

    private <T> HttpResponse<T> send(final HttpRequest request, final HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        final var future = http.sendAsync(request, handler);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final ExecutionException | TimeoutException e) {
            throw new IOException("MCP OAuth HTTP exchange failed");
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private HttpRequest.Builder request(final URI uri) {
        return HttpRequest.newBuilder(uri).timeout(timeout);
    }

    private HttpRequest post(final URI uri, final String type, final String body) {
        return postRequest(uri, type, body).build();
    }

    private HttpRequest.Builder postRequest(final URI uri, final String type, final String body) {
        return request(uri)
                .header("Content-Type", type)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private static String required(final Map<?, ?> data, final String key) throws IOException {
        if (!(data.get(key) instanceof String value) || value.isBlank()) {
            throw new IOException("MCP OAuth response is missing " + key);
        }
        return value;
    }

    private static List<String> strings(final Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        final var result = new ArrayList<String>();
        for (final var entry : values) {
            if (entry instanceof String str && !str.isBlank()) {
                result.add(str);
            }
        }
        return result;
    }

    private static String bearer(final String value) throws IOException {
        if (value == null || !BEARER_TOKEN.matcher(value).matches()) {
            throw new IOException("Invalid MCP OAuth bearer token");
        }
        return value;
    }

    private static List<String> bearerChallenges(final String header) {
        // Split comma-delimited auth challenges, but not parameters or quoted strings.
        final var parts = HEADER_PART.matcher(header);
        final var masked = new StringBuilder(header);
        while (parts.find()) {
            if (header.charAt(parts.start()) == '"') {
                masked.replace(parts.start(), parts.end(), " ".repeat(parts.end() - parts.start()));
            }
        }
        final var matcher = AUTH_SCHEME.matcher(masked);
        final var challenges = new ArrayList<String>();
        int start = -1;
        while (matcher.find()) {
            if (start >= 0) {
                challenges.add(header.substring(start, matcher.start()));
            }
            start = "Bearer".equalsIgnoreCase(matcher.group(1)) ? matcher.end(1) : -1;
        }
        if (start >= 0) {
            challenges.add(header.substring(start));
        }
        return challenges;
    }

    private static String parameter(final String challenge, final String key) {
        final var matcher = AUTH_PARAMETER.matcher(challenge);
        int offset = 0;
        while (matcher.find(offset) && matcher.start() == offset) {
            if (key.equalsIgnoreCase(matcher.group(1))) {
                return matcher.group(2) == null
                        ? matcher.group(3)
                        : QUOTED_ESCAPE.matcher(matcher.group(2)).replaceAll("$1");
            }
            offset = matcher.end();
        }
        return null;
    }

    private static String random() {
        final var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challengeFor(final String verifier) {
        try {
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                            MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String form(final Map<String, String> parameters) {
        return parameters.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
