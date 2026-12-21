/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.web.BestieJwtSessions.digest;
import static io.yupiik.ia.agent.bestie.web.BestieJwtSessions.secret;
import static io.yupiik.ia.agent.bestie.web.BestieJwtSessions.validSecret;
import static java.util.stream.Collectors.toUnmodifiableSet;

import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Instance-local web capabilities. Secrets are not persisted, serialized, or exposed by snapshots. */
public final class BestieAccessCapabilities implements AutoCloseable {
    public static final Duration PAIRING_LIFETIME = Duration.ofMinutes(5);
    public static final Duration ACCESS_LIFETIME = BestieJwtConfiguration.DEFAULT_ACCESS_LIFETIME;
    private static final int MAX_PAIRINGS = 32;
    private static final int MAX_ACCESS = 32;
    private static final String SUBJECT = "local-owner";
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Grant> pairings = new HashMap<>();
    private final BestieJwtSessions<String> sessions;
    private final Clock clock;
    private final Duration accessLifetime;
    private final Set<String> ceiling;
    private boolean closed;

    public BestieAccessCapabilities(final Clock clock, final Set<String> ceiling) {
        this(clock, ceiling, true);
    }

    public BestieAccessCapabilities(final Clock clock, final Set<String> ceiling, final BestieJwtConfiguration jwt) {
        this(clock, ceiling, true, jwt);
    }

    BestieAccessCapabilities(final Clock clock, final Set<String> ceiling, final boolean refreshable) {
        this(clock, ceiling, refreshable, new BestieJwtConfiguration());
    }

    BestieAccessCapabilities(
            final Clock clock, final Set<String> ceiling, final boolean refreshable, final BestieJwtConfiguration jwt) {
        this.clock = Objects.requireNonNull(clock);
        this.ceiling = Set.copyOf(ceiling);
        accessLifetime = jwt.accessLifetime();
        sessions = new BestieJwtSessions<>(
                clock,
                refreshable ? "bestie-management" : "bestie-standalone-reports",
                MAX_ACCESS,
                refreshable,
                it -> true,
                it -> Map.of(),
                token -> token.claim("sub", String.class).orElseThrow(),
                jwt);
    }

    Duration accessLifetime() {
        return accessLifetime;
    }

    /** Called only from the authenticated local instance-control operation, not a public HTTP GET. */
    public String createPairing() {
        return createPairing(ceiling.stream()
                .filter(operation -> !"configure".equals(operation))
                .collect(toUnmodifiableSet()));
    }

    /** Explicit local owner opt-in for a separate, configuration-only capability. */
    public String createConfigurationPairing() {
        if (!ceiling.containsAll(Set.of("manage", "configure"))) {
            throw new SecurityException("Configuration pairing scope unavailable");
        }
        return createPairing(ceiling);
    }

    private String createPairing(final Set<String> operations) {
        lock.lock();
        try {
            requireOpen();
            final var at = clock.instant();
            expire(at);
            if (pairings.size() >= MAX_PAIRINGS) {
                throw new IllegalStateException("Pairing capacity exhausted");
            }
            final var secret = secret();
            pairings.put(digest(secret), new Grant(at.plus(PAIRING_LIFETIME), operations));
            return secret;
        } finally {
            lock.unlock();
        }
    }

    /** Atomically consumes a single-use pairing credential, issuing no broader authority. */
    public String pair(final String credential) {
        return exchange(credential).accessCapability();
    }

    public record Paired(String accessCapability, String configurationCapability, String refreshToken) {}

    public Paired exchange(final String credential) {
        lock.lock();
        try {
            requireOpen();
            expire(clock.instant());
            if (!validSecret(credential)) {
                throw denied();
            }
            final var grant = pairings.remove(digest(credential));
            if (grant == null) {
                throw denied();
            }
            final var operations = grant.operations().stream()
                    .filter(operation -> !"configure".equals(operation))
                    .collect(toUnmodifiableSet());
            return paired(sessions.issue(
                    SUBJECT,
                    SUBJECT,
                    operations,
                    grant.operations().contains("configure") ? Set.of("configure") : Set.of()));
        } finally {
            lock.unlock();
        }
    }

    public boolean permits(final String authorization, final String operation) {
        final var access = sessions.access(authorization);
        return ceiling.contains(operation) && access != null && access.roles().contains(operation);
    }

    public String sessionId(final String authorization) {
        final var access = sessions.access(authorization);
        return access == null ? null : access.sid();
    }

    Paired refresh(final String authorization) {
        final var issued = sessions.refresh(authorization);
        return issued == null ? null : paired(issued);
    }

    boolean revokeRefresh(final String authorization) {
        return sessions.revokeRefresh(authorization);
    }

    private Paired paired(final BestieJwtSessions.Issued<String> issued) {
        return new Paired(issued.access(), issued.elevatedAccess(), issued.refresh());
    }

    public void revoke(final String authorization) {
        sessions.revokeAccess(authorization);
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            pairings.clear();
            sessions.close();
        } finally {
            lock.unlock();
        }
    }

    private void expire(final Instant at) {
        pairings.values().removeIf(grant -> !at.isBefore(grant.expires()));
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Web instance is closed");
        }
    }

    private SecurityException denied() {
        return new SecurityException("Invalid or expired pairing credential");
    }

    private record Grant(Instant expires, Set<String> operations) {}
}
