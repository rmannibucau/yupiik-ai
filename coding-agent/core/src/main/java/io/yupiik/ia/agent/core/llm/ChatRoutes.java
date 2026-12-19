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
package io.yupiik.ia.agent.core.llm;

import java.net.URI;
import java.util.logging.Logger;

/**
 * Derives the chat endpoint passed to a dialect from a configured base URL, which is the full LLM
 * endpoint including the API route, and detects the {@link ApiFlavor} from its suffix or hostname.
 *
 * <p>The base URL is the full chat endpoint: {@code .../v1/chat/completions} (OpenAI chat),
 * {@code .../v1/responses} (OpenAI responses), {@code .../v1/messages} (Anthropic messages API)
 * or {@code .../v1/interactions} (Google Interactions).
 * When the base URL does not end in a known route (eg. {@code .../v1}), the default route for the
 * flavor is appended to build the chat endpoint and a warning is logged because the flavor cannot
 * be guessed reliably. The models endpoint is derived by the dialect itself from its chat route.</p>
 */
public final class ChatRoutes {
    private static final Logger LOGGER = Logger.getLogger(ChatRoutes.class.getName());
    private static final String GOOGLE_HOST = "generativelanguage.googleapis.com";
    private static final String COMPLETIONS_ROUTE = "/chat/completions";
    private static final String GOOGLE_OPENAI_BASE = "/openai";
    private static final String GOOGLE_OPENAI_ROUTE = GOOGLE_OPENAI_BASE + COMPLETIONS_ROUTE;
    private static final String INTERACTIONS_ROUTE = "/interactions";

    private ChatRoutes() {
        // utility
    }

    /** Detect the API flavor from the base URL; null when it cannot be guessed. */
    public static ApiFlavor detectFlavor(final String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        final var url = stripSlash(baseUrl);
        if (url.equals("https://opencode.ai/inference/openai/v1")
                || url.equals("https://opencode.ai/inference/openai/v1/chat/completions")) {
            return ApiFlavor.OPENCODE_FREE;
        }
        final var uri = parseUri(baseUrl);
        if (isGoogleHost(uri)) {
            return stripSlash(uri.getRawPath()).endsWith(GOOGLE_OPENAI_ROUTE)
                    ? ApiFlavor.COMPLETIONS
                    : ApiFlavor.GOOGLE_INTERACTION;
        }
        if (url.endsWith("/messages")) {
            return ApiFlavor.ANTHROPIC;
        }
        if (isCodexBase(url)) {
            return ApiFlavor.CODEX;
        }
        if (url.endsWith("/responses")) {
            return ApiFlavor.RESPONSES;
        }
        if (url.endsWith("/chat/completions")) {
            return ApiFlavor.COMPLETIONS;
        }
        return null;
    }

    /**
     * Whether a Completions provider points at Google's OpenAI compatibility endpoint or base.
     * A base ending in {@code /openai} still needs an explicit Completions flavor; AUTO only
     * selects Completions on the complete compatibility route.
     */
    public static boolean isGoogleOpenAICompletions(final String baseUrl) {
        final var uri = parseUri(baseUrl);
        if (!isGoogleHost(uri)) {
            return false;
        }
        final var path = stripSlash(uri.getRawPath());
        return path.endsWith(GOOGLE_OPENAI_ROUTE) || path.endsWith(GOOGLE_OPENAI_BASE);
    }

    /**
     * Whether the URL points at the ChatGPT Codex backend: its path ends in {@code /codex} (the
     * configured base, eg. {@code https://chatgpt.com/backend-api/codex}) or {@code /codex/responses}
     * (the full chat endpoint). The {@code /responses} suffix must be checked before this so a generic
     * Responses endpoint is not mis-detected as Codex.
     */
    private static boolean isCodexBase(final String url) {
        return url.endsWith("/codex") || url.endsWith("/codex/responses");
    }

    /** Resolves a deterministic task dialect without probing or falling back on the wire. */
    public static ApiFlavor taskFlavor(final ApiFlavor configured, final String endpoint) {
        if (configured != null && configured != ApiFlavor.AUTO) {
            return configured;
        }
        final var detected = detectFlavor(endpoint);
        return detected == null ? ApiFlavor.COMPLETIONS : detected;
    }

    /** The chat endpoint to hand to a dialect: the base URL when it carries a route, the flavored route otherwise. */
    public static String chatEndpoint(final String baseUrl, final ApiFlavor flavor) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return baseUrl;
        }
        final var uri = parseUri(baseUrl);
        final var google = isGoogleHost(uri);
        final var dialect = google ? taskFlavor(flavor, baseUrl) : flavor == null ? ApiFlavor.COMPLETIONS : flavor;
        if (dialect == ApiFlavor.GOOGLE_INTERACTION) {
            if (uri == null || uri.isOpaque()) {
                throw new IllegalArgumentException("Google Interactions requires a hierarchical base URL");
            }
            final var path = stripSlash(uri.getRawPath());
            if (path.endsWith(INTERACTIONS_ROUTE)) {
                return withPath(baseUrl, uri, path);
            }
            final var basePath = google ? withoutGoogleOpenAIPath(path) : path;
            return withPath(baseUrl, uri, (basePath.isEmpty() ? "/v1" : basePath) + INTERACTIONS_ROUTE);
        }
        if (google && dialect == ApiFlavor.COMPLETIONS) {
            final var path = stripSlash(uri.getRawPath());
            if (path.endsWith(GOOGLE_OPENAI_ROUTE)) {
                return withPath(baseUrl, uri, path);
            }
            if (path.endsWith(GOOGLE_OPENAI_BASE)) {
                return withPath(baseUrl, uri, path + COMPLETIONS_ROUTE);
            }
        }
        final var url = stripSlash(baseUrl);
        if (url.endsWith("/messages") || url.endsWith("/responses") || url.endsWith("/chat/completions")) {
            return url;
        }
        final var codex = flavor == ApiFlavor.CODEX || isCodexBase(url);
        if (url.endsWith("/codex/responses")) {
            return url;
        }
        final var route =
                switch (dialect) {
                    case ANTHROPIC -> "/messages";
                    case RESPONSES, CODEX -> "/responses";
                    default -> COMPLETIONS_ROUTE;
                };
        if (codex) {
            // a bare .../codex base carries no route but its route is unambiguous (/responses)
            return url + "/responses";
        }
        LOGGER.warning(
                "Cannot reliably derive the chat endpoint from baseUrl '" + baseUrl
                        + "', assuming it is '" + url + route + "' for " + dialect.dialectName() + " dialect"
                        + ". Set the base URL to include the route (.../chat/completions, .../responses, .../messages or .../interactions) to remove ambiguity.");
        return url + route;
    }

    private static String withoutGoogleOpenAIPath(final String path) {
        if (path.endsWith(GOOGLE_OPENAI_ROUTE)) {
            return path.substring(0, path.length() - GOOGLE_OPENAI_ROUTE.length());
        }
        return path.endsWith(GOOGLE_OPENAI_BASE)
                ? path.substring(0, path.length() - GOOGLE_OPENAI_BASE.length())
                : path;
    }

    private static boolean isGoogleHost(final URI uri) {
        return uri != null && GOOGLE_HOST.equalsIgnoreCase(uri.getHost());
    }

    private static URI parseUri(final String url) {
        try {
            return url == null ? null : URI.create(url);
        } catch (final IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String withPath(final String url, final URI uri, final String path) {
        final var query = uri.getRawQuery();
        final var fragment = uri.getRawFragment();
        final var pathEnd = url.length()
                - (query == null ? 0 : query.length() + 1)
                - (fragment == null ? 0 : fragment.length() + 1);
        return url.substring(0, pathEnd - uri.getRawPath().length()) + path + url.substring(pathEnd);
    }

    private static String stripSlash(final String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
