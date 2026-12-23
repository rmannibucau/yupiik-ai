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
package io.yupiik.ia.agent.core.tools.builtin;

import static io.yupiik.ia.agent.core.tools.ToolArgs.arg;
import static io.yupiik.ia.agent.core.tools.ToolArgs.optInt;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.htmltomarkdown.HtmlLightParser;
import io.yupiik.ia.agent.core.sandbox.SandboxDestinations;
import io.yupiik.ia.agent.core.sandbox.SandboxHttpTransport;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.io.IOException;
import java.net.Authenticator;
import java.net.InetAddress;
import java.net.PasswordAuthentication;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@ApplicationScoped
public class WebFetchTool implements EmbeddedTool {
    private static final Pattern CONTENT_TYPE_CHARSET = Pattern.compile("(?i).*charset\\s*=\\s*[\"']?([^\"';\\s]+).*");

    private static final int MAX_BYTES = 10_000_000;
    private static final int MAX_OUTPUT = 60_000;
    private static final int MAX_REDIRECTS = 5;

    private final ExtendedHttpClient client;
    private final HtmlLightParser htmlParser;

    public WebFetchTool(final ExtendedHttpClient client, final HtmlLightParser htmlParser) {
        this.client = client;
        this.htmlParser = htmlParser;
    }

    @Override
    public String name() {
        return "webfetch";
    }

    @Override
    public String description(final Path workdir) {
        return "Fetch an HTTP(S) URL and return its content as plain text, markdown or raw html (default markdown). Use for documentation, API descriptions or any public web resource.";
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.READ;
    }

    @Override
    public boolean readonly() {
        return true;
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "url", Schemas.str("The URL to fetch."),
                        "format", Schemas.str("Output format: text, markdown or html. Default markdown."),
                        "timeout_seconds", Schemas.intProp("Request timeout in seconds, default 30.")),
                "url");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        final var url = arg(args, "url");
        if (url == null || url.isBlank()) {
            return ToolResult.error("url is required");
        }
        final var format = optFormat(arg(args, "format"));
        final var timeout = Math.clamp(optInt(args, "timeout_seconds", 30), 1, Integer.MAX_VALUE);
        final URI uri;
        try {
            uri = withoutFragment(URI.create(url));
        } catch (final IllegalArgumentException e) {
            return ToolResult.error("Invalid URL");
        }
        final var invalid = invalidDestination(uri);
        if (invalid != null) {
            return ToolResult.error(invalid);
        }
        if (cancelled(context)) {
            return ToolResult.error("Interrupted while fetching URL");
        }
        final var sandboxed = context.sandbox().enabled();
        final var deadline = System.nanoTime() + Duration.ofSeconds(timeout).toNanos();
        try {
            if (sandboxed) {
                // This transport owns authorization, DNS pinning and redirect validation in the sandbox.
                try (final var transport =
                        new SandboxHttpTransport(context.sandbox(), () -> cancelled(context), MAX_BYTES)) {
                    return render(
                            exchange(transport, uri, HttpResponse.BodyHandlers.ofByteArray(), context, deadline),
                            format);
                }
            }
            // Bypass shared request listeners: any configured header name could carry a credential.
            final var base = client.delegate();
            if (base.followRedirects() == HttpClient.Redirect.NEVER
                    && base.cookieHandler().isEmpty()
                    && base.authenticator().isEmpty()) {
                return fetch(base, uri, format, context, deadline);
            }
            try (final var transport = isolatedTransport(base)) {
                return fetch(transport, uri, format, context, deadline);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Interrupted while fetching URL");
        } catch (final CancellationException e) {
            return ToolResult.error("Interrupted while fetching URL");
        } catch (final Exception e) {
            if (cancelled(context)) {
                return ToolResult.error("Interrupted while fetching URL");
            }
            final var failure = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            if (failure instanceof HttpTimeoutException || deadline - System.nanoTime() <= 0) {
                return ToolResult.error("Timed out fetching URL");
            }
            // Preserve sandbox policy and framing diagnostics, but never echo supplied URLs or Location values.
            if (sandboxed && (failure instanceof SecurityException || failure instanceof IOException)) {
                return ToolResult.error("Cannot fetch URL: " + failure.getMessage());
            }
            return ToolResult.error("Cannot fetch URL");
        }
    }

    private static HttpClient isolatedTransport(final HttpClient base) {
        final var builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(base.version())
                .sslContext(base.sslContext())
                .sslParameters(base.sslParameters());
        base.connectTimeout().ifPresent(builder::connectTimeout);
        base.executor().ifPresent(builder::executor);
        base.proxy().ifPresent(builder::proxy);
        base.authenticator()
                .ifPresent(authenticator -> builder.authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        if (getRequestorType() != RequestorType.PROXY) {
                            return null;
                        }
                        return authenticator.requestPasswordAuthenticationInstance(
                                getRequestingHost(),
                                getRequestingSite(),
                                getRequestingPort(),
                                getRequestingProtocol(),
                                getRequestingPrompt(),
                                getRequestingScheme(),
                                getRequestingURL(),
                                getRequestorType());
                    }
                }));
        return builder.build();
    }

    private ToolResult fetch(
            final HttpClient transport,
            final URI initial,
            final String format,
            final ToolContext context,
            final long deadline)
            throws InterruptedException, ExecutionException, HttpTimeoutException {
        var uri = initial;
        for (var redirects = 0; ; redirects++) {
            remaining(context, deadline);
            final var blocked = ssrfError(uri);
            if (blocked != null) {
                return ToolResult.error(blocked);
            }
            final var response = exchange(
                    transport,
                    uri,
                    info -> isRedirect(info.statusCode())
                            ? HttpResponse.BodySubscribers.replacing(new byte[0])
                            : HttpResponse.BodySubscribers.ofByteArray(),
                    context,
                    deadline);
            // JDK responses can have a previous response for proxy authentication, not just for redirects.
            if (!uri.equals(response.uri())) {
                return ToolResult.error("Unexpected HTTP redirect by transport");
            }
            if (!isRedirect(response.statusCode())) {
                return render(response, format);
            }
            if (redirects >= MAX_REDIRECTS) {
                return ToolResult.error("Too many HTTP redirects (maximum " + MAX_REDIRECTS + ")");
            }
            final var locations = response.headers().allValues("location");
            if (locations.size() != 1 || locations.getFirst().isBlank()) {
                return ToolResult.error("HTTP redirect requires exactly one non-empty Location");
            }
            final URI next;
            try {
                final var location = URI.create(locations.getFirst());
                // URI.resolve treats query-only references like a relative path (dropping the last path segment).
                next = locations.getFirst().startsWith("?")
                        ? URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + uri.getRawPath() + location)
                        : uri.resolve(location);
            } catch (final IllegalArgumentException e) {
                return ToolResult.error("Invalid HTTP redirect Location");
            }
            final var invalid = invalidDestination(next);
            if (invalid != null) {
                return ToolResult.error("Invalid HTTP redirect destination: " + invalid);
            }
            if ("https".equalsIgnoreCase(uri.getScheme()) && "http".equalsIgnoreCase(next.getScheme())) {
                return ToolResult.error("Refusing HTTPS downgrade redirect");
            }
            uri = withoutFragment(next);
        }
    }

    private static HttpResponse<byte[]> exchange(
            final HttpClient transport,
            final URI uri,
            final HttpResponse.BodyHandler<byte[]> handler,
            final ToolContext context,
            final long deadline)
            throws InterruptedException, ExecutionException, HttpTimeoutException {
        final var request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofNanos(remaining(context, deadline)))
                .header("accept", "text/html,application/xhtml+xml,text/plain,application/json,*/*;q=0.8")
                .GET()
                .build();
        final var future = transport.sendAsync(request, handler);
        try {
            while (true) {
                try {
                    return future.get(Math.min(100_000_000L, remaining(context, deadline)), TimeUnit.NANOSECONDS);
                } catch (final TimeoutException e) {
                    // Poll cancellation while waiting for the current hop.
                }
            }
        } finally {
            future.cancel(true);
        }
    }

    private static boolean cancelled(final ToolContext context) {
        return context.isCancelled()
                || context.isCallCancelled()
                || Thread.currentThread().isInterrupted();
    }

    private static long remaining(final ToolContext context, final long deadline) throws HttpTimeoutException {
        if (cancelled(context)) {
            throw new CancellationException();
        }
        final var remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new HttpTimeoutException("Fetch deadline expired");
        }
        return remaining;
    }

    private static boolean isRedirect(final int status) {
        return switch (status) {
            case 301, 302, 303, 307, 308 -> true;
            default -> false;
        };
    }

    private static URI withoutFragment(final URI uri) {
        if (uri.getRawFragment() == null) {
            return uri;
        }
        final var value = uri.toString();
        return URI.create(value.substring(0, value.indexOf('#')));
    }

    private static String invalidDestination(final URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            return "Only http/https URLs are supported";
        }
        if (uri.getHost() == null) {
            return "URL has no valid host";
        }
        if (uri.getRawUserInfo() != null) {
            return "URL must not contain user info";
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) {
            return "Invalid URL port";
        }
        return null;
    }

    private ToolResult render(final HttpResponse<byte[]> response, final String format) {
        if (response.statusCode() >= 400) {
            return ToolResult.error("HTTP " + response.statusCode() + " while fetching URL");
        }
        if (isRedirect(response.statusCode())) {
            return ToolResult.error("HTTP redirect missing Location");
        }
        final var body = decode(response);
        final var contentType = response.headers().firstValue("content-type").orElse("text/html");
        final String out;
        if ("html".equals(format)) {
            out = body;
        } else if (!isHtml(contentType)) {
            out = body.strip();
        } else if ("text".equals(format)) {
            out = htmlParser.toText(body);
        } else {
            out = htmlParser.toMarkdown(body);
        }
        return ToolResult.ok(cap(out, MAX_OUTPUT));
    }

    private static String optFormat(final String raw) {
        if (raw == null) {
            return "markdown";
        }
        final var lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "text", "txt", "html", "htm" -> lower.startsWith("text") ? "text" : "html";
            default -> "markdown";
        };
    }

    /**
     * SSRF guard: rejects URLs whose host resolves (partly or fully) to a loopback, link-local,
     * private or otherwise non-routable address - the classic metadata-service (169.254.169.254)
     * and localhost pivot. This is only a best-effort check for unsandboxed use: the client or
     * configured proxy may resolve again. Sandboxed use pins DNS in SandboxHttpTransport instead.
     */
    private static String ssrfError(final URI uri) {
        final InetAddress[] resolved;
        try {
            resolved = InetAddress.getAllByName(uri.getHost());
        } catch (final UnknownHostException e) {
            return "Cannot resolve URL host";
        }
        for (final var address : resolved) {
            if (!SandboxDestinations.isPublic(address)) {
                return "Refusing to fetch non-routable address " + address.getHostAddress();
            }
        }
        return null;
    }

    private static boolean isHtml(final String contentType) {
        final var ct = contentType.toLowerCase(Locale.ROOT);
        return ct.contains("html") || ct.contains("xhtml");
    }

    private static String decode(final HttpResponse<byte[]> response) {
        final var charset = CONTENT_TYPE_CHARSET
                .matcher(response.headers().firstValue("content-type").orElse(""))
                .replaceAll("$1");
        if (charset != null
                && !charset.isEmpty()
                && !charset.equals(response.headers().firstValue("content-type").orElse(""))) {
            try {
                return new String(response.body(), Charset.forName(charset));
            } catch (final RuntimeException e) {
                // fall through
            }
        }
        final var raw = new String(response.body(), StandardCharsets.UTF_8);
        // crude UTF-8 BOM / meta detection fallback to latin1 if it looks binary
        return raw;
    }

    private static String cap(final String s, final int max) {
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "\n[... truncated ...]";
    }
}
