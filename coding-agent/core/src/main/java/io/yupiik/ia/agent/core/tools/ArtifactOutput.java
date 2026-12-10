/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.tools;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Controller-owned authority for inline static HTML output, explicitly bound to one admitted runtime.
 * The implementation must authenticate its captured producer context, check revocation on EVERY call,
 * enforce current quotas and narrower expiry, and sanitize HTML and private data before publication.
 * It must implement retry-key idempotency within that producer, never accept a caller-selected owner,
 * and must not return host paths or private diagnostics. This capability is not inherited by children.
 * No global lookup or filesystem fallback exists.
 */
@FunctionalInterface
public interface ArtifactOutput {
    void submit(Request request);

    /** Bounded inline content only; expiry requests can only narrow the controller's retention policy. */
    record Request(String html, String title, String summary, String retryKey, Long expirySeconds) {
        private static final Pattern RETRY_KEY = Pattern.compile("[A-Za-z0-9_-]{1,128}");
        private static final int MAX_HTML_BYTES = 5 * 1024 * 1024;

        public Request {
            bounded(html, MAX_HTML_BYTES, "html");
            bounded(title, 512, "title");
            bounded(summary, 8192, "summary");
            if (!html.stripLeading().startsWith("<")) {
                throw new IllegalArgumentException("html must be inline HTML, not a path or URL");
            }
            if (retryKey == null || !RETRY_KEY.matcher(retryKey).matches()) {
                throw new IllegalArgumentException(
                        "retryKey must be a stable opaque key (1..128 letters, digits, _ or -)");
            }
            if (expirySeconds != null && (expirySeconds < 1 || expirySeconds > 7 * 24 * 60 * 60)) {
                throw new IllegalArgumentException("expirySeconds must be between 1 and 604800");
            }
        }

        private static void bounded(final String value, final int maxBytes, final String field) {
            if (value == null
                    || value.isBlank()
                    || value.length() > maxBytes
                    || value.getBytes(StandardCharsets.UTF_8).length > maxBytes
                    || value.contains("\u0000")) {
                throw new IllegalArgumentException(
                        field + " must be nonblank bounded inline text (max " + maxBytes + " bytes)");
            }
        }
    }
}
