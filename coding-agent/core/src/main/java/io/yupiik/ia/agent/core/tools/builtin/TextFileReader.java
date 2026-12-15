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
package io.yupiik.ia.agent.core.tools.builtin;

import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;

/** Opens text files after the calling tool has checked access. */
final class TextFileReader {
    static final String CHARSET_DESCRIPTION =
            "Optional character encoding (e.g. windows-1252); otherwise detect a Unicode BOM or use strict UTF-8.";

    private TextFileReader() {}

    static Charset charset(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return Charset.forName(name.strip());
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid or unsupported charset: " + name, e);
        }
    }

    static BufferedReader open(final Path path, final Charset requested) throws IOException {
        final var input = new PushbackInputStream(Files.newInputStream(path), 4);
        try {
            final var prefix = input.readNBytes(4);
            final var bom = detectBom(prefix);
            var charset = requested == null ? UTF_8 : requested;
            var skip = 0;
            if (bom != null && bom.accepts(requested)) {
                charset = bom.charset();
                skip = bom.length();
            }
            input.unread(prefix, skip, prefix.length - skip);
            // A new decoder reports malformed/unmappable input instead of replacing it.
            return new BufferedReader(new InputStreamReader(input, charset.newDecoder()));
        } catch (final IOException | RuntimeException e) {
            try {
                input.close();
            } catch (final IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    static String errorMessage(final IOException error) {
        if (error instanceof CharacterCodingException) {
            return "Cannot decode text. Specify the file's encoding with `charset` (e.g. `windows-1252`).";
        }
        return error.getMessage();
    }

    private static Bom detectBom(final byte[] bytes) {
        // Check UTF-32 before UTF-16: the two little-endian BOMs share their first two bytes.
        if (startsWith(bytes, 0x00, 0x00, 0xfe, 0xff)) {
            return new Bom(Charset.forName("UTF-32BE"), "UTF-32", 4);
        }
        if (startsWith(bytes, 0xff, 0xfe, 0x00, 0x00)) {
            return new Bom(Charset.forName("UTF-32LE"), "UTF-32", 4);
        }
        if (startsWith(bytes, 0xef, 0xbb, 0xbf)) {
            return new Bom(UTF_8, null, 3);
        }
        if (startsWith(bytes, 0xfe, 0xff)) {
            return new Bom(UTF_16BE, UTF_16.name(), 2);
        }
        if (startsWith(bytes, 0xff, 0xfe)) {
            return new Bom(UTF_16LE, UTF_16.name(), 2);
        }
        return null;
    }

    private static boolean startsWith(final byte[] bytes, final int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (var i = 0; i < prefix.length; i++) {
            if (Byte.toUnsignedInt(bytes[i]) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private record Bom(Charset charset, String family, int length) {
        private boolean accepts(final Charset requested) {
            return requested == null
                    || charset.equals(requested)
                    || requested.name().equals(family);
        }
    }
}
