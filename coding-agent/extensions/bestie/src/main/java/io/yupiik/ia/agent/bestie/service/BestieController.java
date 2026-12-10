/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Explicit controller iteration over the single coordinator and its independent delivery projection.
 * Constructing or inspecting it does not acquire ownership, start workers, or deliver results.
 * The embedding foreground/serve lifecycle owns this object; coordinator tick acquires home ownership.
 */
public final class BestieController implements AutoCloseable {
    private final BestieCoordinator coordinator;
    private final BestieRunDelivery delivery;
    private final int deliveryLimit;
    private final Supplier<LearningObservation> idleWork;
    private final Runnable storageMaintenance;
    private final ServiceControlServer lifecycle;
    private final ServiceControlServer.LearningBatch manualLearning;
    private final ReentrantLock lock = new ReentrantLock();
    private String after;
    private volatile boolean closed;
    private boolean resourcesClosed;

    public BestieController(
            final BestieCoordinator coordinator, final BestieRunDelivery delivery, final int deliveryLimit) {
        this(coordinator, delivery, deliveryLimit, () -> new LearningObservation("not-configured", 0, 0));
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Supplier<LearningObservation> idleWork) {
        this(coordinator, delivery, deliveryLimit, idleWork, () -> {});
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Supplier<LearningObservation> idleWork,
            final Runnable storageMaintenance) {
        this(
                coordinator,
                delivery,
                deliveryLimit,
                idleWork,
                storageMaintenance,
                new ServiceControlServer(
                        coordinator.serviceGate(),
                        coordinator::drainService,
                        coordinator::prepareServiceStop,
                        coordinator::verifyServiceOwnership));
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Supplier<LearningObservation> idleWork,
            final Runnable storageMaintenance,
            final ServiceControlServer lifecycle) {
        this(
                coordinator,
                delivery,
                deliveryLimit,
                idleWork,
                storageMaintenance,
                lifecycle,
                current -> new BestieLearningService.Tick(0, 0, List.of("not-configured")));
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Supplier<LearningObservation> idleWork,
            final Runnable storageMaintenance,
            final ServiceControlServer lifecycle,
            final ServiceControlServer.LearningBatch manualLearning) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.delivery = Objects.requireNonNull(delivery);
        if (deliveryLimit < 1 || deliveryLimit > 128) {
            throw new IllegalArgumentException("Delivery batch limit must be between 1 and 128");
        }
        this.deliveryLimit = deliveryLimit;
        this.idleWork = Objects.requireNonNull(idleWork);
        this.storageMaintenance = Objects.requireNonNull(storageMaintenance);
        this.lifecycle = Objects.requireNonNull(lifecycle);
        this.manualLearning = Objects.requireNonNull(manualLearning);
    }

    /** Explicit serve only; one-shot tick and inspection never activate the private listener. */
    public void startServing() {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Controller closed");
            }
            lifecycle.start(coordinator.acquireServingOwnership(), this::quiesce, this::learn);
        } finally {
            lock.unlock();
        }
    }

    private BestieLearningService.Tick learn(final BooleanSupplier current) throws IOException {
        // Never queue a manual observation behind an iteration or race new scheduled dispatch.
        if (!lock.tryLock()) {
            return new BestieLearningService.Tick(0, 0, List.of("controller-busy"));
        }
        try {
            if (closed || !current.getAsBoolean()) {
                return new BestieLearningService.Tick(0, 0, List.of("controller-unavailable"));
            }
            return manualLearning.run(() -> !closed && current.getAsBoolean());
        } finally {
            lock.unlock();
        }
    }

    private void quiesce() {
        joinIteration();
        try {
            if (closed || !coordinator.serviceGate().state().fenced()) {
                throw new IllegalStateException("Controller drain requires a live fenced owner");
            }
            // All iteration-owned synchronous work has returned. Subsequent ticks see the fence.
        } finally {
            lock.unlock();
        }
    }

    private void joinIteration() {
        if (lock.isHeldByCurrentThread()) {
            throw new IllegalStateException("Controller iteration remains pending; ownership retained");
        }
        try {
            if (!lock.tryLock(1, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Controller iteration remains pending; ownership retained");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Controller iteration join interrupted; ownership retained", interrupted);
        }
    }

    /** Bounded delivery is retried from committed state, never by resubmitting an execution request.
     * The in-memory cursor is only a fairness optimization; restart safely repeats inbox receipt checks.
     * Delivery failure cannot alter execution outcome, release claims, or discard budget debt.
     */
    public Iteration tick() {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Controller closed");
            }
            if (coordinator.serviceGate().state().fenced()) {
                return new Iteration(coordinator.snapshot(), Map.of(), new LearningObservation("draining", 0, 0));
            }
            // Failure prevents new affected dispatch, without changing committed outcomes,
            // delivery receipts, cancellation uncertainty or outstanding accounting debt.
            storageMaintenance.run();
            final var snapshot = coordinator.tick();
            final var candidates = snapshot.runs().stream()
                    .filter(run -> !run.status().active())
                    .map(CoordinatorModels.RunView::id)
                    .sorted()
                    .toList();
            final var results = new LinkedHashMap<String, BestieRunDelivery.Result>();
            for (final var id : candidates) {
                if (after != null && id.compareTo(after) <= 0) {
                    continue;
                }
                results.put(id, delivery.deliver(id));
                if (results.size() == deliveryLimit) {
                    break;
                }
            }
            if (results.isEmpty()) {
                after = null;
                for (final var id : candidates) {
                    results.put(id, delivery.deliver(id));
                    if (results.size() == deliveryLimit) {
                        break;
                    }
                }
            }
            after = results.isEmpty() ? null : results.sequencedKeySet().getLast();
            final LearningObservation learning;
            try {
                learning = Objects.requireNonNull(idleWork.get());
            } catch (final RuntimeException unavailable) {
                // A failed independent batch cannot rewrite execution or replay its effects.
                return new Iteration(snapshot, results, new LearningObservation("unavailable", 0, 0));
            }
            return new Iteration(snapshot, results, learning);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        // A handler can be joining the iteration lock. Never wait for it while holding that lock.
        // Failure retains coordinator ownership and permits a later explicit close to retry the join.
        lifecycle.close();
        joinIteration();
        try {
            if (!resourcesClosed) {
                coordinator.close();
                resourcesClosed = true;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Execution and delivery observations are deliberately separate. */
    @JsonModel
    public record Iteration(
            CoordinatorModels.Snapshot execution,
            Map<String, BestieRunDelivery.Result> deliveries,
            LearningObservation learning) {
        public Iteration(
                final CoordinatorModels.Snapshot execution, final Map<String, BestieRunDelivery.Result> deliveries) {
            this(execution, deliveries, new LearningObservation("not-configured", 0, 0));
        }

        public Iteration {
            Objects.requireNonNull(execution);
            deliveries = Map.copyOf(deliveries);
            Objects.requireNonNull(learning);
        }
    }

    @JsonModel
    public record LearningObservation(String status, int calls, int reused) {}
}
