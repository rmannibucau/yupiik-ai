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
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Explicit controller iteration over the single coordinator and its independent delivery projection.
 * Constructing or inspecting it does not acquire ownership, start workers, or deliver results.
 * The embedding foreground/serve lifecycle owns this object; coordinator tick acquires home ownership.
 */
public final class BestieController implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(BestieController.class.getName());
    private static final Runnable NO_WORK = () -> {};
    private static final long MAINTENANCE_RETRY_SECONDS = 60;

    private final BestieCoordinator coordinator;
    private final BestieRunDelivery delivery;
    private final int deliveryLimit;
    private final Function<Consumer<Instant>, LearningObservation> idleWork;
    private final ServiceAdmissionGate maintenanceGate;
    private final Runnable storageMaintenance;
    private final Runnable startupMaintenance;
    private final BooleanSupplier recoverPrivacy;
    private final Supplier<Instant> maintenanceDeadline;
    private final ServiceControlServer lifecycle;
    private final ServiceControlServer.LearningBatch manualLearning;
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicInteger executionPending = new AtomicInteger();
    private String after;
    private List<String> deliveryRemaining = List.of();
    private final LinkedHashSet<String> deliveryConfirmations = new LinkedHashSet<>();
    private final LinkedHashSet<String> deliveryRetries = new LinkedHashSet<>();
    private WakeDeadline deliveryExpiry = new WakeDeadline();
    private Instant executionDue = Instant.MIN;
    private Instant learningDue = Instant.MIN;
    private Instant maintenanceDue = Instant.MIN;
    private Instant maintenanceRetry = Instant.MIN;
    private boolean maintenanceChanged;
    private boolean startupPending;
    private boolean daemonStarted;
    private boolean privacyPending = true;
    private Runnable maintenanceWake = NO_WORK;
    private volatile MaintenancePass maintenance;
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
        this(coordinator, delivery, deliveryLimit, idleWork, NO_WORK);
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
                NO_WORK);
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
        this(
                coordinator,
                delivery,
                deliveryLimit,
                idleWork,
                storageMaintenance,
                lifecycle,
                manualLearning,
                maintenanceDeadline,
                startupMaintenance,
                () -> false);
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
            final Runnable startupMaintenance,
            final BooleanSupplier recoverPrivacy) {
        this(
                coordinator,
                delivery,
                deliveryLimit,
                idleWork,
                lifecycle,
                manualLearning,
                recoverPrivacy,
                pending -> new MaintenanceActions(storageMaintenance, maintenanceDeadline, startupMaintenance));
    }

    public record MaintenanceActions(Runnable routine, Supplier<Instant> deadline, Runnable startup) {}

    public interface MaintenanceFactory {
        MaintenanceActions create(BooleanSupplier executionPending);
    }

    public BestieController(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final int deliveryLimit,
            final Function<Consumer<Instant>, LearningObservation> idleWork,
            final ServiceControlServer lifecycle,
            final ServiceControlServer.LearningBatch manualLearning,
            final BooleanSupplier recoverPrivacy,
            final MaintenanceFactory factory) {

        this.coordinator = Objects.requireNonNull(coordinator);
        this.delivery = Objects.requireNonNull(delivery);
        if (deliveryLimit < 1 || deliveryLimit > 128) {
            throw new IllegalArgumentException("Delivery batch limit must be between 1 and 128");
        }
        this.deliveryLimit = deliveryLimit;
        this.idleWork = Objects.requireNonNull(idleWork);
        final var actions = factory.create(this::yieldMaintenance);
        this.maintenanceGate = coordinator.serviceGate().forMaintenance(this::yieldMaintenance);
        this.storageMaintenance = Objects.requireNonNull(actions.routine());
        this.startupMaintenance = Objects.requireNonNull(actions.startup());
        this.recoverPrivacy = Objects.requireNonNull(recoverPrivacy);
        this.maintenanceDeadline = Objects.requireNonNull(actions.deadline());
        this.lifecycle = Objects.requireNonNull(lifecycle);
        this.manualLearning = Objects.requireNonNull(manualLearning);
        if (storageMaintenance == NO_WORK && startupMaintenance == NO_WORK) {
            maintenanceDue = Instant.MAX;
        }
    }

    private boolean yieldMaintenance() {
        final var pass = maintenance;
        return closed || executionPending.get() != 0 || (pass != null && pass.stop);
    }

    /** Explicit serve only; one-shot tick and inspection never activate the private listener. */
    public void startServing() {
        startServing(NO_WORK);
    }

    /** Register a nonblocking wake signal for background completion, separate from durable change hints. */
    public void startServing(final Runnable wake) {
        Objects.requireNonNull(wake);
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
            }
            lifecycle.start(owner, this::quiesce, this::learn, this::localOwnerRecovery, this::restorationReady);
            maintenanceWake = wake;
            startupPending = startupMaintenance != NO_WORK;
            daemonStarted = true;
        } finally {
            lock.unlock();
        }
    }

    private boolean restorationReady() {
        if (!lock.tryLock()) {
            return false;
        }
        try {
            return !closed && !maintenanceRunning() && coordinator.serviceRestorationReady();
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
            if (maintenanceRunning()) {
                throw new IOException("Controller maintenance remains pending");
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
            joinMaintenance();
            // All iteration-owned work has returned. Subsequent ticks see the fence.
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
        executionPending.incrementAndGet();
        lock.lock();
        try {
            final Iteration result;
            try {
                if (closed) {
                    throw new IllegalStateException("Controller closed");
                }
                if (coordinator.serviceGate().state().fenced()) {
                    return new Iteration(coordinator.snapshot(), Map.of(), new LearningObservation("draining", 0, 0));
                }
                privacyPending = recoverPrivacy.getAsBoolean();
                final var snapshot = coordinator.tick();
                result = new Iteration(snapshot, deliverForeground(snapshot), observeLearning());
            } finally {
                executionPending.decrementAndGet();
            }
            // A standalone one-shot has no daemon to drive follow-up. Keep its bounded
            // maintenance attempt, but only after execution, delivery and learning.
            if (!daemonStarted && !closed && storageMaintenance != NO_WORK) {
                try {
                    storageMaintenance.run();
                } catch (final RuntimeException unavailable) {
                    logMaintenanceDeferred();
                }
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /** Earliest known wall-clock deadline, or MIN when the daemon must keep its normal cadence. */
    public Instant daemonTick(final Instant now, final boolean changed, final boolean fallback) {
        executionPending.incrementAndGet();
        lock.lock();
        try {
            if (!dispatchDaemon(now, changed, fallback)) {
                return Instant.MAX;
            }
            final var next = new WakeDeadline();
            next.accept(executionDue);
            next.accept(advanceMaintenance(now, changed));
            next.accept(deliveryDeadline());
            next.accept(learningDue);
            if (privacyPending) {
                next.accept(Instant.MIN);
            }
            return next.next;
        } finally {
            lock.unlock();
        }
    }

    private boolean dispatchDaemon(final Instant now, final boolean changed, final boolean fallback) {
        try {
            if (closed) {
                throw new IllegalStateException("Controller closed");
            }
            daemonStarted = true;
            final var executionReady = changed || !now.isBefore(executionDue);
            final var deliveryReady = !now.isBefore(deliveryDeadline());
            final var learningReady = !now.isBefore(learningDue);
            if (fallback && !executionReady) {
                coordinator.recheckDaemonClosures();
            }
            final var maintenanceReady =
                    !maintenanceRunning() && (maintenance != null || !now.isBefore(maintenanceDue) || startupPending);
            if ((executionReady || deliveryReady || learningReady || maintenanceReady || privacyPending)
                    && coordinator.serviceGate().state().fenced()) {
                return false; // A durable change to the fence wakes the daemon again.
            }
            if (changed || privacyPending) {
                // Report purge recovery is explicit owner work, not routine retention.
                // Preserve its fail-closed behavior before dispatch.
                privacyPending = recoverPrivacy.getAsBoolean();
            }
            if (executionReady || deliveryReady || learningReady) {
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
                if (changed || runsChanged || learningReady) {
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
            return true;
        } finally {
            executionPending.decrementAndGet();
        }
    }

    private LearningObservation observeLearning() {
        try {
            return Objects.requireNonNull(idleWork.apply(null));
        } catch (final RuntimeException unavailable) {
            // A failed independent batch cannot rewrite execution or replay its effects.
            return new LearningObservation("unavailable", 0, 0);
        }
    }

    private Instant advanceMaintenance(final Instant now, final boolean changed) {
        if (closed || (storageMaintenance == NO_WORK && !startupPending)) {
            return Instant.MAX;
        }
        maintenanceChanged |= changed;
        if (maintenance != null) {
            if (!maintenance.done) {
                return Instant.MAX; // Completion wakes serve; do not keep an overdue in-flight deadline.
            }
            if (maintenance.deadline == null) {
                maintenanceRetry = now.plusSeconds(MAINTENANCE_RETRY_SECONDS);
                maintenanceDue = maintenanceRetry;
            } else {
                maintenanceRetry = Instant.MIN;
                maintenanceDue = maintenance.deadline;
            }
            startupPending = maintenance.startupPending;
            maintenance = null;
            // Publish the next deadline on completion, but let the normal daemon cadence
            // start any immediately due follow-up rather than chaining completion wakes.
            return now.isBefore(maintenanceRetry)
                    ? maintenanceRetry
                    : maintenanceChanged ? Instant.MIN : maintenanceDue;
        }
        if (now.isBefore(maintenanceRetry)) {
            return maintenanceRetry;
        }
        if (!maintenanceChanged && now.isBefore(maintenanceDue)) {
            return maintenanceDue;
        }
        maintenanceChanged = false;
        try {
            maintenance = new MaintenancePass(startupPending, maintenanceWake);
            maintenance.thread.start();
            return Instant.MAX;
        } catch (final RuntimeException unavailable) {
            logMaintenanceDeferred();
            maintenance = null;
            maintenanceDue = maintenanceRetry = now.plusSeconds(MAINTENANCE_RETRY_SECONDS);
            return maintenanceDue;
        }
    }

    private boolean maintenanceRunning() {
        return maintenance != null && !maintenance.done;
    }

    private void joinMaintenance() {
        if (!maintenanceRunning()) {
            return;
        }
        maintenance.stop = true;
        try {
            if (Thread.currentThread() == maintenance.thread || !maintenance.thread.join(Duration.ofSeconds(1))) {
                throw new IllegalStateException("Controller maintenance remains pending; ownership retained");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Controller maintenance join interrupted; ownership retained", interrupted);
        }
    }

    private static void logMaintenanceDeferred() {
        LOGGER.warning("RETENTION_HELD: optional controller maintenance deferred");
    }

    private final class MaintenancePass implements Runnable {
        private final Thread thread;
        private final Runnable wake;
        private boolean startupPending;
        private Instant deadline;
        private volatile boolean done;
        private volatile boolean stop;

        private MaintenancePass(final boolean startupPending, final Runnable wake) {
            this.startupPending = startupPending;
            this.wake = wake;
            thread = Thread.ofPlatform()
                    .name("bestie-controller-maintenance")
                    .daemon()
                    .uncaughtExceptionHandler((ignored, failure) -> logMaintenanceDeferred())
                    .unstarted(this);
        }

        @Override
        public void run() {
            try {
                if (stopping() || maintenanceGate.state().fenced()) {
                    return;
                }
                if (startupPending) {
                    startupMaintenance.run();
                    startupPending = false;
                }
                if (!stopping()) {
                    storageMaintenance.run();
                    deadline = Objects.requireNonNull(maintenanceDeadline.get());
                }

            } catch (final RuntimeException unavailable) {
                if (!stopping()) {
                    logMaintenanceDeferred();
                }
            } finally {
                done = true;
                if (!closed) {
                    wake.run();
                }
            }
        }

        private boolean stopping() {
            return closed || stop;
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
                joinMaintenance();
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
