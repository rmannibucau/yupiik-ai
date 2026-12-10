/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class BestieAccessCapabilitiesTest {
    @Test
    void pairingIsSingleUseAndCannotWidenInstanceCeiling() {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("read"))) {
            final var pairing = capabilities.createPairing();
            assertFalse(capabilities.permits("Bearer " + pairing, "read"));
            final var access = capabilities.pair(pairing);
            assertThrows(SecurityException.class, () -> capabilities.pair(pairing));
            assertTrue(capabilities.permits("Bearer " + access, "read"));
            assertFalse(capabilities.permits("Bearer " + access, "write"));
            assertFalse(capabilities.permits(access, "read"));
            capabilities.revoke("Bearer " + access);
            assertFalse(capabilities.permits("Bearer " + access, "read"));
        }
    }

    @Test
    void expirationAndClockRollbackDoNotReviveCredentials() {
        final var clock = new MutableClock();
        try (final var capabilities = new BestieAccessCapabilities(clock, Set.of("read"))) {
            final var pairing = capabilities.createPairing();
            clock.at = clock.at.plus(BestieAccessCapabilities.PAIRING_LIFETIME);
            assertThrows(SecurityException.class, () -> capabilities.pair(pairing));
            clock.at = clock.at.minusSeconds(300);
            assertThrows(SecurityException.class, () -> capabilities.pair(pairing));
            final var access = capabilities.pair(capabilities.createPairing());
            clock.at = clock.at.plusSeconds(300).plus(BestieAccessCapabilities.ACCESS_LIFETIME);
            assertFalse(capabilities.permits("Bearer " + access, "read"));
            clock.at = Instant.EPOCH;
            assertFalse(capabilities.permits("Bearer " + access, "read"));
        }
    }

    @Test
    void concurrentPairingConsumesExactlyOnceAndShutdownRevokesAccess() throws Exception {
        final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("read"));
        final var pairing = capabilities.createPairing();
        final Callable<String> pair = () -> {
            try {
                return capabilities.pair(pairing);
            } catch (final SecurityException denied) {
                return null;
            }
        };
        String issued = null;
        try (final var workers = Executors.newFixedThreadPool(2)) {
            for (final var result : workers.invokeAll(List.of(pair, pair))) {
                final var value = result.get();
                if (value != null) {
                    assertNull(issued);
                    issued = value;
                }
            }
        }
        assertNotNull(issued);
        capabilities.close();
        assertFalse(capabilities.permits("Bearer " + issued, "read"));
        assertThrows(IllegalStateException.class, capabilities::createPairing);
    }

    @Test
    void pairingRecordsAreBounded() {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("read"))) {
            for (var i = 0; i < 32; i++) {
                capabilities.createPairing();
            }
            assertThrows(IllegalStateException.class, capabilities::createPairing);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant at = Instant.parse("2026-11-26T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return at;
        }
    }
}
