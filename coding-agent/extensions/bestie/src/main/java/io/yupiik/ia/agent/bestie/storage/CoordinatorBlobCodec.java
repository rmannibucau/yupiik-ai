/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Private physical format, independent of the JSON envelope version and journal format. */
final class CoordinatorBlobCodec {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_REFERENCES = 32_768;
    static final int REFERENCE_BYTES = 2 * Integer.BYTES + 32;
    private static final long MAGIC_V1 = 0x8942535443504B01L;
    private static final int HEADER_BYTES = Long.BYTES + 2 * Integer.BYTES;
    private static final HexFormat HEX = HexFormat.of();

    private CoordinatorBlobCodec() {}

    // Big endian: magic/version, logical size, reference count, (offset, length, SHA-256)*,
    // then one exact zlib stream over all bytes outside those ordered, disjoint ranges.
    static byte[] encode(final byte[] raw, final List<Reference> references, final int budget) {
        final var headerSize = HEADER_BYTES + references.size() * REFERENCE_BYTES;
        if (headerSize >= budget) {
            return null;
        }
        var residualSize = raw.length;
        for (final var reference : references) {
            residualSize -= reference.length();
        }
        final var residual = references.isEmpty() ? raw : new byte[residualSize];
        var logicalOffset = 0;
        var residualOffset = 0;
        for (final var reference : references) {
            final var gap = reference.offset() - logicalOffset;
            System.arraycopy(raw, logicalOffset, residual, residualOffset, gap);
            logicalOffset = reference.offset() + reference.length();
            residualOffset += gap;
        }
        if (!references.isEmpty()) {
            System.arraycopy(raw, logicalOffset, residual, residualOffset, raw.length - logicalOffset);
        }
        final var compressed = compress(residual, budget - headerSize);
        if (compressed == null) {
            return null;
        }
        final var encoded = ByteBuffer.allocate(headerSize + compressed.length);
        encoded.putLong(MAGIC_V1).putInt(raw.length).putInt(references.size());
        for (final var reference : references) {
            encoded.putInt(reference.offset()).putInt(reference.length()).put(HEX.parseHex(reference.digest()));
        }
        return encoded.put(compressed).array();
    }

    static byte[] decode(final byte[] encoded, final PartReader reader) throws IOException {
        final var frame = frame(encoded);
        final var references = frame.references();
        final var residual = inflate(encoded, frame.payloadOffset(), frame.residualSize());
        if (references.isEmpty()) {
            return residual;
        }
        final var raw = new byte[frame.size()];
        final var copied = new HashMap<String, Reference>();
        var logicalOffset = 0;
        var residualOffset = 0;
        for (final var reference : references) {
            final var gap = reference.offset() - logicalOffset;
            System.arraycopy(residual, residualOffset, raw, logicalOffset, gap);
            final var previous = copied.putIfAbsent(reference.digest(), reference);
            if (previous == null) {
                final var part = reader.read(reference.digest(), reference.length());
                System.arraycopy(part, 0, raw, reference.offset(), reference.length());
            } else {
                if (previous.length() != reference.length()) {
                    throw invalid();
                }
                System.arraycopy(raw, previous.offset(), raw, reference.offset(), reference.length());
            }
            logicalOffset = reference.offset() + reference.length();
            residualOffset += gap;
        }
        System.arraycopy(residual, residualOffset, raw, logicalOffset, frame.size() - logicalOffset);
        return raw;
    }

    // Unverified hints: valid only for ruling out deletions, never for authorizing them.
    static List<Reference> possibleReferences(final String hash, final byte[] stored) throws IOException {
        if (stored.length < Long.BYTES
                || ByteBuffer.wrap(stored).getLong() != MAGIC_V1
                || digest(stored).equals(hash)) {
            return List.of();
        }
        return frame(stored).references();
    }

    private static Frame frame(final byte[] encoded) throws IOException {
        final var input = ByteBuffer.wrap(encoded);
        if (input.remaining() < HEADER_BYTES || input.getLong() != MAGIC_V1) {
            throw invalid();
        }
        final var size = input.getInt();
        final var count = input.getInt();
        if (size <= encoded.length
                || size > MAX_BYTES
                || count < 0
                || count > MAX_REFERENCES
                || count > input.remaining() / REFERENCE_BYTES) {
            throw invalid();
        }
        final var references = new ArrayList<Reference>(count);
        final var hash = new byte[32];
        var residualSize = size;
        var end = 0;
        for (int i = 0; i < count; i++) {
            final var offset = input.getInt();
            final var length = input.getInt();
            if (offset < end || offset > size || length <= 0 || length > size - offset) {
                throw invalid();
            }
            input.get(hash);
            references.add(new Reference(offset, length, HEX.formatHex(hash)));
            end = offset + length;
            residualSize -= length;
        }
        return new Frame(size, residualSize, input.position(), references);
    }

    // A part is either its literal bytes or a strictly smaller zlib stream; the reference
    // supplies its exact expanded length. Both representations must hash to the part name.
    static byte[] decodePart(final String digest, final int size, final byte[] stored) throws IOException {
        if (stored.length > size) {
            throw invalid();
        }
        final var raw = stored.length == size ? stored : inflate(stored, 0, size);
        verify(digest, raw);
        return raw;
    }

    static byte[] compress(final byte[] raw, final int limit) {
        if (limit <= 0) {
            return null;
        }
        final var deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(raw);
            deflater.finish();
            final var output = new ByteArrayOutputStream(Math.min(limit, 8192));
            final var chunk = new byte[8192];
            while (!deflater.finished()) {
                final var written = deflater.deflate(chunk);
                if (written > limit - output.size()) {
                    return null;
                }
                output.write(chunk, 0, written);
            }
            return output.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflate(final byte[] bytes, final int start, final int size) throws IOException {
        final var inflater = new Inflater();
        try {
            inflater.setInput(bytes, start, bytes.length - start);
            final var raw = new byte[size];
            final var overflow = new byte[1];
            var offset = 0;
            while (!inflater.finished()) {
                final var full = offset == size;
                final var read = full ? inflater.inflate(overflow) : inflater.inflate(raw, offset, size - offset);
                if ((full && read != 0) || (read == 0 && !inflater.finished())) {
                    throw invalid();
                }
                offset += read;
            }
            if (offset != size || inflater.getRemaining() != 0) {
                throw invalid();
            }
            return raw;
        } catch (final DataFormatException failure) {
            throw new IOException("Invalid coordinator blob compression", failure);
        } finally {
            inflater.end();
        }
    }

    static String digest(final byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static void verify(final String digest, final byte[] bytes) throws IOException {
        if (!digest.equals(digest(bytes))) {
            throw new IOException("Coordinator blob digest mismatch");
        }
    }

    private static IOException invalid() {
        return new IOException("Invalid coordinator blob representation");
    }

    record Reference(int offset, int length, String digest) {}

    private record Frame(int size, int residualSize, int payloadOffset, List<Reference> references) {}

    @FunctionalInterface
    interface PartReader {
        byte[] read(String digest, int length) throws IOException;
    }
}
