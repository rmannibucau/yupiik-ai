/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Listener-local sessions bound to the current vault account revision. No password is retained. */
final class BestieVaultSessions {
    private static final int MAX_SESSIONS = 1024;
    private final BestieJwtSessions<Pkcs12Vault.ReportIdentity> sessions;
    private final boolean managementEnabled;

    BestieVaultSessions(
            final Clock clock,
            final Pkcs12Vault vault,
            final boolean managementEnabled,
            final BestieJwtConfiguration jwt) {
        this.managementEnabled = managementEnabled;
        sessions = new BestieJwtSessions<>(
                clock,
                "bestie-daemon",
                MAX_SESSIONS,
                true,
                vault::currentReportIdentity,
                identity -> Map.of(
                        "role",
                        identity.role().name(),
                        "revision",
                        identity.revision().toString()),
                token -> new Pkcs12Vault.ReportIdentity(
                        token.claim("sub", String.class).orElseThrow(),
                        Pkcs12Vault.ReportRole.valueOf(
                                token.claim("role", String.class).orElseThrow()),
                        UUID.fromString(token.claim("revision", String.class).orElseThrow())),
                jwt);
    }

    BestieJwtSessions.Issued<Pkcs12Vault.ReportIdentity> issue(final Pkcs12Vault.ReportIdentity identity) {
        return sessions.issue(
                identity,
                identity.username(),
                canManage(identity) ? Set.of("reports.read", "manage", "configure") : Set.of("reports.read"),
                Set.of());
    }

    BestieJwtSessions.Issued<Pkcs12Vault.ReportIdentity> refresh(final String authorization) {
        return sessions.refresh(authorization);
    }

    boolean revokeRefresh(final String authorization) {
        return sessions.revokeRefresh(authorization);
    }

    boolean permits(final String authorization, final String operation) {
        final var access = sessions.access(authorization);
        return access != null
                && access.roles().contains(operation)
                && ("reports.read".equals(operation) || canManage(access.identity()));
    }

    boolean canManage(final Pkcs12Vault.ReportIdentity identity) {
        return managementEnabled && identity != null && identity.role() == Pkcs12Vault.ReportRole.ADMIN;
    }

    Pkcs12Vault.ReportIdentity current(final String authorization) {
        final var access = sessions.access(authorization);
        return access == null ? null : access.identity();
    }

    public String sessionId(final String authorization) {
        final var access = sessions.access(authorization);
        return access == null ? null : access.sid();
    }

    void revoke(final String authorization) {
        sessions.revokeAccess(authorization);
    }

    void clear() {
        sessions.close();
    }
}
