/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Local management client; all authority and corroboration stay in the authenticated current controller. */
public final class OwnerOrphanRecovery {
    public static final String ACCEPTANCE = "verified-cleanup-accept-unknown-effects-no-replay";
    static final String CHECK = "ORPHAN_CHECK";
    static final String APPLY = "ORPHAN_APPLY";
    private static final Pattern EXACT = Pattern.compile("[a-f0-9]{64}");

    private OwnerOrphanRecovery() {}

    public static Map<String, Object> check(final Path home, final String run, final long generation) {
        return exchange(home, null, run, generation, false, "", "");
    }

    public static Map<String, Object> apply(
            final Path home, final String run, final long generation, final String token, final String acceptance) {
        if (!ACCEPTANCE.equals(acceptance) || !exact(token)) {
            return blocked("Exact check token and explicit verified-cleanup acceptance required");
        }
        return exchange(home, null, run, generation, true, token, acceptance);
    }

    public static Map<String, Object> check(final ServiceAdmissionGate gate, final String run, final long generation) {
        return exchange(gate.home(), gate, run, generation, false, "", "");
    }

    public static Map<String, Object> apply(
            final ServiceAdmissionGate gate,
            final String run,
            final long generation,
            final String token,
            final String acceptance) {
        if (!ACCEPTANCE.equals(acceptance) || !exact(token)) {
            return blocked("Exact check token and explicit verified-cleanup acceptance required");
        }
        return exchange(gate.home(), gate, run, generation, true, token, acceptance);
    }

    static boolean exact(final String value) {
        return value != null && EXACT.matcher(value).matches();
    }

    static Map<String, Object> blocked(final String reason) {
        return Map.of("status", "blocked", "reason", reason);
    }

    private static Map<String, Object> unknown() {
        return Map.of(
                "status",
                "unknown",
                "reason",
                "Owner apply outcome unknown; inspect the exact run and audit record before taking further action. Do not retry or replay the run.");
    }

    private static Map<String, Object> exchange(
            final Path home,
            final ServiceAdmissionGate gate,
            final String run,
            final long generation,
            final boolean apply,
            final String token,
            final String acceptance) {
        if (home == null || !home.isAbsolute() || !home.normalize().equals(home) || !exact(run) || generation <= 0) {
            return blocked("Absolute normalized home and exact run generation required");
        }
        var receivedReply = false;
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            ServiceAdmissionGate.privatePath(home, true);
            final var client = new ServiceControlClient(
                    gate != null
                            ? gate
                            : new ServiceAdmissionGate(home, new BestieJournal(home.resolve("state/journal")), mapper));
            final var payload =
                    mapper.toBytes(List.of(apply ? APPLY : CHECK, acceptance, token, run, Long.toString(generation)));
            final var reply =
                    client.recover(Base64.getUrlEncoder().withoutPadding().encodeToString(payload));
            receivedReply = true;
            final var result = mapper.fromString(
                    Object.class, new String(Base64.getUrlDecoder().decode(reply), StandardCharsets.UTF_8));
            if (result instanceof Map<?, ?> fields
                    && fields.get("reason") instanceof String reason
                    && !reason.isBlank()) {
                final var status = fields.get("status");
                if ("blocked".equals(status)) {
                    return blocked(reason);
                }
                if (apply && "abandoned".equals(status)) {
                    return Map.of("status", "abandoned", "reason", reason);
                }
                if (!apply && "eligible".equals(status) && fields.get("token") instanceof String next && exact(next)) {
                    return Map.of("status", "eligible", "reason", reason, "token", next);
                }
            }
        } catch (final ServiceControlClient.RecoveryReplyUnavailable lost) {
            if (apply) {
                return unknown();
            }
        } catch (final IOException | RuntimeException unavailable) {
            // Uncertain contact is never a fallback to an offline write or an automatic retry.
        }
        if (apply && receivedReply) {
            return unknown();
        }
        return blocked("Current authenticated controller or recovery reply unavailable; inspect before retrying");
    }
}
