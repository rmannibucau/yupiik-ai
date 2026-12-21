/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.fusion.jwt.PrivateKeyLoader;
import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.logging.Logger;

final class BestieJwtKeys {
    private static final Logger LOGGER = Logger.getLogger(BestieJwtKeys.class.getName());
    private static final int RSA_KEY_BITS = 2048;

    private BestieJwtKeys() {}

    static KeyPair load(final BestieJwtConfiguration configuration) {
        if (configuration.privateKeyFile().isEmpty()) {
            try {
                final var generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(RSA_KEY_BITS);
                final var pair = generator.generateKeyPair();
                LOGGER.warning("bestie.jwt.privateKeyFile is empty; using an ephemeral RSA signing key");
                return pair;
            } catch (final GeneralSecurityException unavailable) {
                throw new IllegalStateException("Unable to generate an ephemeral Bestie JWT signing key", unavailable);
            }
        }

        try {
            final var path = Path.of(configuration.privateKeyFile());
            if (Files.isRegularFile(path)
                    && new PrivateKeyLoader().loadPrivateKey(Files.readString(path)) instanceof RSAPrivateCrtKey key
                    && key.getModulus().bitLength() >= RSA_KEY_BITS) {
                final var publicKey = KeyFactory.getInstance("RSA")
                        .generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
                return new KeyPair(publicKey, key);
            }
        } catch (final IOException | GeneralSecurityException | RuntimeException invalid) {
            // Loader exceptions can include the private key contents. Do not retain them as causes.
        }
        throw new IllegalArgumentException(
                "bestie.jwt.privateKeyFile must point to a readable RSA private key of at least " + RSA_KEY_BITS
                        + " bits");
    }
}
