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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Explicit controller iteration over the single coordinator and its independent delivery projection.
 * Constructing or inspecting it does not acquire ownership, start workers, or deliver results.
 * The embedding foreground/serve lifecycle owns this object; coordinator tick acquires home ownership.
 */
public final class BestieController implements AutoCloseable {
    private final BestieCoordinator coordinator;
    private final BestieRunDelivery delivery;
    private final int deliveryLimit;
    private final Function<Consumer<Instant>, LearningObservation> idleWork;
    private final Runnable storageMaintenance;
    private final Runnable startupMaintenance;
    private final Supplier<Instant> maintenanceDeadline;
    private final ServiceControlServer lifecycle;
    private final ServiceControlServer.LearningBatch manualLearning;
    private final ReentrantLock lock = new ReentrantLock();
    private String after;
    private List<String> deliveryRemaining = List.of();
    private final LinkedHashSet<String> deliveryConfirmations = new LinkedHashSet<>();
    private final LinkedHashSet<String> deliveryRetries = new LinkedHashSet<>();
    private WakeDeadline deliveryExpiry = new WakeDeadline();
    private Instant executionDue = Instant.MIN;
    private Instant learningDue = Instant.MIN;
    private Instant maintenanceDue = Instant.MIN;
    private CoordinatorModels.Snapshot daemonExecution;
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
        this(
                coordinator,
                delivery,
                deliveryLimit,
                ignored -> idleWork.get(),
                storageMaintenance,
                lifecycle,
                manualLearning,
                () -> Instant.MAX);
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Function<Consumer<Instant>, LearningObservation> idleWork,
            final Runnable storageMaintenance,
            final ServiceControlServer lifecycle,
            final ServiceControlServer.LearningBatch manualLearning,
            final Supplier<Instant> maintenanceDeadline) {
        this(
                coordinator,
                delivery,
                deliveryLimit,
                idleWork,
                storageMaintenance,
                lifecycle,
                manualLearning,
                maintenanceDeadline,
                () -> {});
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Function<Consumer<Instant>, LearningObservation> idleWork,
            final Runnable storageMaintenance,
            final ServiceControlServer lifecycle,
            final ServiceControlServer.LearningBatch manualLearning,
            final Supplier<Instant> maintenanceDeadline,
            final Runnable startupMaintenance) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.delivery = Objects.requireNonNull(delivery);
        if (deliveryLimit < 1 || deliveryLimit > 128) {
            throw new IllegalArgumentException("Delivery batch limit must be between 1 and 128");
        }
        this.deliveryLimit = deliveryLimit;
        this.idleWork = Objects.requireNonNull(idleWork);
        this.storageMaintenance = Objects.requireNonNull(storageMaintenance);
        this.startupMaintenance = Objects.requireNonNull(startupMaintenance);
        this.maintenanceDeadline = Objects.requireNonNull(maintenanceDeadline);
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
            final var owner = coordinator.acquireServingOwnership();
            coordinator.recoverOrphanedRuns();
            if (!coordinator.serviceGate().state().fenced()) {
                // Optional history maintenance can hold physical cleanup. Loading current
                // authority is not optional, and must still fail closed before serving.
                coordinator.snapshot();
                startupMaintenance.run();
            }
            lifecycle.start(owner, this::quiesce, this::learn, this::localOwnerRecovery, this::restorationReady);
        } finally {
            lock.unlock();
        }
    }

    private boolean restorationReady() {
        if (!lock.tryLock()) {
            return false;
        }
        try {
            return !closed && coordinator.serviceRestorationReady();
        } finally {
            lock.unlock();
        }
    }

    private String localOwnerRecovery(final ServiceAdmissionGate.State expected, final String payload)
            throws IOException {
        if (!lock.tryLock()) {
            throw new IOException("Controller iteration remains pending");
        }
        try {
            if (closed) {
                throw new IOException("Controller closing");
            }
            return coordinator.localOwnerRecovery(expected, payload);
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
        return tick(null);
    }

    /** Earliest known wall-clock deadline, or MIN when the daemon must keep its normal cadence. */
    public Instant daemonTick(final Instant now, final boolean changed, final boolean fallback) {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Controller closed");
            }
            final var executionReady = changed || !now.isBefore(executionDue);
            final var maintenanceReady = changed || !now.isBefore(maintenanceDue);
            final var deliveryReady = !now.isBefore(deliveryDeadline());
            if (fallback && !executionReady) {
                coordinator.recheckDaemonClosures();
            }
            if (executionReady || maintenanceReady || deliveryReady || !now.isBefore(learningDue)) {
                if (coordinator.serviceGate().state().fenced()) {
                    return Instant.MAX; // A durable change to the fence wakes the daemon again.
                }
                if (maintenanceReady) {
                    storageMaintenance.run();
                    maintenanceDue = maintenanceDeadline.get();
                }
                boolean runsChanged = false;
                if (executionReady) {
                    final var deadline = new WakeDeadline();
                    final var previous = daemonExecution;
                    daemonExecution = coordinator.tick(deadline);
                    executionDue = deadline.next;
                    runsChanged = previous == null || !previous.runs().equals(daemonExecution.runs());
                }
                if (changed || runsChanged || deliveryReady) {
                    deliverDaemon(now, changed || runsChanged);
                }
                if (changed || runsChanged || !now.isBefore(learningDue)) {
                    final var deadline = new WakeDeadline();
                    try {
                        final var learning = Objects.requireNonNull(idleWork.apply(deadline));
                        if ("unavailable".equals(learning.status())) {
                            deadline.accept(now.plusSeconds(60));
                        }
                        learningDue = deadline.next;
                    } catch (final RuntimeException unavailable) {
                        learningDue = now.plusSeconds(60);
                    }
                }
            }
            final var next = new WakeDeadline();
            next.accept(executionDue);
            next.accept(maintenanceDue);
            next.accept(deliveryDeadline());
            next.accept(learningDue);
            return next.next;
        } finally {
            lock.unlock();
        }
    }

    private Iteration tick(final WakeDeadline deadlines) {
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
            if (deadlines != null) {
                deadlines.accept(maintenanceDeadline.get());
            }
            final var snapshot = deadlines == null ? coordinator.tick() : coordinator.tick(deadlines);
            final var results = deliverForeground(snapshot);
            final LearningObservation learning;
            try {
                learning = Objects.requireNonNull(idleWork.apply(deadlines));
            } catch (final RuntimeException unavailable) {
                // A failed independent batch cannot rewrite execution or replay its effects.
                return new Iteration(snapshot, results, new LearningObservation("unavailable", 0, 0));
            }
            return new Iteration(snapshot, results, learning);
        } finally {
            lock.unlock();
        }
    }

    private List<String> deliveryCandidates(final CoordinatorModels.Snapshot snapshot) {
        return snapshot.runs().stream()
                .filter(run -> !run.status().active())
                .map(CoordinatorModels.RunView::id)
                .sorted()
                .toList();
    }

    private Map<String, BestieRunDelivery.Result> deliverForeground(final CoordinatorModels.Snapshot snapshot) {
        final var candidates = deliveryCandidates(snapshot);
        final var results = new LinkedHashMap<String, BestieRunDelivery.Result>();
        candidates.stream()
                .filter(id -> after == null || id.compareTo(after) > 0)
                .limit(deliveryLimit)
                .forEach(id -> results.put(id, delivery.deliver(id)));
        if (results.isEmpty()) {
            candidates.stream().limit(deliveryLimit).forEach(id -> results.put(id, delivery.deliver(id)));
        }
        after = results.isEmpty() ? null : results.sequencedKeySet().getLast();
        return results;
    }

    private Instant deliveryDeadline() {
        return deliveryRemaining.isEmpty() && deliveryConfirmations.isEmpty() && deliveryRetries.isEmpty()
                ? deliveryExpiry.next
                : Instant.MIN;
    }

    private void deliverDaemon(final Instant now, final boolean refresh) {
        if (refresh || (deliveryRemaining.isEmpty() && !now.isBefore(deliveryExpiry.next))) {
            // Changes can invalidate any receipt (including its retention policy). Refresh
            // candidates, but put unfinished work first even if our own writes wake serve.
            final var candidates = new LinkedHashSet<>(deliveryCandidates(daemonExecution));
            final var pending = new LinkedHashSet<>(deliveryRemaining);
            pending.retainAll(candidates);
            pending.addAll(candidates);
            deliveryRemaining = List.copyOf(pending);
            deliveryConfirmations.clear(); // The refreshed sweep covers these receipts.
            deliveryRetries.retainAll(candidates);
            deliveryExpiry = new WakeDeadline();
        }
        if (!deliveryRemaining.isEmpty()) {
            final var results = delivery.deliverBatch(deliveryRemaining, deliveryExpiry, deliveryLimit);
            results.forEach(this::recordDelivery);
            deliveryRemaining = results.size() == deliveryRemaining.size()
                    ? List.of()
                    : deliveryRemaining.subList(results.size(), deliveryRemaining.size());
        } else if (!deliveryConfirmations.isEmpty()) {
            // Confirm only newly committed receipts to learn their effective expiry. A shared
            // settled view lets these read-only confirmations avoid the fresh attempt budget.
            delivery.deliverBatch(List.copyOf(deliveryConfirmations), deliveryExpiry, deliveryLimit)
                    .forEach(this::recordDelivery);
        } else {
            // Retry failed IDs through the fresh path, without loading unrelated inbox
            // receipts into a settled view. Rotate persistent failures behind their peers.
            final var attempts = Math.min(deliveryLimit, deliveryRetries.size());
            for (int i = 0; i < attempts && !deliveryRetries.isEmpty(); i++) {
                final var id = deliveryRetries.removeFirst();
                recordDelivery(id, delivery.deliver(id, deliveryExpiry));
            }
        }
    }

    private void recordDelivery(final String id, final BestieRunDelivery.Result result) {
        deliveryConfirmations.remove(id);
        deliveryRetries.remove(id);
        if (result.retryable()) {
            deliveryRetries.add(id);
        } else if (result.status() == BestieRunDelivery.Status.DELIVERED) {
            deliveryConfirmations.add(id);
        }
    }

    private static final class WakeDeadline implements Consumer<Instant> {
        private Instant next = Instant.MAX;

        @Override
        public void accept(final Instant deadline) {
            if (deadline.isBefore(next)) {
                next = deadline;
            }
        }
    }

    @Override
    public void close() {
        beginClose();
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

    /** Revoke restoration before the serve command tears down its other services. */
    public void beginClose() {
        lifecycle.beginClose();
        closed = true;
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
