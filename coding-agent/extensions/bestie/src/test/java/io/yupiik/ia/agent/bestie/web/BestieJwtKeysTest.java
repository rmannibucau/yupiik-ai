/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJwtKeysTest {
    @TempDir
    Path directory;

    @Test
    void loadsConfiguredKeyAndDerivesItsPublicKey() throws Exception {
        final var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final var expected = generator.generateKeyPair();
        final var path = Files.writeString(directory.resolve("rsa.pem"), pem(expected.getPrivate()));

        final var actual = BestieJwtKeys.load(configuration(path));
        assertArrayEquals(
                expected.getPrivate().getEncoded(), actual.getPrivate().getEncoded());
        assertArrayEquals(expected.getPublic().getEncoded(), actual.getPublic().getEncoded());
    }

    @Test
    void configuredKeyRestoresStatelessSessionWithoutCrossingListeners() throws Exception {
        final var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final var config = configuration(Files.writeString(
                directory.resolve("session.pem"),
                pem(generator.generateKeyPair().getPrivate())));
        final var clock = Clock.systemUTC();
        final var scope = Set.of("manage", "configure");
        final BestieAccessCapabilities.Paired issued;
        final String sid;
        try (final var first = new BestieAccessCapabilities(clock, scope, config)) {
            issued = first.exchange(first.createConfigurationPairing());
            sid = first.sessionId("Bearer " + issued.accessCapability());
        }
        try (final var next = new BestieAccessCapabilities(clock, scope, config);
                final var viewer = new BestieAccessCapabilities(clock, scope, false, config)) {
            assertTrue(next.permits("Bearer " + issued.accessCapability(), "manage"));
            final var renewed = next.refresh("Bearer " + issued.refreshToken());
            assertEquals(sid, next.sessionId("Bearer " + renewed.accessCapability()));
            assertTrue(next.permits("Bearer " + renewed.configurationCapability(), "configure"));
            assertNull(viewer.sessionId("Bearer " + renewed.accessCapability()));
        }
    }

    @Test
    void generatesFresh2048BitRsaKeysWhenUnconfigured() {
        final var configuration = new BestieJwtConfiguration();
        final var first = assertInstanceOf(
                RSAPublicKey.class, BestieJwtKeys.load(configuration).getPublic());
        final var second = assertInstanceOf(
                RSAPublicKey.class, BestieJwtKeys.load(configuration).getPublic());
        assertEquals(2048, first.getModulus().bitLength());
        assertEquals(2048, second.getModulus().bitLength());
        assertNotEquals(first.getModulus(), second.getModulus());
    }

    @Test
    void rejectsUnusableConfiguredKeysWithoutFallingBack() throws Exception {
        final var ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        final var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(1024);
        final var malformed = Files.writeString(directory.resolve("malformed.pem"), "not a private key");
        final var nonRsa = Files.writeString(
                directory.resolve("ec.pem"), pem(ec.generateKeyPair().getPrivate()));
        final var weak = Files.writeString(
                directory.resolve("weak.pem"), pem(rsa.generateKeyPair().getPrivate()));

        for (final var path : List.of(directory.resolve("missing.pem"), directory, malformed, nonRsa, weak)) {
            final var error =
                    assertThrows(IllegalArgumentException.class, () -> BestieJwtKeys.load(configuration(path)));
            assertTrue(error.getMessage().contains("bestie.jwt.privateKeyFile"));
            assertNull(error.getCause());
        }
    }

    private static BestieJwtConfiguration configuration(final Path path) {
        final var defaults = new BestieJwtConfiguration();
        return new BestieJwtConfiguration(
                defaults.issuer(),
                defaults.algorithm(),
                defaults.accessLifetime(),
                defaults.refreshLifetime(),
                defaults.stateless(),
                path.toString());
    }

    private static String pem(final PrivateKey key) {
        final var fence = "-".repeat(5);
        final var label = " PRIVATE" + " KEY";
        return fence + "BEGIN" + label + fence + '\n'
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(key.getEncoded()) + '\n'
                + fence + "END" + label + fence + '\n';
    }
}
