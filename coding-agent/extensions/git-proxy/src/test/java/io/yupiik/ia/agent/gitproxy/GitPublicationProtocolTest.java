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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitPublicationProtocolTest {
    private static final String REF = "refs/heads/topic";

    @Test
    void acceptsOnlyExactSingleRefAcknowledgmentAndEveryTruncationIsUncertain() {
        final var good = (packet("unpack ok\n") + packet("ok " + REF + '\n') + "0000").getBytes(US_ASCII);
        assertDoesNotThrow(() -> GitPublicationProtocol.requireAcknowledged(good, REF));
        for (int length = 0; length < good.length; length++) {
            final var truncated = Arrays.copyOf(good, length);
            assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(truncated, REF));
        }
        assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(null, REF));
        assertThrows(IOException.class, () -> GitPublicationProtocol.requireAcknowledged(new byte[4097], REF));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "unpack",
                "denied",
                "wrong-ref",
                "second-ref",
                "extra-flush",
                "trailing",
                "sideband",
                "delimiter",
                "response-end",
                "empty",
                "bad-hex",
                "extra-nul",
                "missing-lf",
                "status-v2"
            })
    void unsupportedOrUnsuccessfulRepliesNeverEstablishAcknowledgment(final String mutation) {
        final var unpack = packet("unpack ok\n");
        final var ok = packet("ok " + REF + '\n');
        final var response =
                switch (mutation) {
                    case "unpack" -> packet("unpack server-secret\n") + ok + "0000";
                    case "denied" -> unpack + packet("ng " + REF + " server-secret\n") + "0000";
                    case "wrong-ref" -> unpack + packet("ok refs/heads/other\n") + "0000";
                    case "second-ref" -> unpack + ok + ok + "0000";
                    case "extra-flush" -> unpack + ok + "00000000";
                    case "trailing" -> unpack + ok + "0000server-secret";
                    case "sideband" -> packet("\1unpack ok\n") + ok + "0000";
                    case "delimiter" -> unpack + ok + "0001";
                    case "response-end" -> unpack + ok + "0002";
                    case "empty" -> unpack + "0004" + ok + "0000";
                    case "bad-hex" -> "zzzz" + unpack + ok + "0000";
                    case "extra-nul" -> unpack + packet("ok " + REF + "\0\n") + "0000";
                    case "missing-lf" -> packet("unpack ok") + ok + "0000";
                    case "status-v2" -> unpack + ok + packet("option old-oid " + "a".repeat(40) + '\n') + "0000";
                    default -> throw new IllegalArgumentException(mutation);
                };
        final var failure = assertThrows(
                IOException.class, () -> GitPublicationProtocol.requireAcknowledged(response.getBytes(US_ASCII), REF));
        assertEquals("Publication acknowledgment unavailable; reconcile independently", failure.getMessage());
        assertFalse(failure.toString().contains("server-secret"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "refs/tags/topic",
                "refs/heads/",
                "refs/heads/a//b",
                "refs/heads/a\n",
                "HEAD",
                "refs/heads/a.lock"
            })
    void invalidRefsCannotSelectAStatus(final String ref) {
        assertThrows(
                IllegalArgumentException.class,
                () -> GitPublicationProtocol.requireAcknowledged("0000".getBytes(US_ASCII), ref));
    }

    private static String packet(final String payload) {
        return String.format(Locale.ROOT, "%04x", payload.getBytes(US_ASCII).length + 4) + payload;
    }
}
