/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Coordinator-owned cumulative reservations. This is accounting, not an admission authorization or a
 * worker transport: callers must validate authority and termination independently before dispatch.
 * Unknown requests remain fully reserved across restarts, continuations and day changes.
 */
public final class RunBudgetLedger {
    private static final String KIND = "run-budget";
    private static final String DAILY_KIND = "run-budget-daily";
    private static final String MONEY_KIND = "run-budget-money";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private final BestieJournal journal;
    private final Clock clock;

    public RunBudgetLedger(final BestieJournal journal, final Clock clock) {
        this.journal = Objects.requireNonNull(journal);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Trusted, independently qualified price envelope. Pin before the first dispatch, not from worker input. */
    public void pinMonetaryLimits(final String requestId, final String runId, final MonetaryLimits limits) {
        id(requestId);
        id(runId);
        if (limits == null
                || limits.currency() == null
                || !CURRENCY.matcher(limits.currency()).matches()
                || limits.maxRunMicros() < 0
                || limits.maxDailyMicros() < 0
                || limits.maximumMicrosPerToken() < 0
                || limits.qualification() == null) {
            throw failure("invalid-definition", "A finite qualified monetary envelope is required");
        }
        id(limits.qualification());
        expiry(limits.validUntil());
        final var bytes = encodeMoney(limits);
        for (int attempt = 0; attempt < 32; attempt++) {
            final var snapshot = journal.snapshot();
            final var receipt = snapshot.entries().stream()
                    .filter(entry -> entry.transactionId().equals(requestId))
                    .findFirst()
                    .orElse(null);
            if (receipt != null) {
                if (!receipt.kind().equals(MONEY_KIND)
                        || !receipt.entityId().equals(runId)
                        || !Arrays.equals(
                                bytes, journal.readBlob(receipt.digests().getFirst()))) {
                    throw failure("invalid-definition", "Monetary policy identity was reused");
                }
                return;
            }
            if (!clock.instant().isBefore(expiry(limits.validUntil()))) {
                throw failure("expired", "Price qualification expired");
            }
            if (dailyLimits(snapshot) == null) {
                throw failure("not-ready", "Pin the daily accounting timezone before monetary limits");
            }
            final var policies = monetaryLimits(snapshot);
            final var previous = policies.get(runId);
            if (previous != null && !previous.equals(limits)) {
                throw failure("invalid-definition", "An admitted monetary envelope cannot be replaced");
            }
            if (previous == null
                    && latest(snapshot, runId) != null
                    && !latest(snapshot, runId).requests().isEmpty()) {
                throw failure("reconciliation-required", "Cannot invent a price for historical dispatches");
            }
            if (policies.values().stream()
                    .anyMatch(policy -> !policy.currency().equals(limits.currency())
                            || policy.maxDailyMicros() != limits.maxDailyMicros())) {
                throw failure("invalid-definition", "Home-wide monetary currency and daily ceiling are immutable");
            }
            try {
                journal.commit(requestId, snapshot.revision(), MONEY_KIND, runId, bytes);
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw failure("not-ready", "Concurrent writers prevented monetary policy pinning");
    }

    /**
     * Pins the home-wide task budget before any worker dispatch. This is trusted operator policy,
     * not a task-supplied limit. Once pinned it cannot be removed or replaced through this API.
     * Existing undated reservations are conservatively charged every day, including settled usage.
     */
    public void pinDailyLimits(final String requestId, final DailyLimits limits) {
        pinDailyLimits(requestId, ignored -> limits, false);
    }

    /** Resolves defaults against the policy in the same journal snapshot used for pinning. */
    public DailyLimits resolveDailyLimits(final String requestId, final UnaryOperator<DailyLimits> policy) {
        return pinDailyLimits(requestId, policy, true);
    }

    private DailyLimits pinDailyLimits(
            final String requestId, final UnaryOperator<DailyLimits> policy, final boolean reusePinned) {
        id(requestId);
        for (int attempt = 0; attempt < 32; attempt++) {
            final var snapshot = journal.snapshot();
            final var previous = dailyLimits(snapshot);
            final var limits = policy.apply(previous);
            validateDailyLimits(limits);
            final var bytes = encodeDaily(limits);
            final var receipt = snapshot.entries().stream()
                    .filter(entry -> entry.transactionId().equals(requestId))
                    .findFirst()
                    .orElse(null);
            if (receipt != null) {
                if (!receipt.kind().equals(DAILY_KIND)
                        || !receipt.entityId().equals("tasks")
                        || !Arrays.equals(
                                bytes, journal.readBlob(receipt.digests().getFirst()))) {
                    throw failure("invalid-definition", "Daily policy identity was reused");
                }
                return limits;
            }
            if (previous != null) {
                if (!previous.equals(limits)) {
                    throw failure("invalid-definition", "The pinned daily budget cannot be replaced");
                }
                if (reusePinned) {
                    return previous;
                }
            }
            try {
                journal.commit(requestId, snapshot.revision(), DAILY_KIND, "tasks", bytes);
                return limits;
            } catch (final BestieJournal.JournalException exception) {
                if (!exception.code().equals("stale-revision")) {
                    throw exception;
                }
            }
        }
        throw failure("not-ready", "Concurrent state writers prevented daily policy pinning");
    }

    private void validateDailyLimits(final DailyLimits limits) {
        if (limits == null || limits.maxRequests() < 0 || limits.maxInputTokens() < 0 || limits.maxOutputTokens() < 0) {
            throw failure("invalid-definition", "A nonnegative daily budget is required");
        }
        try {
            ZoneId.of(limits.timezone());
        } catch (final DateTimeException | NullPointerException invalid) {
            throw failure("invalid-definition", "An explicit budget timezone is required");
        }
    }

    /** Called only after admission has resolved a finite envelope; does not launch anything. */
    public State open(final String requestId, final String runId, final Limits limits) {
        id(requestId);
        id(runId);
        validate(limits);
        // Retain the version-three hard-mode receipt binding across the record extension.
        final var binding = "open|Limits[expiresAt=" + limits.expiresAt()
                + ", maxInvocations=" + limits.maxInvocations() + ", maxRequests=" + limits.maxRequests()
                + ", maxInputTokens=" + limits.maxInputTokens() + ", maxOutputTokens=" + limits.maxOutputTokens()
                + ", maxToolCalls=" + limits.maxToolCalls()
                + (limits.costBudgetDisabled() ? ", costBudgetDisabled=true]" : "]");
        return update(requestId, runId, binding, current -> {
            if (current != null) {
                if (!current.limits().equals(limits)) {
                    throw failure("invalid-definition", "An admitted budget cannot be replaced");
                }
                return current;
            }
            return new State(runId, limits, 0, 0, Map.of());
        });
    }

    /** A slot is never refunded on ambiguous launch or cancellation. */
    public State beginInvocation(final String requestId, final String runId) {
        return update(requestId, runId, "invocation", current -> {
            available(current);
            if (current.limits().costBudgetDisabled() && !current.tokenBudgetRemaining()) {
                throw failure("budget-exhausted", "Observed usage reached a cumulative token target");
            }
            if (current.invocations() >= current.limits().maxInvocations()) {
                throw failure("budget-exhausted", "No invocation slots remain");
            }
            return new State(
                    runId, current.limits(), current.invocations() + 1, current.toolCalls(), current.requests());
        });
    }

    /** Reserve the provider's entire bounded input/output envelope BEFORE sending a request. */
    public State reserveRequest(
            final String requestId,
            final String runId,
            final String operationId,
            final long inputTokens,
            final long outputTokens) {
        id(operationId);
        if (inputTokens < 0 || outputTokens < 0) {
            throw failure("invalid-definition", "Token reservation cannot be negative");
        }
        return update(requestId, runId, "request|" + operationId + "|" + inputTokens + "|" + outputTokens, current -> {
            available(current);
            if (current.limits().costBudgetDisabled() && !current.tokenBudgetRemaining()) {
                throw failure("budget-exhausted", "Observed usage reached a cumulative token target");
            }
            if (current.invocations() == 0) {
                throw failure("not-ready", "Reserve an invocation before provider work");
            }
            if (current.requests().containsKey(operationId)) {
                throw failure("invalid-definition", "Provider operation identity is already reserved");
            }
            if (current.requests().size() >= current.limits().maxRequests()) {
                throw failure("budget-exhausted", "Request limit exhausted");
            }
            if (current.limits().costBudgetDisabled() && (inputTokens != 0 || outputTokens != 0)) {
                throw failure("invalid-definition", "Observed mode reserves request slots only");
            }
            long input = inputTokens;
            long output = outputTokens;
            try {
                if (!current.limits().costBudgetDisabled()) {
                    for (final var reservation : current.requests().values()) {
                        input = Math.addExact(input, reservation.inputTokens());
                        output = Math.addExact(output, reservation.outputTokens());
                    }
                }
            } catch (final ArithmeticException overflow) {
                throw failure("budget-exhausted", "Token envelope exceeds supported limits");
            }
            if (!current.limits().costBudgetDisabled()
                    && (input > current.limits().maxInputTokens()
                            || output > current.limits().maxOutputTokens())) {
                throw failure("budget-exhausted", "Cumulative token budget exhausted");
            }
            final var reservations = new LinkedHashMap<>(current.requests());
            reservations.put(operationId, new Reservation(inputTokens, outputTokens, false));
            return new State(runId, current.limits(), current.invocations(), current.toolCalls(), reservations);
        });
    }

    /** Hard mode releases only qualified receipts. Soft mode durably records provider observations,
     * without interpreting them as token bounds or monetary settlement. Request count stays in both modes. */
    public State settleRequest(
            final String requestId,
            final String runId,
            final String operationId,
            final long actualInputTokens,
            final long actualOutputTokens) {
        id(operationId);
        return update(
                requestId,
                runId,
                "settle|" + operationId + "|" + actualInputTokens + "|" + actualOutputTokens,
                current -> {
                    if (current == null || !current.requests().containsKey(operationId)) {
                        throw failure("invalid-definition", "Unknown request reservation");
                    }
                    final var previous = current.requests().get(operationId);
                    if (actualInputTokens < 0
                            || actualOutputTokens < 0
                            || (!current.limits().costBudgetDisabled()
                                    && (actualInputTokens > previous.inputTokens()
                                            || actualOutputTokens > previous.outputTokens()))) {
                        throw failure("reconciliation-required", "Usage is outside its reserved envelope");
                    }
                    if (previous.settled()) {
                        if (previous.inputTokens() != actualInputTokens
                                || previous.outputTokens() != actualOutputTokens) {
                            throw failure("reconciliation-required", "A settled usage receipt cannot be rewritten");
                        }
                        return current;
                    }
                    final var reservations = new LinkedHashMap<>(current.requests());
                    reservations.put(operationId, new Reservation(actualInputTokens, actualOutputTokens, true));
                    return new State(runId, current.limits(), current.invocations(), current.toolCalls(), reservations);
                });
    }

    public State reserveToolCall(final String requestId, final String runId) {
        return update(requestId, runId, "tool", current -> {
            available(current);
            if (current.invocations() == 0) {
                throw failure("not-ready", "Reserve an invocation before tool work");
            }
            if (current.toolCalls() >= current.limits().maxToolCalls()) {
                throw failure("budget-exhausted", "Tool-call budget exhausted");
            }
            return new State(
                    runId, current.limits(), current.invocations(), current.toolCalls() + 1, current.requests());
        });
    }

    public State state(final String runId) {
        id(runId);
        return latest(journal.snapshot(), runId);
    }

    /** Read-only accounting join; uses the owner codec without running journal recovery. */
    public State inspectState(final BestieJournal.Inspection inspection, final String runId) {
        id(runId);
        return inspection.snapshot().entries().reversed().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(KIND)
                        && e.entityId().equals(runId))
                .findFirst()
                .map(e -> decode(inspection.readBlob(e.digests().getFirst())))
                .orElse(null);
    }

    private State update(
            final String requestId, final String runId, final String binding, final UnaryOperator<State> operation) {
        id(requestId);
        id(runId);
        for (int attempt = 0; attempt < 32; attempt++) {
            final var snapshot = journal.snapshot();
            final var receipt = snapshot.entries().stream()
                    .filter(entry -> entry.transactionId().equals(requestId))
                    .findFirst()
                    .orElse(null);
            if (receipt != null) {
                if (!receipt.kind().equals(KIND) || !receipt.entityId().equals(runId)) {
                    throw failure("invalid-definition", "Request identity belongs to another operation");
                }
                final var content = journal.readBlob(receipt.digests().getFirst());
                if (!binding.equals(binding(content))) {
                    throw failure("invalid-definition", "Request identity was reused with different arguments");
                }
                return decode(content);
            }
            final var stored = latestStored(snapshot, runId);
            final var current = stored == null ? null : stored.state();
            final var next = operation.apply(current);
            final var dates = new LinkedHashMap<String, LocalDate>();
            if (stored != null) {
                dates.putAll(stored.dates());
            }
            final var policy = dailyLimits(snapshot);
            LocalDate day = stored == null ? null : stored.day();
            final var now = clock.instant();
            Instant observedAt = stored == null ? null : stored.observedAt();
            if (policy != null) {
                final var runs = latestRuns(snapshot);
                day = LocalDate.ofInstant(now, ZoneId.of(policy.timezone()));
                for (final var run : runs.values()) {
                    if (run.observedAt() != null
                            && (observedAt == null || run.observedAt().isAfter(observedAt))) {
                        observedAt = run.observedAt();
                    }
                    if (run.day() != null && run.day().isAfter(day)) {
                        day = run.day(); // Clock rollback never reopens a previous allowance.
                    }
                }
                boolean added = false;
                for (final var key : next.requests().keySet()) {
                    if (current == null || !current.requests().containsKey(key)) {
                        dates.put(key, day);
                        added = true;
                    }
                }
                if (added) {
                    runs.put(runId, new Stored(next, dates, day, now));
                    enforceDaily(policy, runs, day);
                    enforceMoney(snapshot, runs, day, runId);
                    if (observedAt != null && now.isBefore(observedAt)) {
                        throw failure("not-ready", "Accounting clock moved backwards; no new dispatch permitted");
                    }
                }
            }
            if (observedAt == null || now.isAfter(observedAt)) {
                observedAt = now;
            }
            try {
                journal.commit(
                        requestId, snapshot.revision(), KIND, runId, encode(next, binding, dates, day, observedAt));
                return next;
            } catch (final BestieJournal.JournalException exception) {
                if (!exception.code().equals("stale-revision")) {
                    throw exception;
                }
            }
        }
        throw failure("not-ready", "Concurrent state writers prevented a bounded accounting update");
    }

    private State latest(final BestieJournal.Snapshot snapshot, final String runId) {
        final var stored = latestStored(snapshot, runId);
        return stored == null ? null : stored.state();
    }

    private Stored latestStored(final BestieJournal.Snapshot snapshot, final String runId) {
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(KIND)
                    && entry.entityId().equals(runId)) {
                return decodeStored(journal.readBlob(entry.digests().getFirst()));
            }
        }
        return null;
    }

    private Map<String, Stored> latestRuns(final BestieJournal.Snapshot snapshot) {
        final var runs = new LinkedHashMap<String, Stored>();
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(KIND)
                    && !runs.containsKey(entry.entityId())) {
                runs.put(
                        entry.entityId(),
                        decodeStored(journal.readBlob(entry.digests().getFirst())));
            }
        }
        return runs;
    }

    private void enforceDaily(final DailyLimits limits, final Map<String, Stored> runs, final LocalDate day) {
        long requests = 0;
        long input = 0;
        long output = 0;
        try {
            for (final var run : runs.values()) {
                for (final var entry : run.state().requests().entrySet()) {
                    final var reservation = entry.getValue();
                    final var date = run.dates().get(entry.getKey());
                    if (date == null || date.equals(day) || !reservation.settled()) {
                        requests = Math.addExact(requests, 1);
                        if (!run.state().limits().costBudgetDisabled()) {
                            input = Math.addExact(input, reservation.inputTokens());
                            output = Math.addExact(output, reservation.outputTokens());
                        }
                    }
                }
            }
        } catch (final ArithmeticException overflow) {
            throw failure("budget-exhausted", "Daily token envelope exceeds supported limits");
        }
        if (requests > limits.maxRequests() || input > limits.maxInputTokens() || output > limits.maxOutputTokens()) {
            throw failure("budget-exhausted", "Cross-run daily request/token budget exhausted");
        }
    }

    private void enforceMoney(
            final BestieJournal.Snapshot snapshot,
            final Map<String, Stored> runs,
            final LocalDate day,
            final String dispatchRun) {
        if (runs.get(dispatchRun).state().limits().costBudgetDisabled()) {
            return;
        }
        final var policies = monetaryLimits(snapshot);
        if (policies.isEmpty()) {
            return; // Legacy token-only accounting is not a claim of monetary qualification.
        }
        final var dispatched = policies.get(dispatchRun);
        if (dispatched == null || !clock.instant().isBefore(expiry(dispatched.validUntil()))) {
            throw failure("not-ready", "A current pinned price qualification is required before dispatch");
        }
        long daily = 0;
        try {
            for (final var entry : runs.entrySet()) {
                final var run = entry.getValue();
                if (run.state().limits().costBudgetDisabled()
                        || run.state().requests().isEmpty()) {
                    continue;
                }
                final var price = policies.get(entry.getKey());
                if (price == null) {
                    throw failure("reconciliation-required", "Historical dispatch has no qualified price envelope");
                }
                long cumulative = 0;
                for (final var request : run.state().requests().entrySet()) {
                    final var reservation = request.getValue();
                    final var cost = Math.multiplyExact(
                            Math.addExact(reservation.inputTokens(), reservation.outputTokens()),
                            price.maximumMicrosPerToken());
                    cumulative = Math.addExact(cumulative, cost);
                    final var date = run.dates().get(request.getKey());
                    if (date == null || date.equals(day) || !reservation.settled()) {
                        daily = Math.addExact(daily, cost);
                    }
                }
                if (cumulative > price.maxRunMicros()) {
                    throw failure("budget-exhausted", "Cumulative logical-run monetary budget exhausted");
                }
            }
        } catch (final ArithmeticException overflow) {
            throw failure("budget-exhausted", "Monetary envelope exceeds supported limits");
        }
        if (daily > dispatched.maxDailyMicros()) {
            throw failure("budget-exhausted", "Cross-run daily monetary budget exhausted");
        }
    }

    private byte[] encodeMoney(final MonetaryLimits limits) {
        try {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                output.writeInt(1);
                output.writeUTF(limits.currency());
                output.writeLong(limits.maxRunMicros());
                output.writeLong(limits.maxDailyMicros());
                output.writeLong(limits.maximumMicrosPerToken());
                output.writeUTF(limits.validUntil());
                output.writeUTF(limits.qualification());
            }
            return bytes.toByteArray();
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private Map<String, MonetaryLimits> monetaryLimits(final BestieJournal.Snapshot snapshot) {
        final var policies = new LinkedHashMap<String, MonetaryLimits>();
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !entry.kind().equals(MONEY_KIND)
                    || policies.containsKey(entry.entityId())) {
                continue;
            }
            try (final var input = new DataInputStream(
                    new ByteArrayInputStream(journal.readBlob(entry.digests().getFirst())))) {
                if (input.readInt() != 1) {
                    throw failure("reconciliation-required", "Unsupported monetary policy version");
                }
                policies.put(
                        entry.entityId(),
                        new MonetaryLimits(
                                input.readUTF(),
                                input.readLong(),
                                input.readLong(),
                                input.readLong(),
                                input.readUTF(),
                                input.readUTF()));
                if (input.read() != -1) {
                    throw failure("reconciliation-required", "Unexpected monetary accounting content");
                }
            } catch (final IOException failure) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Unreadable monetary policy", failure);
            }
        }
        return policies;
    }

    private byte[] encodeDaily(final DailyLimits limits) {
        try {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                output.writeInt(1);
                output.writeUTF(limits.timezone());
                output.writeLong(limits.maxRequests());
                output.writeLong(limits.maxInputTokens());
                output.writeLong(limits.maxOutputTokens());
            }
            return bytes.toByteArray();
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private DailyLimits dailyLimits(final BestieJournal.Snapshot snapshot) {
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals(DAILY_KIND)) {
                try (final var input = new DataInputStream(new ByteArrayInputStream(
                        journal.readBlob(entry.digests().getFirst())))) {
                    if (input.readInt() != 1) {
                        throw failure("reconciliation-required", "Unsupported daily accounting version");
                    }
                    final var limits =
                            new DailyLimits(input.readUTF(), input.readLong(), input.readLong(), input.readLong());
                    if (input.read() != -1) {
                        throw failure("reconciliation-required", "Unexpected daily accounting content");
                    }
                    return limits;
                } catch (final IOException exception) {
                    throw new BestieJournal.JournalException(
                            "reconciliation-required", "Unreadable daily policy", exception);
                }
            }
        }
        return null;
    }

    private void available(final State state) {
        if (state == null) {
            throw failure("not-ready", "Run has no admitted accounting envelope");
        }
        if (!clock.instant().isBefore(Instant.parse(state.limits().expiresAt()))) {
            throw failure("expired", "The original logical-run lifetime ended");
        }
    }

    private void validate(final Limits limits) {
        if (limits == null
                || limits.expiresAt() == null
                || !clock.instant().isBefore(expiry(limits.expiresAt()))
                || limits.maxInvocations() < 1
                || limits.maxInvocations() > 1024
                || limits.maxRequests() < 0
                || limits.maxRequests() > 10000
                || limits.maxInputTokens() < 0
                || limits.maxOutputTokens() < 0
                || limits.maxToolCalls() < 0) {
            throw failure("invalid-definition", "A finite nonnegative future budget is required");
        }
    }

    private byte[] encode(
            final State state,
            final String binding,
            final Map<String, LocalDate> dates,
            final LocalDate day,
            final Instant observedAt) {
        try {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                output.writeInt(4);
                output.writeUTF(binding);
                output.writeUTF(state.runId());
                output.writeUTF(Instant.parse(state.limits().expiresAt()).toString());
                output.writeInt(state.limits().maxInvocations());
                output.writeInt(state.limits().maxRequests());
                output.writeLong(state.limits().maxInputTokens());
                output.writeLong(state.limits().maxOutputTokens());
                output.writeLong(state.limits().maxToolCalls());
                output.writeBoolean(state.limits().costBudgetDisabled());
                output.writeInt(state.invocations());
                output.writeLong(state.toolCalls());
                output.writeInt(state.requests().size());
                for (final var entry : state.requests().entrySet()) {
                    output.writeUTF(entry.getKey());
                    output.writeLong(entry.getValue().inputTokens());
                    output.writeLong(entry.getValue().outputTokens());
                    output.writeBoolean(entry.getValue().settled());
                    final var date = dates.get(entry.getKey());
                    output.writeUTF(date == null ? "" : date.toString());
                }
                output.writeUTF(day == null ? "" : day.toString());
                output.writeUTF(observedAt.toString());
            }
            return bytes.toByteArray();
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private State decode(final byte[] bytes) {
        return decodeStored(bytes).state();
    }

    private Stored decodeStored(final byte[] bytes) {
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var version = input.readInt();
            if (version != 3 && version != 4) {
                throw failure("reconciliation-required", "Unsupported accounting version");
            }
            input.readUTF();
            final var runId = input.readUTF();
            final var limits = new Limits(
                    input.readUTF(),
                    input.readInt(),
                    input.readInt(),
                    input.readLong(),
                    input.readLong(),
                    input.readLong(),
                    version >= 4 && input.readBoolean());
            final var invocations = input.readInt();
            final var tools = input.readLong();
            final var count = input.readInt();
            if (count < 0 || count > 10000) {
                throw failure("reconciliation-required", "Invalid stored request count");
            }
            final var requests = new LinkedHashMap<String, Reservation>();
            final var dates = new LinkedHashMap<String, LocalDate>();
            for (int i = 0; i < count; i++) {
                final var key = input.readUTF();
                if (requests.putIfAbsent(key, new Reservation(input.readLong(), input.readLong(), input.readBoolean()))
                        != null) {
                    throw failure("reconciliation-required", "Duplicate accounting operation");
                }
                final var date = input.readUTF();
                if (!date.isEmpty()) {
                    dates.put(key, LocalDate.parse(date));
                }
            }
            final var storedDay = input.readUTF();
            final var observedAt = Instant.parse(input.readUTF());
            if (input.read() != -1) {
                throw failure("reconciliation-required", "Unexpected accounting content");
            }
            return new Stored(
                    new State(runId, limits, invocations, tools, requests),
                    dates,
                    storedDay.isEmpty() ? null : LocalDate.parse(storedDay),
                    observedAt);
        } catch (final IOException | DateTimeException exception) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Unreadable committed accounting", exception);
        }
    }

    private Instant expiry(final String value) {
        try {
            return Instant.parse(value);
        } catch (final DateTimeParseException | NullPointerException exception) {
            throw failure("invalid-definition", "Budget expiry must be a UTC instant");
        }
    }

    private static void id(final String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw failure("invalid-definition", "Expected an opaque identifier");
        }
    }

    private String binding(final byte[] bytes) {
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var version = input.readInt();
            if (version != 3 && version != 4) {
                throw failure("reconciliation-required", "Unsupported accounting version");
            }
            return input.readUTF();
        } catch (final IOException exception) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Unreadable operation binding", exception);
        }
    }

    private static BestieJournal.JournalException failure(final String code, final String message) {
        return new BestieJournal.JournalException(code, message);
    }

    private record Stored(State state, Map<String, LocalDate> dates, LocalDate day, Instant observedAt) {}

    @JsonModel
    public record DailyLimits(String timezone, long maxRequests, long maxInputTokens, long maxOutputTokens) {}

    @JsonModel
    public record MonetaryLimits(
            String currency,
            long maxRunMicros,
            long maxDailyMicros,
            long maximumMicrosPerToken,
            String validUntil,
            String qualification) {}

    @JsonModel
    public record Limits(
            String expiresAt,
            int maxInvocations,
            int maxRequests,
            long maxInputTokens,
            long maxOutputTokens,
            long maxToolCalls,
            boolean costBudgetDisabled) {
        public Limits(
                final String expiresAt,
                final int maxInvocations,
                final int maxRequests,
                final long maxInputTokens,
                final long maxOutputTokens,
                final long maxToolCalls) {
            this(expiresAt, maxInvocations, maxRequests, maxInputTokens, maxOutputTokens, maxToolCalls, false);
        }
    }

    @JsonModel
    public record Reservation(long inputTokens, long outputTokens, boolean settled) {}

    @JsonModel
    public record State(
            String runId, Limits limits, int invocations, long toolCalls, Map<String, Reservation> requests) {
        public State {
            requests = Collections.unmodifiableMap(new LinkedHashMap<>(requests));
        }

        /** Soft targets use durable observations only; a crossing receipt is always retained. */
        public boolean tokenBudgetRemaining() {
            long input = 0;
            long output = 0;
            try {
                for (final var reservation : requests.values()) {
                    if (!limits.costBudgetDisabled() || reservation.settled()) {
                        input = Math.addExact(input, reservation.inputTokens());
                        output = Math.addExact(output, reservation.outputTokens());
                    }
                }
            } catch (final ArithmeticException overflow) {
                return false;
            }
            return input < limits.maxInputTokens() && output < limits.maxOutputTokens();
        }
    }
}
