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
import java.util.function.Function;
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
    private static final String RUN_INPUT_TOKEN_LIMIT = "run-input-token-limit";
    private static final String RUN_OUTPUT_TOKEN_LIMIT = "run-output-token-limit";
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
            final var daily = dailyPolicy(snapshot);
            if (daily == null) {
                throw failure("not-ready", "Pin the daily accounting timezone before monetary limits");
            }
            final var policies = monetaryLimits(snapshot);
            final var previous = policies.get(runId);
            if (previous != null && !previous.equals(limits)) {
                throw failure("invalid-definition", "An admitted monetary envelope cannot be replaced");
            }
            final var run = latest(snapshot, runId);
            if (run != null && run.limits().estimatedTokenBudget()) {
                throw failure("invalid-definition", "Estimated tokens cannot support a monetary reservation");
            }
            if (previous == null && run != null && !run.requests().isEmpty()) {
                throw failure("reconciliation-required", "Cannot invent a price for historical dispatches");
            }
            final var cash = dailyMoney(daily, policies);
            if (previous == null && cash != null && !cash.equals(dailyMoney(limits))) {
                throw failure("invalid-definition", "Monetary envelope does not match the current daily policy");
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
        writeDailyPolicy(requestId, ignored -> limits, null, false, true);
    }

    /** Resolves defaults against the policy in the same journal snapshot used for pinning. */
    public DailyLimits resolveDailyLimits(final String requestId, final UnaryOperator<DailyLimits> policy) {
        return writeDailyPolicy(requestId, policy, null, false, false);
    }

    /**
     * Applies trusted owner ceilings without modifying dates, usage, reservations or admitted prices.
     * An omitted cash ceiling retains existing monetary authority. The resolver may run again on
     * contention and must not apply superseded owner configuration.
     */
    public DailyLimits configureDailyLimits(
            final String requestId, final UnaryOperator<DailyLimits> policy, final DailyMoney money) {
        return writeDailyPolicy(requestId, policy, money, true, false);
    }

    private DailyLimits writeDailyPolicy(
            final String requestId,
            final UnaryOperator<DailyLimits> policy,
            final DailyMoney money,
            final boolean allowChange,
            final boolean recordUnchanged) {
        id(requestId);
        if (money != null
                && (money.currency() == null
                        || !CURRENCY.matcher(money.currency()).matches()
                        || money.maxMicros() < 0)) {
            throw failure("invalid-definition", "An explicit currency and nonnegative daily cash limit are required");
        }
        for (int attempt = 0; attempt < 32; attempt++) {
            final var snapshot = journal.snapshot();
            final var previous = dailyPolicy(snapshot);
            final var limits = policy.apply(previous == null ? null : previous.limits());
            validateDailyLimits(limits);
            final var receipt = snapshot.entries().stream()
                    .filter(entry -> entry.transactionId().equals(requestId))
                    .findFirst()
                    .orElse(null);
            if (receipt != null) {
                if (!receipt.kind().equals(DAILY_KIND)
                        || !receipt.entityId().equals("tasks")
                        || receipt.operation() != BestieJournal.Operation.PUT) {
                    throw failure("invalid-definition", "Daily policy identity was reused");
                }
                final var recorded =
                        decodeDaily(journal.readBlob(receipt.digests().getFirst()));
                if (!recorded.limits().equals(limits) || (money != null && !money.equals(recorded.money()))) {
                    throw failure("invalid-definition", "Daily policy identity was reused");
                }
                return previous.limits(); // A replay cannot reinstall a superseded policy.
            }
            if (previous != null
                    && (!previous.limits().timezone().equals(limits.timezone())
                            || (!allowChange && !previous.limits().equals(limits)))) {
                throw failure("invalid-definition", "The daily timezone or immutable pin cannot be replaced");
            }
            final var storedMoney = previous == null ? null : previous.money();
            final var next = new DailyPolicy(limits, money == null ? storedMoney : money);
            if (!recordUnchanged && next.equals(previous)) {
                return limits;
            }
            if (money != null) {
                final var priorMoney =
                        storedMoney == null ? dailyMoney(previous, monetaryLimits(snapshot)) : storedMoney;
                if (priorMoney != null && !priorMoney.currency().equals(money.currency())) {
                    throw failure("invalid-definition", "The daily accounting currency cannot be replaced");
                }
            }
            try {
                journal.commit(requestId, snapshot.revision(), DAILY_KIND, "tasks", encodeDaily(next));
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
                + (limits.costBudgetDisabled() ? ", costBudgetDisabled=true" : "")
                + (limits.estimatedTokenBudget() ? ", estimatedTokenBudget=true" : "") + "]";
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
            enforceObservedTargets(current);
            if (current.invocations() >= current.limits().maxInvocations()) {
                throw new BudgetDenied(
                        "run-invocation-limit",
                        (long) current.invocations(),
                        current.limits().maxInvocations(),
                        1L,
                        "No invocation slots remain");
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
            enforceObservedTargets(current);
            if (current.invocations() == 0) {
                throw failure("not-ready", "Reserve an invocation before provider work");
            }
            if (current.requests().containsKey(operationId)) {
                throw failure("invalid-definition", "Provider operation identity is already reserved");
            }
            if (current.requests().size() >= current.limits().maxRequests()) {
                throw new BudgetDenied(
                        "run-request-limit",
                        (long) current.requests().size(),
                        current.limits().maxRequests(),
                        1L,
                        "Request limit exhausted");
            }
            if (current.limits().observedTokens()) {
                if (inputTokens != 0 || outputTokens != 0) {
                    throw failure("invalid-definition", "Observed mode reserves request slots only");
                }
            } else {
                final var used = tokenUsage(current);
                enforceLimit(
                        RUN_INPUT_TOKEN_LIMIT,
                        used.input(),
                        current.limits().maxInputTokens(),
                        inputTokens,
                        "Cumulative token budget exhausted",
                        "Token envelope exceeds supported limits");
                enforceLimit(
                        RUN_OUTPUT_TOKEN_LIMIT,
                        used.output(),
                        current.limits().maxOutputTokens(),
                        outputTokens,
                        "Cumulative token budget exhausted",
                        "Token envelope exceeds supported limits");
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
                            || (!current.limits().observedTokens()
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
                throw new BudgetDenied(
                        "run-tool-call-limit",
                        current.toolCalls(),
                        current.limits().maxToolCalls(),
                        1L,
                        "Tool-call budget exhausted");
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
    public static State inspectState(final BestieJournal.Inspection inspection, final String runId) {
        id(runId);
        return inspection.snapshot().entries().reversed().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals(KIND)
                        && e.entityId().equals(runId))
                .findFirst()
                .map(e -> decode(inspection.readBlob(e.digests().getFirst())))
                .orElse(null);
    }

    public static String stateKind() {
        return KIND;
    }

    /** Latest state by run within one observation. An excluded latest PUT never falls back to history. */
    public Function<String, State> projectStates(
            final BestieJournal.Snapshot snapshot, final Function<BestieJournal.Entry, byte[]> content) {
        final var latest = new LinkedHashMap<String, BestieJournal.Entry>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals(KIND)) {
                latest.put(entry.entityId(), entry);
            }
        }
        return runId -> {
            id(runId);
            final var entry = latest.get(runId);
            if (entry == null) {
                return null;
            }
            if (snapshot.exclusions().contains(entry.digests().getFirst())) {
                throw failure("revoked", "Accounting content has been purged");
            }
            return decode(content.apply(entry));
        };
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
            final var daily = dailyPolicy(snapshot);
            final var policy = daily == null ? null : daily.limits();
            if (next.limits().estimatedTokenBudget()
                    && (current == null
                            || next.invocations() > current.invocations()
                            || next.requests().size() > current.requests().size())) {
                checkEstimatedPolicy(snapshot, daily);
            }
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
                Reservation added = null;
                for (final var entry : next.requests().entrySet()) {
                    if (current == null || !current.requests().containsKey(entry.getKey())) {
                        dates.put(entry.getKey(), day);
                        added = entry.getValue();
                    }
                }
                if (added != null) {
                    enforceDaily(policy, runs, day, added, next.limits().observedTokens());
                    final var effectiveNow = observedAt != null && now.isBefore(observedAt) ? observedAt : now;
                    if (effectiveNow.isAfter(now.plusSeconds(60))) {
                        throw failure("not-ready", "Accounting clock moved backwards; no new dispatch permitted");
                    }
                    // Charge the latest observed day and never revive expired run or price authority.
                    if (!effectiveNow.isBefore(expiry(next.limits().expiresAt()))) {
                        throw failure("expired", "Run lifetime budget ended");
                    }
                    enforceMoney(snapshot, daily, runs, day, runId, added, effectiveNow);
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

    private void checkEstimatedPolicy(final BestieJournal.Snapshot snapshot, final DailyPolicy daily) {
        if (daily == null
                || hasHardDailyTokens(daily.limits())
                || dailyMoney(daily, monetaryLimits(snapshot)) != null) {
            throw failure(
                    "unsupported-capability", "Estimated token budgets require no hard daily token or cash ceiling");
        }
    }

    private static boolean hasHardDailyTokens(final DailyLimits limits) {
        return limits.maxInputTokens() != Long.MAX_VALUE || limits.maxOutputTokens() != Long.MAX_VALUE;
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

    private void enforceDaily(
            final DailyLimits limits,
            final Map<String, Stored> runs,
            final LocalDate day,
            final Reservation requested,
            final boolean observedTokens) {
        Long requests = 0L;
        Long input = 0L;
        Long output = 0L;
        for (final var run : runs.values()) {
            for (final var entry : run.state().requests().entrySet()) {
                final var reservation = entry.getValue();
                final var date = run.dates().get(entry.getKey());
                if (date == null || date.equals(day) || !reservation.settled()) {
                    requests = add(requests, 1L);
                    if (run.state().limits().estimatedTokenBudget() && hasHardDailyTokens(limits)) {
                        throw failure(
                                "reconciliation-required",
                                "Estimated usage cannot be charged against a hard daily token ceiling");
                    }
                    if (!run.state().limits().observedTokens()) {
                        input = add(input, reservation.inputTokens());
                        output = add(output, reservation.outputTokens());
                    }
                }
            }
        }
        final var exhausted = "Cross-run daily request/token budget exhausted";
        final var overflow = "Daily token envelope exceeds supported limits";
        enforceLimit("daily-request-limit", requests, limits.maxRequests(), 1L, exhausted, overflow);
        enforceLimit(
                "daily-input-token-limit",
                input,
                limits.maxInputTokens(),
                observedTokens ? 0L : requested.inputTokens(),
                exhausted,
                overflow);
        enforceLimit(
                "daily-output-token-limit",
                output,
                limits.maxOutputTokens(),
                observedTokens ? 0L : requested.outputTokens(),
                exhausted,
                overflow);
    }

    private void enforceMoney(
            final BestieJournal.Snapshot snapshot,
            final DailyPolicy dailyPolicy,
            final Map<String, Stored> runs,
            final LocalDate day,
            final String dispatchRun,
            final Reservation requested,
            final Instant effectiveNow) {
        if (runs.get(dispatchRun).state().limits().costBudgetDisabled()) {
            return;
        }
        final var policies = monetaryLimits(snapshot);
        final var cash = dailyMoney(dailyPolicy, policies);
        if (cash == null) {
            return; // Legacy token-only accounting is not a claim of monetary qualification.
        }
        final var dispatched = policies.get(dispatchRun);
        if (dispatched == null || !effectiveNow.isBefore(expiry(dispatched.validUntil()))) {
            throw failure("not-ready", "A current pinned price qualification is required before dispatch");
        }
        final var requestedMicros = cost(requested, dispatched);
        final var overflow = "Monetary envelope exceeds supported limits";
        Long daily = 0L;
        for (final var entry : runs.entrySet()) {
            final var run = entry.getValue();
            final var dispatch = entry.getKey().equals(dispatchRun);
            if ((run.state().limits().costBudgetDisabled()
                            && !run.state().limits().estimatedTokenBudget())
                    || (!dispatch && run.state().requests().isEmpty())) {
                continue;
            }
            final var price = policies.get(entry.getKey());
            if (price == null) {
                throw failure("reconciliation-required", "Historical dispatch has no qualified price envelope");
            }
            Long cumulative = 0L;
            for (final var request : run.state().requests().entrySet()) {
                final var reservation = request.getValue();
                final var cost = cost(reservation, price);
                cumulative = add(cumulative, cost);
                final var date = run.dates().get(request.getKey());
                if (date == null || date.equals(day) || !reservation.settled()) {
                    daily = add(daily, cost);
                }
            }
            enforceLimit(
                    "run-money-limit",
                    cumulative,
                    price.maxRunMicros(),
                    dispatch ? requestedMicros : Long.valueOf(0),
                    "Cumulative logical-run monetary budget exhausted",
                    overflow);
        }
        enforceLimit(
                "daily-money-limit",
                daily,
                cash.maxMicros(),
                requestedMicros,
                "Cross-run daily monetary budget exhausted",
                overflow);
    }

    private static Long cost(final Reservation reservation, final MonetaryLimits price) {
        try {
            return Math.multiplyExact(
                    Math.addExact(reservation.inputTokens(), reservation.outputTokens()),
                    price.maximumMicrosPerToken());
        } catch (final ArithmeticException overflow) {
            return null;
        }
    }

    private static void enforceLimit(
            final String limit,
            final Long used,
            final long cap,
            final Long requested,
            final String exhausted,
            final String overflow) {
        final var total = add(used, requested);
        if (total == null || total > cap) {
            throw new BudgetDenied(limit, used, cap, requested, total == null ? overflow : exhausted);
        }
    }

    private static Long add(final Long left, final Long right) {
        try {
            return left == null || right == null ? null : Math.addExact(left, right);
        } catch (final ArithmeticException overflow) {
            return null;
        }
    }

    private static TokenUsage tokenUsage(final State state) {
        Long input = 0L;
        Long output = 0L;
        for (final var reservation : state.requests().values()) {
            if (!state.limits().observedTokens() || reservation.settled()) {
                input = add(input, reservation.inputTokens());
                output = add(output, reservation.outputTokens());
            }
        }
        return new TokenUsage(input, output);
    }

    private static void enforceObservedTargets(final State state) {
        if (state.limits().observedTokens()) {
            final var used = tokenUsage(state);
            final var message = "Observed usage reached a cumulative token target";
            if (targetReached(used.input(), state.limits().maxInputTokens())) {
                throw new BudgetDenied(
                        RUN_INPUT_TOKEN_LIMIT, used.input(), state.limits().maxInputTokens(), null, message);
            }
            if (targetReached(used.output(), state.limits().maxOutputTokens())) {
                throw new BudgetDenied(
                        RUN_OUTPUT_TOKEN_LIMIT, used.output(), state.limits().maxOutputTokens(), null, message);
            }
        }
    }

    private static boolean targetReached(final Long used, final long cap) {
        return used == null || used >= cap;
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

    private static DailyMoney dailyMoney(final MonetaryLimits limits) {
        return new DailyMoney(limits.currency(), limits.maxDailyMicros());
    }

    private static DailyMoney dailyMoney(final DailyPolicy daily, final Map<String, MonetaryLimits> prices) {
        // Version-one homes derived their daily cash ceiling from the immutable run price pins.
        final var explicit = daily == null ? null : daily.money();
        final var active = explicit != null
                ? explicit
                : prices.values().stream()
                        .findFirst()
                        .map(RunBudgetLedger::dailyMoney)
                        .orElse(null);
        if (active != null
                && prices.values().stream()
                        .anyMatch(price -> !active.currency().equals(price.currency())
                                || (explicit == null && active.maxMicros() != price.maxDailyMicros()))) {
            throw failure("reconciliation-required", "Conflicting historical daily cash policy");
        }
        return active;
    }

    private byte[] encodeDaily(final DailyPolicy policy) {
        try {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                final var limits = policy.limits();
                final var cash = policy.money();
                output.writeInt(cash == null ? 1 : 2);
                output.writeUTF(limits.timezone());
                output.writeLong(limits.maxRequests());
                output.writeLong(limits.maxInputTokens());
                output.writeLong(limits.maxOutputTokens());
                if (cash != null) {
                    output.writeUTF(cash.currency());
                    output.writeLong(cash.maxMicros());
                }
            }
            return bytes.toByteArray();
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private DailyPolicy dailyPolicy(final BestieJournal.Snapshot snapshot) {
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(DAILY_KIND)
                    && entry.entityId().equals("tasks")) {
                return decodeDaily(journal.readBlob(entry.digests().getFirst()));
            }
        }
        return null;
    }

    private DailyPolicy decodeDaily(final byte[] content) {
        try (final var input = new DataInputStream(new ByteArrayInputStream(content))) {
            final var version = input.readInt();
            if (version != 1 && version != 2) {
                throw failure("reconciliation-required", "Unsupported daily accounting version");
            }
            final var limits = new DailyLimits(input.readUTF(), input.readLong(), input.readLong(), input.readLong());
            final var cash = version == 2 ? new DailyMoney(input.readUTF(), input.readLong()) : null;
            if (input.read() != -1) {
                throw failure("reconciliation-required", "Unexpected daily accounting content");
            }
            return new DailyPolicy(limits, cash);
        } catch (final IOException exception) {
            throw new BestieJournal.JournalException("reconciliation-required", "Unreadable daily policy", exception);
        }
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
                output.writeInt(state.limits().estimatedTokenBudget() ? 5 : 4);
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

    private static State decode(final byte[] bytes) {
        return decodeStored(bytes).state();
    }

    private static Stored decodeStored(final byte[] bytes) {
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var version = input.readInt();
            if (version < 3 || version > 5) {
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
                    version >= 4 && input.readBoolean(),
                    version == 5);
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
            if (version < 3 || version > 5) {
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

    /** A ceiling evaluated against one accounting snapshot. The legacy journal code remains budget-exhausted. */
    public static final class BudgetDenied extends BestieJournal.JournalException {
        private final String limit;
        private final Long used;
        private final Long cap;
        private final Long requested;

        private BudgetDenied(
                final String limit, final Long used, final long cap, final Long requested, final String message) {
            super("budget-exhausted", message);
            this.limit = limit;
            this.used = used;
            this.cap = cap;
            this.requested = requested;
        }

        public String limit() {
            return limit;
        }

        /** Usage before the denied operation, or null if it cannot be represented as a long. */
        public Long used() {
            return used;
        }

        public Long cap() {
            return cap;
        }

        /** Increment in the same units as the cap (micros for money), or null for unknown/unrepresentable usage. */
        public Long requested() {
            return requested;
        }
    }

    private record TokenUsage(Long input, Long output) {}

    private record Stored(State state, Map<String, LocalDate> dates, LocalDate day, Instant observedAt) {}

    private record DailyPolicy(DailyLimits limits, DailyMoney money) {}

    public record DailyMoney(String currency, long maxMicros) {}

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
            boolean costBudgetDisabled,
            boolean estimatedTokenBudget) {
        public Limits(
                final String expiresAt,
                final int maxInvocations,
                final int maxRequests,
                final long maxInputTokens,
                final long maxOutputTokens,
                final long maxToolCalls,
                final boolean costBudgetDisabled) {
            this(
                    expiresAt,
                    maxInvocations,
                    maxRequests,
                    maxInputTokens,
                    maxOutputTokens,
                    maxToolCalls,
                    costBudgetDisabled,
                    false);
        }

        public boolean observedTokens() {
            return costBudgetDisabled || estimatedTokenBudget;
        }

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
            final var used = tokenUsage(this);
            return !targetReached(used.input(), limits.maxInputTokens())
                    && !targetReached(used.output(), limits.maxOutputTokens());
        }
    }
}
