/*
 * Copyright (c) 2026 - present, Yupiik SAS, all rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.gitproxy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Bounded, local-only PACK-v2 resource preflight. Supports complete non-delta objects only;
 * OFS_DELTA and REF_DELTA (including thin packs) are deliberately unsupported.
 * No object bodies are retained, written into a repository, or supplied to native Git here.
 *
 * <p>This establishes framing, compressed checksum and bounded inflation, not Git object semantics,
 * SHA-1 collision safety, reachability, candidate policy, native process resource limits, or write
 * authority. Every object, including unreferenced objects, consumes the same bounds. Native Git
 * integrity/collision checks and an exact candidate closure check remain mandatory before use.
 * The caller must prevent concurrent mutation of its input during the initial defensive copy.
 */
public final class GitPackPreflight {
    private GitPackPreflight() {}

    public record Limits(int packBytes, int objects, int objectBytes, int expandedBytes, Duration timeout) {
        public Limits {
            if (packBytes < 32
                    || packBytes > 16 * 1024 * 1024
                    || objects < 1
                    || objects > 4096
                    || objectBytes < 1
                    || objectBytes > 16 * 1024 * 1024
                    || expandedBytes < 1
                    || expandedBytes > 64 * 1024 * 1024
                    || timeout == null
                    || timeout.isZero()
                    || timeout.isNegative()
                    || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
                throw new IllegalArgumentException("Invalid pack preflight bounds");
            }
        }
    }

    /** Object names are observations only, not evidence that native Git accepts their contents. */
    public record ObjectEntry(String oid, String type, int bytes) {}

    public record Result(String packChecksum, List<ObjectEntry> objects, int expandedBytes) {
        public Result {
            objects = List.copyOf(objects);
        }
    }

    public static Result inspect(final byte[] input, final Limits limits) throws IOException {
        if (input == null || limits == null || input.length < 32 || input.length > limits.packBytes()) {
            throw new IOException("Pack size outside admitted bounds");
        }
        final var deadline = System.nanoTime() + limits.timeout().toNanos();
        final var pack = input.clone();
        final var buffer = new byte[8192];
        try {
            check(deadline);
            if (pack[0] != 'P' || pack[1] != 'A' || pack[2] != 'C' || pack[3] != 'K' || unsignedInt(pack, 4) != 2) {
                throw new IOException("Only PACK version 2 is supported");
            }
            final var count = unsignedInt(pack, 8);
            if (count < 1 || count > limits.objects()) {
                throw new IOException("Pack object count outside admitted bounds");
            }
            final var trailer = pack.length - 20;
            final var digest = sha1();
            digest.update(pack, 0, trailer);
            final var checksum = digest.digest();
            if (!MessageDigest.isEqual(checksum, Arrays.copyOfRange(pack, trailer, pack.length))) {
                throw new IOException("Pack checksum mismatch");
            }
            check(deadline);
            final var objects = new ArrayList<ObjectEntry>();
            final var names = new HashSet<String>();
            int offset = 12;
            int expanded = 0;
            for (int object = 0; object < count; object++) {
                check(deadline);
                if (offset >= trailer) {
                    throw new IOException("Truncated pack object header");
                }
                int next = Byte.toUnsignedInt(pack[offset++]);
                final var type =
                        switch ((next >>> 4) & 7) {
                            case 1 -> "commit";
                            case 2 -> "tree";
                            case 3 -> "blob";
                            case 4 -> "tag";
                            default -> throw new IOException("Delta and reserved pack object types are unsupported");
                        };
                long size = next & 15;
                int shift = 4;
                while ((next & 128) != 0) {
                    if (offset >= trailer || shift > 25) {
                        throw new IOException("Truncated or oversized pack object header");
                    }
                    next = Byte.toUnsignedInt(pack[offset++]);
                    size |= (long) (next & 127) << shift;
                    shift += 7;
                    if ((next & 128) == 0 && (next & 127) == 0) {
                        throw new IOException("Noncanonical pack object size");
                    }
                }
                if (size > limits.objectBytes() || size > limits.expandedBytes() - expanded) {
                    throw new IOException("Expanded pack size outside admitted bounds");
                }
                digest.reset();
                digest.update((type + " " + size + '\0').getBytes(StandardCharsets.US_ASCII));
                final var inflater = new Inflater();
                int actual = 0;
                try {
                    inflater.setInput(pack, offset, trailer - offset);
                    while (!inflater.finished()) {
                        check(deadline);
                        final var read = inflater.inflate(buffer);
                        if (read > size - actual) {
                            throw new IOException("Inflation exceeds declared object size");
                        }
                        actual += read;
                        digest.update(buffer, 0, read);
                        if (read == 0 && !inflater.finished()) {
                            throw new IOException("Incomplete or unsupported zlib stream");
                        }
                    }
                    if (actual != size || inflater.getBytesRead() == 0) {
                        throw new IOException("Inflated object size mismatch");
                    }
                    offset += Math.toIntExact(inflater.getBytesRead());
                } catch (final DataFormatException failure) {
                    throw new IOException("Invalid compressed pack object");
                } finally {
                    inflater.end();
                }
                final var oid = HexFormat.of().formatHex(digest.digest());
                if (!names.add(oid)) {
                    throw new IOException("Duplicate pack object");
                }
                expanded += actual;
                objects.add(new ObjectEntry(oid, type, actual));
            }
            if (offset != trailer) {
                throw new IOException("Trailing pack data or object-count mismatch");
            }
            check(deadline);
            return new Result(HexFormat.of().formatHex(checksum), objects, expanded);
        } finally {
            Arrays.fill(pack, (byte) 0);
            Arrays.fill(buffer, (byte) 0);
        }
    }

    private static long unsignedInt(final byte[] bytes, final int offset) {
        return ((long) Byte.toUnsignedInt(bytes[offset]) << 24)
                | ((long) Byte.toUnsignedInt(bytes[offset + 1]) << 16)
                | ((long) Byte.toUnsignedInt(bytes[offset + 2]) << 8)
                | Byte.toUnsignedInt(bytes[offset + 3]);
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (final NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Required SHA-1 unavailable", unavailable);
        }
    }

    private static void check(final long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0) {
            throw new IOException("Pack preflight interrupted or expired");
        }
    }
}
