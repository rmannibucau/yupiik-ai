/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.fusion.jwt.Jwt;
import io.yupiik.fusion.jwt.JwtSignerConfiguration;
import io.yupiik.fusion.jwt.JwtSignerFactory;
import io.yupiik.fusion.jwt.JwtValidatorConfiguration;
import io.yupiik.fusion.jwt.JwtValidatorFactory;
import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Signed credentials with optional listener-local state for immediate revocation. */
final class BestieJwtSessions<T> {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final Map<String, Grant<T>> grants;
    private final Function<T, Map<String, String>> identityClaims;
    private final Function<Jwt, T> identityReader;
    private final Clock clock;
    private final String audience;
    private final int capacity;
    private final boolean refreshable;
    private final Duration accessLifetime;
    private final Duration refreshLifetime;
    private final Predicate<T> live;
    private final Function<Map<String, Object>, String> signer;
    private final Function<String, Jwt> validator;
    private boolean closed;

    BestieJwtSessions(
            final Clock clock,
            final String audience,
            final int capacity,
            final boolean refreshable,
            final Predicate<T> live,
            final Function<T, Map<String, String>> identityClaims,
            final Function<Jwt, T> identityReader,
            final BestieJwtConfiguration configuration) {
        this.clock = clock;
        this.audience = audience;
        this.capacity = capacity;
        this.refreshable = refreshable;
        accessLifetime = configuration.accessLifetime();
        refreshLifetime = configuration.refreshLifetime();
        this.live = live;
        this.identityClaims = identityClaims;
        this.identityReader = identityReader;
        grants = configuration.stateless() ? null : new HashMap<>();
        final var keyPair = BestieJwtKeys.load(configuration);
        final var encoder = Base64.getEncoder();
        final var algorithm = configuration.algorithm().name();
        final var issuer = configuration.issuer();
        signer = new JwtSignerFactory(Optional.empty(), Optional.of(clock))
                .newJwtFactory(new JwtSignerConfiguration(
                        encoder.encodeToString(keyPair.getPrivate().getEncoded()),
                        algorithm,
                        issuer,
                        "local",
                        false,
                        0,
                        false,
                        false));
        validator = new JwtValidatorFactory(Optional.empty(), Optional.of(clock))
                .newValidator(new JwtValidatorConfiguration(
                        encoder.encodeToString(keyPair.getPublic().getEncoded()),
                        algorithm,
                        issuer,
                        0,
                        true,
                        true,
                        false,
                        false,
                        List.of()));
    }

    synchronized Issued<T> issue(
            final T identity, final String subject, final Set<String> roles, final Set<String> elevatedRoles) {
        if (closed) {
            throw new IllegalStateException("Bestie sessions are closed");
        }
        final var at = clock.instant();
        if (grants != null) {
            checkCapacity(at, elevatedRoles);
        }
        return mint(
                new Grant<>(
                        secret(),
                        identity,
                        subject,
                        roles.stream().sorted().toList(),
                        elevatedRoles.stream().sorted().toList(),
                        at.plus(refreshable ? refreshLifetime : accessLifetime),
                        null),
                at);
    }

    private void checkCapacity(final Instant at, final Set<String> elevatedRoles) {
        grants.values().removeIf(it -> !at.isBefore(it.expires));
        final var used = grants.values().stream()
                .mapToInt(it -> it.elevatedRoles.isEmpty() ? 1 : 2)
                .sum();
        if (used + (elevatedRoles.isEmpty() ? 1 : 2) > capacity) {
            throw new IllegalStateException("Bestie session limit reached");
        }
    }

    synchronized Issued<T> refresh(final String authorization) {
        final var grant = refreshGrant(authorization);
        return grant == null ? null : mint(grant, clock.instant());
    }

    synchronized boolean revokeRefresh(final String authorization) {
        final var grant = refreshGrant(authorization);
        return grant != null && (grants == null || grants.remove(grant.sid) != null);
    }

    synchronized Access<T> access(final String authorization) {
        final var grant = verified(authorization, false);
        return grant == null ? null : new Access<>(grant.sid, grant.identity, grant.roles);
    }

    private Grant<T> verified(final String authorization, final boolean refresh) {
        final var token = bearer(authorization);
        if (closed || token == null || token.length() > 4096) {
            return null;
        }
        try {
            final var jwt = validator.apply(token);
            final var sid = jwt.claim("sid", String.class).orElseThrow();
            if (!audience.equals(jwt.claim("aud", String.class).orElseThrow())
                    || !(refresh ? "refresh" : "access")
                            .equals(jwt.claim("purpose", String.class).orElseThrow())
                    || (grants != null && !grants.containsKey(sid))) {
                return null;
            }
            final var identity = identityReader.apply(jwt);
            if (!live.test(identity)) {
                return null;
            }
            return new Grant<>(
                    sid,
                    identity,
                    jwt.claim("sub", String.class).orElseThrow(),
                    roles(jwt, "roles"),
                    refresh ? roles(jwt, "elevatedRoles") : List.of(),
                    Instant.ofEpochSecond(
                            jwt.claim("exp", Number.class).orElseThrow().longValue()),
                    null);
        } catch (final RuntimeException invalid) {
            // Fusion errors can include the token.
            return null;
        }
    }

    private static List<String> roles(final Jwt jwt, final String name) {
        final List<?> values = jwt.claim(name, List.class).orElseThrow();
        return values.stream().map(String.class::cast).toList();
    }

    synchronized void revokeAccess(final String authorization) {
        final var access = grants == null ? null : access(authorization);
        if (access != null) {
            grants.remove(access.sid());
        }
    }

    synchronized void close() {
        closed = true;
        if (grants != null) {
            grants.clear();
        }
    }

    private Issued<T> mint(final Grant<T> grant, final Instant at) {
        final var expiry = Math.min(at.plus(accessLifetime).getEpochSecond(), grant.expires.getEpochSecond());
        final var access = sign(grant, grant.roles, expiry, false);
        final var elevated = grant.elevatedRoles.isEmpty() ? null : sign(grant, grant.elevatedRoles, expiry, false);
        if (grants == null) {
            final var renewal = refreshable ? sign(grant, grant.roles, grant.expires.getEpochSecond(), true) : null;
            return new Issued<>(access, elevated, renewal, grant.identity);
        }
        final var refresh = refreshable ? secret() : null;
        grants.put(
                grant.sid,
                refresh == null
                        ? grant
                        : new Grant<>(
                                grant.sid,
                                grant.identity,
                                grant.subject,
                                grant.roles,
                                grant.elevatedRoles,
                                grant.expires,
                                digest(refresh)));
        return new Issued<>(access, elevated, refresh, grant.identity);
    }

    private String sign(final Grant<T> grant, final List<String> roles, final long expiry, final boolean refresh) {
        final var claims = new HashMap<String, Object>(identityClaims.apply(grant.identity));
        claims.put("sub", grant.subject);
        claims.put("roles", roles);
        claims.put("sid", grant.sid);
        claims.put("aud", audience);
        claims.put("exp", expiry);
        claims.put("purpose", refresh ? "refresh" : "access");
        if (refresh) {
            claims.put("elevatedRoles", grant.elevatedRoles);
        }
        return signer.apply(claims);
    }

    private Grant<T> refreshGrant(final String authorization) {
        if (!refreshable || closed) {
            return null;
        }
        if (grants == null) {
            return verified(authorization, true);
        }
        final var token = bearer(authorization);
        if (!validSecret(token)) {
            return null;
        }
        final var hash = digest(token);
        for (final var grant : grants.values()) {
            if (hash.equals(grant.refreshDigest)) {
                return live.test(grant.identity) && clock.instant().isBefore(grant.expires) ? grant : null;
            }
        }
        return null;
    }

    private static String bearer(final String authorization) {
        return authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : null;
    }

    static String secret() {
        final var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static boolean validSecret(final String value) {
        return value != null && value.length() == 43 && OPAQUE.matcher(value).matches();
    }

    static String digest(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    record Issued<T>(String access, String elevatedAccess, String refresh, T identity) {}

    record Access<T>(String sid, T identity, List<?> roles) {}

    private record Grant<T>(
            String sid,
            T identity,
            String subject,
            List<String> roles,
            List<String> elevatedRoles,
            Instant expires,
            String refreshDigest) {}
}
