/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Narrow classic upload-pack acquisition. Authentication and source freshness belong to the transport.
 * No delta, sideband, thin-pack, shallow, negotiation or retry compatibility is inferred.
 */
public final class GitFetchProtocol {
    private static final Pattern OBJECT = Pattern.compile("[a-f0-9]{40}");

    private GitFetchProtocol() {}

    public static byte[] request(final String object) {
        requireObject(object);
        final var want = ("want " + object + '\n').getBytes(US_ASCII);
        final var output = new ByteArrayOutputStream();
        output.writeBytes(String.format(Locale.ROOT, "%04x", want.length + 4).getBytes(US_ASCII));
        output.writeBytes(want);
        output.writeBytes("00000009done\n".getBytes(US_ASCII));
        return output.toByteArray();
    }

    /** Strict complete response: NAK followed by exactly one bounded self-contained pack. */
    public static Result response(
            final String wantedCommit, final byte[] response, final GitPackPreflight.Limits limits) throws IOException {
        return response(wantedCommit, response, limits, () -> false);
    }

    public static Result response(
            final String wantedCommit,
            final byte[] response,
            final GitPackPreflight.Limits limits,
            final BooleanSupplier cancelled)
            throws IOException {
        requireObject(wantedCommit);
        if (limits == null
                || response == null
                || response.length < 40
                || response.length > limits.packBytes() + 8
                || !Arrays.equals(Arrays.copyOf(response, 8), "0008NAK\n".getBytes(US_ASCII))) {
            throw new IOException("Unsupported bounded Git fetch response");
        }
        final var deadline = System.nanoTime() + limits.timeout().toNanos();
        check(deadline, cancelled);
        final var pack = Arrays.copyOfRange(response, 8, response.length);
        final var checked = GitPackPreflight.inspect(pack, limits);
        int offset = 12;
        byte[] commit = null;
        // Preflight has established exact framing and bounded sizes for every non-delta object.
        for (final var object : checked.objects()) {
            check(deadline, cancelled);
            int header;
            do {
                header = Byte.toUnsignedInt(pack[offset++]);
            } while ((header & 128) != 0);
            final var inflater = new Inflater();
            try {
                inflater.setInput(pack, offset, pack.length - 20 - offset);
                final var bytes = new byte[object.bytes()];
                int count = 0;
                while (!inflater.finished()) {
                    check(deadline, cancelled);
                    final var read = inflater.inflate(bytes, count, bytes.length - count);
                    count += read;
                    if (read == 0 && !inflater.finished()) {
                        // Empty objects need one byte of output space to consume the zlib trailer.
                        if (count == bytes.length && inflater.inflate(new byte[1]) == 0 && inflater.finished()) {
                            break;
                        }
                        throw new IOException("Invalid fetched object inflation");
                    }
                }
                offset += Math.toIntExact(inflater.getBytesRead());
                if (object.oid().equals(wantedCommit)) {
                    if (!"commit".equals(object.type()) || bytes.length > 65536) {
                        throw new IOException("Fetched identity is not a bounded commit");
                    }
                    commit = bytes;
                }
            } catch (final DataFormatException | ArithmeticException error) {
                throw new IOException("Invalid fetched object", error);
            } finally {
                inflater.end();
            }
        }
        if (commit == null) {
            throw new IOException("Requested commit absent from fetched pack");
        }
        return new Result(pack, commit);
    }

    private static void check(final long deadline, final BooleanSupplier cancelled) throws IOException {
        if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new IOException("Git fetch decoding deadline or cancellation");
        }
    }

    public static final class Result {
        private final byte[] pack;
        private final byte[] commit;

        private Result(final byte[] pack, final byte[] commit) {
            this.pack = pack.clone();
            this.commit = commit.clone();
        }

        public byte[] pack() {
            return pack.clone();
        }

        public byte[] commit() {
            return commit.clone();
        }
    }

    private static void requireObject(final String value) {
        if (value == null || !OBJECT.matcher(value).matches() || value.equals("0".repeat(40))) {
            throw new IllegalArgumentException("Exact nonzero SHA-1 object required");
        }
    }
}
