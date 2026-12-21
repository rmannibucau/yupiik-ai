/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.Algorithm;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class BestieAccessCapabilitiesTest {
    private static final Pattern JWT_SEPARATOR = Pattern.compile("\\.");

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void configuredJwtAlgorithmIssuerAndLifetimes(final Algorithm algorithm) {
        final var clock = new MutableClock();
        final var start = clock.at;
        final var accessLifetime = Duration.ofMinutes(4);
        final var refreshLifetime = Duration.ofMinutes(10);
        final var configuration =
                new BestieJwtConfiguration("custom-issuer", algorithm, accessLifetime, refreshLifetime);
        final var sessions = new BestieJwtSessions<String>(
                clock,
                "listener",
                2,
                true,
                it -> true,
                it -> Map.of(),
                jwt -> jwt.claim("sub", String.class).orElseThrow(),
                configuration);
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var issued = sessions.issue("identity", "identity", Set.of("read"), Set.of());
            final var parts = JWT_SEPARATOR.split(issued.access());
            final var decoder = Base64.getUrlDecoder();
            assertEquals(
                    algorithm.name(),
                    mapper.fromBytes(Map.class, decoder.decode(parts[0])).get("alg"));
            final var claims = mapper.fromBytes(Map.class, decoder.decode(parts[1]));
            assertEquals("custom-issuer", claims.get("iss"));
            assertEquals("listener", claims.get("aud"));
            assertEquals(start.plus(accessLifetime).getEpochSecond(), ((Number) claims.get("exp")).longValue());
            final var access = sessions.access("Bearer " + issued.access());
            assertNotNull(access);
            assertEquals("identity", access.identity());
            assertEquals(List.of("read"), access.roles());
            final var signature = decoder.decode(parts[2]);
            signature[0] ^= 1;
            final var corruptedSignature =
                    Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
            assertNull(sessions.access("Bearer " + String.join(".", parts[0], parts[1], corruptedSignature)));

            clock.at = start.plus(accessLifetime.multipliedBy(2));
            assertNull(sessions.access("Bearer " + issued.access()));
            final var rotated = sessions.refresh("Bearer " + issued.refresh());
            assertNotNull(rotated);
            assertEquals(access, sessions.access("Bearer " + rotated.access()));
            final var rotatedClaims =
                    mapper.fromBytes(Map.class, decoder.decode(JWT_SEPARATOR.split(rotated.access())[1]));
            assertEquals(start.plus(refreshLifetime).getEpochSecond(), ((Number) rotatedClaims.get("exp")).longValue());

            clock.at = start.plus(refreshLifetime).plusSeconds(1);
            assertNull(sessions.access("Bearer " + rotated.access()));
            assertNull(sessions.refresh("Bearer " + rotated.refresh()));
        } finally {
            sessions.close();
        }
    }

    @Test
    void rotatingRefreshPreservesSessionAndScopeUntilFixedFamilyExpiry() {
        final var clock = new MutableClock();
        try (final var credentials = new BestieAccessCapabilities(clock, Set.of("manage", "configure"));
                final var other = new BestieAccessCapabilities(clock, Set.of("manage", "configure"));
                final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var issued = credentials.exchange(credentials.createConfigurationPairing());
            final var authorization = "Bearer " + issued.accessCapability();
            final var sid = credentials.sessionId(authorization);
            assertNotNull(sid);
            final var parts = JWT_SEPARATOR.split(issued.accessCapability());
            final var decoder = Base64.getUrlDecoder();
            assertEquals(
                    "RS256",
                    mapper.fromBytes(Map.class, decoder.decode(parts[0])).get("alg"));
            final var claims = mapper.fromBytes(Map.class, decoder.decode(parts[1]));
            assertEquals(sid, claims.get("sid"));
            assertEquals("local-owner", claims.get("sub"));
            assertEquals("bestie", claims.get("iss"));
            assertEquals("bestie-management", claims.get("aud"));
            assertEquals(List.of("manage"), claims.get("roles"));
            assertEquals(clock.at.plusSeconds(3600).getEpochSecond(), ((Number) claims.get("exp")).longValue());
            assertFalse(credentials.permits(authorization, "configure"));
            assertNull(other.sessionId(authorization));
            assertNull(other.refresh("Bearer " + issued.refreshToken()));

            clock.at = clock.at.plusSeconds(3601);
            assertNull(credentials.sessionId(authorization));
            final var rotated = credentials.refresh("Bearer " + issued.refreshToken());
            assertNotNull(rotated);
            assertNotNull(credentials.refresh("Bearer " + issued.refreshToken()));
            assertNotEquals(issued.refreshToken(), rotated.refreshToken());
            assertNull(credentials.sessionId("Bearer " + issued.refreshToken()));
            assertNull(credentials.refresh(authorization));
            assertEquals(sid, credentials.sessionId("Bearer " + rotated.accessCapability()));
            assertEquals(sid, credentials.sessionId("Bearer " + rotated.configurationCapability()));
            assertFalse(credentials.permits("Bearer " + rotated.configurationCapability(), "manage"));
            assertTrue(credentials.permits("Bearer " + rotated.configurationCapability(), "configure"));

            clock.at = clock.at.plusSeconds(6 * 86400 + 23 * 3600 - 2);
            final var last = credentials.refresh("Bearer " + rotated.refreshToken());
            assertNotNull(last);
            clock.at = clock.at.plusSeconds(1);
            for (final var jwt : List.of(last.accessCapability(), last.configurationCapability())) {
                final var payload =
                        mapper.fromBytes(Map.class, decoder.decode(JWT_SEPARATOR.split(jwt)[1]));
                assertEquals(clock.at.getEpochSecond(), ((Number) payload.get("exp")).longValue());
            }
            clock.at = clock.at.plusSeconds(1);
            assertNull(credentials.refresh("Bearer " + last.refreshToken()));
            assertNull(credentials.sessionId("Bearer " + last.accessCapability()));
        }
    }

    @Test
    void concurrentRefreshHasExactlyOneWinner() throws Exception {
        try (final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"), statefulJwt());
                final var workers = Executors.newFixedThreadPool(2)) {
            final var issued = credentials.exchange(credentials.createPairing());
            final var authorization = "Bearer " + issued.refreshToken();
            final Callable<BestieAccessCapabilities.Paired> refresh = () -> credentials.refresh(authorization);
            final var results = workers.invokeAll(List.of(refresh, refresh));
            final var first = results.getFirst().get();
            final var second = results.getLast().get();
            assertTrue((first == null) != (second == null));
            final var winner = first == null ? second : first;
            assertTrue(credentials.revokeRefresh("Bearer " + winner.refreshToken()));
            assertNull(credentials.sessionId("Bearer " + winner.accessCapability()));
        }
    }

    @Test
    void standaloneReportPairingIsSeparateAndNotRenewable() {
        final var clock = Clock.systemUTC();
        try (final var viewer = new BestieAccessCapabilities(clock, Set.of("reports.read"), false);
                final var management = new BestieAccessCapabilities(clock, Set.of("manage"))) {
            final var issued = viewer.exchange(viewer.createPairing());
            assertNull(issued.refreshToken());
            assertTrue(viewer.permits("Bearer " + issued.accessCapability(), "reports.read"));
            assertNull(management.sessionId("Bearer " + issued.accessCapability()));
        }
    }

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
            assertTrue(capabilities.permits("Bearer " + access, "read"), "Stateless logout only clears the browser");
        }
    }

    @Test
    void expiredPairingIsRemovedAndFusionChecksAccessExpiry() {
        final var clock = new MutableClock();
        try (final var capabilities = new BestieAccessCapabilities(clock, Set.of("read"))) {
            final var pairing = capabilities.createPairing();
            clock.at = clock.at.plus(BestieAccessCapabilities.PAIRING_LIFETIME);
            assertThrows(SecurityException.class, () -> capabilities.pair(pairing));
            clock.at = clock.at.minusSeconds(300);
            assertThrows(SecurityException.class, () -> capabilities.pair(pairing));
            final var access = capabilities.pair(capabilities.createPairing());
            clock.at = clock.at.plusSeconds(300).plus(new BestieJwtConfiguration().accessLifetime());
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
