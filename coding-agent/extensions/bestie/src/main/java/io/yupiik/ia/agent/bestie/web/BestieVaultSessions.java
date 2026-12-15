/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** An in-memory grant for this listener only. No account password is retained. */
final class BestieVaultSessions {
    private static final long LIFETIME = Duration.ofHours(8).toMillis();
    private static final int MAX_SESSIONS = 1024;
    private final Map<String, Session> sessions = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;
    private final Pkcs12Vault vault;
    private final boolean managementEnabled;

    BestieVaultSessions(final Clock clock, final Pkcs12Vault vault, final boolean managementEnabled) {
        this.clock = clock;
        this.vault = vault;
        this.managementEnabled = managementEnabled;
    }

    synchronized String issue(final Pkcs12Vault.ReportIdentity identity) {
        final var now = clock.millis();
        sessions.values().removeIf(session -> session.expiresAt <= now);
        if (sessions.size() >= MAX_SESSIONS) {
            throw new IllegalStateException("Bestie session limit reached");
        }
        final var bytes = new byte[32];
        random.nextBytes(bytes);
        final var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put("Bearer " + token, new Session(identity, now + LIFETIME));
        return token;
    }

    boolean permits(final String authorization, final String operation) {
        return switch (operation) {
            case "reports.read" -> current(authorization) != null;
            case "manage", "configure" -> managementEnabled && canManage(current(authorization));
            default -> false;
        };
    }

    boolean canManage(final Pkcs12Vault.ReportIdentity identity) {
        return managementEnabled && identity != null && identity.role() == Pkcs12Vault.ReportRole.ADMIN;
    }

    Pkcs12Vault.ReportIdentity current(final String authorization) {
        if (authorization == null || authorization.length() != 50 || !authorization.startsWith("Bearer ")) {
            return null;
        }
        final Session session;
        synchronized (this) {
            session = sessions.get(authorization);
        }
        if (session == null) {
            return null;
        }
        final var valid = session.expiresAt > clock.millis() && vault.currentReportIdentity(session.identity);
        synchronized (this) {
            if (!valid) {
                sessions.remove(authorization, session);
                return null;
            }
            return sessions.get(authorization) == session && session.expiresAt > clock.millis()
                    ? session.identity
                    : null;
        }
    }

    synchronized void revoke(final String authorization) {
        sessions.remove(authorization);
    }

    synchronized void clear() {
        sessions.clear();
    }

    private record Session(Pkcs12Vault.ReportIdentity identity, long expiresAt) {}
}
