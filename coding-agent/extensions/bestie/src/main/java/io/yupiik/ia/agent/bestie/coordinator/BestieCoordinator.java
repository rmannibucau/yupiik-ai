/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.*;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.execution.BestieTaskSpending;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.Cancellation;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.PendingReason;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.bestie.schedule.AutomationValidationService;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskOutcomeValidator;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Durable, model-free admission and scheduler service. No background thread or provider activity is
 * started by construction or by inspection. The embedding service calls tick on its own timer.
 * Journal CAS is the sole commit point; all in-memory state is disposable.
 */
public final class BestieCoordinator implements AutoCloseable {
    private static final String KIND = "coordinator";
    private static final String LEARNING_SCHEDULE = "@learning";
    private static final String LEARNING_DISABLED = "@disabled";
    private static final String LEARNING_RECEIPT = "builtin-learning|";
    private final BestieJournal journal;
    private final Emitter emitter;
    private final ServiceAdmissionGate serviceGate;
    private final JsonMapper mapper;
    private final CoordinatorRecords records;
    private final Clock clock;
    private final Supplier<Catalog> catalog;
    private final AdmissionAuthority authority;
    private final WorkerLauncher workers;
    private final ResultSanitizer sanitizer;
    private final RunBudgetLedger ledger;
    private final ReportFactory reportFactory;
    private final io.yupiik.ia.agent.bestie.git.BestieGitService git;
    private final BestieCustomTools customTools;
    private final WorkerControlConfiguration control;
    private final Map<String, String> customReservations = new LinkedHashMap<>();
    private final Map<String, CustomInvocation> customInvocations = new LinkedHashMap<>();
    private final Map<String, ReportAttempt> reportAttempts = new LinkedHashMap<>();

    private final Map<String, WorkerProtocol.Request> registrations = new LinkedHashMap<>();
    private WorkerProtocol.Request reportRequest;
    private Run reportRun;
    private final int maxWorkers;
    private final int maxRuns;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Process> processes = new ConcurrentHashMap<>();
    private final ScheduleCalculator schedules = new ScheduleCalculator();
    private final TaskValidationService tasks = new TaskValidationService();
    private volatile boolean closed;
    private volatile boolean closing;
    private boolean closeInProgress;
    private ServiceAdmissionGate.State preparedDrain;
    private volatile boolean serving;

    public BestieCoordinator(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final Supplier<Catalog> catalog,
            final AdmissionAuthority authority,
            final WorkerLauncher workers,
            final ResultSanitizer sanitizer,
            final int maxWorkers,
            final int maxRuns,
            final io.yupiik.ia.agent.bestie.git.BestieGitService git,
            final Emitter emitter) {
        this(journal, mapper, clock, catalog, authority, workers, sanitizer, maxWorkers, maxRuns, null, git, emitter);
    }

    public BestieCoordinator(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final Supplier<Catalog> catalog,
            final AdmissionAuthority authority,
            final WorkerLauncher workers,
            final ResultSanitizer sanitizer,
            final int maxWorkers,
            final int maxRuns,
            final ReportFactory reportFactory,
            final io.yupiik.ia.agent.bestie.git.BestieGitService git,
            final Emitter emitter) {
        this(
                journal,
                mapper,
                clock,
                catalog,
                authority,
                workers,
                sanitizer,
                maxWorkers,
                maxRuns,
                reportFactory,
                git,
                null,
                emitter);
    }

    public BestieCoordinator(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final Supplier<Catalog> catalog,
            final AdmissionAuthority authority,
            final WorkerLauncher workers,
            final ResultSanitizer sanitizer,
            final int maxWorkers,
            final int maxRuns,
            final ReportFactory reportFactory,
            final io.yupiik.ia.agent.bestie.git.BestieGitService git,
            final BestieCustomTools customTools,
            final Emitter emitter) {
        this.journal = Objects.requireNonNull(journal);
        this.emitter = Objects.requireNonNull(emitter);
        this.serviceGate = new ServiceAdmissionGate(workers.home(), journal, mapper);
        this.mapper = Objects.requireNonNull(mapper);
        this.records = new CoordinatorRecords(journal, mapper);
        this.clock = Objects.requireNonNull(clock);
        this.catalog = Objects.requireNonNull(catalog);
        this.authority = Objects.requireNonNull(authority);
        this.workers = Objects.requireNonNull(workers);
        this.sanitizer = Objects.requireNonNull(sanitizer);
        this.ledger = new RunBudgetLedger(journal, clock);
        this.reportFactory = reportFactory;
        this.git = git;
        this.customTools = customTools;
        this.control = customTools == null ? WorkerControlConfiguration.defaults() : customTools.controlConfiguration();
        if (maxWorkers < 1 || maxWorkers > 128 || maxRuns < 1 || maxRuns > 4096) {
            throw new IllegalArgumentException("Finite coordinator capacity is required");
        }
        this.maxWorkers = maxWorkers;
        this.maxRuns = maxRuns;
    }

    public Snapshot snapshot() {
        final var loaded = load();
        return new Snapshot(
                loaded.revision(),
                loaded.state().runs().values().stream()
                        .sorted(Comparator.comparing(Run::id))
                        .map(this::view)
                        .toList(),
                loaded.state().schedules().values().stream()
                        .sorted(Comparator.comparing(Schedule::id))
                        .toList(),
                closed);
    }

    public List<RunView> list() {
        return snapshot().runs();
    }

    /** Validated, irreversibly sanitized observed output; inspect run status separately for termination. */
    public TaskOutcome outcome(final String runId) {
        return required(load().state(), runId).outcome();
    }

    public RunView task(final String runId) {
        return view(required(load().state(), runId));
    }

    /** Caller identity is established by CLI/web/TUI authentication, never by model output. */
    public RunView runNow(
            final String caller,
            final String requestId,
            final String taskId,
            final String expectedTaskRevision,
            final Map<String, TaskDefinition.Value> inputs) {
        lock.lock();
        try {
            serviceGate.requireOpen();
            open();
            final var key = identity("manual", caller, requestId);
            final var binding =
                    hash(taskId + "|" + expectedTaskRevision + "|" + mapper.toString(new TreeMap<>(inputs)));
            final var prior = load().state().receipts().get(key);
            if (prior != null) {
                require(prior.binding().equals(binding), "invalid-definition", "Idempotency key was reused");
                return task(prior.runId());
            }
            final var definitions = catalog.get(); // Invalid edits fail closed, with no stale catalog fallback.
            final var task = definitions.tasks().get(taskId);
            require(task != null, "invalid-definition", "Task is unavailable");
            require(task.revision().equals(expectedTaskRevision), "stale-revision", "Task changed");
            final var spec = pin(definitions, taskId, task, inputs);
            final var run = queued(key, spec, "manual", key);
            serviceGate.admitted(() -> {
                update(state -> admit(state, key, binding, run));
                return null;
            });
            return task(key);
        } finally {
            lock.unlock();
        }
    }

    /** Manual automation admission does not consume or move its time-based occurrence. */
    public RunView runAutomationNow(
            final String caller, final String requestId, final String automationId, final String expectedRevision) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            serviceGate.requireOpen();
            open();
            final var key = identity("manual-automation", caller, requestId);
            final var binding = hash(automationId + "|" + expectedRevision);
            final var prior = load().state().receipts().get(key);
            if (prior != null) {
                require(prior.binding().equals(binding), "invalid-definition", "Idempotency key was reused");
                return task(prior.runId());
            }
            final var definitions = catalog.get();
            final var automation = definitions.automations().get(automationId);
            require(automation != null, "invalid-definition", "Automation unavailable");
            require(automation.revision().equals(expectedRevision), "stale-revision", "Automation changed");
            final var spec = automationSpec(definitions, automationId, automation);
            update(state -> admit(state, key, binding, queued(key, spec, "manual", key)));
            return task(key);
        } finally {
            lock.unlock();
        }
    }

    public RunView cancel(final String caller, final String requestId, final String runId, final long generation) {
        return control(caller, requestId, runId, generation, false);
    }

    /** Trusted report-owner reconciliation, NOT worker/RPC authority. Called outside home exclusion.
     * The persisted fence owns cancellation intent; callbacks and staging closure never prove termination.
     */
    public Cancellation reportPrivacyCancellation(final ReportPrivacyService.CancellationRequest request) {
        Objects.requireNonNull(request);
        lock.lock();
        try {
            if (closed || closing) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            final var snapshot = journal.snapshot();
            if (snapshot.entries().size() > 10000) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            final var fence = snapshot.entries().reversed().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("run-privacy-fence")
                            && entry.entityId().equals(request.runId()))
                    .filter(entry -> claimDigest("report-purge-cancel:" + entry.transactionId())
                            .equals(request.requestId()))
                    .findFirst()
                    .orElse(null);
            if (fence == null) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            final var bytes = journal.readBlob(fence.digests().getFirst());
            final var intent = mapper.fromBytes(ReportPrivacyService.Intent.class, bytes);
            if (intent.version() != 1
                    || !mapper.fromBytes(Object.class, bytes)
                            .equals(mapper.fromBytes(Object.class, mapper.toBytes(intent)))
                    || !fence.transactionId().equals(intent.identity())) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            final var run = load().state().runs().get(request.runId());
            if (run == null) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            if (!run.id().equals(intent.runId())
                    || run.generation() != request.generation()
                    || run.generation() != intent.generation()
                    || run.invocation() != intent.invocation()
                    || !run.id().equals(intent.publication().context().runId())
                    || !("g" + run.generation() + "-i" + run.invocation())
                            .equals(intent.publication().context().invocationId())
                    || !Objects.equals(run.attempt(), request.attemptId())
                    || !Objects.equals(
                            run.attempt(), intent.publication().context().attemptId())
                    || !Objects.equals(request.specification(), intent.specification())
                    || !BestieConfigurationFingerprint.digest(mapper, run.spec())
                            .equals(intent.specification())) {
                return new Cancellation(false, false, PendingReason.GENERATION_CHANGED);
            }
            if (run.attempt() == null) {
                return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
            }
            // A deletion receipt survives its worker boot. It proves only staging cleanup, never
            // authority to signal a replacement owner or runtime/effect closure.
            final var cleaned = reportCleanupComplete(run) && (git == null || git.attemptResourcesDrained(run));
            if (!run.cancelRequested() || !Objects.equals(run.boot(), workers.boot())) {
                return new Cancellation(false, cleaned, PendingReason.OWNER_UNAVAILABLE);
            }
            boolean stagingComplete = true;
            try {
                closeGit(run.attempt());
                stagingComplete = git == null || git.attemptResourcesDrained(run);
            } catch (final RuntimeException unresolved) {
                stagingComplete = false;
            }
            try {
                closeReports(run.attempt());
                stagingComplete &= reportCleanupComplete(run);
            } catch (final RuntimeException unresolved) {
                stagingComplete = false;
            }
            try {
                // Deliberately do not consult control receipts: retry must reconcile the callback again.
                workers.cancel(run.attempt());
            } catch (final RuntimeException unconfirmed) {
                return new Cancellation(false, stagingComplete, PendingReason.CALLBACK_UNCONFIRMED);
            }
            return new Cancellation(
                    true, stagingComplete, stagingComplete ? PendingReason.NONE : PendingReason.STAGING_UNRESOLVED);
        } catch (final RuntimeException unavailable) {
            // Unreadable/unknown persisted authority is a hold, never permission to cancel another owner.
            return new Cancellation(false, false, PendingReason.OWNER_UNAVAILABLE);
        } finally {
            lock.unlock();
        }
    }

    public RunView resume(final String caller, final String requestId, final String runId, final long generation) {
        return control(caller, requestId, runId, generation, true);
    }

    private RunView control(
            final String caller,
            final String requestId,
            final String runId,
            final long generation,
            final boolean resume) {
        lock.lock();
        try {
            if (resume) {
                serviceGate.requireOpen();
            }
            open();
            final var key = identity("control", caller, requestId);
            final var binding = hash(runId + "|" + generation + "|" + resume);
            final var loaded = load().state();
            final var prior = loaded.receipts().get(key);
            if (prior != null) {
                require(prior.binding().equals(binding), "invalid-definition", "Idempotency key was reused");
                return task(prior.runId());
            }
            final var run = required(loaded, runId);
            require(run.generation() == generation, "stale-revision", "Attempt changed");
            if (resume) {
                require(
                        run.status() == RunStatus.WAITING || run.status() == RunStatus.BLOCKED,
                        "not-ready",
                        "Run is not resumable");
                if (run.status() == RunStatus.WAITING) {
                    require(run.nextEligible() != null, "not-ready", "Waiting time is unavailable");
                    final Instant eligible;
                    try {
                        eligible = Instant.parse(run.nextEligible());
                    } catch (final DateTimeParseException invalid) {
                        throw new BestieJournal.JournalException("not-ready", "Waiting time is invalid");
                    }
                    require(!clock.instant().isBefore(eligible), "not-ready", "Waiting time has not elapsed");
                }
                authority.revalidate(run.spec());
                remaining(run);
            }
            if (!resume) {
                closeGit(run.attempt());
                closeReports(run.attempt());
            }
            // Authority validation is model-free and may overlap across controller instances.
            // Hold the service fence only across the durable handoff, then recheck it before commit.
            try (final var admission = serviceGate.exclusive()) {
                verifyAdmission(admission);
                if (resume) {
                    serviceGate.requireOpen();
                }
                update(state -> {
                    // Another authenticated frontend can commit this same operation between the
                    // optimistic read above and this CAS retry. Its receipt wins, just as at admission.
                    final var committed = state.receipts().get(key);
                    if (committed != null) {
                        require(
                                committed.binding().equals(binding),
                                "invalid-definition",
                                "Idempotency key was reused");
                        return state;
                    }
                    final var current = required(state, runId);
                    require(current.equals(run), "stale-revision", "Run changed");
                    final Run next;
                    if (resume) {
                        next = transition(current, RunStatus.QUEUED, current.claimsHeld(), false, null, null);
                    } else if (current.status().terminal()) {
                        next = current; // Cancellation cannot undo a completed effect.
                    } else if (current.status().active() || current.status() == RunStatus.RECONCILIATION_REQUIRED) {
                        next = transition(
                                current,
                                RunStatus.RECONCILIATION_REQUIRED,
                                current.claimsHeld(),
                                true,
                                null,
                                "cancellation-unconfirmed");
                    } else {
                        next = transition(current, RunStatus.CANCELLED, false, true, null, "cancelled");
                    }
                    final var receipts = new LinkedHashMap<>(state.receipts());
                    require(receipts.size() < maxRuns * 8, "capacity-exhausted", "Receipt capacity exhausted");
                    receipts.put(key, new Receipt(binding, runId));
                    return new State(replace(state.runs(), runId, next), state.schedules(), receipts);
                });
            }
            if (!resume) {
                workers.cancel(run.attempt());
            }
            return task(runId);
        } finally {
            lock.unlock();
        }
    }

    /** One scheduler iteration: no model polling, sleeps or implicit retries. */
    public Snapshot tick() {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            if (serviceGate.state().fenced()) {
                return snapshot();
            }
            if (!serving) {
                workers.start(this::dispatch);
                serving = true;
                // A new owner cannot infer descendant death from a previous boot or PID.
                update(state -> {
                    final var runs = new LinkedHashMap<>(state.runs());
                    runs.replaceAll((id, run) -> run.status().active() && run.status() != RunStatus.FINISHING
                            ? transition(
                                    run,
                                    RunStatus.RECONCILIATION_REQUIRED,
                                    run.claimsHeld(),
                                    run.cancelRequested(),
                                    run.nextEligible(),
                                    "effects-unconfirmed".equals(run.reason()) ? run.reason() : "owner-restarted")
                            : run);
                    return new State(runs, state.schedules(), state.receipts());
                });
            }
            reconcile();
            evaluateSchedules(catalog.get());
            for (final var run : new ArrayList<>(load().state().runs().values())
                    .stream()
                            .sorted(Comparator.comparing(value -> value.spec().admittedAt()))
                            .toList()) {
                if (run.status() == RunStatus.WAITING
                        && run.nextEligible() != null
                        && !clock.instant().isBefore(Instant.parse(run.nextEligible()))) {
                    try {
                        authority.revalidate(run.spec());
                        remaining(run);
                        change(run, transition(run, RunStatus.QUEUED, true, false, null, null));
                    } catch (final RuntimeException denied) {
                        change(run, denial(run, denied));
                    }
                }
            }
            for (final var run : load().state().runs().values().stream()
                    .sorted(Comparator.comparing(value -> value.spec().admittedAt()))
                    .toList()) {
                if (run.status() == RunStatus.QUEUED) {
                    start(run);
                }
            }
            return snapshot();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Built-in branch of the controller's existing scheduler iteration, not spending authority.
     * The journal consumes an occurrence before the caller invokes idleTick with a fresh observation.
     * A failed/crashed callback is never replayed; lifecycle cadence and consent remain independent.
     */
    public boolean admitLearningOpportunity(
            final BestieLearningSchedule.Definition definition,
            final Supplier<BestieLearningLifecycle.Idle> observation) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            if (serviceGate.state().fenced()) {
                return false;
            }
            // Only the existing scheduler owner may consume work. Never start a worker/listener here.
            verifyServiceOwnership();
            final var now = clock.instant();
            final var admitted = new AtomicBoolean();
            update(state -> {
                // update can retry after journal CAS contention: no result survives a failed attempt.
                admitted.set(false);
                final var previous = state.schedules().get(LEARNING_SCHEDULE);
                if (definition == null && (previous == null || LEARNING_DISABLED.equals(previous.revision()))) {
                    return state;
                }
                final var sameRevision = definition != null
                        && previous != null
                        && previous.revision().equals(definition.revision());
                var receipts = state.receipts();
                if (!sameRevision && previous != null && previous.pendingOccurrence() != null) {
                    // Bounded latest supersession receipt, separate from immutable consumed receipts.
                    receipts = replace(
                            receipts,
                            LEARNING_RECEIPT + "superseded",
                            new Receipt(previous.revision(), previous.pendingOccurrence()));
                }
                if (definition == null) {
                    final var disabled = new Schedule(
                            LEARNING_SCHEDULE,
                            LEARNING_DISABLED,
                            previous.activatedAt(),
                            previous.evaluatedThrough(),
                            null,
                            null,
                            previous.expiredOccurrence(),
                            previous.coalesced());
                    return new State(state.runs(), replace(state.schedules(), LEARNING_SCHEDULE, disabled), receipts);
                }
                // Edits during clock rollback must not activate before the persisted high-water mark.
                final var activation = sameRevision
                        ? Instant.parse(previous.activatedAt())
                        : previous != null
                                        && previous.evaluatedThrough() != null
                                        && now.isBefore(Instant.parse(previous.evaluatedThrough()))
                                ? Instant.parse(previous.evaluatedThrough())
                                : now;
                final var evaluated = definition.evaluate(
                        schedules,
                        activation,
                        sameRevision && previous.evaluatedThrough() != null
                                ? Instant.parse(previous.evaluatedThrough())
                                : now.isBefore(activation) ? activation : null,
                        now);
                var pending = evaluated.due() != null
                        ? evaluated.due().key()
                        : sameRevision ? previous.pendingOccurrence() : null;
                var pendingInstant = evaluated.due() != null
                        ? evaluated.due().instant()
                        : sameRevision ? previous.pendingInstant() : null;
                var expired = evaluated.expired() != null
                        ? evaluated.expired().key()
                        : previous == null ? null : previous.expiredOccurrence();
                final var coalesced = evaluated.coalesced()
                        || (sameRevision
                                && previous.pendingOccurrence() != null
                                && (previous.coalesced()
                                        || (evaluated.due() != null
                                                && !previous.pendingOccurrence()
                                                        .equals(evaluated.due().key()))));
                if (pendingInstant != null
                        && Instant.parse(pendingInstant).isBefore(now.minus(ScheduleCalculator.DEFAULT_CATCH_UP_AGE))) {
                    expired = pending;
                    pending = null;
                    pendingInstant = null;
                }
                if (pending != null) {
                    final var key = LEARNING_RECEIPT + hash(definition.revision() + "|" + pending);
                    if (receipts.containsKey(key)) {
                        pending = null;
                        pendingInstant = null;
                    } else if (!now.isBefore(Instant.parse(pendingInstant))
                            && receipts.size() < maxRuns * 8
                            && state.runs().values().stream()
                                    .noneMatch(run ->
                                            run.claimsHeld() || !run.status().terminal())) {
                        // Read full idleness at each trusted consume attempt, including CAS retries.
                        // Unavailable evidence defers the occurrence, never the schedule high-water mark.
                        BestieLearningLifecycle.Idle idle;
                        try {
                            idle = observation == null ? BestieLearningLifecycle.Idle.UNKNOWN : observation.get();
                        } catch (final RuntimeException unavailable) {
                            idle = BestieLearningLifecycle.Idle.UNKNOWN;
                        }
                        if (idle == BestieLearningLifecycle.Idle.IDLE) {
                            receipts = replace(receipts, key, new Receipt(definition.revision(), pending));
                            pending = null;
                            pendingInstant = null;
                            admitted.set(true);
                        }
                    }
                }
                final var next = new Schedule(
                        LEARNING_SCHEDULE,
                        definition.revision(),
                        activation.toString(),
                        evaluated.evaluatedThrough(),
                        pending,
                        pendingInstant,
                        expired,
                        coalesced);
                return new State(state.runs(), replace(state.schedules(), LEARNING_SCHEDULE, next), receipts);
            });
            return admitted.get();
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Scheduler ownership unavailable", unavailable);
        } finally {
            lock.unlock();
        }
    }

    private void start(final Run run) {
        if (!clock.instant().isBefore(Instant.parse(run.spec().budget().expiresAt()))) {
            change(run, transition(run, RunStatus.FAILED, false, false, null, "expired"));
            return;
        }
        if (run.spec().action().equals("reminder")) {
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.COMPLETED, run.spec().text(), List.of(), List.of(), null, null, null);
            final var safeOutcome = sanitizer
                    .sanitize(new WorkerProtocol.Completion(outcome, Map.of(), true, true))
                    .outcome();
            change(run, result(run, RunStatus.SUCCEEDED, false, null, safeOutcome, Map.of(), null));
            return;
        }
        final var state = load().state();
        // Uncertain attempts count against capacity too: no competing local semaphore clears debt.
        final var occupied = state.runs().values().stream()
                .filter(value -> value.status().active() || value.status() == RunStatus.RECONCILIATION_REQUIRED)
                .count();
        if (occupied >= maxWorkers || conflict(state, run)) {
            return;
        }
        try {
            authority.revalidate(run.spec());
            ensureLedger(run);
            remaining(run);
        } catch (final RuntimeException denied) {
            change(run, denial(run, denied));
            return;
        }
        final var generation = run.generation() + 1;
        final var attempt = UUID.randomUUID().toString();
        final var invocationDuration = run.spec().task().limits().maxInvocationDuration();
        final var limit = invocationDuration == null
                ? Instant.parse(run.spec().budget().expiresAt())
                : "safe-retry".equals(run.reason())
                        ? Instant.parse(run.invocationDeadline())
                        : clock.instant().plus(Duration.parse(invocationDuration));
        final var deadline = limit.isBefore(Instant.parse(run.spec().budget().expiresAt()))
                ? limit
                : Instant.parse(run.spec().budget().expiresAt());
        final var preparing = new Run(
                run.id(),
                run.spec(),
                run.source(),
                run.intent(),
                RunStatus.PREPARING,
                generation,
                run.invocation() + 1,
                true,
                false,
                attempt,
                workers.boot(),
                0,
                null,
                // Registration has not granted execution permission or a renewable control lease.
                deadline.toString(),
                deadline.toString(),
                null,
                run.outcome(),
                run.checkpoints(),
                null);
        // This durable launch intent owns claims even when Process.start or its pipe is ambiguous.
        update(current -> {
            require(required(current, run.id()).equals(run), "stale-revision", "Run changed");
            require(!conflict(current, run), "not-ready", "Resource conflict");
            return new State(replace(current.runs(), run.id(), preparing), current.schedules(), current.receipts());
        });
        try {
            ledger.beginInvocation(hash("invocation|" + attempt), run.id());
            final var process = workers.launch(run.id(), attempt, generation, load().revision(), serviceGate, control);
            processes.put(attempt, process);
        } catch (final RuntimeException failed) {
            change(
                    preparing,
                    transition(preparing, RunStatus.RECONCILIATION_REQUIRED, true, false, null, "launch-uncertain"));
        }
    }

    private WorkerProtocol.Reply dispatch(final WorkerProtocol.Request request) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            if (closing && request.operation() == WorkerProtocol.Operation.SETTLE) {
                require(!closed, "not-ready", "Coordinator is closed");
            } else {
                open();
            }
            final var run = required(load().state(), request.runId());
            require(
                    run.generation() == request.generation()
                            && Objects.equals(run.attempt(), request.attempt())
                            && Objects.equals(run.boot(), request.boot()),
                    "revoked",
                    "Obsolete attempt");
            // WorkerLauncher authenticated the existing registered channel and control sequence.
            // A late receipt only reduces an attempt-owned existing reservation. It cannot renew
            // a lease, reopen admissions, change run state or grant work after revocation.
            if (request.operation() == WorkerProtocol.Operation.SETTLE) {
                require(
                        run.pid() > 0
                                && run.pid() == request.pid()
                                && Objects.equals(run.processStart(), request.processStart()),
                        "revoked",
                        "Registered worker process changed");
                require(
                        request.completion() == null && request.report() == null && request.custom() == null,
                        "invalid-definition",
                        "Receipt payload");
                observeBudget(
                        run.id(),
                        () -> ledger.settleRequest(
                                hash("dispatch|" + run.attempt() + "|" + bounded(request.requestId())),
                                run.id(),
                                hash("reservation|" + run.attempt() + "|" + bounded(request.operationId())),
                                request.inputTokens(),
                                request.outputTokens()));
                return new WorkerProtocol.Reply(
                        1, true, "settled", load().revision(), null, null, Map.of(), null, null);
            }
            serviceGate.requireOpen();
            require(
                    !run.cancelRequested()
                            && (run.status() == RunStatus.PREPARING || run.status() == RunStatus.RUNNING),
                    "revoked",
                    "Run is fenced");
            require(clock.instant().isBefore(Instant.parse(run.leaseUntil())), "expired", "Control lease ended");
            require(clock.instant().isBefore(Instant.parse(run.invocationDeadline())), "expired", "Invocation ended");
            authority.revalidate(run.spec());
            if (reportFactory != null
                    && run.spec().task().reports() != null
                    && Boolean.TRUE.equals(run.spec().task().reports().enabled())) {
                reportFactory.validate(run);
            }
            final var registered = request.operation() == WorkerProtocol.Operation.REGISTER;
            if (registered) {
                require(run.status() == RunStatus.PREPARING, "revoked", "Already registered");
            } else {
                require(run.status() == RunStatus.RUNNING, "not-ready", "Worker has no execution permission");
                require(
                        run.pid() == request.pid() && Objects.equals(run.processStart(), request.processStart()),
                        "revoked",
                        "Registered worker process changed");
            }
            if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE
                    || request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
                return invokeCustom(run, request);
            }
            require(request.custom() == null, "invalid-definition", "Unexpected custom payload");
            if (request.operation() == WorkerReportProtocol.OPERATION) {
                return submitReport(run, request);
            }
            require(request.report() == null, "invalid-definition", "Report payload requires report submission");
            if (request.operation() == WorkerProtocol.Operation.GIT_OPEN
                    || request.operation() == WorkerProtocol.Operation.GIT_CLOSE) {
                require(
                        git != null
                                && request.completion() == null
                                && request.inputTokens() == 0
                                && request.outputTokens() == 0
                                && request.operationId() != null,
                        "invalid-definition",
                        "Invalid private Git session exchange");
                if (request.operation() == WorkerProtocol.Operation.GIT_CLOSE) {
                    git.closeInvocation(run, request.operationId());
                    return reply(true, "git-closed", run, false);
                }
                require(registrations.containsKey(run.attempt()), "revoked", "Registration required");
                final var handoff = git.open(run, request.operationId(), () -> checkGitAuthority(run));
                return new WorkerProtocol.Reply(
                        1, true, "git-opened", load().revision(), run.leaseUntil(), null, Map.of(), null, handoff);
            }
            final var operationKey = hash("dispatch|" + run.attempt() + "|" + bounded(request.requestId()));
            switch (request.operation()) {
                case REGISTER, HEARTBEAT -> {}
                case REQUEST ->
                    observeBudget(
                            run.id(),
                            () -> ledger.reserveRequest(
                                    operationKey,
                                    run.id(),
                                    hash("reservation|" + run.attempt() + "|" + bounded(request.operationId())),
                                    request.inputTokens(),
                                    request.outputTokens()));
                case TOOL -> {
                    ledger.reserveToolCall(operationKey, run.id());
                    if (request.operationId() != null) {
                        customReservations.put(run.attempt(), request.operationId());
                    }
                }
                case COMPLETE -> {
                    closeGit(run.attempt());
                    closeReports(run.attempt());
                    acceptCompletion(run, sanitizer.sanitize(request.completion()));
                    return reply(true, "closing", run, false);
                }
                default -> throw failure("unsupported-capability", "Unsupported dispatch boundary");
            }
            final var permitted = new Run(
                    run.id(),
                    run.spec(),
                    run.source(),
                    run.intent(),
                    RunStatus.RUNNING,
                    run.generation(),
                    run.invocation(),
                    true,
                    false,
                    run.attempt(),
                    run.boot(),
                    registered ? request.pid() : run.pid(),
                    registered ? request.processStart() : run.processStart(),
                    clock.instant().plusMillis(control.leaseMillis()).toString(),
                    run.invocationDeadline(),
                    null,
                    run.outcome(),
                    run.checkpoints(),
                    null);
            change(run, permitted); // Permission/reservation is durable BEFORE the reply.
            if (registered) {
                registrations.put(run.attempt(), request);
            }
            if (registered || request.operation() == WorkerProtocol.Operation.HEARTBEAT) {
                final var receivedAt = clock.instant();
                BestieEvents.workerOwner(emitter, mapper, permitted, receivedAt, receivedAt);
            }
            return reply(true, "permitted", permitted, registered);
        } catch (final RuntimeException denied) {
            closeGit(request.attempt());
            closeReports(request.attempt());
            if (request.operation() == WorkerProtocol.Operation.COMPLETE) {
                final var current = required(load().state(), request.runId());
                if (current.status() == RunStatus.RUNNING && Objects.equals(current.attempt(), request.attempt())) {
                    change(
                            current,
                            transition(
                                    current,
                                    RunStatus.RECONCILIATION_REQUIRED,
                                    true,
                                    current.cancelRequested(),
                                    null,
                                    !customEffectsResolved(current)
                                                    || (request.completion() != null
                                                            && !request.completion()
                                                                    .effectsResolved())
                                            ? "effects-unconfirmed"
                                            : "invalid-completion"));
                }
            }
            return new WorkerProtocol.Reply(
                    1, false, code(denied), load().revision(), null, null, Map.of(), null, null);
        } finally {
            lock.unlock();
        }
    }

    /** Authenticated and fenced dispatch only. The reservation and no-replay receipt precede execution. */
    private WorkerProtocol.Reply invokeCustom(final Run run, final WorkerProtocol.Request request) {
        final var invocation = request.custom();
        require(
                customTools != null
                        && invocation != null
                        && request.report() == null
                        && request.completion() == null
                        && request.inputTokens() == 0
                        && request.outputTokens() == 0
                        && invocation.id() != null
                        && invocation.id().matches("[A-Za-z0-9_-]{1,128}"),
                "invalid-definition",
                "Invalid custom invocation");
        WorkerCustomToolProtocol.Result result;
        final var consumed = hash("custom-invocation|" + run.attempt() + "|" + invocation.id());
        if (request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
            require(
                    request.operationId() == null && invocation.arguments() == null,
                    "invalid-definition",
                    "Poll cannot grant executable work");
            final var pending = customInvocations.get(run.attempt());
            require(
                    pending != null
                            && pending.consumed().equals(consumed)
                            && pending.name().equals(invocation.name())
                            && pending.revision().equals(invocation.revision()),
                    "revoked",
                    "Custom invocation unavailable");
            if (!pending.task().isDone()) {
                result = customRunning(invocation);
            } else {
                result = customResult(pending.task());
                // Completion does not itself grant authority: revalidate under the same gate
                // as admission and cancellation before publishing any acceptance receipt.
                checkGitAuthority(run);
                customTools.revalidate(run.spec());
                if (result.success()
                        && result.code() == null
                        && result.output() != null
                        && invocation.id().equals(result.invocationId())) {
                    final var accepted = journal.snapshot();
                    journal.commit(
                            hash("custom-effect-acceptance|" + consumed),
                            accepted.revision(),
                            "custom-effect-acceptance",
                            pending.binding(),
                            mapper.toBytes(customAcceptedReceipt(pending.binding(), consumed)));
                }
                customInvocations.remove(run.attempt());
            }
        } else if (journal.snapshot().entries().stream().anyMatch(entry -> consumed.equals(entry.transactionId()))) {
            result = WorkerCustomToolProtocol.Result.failure("DUPLICATE");
        } else if (request.operationId() == null
                || !request.operationId().equals(customReservations.remove(run.attempt()))) {
            result = WorkerCustomToolProtocol.Result.failure("BUDGET_EXHAUSTED");
        } else {
            require(!customInvocations.containsKey(run.attempt()), "revoked", "Custom invocation already running");
            final var binding = customEffectBinding(run);
            final var snapshot = journal.snapshot();
            journal.commit(
                    consumed,
                    snapshot.revision(),
                    "custom-invocation",
                    binding,
                    mapper.toBytes(customConsumedReceipt(binding, consumed)));
            final var task =
                    new FutureTask<>(() -> customTools.invoke(run.spec(), invocation, () -> checkGitAuthority(run)));
            customInvocations.put(
                    run.attempt(),
                    new CustomInvocation(invocation.name(), invocation.revision(), consumed, binding, task));
            // Only dispatch starts work. Polls observe this one task, never resubmit it.
            // The executable and its authority polling hold neither coordinator lock nor home gate.
            Thread.ofVirtual().name("bestie-custom").start(task);
            result = customRunning(invocation);
        }
        return new WorkerProtocol.Reply(
                1, true, "custom-result", load().revision(), run.leaseUntil(), null, Map.of(), null, null, result);
    }

    private String customEffectBinding(final Run run) {
        return hash(mapper.toString(List.of(
                "custom-simple-json",
                run.id(),
                run.generation(),
                run.invocation(),
                run.attempt(),
                BestieConfigurationFingerprint.digest(mapper, run.spec()))));
    }

    private WorkerCustomToolProtocol.Result customRunning(final WorkerCustomToolProtocol.Invocation invocation) {
        return new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, invocation.id());
    }

    private WorkerCustomToolProtocol.Result customResult(final FutureTask<WorkerCustomToolProtocol.Result> task) {
        try {
            return task.get(); // Only called after isDone; never blocks dispatch or heartbeat.
        } catch (final CancellationException cancelled) {
            return WorkerCustomToolProtocol.Result.failure("CANCELLED");
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return WorkerCustomToolProtocol.Result.failure("CANCELLED");
        } catch (final ExecutionException failed) {
            return WorkerCustomToolProtocol.Result.failure("INVOCATION_FAILED");
        }
    }

    private record CustomInvocation(
            String name,
            String revision,
            String consumed,
            String binding,
            FutureTask<WorkerCustomToolProtocol.Result> task) {}

    private Map<String, Object> customConsumedReceipt(final String binding, final String consumed) {
        return Map.of("version", 1, "binding", binding, "invocation", consumed, "consumed", true);
    }

    private Map<String, Object> customAcceptedReceipt(final String binding, final String consumed) {
        return Map.of("version", 1, "binding", binding, "invocation", consumed, "success", true, "accepted", true);
    }

    /** Re-derive every debt from immutable journal frames, never worker assertions or a latest result. */
    private boolean customEffectsResolved(final Run run) {
        if (run.attempt() == null) {
            return true;
        }
        try {
            final var binding = customEffectBinding(run);
            final var snapshot = journal.snapshot();
            for (final var consumed : snapshot.entries()) {
                if (!"custom-invocation".equals(consumed.kind())) {
                    continue;
                }
                // Legacy records contain no attempt grouping. They cannot prove closure for
                // custom-enabled work; do not silently reinterpret them as accepted completions.
                if (consumed.entityId().equals(consumed.transactionId())
                        && !BestieCustomTools.selection(run.spec(), mapper)
                                .descriptors()
                                .isEmpty()) {
                    return false;
                }
                if (!binding.equals(consumed.entityId())) {
                    continue;
                }
                if (!customReceiptMatches(
                        consumed,
                        snapshot.exclusions(),
                        "custom-invocation",
                        binding,
                        customConsumedReceipt(binding, consumed.transactionId()))) {
                    return false;
                }
                final var acceptanceId = hash("custom-effect-acceptance|" + consumed.transactionId());
                final var acceptance = snapshot.entries().stream()
                        .filter(entry -> acceptanceId.equals(entry.transactionId()))
                        .findFirst()
                        .orElse(null);
                if (acceptance == null
                        || acceptance.sequence() <= consumed.sequence()
                        || !customReceiptMatches(
                                acceptance,
                                snapshot.exclusions(),
                                "custom-effect-acceptance",
                                binding,
                                customAcceptedReceipt(binding, consumed.transactionId()))) {
                    return false;
                }
            }
            return true;
        } catch (final RuntimeException unavailable) {
            return false;
        }
    }

    private boolean customReceiptMatches(
            final BestieJournal.Entry entry,
            final Set<String> exclusions,
            final String kind,
            final String binding,
            final Map<String, Object> content) {
        return entry.operation() == BestieJournal.Operation.PUT
                && kind.equals(entry.kind())
                && binding.equals(entry.entityId())
                && entry.digests().size() == 1
                && !exclusions.contains(entry.digests().getFirst())
                && mapper.fromBytes(
                                Object.class, journal.readBlob(entry.digests().getFirst()))
                        .equals(mapper.fromBytes(Object.class, mapper.toBytes(content)));
    }

    private WorkerProtocol.Reply submitReport(final Run run, final WorkerProtocol.Request request) {
        WorkerReportProtocol.Reply result;
        if (reportFactory == null
                || run.spec().task().reports() == null
                || !Boolean.TRUE.equals(run.spec().task().reports().enabled())) {
            result = new WorkerReportProtocol.Reply(
                    WorkerReportProtocol.Status.UNAVAILABLE, "unsupported-capability", null, false);
        } else {
            reportRequest = request;
            reportRun = run;
            try {
                var attempt = reportAttempts.get(run.attempt());
                if (attempt == null) {
                    final var registration = registrations.get(run.attempt());
                    require(registration != null, "revoked", "Authenticated registration unavailable");
                    require(!reportCleanupComplete(run), "revoked", "Report attempt already cleaned");
                    attempt = new ReportAttempt(
                            run,
                            Objects.requireNonNull(reportFactory.admit(
                                    run,
                                    registration,
                                    envelope -> authenticateReport(run, envelope),
                                    () -> reportRevision(run))));
                    reportAttempts.put(run.attempt(), attempt);
                }
                // Pass the EXACT envelope admitted by WorkerLauncher, never a synthesized request.
                result = attempt.protocol().submit(new WorkerReportProtocol.Request(request, request.report()));
            } finally {
                reportRequest = null;
                reportRun = null;
            }
            if (result.status() == WorkerReportProtocol.Status.UNAVAILABLE) {
                closeReports(run.attempt());
            }
        }
        // Publication is independent of execution. Rejection/conflict never reruns paid work and
        // does not extend the lease or rewrite a run over a concurrent cancellation.
        return new WorkerProtocol.Reply(
                1,
                true,
                "report-result",
                load().revision(),
                run.leaseUntil(),
                null,
                Map.of(),
                WorkerProtocol.ReportResult.of(result),
                null);
    }

    private void authenticateReport(final Run run, final WorkerProtocol.Request request) {
        require(
                lock.isHeldByCurrentThread() && reportRequest == request,
                "revoked",
                "Report envelope is outside its authenticated dispatch");
        require(
                reportRun != null
                        && Objects.equals(run.attempt(), reportRun.attempt())
                        && run.generation() == reportRun.generation()
                        && reportRun.equals(required(load().state(), run.id())),
                "revoked",
                "Report run changed");
        require(
                run.pid() == request.pid() && Objects.equals(run.processStart(), request.processStart()),
                "revoked",
                "Registered report process changed");
        require(
                clock.instant().isBefore(Instant.parse(reportRun.leaseUntil()))
                        && clock.instant().isBefore(Instant.parse(reportRun.invocationDeadline())),
                "expired",
                "Report attempt lease ended");
        authority.revalidate(run.spec());
    }

    /** Proxy threads are not dispatch threads. Read the current durable run without taking the
     * coordinator lock; teardown must never wait for an HTTP callback holding that lock. */
    private void checkGitAuthority(final Run admitted) {
        require(!closed && !closing && serving, "revoked", "Controller is not serving");
        serviceGate.requireOpen();
        try {
            workers.verifyOwnership();
        } catch (final IOException failure) {
            throw new UncheckedIOException("Controller ownership unavailable", failure);
        }
        final var current = required(load().state(), admitted.id());
        require(
                current.status() == RunStatus.RUNNING
                        && !current.cancelRequested()
                        && current.generation() == admitted.generation()
                        && Objects.equals(current.attempt(), admitted.attempt())
                        && Objects.equals(current.boot(), admitted.boot())
                        && current.pid() == admitted.pid()
                        && Objects.equals(current.processStart(), admitted.processStart()),
                "revoked",
                "Git attempt changed");
        final var now = clock.instant();
        require(
                now.isBefore(Instant.parse(current.leaseUntil()))
                        && now.isBefore(Instant.parse(current.invocationDeadline()))
                        && now.isBefore(Instant.parse(current.spec().budget().expiresAt())),
                "expired",
                "Git attempt expired");
        authority.revalidate(current.spec());
    }

    private void closeGit(final String attempt) {
        if (git != null) {
            git.closeAttempt(attempt);
        }
    }

    private long reportRevision(final Run run) {
        // Snapshot BEFORE revalidation: cancellation/purge racing it must fail publication CAS.
        final var revision = journal.snapshot().revision();
        authenticateReport(run, reportRequest);
        return revision;
    }

    private void closeReports(final String attempt) {
        registrations.remove(attempt);
        customReservations.remove(attempt);
        final var custom = customInvocations.remove(attempt);
        if (custom != null) {
            custom.task().cancel(true);
        }
        final var reports = reportAttempts.get(attempt);
        if (reports == null) {
            return; // Missing random staging ownership is not positive deletion evidence.
        }
        final var run = reports.run();
        reports.protocol().close(); // Retain the handle on deletion OR receipt publication failure.
        final var binding = reportCleanupBinding(run);
        for (int retry = 0; retry < 16; retry++) {
            final var snapshot = journal.snapshot();
            try {
                journal.commit(
                        hash("report-staging-cleanup:" + binding),
                        snapshot.revision(),
                        "report-staging-cleanup",
                        binding,
                        mapper.toBytes(Map.of("version", 1, "binding", binding, "deleted", true)));
                require(reportCleanupComplete(run), "revoked", "Report cleanup receipt unavailable");
                reportAttempts.remove(attempt, reports);
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw failure("stale-revision", "Report cleanup publication contended");
    }

    private String reportCleanupBinding(final Run run) {
        // Opaque NON-CONTENT safety receipt, independent of purgeable report/run content.
        // JSON framing avoids delimiter collisions and includes canonical pins, not revision labels.
        return hash(mapper.toString(List.of(
                "report-staging-cleanup-v1",
                run.id(),
                run.generation(),
                run.invocation(),
                run.attempt(),
                BestieConfigurationFingerprint.digest(mapper, run.spec()))));
    }

    private boolean reportCleanupComplete(final Run run) {
        final var binding = reportCleanupBinding(run);
        final var snapshot = journal.snapshot();
        final var entry = snapshot.entries().stream()
                .filter(candidate -> candidate.transactionId().equals(hash("report-staging-cleanup:" + binding)))
                .findFirst()
                .orElse(null);
        return entry != null
                && entry.operation() == BestieJournal.Operation.PUT
                && entry.kind().equals("report-staging-cleanup")
                && entry.entityId().equals(binding)
                && entry.digests().size() == 1
                && !snapshot.exclusions().contains(entry.digests().getFirst())
                && mapper.fromBytes(
                                Object.class, journal.readBlob(entry.digests().getFirst()))
                        .equals(mapper.fromBytes(
                                Object.class,
                                mapper.toBytes(Map.of("version", 1, "binding", binding, "deleted", true))));
    }

    private record ReportAttempt(Run run, WorkerReportProtocol protocol) {}

    /** Optional trusted controller composition. Missing support denies reports, never falls back. */
    @FunctionalInterface
    public interface ReportFactory {
        WorkerReportProtocol admit(
                Run run,
                WorkerProtocol.Request registration,
                WorkerReportProtocol.Authenticator authenticator,
                LongSupplier revision);

        /** Recheck privacy lineage before granting any subsequent worker authority. */
        default void validate(final Run run) {}

        /** Trusted durable publication for this exact invocation, independent of disposable projections. */
        default boolean published(final Run run) {
            return false;
        }
    }

    private void acceptCompletion(final Run run, final WorkerProtocol.Completion completion) {
        require(
                completion != null && completion.terminationQualified(),
                "reconciliation-required",
                "Runtime closure is unqualified");
        require(completion.effectsResolved(), "reconciliation-required", "External effects require reconciliation");
        require(customEffectsResolved(run), "reconciliation-required", "Custom effects require reconciliation");
        require(completion.checkpoints().size() <= 1, "invalid-definition", "Checkpoint capacity exceeded");
        final var blobs = new LinkedHashMap<String, TaskOutcomeValidator.Blob>();
        completion.checkpoints().forEach((id, content) -> {
            TaskValidationService.identifier(id, "checkpoint reference");
            final var size = content.getBytes(StandardCharsets.UTF_8).length;
            // Unreferenced content is still persisted and replayed to a later invocation.
            // Apply the same ceiling even when the outcome does not name this blob.
            require(size > 0 && size <= 65536, "invalid-definition", "Checkpoint size exceeded");
            blobs.put(id, new TaskOutcomeValidator.Blob(run.id(), "checkpoint", size, 0, 0));
        });
        final var bytes = mapper.toBytes(completion.outcome()).length;
        final var budget = ledger.state(run.id());
        final TaskOutcomeValidator.ValidatedOutcome validated;
        try {
            validated = new TaskOutcomeValidator()
                    .validate(
                            completion.outcome(),
                            new TaskOutcomeValidator.Context(
                                    run.id(),
                                    true,
                                    clock.instant(),
                                    Instant.parse(run.spec().budget().expiresAt()),
                                    run.spec().task().continuation(),
                                    budget.invocations(),
                                    budgetRemaining(budget),
                                    bytes,
                                    run.spec().task().limits().maxResultBytes(),
                                    blobs));
        } catch (final TaskValidationService.ValidationException invalid) {
            if (Set.of("budget-exhausted", "expired").contains(invalid.code())) {
                change(
                        run,
                        result(
                                run,
                                RunStatus.FINISHING,
                                true,
                                null,
                                completion.outcome(),
                                completion.checkpoints(),
                                invalid.code()));
                return;
            }
            // The worker still must exit. Never rerun malformed output or exhausted continuation.
            final var failed = new TaskOutcome(
                    TaskOutcome.Status.FAILED,
                    "Task outcome rejected",
                    List.of(),
                    List.of(),
                    null,
                    invalid.code(),
                    null);
            change(run, result(run, RunStatus.FINISHING, true, null, failed, Map.of(), invalid.code()));
            return;
        }
        if (validated.outcome().status() == TaskOutcome.Status.COMPLETED
                && run.spec().task().reports() != null
                && Boolean.TRUE.equals(run.spec().task().reports().required())
                && (reportFactory == null || !reportFactory.published(run))) {
            final var failed = new TaskOutcome(
                    TaskOutcome.Status.FAILED,
                    "Required report was not published",
                    List.of(),
                    List.of(),
                    null,
                    "required-report-unavailable",
                    null);
            change(run, result(run, RunStatus.FINISHING, true, null, failed, Map.of(), "required-report-unavailable"));
            return;
        }
        change(
                run,
                result(
                        run,
                        RunStatus.FINISHING,
                        true,
                        validated.nextEligible(),
                        validated.outcome(),
                        completion.checkpoints(),
                        null));
    }

    private void reconcile() {
        workers.reconcileClosures();
        for (final var run : load().state().runs().values()) {
            if (run.status().terminal()) {
                continue;
            }
            final var now = clock.instant();
            final var expired = !now.isBefore(Instant.parse(run.spec().budget().expiresAt()));
            final var closedScope = serviceGate.workerKnownClosed(run.attempt(), run.generation())
                    && (git == null || git.attemptResourcesDrained(run));
            if (run.status() == RunStatus.FINISHING) {
                // Acceptance is already durable. Recovery projects it; it never dispatches it again.
                // Only the exact durable cleanup/exit join survives loss of the Process handle.
                final var exit = serviceGate.workerExitCode(run.attempt(), run.generation());
                if (!closedScope
                        || exit == null
                        || (git != null && !git.attemptEffectsResolved(run))
                        || !customEffectsResolved(run)
                        || !serviceGate.workerEffectsResolved(run.attempt(), run.generation())
                        || "effects-unconfirmed".equals(run.reason())) {
                    if (!closedScope
                            && (expired
                                    || !now.isBefore(Instant.parse(run.invocationDeadline()))
                                    || !now.isBefore(Instant.parse(run.leaseUntil())))) {
                        workers.cancel(run.attempt());
                    }
                    continue;
                }
                final var status = run.cancelRequested()
                        ? RunStatus.CANCELLED
                        : exit != 0
                                        || expired
                                        || Set.of("budget-exhausted", "expired")
                                                .contains(run.reason() == null ? "" : run.reason())
                                ? RunStatus.FAILED
                                : switch (run.outcome().status()) {
                                    case COMPLETED -> RunStatus.SUCCEEDED;
                                    case WAITING -> RunStatus.WAITING;
                                    case BLOCKED -> RunStatus.BLOCKED;
                                    case FAILED -> RunStatus.FAILED;
                                };
                change(
                        run,
                        result(
                                run,
                                status,
                                status == RunStatus.WAITING || status == RunStatus.BLOCKED,
                                run.nextEligible(),
                                run.outcome(),
                                run.checkpoints(),
                                expired ? "expired" : exit != 0 ? "worker-exit-" + exit : run.reason()));
                processes.remove(run.attempt());
                continue;
            }
            // Older recovery may already have erased FINISHING. An outcome is not permission
            // to replay ambiguous accepted work (nor proof that this attempt accepted it).
            if (run.status() == RunStatus.RECONCILIATION_REQUIRED && run.outcome() != null) {
                continue;
            }
            if (closedScope
                    && (git == null || git.attemptEffectsResolved(run))
                    && run.status() != RunStatus.FINISHING
                    && (run.status().active() || run.status() == RunStatus.RECONCILIATION_REQUIRED)) {
                final var effectsResolved = serviceGate.workerEffectsResolved(run.attempt(), run.generation())
                        && customEffectsResolved(run)
                        && !"effects-unconfirmed".equals(run.reason());
                if (!effectsResolved) {
                    change(
                            run,
                            transition(
                                    run,
                                    RunStatus.RECONCILIATION_REQUIRED,
                                    true,
                                    run.cancelRequested(),
                                    null,
                                    "effects-unconfirmed"));
                } else if (run.cancelRequested()) {
                    change(run, transition(run, RunStatus.CANCELLED, false, true, null, "cancelled"));
                } else if (!closing
                        && !expired
                        && run.generation() < 3
                        && now.isBefore(Instant.parse(run.invocationDeadline()))
                        && !"invalid-completion".equals(run.reason())
                        && ((run.pid() == 0
                                        && (processes.get(run.attempt()) == null
                                                || processes.get(run.attempt()).exitValue() != 0))
                                || (run.pid() > 0 && safeReadOnly(run)))) {
                    // Same immutable specification, ledger and absolute invocation deadline.
                    // Registration-free startup or fully drained exact local reads only.
                    change(run, transition(run, RunStatus.QUEUED, true, false, null, "safe-retry"));
                } else {
                    change(
                            run,
                            transition(
                                    run, RunStatus.FAILED, false, false, null, expired ? "expired" : "worker-failed"));
                }
                processes.remove(run.attempt());
                continue;
            }
            if (run.status() == RunStatus.RECONCILIATION_REQUIRED) {
                continue;
            }
            if (run.status().active()) {
                final var process = processes.get(run.attempt());
                if (expired
                        || !now.isBefore(Instant.parse(run.invocationDeadline()))
                        || !now.isBefore(Instant.parse(run.leaseUntil()))
                        || (process != null && !process.isAlive())) {
                    change(
                            run,
                            transition(
                                    run,
                                    RunStatus.RECONCILIATION_REQUIRED,
                                    true,
                                    true,
                                    null,
                                    expired
                                            ? "expired-termination-unconfirmed"
                                            : process != null && !process.isAlive()
                                                    ? "worker-exit-" + process.exitValue()
                                                    : "worker-termination-unconfirmed"));
                    workers.cancel(run.attempt());
                }
            } else if (expired && !run.status().terminal()) {
                change(run, transition(run, RunStatus.FAILED, false, run.cancelRequested(), null, "expired"));
            }
        }
    }

    private static boolean safeReadOnly(final Run run) {
        final var restrictions = run.spec().task().restrictions();
        final var tools = restrictions == null ? null : restrictions.tools();
        return tools != null
                && tools.stream().allMatch(Set.of("read", "glob", "grep")::contains)
                && (run.spec().task().reports() == null
                        || !Boolean.TRUE.equals(run.spec().task().reports().enabled()));
    }

    private void evaluateSchedules(final Catalog definitions) {
        for (final var item : definitions.automations().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .toList()) {
            final var automation = item.getValue();
            if (!Boolean.TRUE.equals(automation.definition().enabled())) {
                continue;
            }
            final var id = item.getKey();
            final var previous = load().state().schedules().get(id);
            final var sameRevision = previous != null && previous.revision().equals(automation.revision());
            final var activation = sameRevision
                    ? previous.activatedAt()
                    : automation.activatedAt() == null ? clock.instant().toString() : automation.activatedAt();
            final var evaluated = schedules.evaluate(
                    id,
                    automation.revision(),
                    automation.definition().trigger(),
                    Instant.parse(activation),
                    sameRevision && previous.evaluatedThrough() != null
                            ? Instant.parse(previous.evaluatedThrough())
                            : null,
                    clock.instant(),
                    null);
            var pending = evaluated.due() != null
                    ? evaluated.due().key()
                    : sameRevision ? previous.pendingOccurrence() : null;
            var pendingInstant = evaluated.due() != null
                    ? evaluated.due().instant()
                    : sameRevision ? previous.pendingInstant() : null;
            var expired = evaluated.expired() == null
                    ? sameRevision ? previous.expiredOccurrence() : null
                    : evaluated.expired().key();
            if (pendingInstant != null
                    && Instant.parse(pendingInstant)
                            .isBefore(clock.instant().minus(ScheduleCalculator.DEFAULT_CATCH_UP_AGE))) {
                expired = pending;
                pending = null;
                pendingInstant = null;
            }
            final var next = new Schedule(
                    id,
                    automation.revision(),
                    activation,
                    evaluated.evaluatedThrough(),
                    pending,
                    pendingInstant,
                    expired,
                    evaluated.coalesced());
            update(state -> new State(state.runs(), replace(state.schedules(), id, next), state.receipts()));
            if (pending == null) {
                continue;
            }
            final var key = hash("schedule|" + id + "|" + automation.revision() + "|" + pending);
            if (load().state().receipts().containsKey(key)) {
                clearPending(id, next);
                continue;
            }
            final var spec = automationSpec(definitions, id, automation);
            try {
                update(state -> {
                    final var admitted =
                            admit(state, key, key, queued(key, spec, "scheduled", next.pendingOccurrence()));
                    return new State(
                            admitted.runs(),
                            replace(
                                    admitted.schedules(),
                                    id,
                                    new Schedule(
                                            id,
                                            next.revision(),
                                            next.activatedAt(),
                                            next.evaluatedThrough(),
                                            null,
                                            null,
                                            next.expiredOccurrence(),
                                            next.coalesced())),
                            admitted.receipts());
                });
            } catch (final BestieJournal.JournalException full) {
                if (!full.code().equals("capacity-exhausted")) {
                    throw full;
                }
            }
        }
    }

    private void clearPending(final String id, final Schedule schedule) {
        update(state -> new State(
                state.runs(),
                replace(
                        state.schedules(),
                        id,
                        new Schedule(
                                id,
                                schedule.revision(),
                                schedule.activatedAt(),
                                schedule.evaluatedThrough(),
                                null,
                                null,
                                schedule.expiredOccurrence(),
                                schedule.coalesced())),
                state.receipts()));
    }

    private RunSpec automationSpec(final Catalog definitions, final String id, final Automation automation) {
        final var action = automation.definition().action();
        require(action != null && action.type() != null, "invalid-definition", "Automation action required");
        if (action.type().equals("reminder")) {
            TaskValidationService.text(action.text(), 16384, "reminder text");
            return new RunSpec(
                    id,
                    automation.revision(),
                    definitions.revision(),
                    null,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    clock.instant().toString(),
                    new RunBudgetLedger.Limits(
                            clock.instant().plus(Duration.ofDays(1)).toString(), 1, 0, 0, 0, 0),
                    "reminder",
                    action.text());
        }
        require(action.type().equals("agent-task"), "unsupported-capability", "Action adapter is unavailable");
        final Task task;
        final String taskId;
        if (action.task() != null) {
            taskId = action.task();
            task = definitions.tasks().get(taskId);
            require(task != null, "invalid-definition", "Scheduled task unavailable");
        } else {
            taskId = id;
            task = new Task(
                    automation.revision(),
                    new TaskDefinition(
                            id,
                            action.agent(),
                            action.skills(),
                            action.instructions(),
                            action.project(),
                            action.workspace(),
                            action.prompt(),
                            action.executionPolicy(),
                            action.mode(),
                            Map.of(),
                            action.restrictions(),
                            action.modelRef(),
                            action.fallbackModelRefs(),
                            action.knowledge(),
                            action.limits(),
                            action.continuation(),
                            action.reports(),
                            action.conflicts(),
                            action.delivery()));
        }
        new AutomationValidationService(schedules, tasks)
                .validate(
                        id,
                        automation.definition(),
                        null,
                        new AutomationValidationService.Context(
                                definitions.tasks().entrySet().stream()
                                        .collect(java.util.stream.Collectors.toMap(
                                                Map.Entry::getKey,
                                                entry -> entry.getValue().definition())),
                                authority
                                        .authorize(
                                                definitions,
                                                taskId,
                                                task.definition(),
                                                action.inputs() == null ? Map.of() : action.inputs())
                                        .bindings(),
                                task.definition().agent(),
                                task.definition().limits()));
        final var pinned = pin(definitions, taskId, task, action.inputs() == null ? Map.of() : action.inputs());
        final var pins = new LinkedHashMap<>(pinned.pins());
        pins.put("bestie.automation.id", id);
        pins.put("bestie.automation.revision", automation.revision());
        final var delivery = automation.definition().delivery();
        if (delivery != null) {
            require("agent-inbox".equals(delivery.type()), "invalid-definition", "Unsupported delivery");
            pins.put("bestie.delivery.type", delivery.type());
        }
        return new RunSpec(
                pinned.taskId(),
                pinned.taskRevision(),
                pinned.configurationRevision(),
                pinned.task(),
                pinned.inputs(),
                pins,
                pinned.claims(),
                pinned.admittedAt(),
                pinned.budget(),
                pinned.action(),
                pinned.text());
    }

    private RunSpec pin(
            final Catalog definitions,
            final String taskId,
            final Task task,
            final Map<String, TaskDefinition.Value> inputs) {
        require(
                task.definition().reports() == null
                        || !Boolean.TRUE.equals(task.definition().reports().required())
                        || reportFactory != null,
                "unsupported-capability",
                "Worker report publication requires a controller-owned report factory");
        final var authorized = authority.authorize(definitions, taskId, task.definition(), Map.copyOf(inputs));
        final var validated = tasks.validate(taskId, task.definition(), inputs, authorized.bindings());
        final var now = clock.instant();
        final var limits = task.definition().limits();
        final var continuation = task.definition().continuation();
        final var budget = new RunBudgetLedger.Limits(
                now.plus(Duration.parse(limits.maxDuration())).toString(),
                continuation == null ? 1 : Math.toIntExact(continuation.maxInvocations()),
                Math.toIntExact(limits.maxRequests()),
                limits.maxInputTokens(),
                limits.maxOutputTokens(),
                limits.maxToolCalls(),
                authorized.content().containsKey(WorkerSessionPin.KEY)
                        && mapper.fromString(
                                        WorkerSessionPin.class,
                                        authorized.content().get(WorkerSessionPin.KEY))
                                .costBudgetDisabled());
        final var claims = new ArrayList<>(authorized.claims());
        claims.add("task:" + taskId); // Same task cannot overlap its waiting or uncertain predecessor.
        if (task.definition().conflicts() != null) {
            claims.addAll(task.definition().conflicts());
        }
        require(
                claims.size() <= 256 && claims.stream().allMatch(value -> value.length() <= 1024),
                "invalid-definition",
                "Resource claims exceed bounds");
        return new RunSpec(
                taskId,
                task.revision(),
                definitions.revision(),
                validated.definition(),
                validated.inputs(),
                authorized.content(),
                claims,
                now.toString(),
                budget,
                "agent-task",
                null);
    }

    private Run denial(final Run run, final RuntimeException denied) {
        final var code = code(denied);
        final var terminal = Set.of("budget-exhausted", "expired").contains(code);
        return transition(
                run, terminal ? RunStatus.FAILED : RunStatus.BLOCKED, !terminal && run.claimsHeld(), false, null, code);
    }

    private void ensureLedger(final Run run) {
        ledger.open(hash("budget|" + run.id()), run.id(), run.spec().budget());
        final var monetary = run.spec().pins().get(BestieTaskSpending.PIN);
        if (monetary != null && !run.spec().budget().costBudgetDisabled()) {
            ledger.pinMonetaryLimits(
                    hash("budget-money|" + run.id()),
                    run.id(),
                    mapper.fromString(RunBudgetLedger.MonetaryLimits.class, monetary));
        }
    }

    private void remaining(final Run run) {
        require(
                clock.instant().isBefore(Instant.parse(run.spec().budget().expiresAt())),
                "expired",
                "Logical lifetime ended");
        final var budget = ledger.state(run.id());
        require(
                (budget == null ? run.invocation() : budget.invocations())
                        < run.spec().budget().maxInvocations(),
                "budget-exhausted",
                "Invocation slots exhausted");
        require(budget == null || budgetRemaining(budget), "budget-exhausted", "Cumulative budget exhausted");
    }

    private boolean budgetRemaining(final RunBudgetLedger.State state) {
        return state.requests().size() < state.limits().maxRequests() && state.tokenBudgetRemaining();
    }

    private boolean conflict(final State state, final Run run) {
        return state.runs().values().stream()
                .anyMatch(other -> !other.id().equals(run.id())
                        && other.claimsHeld()
                        && other.spec().claims().stream().anyMatch(run.spec().claims()::contains));
    }

    private State admit(final State state, final String key, final String binding, final Run run) {
        final var prior = state.receipts().get(key);
        if (prior != null) {
            require(prior.binding().equals(binding), "invalid-definition", "Idempotency key was reused");
            return state;
        }
        require(
                mapper.toBytes(run.spec()).length <= 900 * 1024,
                "capacity-exhausted",
                "Pinned specification exceeds control capacity");
        require(
                run.spec().budget().maxRequests() <= 10000
                        && run.spec().budget().maxInvocations() <= 1024,
                "unsupported-capability",
                "Budget exceeds accounting qualification");
        require(
                state.runs().size() < Math.min(maxRuns, 1000)
                        && state.receipts().size() < maxRuns * 8,
                "capacity-exhausted",
                "Protected run/receipt capacity exhausted");
        return new State(
                replace(state.runs(), run.id(), run),
                state.schedules(),
                replace(state.receipts(), key, new Receipt(binding, run.id())));
    }

    private Run queued(final String id, final RunSpec spec, final String source, final String intent) {
        return new Run(
                id,
                spec,
                source,
                intent,
                RunStatus.QUEUED,
                0,
                0,
                false,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                null);
    }

    private Run transition(
            final Run run,
            final RunStatus status,
            final boolean claims,
            final boolean cancel,
            final String next,
            final String reason) {
        return new Run(
                run.id(),
                run.spec(),
                run.source(),
                run.intent(),
                status,
                run.generation(),
                run.invocation(),
                claims,
                cancel,
                run.attempt(),
                run.boot(),
                run.pid(),
                run.processStart(),
                run.leaseUntil(),
                run.invocationDeadline(),
                next,
                run.outcome(),
                run.checkpoints(),
                reason);
    }

    private Run result(
            final Run run,
            final RunStatus status,
            final boolean claims,
            final String next,
            final TaskOutcome outcome,
            final Map<String, String> checkpoints,
            final String reason) {
        return new Run(
                run.id(),
                run.spec(),
                run.source(),
                run.intent(),
                status,
                run.generation(),
                run.invocation(),
                claims,
                run.cancelRequested(),
                run.attempt(),
                run.boot(),
                run.pid(),
                run.processStart(),
                run.leaseUntil(),
                run.invocationDeadline(),
                next,
                outcome,
                checkpoints,
                reason);
    }

    private WorkerProtocol.Reply reply(final boolean allowed, final String code, final Run run, final boolean spec) {
        return new WorkerProtocol.Reply(
                1,
                allowed,
                code,
                load().revision(),
                run.leaseUntil(),
                spec ? run.spec() : null,
                spec ? run.checkpoints() : Map.of(),
                null,
                null);
    }

    private RunView view(final Run run) {
        return records.view(run);
    }

    private Run required(final State state, final String runId) {
        final var run = state.runs().get(runId);
        require(run != null, "not-ready", "Unknown run");
        return run;
    }

    private void change(final Run old, final Run next) {
        if (next.status() != RunStatus.RUNNING
                || next.generation() != old.generation()
                || !Objects.equals(old.attempt(), next.attempt())) {
            closeGit(old.attempt());
            closeReports(old.attempt());
        }
        if (git != null && next.status().terminal()) {
            git.closeRun(next.id());
        }
        update(state -> {
            require(required(state, old.id()).equals(old), "stale-revision", "Run changed");
            return new State(replace(state.runs(), old.id(), next), state.schedules(), state.receipts());
        });
    }

    private CoordinatorRecords.Loaded load() {
        return records.read();
    }

    private void update(final UnaryOperator<State> operation) {
        for (int retry = 0; retry < 32; retry++) {
            final var loaded = load();
            final var next = operation.apply(loaded.state());
            if (next.equals(loaded.state())) {
                return;
            }
            final var terminals = new LinkedHashMap<>(loaded.terminals());
            final var terminalAt = clock.instant().toString();
            next.runs().forEach((id, run) -> {
                final var previous = loaded.state().runs().get(id);
                // Only this actual transition owns a timestamp. A legacy terminal run remains unknown.
                if (run.status().terminal()
                        && previous != null
                        && !previous.status().terminal()) {
                    terminals.putIfAbsent(id, new TerminalTransition(run.generation(), terminalAt));
                }
            });
            try {
                records.publish(
                        loaded.revision(), new Commit(next.runs(), next.schedules(), next.receipts(), terminals));
                BestieEvents.committed(emitter, loaded.state(), next);
                next.runs().forEach((id, run) -> {
                    final var old = loaded.state().runs().get(id);
                    if (git != null) {
                        if (old != null
                                && (run.status() != RunStatus.RUNNING
                                        || run.cancelRequested()
                                        || run.generation() != old.generation()
                                        || !Objects.equals(run.attempt(), old.attempt()))) {
                            closeGit(old.attempt());
                        }
                        if (run.status().terminal()) {
                            git.closeRun(id);
                        }
                    }
                    if (old == null || old.generation() != run.generation() || old.invocation() != run.invocation()) {
                        BestieEvents.workerOwner(emitter, mapper, run, clock.instant(), null);
                    }
                    if (run.status() == RunStatus.RECONCILIATION_REQUIRED
                            && (old == null || old.status() != RunStatus.RECONCILIATION_REQUIRED)) {
                        try {
                            BestieEvents.uncertain(
                                    emitter,
                                    run,
                                    ledger.state(id),
                                    journal.snapshot().revision());
                        } catch (final RuntimeException unavailable) {
                            // Observation cannot turn a committed transition into a failed command.
                        }
                    }
                });
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!conflict.code().equals("stale-revision")) {
                    throw conflict;
                }
            }
        }
        throw failure("not-ready", "Concurrent writers prevented a bounded coordinator update");
    }

    private RunBudgetLedger.State observeBudget(final String runId, final Supplier<RunBudgetLedger.State> operation) {
        final var previous = ledger.state(runId);
        final var next = operation.get();
        try {
            BestieEvents.budget(emitter, previous, next, journal.snapshot().revision());
        } catch (final RuntimeException unavailable) {
            // A telemetry read/export failure cannot revoke a committed dispatch or settlement.
        }
        return next;
    }

    private static <T> Map<String, T> replace(final Map<String, T> source, final String key, final T value) {
        final var result = new LinkedHashMap<>(source);
        result.put(key, value);
        return result;
    }

    private void open() {
        require(!closed && !closing, "not-ready", "Coordinator is closed");
    }

    public ServiceAdmissionGate serviceGate() {
        return serviceGate;
    }

    public void verifyServiceOwnership() throws java.io.IOException {
        workers.verifyOwnership();
    }

    /** Resource closure is independent of terminal model status, cancellation and effect uncertainty. */
    public boolean serviceWorkersKnownEmpty() {
        workers.reconcileClosures();
        if (git != null && !git.resourcesDrained()) {
            return false;
        }
        return load().state().runs().values().stream()
                .noneMatch(run -> (!serviceGate.workerKnownClosed(run.attempt(), run.generation())
                                || (git != null && !git.attemptResourcesDrained(run)))
                        && (run.attempt() != null
                                || run.generation() != 0
                                || run.status().active()
                                || run.status() == RunStatus.RECONCILIATION_REQUIRED));
    }

    /** Finalize while the control server still owns the gate, before lending it to the stop client. */
    public boolean prepareServiceStop() {
        // The server already holds the home gate. Never wait here for a worker handler that
        // holds the coordinator lock and needs that gate to finish an accounting exchange.
        if (!lock.tryLock()) {
            return false;
        }
        try (final var admission = serviceGate.tryExclusive()) {
            verifyAdmission(admission);
            final var fence = serviceGate.state();
            if (closing
                    || !fence.fenced()
                    || fence.closed()
                    || !workers.boot().equals(fence.generation())
                    || !serviceWorkersKnownEmpty()) {
                return false;
            }
            for (final var attempt : List.copyOf(reportAttempts.keySet())) {
                closeReports(attempt);
            }
            reconcile(); // Exact closure and effect evidence still govern terminal transitions.
            preparedDrain = fence;
            return true;
        } finally {
            lock.unlock();
        }
    }

    private boolean stopPrepared() {
        if (preparedDrain == null) {
            return false;
        }
        final var current = serviceGate.state();
        return current.fenced()
                && current.closed()
                && preparedDrain.generation().equals(current.generation())
                && preparedDrain.request().equals(current.request());
    }

    private void verifyAdmission(final ServiceAdmissionGate.Lease lease) {
        try {
            lease.verify();
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Service admission ownership unavailable", unavailable);
        }
    }

    /** Acquires the existing controller identity without scheduler admission or a worker launch. */
    public String acquireServingOwnership() {
        lock.lock();
        try (final var ignored = serviceGate.exclusive()) {
            verifyAdmission(ignored);
            open();
            workers.start(this::dispatch);
            return workers.boot();
        } finally {
            lock.unlock();
        }
    }

    /** Called only after the shared fence is published. Does not manufacture termination facts. */
    public void drainService() {
        lock.lock();
        try {
            if (git != null) {
                git.fenceAll();
            }
            if (!serviceGate.state().fenced()) {
                throw new IllegalStateException("Service drain requires a durable admission fence");
            }
            update(state -> {
                final var runs = new LinkedHashMap<>(state.runs());
                runs.replaceAll((id, run) -> {
                    if (run.status().terminal()) {
                        return run;
                    }
                    return transition(
                            run,
                            run.status().active() || run.status() == RunStatus.RECONCILIATION_REQUIRED
                                    ? RunStatus.RECONCILIATION_REQUIRED
                                    : RunStatus.CANCELLED,
                            run.status().active() || run.claimsHeld(),
                            true,
                            null,
                            "effects-unconfirmed".equals(run.reason())
                                    ? run.reason()
                                    : "service-drain-termination-unconfirmed");
                });
                return new State(runs, state.schedules(), state.receipts());
            });
            load().state().runs().values().forEach(run -> workers.cancel(run.attempt()));
        } finally {
            lock.unlock();
        }
    }

    private static String bounded(final String value) {
        require(
                value != null && !value.isBlank() && value.length() <= 256,
                "invalid-definition",
                "Bounded caller/request identity required");
        return value;
    }

    private String identity(final String operation, final String caller, final String requestId) {
        return hash(operation + "|" + mapper.toString(List.of(bounded(caller), bounded(requestId))));
    }

    private static String hash(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String code(final RuntimeException failure) {
        if (failure instanceof BestieJournal.JournalException journal) {
            return journal.code();
        }
        if (failure instanceof TaskValidationService.ValidationException validation) {
            return validation.code();
        }
        return "not-ready";
    }

    private static void require(final boolean valid, final String code, final String message) {
        if (!valid) {
            throw failure(code, message);
        }
    }

    private static BestieJournal.JournalException failure(final String code, final String message) {
        return new BestieJournal.JournalException(code, message);
    }

    @Override
    public void close() {
        final boolean drained;
        lock.lock();
        try {
            if (closed || closeInProgress) {
                return;
            }
            closing = true;
            closeInProgress = true;
            drained = stopPrepared();
            customInvocations.values().forEach(invocation -> invocation.task().cancel(true));
            customInvocations.clear();
            // The stop client may now be holding the home gate while waiting for this process.
            // A matching closed drain already fenced/drained Git and reconciled under that gate.
            if (!drained && git != null) {
                git.close();
            }
            if (!drained && serving) {
                reconcile();
                update(state -> {
                    final var runs = new LinkedHashMap<>(state.runs());
                    runs.replaceAll((id, run) -> run.status().active()
                            ? transition(
                                    run,
                                    RunStatus.RECONCILIATION_REQUIRED,
                                    true,
                                    true,
                                    null,
                                    "shutdown-termination-unconfirmed")
                            : run);
                    return new State(runs, state.schedules(), state.receipts());
                });
                load().state().runs().values().forEach(run -> workers.cancel(run.attempt()));
            }
        } catch (final RuntimeException | Error failure) {
            closeInProgress = false; // Retry shutdown without reopening admissions or dispatch.
            throw failure;
        } finally {
            lock.unlock();
        }
        // Do not hold the coordinator lock while workers settle and send cleanup receipts.
        try {
            workers.onExit().get(6, java.util.concurrent.TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (final java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unknown) {
            // A failed bounded join retains durable resource/effect debt, not a death claim.
        }
        lock.lock();
        try {
            // Preserve a cleanup failure as primary if worker teardown also fails.
            try (workers) {
                if (!drained) {
                    reconcile();
                }
                for (final var attempt : List.copyOf(reportAttempts.keySet())) {
                    closeReports(attempt);
                }
                registrations.clear();
            }
            closed = true;
        } finally {
            closeInProgress = false;
            lock.unlock();
        }
    }
}
