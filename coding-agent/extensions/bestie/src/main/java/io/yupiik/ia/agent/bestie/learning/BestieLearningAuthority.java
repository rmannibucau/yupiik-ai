/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

/** Trusted local-owner API, not a tool: eligibility/configuration never creates a spending grant. */
public final class BestieLearningAuthority implements Supplier<BestieLearningService.Authorization> {
    private static final String KIND = "learner-authorization";
    private final KnowledgeRecords records;
    private final Clock clock;
    private final Supplier<BestieLearningService.Authorization> settings;

    public BestieLearningAuthority(
            final KnowledgeRecords records,
            final Clock clock,
            final Supplier<BestieLearningService.Authorization> settings) {
        this.records = records;
        this.clock = clock;
        this.settings = settings;
    }

    /** The controller authenticates the action; bind consent to the complete reviewed limits and route. */
    public void authorize(
            final String transaction,
            final long revision,
            final String authenticatedHumanAction,
            final BestieLearningService.Authorization reviewed,
            final Instant expiresAt) {
        require(
                authenticatedHumanAction != null && !authenticatedHumanAction.isBlank(),
                "Explicit learning approval required");
        require(
                reviewed != null && reviewed.enabled() && reviewed.mode() != BestieKnowledgeService.Mode.OFF,
                "Disabled learning cannot be authorized");
        require(reviewed.equals(settings.get()), "Reviewed learning settings changed");
        require(expiresAt != null && expiresAt.isAfter(clock.instant()), "Learning approval must expire in the future");
        records.commit(
                transaction,
                revision,
                KIND,
                "current",
                new Grant(transaction, authenticatedHumanAction, reviewed, expiresAt.toEpochMilli(), false));
    }

    public void revoke(final String transaction, final long revision, final String authenticatedHumanAction) {
        require(
                authenticatedHumanAction != null && !authenticatedHumanAction.isBlank(),
                "Explicit revocation required");
        records.commit(
                transaction,
                revision,
                KIND,
                "current",
                new Grant(transaction, authenticatedHumanAction, null, 0, true));
    }

    @Override
    public BestieLearningService.Authorization get() {
        final var grant = records.latest(KIND, "current", Grant.class).orElse(null);
        final var live = settings.get();
        if (grant == null
                || grant.revoked()
                || grant.expiresAtEpochMilli() <= clock.millis()
                || live == null
                || !live.enabled()
                || live.mode() == BestieKnowledgeService.Mode.OFF
                || !Objects.equals(grant.authorization(), live)) {
            return null;
        }
        // A fresh grant fences an in-flight old grant, even when the reviewed settings are identical.
        return new BestieLearningService.Authorization(
                grant.id() + ":" + live.revision(),
                live.enabled(),
                live.mode(),
                live.destination(),
                live.dailyRequests(),
                live.dailyTokens(),
                live.dailyMicros(),
                live.maximumMicrosPerToken(),
                live.maxRequestsPerTick(),
                live.maxOutputTokens(),
                live.requestPolicy(),
                grant.expiresAtEpochMilli());
    }

    /** Reviewed configuration only. Does not read/create a spending grant or resolve a provider. */
    public BestieLearningService.Authorization previewSettings() {
        return settings.get();
    }

    @JsonModel
    public record Grant(
            String id,
            String authenticatedHumanAction,
            BestieLearningService.Authorization authorization,
            long expiresAtEpochMilli,
            boolean revoked) {}
}
