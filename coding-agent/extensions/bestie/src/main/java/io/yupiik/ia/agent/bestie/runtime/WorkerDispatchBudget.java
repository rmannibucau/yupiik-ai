/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.llm.client.model.Usage;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** No reservation is released on exception, cancellation, missing usage or ambiguous transport failure. */
public final class WorkerDispatchBudget implements TaskDispatchBudget {
    private final ProviderConfiguration provider;
    private final WorkerSessionPin pin;
    private final String model;
    private final Accounting accounting;
    private final Runnable authorizeDispatch;
    private final WorkerRouteQualification qualification;
    private final boolean observedTokens;
    private final Map<String, WorkerRouteQualification.Bounds> pending = new ConcurrentHashMap<>();
    private final Set<String> countAttempts = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean countAccountingUncertain = new AtomicBoolean();
    private final ReentrantLock settlementLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();

    public WorkerDispatchBudget(
            final ProviderConfiguration provider, final WorkerSessionPin pin, final WorkerControl control) {
        this(provider, pin, control, () -> {});
    }

    public WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final WorkerControl control,
            final Runnable authorizeDispatch) {
        this(provider, pin, control, authorizeDispatch, null);
    }

    /** Trusted composition handoff; no route is qualified by the legacy constructors. */
    public WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final WorkerControl control,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification) {
        this(provider, pin, control, authorizeDispatch, qualification, false);
    }

    WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final WorkerControl control,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification,
            final boolean compaction) {
        this(provider, pin, control, authorizeDispatch, qualification, compaction, false);
    }

    WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final WorkerControl control,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification,
            final boolean compaction,
            final boolean estimatedTokenBudget) {
        this(
                provider,
                pin,
                new Accounting() {
                    @Override
                    public boolean cancelled() {
                        return control.cancelled();
                    }

                    @Override
                    public String reserve(final long input, final long output) {
                        return control.reserveRequest(input, output);
                    }

                    @Override
                    public String reserveCountOnly() {
                        // Authenticated durable request slot. In the pinned FREE_REQUEST_COUNT mode
                        // these legacy token columns are unused, NOT a receipt for zero token usage.
                        // Close count accounting before sending: no token or monetary debt can be
                        // released by a later usage receipt, and the request slot is never refunded.
                        final var id = control.reserveRequest(0, 0);
                        control.settleRequest(id, 0, 0);
                        return id;
                    }

                    @Override
                    public void settle(final String id, final long input, final long output) {
                        control.settleRequest(id, input, output);
                    }

                    @Override
                    public void observe(final String id, final long input, final long output) {
                        control.settleRequest(id, input, output);
                    }

                    @Override
                    public void tool() {
                        control.reserveTool();
                    }
                },
                authorizeDispatch,
                qualification,
                compaction,
                estimatedTokenBudget);
    }

    /** Trusted accounting boundary; production uses the authenticated WorkerControl constructor. */
    public WorkerDispatchBudget(
            final ProviderConfiguration provider, final WorkerSessionPin pin, final Accounting accounting) {
        this(provider, pin, accounting, () -> {});
    }

    public WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final Accounting accounting,
            final Runnable authorizeDispatch) {
        this(provider, pin, accounting, authorizeDispatch, null);
    }

    public WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final Accounting accounting,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification) {
        this(provider, pin, accounting, authorizeDispatch, qualification, false);
    }

    WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final Accounting accounting,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification,
            final boolean compaction) {
        this(provider, pin, accounting, authorizeDispatch, qualification, compaction, false);
    }

    WorkerDispatchBudget(
            final ProviderConfiguration provider,
            final WorkerSessionPin pin,
            final Accounting accounting,
            final Runnable authorizeDispatch,
            final WorkerRouteQualification qualification,
            final boolean compaction,
            final boolean estimatedTokenBudget) {
        this.provider = Objects.requireNonNull(provider);
        this.pin = Objects.requireNonNull(pin);
        this.model = Objects.requireNonNull(compaction ? pin.compactionModel() : pin.model());
        this.accounting = Objects.requireNonNull(accounting);
        this.authorizeDispatch = Objects.requireNonNull(authorizeDispatch);
        this.qualification = qualification;
        this.observedTokens = pin.costBudgetDisabled() || estimatedTokenBudget;
        if (pin.inputUpperBound() <= 0 || pin.outputUpperBound() <= 0) {
            throw new IllegalArgumentException("Positive dispatch bounds required");
        }
        if (pin.countOnly()) {
            if (estimatedTokenBudget) {
                throw new IllegalArgumentException("Estimated tokens are not a free request-count policy");
            }
            pin.requestPolicy().checkRoute(provider, model);
        }
    }

    @Override
    public boolean sharedDialect() {
        return true;
    }

    @Override
    public void observeUsage(final String operation, final Usage usage) {
        if (!observedTokens) {
            return;
        }
        settlementLock.lock();
        try {
            if (operation == null || !countAttempts.contains(operation)) {
                throw new IllegalStateException("Unknown or already observed provider attempt");
            }
            if (usage == null
                    || usage.promptTokens() == null
                    || usage.promptTokens() < 0
                    || usage.completionTokens() == null
                    || usage.completionTokens() < 0
                    || usage.contextInput() < 0) {
                throw new IllegalStateException("Invalid observed provider usage");
            }
            // Observations are provider reports, including cached/reasoning usage, never a price receipt.
            accounting.observe(
                    operation, Math.max(usage.promptTokens(), usage.contextInput()), usage.completionTokens());
            countAttempts.remove(operation);
        } finally {
            settlementLock.unlock();
        }
    }

    @Override
    public long inputLimit() {
        // Conservative transport byte ceiling only; this number never establishes a token bound.
        return observedTokens
                ? 16L * 1024 * 1024
                : pin.countOnly() ? pin.requestPolicy().maxRequestBytes() : pin.inputUpperBound();
    }

    @Override
    public int outputLimit() {
        return pin.outputUpperBound();
    }

    @Override
    public String reserve(
            final ChatCompletionRequest request, final ProviderConfiguration actual, final ApiFlavor flavor) {
        throw new IllegalStateException("unsupported-capability: exact wire qualification required");
    }

    @Override
    public String reserveWire(
            final ChatCompletionRequest request,
            final ProviderConfiguration actual,
            final ApiFlavor flavor,
            final byte[] body) {
        checkActive();
        if ((!observedTokens && !pin.countOnly() && qualification == null)
                || body == null
                || body.length == 0
                || body.length > inputLimit()) {
            throw new IllegalStateException("unsupported-capability: exact wire qualification required");
        }
        if (request == null
                || !provider.equals(actual)
                || !pin.providerId().equals(actual.id())
                || !pin.endpoint().equals(actual.baseUrl())
                || flavor != expectedFlavor()
                || !model.equals(request.model())
                || request.maxTokens() == null
                || request.maxTokens() <= 0
                || request.maxTokens() > pin.outputUpperBound()
                || Boolean.TRUE.equals(request.stream())) {
            throw new IllegalStateException("unsupported-capability: unpinned provider attempt");
        }
        if (observedTokens) {
            return reserveObserved();
        }
        if (pin.countOnly()) {
            return reserveCountOnly();
        }
        final var bounds = qualification.qualify(actual, request, flavor, body.clone());
        if (bounds == null
                || bounds.inputTokens() > pin.inputUpperBound()
                || bounds.outputTokens() > pin.outputUpperBound()
                || bounds.outputTokens() > request.maxTokens()) {
            throw new IllegalStateException("unsupported-capability: qualified bounds exceed pinned budget");
        }
        checkActive();
        final var id = Objects.requireNonNull(accounting.reserve(bounds.inputTokens(), bounds.outputTokens()));
        if (pending.putIfAbsent(id, bounds) != null) {
            throw new IllegalStateException("Duplicate dispatch reservation");
        }
        checkActive();
        return id;
    }

    @Override
    public void settle(final String operation, final Usage usage) {
        settle(operation, usage, false);
    }

    @Override
    public void settleDetailedUsage(final String operation, final Usage usage) {
        settle(operation, usage, true);
    }

    private void settle(final String operation, final Usage usage, final boolean detailedWireReceipt) {
        if (observedTokens) {
            return; // Soft usage is recorded by observeUsage, never settled as a hard reservation.
        }
        settlementLock.lock();
        try {
            if (pin.countOnly()) {
                if (detailedWireReceipt) {
                    return;
                }
                if (operation == null || !countAttempts.remove(operation)) {
                    throw new IllegalStateException("Unknown or already observed provider attempt");
                }
                // Even a syntactically complete receipt is not token qualification in count mode.
                // Core/session observations retain reported usage; never feed it into token refunds.
                return;
            }
            final var bounds = operation == null ? null : pending.get(operation);
            if (bounds == null) {
                throw new IllegalStateException("Unknown or already settled provider attempt");
            }
            final var aggregate = bounds.settlement() == WorkerRouteQualification.Settlement.COMPLETE_AGGREGATE_TOTAL;
            if (detailedWireReceipt && !aggregate) {
                return; // No per-attempt price qualification for this breakdown. Keep the reservation.
            }
            // The library's core/UI Usage mapper fills absent counters with zero. Never use that mapper here.
            // Per-attempt qualification must establish that these counters cover the entire bill.
            if (bounds.settlement() == WorkerRouteQualification.Settlement.RETAIN_MAXIMUM_DEBT
                    || usage == null
                    || usage.promptTokens() == null
                    || usage.completionTokens() == null
                    || usage.totalTokens() == null
                    || usage.promptTokens() < 0
                    || usage.completionTokens() < 0
                    || usage.totalTokens() < usage.promptTokens()
                    || usage.totalTokens() - usage.promptTokens() != usage.completionTokens()
                    || usage.promptTokens() > bounds.inputTokens()
                    || usage.completionTokens() > bounds.outputTokens()
                    || usage.contextInput() < 0
                    || usage.contextInput() > bounds.inputTokens()
                    || (aggregate
                            ? !consistentBreakdown(usage)
                            : usage.contextInput() != usage.promptTokens().longValue()
                                    || usage.cacheRead() != 0
                                    || usage.cacheWrite() != 0
                                    || usage.reasoning() != 0)) {
                throw new IllegalStateException("Unqualified provider usage receipt; reservation retained");
            }
            accounting.settle(
                    operation, Math.max(usage.promptTokens(), usage.contextInput()), usage.completionTokens());
            pending.remove(operation);
        } finally {
            settlementLock.unlock();
        }
    }

    private static boolean consistentBreakdown(final Usage usage) {
        final var context = usage.contextInput();
        final var prompt = usage.promptTokens();
        final var read = usage.cacheRead();
        final var write = usage.cacheWrite();
        return context >= prompt
                && read >= 0
                && write >= 0
                && usage.reasoning() >= 0
                && usage.reasoning() <= usage.completionTokens()
                && read <= context
                && write <= context - read
                && (context == prompt || context - read - write == prompt);
    }

    public void tool() {
        checkActive();
        accounting.tool();
        checkActive();
    }

    public void revoke() {
        closed.set(true);
    }

    public boolean resolved() {
        return !countAccountingUncertain.get() && pending.isEmpty();
    }

    private ApiFlavor expectedFlavor() {
        return ChatRoutes.taskFlavor(provider.api(), provider.baseUrl());
    }

    private String reserveObserved() {
        settlementLock.lock();
        try {
            checkActive();
            if (countAccountingUncertain.get()) {
                throw new IllegalStateException("Request accounting unresolved");
            }
            countAccountingUncertain.set(true);
            final var id = Objects.requireNonNull(accounting.reserve(0, 0));
            if (!countAttempts.add(id)) {
                throw new IllegalStateException("Duplicate dispatch reservation");
            }
            countAccountingUncertain.set(false);
            checkActive();
            return id;
        } finally {
            settlementLock.unlock();
        }
    }

    private String reserveCountOnly() {
        settlementLock.lock();
        try {
            checkActive();
            if (countAccountingUncertain.get()) {
                throw new IllegalStateException("Request-count accounting unresolved");
            }
            countAccountingUncertain.set(true);
            final var id = Objects.requireNonNull(accounting.reserveCountOnly());
            if (!countAttempts.add(id)) {
                throw new IllegalStateException("Duplicate dispatch reservation");
            }
            countAccountingUncertain.set(false);
            checkActive();
            return id;
        } finally {
            settlementLock.unlock();
        }
    }

    private void checkActive() {
        if (closed.get() || accounting.cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
        authorizeDispatch.run();
    }

    public interface Accounting {
        boolean cancelled();

        String reserve(long input, long output);

        /** Count-only accounting is a distinct operation, never guessed/fake token bounds. */
        default String reserveCountOnly() {
            throw new IllegalStateException("unsupported-capability: request-count accounting unavailable");
        }

        void settle(String operation, long input, long output);

        default void observe(final String operation, final long input, final long output) {
            throw new IllegalStateException("Observed usage accounting unavailable");
        }

        void tool();
    }
}
