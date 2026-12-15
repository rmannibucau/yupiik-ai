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

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict local-only classic receive-pack command grammar, not a receive-pack endpoint or authority.
 * Reads exactly one bounded command packet and its flush, without reading ahead into the pack.
 * The remaining stream is UNVALIDATED: the caller must separately require a bounded self-contained
 * pack, native integrity/candidate checks, exact stream consumption and controller-owned quarantine.
 * This class neither copies objects nor forwards bytes nor changes any ref. The borrowed input is
 * not closed. Its owner must enforce the whole request deadline, byte limit and cancellation: a
 * command-length ceiling cannot bound blocking IO or decompressed pack resources.
 */
public final class GitReceivePackCommand {
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern REF = Pattern.compile("refs/heads/[A-Za-z0-9][A-Za-z0-9_/-]{0,190}");
    private static final String ZERO = "0".repeat(40);
    private static final int MAX_COMMAND_PACKET_BYTES = 1024;
    private static final Set<String> CAPABILITIES = Set.of("report-status", "object-format=sha1");

    private GitReceivePackCommand() {}

    /**
     * Existing-branch SHA-1 updates only. Expected values come from trusted controller admission,
     * not the request. Equality to expectedOld is NOT proof of the current remote head or atomicity.
     * Ancestry is checked later; there is no distinct force-push flag in this wire grammar.
     */
    public static Command read(final InputStream input, final String expectedRef, final String expectedOld)
            throws IOException {
        Objects.requireNonNull(input);
        if (!validRef(expectedRef) || !validObject(expectedOld)) {
            throw new IllegalArgumentException("An exact admitted branch and nonzero SHA-1 base are required");
        }
        final var size = length(exact(input, 4));
        if (size <= 4 || size > MAX_COMMAND_PACKET_BYTES) {
            throw denied();
        }
        final var payload = exact(input, size - 4);
        int end = payload.length;
        if (end > 0 && payload[end - 1] == '\n') {
            end--;
        }
        int separator = -1;
        for (int i = 0; i < end; i++) {
            final var value = payload[i] & 0xff;
            if (value == 0) {
                if (separator != -1) {
                    throw denied();
                }
                separator = i;
            } else if (value < 0x20 || value > 0x7e) {
                throw denied();
            }
        }
        // Two full object IDs, their spaces, and a nonempty exact ref precede the sole NUL.
        if (separator <= 82 || payload[40] != ' ' || payload[81] != ' ') {
            throw denied();
        }
        final var oldObject = new String(payload, 0, 40, US_ASCII);
        final var newObject = new String(payload, 41, 40, US_ASCII);
        final var ref = new String(payload, 82, separator - 82, US_ASCII);
        if (!oldObject.equals(expectedOld)
                || !validObject(newObject)
                || newObject.equals(oldObject)
                || !ref.equals(expectedRef)) {
            throw denied();
        }
        final var capabilities = new LinkedHashSet<String>();
        // Native send-pack separates the NUL from its first capability with one SP.
        // Accept that optional separator only; empty/duplicate tokens must still fail below.
        int capabilityStart = separator + 1;
        if (capabilityStart < end && payload[capabilityStart] == ' ') {
            capabilityStart++;
        }
        final var rawCapabilities = new String(payload, capabilityStart, end - capabilityStart, US_ASCII);
        for (final var capability : rawCapabilities.split(" ", -1)) {
            if (!CAPABILITIES.contains(capability) || !capabilities.add(capability)) {
                throw denied();
            }
        }
        if (!capabilities.contains("report-status")) {
            throw denied();
        }
        // A second update, push certificate, delimiter or response-end packet is never admitted.
        if (length(exact(input, 4)) != 0) {
            throw denied();
        }
        return new Command(oldObject, newObject, ref, capabilities, size + 4);
    }

    /** Parsed metadata only, never pack-integrity evidence or permission to publish. */
    public record Command(String oldObject, String newObject, String ref, Set<String> capabilities, int packOffset) {
        public Command {
            if (!validObject(oldObject)
                    || !validObject(newObject)
                    || oldObject.equals(newObject)
                    || !validRef(ref)
                    || capabilities == null
                    || !capabilities.contains("report-status")
                    || !CAPABILITIES.containsAll(capabilities)
                    || packOffset < 9
                    || packOffset > MAX_COMMAND_PACKET_BYTES + 4) {
                throw new IllegalArgumentException("Invalid receive-pack command metadata");
            }
            capabilities = Set.copyOf(capabilities);
        }
    }

    private static int length(final byte[] header) throws IOException {
        int result = 0;
        for (final var value : header) {
            final int digit;
            if (value >= '0' && value <= '9') {
                digit = value - '0';
            } else if (value >= 'a' && value <= 'f') {
                digit = value - 'a' + 10;
            } else if (value >= 'A' && value <= 'F') {
                digit = value - 'A' + 10;
            } else {
                throw denied();
            }
            result = (result << 4) | digit;
        }
        return result;
    }

    private static byte[] exact(final InputStream input, final int length) throws IOException {
        final var bytes = new byte[length];
        int offset = 0;
        while (offset < length) {
            final var count = input.read(bytes, offset, length - offset);
            if (count <= 0) {
                throw denied();
            }
            offset += count;
        }
        return bytes;
    }

    private static boolean validObject(final String value) {
        return value != null && OBJECT.matcher(value).matches() && !ZERO.equals(value);
    }

    private static boolean validRef(final String value) {
        return value != null && REF.matcher(value).matches() && !value.contains("//") && !value.endsWith("/");
    }

    private static IOException denied() {
        return new IOException("Unsupported single-ref receive-pack command");
    }
}
