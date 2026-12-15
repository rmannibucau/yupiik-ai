/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Reads only an explicitly configured systemd LoadCredentialEncrypted delivery path.
 * systemd decrypts the credential; this class cannot attest its encrypted provenance.
 * No environment lookup, trimming, newline stripping, prompt or alternative source.
 */
public final class SystemdCredentialUnlock implements VaultUnlock {
    public static final int MAX_BYTES = 4096;
    private final Path credential;

    public SystemdCredentialUnlock(final Path credential) {
        this.credential = Objects.requireNonNull(credential);
        if (!credential.isAbsolute() || !credential.equals(credential.normalize())) {
            throw new IllegalArgumentException("Expected absolute normalized credential path");
        }
    }

    @Override
    public CompletionStage<char[]> acquire(final Policy policy, final Purpose purpose) {
        byte[] bytes = null;
        try {
            bytes = VaultFiles.credential(credential, MAX_BYTES);
            final var decoder = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            // Own the output even when decoding fails after a valid password prefix.
            // The convenience decode method hides that partially filled buffer on failure.
            final var decoded = CharBuffer.allocate(bytes.length);
            try {
                if (!decoder.decode(ByteBuffer.wrap(bytes), decoded, true).isUnderflow()
                        || !decoder.flush(decoded).isUnderflow()) {
                    throw new SecurityException("Invalid credential encoding");
                }
                decoded.flip();
                if (!decoded.hasRemaining()) {
                    throw new SecurityException("Empty credential");
                }
                final var password = new char[decoded.remaining()];
                decoded.get(password);
                return CompletableFuture.completedFuture(password);
            } finally {
                Arrays.fill(decoded.array(), '\0');
            }
        } catch (final Exception failure) {
            return CompletableFuture.failedFuture(new SecurityException("Systemd credential unavailable"));
        } finally {
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }
}
