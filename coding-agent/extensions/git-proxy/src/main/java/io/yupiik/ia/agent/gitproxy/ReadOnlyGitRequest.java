/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 */
package io.yupiik.ia.agent.gitproxy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Shared smart-HTTP read grammar. Call only after authentication and browser/header rejection.
 * The suffix must be the RAW route suffix (never URL-decoded), not a URL or filesystem path.
 * Aliases are lookup keys only: the host must resolve them in its own invocation's approved map.
 * No receive-pack, arbitrary ref selection, generic forwarding or remote-write receipt is provided.
 */
public record ReadOnlyGitRequest(String alias, boolean discovery, String protocol) {
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z0-9-]{1,80}");
    private static final Pattern ROUTE = Pattern.compile("[A-Za-z0-9-]{1,80}\\.git/(info/refs|git-upload-pack)");
    private static final Pattern LENGTH = Pattern.compile("[0-9]{1,10}");
    private static final int MAX_REQUEST = 64 * 1024;

    public ReadOnlyGitRequest {
        if (alias == null || !ALIAS.matcher(alias).matches()) {
            throw new Rejected(404, "UNKNOWN_GIT_ROUTE");
        }
        if (protocol != null && !List.of("version=1", "version=2").contains(protocol)) {
            throw new Rejected(400, "UNSUPPORTED_GIT_PROTOCOL");
        }
    }

    public static boolean matches(final String rawSuffix) {
        return rawSuffix != null && ROUTE.matcher(rawSuffix).matches();
    }

    public static ReadOnlyGitRequest parse(
            final String rawSuffix,
            final String method,
            final String query,
            final String contentType,
            final String protocol) {
        if (!matches(rawSuffix)) {
            throw new Rejected(404, "UNKNOWN_GIT_ROUTE");
        }
        final boolean discovery = rawSuffix.endsWith("/info/refs");
        if ((discovery && (!"GET".equals(method) || !"service=git-upload-pack".equals(query)))
                || (!discovery && (!"POST".equals(method) || query != null))) {
            throw new Rejected(405, "GIT_READ_ONLY");
        }
        final var media =
                contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!discovery && !"application/x-git-upload-pack-request".equals(media)) {
            throw new Rejected(415, "GIT_UPLOAD_PACK_REQUIRED");
        }
        return new ReadOnlyGitRequest(rawSuffix.substring(0, rawSuffix.indexOf(".git/")), discovery, protocol);
    }

    /** Bounds both compressed and expanded bytes. Does not close the listener-owned input. */
    public byte[] body(final InputStream input, final String contentLength, final String encoding) throws IOException {
        if (encoding != null && (!"gzip".equals(encoding) || discovery)) {
            throw new Rejected(415, "UNSUPPORTED_GIT_ENCODING");
        }
        if (discovery) {
            return new byte[0];
        }
        if (contentLength != null
                && (!LENGTH.matcher(contentLength).matches() || Long.parseLong(contentLength) > MAX_REQUEST)) {
            throw new IOException("Oversized Git request");
        }
        if (input == null) {
            throw new IOException("Git request input unavailable");
        }
        final var body = bounded(input);
        if (encoding == null) {
            return body;
        }
        try (final var expanded = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return bounded(expanded);
        }
    }

    private static byte[] bounded(final InputStream input) throws IOException {
        final var bytes = input.readNBytes(MAX_REQUEST + 1);
        if (bytes.length > MAX_REQUEST) {
            throw new IOException("Oversized Git request");
        }
        return bytes;
    }

    /** Stable, non-content classification; never includes a supplied route or secret. */
    public static final class Rejected extends IllegalArgumentException {
        private final int status;
        private final String code;

        private Rejected(final int status, final String code) {
            super(code);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }
}
