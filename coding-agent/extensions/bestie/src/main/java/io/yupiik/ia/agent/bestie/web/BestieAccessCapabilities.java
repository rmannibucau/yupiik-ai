/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Instance-local web capabilities. Secrets are not persisted, serialized, or exposed by snapshots. */
public final class BestieAccessCapabilities implements AutoCloseable {
    public static final Duration PAIRING_LIFETIME = Duration.ofMinutes(5);
    public static final Duration ACCESS_LIFETIME = Duration.ofHours(8);
    private static final int MAX_PAIRINGS = 32;
    private static final int MAX_ACCESS = 32;
    private final SecureRandom random = new SecureRandom();
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Grant> pairings = new HashMap<>();
    private final Map<String, Grant> access = new HashMap<>();
    private final Clock clock;
    private final Set<String> ceiling;
    private boolean closed;
    private Instant observed;

    public BestieAccessCapabilities(final Clock clock, final Set<String> ceiling) {
        this.clock = Objects.requireNonNull(clock);
        this.ceiling = Set.copyOf(ceiling);
        observed = clock.instant();
    }

    /** Called only from the authenticated local instance-control operation, not a public HTTP GET. */
    public String createPairing() {
        return createPairing(ceiling.stream()
                .filter(operation -> !"configure".equals(operation))
                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
    }

    /** Explicit local owner opt-in; this credential grants configuration access only. */
    public String createConfigurationPairing() {
        if (!ceiling.containsAll(Set.of("manage", "configure"))) {
            throw new SecurityException("Configuration pairing scope unavailable");
        }
        return createPairing(ceiling);
    }

    private String createPairing(final Set<String> operations) {
        if (!ceiling.containsAll(operations)) {
            throw new SecurityException("Pairing scope unavailable");
        }
        lock.lock();
        try {
            requireOpen();
            expire();
            if (pairings.size() >= MAX_PAIRINGS) {
                throw new IllegalStateException("Pairing capacity exhausted");
            }
            final var secret = secret();
            pairings.put(digest(secret), new Grant(now().plus(PAIRING_LIFETIME), operations));
            return secret;
        } finally {
            lock.unlock();
        }
    }

    /** Atomically consumes a single-use pairing credential, issuing no broader authority. */
    public String pair(final String credential) {
        return exchange(credential).accessCapability();
    }

    public record Paired(String accessCapability, String configurationCapability) {}

    public Paired exchange(final String credential) {
        lock.lock();
        try {
            requireOpen();
            expire();
            if (!validSecret(credential)) {
                throw denied();
            }
            final var grant = pairings.remove(digest(credential));
            if (grant == null) {
                throw denied();
            }
            final var elevated = grant.operations().contains("configure");
            if (access.size() + (elevated ? 2 : 1) > MAX_ACCESS) {
                throw new IllegalStateException("Access capability capacity exhausted");
            }
            final var secret = secret();
            final var expiry = now().plus(ACCESS_LIFETIME);
            final var configuration = elevated ? secret() : null;
            final var operations = new java.util.HashSet<>(grant.operations());
            operations.remove("configure");
            access.put(
                    digest(secret),
                    new Grant(expiry, Set.copyOf(operations), configuration == null ? null : digest(configuration)));
            if (configuration != null) {
                access.put(digest(configuration), new Grant(expiry, Set.of("configure"), null));
            }
            return new Paired(secret, configuration);
        } finally {
            lock.unlock();
        }
    }

    public boolean permits(final String authorization, final String operation) {
        lock.lock();
        try {
            if (closed || authorization == null || !authorization.startsWith("Bearer ")) {
                return false;
            }
            expire();
            final var secret = authorization.substring(7);
            if (!validSecret(secret)) {
                return false;
            }
            final var grant = access.get(digest(secret));
            return grant != null && grant.operations().contains(operation);
        } finally {
            lock.unlock();
        }
    }

    public void revoke(final String authorization) {
        lock.lock();
        try {
            if (authorization != null && authorization.startsWith("Bearer ")) {
                final var removed = access.remove(digest(authorization.substring(7)));
                if (removed != null && removed.linkedAccess() != null) {
                    access.remove(removed.linkedAccess());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            pairings.clear();
            access.clear();
        } finally {
            lock.unlock();
        }
    }

    private void expire() {
        final var at = now();
        pairings.values().removeIf(grant -> !at.isBefore(grant.expires()));
        access.values().removeIf(grant -> !at.isBefore(grant.expires()));
    }

    private Instant now() {
        final var at = clock.instant();
        if (at.isAfter(observed)) {
            observed = at;
        }
        return observed; // wall-clock rollback must not revive an expired credential
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Web instance is closed");
        }
    }

    private String secret() {
        final var bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private boolean validSecret(final String value) {
        if (value == null || value.length() != 43) {
            return false;
        }
        for (var i = 0; i < value.length(); i++) {
            final var c = value.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    private String digest(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private SecurityException denied() {
        return new SecurityException("Invalid or expired pairing credential");
    }

    private record Grant(Instant expires, Set<String> operations, String linkedAccess) {
        private Grant(final Instant expires, final Set<String> operations) {
            this(expires, operations, null);
        }
    }
}
