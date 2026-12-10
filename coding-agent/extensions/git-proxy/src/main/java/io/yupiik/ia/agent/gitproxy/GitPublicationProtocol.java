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
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Local encoding/parsing prerequisite, NOT a transport, publisher, or write grant. Encodes exactly
 * one existing-branch expected-old update using only a freshly reconstructed candidate pack.
 * A receiver's report-status acknowledgment is not independent remote observation or a durable
 * publication receipt. No caller may clear uncertainty solely because parsing succeeds.
 *
 * <p>Callers must separately authorize repository/ref/disclosure, discover and pin a compatible
 * receiver, establish base provenance, commit durable intent before transmission, reauthorize at
 * dispatch, and reconcile independently. This helper cannot establish a server's atomic expected-head
 * implementation. Input response bytes must already be bounded and owned; live IO is not accepted.
 */
public final class GitPublicationProtocol {
    private static final Pattern REF = Pattern.compile("refs/heads/[A-Za-z0-9][A-Za-z0-9_/-]{0,190}");
    private static final int MAX_REPORT_BYTES = 4096;

    private GitPublicationProtocol() {}

    /** Prepared bytes are defensive copies, not reusable dispatch permission. */
    public static final class Request {
        private final String ref;
        private final String expectedOld;
        private final GitOutboundPack.Result outbound;
        private final String digest;
        private final byte[] body;

        private Request(
                final String ref, final String expectedOld, final GitOutboundPack.Result outbound, final byte[] body) {
            this.ref = ref;
            this.expectedOld = expectedOld;
            this.outbound = outbound;
            this.body = body.clone();
            this.digest = sha256(body);
        }

        public String ref() {
            return ref;
        }

        public String expectedOld() {
            return expectedOld;
        }

        public GitOutboundPack.Result outbound() {
            return outbound;
        }

        public String bodyDigest() {
            return digest;
        }

        public byte[] body() {
            return body.clone();
        }
    }

    /** No untrusted upload bytes or caller-constructed validation metadata are accepted. */
    public static Request prepare(
            final String exactRef, final String expectedOld, final GitOutboundPack.Result outbound) throws IOException {
        Objects.requireNonNull(outbound, "outbound");
        requireRef(exactRef);
        if (!outbound.candidate().base().equals(expectedOld)) {
            throw new IOException("Publication base differs from validated outbound base");
        }
        final var payload = (expectedOld + ' ' + outbound.candidate().candidate() + ' ' + exactRef
                        + "\0report-status object-format=sha1")
                .getBytes(US_ASCII);
        final var body = new ByteArrayOutputStream();
        body.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        body.write(payload);
        body.write("0000".getBytes(US_ASCII));
        body.write(outbound.packBytes());
        final var bytes = body.toByteArray();
        // Reuse the strict command grammar rather than invent a more permissive writer language.
        final var command = GitReceivePackCommand.read(new ByteArrayInputStream(bytes), exactRef, expectedOld);
        if (!command.newObject().equals(outbound.candidate().candidate())) {
            throw new IOException("Publication command differs from validated candidate");
        }
        return new Request(exactRef, expectedOld, outbound, bytes);
    }

    /**
     * Requires unpack-ok, exactly one matching ref-ok, a flush, and EOF. Any denial, truncation,
     * extension, extra ref, sideband, or malformed reply throws a value-free exception. Even a
     * successful acknowledgment must NOT settle durable uncertainty without independent observation.
     */
    public static void requireAcknowledged(final byte[] response, final String exactRef) throws IOException {
        requireRef(exactRef);
        if (response == null || response.length < 4 || response.length > MAX_REPORT_BYTES) {
            throw denied();
        }
        try (final var input = new ByteArrayInputStream(response.clone())) {
            if (!"unpack ok\n".equals(packet(input))
                    || !("ok " + exactRef + '\n').equals(packet(input))
                    || !"".equals(packet(input))
                    || input.read() != -1) {
                throw denied();
            }
        }
    }

    private static String packet(final InputStream input) throws IOException {
        final var header = input.readNBytes(4);
        if (header.length != 4) {
            throw denied();
        }
        int length = 0;
        for (final var value : header) {
            final int digit;
            if (value >= '0' && value <= '9') {
                digit = value - '0';
            } else if (value >= 'a' && value <= 'f') {
                digit = value - 'a' + 10;
            } else {
                throw denied();
            }
            length = (length << 4) | digit;
        }
        if (length == 0) {
            return "";
        }
        if (length < 5 || length > MAX_REPORT_BYTES) {
            throw denied();
        }
        final var payload = input.readNBytes(length - 4);
        if (payload.length != length - 4) {
            throw denied();
        }
        return new String(payload, US_ASCII);
    }

    private static void requireRef(final String ref) {
        if (ref == null || !REF.matcher(ref).matches() || ref.contains("//") || ref.endsWith("/")) {
            throw new IllegalArgumentException("Exact admitted branch required");
        }
    }

    private static IOException denied() {
        return new IOException("Publication acknowledgment unavailable; reconcile independently");
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Required SHA-256 unavailable", failure);
        }
    }
}
