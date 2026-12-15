/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Caller-driven facade. No thread, timer, agent loop, provider ownership or implicit activation. */
public final class BestieLearningLifecycle {
    private final BestieLearningAuthority authority;
    private final BestieLearningService learner;
    private final Clock clock;
    private final Supplier<Idle> idle;
    private volatile Supplier<Idle> callbackIdle;
    private final Duration interval;
    private final Supplier<String> eligibility;
    private final ReentrantLock admission = new ReentrantLock();
    private final BestieLearningCadence cadence;

    /**
     * Reuse the parent's records/sources/knowledge/mapper and borrowed ExistingProviderLearner.
     * The idle observation must cover foreground and background work and return UNKNOWN on observation failure.
     * interval is explicit (60..86400 seconds); this constructor never installs a schedule.
     */
    public BestieLearningLifecycle(
            final KnowledgeRecords records,
            final LearningSources sources,
            final BestieKnowledgeService knowledge,
            final JsonMapper mapper,
            final Clock clock,
            final Path learnerLock,
            final BestieLearningAuthority authority,
            final BestieLearningService.Provider provider,
            final Supplier<Idle> idle,
            final Duration interval) {
        this(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                learnerLock,
                authority,
                provider,
                idle,
                interval,
                () -> "not-reviewed");
    }

    public BestieLearningLifecycle(
            final KnowledgeRecords records,
            final LearningSources sources,
            final BestieKnowledgeService knowledge,
            final JsonMapper mapper,
            final Clock clock,
            final Path learnerLock,
            final BestieLearningAuthority authority,
            final BestieLearningService.Provider provider,
            final Supplier<Idle> idle,
            final Duration interval,
            final Supplier<String> eligibility) {
        require(
                interval != null
                        && interval.compareTo(Duration.ofSeconds(60)) >= 0
                        && interval.compareTo(Duration.ofDays(1)) <= 0,
                "Learning interval must be 60..86400 seconds");
        this.authority = authority;
        this.clock = clock;
        this.idle = idle;
        this.interval = interval;
        this.cadence = new BestieLearningCadence(records, clock, interval);
        this.eligibility = eligibility;
        this.learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                learnerLock,
                () -> observeIdle() == Idle.IDLE ? authority.get() : null,
                provider);
    }

    /** Parent controller hook: at most one bounded batch, no catch-up and no scheduling of another callback. */
    public BestieLearningService.Tick idleTick() throws IOException {
        return tick(true, idle);
    }

    /**
     * Trusted controller callback. The fresh observation is re-read at every authorization boundary,
     * and is retained only for this synchronous batch, never as a lasting idle assertion.
     */
    public BestieLearningService.Tick idleTick(final Supplier<Idle> observation) throws IOException {
        require(observation != null, "Trusted idle observation required");
        return tick(true, observation);
    }

    /** Explicit CLI batch. Bypasses cadence only, never authority, idleness, budget or reconciliation. */
    public BestieLearningService.Tick tick() throws IOException {
        return tick(false, idle);
    }

    /** Authenticated controller/manual join; bypasses only cadence, using fresh positive observations. */
    public BestieLearningService.Tick tick(final Supplier<Idle> observation) throws IOException {
        require(observation != null, "Trusted idle observation required");
        return tick(false, observation);
    }

    private BestieLearningService.Tick tick(final boolean scheduled, final Supplier<Idle> observation)
            throws IOException {
        if (admission.isHeldByCurrentThread() || !admission.tryLock()) {
            return skipped("learner-busy");
        }
        try {
            callbackIdle = observation;
            final var cleanup = learner.cleanupStaging();
            if (!cleanup.reasons().isEmpty()) {
                return cleanup;
            }
            if (authority.get() == null) {
                return skipped("not-authorized");
            }
            if (observeIdle() != Idle.IDLE) {
                return skipped("not-idle-or-unknown");
            }
            // Durable before work: restart and competing processes cannot recreate this opportunity.
            final var opportunity = cadence.reserve(scheduled);
            if (opportunity != BestieLearningCadence.Admission.RESERVED) {
                return skipped(opportunity == BestieLearningCadence.Admission.NOT_DUE ? "not-due" : "learner-busy");
            }
            return learner.tick();
        } finally {
            callbackIdle = null;
            admission.unlock();
        }
    }

    /** Metadata/accounting only: no source discovery, provider resolution, model call or state mutation. */
    public Status status() {
        final var authorization = authority.get();
        final var authorized = authorization != null;
        final var today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toString();
        long tokens = 0;
        long micros = 0;
        var requests = 0;
        var uncertain = 0;
        var unqualified = authorization != null && authorization.requestPolicy() != null;
        long reservedMicros = 0;
        long reportedMicros = 0;
        var monetaryOverrun = false;
        for (final var attempt : learner.attempts().values()) {
            unqualified |= "UNQUALIFIED".equals(attempt.tokenQualification());
            monetaryOverrun |= attempt.monetaryOverrun();
            final var unknown = attempt.state() == BestieLearningService.AttemptState.UNCERTAIN;
            if (unknown) {
                uncertain++;
            }
            if (unknown || attempt.day().equals(today)) {
                requests++;
                tokens = Math.addExact(tokens, attempt.chargedTokens());
                micros = Math.addExact(micros, attempt.chargedMicros());
                if (unknown) {
                    reservedMicros = Math.addExact(reservedMicros, attempt.chargedMicros());
                } else {
                    reportedMicros = Math.addExact(reportedMicros, attempt.chargedMicros());
                }
            }
        }
        return new Status(
                authorized,
                observeIdle(),
                interval.toSeconds(),
                requests,
                tokens,
                micros,
                uncertain,
                eligibility.get(),
                unqualified ? "UNQUALIFIED" : "HARD_QUALIFIED",
                reservedMicros,
                reportedMicros,
                monetaryOverrun,
                learner.stagingDebt());
    }

    /** Sensitive local-owner output. No consent, idle assertion, cadence mutation or provider lookup. */
    public BestieLearningService.Preview preview() {
        return learner.preview(authority.previewSettings());
    }

    public List<BestieLearningStaging.Manifest> stagingDebt() {
        return learner.stagingDebt();
    }

    /** Controlled local deletion only; never observes idleness or requires spending consent. */
    public BestieLearningService.Tick cleanupStaging() throws IOException {
        return learner.cleanupStaging();
    }

    private Idle observeIdle() {
        try {
            final var observation = callbackIdle;
            final var result = (observation == null ? idle : observation).get();
            return result == null ? Idle.UNKNOWN : result;
        } catch (final RuntimeException unavailable) {
            return Idle.UNKNOWN;
        }
    }

    private BestieLearningService.Tick skipped(final String reason) {
        return new BestieLearningService.Tick(0, 0, List.of(reason));
    }

    @JsonModel
    public enum Idle {
        IDLE,
        BUSY,
        UNKNOWN
    }

    @JsonModel
    public record Status(
            boolean authorized,
            Idle idle,
            long intervalSeconds,
            int chargedRequests,
            long chargedTokens,
            long chargedMicros,
            int uncertainAttempts,
            String eligibility,
            String tokenQualification,
            long reservedMicros,
            long reportedMicros,
            boolean monetaryOverrun,
            List<BestieLearningStaging.Manifest> cleanupDebt) {
        public Status {
            cleanupDebt = List.copyOf(cleanupDebt);
        }
    }
}
