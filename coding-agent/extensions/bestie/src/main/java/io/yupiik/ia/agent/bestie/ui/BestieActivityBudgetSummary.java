/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.learning.BestieLearningObservation;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSourceObservation;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded metadata join only. Never uses recovery-capable learner/ledger APIs or resolves a provider. */
public final class BestieActivityBudgetSummary implements Supplier<Map<String, Object>> {
    private static final int MAX_RECORDS_PER_KIND = 64;
    private static final long MAX_BLOB_BYTES = 1024 * 1024;
    private static final long MAX_SECTION_BYTES = 4 * MAX_BLOB_BYTES;
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final Supplier<BestieConfigurationService.Resolved> configuration;
    private final Supplier<CoordinatorModels.Catalog> catalog;
    private final int configuredMaxWorkers;

    public BestieActivityBudgetSummary(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final Supplier<CoordinatorModels.Catalog> catalog,
            final int configuredMaxWorkers) {
        this.journal = journal;
        this.mapper = mapper;
        this.clock = clock;
        this.configuration = configuration;
        this.catalog = catalog;
        this.configuredMaxWorkers = configuredMaxWorkers;
    }

    @Override
    public Map<String, Object> get() {
        final var result = fields(
                "status",
                "partial",
                "sampledAt",
                clock.instant().toString(),
                "revision",
                null,
                "asOf",
                null,
                "scope",
                "committed-metadata-not-dispatch-authority");
        BestieConfigurationService.Resolved resolved = null;
        try {
            resolved = configuration.get();
            result.put("configurationRevision", resolved.snapshot().revision());
            result.put("configurationStatus", "configured-not-runtime-acknowledged");
        } catch (final RuntimeException unavailable) {
            result.put("configurationStatus", "unavailable");
        }
        final var config = resolved;
        try {
            journal.inspect(inspection -> {
                result.put("revision", inspection.snapshot().revision());
                // Seven independent read budgets fit inside the inspection's shared limits.
                final var learning = metadataSection(inspection, reader -> learning(reader, config));
                learning.put("assessment", metadataSection(inspection, this::assessments));
                learning.put("assessmentReceipts", metadataSection(inspection, this::assessmentReceipts));
                learning.put("sources", metadataSection(inspection, this::sourceFreshness));
                result.put("learning", learning);
                result.put("tasks", metadataSection(inspection, this::tasks));
                final var schedules = metadataSection(inspection, reader -> schedules(reader, config));
                schedules.put("learningCadence", metadataSection(inspection, this::cadence));
                result.put("schedules", schedules);
                return null;
            });
        } catch (final RuntimeException unavailable) {
            final var reason = "journal-unavailable-or-entry-bound";
            final var learning = unknown(reason);
            learning.put("assessment", unknown(reason));
            learning.put("assessmentReceipts", unknown(reason));
            learning.put("sources", unknown(reason));
            result.put("learning", learning);
            result.put("tasks", unknown(reason));
            final var schedules = unknown(reason);
            schedules.put("learningCadence", unknown(reason));
            result.put("schedules", schedules);
        }
        result.put("configuredMaxWorkerSlots", configuredMaxWorkers);
        result.put("workerLimitStatus", "distribution-configured-not-runtime-acknowledged");
        return result;
    }

    private Map<String, Object> learning(final Metadata reader, final BestieConfigurationService.Resolved config) {
        final var learning = config == null ? null : config.settings().learning();
        final var limits = learning == null ? null : learning.limits();
        var unqualified = learning != null && learning.requestPolicy() != null;
        final var today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toString();
        final var requests = new Totals();
        final var tokens = new Totals();
        final var money = new Totals();
        var overrun = false;
        var rollback = false;
        for (final var entry : reader.entries("learner-attempt")) {
            final var bytes = reader.bytes(entry);
            final var metadata = object(mapper.fromBytes(Object.class, bytes));
            // Primitive codec defaults must never turn absent counters into fabricated zero usage.
            number(metadata.get("chargedTokens"));
            number(metadata.get("chargedMicros"));
            number(metadata.get("dispatchedAtEpochMilli"));
            bool(metadata.get("monetaryOverrun"));
            final var attempt = mapper.fromBytes(BestieLearningService.Attempt.class, bytes);
            if (!entry.entityId().equals(attempt.id()) || attempt.state() == null) {
                throw new IllegalStateException("attempt-identity-or-state");
            }
            unqualified |= !"HARD_QUALIFIED".equals(attempt.tokenQualification());
            overrun |= attempt.monetaryOverrun();
            LocalDate.parse(attempt.day());
            rollback |= attempt.dispatchedAtEpochMilli() > clock.millis();
            final var uncertain = attempt.state() == BestieLearningService.AttemptState.UNCERTAIN;
            if (uncertain || today.equals(attempt.day())) {
                requests.add(1, uncertain);
                tokens.add(attempt.chargedTokens(), uncertain);
                money.add(attempt.chargedMicros(), uncertain);
            }
        }
        final Long tokenCeiling = unqualified
                        || limits == null
                        || limits.maxDailyInputTokens() == null
                        || limits.maxDailyOutputTokens() == null
                ? null
                : Math.min(limits.maxDailyInputTokens(), limits.maxDailyOutputTokens());
        final var result = fields(
                "status",
                "last-recorded",
                "revision",
                reader.revision(),
                "asOf",
                null,
                "day",
                today,
                "timezone",
                "UTC",
                "scope",
                "today-plus-all-unresolved-prior-days; configured-remaining-is-not-permission",
                "requests",
                requests.view(limits == null ? null : limits.maxDailyAttempts()),
                "tokens",
                unqualified ? unknown("UNQUALIFIED-token-usage-and-remaining-unknown") : tokens.view(tokenCeiling),
                "tokenQualification",
                unqualified ? "UNQUALIFIED" : "hard-qualified-records-only-not-route-qualification",
                "micros",
                money.view(limits == null ? null : limits.maxDailyMicros()),
                "currency",
                "USD",
                "monetaryOverrun",
                overrun,
                "clockRollback",
                rollback,
                "eligibility",
                "unknown-not-reviewed-on-refresh");
        final var capacityReasons = new ArrayList<String>();
        if (overrun) {
            capacityReasons.add("recorded-monetary-overrun-blocks-paid-admission");
        }
        if (rollback) {
            capacityReasons.add("recorded-dispatch-after-current-clock");
        }
        if (learning != null && !Boolean.TRUE.equals(learning.enabled())) {
            capacityReasons.add("learning-disabled-in-configuration");
        }
        if (limits != null) {
            if (requests.exhausted(limits.maxDailyAttempts())
                    || (limits.maxDailyMicros() != null
                            && limits.maxDailyMicros() > 0
                            && money.exhausted(limits.maxDailyMicros()))
                    || (!unqualified && tokens.exhausted(tokenCeiling))) {
                capacityReasons.add("configured-daily-budget-exhausted");
            }
        }
        result.put("capacityReasons", capacityReasons);
        result.put("capacityStatus", "partial-budget-observations-only; consent-route-and-source-capacity-unknown");
        return result;
    }

    private Map<String, Object> sourceFreshness(final Metadata reader) {
        final var entry =
                reader.latest(BestieLearningSourceObservation.KIND, BestieLearningSourceObservation.ENTITY_ID);
        if (entry == null) {
            return unknown("source-observation-not-recorded");
        }
        final var sample = reader.json(entry);
        if (!Set.of(
                                "sampledAtEpochMilli",
                                "sampledRevision",
                                "recordedAtEpochMilli",
                                "recordedRevision",
                                "staleAfterEpochMilli",
                                "authorizationRevision",
                                "items",
                                "omittedItems")
                        .containsAll(sample.keySet())
                || !sample.keySet()
                        .containsAll(Set.of(
                                "sampledAtEpochMilli",
                                "sampledRevision",
                                "recordedAtEpochMilli",
                                "recordedRevision",
                                "staleAfterEpochMilli",
                                "authorizationRevision",
                                "items"))) {
            throw new IllegalStateException("unknown-source-observation-schema");
        }
        final var sampledAt = number(sample.get("sampledAtEpochMilli"));
        final var sampledRevision = number(sample.get("sampledRevision"));
        final var recordedAt = number(sample.get("recordedAtEpochMilli"));
        final var recordedRevision = number(sample.get("recordedRevision"));
        final var staleAfter = number(sample.get("staleAfterEpochMilli"));
        final var authorization = text(sample.get("authorizationRevision"));
        final var omitted = sample.get("omittedItems") == null ? null : number(sample.get("omittedItems"));
        if (authorization == null
                || authorization.isBlank()
                || recordedRevision != entry.sequence()
                || sampledRevision >= recordedRevision
                || recordedAt < sampledAt
                || staleAfter <= sampledAt
                || omitted != null && omitted > Integer.MAX_VALUE
                || !(sample.get("items") instanceof List<?> items)
                || items.size() > BestieLearningSourceObservation.MAX_ITEMS) {
            throw new IllegalStateException("invalid-source-observation");
        }
        final var observations = new ArrayList<Map<String, Object>>();
        for (final var value : (List<?>) sample.get("items")) {
            final var item = object(value);
            if (!Set.of(
                                    "sourceId",
                                    "contentRevision",
                                    "revisionUnknownReason",
                                    "assessmentKey",
                                    "state",
                                    "reason",
                                    "lastObservedProgressAtEpochMilli")
                            .containsAll(item.keySet())
                    || !item.keySet()
                            .containsAll(Set.of("sourceId", "state", "reason", "lastObservedProgressAtEpochMilli"))) {
                throw new IllegalStateException("unknown-source-progress-schema");
            }
            // Reuse the producer's fixed state/reason and safe-reference validation, without discovery.
            final var observation = new BestieLearningSourceObservation.Item(
                    text(item.get("sourceId")),
                    text(item.get("contentRevision")),
                    text(item.get("revisionUnknownReason")),
                    text(item.get("assessmentKey")),
                    text(item.get("state")),
                    text(item.get("reason")),
                    number(item.get("lastObservedProgressAtEpochMilli")));
            if (observation.lastObservedProgressAtEpochMilli() > recordedAt) {
                throw new IllegalStateException("source-progress-after-observation");
            }
            observations.add(fields(
                    "sourceId",
                    observation.sourceId(),
                    "contentRevision",
                    observation.contentRevision(),
                    "revisionUnknownReason",
                    observation.revisionUnknownReason(),
                    "assessmentKey",
                    observation.assessmentKey(),
                    "state",
                    observation.state(),
                    "reason",
                    observation.reason(),
                    "lastProgressAt",
                    Instant.ofEpochMilli(observation.lastObservedProgressAtEpochMilli())
                            .toString()));
        }
        final var now = clock.millis();
        final var timeFresh = now >= sampledAt && now < staleAfter;
        final var revisionFresh = reader.revision() == recordedRevision;
        return fields(
                "status",
                "last-recorded",
                "revision",
                reader.revision(),
                "asOf",
                Instant.ofEpochMilli(recordedAt).toString(),
                "staleAfter",
                Instant.ofEpochMilli(staleAfter).toString(),
                "sampledRevision",
                sampledRevision,
                "recordedRevision",
                recordedRevision,
                "authorizationRevision",
                authorization,
                "timeFresh",
                timeFresh,
                "revisionFresh",
                revisionFresh,
                "freshness",
                timeFresh && revisionFresh ? "unknown-current-context-not-revalidated" : "stale",
                "omittedItems",
                omitted,
                "items",
                observations,
                "scope",
                "last-recorded-source-chunks-not-whole-source-completion-or-retention",
                "reasons",
                List.of(
                        "no-source-discovery-on-refresh",
                        "source-and-authorization-not-revalidated",
                        "queued-staged-or-assessing-is-not-retention",
                        "publication-for-fresh-compatible-future-pin-only"));
    }

    private Map<String, Object> assessmentReceipts(final Metadata reader) {
        final var entries = reader.entries("learner-assessed");
        final var outcomes = new LinkedHashMap<String, Integer>();
        Instant asOf = null;
        for (final var entry : entries) {
            final var receipt = reader.json(entry);
            final var status = text(receipt.get("status"));
            if (!"handled".equals(status) && !"assessed-no-change".equals(status)) {
                throw new IllegalStateException("unknown-assessment-receipt-status");
            }
            final var at = Instant.ofEpochMilli(number(receipt.get("atEpochMilli")));
            if (asOf == null || at.isAfter(asOf)) {
                asOf = at;
            }
            outcomes.merge(status, 1, Integer::sum);
        }
        return fields(
                "status",
                "last-recorded",
                "revision",
                reader.revision(),
                "recordedReceipts",
                entries.size(),
                "outcomes",
                outcomes,
                "asOf",
                asOf == null ? null : asOf.toString(),
                "backlog",
                null,
                "capacityBlocked",
                null,
                "freshness",
                "unknown-current-context-not-revalidated");
    }

    private Map<String, Object> assessments(final Metadata reader) {
        // Select before reading: excluded/unreadable latest evidence never revives older samples.
        final var entry = reader.latest(BestieLearningObservation.KIND, BestieLearningObservation.ENTITY_ID);
        if (entry == null) {
            return unknown("learning-observation-not-recorded");
        }
        final var sample = reader.json(entry);
        final var counts = List.of(
                "discoveredSources",
                "discoveryIssues",
                "chunkingFailures",
                "boundedChunks",
                "inspectedChunks",
                "assessedChunks",
                "confirmedUnassessedChunks",
                "savedResponseChunks",
                "reconciliationRequiredChunks",
                "selectionLimit",
                "selectedChunks",
                "uninspectedChunks",
                "stagedChunks",
                "newlyAssessedChunks",
                "dispatchedRequests",
                "preparationFailures",
                "stagingFailures");
        final var keys = new HashSet<String>(counts);
        keys.addAll(List.of(
                "sampledAtEpochMilli",
                "sampledRevision",
                "recordedRevision",
                "staleAfterEpochMilli",
                "authorizationRevision",
                "phase",
                "capacityReason"));
        if (!sample.keySet().equals(keys)) {
            throw new IllegalStateException("unknown-learning-observation-schema");
        }
        final var result = fields("status", "last-recorded", "revision", reader.revision());
        for (final var key : counts) {
            final var count = number(sample.get(key));
            if (count > Integer.MAX_VALUE) {
                throw new IllegalStateException("learning-observation-count-bound");
            }
            result.put(key, count);
        }
        final var sampledAt = number(sample.get("sampledAtEpochMilli"));
        final var sampledRevision = number(sample.get("sampledRevision"));
        final var recordedRevision = number(sample.get("recordedRevision"));
        final var staleAfter = number(sample.get("staleAfterEpochMilli"));
        final var authorization = text(sample.get("authorizationRevision"));
        final var phase = text(sample.get("phase"));
        final var reason = text(sample.get("capacityReason"));
        if (authorization == null
                || authorization.isBlank()
                || !Set.of("prepared", "staged", "execution-ended").contains(phase)
                || !Set.of(
                                "selection-limit-uninspected",
                                "discovery-incomplete-global-capacity-unknown",
                                "source-capacity-or-state-unknown",
                                "staging-blocked-unknown",
                                "preparation-blocked-unknown",
                                "bounded-selection-complete-global-capacity-unknown")
                        .contains(reason)
                || recordedRevision != entry.sequence()
                || sampledRevision >= recordedRevision
                || staleAfter < sampledAt
                || number(sample.get("inspectedChunks")) + number(sample.get("uninspectedChunks"))
                        != number(sample.get("boundedChunks"))
                || number(sample.get("assessedChunks")) + number(sample.get("confirmedUnassessedChunks"))
                        > number(sample.get("inspectedChunks"))
                || number(sample.get("inspectedChunks"))
                                - number(sample.get("assessedChunks"))
                                - number(sample.get("confirmedUnassessedChunks"))
                        > number(sample.get("preparationFailures"))
                || number(sample.get("savedResponseChunks")) > number(sample.get("confirmedUnassessedChunks"))
                || number(sample.get("reconciliationRequiredChunks")) > number(sample.get("confirmedUnassessedChunks"))
                || number(sample.get("selectedChunks")) > number(sample.get("confirmedUnassessedChunks"))
                || number(sample.get("selectedChunks")) > number(sample.get("selectionLimit"))
                || number(sample.get("stagedChunks")) > number(sample.get("selectedChunks"))
                || number(sample.get("dispatchedRequests")) > number(sample.get("stagedChunks"))
                || number(sample.get("newlyAssessedChunks")) > number(sample.get("boundedChunks"))
                || number(sample.get("chunkingFailures")) > number(sample.get("discoveredSources"))
                || number(sample.get("preparationFailures")) > number(sample.get("inspectedChunks"))
                || number(sample.get("stagingFailures")) > number(sample.get("selectedChunks"))) {
            throw new IllegalStateException("invalid-learning-observation");
        }
        final var timeFresh = clock.millis() >= sampledAt && clock.millis() < staleAfter;
        final var revisionFresh = reader.revision() == recordedRevision;
        result.putAll(fields(
                "asOf",
                Instant.ofEpochMilli(sampledAt).toString(),
                "staleAfter",
                Instant.ofEpochMilli(staleAfter).toString(),
                "sampledRevision",
                sampledRevision,
                "recordedRevision",
                recordedRevision,
                "authorizationRevision",
                authorization,
                "phase",
                phase,
                "capacityReason",
                reason,
                "timeFresh",
                timeFresh,
                "revisionFresh",
                revisionFresh,
                "freshness",
                timeFresh && revisionFresh ? "unknown-current-context-not-revalidated" : "stale",
                "backlog",
                null,
                "capacityBlocked",
                null,
                "scope",
                "last-recorded-bounded-selection-and-cumulative-tick-progress-not-live-backlog-or-admission",
                "reasons",
                List.of("source-and-authorization-not-revalidated", "no-source-discovery-on-activity-refresh")));
        return result;
    }

    private Map<String, Object> schedules(final Metadata reader, final BestieConfigurationService.Resolved config) {
        final var sampledAt = clock.instant();
        final var result = fields(
                "status",
                "partial",
                "revision",
                reader.revision(),
                "asOf",
                null,
                "nextTaskOccurrence",
                null,
                "nextLearningOccurrence",
                null,
                "reasons",
                List.of("task-schedule-not-recorded"));
        result.put("sampledAt", sampledAt.toString());
        result.put("scope", "configured-and-committed-forecast-not-dispatch-authority; pending-is-separate");
        result.put("nextTaskStatus", "unknown");
        result.put("nextTaskReasons", List.of("task-schedule-not-recorded"));
        result.put("nextLearningStatus", "unknown");
        result.put("nextLearningReasons", List.of("learning-schedule-not-recorded"));
        final var coordinator = reader.one("coordinator");
        final var pending = new ArrayList<Map<String, Object>>();
        if (coordinator == null) {
            result.put("status", "unknown");
            result.put("reasons", List.of("coordinator-not-recorded"));
            result.put("activeWorkerSlots", null);
        } else {
            final var state = reader.json(coordinator);
            if (number(state.get("contentVersion")) != 2) {
                throw new IllegalStateException("unsupported-coordinator-format");
            }
            final var runs = object(state.get("runs"));
            final var schedules = object(state.get("schedules"));
            if (runs.size() > 256 || schedules.size() > 128) {
                throw new IllegalStateException("coordinator-bound");
            }
            long active = 0;
            for (final var value : runs.values()) {
                final var run = object(value);
                final var status = run.get("status");
                final var known = Arrays.stream(RunStatus.values())
                        .filter(candidate -> candidate.toJsonString().equals(status))
                        .findFirst()
                        .orElseThrow();
                if (known.active()) {
                    active++;
                }
            }
            result.put("activeWorkerSlots", active);
            result.put("activeStatus", "last-committed-not-live-workers; waiting-is-not-active");
            final var automations = taskAutomations();
            var taskRecorded = false;
            var taskUnknown = false;
            String nextTask = null;
            for (final var entry : schedules.entrySet()) {
                final var schedule = object(entry.getValue());
                final var id = text(schedule.get("id"));
                if (id == null || !id.equals(entry.getKey())) {
                    throw new IllegalStateException("schedule-identity");
                }
                final var forecast = "@learning".equals(id)
                        ? section(() -> learningForecast(schedule, config, sampledAt))
                        : section(() -> taskForecast(id, schedule, automations, sampledAt));
                if ("@learning".equals(id)) {
                    result.put("nextLearningOccurrence", forecast.get("nextOccurrence"));
                    result.put("nextLearningStatus", forecast.get("status"));
                    result.put("nextLearningReasons", forecast.get("reasons"));
                } else {
                    taskRecorded = true;
                    taskUnknown |= !"calculated-not-dispatch-authority".equals(forecast.get("status"));
                    final var next = (String) forecast.get("nextOccurrence");
                    if (next != null && (nextTask == null || Instant.parse(next).isBefore(Instant.parse(nextTask)))) {
                        nextTask = next;
                    }
                }
                pending.add(fields(
                        "id",
                        id,
                        "kind",
                        "@learning".equals(id) ? "learning" : "task",
                        "revision",
                        text(schedule.get("revision")),
                        "asOf",
                        instant(schedule.get("evaluatedThrough")),
                        "pendingOccurrence",
                        text(schedule.get("pendingOccurrence")),
                        "pendingInstant",
                        instant(schedule.get("pendingInstant")),
                        "coalesced",
                        bool(schedule.get("coalesced")),
                        "nextOccurrence",
                        forecast.get("nextOccurrence"),
                        "nextOccurrenceStatus",
                        forecast.get("status"),
                        "nextOccurrenceReasons",
                        forecast.get("reasons"),
                        "status",
                        "last-recorded"));
            }
            if (taskRecorded) {
                result.put("nextTaskOccurrence", taskUnknown ? null : nextTask);
                result.put("nextTaskStatus", taskUnknown ? "unknown" : "calculated-not-dispatch-authority");
                final var reasons = taskUnknown ? List.of("one-or-more-task-forecasts-unavailable") : List.<String>of();
                result.put("nextTaskReasons", reasons);
                result.put("reasons", reasons);
            }
        }
        result.put("records", pending);
        return result;
    }

    private Map<String, Object> cadence(final Metadata reader) {
        final var cadence = reader.one("learning-cadence");
        if (cadence == null) {
            return unknown("not-recorded");
        }
        final var state = reader.json(cadence);
        if (number(state.get("version")) != 1) {
            throw new IllegalStateException("unsupported-cadence-format");
        }
        return fields(
                "asOf",
                Instant.ofEpochMilli(number(state.get("observedAtEpochMilli"))).toString(),
                "nextEligible",
                Instant.ofEpochMilli(number(state.get("nextEligibleEpochMilli")))
                        .toString(),
                "status",
                "last-recorded-cadence-not-scheduled-occurrence");
    }

    private Map<String, CoordinatorModels.Automation> taskAutomations() {
        try {
            final var automations = catalog.get().automations();
            // Check the whole catalog before any lookup/iteration; never forecast from a prefix.
            return automations.size() > 256 ? null : automations;
        } catch (final RuntimeException unavailable) {
            return null;
        }
    }

    private Map<String, Object> taskForecast(
            final String id,
            final Map<?, ?> schedule,
            final Map<String, CoordinatorModels.Automation> automations,
            final Instant sampledAt) {
        if (automations == null) {
            return unknown("task-catalog-unavailable-or-bounded");
        }
        final var automation = automations.get(id);
        if (automation == null
                || automation.definition() == null
                || !Boolean.TRUE.equals(automation.definition().enabled())) {
            return unknown("task-schedule-disabled-or-absent");
        }
        if (automation.revision() == null || !automation.revision().equals(text(schedule.get("revision")))) {
            return unknown("configured-task-revision-not-committed");
        }
        final var activatedAt = instant(schedule.get("activatedAt"));
        final var evaluatedThrough = instant(schedule.get("evaluatedThrough"));
        if (activatedAt == null || evaluatedThrough == null) {
            return unknown("task-activation-or-high-water-not-recorded");
        }
        final var activation = Instant.parse(activatedAt);
        final var highWater = Instant.parse(evaluatedThrough);
        if (highWater.isBefore(activation)) {
            return unknown("task-high-water-before-activation");
        }
        final var after = sampledAt.isBefore(highWater) ? highWater : sampledAt;
        final var occurrences = new ScheduleCalculator()
                .preview(id, automation.revision(), automation.definition().trigger(), activation, after, 1);
        return fields(
                "status",
                "calculated-not-dispatch-authority",
                "asOf",
                evaluatedThrough,
                "nextOccurrence",
                occurrences.isEmpty() ? null : occurrences.getFirst().instant(),
                "reasons",
                occurrences.isEmpty() ? List.of("no-next-occurrence-in-calculator-bounds") : List.of());
    }

    private Map<String, Object> learningForecast(
            final Map<?, ?> schedule, final BestieConfigurationService.Resolved config, final Instant sampledAt) {
        if (config == null || config.settings() == null) {
            return unknown("configuration-unavailable");
        }
        final var definition = BestieLearningSchedule.configured(
                config.snapshot().revision(), config.settings().learning());
        if (definition == null) {
            return unknown("learning-schedule-disabled-or-absent");
        }
        if (!definition.revision().equals(text(schedule.get("revision")))) {
            return unknown("configured-learning-revision-not-committed");
        }
        final var activatedAt = instant(schedule.get("activatedAt"));
        final var evaluatedThrough = instant(schedule.get("evaluatedThrough"));
        if (activatedAt == null || evaluatedThrough == null) {
            return unknown("learning-activation-or-high-water-not-recorded");
        }
        final var activation = Instant.parse(activatedAt);
        final var highWater = Instant.parse(evaluatedThrough);
        if (highWater.isBefore(activation)) {
            return unknown("learning-high-water-before-activation");
        }
        // A refresh never evaluates due work or moves the committed high-water mark.
        // Preview one future occurrence, respecting rollback without enumerating missed occurrences.
        final var after = sampledAt.isBefore(highWater) ? highWater : sampledAt;
        final var occurrences = definition.preview(new ScheduleCalculator(), activation, after, 1);
        return fields(
                "status",
                "calculated-not-dispatch-authority",
                "asOf",
                evaluatedThrough,
                "nextOccurrence",
                occurrences.isEmpty() ? null : occurrences.getFirst().instant(),
                "reasons",
                occurrences.isEmpty() ? List.of("no-next-occurrence-in-calculator-bounds") : List.of());
    }

    private Map<String, Object> tasks(final Metadata reader) {
        final var prices = new LinkedHashMap<String, Price>();
        for (final var entry : reader.entries("run-budget-money")) {
            prices.put(entry.entityId(), price(reader.bytes(entry)));
        }
        final var runs = new ArrayList<TaskUsage>();
        for (final var entry : reader.entries("run-budget")) {
            runs.add(task(reader.bytes(entry), entry.entityId()));
        }
        final var dailyEntry = reader.one("run-budget-daily");
        if (dailyEntry == null) {
            final var result = unknown("home-daily-policy-not-pinned");
            result.put("revision", reader.revision());
            result.put(
                    "runs",
                    runs.stream().map(run -> taskRow(run, prices.get(run.id()))).toList());
            return result;
        }
        final String timezone;
        final long maxRequests;
        final long maxInput;
        final long maxOutput;
        try (final var input = data(reader.bytes(dailyEntry))) {
            version(input, 1);
            timezone = input.readUTF();
            maxRequests = nonnegative(input.readLong());
            maxInput = nonnegative(input.readLong());
            maxOutput = nonnegative(input.readLong());
            end(input);
        } catch (final IOException invalid) {
            throw new IllegalStateException(invalid);
        }
        var day = LocalDate.ofInstant(clock.instant(), ZoneId.of(timezone));
        for (final var run : runs) {
            if (run.day() != null && run.day().isAfter(day)) {
                day = run.day(); // Same pinned-day rollback rule as the dispatch ledger.
            }
        }
        final var requests = new Totals();
        final var input = new Totals();
        final var output = new Totals();
        final var money = new Totals();
        final var rows = new ArrayList<Map<String, Object>>();
        Long maxDailyMicros = null;
        String currency = null;
        var moneyKnown = true;
        var estimatedInDay = false;
        Instant asOf = null;
        for (final var price : prices.values()) {
            if (currency != null && (!currency.equals(price.currency()) || maxDailyMicros != price.daily())) {
                throw new IllegalStateException("inconsistent-home-money-policy");
            }
            currency = price.currency();
            maxDailyMicros = price.daily();
        }
        for (final var run : runs) {
            final var price = prices.get(run.id());
            // Money reconciliation requires a price for all historical hard-mode dispatches.
            if ((run.estimatedTokenBudget() || !run.costBudgetDisabled())
                    && !run.requests().isEmpty()
                    && price == null) {
                moneyKnown = false;
            }
            for (final var reservation : run.requests()) {
                if (reservation.day() == null || day.equals(reservation.day()) || !reservation.settled()) {
                    requests.add(1, !reservation.settled());
                    estimatedInDay |= run.estimatedTokenBudget();
                    if (!run.observedTokens()) {
                        input.add(reservation.input(), !reservation.settled());
                        output.add(reservation.output(), !reservation.settled());
                        if (price != null) {
                            money.add(price.envelope(reservation), !reservation.settled());
                        }
                    }
                }
            }
            asOf = asOf == null || run.asOf().isAfter(asOf) ? run.asOf() : asOf;
            rows.add(taskRow(run, price));
        }
        return fields(
                "status",
                "last-recorded",
                "revision",
                reader.revision(),
                "asOf",
                asOf == null ? null : asOf.toString(),
                "day",
                day.toString(),
                "timezone",
                timezone,
                "clockRollback",
                asOf != null && clock.instant().isBefore(asOf),
                "scope",
                "home-daily; unresolved-and-undated-carried-forward; not-dispatch-permission",
                "tokenScope",
                "hard-envelope-runs-only; observed-mode-counts-toward-requests-only",
                "requests",
                requests.view(maxRequests),
                "inputTokens",
                estimatedInDay && maxInput != Long.MAX_VALUE
                        ? unknown("estimated-history-not-a-hard-token-envelope")
                        : input.view(maxInput),
                "outputTokens",
                estimatedInDay && maxOutput != Long.MAX_VALUE
                        ? unknown("estimated-history-not-a-hard-token-envelope")
                        : output.view(maxOutput),
                "moneyEnvelopeMicros",
                moneyKnown && maxDailyMicros != null
                        ? money.view(maxDailyMicros)
                        : unknown("missing-pinned-price-envelope"),
                "currency",
                currency,
                "moneyQualification",
                "pinned-upper-price-envelope-not-remote-charge-receipt",
                "runs",
                rows);
    }

    private Map<String, Object> taskRow(final TaskUsage run, final Price price) {
        final var costBudgetDisabled = run.costBudgetDisabled();
        final var estimated = run.estimatedTokenBudget();
        final var input = new Totals();
        final var output = new Totals();
        final var money = new Totals();
        for (final var reservation : run.requests()) {
            if (run.observedTokens() && !reservation.settled()) {
                continue; // An open observed-mode request reserves a slot, not tokens.
            }
            input.add(reservation.input(), !reservation.settled());
            output.add(reservation.output(), !reservation.settled());
            if (!run.observedTokens() && price != null) {
                money.add(price.envelope(reservation), !reservation.settled());
            }
        }
        return fields(
                "runId",
                run.id(),
                "asOf",
                run.asOf().toString(),
                "status",
                estimated
                        ? "estimated-token-targets-not-hard-ceilings"
                        : costBudgetDisabled
                                ? "observed-token-targets-cost-budget-disabled"
                                : "last-recorded-not-dispatch-permission",
                "costBudgetDisabled",
                costBudgetDisabled,
                "estimatedTokenBudget",
                estimated,
                "requestsWithoutObservedUsage",
                estimated
                        ? run.requests().stream()
                                .filter(request -> !request.settled())
                                .count()
                        : null,
                "expiresAt",
                run.expiresAt(),
                "expired",
                !clock.instant().isBefore(Instant.parse(run.expiresAt())),
                "invocations",
                run.invocations(),
                "maxInvocations",
                run.maxInvocations(),
                "remainingInvocations",
                Math.max(0, run.maxInvocations() - run.invocations()),
                "toolCalls",
                run.tools(),
                "maxToolCalls",
                run.maxTools(),
                "remainingToolCalls",
                Math.max(0, run.maxTools() - run.tools()),
                "requests",
                run.requests().size(),
                "maxRequests",
                run.maxRequests(),
                "remainingRequests",
                Math.max(0, run.maxRequests() - run.requests().size()),
                "inputTokens",
                run.observedTokens() ? input.observedView(run.maxInput()) : input.view(run.maxInput()),
                "outputTokens",
                run.observedTokens() ? output.observedView(run.maxOutput()) : output.view(run.maxOutput()),
                "moneyEnvelopeMicros",
                estimated
                        ? unknown("estimated-tokens-not-a-monetary-reservation")
                        : costBudgetDisabled
                                ? unknown("cost-budget-disabled-not-a-charge-receipt")
                                : price == null ? unknown("missing-pinned-price-envelope") : money.view(price.run()),
                "currency",
                run.observedTokens() || price == null ? null : price.currency(),
                "priceValidUntil",
                run.observedTokens() || price == null ? null : price.validUntil());
    }

    private Price price(final byte[] bytes) {
        try (final var input = data(bytes)) {
            version(input, 1);
            final var result = new Price(
                    input.readUTF(),
                    nonnegative(input.readLong()),
                    nonnegative(input.readLong()),
                    nonnegative(input.readLong()),
                    Instant.parse(input.readUTF()).toString());
            input.readUTF(); // Qualification identity, not current route qualification or a remote charge receipt.
            end(input);
            return result;
        } catch (final IOException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private record Price(String currency, long run, long daily, long rate, String validUntil) {
        private long envelope(final RequestUsage request) {
            return Math.multiplyExact(Math.addExact(request.input(), request.output()), rate);
        }
    }

    // RunBudgetLedger v3 is implicitly hard mode; v4 adds the cost-budget flag, v5 denotes estimates.
    private TaskUsage task(final byte[] bytes, final String entity) {
        try (final var input = data(bytes)) {
            final var version = input.readInt();
            if (version < 3 || version > 5) {
                throw new IllegalStateException("unsupported-accounting-version");
            }
            input.readUTF(); // Operation binding.
            final var id = input.readUTF();
            if (!entity.equals(id)) {
                throw new IllegalStateException("run-budget-identity");
            }
            final var expires = Instant.parse(input.readUTF()).toString();
            final var maxInvocations = nonnegative(input.readInt());
            final var maxRequests = nonnegative(input.readInt());
            final var maxInput = nonnegative(input.readLong());
            final var maxOutput = nonnegative(input.readLong());
            final var maxTools = nonnegative(input.readLong());
            final var costBudgetDisabled = version >= 4 && accountingFlag(input);
            final var invocations = nonnegative(input.readInt());
            final var tools = nonnegative(input.readLong());
            final var count = input.readInt();
            if (count < 0 || count > 512) {
                throw new IllegalStateException("request-bound");
            }
            final var requests = new ArrayList<RequestUsage>();
            final var ids = new HashSet<String>();
            for (int i = 0; i < count; i++) {
                if (!ids.add(input.readUTF())) {
                    throw new IllegalStateException("duplicate-request");
                }
                final var in = nonnegative(input.readLong());
                final var out = nonnegative(input.readLong());
                final var settled = accountingFlag(input);
                final var date = input.readUTF();
                requests.add(new RequestUsage(in, out, settled, date.isEmpty() ? null : LocalDate.parse(date)));
            }
            final var day = input.readUTF();
            final var at = Instant.parse(input.readUTF());
            end(input);
            return new TaskUsage(
                    id,
                    expires,
                    maxInvocations,
                    maxRequests,
                    maxInput,
                    maxOutput,
                    maxTools,
                    costBudgetDisabled,
                    version == 5,
                    invocations,
                    tools,
                    requests,
                    day.isEmpty() ? null : LocalDate.parse(day),
                    at);
        } catch (final IOException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private record RequestUsage(long input, long output, boolean settled, LocalDate day) {}

    private record TaskUsage(
            String id,
            String expiresAt,
            long maxInvocations,
            long maxRequests,
            long maxInput,
            long maxOutput,
            long maxTools,
            boolean costBudgetDisabled,
            boolean estimatedTokenBudget,
            long invocations,
            long tools,
            List<RequestUsage> requests,
            LocalDate day,
            Instant asOf) {
        private boolean observedTokens() {
            return costBudgetDisabled || estimatedTokenBudget;
        }
    }

    private final class Metadata {
        private final BestieJournal.Inspection inspection;
        private long bytes;

        private Metadata(final BestieJournal.Inspection inspection) {
            this.inspection = inspection;
        }

        private long revision() {
            return inspection.snapshot().revision();
        }

        private List<BestieJournal.Entry> entries(final String kind) {
            return entries(kind, MAX_RECORDS_PER_KIND);
        }

        private List<BestieJournal.Entry> entries(final String kind, final int limit) {
            final var latest = new LinkedHashMap<String, BestieJournal.Entry>();
            for (final var entry : inspection.snapshot().entries()) {
                if (entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(kind)) {
                    // Bound distinct entities, not updates. Never fall back to older versions of excluded records.
                    latest.put(entry.entityId(), entry);
                    if (latest.size() > limit) {
                        throw new IllegalStateException("metadata-record-bound");
                    }
                }
            }
            return List.copyOf(latest.values());
        }

        private BestieJournal.Entry latest(final String kind, final String entityId) {
            for (final var entry : inspection.snapshot().entries().reversed()) {
                if (entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(kind)
                        && entry.entityId().equals(entityId)) {
                    return entry;
                }
            }
            return null;
        }

        private BestieJournal.Entry one(final String kind) {
            final var entries = entries(kind, 1);
            return entries.isEmpty() ? null : entries.getFirst();
        }

        private byte[] bytes(final BestieJournal.Entry entry) {
            final var digest = entry.digests().getFirst();
            final var size = inspection.blobSize(digest);
            if (size > MAX_BLOB_BYTES || size > MAX_SECTION_BYTES - bytes) {
                throw new IllegalStateException("metadata-byte-bound");
            }
            final var content = inspection.readBlob(digest);
            if (content.length != size) {
                throw new IllegalStateException("metadata-size-changed");
            }
            bytes += content.length;
            return content;
        }

        private Map<?, ?> json(final BestieJournal.Entry entry) {
            return object(mapper.fromBytes(Object.class, bytes(entry)));
        }
    }

    private static final class Totals {
        private long consumed;
        private long reserved;

        private void add(final long value, final boolean uncertain) {
            nonnegative(value);
            if (uncertain) {
                reserved = Math.addExact(reserved, value);
            } else {
                consumed = Math.addExact(consumed, value);
            }
        }

        private Map<String, Object> view(final Long ceiling) {
            final var charged = Math.addExact(consumed, reserved);
            return fields(
                    "consumed",
                    consumed,
                    "reserved",
                    reserved,
                    "uncertain",
                    reserved,
                    "uncertaintyScope",
                    "included-in-reserved-not-additive",
                    "charged",
                    charged,
                    "ceiling",
                    ceiling,
                    "remaining",
                    ceiling == null ? null : Math.max(0, nonnegative(ceiling) - charged),
                    "status",
                    ceiling == null ? "partial-missing-ceiling" : "recorded-accounting-not-spending-permission");
        }

        private Map<String, Object> observedView(final long target) {
            return fields(
                    "status", "settled-observations-only-not-hard-bounds", "observed", consumed, "target", target);
        }

        private boolean exhausted(final Long ceiling) {
            return ceiling != null && Math.addExact(consumed, reserved) >= nonnegative(ceiling);
        }
    }

    private Map<String, Object> metadataSection(
            final BestieJournal.Inspection inspection, final Function<Metadata, Map<String, Object>> read) {
        return section(() -> read.apply(new Metadata(inspection)));
    }

    private static Map<String, Object> section(final Supplier<Map<String, Object>> read) {
        try {
            return read.get();
        } catch (final RuntimeException unavailable) {
            return unknown("metadata-unavailable-unsupported-or-bounded");
        }
    }

    private static Map<String, Object> unknown(final String reason) {
        return fields("status", "unknown", "asOf", null, "reasons", List.of(reason));
    }

    private static Map<String, Object> fields(final Object... pairs) {
        final var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    private static Map<?, ?> object(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalStateException("expected-metadata-object");
    }

    private static long number(final Object value) {
        if (value instanceof Number number) {
            return nonnegative(new BigDecimal(number.toString()).longValueExact());
        }
        throw new IllegalStateException("expected-metadata-integer");
    }

    private static String text(final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text && text.length() <= 512 && text.chars().noneMatch(Character::isISOControl)) {
            return text;
        }
        throw new IllegalStateException("expected-bounded-metadata-text");
    }

    private static String instant(final Object value) {
        return value == null ? null : Instant.parse(text(value)).toString();
    }

    private static boolean bool(final Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalStateException("expected-metadata-boolean");
    }

    private static long nonnegative(final long value) {
        if (value < 0) {
            throw new IllegalStateException("negative-accounting");
        }
        return value;
    }

    private static DataInputStream data(final byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }

    private static void version(final DataInputStream input, final int expected) throws IOException {
        if (input.readInt() != expected) {
            throw new IllegalStateException("unsupported-accounting-version");
        }
    }

    private static boolean accountingFlag(final DataInputStream input) throws IOException {
        return switch (input.readUnsignedByte()) {
            case 0 -> false;
            case 1 -> true;
            default -> throw new IllegalStateException("invalid-accounting-flag");
        };
    }

    private static void end(final DataInputStream input) throws IOException {
        if (input.read() != -1) {
            throw new IllegalStateException("unexpected-accounting-trailer");
        }
    }
}
