/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Locale;
import java.util.Set;

/**
 * Shape guard for {@link SingleAttemptTaskTransport}, not permission to dispatch a provider route.
 * Independent exact endpoint/model/credentials, tokenizer, framing, price and consent qualification
 * is still mandatory. No JVM property, native-image marker or launcher flag is evidence here.
 */
public final class TaskTransportQualification {
    private static final Set<String> RESERVED = Set.of(
            "host",
            "content-length",
            "transfer-encoding",
            "connection",
            "expect",
            "upgrade",
            "accept-encoding",
            "trailer",
            "te",
            "proxy-authorization",
            "proxy-connection");

    private TaskTransportQualification() {}

    /** Parent preflight may use this guard, but must retain its independent exact route qualifiers. */
    public static String endpointRejectionReason(final URI endpoint) {
        if (endpoint == null
                || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || endpoint.getPort() == 0
                || endpoint.getPort() > 65535) {
            return "unsupported-capability: single-attempt transport requires an exact HTTP(S) endpoint";
        }
        return null;
    }

    /** Validates the final, authenticated request before reservation and before opening any socket. */
    public static void requireSupported(final HttpRequest request) {
        final var reason = endpointRejectionReason(request.uri());
        if (reason != null) {
            throw new IllegalArgumentException(reason);
        }
        final var path = request.uri().getRawPath();
        if (path != null && path.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException("Task endpoint path must be ASCII/percent-encoded");
        }
        if (!"POST".equals(request.method()) || request.expectContinue()) {
            throw new IllegalArgumentException("Single-attempt transport requires a buffered POST");
        }
        final var timeout = request.timeout().orElseThrow();
        if (timeout.isNegative() || timeout.isZero() || timeout.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Single-attempt transport requires a bounded socket timeout");
        }
        request.headers().map().forEach((name, values) -> {
            if (RESERVED.contains(name.toLowerCase(Locale.ROOT)) || !token(name)) {
                throw new IllegalArgumentException("Unsupported task transport header: " + name);
            }
            for (final var value : values) {
                for (int i = 0; i < value.length(); i++) {
                    final var c = value.charAt(i);
                    if (c < 32 || c > 126) {
                        throw new IllegalArgumentException("Task transport requires ASCII header values");
                    }
                }
            }
        });
    }

    private static boolean token(final String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            final var c = value.charAt(i);
            if (!(c >= 'a' && c <= 'z')
                    && !(c >= 'A' && c <= 'Z')
                    && !(c >= '0' && c <= '9')
                    && !"!#$%&'*+-.^_`|~".contains(String.valueOf(c))) {
                return false;
            }
        }
        return true;
    }
}
