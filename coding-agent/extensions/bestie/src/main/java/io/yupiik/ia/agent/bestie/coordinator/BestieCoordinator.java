/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.*;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsEvidence;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsPolicy;
import io.yupiik.ia.agent.bestie.connection.NamedHttpsReads;
import io.yupiik.ia.agent.bestie.execution.BestieTaskSpending;
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.Cancellation;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService.PendingReason;
import io.yupiik.ia.agent.bestie.report.ReportRevocation;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.bestie.schedule.AutomationValidationService;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate.WorkerEvidence;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate.WorkerEvidenceStatus;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.ControllerBudgetDenial;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskOutcomeValidator;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;

/**
 * Durable, model-free admission and scheduler service. No background thread or provider activity is
 * started by construction or by inspection. The embedding service calls tick on its own timer.
 * Journal CAS is the sole commit point; all in-memory state is disposable.
 */
public final class BestieCoordinator implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(BestieCoordinator.class.getName());
    private static final String KIND = "coordinator";
    private static final String TERMINAL_RECEIPT_KIND = BestieJournal.TERMINAL_ARCHIVE_KIND;
    private static final String LEARNING_SCHEDULE = "@learning";
    private static final String LEARNING_DISABLED = "@disabled";
    private static final String LEARNING_RECEIPT = "builtin-learning|";
    private final BestieJournal journal;
    private final EventSender emitter;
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
    private final ManagedHttpsPolicy managedHttps;
    private final ManagedHttpsEvidence httpsEvidence;
    private final Map<String, HttpsCall> httpsCalls = new ConcurrentHashMap<>();
    private final Map<String, ReportAttempt> reportAttempts = new LinkedHashMap<>();

    private final Map<String, WorkerProtocol.Request> registrations = new LinkedHashMap<>();
    private WorkerProtocol.Request reportRequest;
    private Run reportRun;
    private final int maxWorkers;
    private final int maxRuns;
    private final ReentrantLock lock = new ReentrantLock();
    // Diagnostic state only, guarded by lock. One last warning per run, shared by startup and ticks.
    private final LinkedHashMap<String, RecoveryWarning> recoveryWarnings = new LinkedHashMap<>();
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
            final EventSender emitter) {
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
            final EventSender emitter) {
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
            final EventSender emitter) {
        this.journal = Objects.requireNonNull(journal);
        this.emitter = Objects.requireNonNull(emitter);
        this.serviceGate = new ServiceAdmissionGate(workers.home(), journal, mapper);
        this.managedHttps = customTools == null
                ? new ManagedHttpsPolicy(serviceGate.home())
                : new ManagedHttpsPolicy(
                        serviceGate.home(),
                        customTools.restrictedHttps(),
                        customTools.httpsLimits(),
                        customTools::checkHttpsConfiguration);
        this.httpsEvidence = new ManagedHttpsEvidence(journal);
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

    public CoordinatorModels.Observation recentRuns(final String target, final int limit) {
        return records.observeRuns(target, limit);
    }

    public CoordinatorModels.Observation latestRunForTask(final String taskId) {
        return records.latestRunForTask(taskId);
    }

    public CoordinatorModels.Observation runsByLogCorrelation(final String correlationId) {
        return records.runsByLogCorrelation(correlationId);
    }

    public Snapshot snapshot() {
        return snapshot(load());
    }

    private Snapshot snapshot(final CoordinatorRecords.Loaded loaded) {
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
        return retainedRun(runId).outcome();
    }

    public RunView task(final String runId) {
        return view(retainedRun(runId));
    }
    /**
     * Removes an expired, durably redacted, unheld terminal run from hot coordinator authority.
     * Returns true if removed or already absent, false if the current owner is ineligible.
     * Original journal history and independent safety records are not erased. Replay is preserved
     * through the terminal archive, or refused by the existing receipt-expiry tombstone.
     */
    public boolean retireExpiredRun(final String runId) {
        return retireExpiredRun(runId, false);
    }

    public boolean retireExpiredRun(final String runId, final boolean deletion) {
        return retireExpiredRun(runId, deletion, null);
    }

    public boolean retireExpiredRun(final String runId, final boolean deletion, final BooleanSupplier pending) {
        final var journal = pending == null ? this.journal : this.journal.forMaintenance(pending);
        final var serviceGate =
                pending == null ? this.serviceGate : new ServiceAdmissionGate(this.serviceGate.home(), journal, mapper);
        final var records = pending == null ? this.records : new CoordinatorRecords(journal, mapper);
        Objects.requireNonNull(runId, "runId");
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            final var retention = new BestieRunRetention(journal, mapper, clock, 1000);
            for (int retry = 0; retry < 32; retry++) {
                final var observed = records.readForPublish();
                final var loaded = observed.loaded();
                if (!loaded.state().runs().containsKey(runId)) {
                    return true;
                }
                try {
                    if (retention.rolloverCandidate(loaded.revision(), runId::equals, deletion) == null
                            || !settledReportStaging(
                                    journal, loaded.state().runs().get(runId), loaded.revision(), false)) {
                        return false;
                    }
                    final var terminals = new LinkedHashMap<>(loaded.terminals());
                    final var retirement =
                            prepareRetirement(records, loaded.revision(), loaded.state(), terminals, runId);
                    final var revision = records.publishRetirement(
                            observed,
                            retirement.archive(),
                            retirement.remaining().receipts(),
                            terminals);
                    expireRetiredArchive(records, revision, retirement);
                    return true;
                } catch (final BestieJournal.JournalException conflict) {
                    if (!"stale-revision".equals(conflict.code())) {
                        throw conflict;
                    }
                }
            }
            throw failure("not-ready", "Concurrent writers prevented a bounded retirement");
        } finally {
            lock.unlock();
        }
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
            final var retired = terminalReceipt(key, key);
            if (retired != null) {
                checkBinding(retired, binding);
                return view(retired.run());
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
            final var retired = terminalReceipt(key, key);
            if (retired != null) {
                checkBinding(retired, binding);
                return view(retired.run());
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
            if (!run.cancelRequested() || !Objects.equals(run.boot(), workers.boot())) {
                final var cleaned = reportCleanupComplete(run) && (git == null || git.attemptResourcesDrained(run));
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

    /** Inspect or release one exact held attempt. Operator input is not evidence. */
    public RunRecovery recoverFailedRun(final String runId, final long generation, final boolean apply) {
        return recoverFailedRun(runId, generation, apply, null, null, RecoveryOrigin.OPERATOR);
    }

    private enum RecoveryOrigin {
        DRAIN,
        OPERATOR,
        STARTUP,
        TICK
    }

    public enum RecoveryAction {
        CHECK,
        RELEASE,
        ACKNOWLEDGE
    }

    /** Authenticated owner Management; out-of-process surfaces use the current daemon, not offline drain. */
    public RunRecovery ownerRecovery(
            final RecoveryAction action,
            final String owner,
            final String requestId,
            final String runId,
            final long generation) {
        bounded(owner);
        bounded(requestId);
        lock.lock();
        try {
            if (serving) {
                return ownerRecoveryLocal(action, owner, requestId, runId, generation);
            }
        } finally {
            lock.unlock();
        }
        // The socket authenticates the same Unix owner and binds the challenge to the live authority.
        // No retry or offline mutation after uncertain contact.
        try {
            final var payload = Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                            mapper.toString(List.of(action.name(), owner, requestId, runId, Long.toString(generation)))
                                    .getBytes(StandardCharsets.UTF_8));
            final var decoded = mapper.fromString(Object.class, new ServiceControlClient(serviceGate).recover(payload));
            final var run = required(load().state(), runId);
            require(run.generation() == generation, "stale-revision", "Attempt changed");
            if (!(decoded instanceof List<?> reply)
                    || reply.size() != 4
                    || !(reply.getFirst() instanceof String status)
                    || !(reply.get(1) instanceof List<?> codes)
                    || !(reply.get(2) instanceof List<?> holders)
                    || !run.status().toJsonString().equals(reply.get(3))) {
                throw new IOException("Recovery state changed");
            }
            return recovery(
                    run,
                    status,
                    codes.stream().map(String.class::cast).toList(),
                    holders.stream()
                            .map(holder -> mapper.fromString(ClaimHolder.class, mapper.toString(holder)))
                            .toList());
        } catch (final IOException unavailable) {
            final var run = required(load().state(), runId);
            require(run.generation() == generation, "stale-revision", "Attempt changed");
            return recovery(run, "unknown", List.of("owner-recovery-unavailable"), List.of());
        }
    }

    private RunRecovery ownerRecoveryLocal(
            final RecoveryAction action,
            final String owner,
            final String requestId,
            final String runId,
            final long generation) {
        return switch (action) {
            case CHECK -> recoverFailedRun(runId, generation, false);
            case RELEASE -> recoverFailedRun(runId, generation, true, bounded(owner), null, RecoveryOrigin.OPERATOR);
            case ACKNOWLEDGE -> acknowledgeUnknownEffects(owner, requestId, runId, generation);
        };
    }

    /** Called only by the challenged same-owner local service channel. */
    public String localOwnerRecovery(final ServiceAdmissionGate.State expected, final String payload)
            throws IOException {
        final var decoded = mapper.fromString(
                Object.class, new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8));
        if (!(decoded instanceof List<?> fields)
                || fields.size() != 5
                || !(fields.getFirst() instanceof String action)
                || !(fields.get(1) instanceof String owner)
                || !(fields.get(2) instanceof String request)
                || !(fields.get(3) instanceof String run)
                || !(fields.get(4) instanceof String generation)) {
            throw new IOException("Invalid recovery request");
        }
        if (!lock.tryLock()) {
            throw new IOException("Recovery controller busy");
        }
        if (OwnerOrphanRecovery.CHECK.equals(action) || OwnerOrphanRecovery.APPLY.equals(action)) {
            try {
                final var result = localOrphanCleanup(expected, action, owner, request, run, generation);
                return Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.toBytes(result));
            } finally {
                lock.unlock();
            }
        }
        try (final var admission = serviceGate.tryExclusive()) {
            admission.verify();
            verifyServiceOwnership();
            if (!serving
                    || !expected.equals(serviceGate.state())
                    || !workers.boot().equals(expected.generation())) {
                throw new IOException("Recovery owner changed");
            }
            final var result = ownerRecoveryLocal(
                    RecoveryAction.valueOf(action),
                    bounded(owner),
                    bounded(request),
                    bounded(run),
                    Long.parseLong(generation));
            return recoveryReply(result);
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Object> localOrphanCleanup(
            final ServiceAdmissionGate.State expected,
            final String action,
            final String acceptance,
            final String token,
            final String run,
            final String generation) {
        final var applying = OwnerOrphanRecovery.APPLY.equals(action);
        if (!OwnerOrphanRecovery.exact(run)
                || (applying
                        ? !OwnerOrphanRecovery.ACCEPTANCE.equals(acceptance) || !OwnerOrphanRecovery.exact(token)
                        : !acceptance.isEmpty() || !token.isEmpty())) {
            return OwnerOrphanRecovery.blocked("Exact run and verified-cleanup approval required");
        }
        try (final var admission = serviceGate.tryExclusiveExisting()) {
            admission.verify();
            verifyServiceOwnership();
            if (!serving
                    || closing
                    || closed
                    || !expected.fenced()
                    || expected.closed()
                    || !expected.equals(serviceGate.inspectState())
                    || !workers.boot().equals(expected.generation())) {
                return OwnerOrphanRecovery.blocked("Current fenced service generation required");
            }
            if (!workers.noActiveOwnership()
                    || processes.values().stream().anyMatch(Process::isAlive)
                    || !registrations.isEmpty()
                    || !customReservations.isEmpty()
                    || !customInvocations.isEmpty()
                    || !httpsCalls.isEmpty()
                    || !reportAttempts.isEmpty()
                    // LegacyOrphanObligations checks durable Git receipts without reconciling them.
                    || (git != null && !git.localResourcesDrained())) {
                return OwnerOrphanRecovery.blocked("Current controller retains worker or resource ownership");
            }
            final var proof = new io.yupiik.ia.agent.bestie.service.OwnerOrphanLinuxProof();
            return new LegacyOrphanAbandonment(
                            journal,
                            serviceGate,
                            mapper,
                            clock,
                            new io.yupiik.ia.agent.bestie.service.LegacyOrphanLinuxProof()::observe)
                    .operatorCleanup(
                            expected, run, Long.parseLong(generation), applying ? token : null, (target, spawn) -> {
                                final var evidence = proof.observe(target, spawn);
                                admission.verify();
                                verifyServiceOwnership();
                                return evidence;
                            });
        } catch (final java.nio.file.FileSystemException | RuntimeException unavailable) {
            if (applying && unavailable instanceof RuntimeException runtime) {
                // Storage or gate failure can occur after commit; do not send a refusal in its place.
                throw runtime;
            }
            return OwnerOrphanRecovery.blocked("Current controller, journal or native cleanup evidence unavailable");
        } catch (final IOException refusal) {
            return OwnerOrphanRecovery.blocked(refusal.getMessage());
        }
    }

    private String recoveryReply(final RunRecovery result) {
        final var full = recoveryReply(result, result.blockers(), result.blockedBy());
        if (full.length() <= ServiceControlServer.Recovery.MAX_RESULT_BYTES) {
            return full;
        }
        final var blockers = new ArrayList<>(result.blockers());
        blockers.add("claim-holders-truncated");
        var reply = recoveryReply(result, blockers, List.of());
        for (int count = 1; count <= result.blockedBy().size(); count++) {
            final var candidate =
                    recoveryReply(result, blockers, result.blockedBy().subList(0, count));
            if (candidate.length() > ServiceControlServer.Recovery.MAX_RESULT_BYTES) {
                break;
            }
            reply = candidate;
        }
        return reply;
    }

    private String recoveryReply(
            final RunRecovery result, final List<String> blockers, final List<ClaimHolder> holders) {
        final var json = mapper.toString(List.of(result.status(), blockers, holders, result.runStatus()));
        // The channel is ASCII. JSON escapes preserve non-ASCII text and make length equal to bytes.
        final var ascii = new StringBuilder(json.length());
        for (int i = 0; i < json.length(); i++) {
            final var unit = json.charAt(i);
            if (unit <= 127) {
                ascii.append(unit);
            } else {
                ascii.append("\\u").append(HexFormat.of().toHexDigits(unit));
            }
        }
        return ascii.toString();
    }

    /** Trusted authenticated owner boundary (local CLI or owner Management), never worker authority. */
    public RunRecovery acknowledgeUnknownEffects(
            final String owner, final String requestId, final String runId, final long generation) {
        return recoverFailedRun(
                runId,
                generation,
                true,
                owner,
                identity("acknowledge-run-effects", owner, requestId),
                RecoveryOrigin.OPERATOR);
    }

    private RunRecovery recoverFailedRun(
            final String runId,
            final long generation,
            final boolean apply,
            final String owner,
            final String acknowledgmentKey,
            final RecoveryOrigin origin) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            if (origin != RecoveryOrigin.DRAIN) {
                open();
            }
            final var publication = records.readForPublish();
            final var loaded = publication.loaded();
            final var state = loaded.state();
            final var binding = hash(runId + "|" + generation);
            final var settlementKey = hash("failed-run-release|" + binding);
            if (acknowledgmentKey != null && !state.receipts().containsKey(acknowledgmentKey)) {
                final var retired = terminalReceipt(null, acknowledgmentKey);
                if (retired != null) {
                    checkBinding(retired, binding);
                    require(
                            retired.run().id().equals(runId)
                                    && retired.receipt().effectsAcknowledgment() != null,
                            "invalid-definition",
                            "Idempotency key was reused");
                    return recovery(retired.run(), "released", List.of(), List.of());
                }
            } else if (acknowledgmentKey == null && !state.runs().containsKey(runId)) {
                final var retired = terminalReceipt(runId, settlementKey);
                if (retired != null) {
                    require(retired.run().generation() == generation, "stale-revision", "Attempt changed");
                    return recovery(retired.run(), "released", List.of(), List.of());
                }
            }
            final var run = required(state, runId);
            require(run.generation() == generation, "stale-revision", "Attempt changed");
            final var prior =
                    acknowledgmentKey == null ? null : state.receipts().get(acknowledgmentKey);
            if (prior != null) {
                require(
                        prior.binding().equals(binding)
                                && prior.runId().equals(runId)
                                && prior.effectsAcknowledgment() != null,
                        "invalid-definition",
                        "Idempotency key was reused");
                return recovery(run, "released", List.of(), List.of());
            }
            final var finishing = run.status() == RunStatus.FINISHING;
            if (!run.claimsHeld() || (!finishing && run.status() != RunStatus.RECONCILIATION_REQUIRED)) {
                if (acknowledgmentKey == null
                        && run.status().terminal()
                        && !run.claimsHeld()
                        && state.receipts().containsKey(settlementKey)) {
                    return recovery(run, "released", List.of(), List.of());
                }
                return recoveryDisposition(state, run, acknowledgmentKey == null);
            }
            final var acknowledging = acknowledgmentKey != null;
            final var blockers = new ArrayList<String>();
            final var unknownEffects = new ArrayList<String>();
            final var gate = serviceGate.state();
            final var orphan = run.boot() != null && (!serving || !Objects.equals(run.boot(), workers.boot()));
            if (serving) {
                verifyServiceOwnership();
                if (gate.fenced() && !orphan && origin == RecoveryOrigin.TICK) {
                    blockers.add("service-fenced");
                }
            } else if (!gate.fenced() || !gate.closed()) {
                // Only the active controller can inspect its in-memory resources. The CLI
                // must use a completed service drain before making a recovery decision.
                blockers.add("active-owner-or-drain-required");
            }
            final var evidence = run.attempt() == null ? null : recoveryEvidence(run, generation);
            if (run.attempt() == null || run.boot() == null) {
                blockers.add("attempt-unavailable");
            }
            if (evidence != null) {
                switch (serviceGate.workerLiveness(run.id(), run.boot(), run.attempt(), generation)) {
                    case LIVE -> blockers.add("worker-process-live");
                    case NOT_OBSERVED -> {
                        if (evidence.status() == WorkerEvidenceStatus.TERMINATION_UNVERIFIED) {
                            blockers.add("worker-process-not-observed");
                        }
                    }
                    case UNVERIFIED -> {
                        if (evidence.status() == WorkerEvidenceStatus.TERMINATION_UNVERIFIED) {
                            blockers.add("worker-process-identity-unverified");
                        }
                    }
                }
                if (evidence.status() == WorkerEvidenceStatus.HANDOFF_UNVERIFIED) {
                    blockers.add("worker-handoff-unverified");
                } else if (evidence.status() == WorkerEvidenceStatus.TERMINATION_UNVERIFIED) {
                    blockers.add("worker-termination-proof-unavailable");
                }
                blockers.addAll(resourceDrainBlockers(run));
                if (blockers.isEmpty()) {
                    checkRecoveryEffects(
                            run,
                            !evidence.effectsResolved() || (finishing && "effects-unconfirmed".equals(run.reason())),
                            acknowledging,
                            blockers,
                            unknownEffects);
                }
            }
            if (finishing && run.outcome() == null) {
                blockers.add("accepted-outcome-unavailable");
            } else if (!finishing && run.outcome() != null) {
                blockers.add("outcome-present");
            }
            if (acknowledging && unknownEffects.isEmpty()) {
                blockers.add("no-unknown-effects-to-acknowledge");
            }
            if (!blockers.isEmpty() || !apply) {
                return recovery(run, blockers.isEmpty() ? "ready" : "held", blockers, List.of());
            }
            final var recoveredAt = clock.instant();
            final var next = finishing
                    ? settledOutcome(run, evidence, expired(run, recoveredAt), acknowledging, !unknownEffects.isEmpty())
                    : transition(
                            run,
                            run.cancelRequested() && !orphan && unknownEffects.isEmpty()
                                    ? RunStatus.CANCELLED
                                    : RunStatus.FAILED,
                            false,
                            run.cancelRequested(),
                            null,
                            acknowledging
                                    ? "unknown-effects-acknowledged"
                                    : !unknownEffects.isEmpty()
                                            ? "effects-unconfirmed"
                                            : orphan
                                                    ? "orphan-recovery-verified"
                                                    : run.cancelRequested() ? "cancelled" : "worker-failed");
            final var receipts = new LinkedHashMap<>(state.receipts());
            final var now = recoveredAt.toString();
            require(
                    receipts.size() + (acknowledging ? 2 : 1) <= maxRuns * 8,
                    "capacity-exhausted",
                    "Receipt capacity exhausted");
            // Use the existing receipt envelope. The versioned binding contains only audit metadata.
            receipts.put(
                    settlementKey,
                    new Receipt(
                            mapper.toString(Arrays.asList(
                                    finishing ? "finishing-run-settlement-v1" : "failed-run-release-v1",
                                    switch (origin) {
                                        case STARTUP -> "startup";
                                        case TICK -> "tick";
                                        case DRAIN -> "drain";
                                        case OPERATOR -> acknowledging ? "owner-acknowledgment" : "verified";
                                    },
                                    owner == null
                                            ? (origin == RecoveryOrigin.OPERATOR ? "local-operator" : workers.boot())
                                            : owner,
                                    generation,
                                    run.attempt(),
                                    now,
                                    run.reason(),
                                    evidence.receipt(),
                                    List.copyOf(unknownEffects))),
                            runId));
            if (acknowledging) {
                receipts.put(
                        acknowledgmentKey,
                        new Receipt(
                                binding,
                                runId,
                                new EffectsAcknowledgment(
                                        owner,
                                        generation,
                                        run.attempt(),
                                        now,
                                        run.reason(),
                                        List.copyOf(unknownEffects))));
            }
            final var terminals = new LinkedHashMap<>(loaded.terminals());
            if (next.status().terminal()) {
                terminals.putIfAbsent(runId, new TerminalTransition(generation, now));
            }
            final var nextState = new State(replace(state.runs(), runId, next), state.schedules(), receipts);
            admission.verify();
            if (serving) {
                verifyServiceOwnership();
            }
            if (serviceGate.workerLiveness(run.id(), run.boot(), run.attempt(), generation)
                    == ServiceAdmissionGate.WorkerLiveness.LIVE) {
                return recovery(run, "held", List.of("worker-process-live"), List.of());
            }
            // Same authority frame and CAS for the audit and the release; never retry against unchecked evidence.
            records.publish(publication, new Commit(nextState.runs(), nextState.schedules(), receipts, terminals));
            BestieEvents.committed(emitter, state, nextState);
            processes.remove(run.attempt());
            retireSettledAttempt(run, next);
            return recovery(next, next.claimsHeld() ? "unchanged" : "released", List.of(), List.of());
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Service ownership unavailable", unavailable);
        } finally {
            lock.unlock();
        }
    }

    private RunRecovery recoveryDisposition(final State state, final Run run, final boolean verified) {
        if (run.status().terminal()) {
            if (run.claimsHeld()) {
                return recovery(run, "held", List.of("terminal-claims-inconsistent"), List.of());
            }
            final var released = verified
                    && run.status() == RunStatus.FAILED
                    && Set.of("effects-unconfirmed", "unknown-effects-acknowledged", "orphan-recovery-verified")
                            .contains(Objects.toString(run.reason(), ""));
            return recovery(run, released ? "released" : "unchanged", List.of(), List.of());
        }
        if (run.status() == RunStatus.QUEUED) {
            final var holders = CoordinatorRecords.claimHolders(CoordinatorRecords.heldClaims(state.runs()), run);
            if (!holders.isEmpty()) {
                return recovery(run, "blocked-by-claims", List.of("inspect-claim-holders"), holders);
            }
        }
        if (run.status().active()) {
            return recovery(
                    run,
                    "active",
                    List.of(
                            run.cancelRequested() || run.status() == RunStatus.CANCELLATION_PENDING
                                    ? "wait-for-cancellation"
                                    : "wait-or-cancel-active-run"),
                    List.of());
        }
        return recovery(
                run,
                "unchanged",
                List.of(run.claimsHeld() ? "cancel-or-resume-claim-holder" : "no-recoverable-claims"),
                List.of());
    }

    private RunRecovery recovery(
            final Run run, final String status, final List<String> blockers, final List<ClaimHolder> blockedBy) {
        return new RunRecovery(
                run.id(),
                run.generation(),
                run.status().toJsonString(),
                run.reason(),
                status,
                List.copyOf(blockers),
                blockedBy,
                blockers.stream().map(BestieCoordinator::recoveryGuidance).toList(),
                run.spec().permitsIndependentRuns(),
                CoordinatorModels.settlement(run));
    }

    private static String recoveryGuidance(final String blocker) {
        return switch (blocker) {
            case "inspect-claim-holders" -> "Inspect each listed run ID and generation, not this queued successor.";
            case "claim-holders-truncated" ->
                "This reply does not contain all claim holders. Refresh the Runs view for the full list.";
            case "wait-or-cancel-active-run" ->
                "Wait or request cancellation on this exact run using Management or bestie controller --operation cancel; then inspect again.";
            case "wait-for-cancellation" ->
                "Wait for the owning controller to observe worker exit and cleanup, then inspect again.";
            case "cancel-or-resume-claim-holder" ->
                "If this run holds a claim, use its existing cancel or resume control; failed-attempt recovery does not apply.";
            case "no-recoverable-claims" ->
                "No failed-attempt recovery applies. If queued, check service health, capacity, and scheduling.";
            case "terminal-claims-inconsistent", "attempt-unavailable" ->
                "Preserve the journal and ask the service operator to investigate the missing or inconsistent attempt.";
            case "accepted-outcome-unavailable" ->
                "Preserve the journal and investigate the missing accepted outcome; do not replay this attempt.";
            case "active-owner-or-drain-required", "service-fenced" ->
                "Use Check recovery in the active owner's Management for an orphan. Offline CLI apply still requires a completed drain.";
            case "owner-recovery-unavailable" ->
                "Could not confirm the response from the active controller. Check service health and check this generation again before assuming any change.";
            case "worker-handoff-unverified" ->
                "No unique matching worker launch is available for this generation. Preserve the journal and investigate the attempt binding.";
            case "worker-termination-proof-unavailable" ->
                "No trusted exact termination and scope-cleanup proof is available. A legacy launch alone, a restart, or a missing PID cannot release claims.";
            case "worker-process-live" ->
                "A live process matches this worker's recorded identity. Wait for trusted termination and cleanup evidence, then check again.";
            case "worker-process-not-observed" ->
                "No live match was observed. This does not prove exit or cleanup and cannot release claims.";
            case "worker-process-identity-unverified" ->
                "The recorded worker identity is missing or cannot be verified in this OS process view. Keep the hold and investigate.";
            case "resources-not-drained" ->
                "Wait for the owned worker or custom invocation to close; check resource diagnostics.";
            case "https-drain-unverified" -> "Check managed HTTPS drainage records for this attempt.";
            case "git-drain-unverified" -> "Check Git resource cleanup records for this attempt.";
            case "git-effects-acknowledgment-required",
                    "custom-effects-acknowledgment-required",
                    "pinned-recovery-policy-unavailable" ->
                "Inspect the external system; if you accept the risk of duplicate effects, review the separate owner acknowledgment for this exact run and generation.";
            case "custom-effect-history-unverified" ->
                "Investigate malformed or unavailable custom effect records; acknowledgment cannot override invalid evidence.";
            case "no-unknown-effects-to-acknowledge" ->
                "Use ordinary verified reconciliation instead; no eligible unknown effects were found.";
            case "outcome-present" -> "Inspect the retained outcome and Inbox; recovery cannot discard an outcome.";
            case "request-accounting-unsettled" -> "Investigate outstanding request accounting; do not reset counters.";
            case "report-staging-cleanup-unverified" ->
                "Check report cleanup diagnostics. For untracked legacy staging, inspect after a completed drain; do not delete staging to manufacture evidence.";
            default -> "Review diagnostics and ask the service operator to investigate.";
        };
    }

    public record RunRecovery(
            String runId,
            long generation,
            String runStatus,
            String reason,
            String status,
            List<String> blockers,
            List<ClaimHolder> blockedBy,
            List<String> guidance,
            boolean independentRuns,
            String settlement) {}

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
                // Receipt and public projection come from the same privacy-aware, validated read.
                return view(required(loaded, prior.runId()));
            }
            final var retired = terminalReceipt(null, key);
            if (retired != null) {
                checkBinding(retired, binding);
                return view(retired.run());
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
                try {
                    remaining(run);
                } catch (final BudgetDenied denied) {
                    recordContinuationDenial(run, denied.denial);
                    throw denied;
                }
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
                final var firstQueuedCancellation = !resume && run.status() == RunStatus.QUEUED && generation == 0;
                update(firstQueuedCancellation, state -> {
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
                    final var archived = terminalReceipt(null, key);
                    if (archived != null) {
                        checkBinding(archived, binding);
                        return state;
                    }
                    final var current = required(state, runId);
                    require(current.equals(run), "stale-revision", "Run changed");
                    final Run next;
                    if (resume) {
                        next = transition(current, RunStatus.QUEUED, current.claimsHeld(), false, null, null);
                    } else if (current.status().terminal()) {
                        next = current; // Cancellation cannot undo a completed effect.
                    } else if (current.status() == RunStatus.FINISHING
                            || current.status() == RunStatus.RECONCILIATION_REQUIRED) {
                        // Keep accepted completion in FINISHING, and preserve the original hold reason.
                        next = transition(
                                current, current.status(), current.claimsHeld(), true, null, current.reason());
                    } else if (current.status().active()) {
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
                    receipts.put(key, new Receipt(binding, runId));
                    return new State(replace(state.runs(), runId, next), state.schedules(), receipts);
                });
            }
            if (!resume) {
                workers.cancel(run.attempt());
            }
            // Read the public projection anew: a privacy fence may have landed after the commit.
            return task(runId);
        } finally {
            lock.unlock();
        }
    }

    /** One scheduler iteration: no model polling, sleeps or implicit retries. */
    public Snapshot tick() {
        return tick(null);
    }

    /** Daemon iteration with schedule wake hints. Hints never confer dispatch authority. */
    public Snapshot tick(final Consumer<Instant> wakeAt) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            if (serviceGate.state().fenced()) {
                return snapshot();
            }
            if (!serving) {
                workers.start(this::dispatch, this::closeHttps, serviceGate);
                recoverOrphanedRuns();
            }
            // Closure reconciliation can write. Observe only after it, and reuse the
            // observation as the result only when no remaining phase can mutate it.
            final var observed = reconcile(RecoveryOrigin.TICK);
            final var definitions = scheduleCatalog(wakeAt);
            if (definitions != null
                    && wakeAt != null
                    && observed != null
                    && definitions.automations().values().stream()
                            .noneMatch(automation ->
                                    Boolean.TRUE.equals(automation.definition().enabled()))) {
                return snapshot(observed);
            }
            if (definitions != null) {
                evaluateSchedules(definitions, wakeAt);
            }
            var candidates = byAdmissionTime(load());
            boolean advancedWaiting = false;
            for (final var run : candidates) {
                if (run.status() == RunStatus.WAITING
                        && run.nextEligible() != null
                        && !clock.instant().isBefore(Instant.parse(run.nextEligible()))) {
                    advancedWaiting = true;
                    try {
                        authority.revalidate(run.spec());
                        remaining(run);
                        change(run, transition(run, RunStatus.QUEUED, true, false, null, null));
                    } catch (final RuntimeException denied) {
                        change(run, denial(run, denied));
                    }
                }
            }
            if (advancedWaiting) {
                // Include newly queued runs, but do not replay the journal for an unchanged pass.
                candidates = byAdmissionTime(load());
            }
            for (final var run : candidates) {
                if (run.status() == RunStatus.QUEUED) {
                    start(run);
                }
            }
            final var settled = load();
            if (wakeAt != null) {
                for (final var run : settled.state().runs().values()) {
                    if (run.status().active()) {
                        wakeAt.accept(Instant.MIN);
                    } else if (automaticallyRecheckedHold(run)) {
                        // Process/resource state can change without a watched journal write. Do not
                        // spin on an indefinitely held attempt; a durable change can wake us sooner.
                        wakeAt.accept(clock.instant().plusSeconds(60));
                    } else if (!run.status().terminal() && run.status() != RunStatus.RECONCILIATION_REQUIRED) {
                        wakeAt.accept(Instant.parse(run.spec().budget().expiresAt()));
                        if (run.status() == RunStatus.WAITING && run.nextEligible() != null) {
                            wakeAt.accept(Instant.parse(run.nextEligible()));
                        }
                    }
                }
            }
            return snapshot(settled);
        } finally {
            lock.unlock();
        }
    }

    /** Only launcher-owned work can make progress without new durable evidence. */
    public void recheckDaemonClosures() {
        workers.reconcileClosures();
    }

    private static List<Run> byAdmissionTime(final CoordinatorRecords.Loaded loaded) {
        return loaded.state().runs().values().stream()
                .sorted(Comparator.comparing(value -> value.spec().admittedAt()))
                .toList();
    }

    /**
     * Built-in branch of the controller's existing scheduler iteration, not spending authority.
     * The journal consumes an occurrence before the caller invokes idleTick with a fresh observation.
     * A failed/crashed callback is never replayed; lifecycle cadence and consent remain independent.
     */
    public boolean admitLearningOpportunity(
            final BestieLearningSchedule.Definition definition,
            final Supplier<BestieLearningLifecycle.Idle> observation) {
        return admitLearningOpportunity(definition, observation, null);
    }

    public boolean admitLearningOpportunity(
            final BestieLearningSchedule.Definition definition,
            final Supplier<BestieLearningLifecycle.Idle> observation,
            final Consumer<Instant> wakeAt) {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            if (serviceGate.state().fenced()) {
                if (wakeAt != null) {
                    wakeAt.accept(Instant.MIN);
                }
                return false;
            }
            // Only the existing scheduler owner may consume work. Never start a worker/listener here.
            verifyServiceOwnership();
            final var now = clock.instant();
            final var admitted = new AtomicBoolean();
            final var deadline = new AtomicReference<>(Instant.MAX);
            update(state -> {
                // update can retry after journal CAS contention: no result survives a failed attempt.
                admitted.set(false);
                deadline.set(Instant.MAX);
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
                if (wakeAt != null) {
                    if (pendingInstant != null) {
                        final var pendingAt = Instant.parse(pendingInstant);
                        deadline.set(now.isBefore(pendingAt) ? pendingAt : now.plusSeconds(60));
                    } else {
                        final var nextOccurrences = definition.preview(
                                schedules, activation, Instant.parse(evaluated.evaluatedThrough()), 1);
                        if (!nextOccurrences.isEmpty()) {
                            deadline.set(
                                    Instant.parse(nextOccurrences.getFirst().instant()));
                        }
                    }
                }
                final var next = new Schedule(
                        LEARNING_SCHEDULE,
                        definition.revision(),
                        activation.toString(),
                        wakeAt != null
                                        && sameRevision
                                        && previous.evaluatedThrough() != null
                                        && evaluated.due() == null
                                        && evaluated.expired() == null
                                        && Objects.equals(previous.pendingOccurrence(), pending)
                                ? previous.evaluatedThrough()
                                : evaluated.evaluatedThrough(),
                        pending,
                        pendingInstant,
                        expired,
                        coalesced);
                return new State(state.runs(), replace(state.schedules(), LEARNING_SCHEDULE, next), receipts);
            });
            if (wakeAt != null) {
                wakeAt.accept(deadline.get());
            }
            return admitted.get();
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Scheduler ownership unavailable", unavailable);
        } finally {
            lock.unlock();
        }
    }

    private void start(final Run run) {
        if (!clock.instant().isBefore(Instant.parse(run.spec().budget().expiresAt()))) {
            change(
                    run,
                    transition(
                            run, RunStatus.FAILED, false, false, null, ControllerBudgetDenial.LIFETIME_EXPIRED.code()));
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
        final var occupied =
                state.runs().values().stream().filter(this::occupiesWorkerSlot).count();
        if (occupied >= maxWorkers || conflict(state, run)) {
            return;
        }
        try {
            authority.revalidate(run.spec());
            managedHttps.requireCurrent(run.spec());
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
                // A resumable outcome belongs to the previous invocation. Only the checkpoint carries forward.
                null,
                run.checkpoints(),
                null);
        // This durable launch intent owns claims even when Process.start or its pipe is ambiguous.
        update(current -> {
            require(required(current, run.id()).equals(run), "stale-revision", "Run changed");
            require(!conflict(current, run), "not-ready", "Resource conflict");
            return new State(replace(current.runs(), run.id(), preparing), current.schedules(), current.receipts());
        });
        try {
            observeDenial(preparing, attempt, () -> ledger.beginInvocation(hash("invocation|" + attempt), run.id()));
            if (reportsEnabled(preparing)) {
                recordReportStaging(preparing, "report-staging-tracked");
            }
            final var process = workers.launch(
                    run.id(),
                    attempt,
                    generation,
                    load().revision(),
                    serviceGate,
                    control,
                    run.spec().taskRevision());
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
                return settleRequest(run, request);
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
            return dispatchAuthorized(run, request, registered);
        } catch (final RuntimeException denied) {
            return denyDispatch(request, denied);
        } finally {
            lock.unlock();
        }
    }

    private WorkerProtocol.Reply settleRequest(final Run run, final WorkerProtocol.Request request) {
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
        return new WorkerProtocol.Reply(1, true, "settled", load().revision(), null, null, Map.of(), null, null);
    }

    private WorkerProtocol.Reply dispatchAuthorized(
            final Run run, final WorkerProtocol.Request request, final boolean registered) {
        if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE
                || request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
            return invokeCustom(run, request);
        }
        if (request.operation() == WorkerProtocol.Operation.MANAGED_HTTPS_INVOKE
                || request.operation() == WorkerProtocol.Operation.MANAGED_HTTPS_POLL) {
            return invokeHttps(run, request);
        }
        require(request.custom() == null, "invalid-definition", "Unexpected custom payload");
        if (request.operation() == WorkerReportProtocol.OPERATION) {
            return submitReport(run, request);
        }
        require(request.report() == null, "invalid-definition", "Report payload requires report submission");
        if (request.operation() == WorkerProtocol.Operation.GIT_OPEN
                || request.operation() == WorkerProtocol.Operation.GIT_CLOSE) {
            return exchangeGitSession(run, request);
        }
        final var operationKey = hash("dispatch|" + run.attempt() + "|" + bounded(request.requestId()));
        switch (request.operation()) {
            case REGISTER, HEARTBEAT -> {}
            case REQUEST ->
                observeDenial(
                        run,
                        operationKey,
                        () -> observeBudget(
                                run.id(),
                                () -> ledger.reserveRequest(
                                        operationKey,
                                        run.id(),
                                        hash("reservation|" + run.attempt() + "|" + bounded(request.operationId())),
                                        request.inputTokens(),
                                        request.outputTokens())));
            case TOOL -> {
                observeDenial(run, operationKey, () -> ledger.reserveToolCall(operationKey, run.id()));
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
        return permitDispatch(run, request, registered);
    }

    private WorkerProtocol.Reply exchangeGitSession(final Run run, final WorkerProtocol.Request request) {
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

    private WorkerProtocol.Reply permitDispatch(
            final Run run, final WorkerProtocol.Request request, final boolean registered) {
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
    }

    private WorkerProtocol.Reply denyDispatch(final WorkerProtocol.Request request, final RuntimeException denied) {
        if (request.operation() == WorkerReportProtocol.OPERATION) {
            logReportFailure(
                    " requestRef=" + hash(Objects.toString(request.runId(), "") + "|" + request.generation()),
                    request.generation(),
                    ReportPhase.DISPATCH,
                    WorkerReportProtocol.rejection(code(denied)),
                    ReportRevocation.reasonOf(denied));
        }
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
                                                        && !request.completion().effectsResolved())
                                        ? "effects-unconfirmed"
                                        : "invalid-completion"));
            }
        }
        return new WorkerProtocol.Reply(1, false, code(denied), load().revision(), null, null, Map.of(), null, null);
    }

    private WorkerProtocol.Reply invokeHttps(final Run run, final WorkerProtocol.Request request) {
        final var registration = registrations.get(run.attempt());
        require(
                registration != null
                        && request.completion() == null
                        && request.report() == null
                        && request.custom() == null
                        && request.inputTokens() == 0
                        && request.outputTokens() == 0,
                "revoked",
                "Managed HTTPS requires an authenticated worker registration");
        checkGitAuthority(run);
        final var policy = managedHttps.requireCurrent(run.spec());
        require(policy != null, "unsupported-capability", "Managed HTTPS not selected");
        final var code =
                switch (request.operation()) {
                    case MANAGED_HTTPS_POLL -> {
                        final var call = httpsCalls.get(run.attempt());
                        require(
                                request.operationId() == null && call != null,
                                "revoked",
                                "No managed HTTPS invocation");
                        if (!call.result().isDone()) {
                            yield "managed-https-running";
                        }
                        httpsCalls.remove(run.attempt());
                        try {
                            yield "managed-https-" + call.result().get().name();
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw failure("revoked", "Managed HTTPS interrupted");
                        } catch (final java.util.concurrent.ExecutionException unavailable) {
                            throw failure("revoked", "Managed HTTPS result unavailable");
                        }
                    }
                    case MANAGED_HTTPS_INVOKE -> {
                        final var payload = request.operationId();
                        require(
                                payload != null && payload.length() <= 170 && !httpsCalls.containsKey(run.attempt()),
                                "revoked",
                                "Invalid managed HTTPS invocation");
                        final var parts = payload.split(":", -1);
                        require(
                                parts.length == 3 && parts[0].equals(customReservations.remove(run.attempt())),
                                "budget-exhausted",
                                "Managed HTTPS reservation unavailable");
                        final var scope = policy.scope(run.id());
                        require(
                                scope.grants().containsKey(new ManagedHttpsInvocation.Name(parts[1], parts[2])),
                                "revoked",
                                "Managed HTTPS operation not admitted");
                        // Neither the process incarnation nor the control session is selected by invocation data.
                        final var binding = new ManagedHttpsInvocation.Binding(
                                run.id(),
                                run.attempt(),
                                run.generation(),
                                hash(run.boot() + "|" + run.pid() + "|" + run.processStart()),
                                hash(registration.credential() + "|" + registration.requestId()));
                        final var handle = new ManagedHttpsInvocation(scope, binding);
                        final var task = new FutureTask<>(() -> {
                            // Reacquire the home gate on this thread. Release immediately after submitting the
                            // exchange;
                            // neither authority checks nor receipt publication allow a stale owner snapshot to start
                            // IO.
                            final var gate = serviceGate.exclusive();
                            final var released = new java.util.concurrent.atomic.AtomicBoolean();
                            final Runnable release = () -> {
                                if (released.compareAndSet(false, true)) {
                                    gate.close();
                                }
                            };
                            try {
                                verifyAdmission(gate);
                                checkGitAuthority(run);
                                final var current = managedHttps.requireCurrent(run.spec());
                                return handle.dispatchFenced(
                                                binding,
                                                current.owner(),
                                                parts[1],
                                                parts[2],
                                                httpsEvidence,
                                                managedHttps::checkConfiguration,
                                                release)
                                        .orElseThrow(() -> failure("revoked", "Managed HTTPS dispatch unavailable"));
                            } finally {
                                release.run();
                            }
                        });
                        httpsCalls.put(run.attempt(), new HttpsCall(handle, task));
                        Thread.ofVirtual().name("bestie-managed-https").start(task);
                        yield "managed-https-running";
                    }
                    default -> throw failure("unsupported-capability", "Unexpected managed HTTPS operation");
                };
        return reply(true, code, run, false);
    }

    private record HttpsCall(ManagedHttpsInvocation handle, FutureTask<NamedHttpsReads.Outcome> result) {}

    private void closeHttps(final String attempt) {
        if (attempt == null) {
            return;
        }
        final var call = httpsCalls.get(attempt);
        if (call != null) {
            call.handle().close();
            if (call.result().isDone()) {
                httpsCalls.remove(attempt, call);
            }
        }
    }

    private boolean httpsDrained(final Run run) {
        return run.attempt() == null
                || (!httpsCalls.containsKey(run.attempt())
                        && (!ManagedHttpsPolicy.selected(run.spec().task())
                                || !httpsEvidence.hasUnresolvedDrainage(run.id(), run.attempt(), run.generation())));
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
            if (pending.execution().isAlive()) {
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
                    final var launchId = customReceiptId("custom-launch-intent", consumed);
                    final var launch = accepted.entries().stream()
                            .filter(entry -> launchId.equals(entry.transactionId()))
                            .findFirst()
                            .orElse(null);
                    require(
                            launch != null
                                    && customLaunched(launch, accepted.exclusions(), pending.binding(), consumed),
                            "reconciliation-required",
                            "Custom launch intent unavailable");
                    journal.commit(
                            customReceiptId("custom-effect-acceptance", consumed),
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
                    mapper.toBytes(customConsumedReceipt(2, binding, consumed)));
            final var phase = new AtomicReference<>(BestieCustomTools.InvocationPhase.BEFORE_START);
            final var observed = new AtomicReference<WorkerCustomToolProtocol.Result>();
            final var task = new FutureTask<>(() -> {
                final var outcome = customTools.invoke(
                        run.spec(),
                        invocation,
                        () -> checkGitAuthority(run),
                        () -> recordCustomLaunch(run, binding, consumed),
                        phase::set);
                observed.set(outcome);
                return outcome;
            });
            // Polls observe this one task, never resubmit it. Logging does not require polling.
            final var execution = Thread.ofVirtual().name("bestie-custom").unstarted(() -> {
                task.run();
                final var outcome = observed.get();
                if (outcome == null || task.isCancelled()) {
                    logCustomFailure(run, invocation, consumed, phase.get(), customResult(task));
                } else if (!outcome.success()) {
                    logCustomFailure(run, invocation, consumed, phase.get(), outcome);
                }
            });
            customInvocations.put(
                    run.attempt(),
                    new CustomInvocation(invocation.name(), invocation.revision(), consumed, binding, task, execution));
            execution.start();
            result = customRunning(invocation);
        }
        return new WorkerProtocol.Reply(
                1, true, "custom-result", load().revision(), run.leaseUntil(), null, Map.of(), null, null, result);
    }

    private void logCustomFailure(
            final Run run,
            final WorkerCustomToolProtocol.Invocation invocation,
            final String consumed,
            final BestieCustomTools.InvocationPhase phase,
            final WorkerCustomToolProtocol.Result outcome) {
        final var identity = pinnedCustomToolLogIdentity(run, invocation);
        LOGGER.warning(() -> (identity.isEmpty() ? "CUSTOM_TOOL_DISPATCH_REJECTED" : "CUSTOM_TOOL_FAILED")
                + " run=" + run.id() + " generation=" + run.generation() + " invocation=" + consumed + identity
                + " phase=" + phase.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-')
                + " code=" + (outcome.code() == null ? "BUSINESS_FAILURE" : outcome.code())
                + (outcome.exitCode() == null ? "" : " exit=" + outcome.exitCode())
                + "; no acceptance receipt for this result; effects remain unconfirmed");
    }

    private String pinnedCustomToolLogIdentity(final Run run, final WorkerCustomToolProtocol.Invocation invocation) {
        try {
            return BestieCustomTools.selection(run.spec(), mapper).descriptors().stream()
                    .filter(item -> item.name().equals(invocation.name())
                            && item.revision().equals(invocation.revision())
                            && item.name().matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")
                            && item.revision().matches("[a-f0-9]{64}"))
                    .findFirst()
                    .map(item -> " tool=" + item.name() + " toolRevision=" + item.revision())
                    .orElse("");
        } catch (final RuntimeException unavailable) {
            // A malformed pin is not a verified tool identity. Never log the exception or the pin.
            return "";
        }
    }

    private void recordCustomLaunch(final Run run, final String binding, final String consumed) {
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            final var snapshot = journal.snapshot();
            checkGitAuthority(run);
            require(!Thread.currentThread().isInterrupted(), "revoked", "Custom invocation cancelled");
            final var id = customReceiptId("custom-launch-intent", consumed);
            require(
                    snapshot.entries().stream()
                            .anyMatch(entry -> consumed.equals(entry.transactionId())
                                    && customReceiptMatches(
                                            entry,
                                            snapshot.exclusions(),
                                            "custom-invocation",
                                            binding,
                                            customConsumedReceipt(2, binding, consumed))),
                    "revoked",
                    "Custom consumption unavailable");
            require(
                    snapshot.entries().stream().noneMatch(entry -> id.equals(entry.transactionId())),
                    "revoked",
                    "Custom launch already recorded");
            journal.commit(
                    id,
                    snapshot.revision(),
                    "custom-launch-intent",
                    binding,
                    mapper.toBytes(customLaunchReceipt(binding, consumed)));
        }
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
            FutureTask<WorkerCustomToolProtocol.Result> task,
            Thread execution) {}

    private String customReceiptId(final String kind, final String consumed) {
        return hash(kind + "|" + consumed);
    }

    private Map<String, Object> customConsumedReceipt(final int version, final String binding, final String consumed) {
        return Map.of("version", version, "binding", binding, "invocation", consumed, "consumed", true);
    }

    private Map<String, Object> customLaunchReceipt(final String binding, final String consumed) {
        return Map.of("version", 1, "binding", binding, "invocation", consumed, "launchIntent", true);
    }

    private Map<String, Object> customAcceptedReceipt(final String binding, final String consumed) {
        return Map.of("version", 1, "binding", binding, "invocation", consumed, "success", true, "accepted", true);
    }

    /** Re-derive every debt from immutable journal frames, never worker assertions or a latest result. */
    private boolean customEffectsResolved(final Run run) {
        return customEffectsResolved(run, CustomEffectCheck.ACCEPTANCE);
    }

    private enum CustomEffectCheck {
        ACCEPTANCE,
        RECOVERY_RESOLVED,
        NO_AMBIGUOUS_MUTATION,
        ACKNOWLEDGMENT
    }

    private boolean customEffectsResolved(final Run run, final CustomEffectCheck check) {
        if (run.attempt() == null) {
            return true;
        }
        try {
            final var binding = customEffectBinding(run);
            final var snapshot = journal.snapshot();
            final var receipts = new LinkedHashMap<String, BestieJournal.Entry>();
            final var launches = new HashSet<String>();
            for (final var entry : snapshot.entries()) {
                receipts.put(entry.transactionId(), entry);
                if ("custom-launch-intent".equals(entry.kind()) && binding.equals(entry.entityId())) {
                    launches.add(entry.transactionId());
                }
            }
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
                final var invocation = consumed.transactionId();
                final var tracked = customReceiptMatches(
                        consumed,
                        snapshot.exclusions(),
                        "custom-invocation",
                        binding,
                        customConsumedReceipt(2, binding, invocation));
                if (!tracked
                        && !customReceiptMatches(
                                consumed,
                                snapshot.exclusions(),
                                "custom-invocation",
                                binding,
                                customConsumedReceipt(1, binding, invocation))) {
                    return false;
                }
                final var launchId = customReceiptId("custom-launch-intent", invocation);
                final var launch = receipts.get(launchId);
                final var acceptance = receipts.get(customReceiptId("custom-effect-acceptance", invocation));
                if (tracked && launch == null && acceptance == null && check != CustomEffectCheck.ACCEPTANCE) {
                    // Version 2 cannot dispatch without launch intent. Absence is not proof for v1.
                    continue;
                }
                if (tracked) {
                    if (launch == null
                            || launch.sequence() <= consumed.sequence()
                            || !customLaunched(launch, snapshot.exclusions(), binding, invocation)) {
                        return false;
                    }
                    launches.remove(launchId);
                    if (check == CustomEffectCheck.NO_AMBIGUOUS_MUTATION
                            && acceptance == null
                            && BestieCustomTools.pinnedHttpsRead(run.spec(), mapper)) {
                        continue;
                    }
                }
                if (acceptance == null && check == CustomEffectCheck.ACKNOWLEDGMENT) {
                    // Valid v1 consumption without acceptance is unknown even without launch intent.
                    continue;
                }
                if (acceptance == null
                        || acceptance.sequence()
                                <= (tracked && launch != null ? launch.sequence() : consumed.sequence())
                        || !customReceiptMatches(
                                acceptance,
                                snapshot.exclusions(),
                                "custom-effect-acceptance",
                                binding,
                                customAcceptedReceipt(binding, invocation))) {
                    return false;
                }
            }
            return launches.isEmpty(); // Unexpected launch history cannot prove abandonment or acceptance.
        } catch (final RuntimeException unavailable) {
            return false;
        }
    }

    private boolean customLaunched(
            final BestieJournal.Entry entry,
            final Set<String> exclusions,
            final String binding,
            final String consumed) {
        return customReceiptMatches(
                entry, exclusions, "custom-launch-intent", binding, customLaunchReceipt(binding, consumed));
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
                    ReportRevocation.require(registration != null, ReportRevocation.Reason.REGISTRATION_UNAVAILABLE);
                    ReportRevocation.require(
                            !reportCleanupComplete(run), ReportRevocation.Reason.ATTEMPT_ALREADY_CLEANED);
                    attempt = new ReportAttempt(
                            run,
                            Objects.requireNonNull(reportFactory.admit(
                                    run,
                                    registration,
                                    envelope -> authenticateReport(run, envelope),
                                    () -> reportRevision(run))));
                    // Admission only constructs the adapter. Record intent before it can stage bytes.
                    recordReportStaging(run, "report-staging-intent");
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
        if (result.status() != WorkerReportProtocol.Status.COMMITTED) {
            logReportFailure(
                    " run=" + run.id(), run.generation(), ReportPhase.PUBLICATION, result, result.revocationReason());
        } else if (!result.projectionReady()) {
            LOGGER.warning(() -> "REPORT_PROJECTION_UNAVAILABLE run=" + run.id() + " generation="
                    + run.generation() + " status=COMMITTED code=projection-pending; "
                    + "check report projection recovery; do not rerun the task");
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

    private static void logReportFailure(
            final String correlation,
            final long generation,
            final ReportPhase phase,
            final WorkerReportProtocol.Reply diagnostic,
            final ReportRevocation.Reason reason) {
        final var guidance =
                switch (diagnostic.status()) {
                    case UNAVAILABLE -> "Check report capability and current run authority.";
                    case REJECTED -> "Check report content and publication limits against the rejection code.";
                    case CONFLICT -> "Check current report state before retrying publication.";
                    default -> "Check report service health and publication state before retrying.";
                };
        LOGGER.warning(() -> "REPORT_PUBLICATION_FAILED" + correlation
                + " generation=" + generation + " status=" + diagnostic.status().name()
                + " code=" + diagnostic.failureCode() + " phase=" + phase
                + ("revoked".equals(diagnostic.failureCode())
                        ? " reason=" + Objects.requireNonNullElse(reason, ReportRevocation.Reason.UNSPECIFIED)
                        : "")
                + "; " + guidance);
    }

    private enum ReportPhase {
        DISPATCH,
        PUBLICATION
    }

    private void authenticateReport(final Run run, final WorkerProtocol.Request request) {
        ReportRevocation.require(
                lock.isHeldByCurrentThread() && reportRequest == request, ReportRevocation.Reason.DISPATCH_MISMATCH);
        ReportRevocation.require(
                reportRun != null
                        && Objects.equals(run.attempt(), reportRun.attempt())
                        && run.generation() == reportRun.generation()
                        && reportRun.equals(required(load().state(), run.id())),
                ReportRevocation.Reason.RUN_CHANGED);
        ReportRevocation.require(
                run.pid() == request.pid() && Objects.equals(run.processStart(), request.processStart()),
                ReportRevocation.Reason.PROCESS_MISMATCH);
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

    private void retireSettledAttempt(final Run run, final Run next) {
        closeReportsBestEffort(run.attempt());
        if (git != null) {
            try {
                if (next.status().terminal()) {
                    git.closeRun(run.id());
                } else {
                    closeGit(run.attempt());
                }
            } catch (final RuntimeException unavailable) {
                LOGGER.warning(() -> "GIT_RETIREMENT_RETRY run=" + run.id() + " code=" + code(unavailable));
            }
        }
    }

    private void closeReportsBestEffort(final String attempt) {
        try {
            closeReports(attempt);
        } catch (final RuntimeException unavailable) {
            LOGGER.warning(() -> "REPORT_CLEANUP_PENDING code=" + code(unavailable));
        }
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
        closeHttps(attempt);
        registrations.remove(attempt);
        customReservations.remove(attempt);
        final var custom = customInvocations.get(attempt);
        if (custom != null) {
            custom.task().cancel(true);
            if (!custom.execution().isAlive()) {
                customInvocations.remove(attempt);
            }
        }
        closeReportStaging(journal, reportAttempts.get(attempt));
    }

    private void closeReportStaging(final BestieJournal journal, final ReportAttempt reports) {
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
                require(reportCleanupComplete(journal, run), "revoked", "Report cleanup receipt unavailable");
                reportAttempts.remove(run.attempt(), reports);
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw failure("stale-revision", "Report cleanup publication contended");
    }

    /** Retry only exact, retained report owners after the terminal transition has settled. */
    public boolean cleanupSettledReportStaging(final String runId, final long generation, final String specification) {
        return cleanupSettledReportStaging(runId, generation, specification, null);
    }

    public boolean cleanupSettledReportStaging(
            final String runId, final long generation, final String specification, final BooleanSupplier pending) {
        final var journal = pending == null ? this.journal : this.journal.forMaintenance(pending);
        final var serviceGate =
                pending == null ? this.serviceGate : new ServiceAdmissionGate(this.serviceGate.home(), journal, mapper);
        final var records = pending == null ? this.records : new CoordinatorRecords(journal, mapper);
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            final var loaded = records.read();
            final var run = loaded.state().runs().get(runId);
            final var terminal = loaded.terminals().get(runId);
            return run != null
                    && terminal != null
                    && terminal.generation() == generation
                    && run.generation() == generation
                    && run.status().terminal()
                    && !run.claimsHeld()
                    && specification.equals(BestieConfigurationFingerprint.digest(mapper, run.spec()))
                    && settledReportStaging(journal, run, loaded.revision(), true);
        } finally {
            lock.unlock();
        }
    }

    private boolean settledReportStaging(
            final BestieJournal journal, final Run run, final long revision, final boolean cleanup) {
        if (run.generation() == 0 && run.invocation() == 0 && run.attempt() == null) {
            return true;
        }
        if (run.spec().task() == null) {
            return false;
        }
        if (!reportsEnabled(run)) {
            return true;
        }
        final var snapshot = journal.snapshot();
        require(snapshot.revision() == revision, "stale-revision", "Report staging authority changed");
        final var attempts = reportStagingAttempts(journal, run, snapshot);
        if (attempts.isEmpty()) {
            return false;
        }
        for (final var attempt : attempts.values()) {
            final var binding = reportCleanupBinding(attempt);
            final var tracked = reportStagingRecord(journal, snapshot, "report-staging-tracked", binding, false);
            final var intent = reportStagingRecord(journal, snapshot, "report-staging-intent", binding, false);
            var deleted = reportStagingRecord(journal, snapshot, "report-staging-cleanup", binding, true);
            final var owned = reportAttempts.get(attempt.attempt());
            if (intent == null) {
                // Only tracked attempts can establish that no staging authority was issued.
                if (tracked == null || deleted != null || owned != null) {
                    return false;
                }
                continue;
            }
            if ((tracked != null && intent.sequence() <= tracked.sequence())
                    || (deleted != null && deleted.sequence() <= intent.sequence())) {
                return false;
            }
            if (owned != null) {
                if (!cleanup || !binding.equals(reportCleanupBinding(owned.run()))) {
                    return false;
                }
                closeReportStaging(journal, owned);
                deleted = reportStagingRecord(journal, journal.snapshot(), "report-staging-cleanup", binding, true);
            }
            if (deleted == null || deleted.sequence() <= intent.sequence()) {
                return false;
            }
        }
        return true;
    }

    // The hot run contains only its last invocation. An earlier unreceipted intent must not be
    // forgotten after a continuation or restart. Do not guess missing historical attempt owners.
    private Map<Long, Run> reportStagingAttempts(
            final BestieJournal journal, final Run run, final BestieJournal.Snapshot snapshot) {
        if (run.attempt() == null || run.generation() < 1 || run.invocation() != run.generation()) {
            return Map.of();
        }
        final var attempts = new LinkedHashMap<Long, Run>();
        attempts.put(run.generation(), run);
        if (run.invocation() == 1) {
            return attempts;
        }
        final var specification = BestieConfigurationFingerprint.digest(mapper, run.spec());
        for (final var entry : snapshot.entries().reversed().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals("coordinator"))
                .limit(10_000)
                .toList()) {
            if (attempts.size() == run.invocation()) {
                return attempts;
            }
            final var digest = entry.digests().getFirst();
            if (snapshot.exclusions().contains(digest)) {
                continue;
            }
            final var historical = mapper.fromBytes(CoordinatorRecords.SeparatedCommit.class, journal.readBlob(digest))
                    .runs()
                    .get(run.id());
            if (historical != null && historical.attempt() != null) {
                if (historical.generation() < 1
                        || historical.generation() > run.generation()
                        || historical.invocation() != historical.generation()
                        || !specification.equals(BestieConfigurationFingerprint.digest(mapper, historical.spec()))) {
                    return Map.of();
                }
                final var previous = attempts.putIfAbsent(historical.generation(), historical);
                if (previous != null && !previous.attempt().equals(historical.attempt())) {
                    return Map.of();
                }
            }
        }
        return attempts.size() == run.invocation() ? attempts : Map.of();
    }

    private void recordReportStaging(final Run run, final String kind) {
        final var binding = reportCleanupBinding(run);
        journal.commit(
                hash(kind + ":" + binding),
                journal.snapshot().revision(),
                kind,
                binding,
                mapper.toBytes(Map.of("version", 1, "binding", binding)));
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
        return reportCleanupComplete(journal, run);
    }

    private boolean reportCleanupComplete(final BestieJournal journal, final Run run) {
        final var binding = reportCleanupBinding(run);
        return reportStagingRecord(journal, journal.snapshot(), "report-staging-cleanup", binding, true) != null;
    }

    private BestieJournal.Entry reportStagingRecord(
            final BestieJournal journal,
            final BestieJournal.Snapshot snapshot,
            final String kind,
            final String binding,
            final boolean deleted) {
        final var transaction = hash(kind + ":" + binding);
        final var entries = snapshot.entries().stream()
                .filter(e -> e.transactionId().equals(transaction)
                        || (e.kind().equals(kind) && e.entityId().equals(binding)))
                .limit(2)
                .toList();
        if (entries.isEmpty()) {
            return null;
        }
        final var entry = entries.getFirst();
        final var expected = deleted
                ? Map.of("version", 1, "binding", binding, "deleted", true)
                : Map.of("version", 1, "binding", binding);
        require(
                entries.size() == 1
                        && entry.transactionId().equals(transaction)
                        && entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(kind)
                        && entry.entityId().equals(binding)
                        && entry.digests().size() == 1
                        && !snapshot.exclusions().contains(entry.digests().getFirst())
                        && mapper.fromBytes(
                                        Object.class,
                                        journal.readBlob(entry.digests().getFirst()))
                                .equals(mapper.fromBytes(Object.class, mapper.toBytes(expected))),
                "reconciliation-required",
                "Report staging evidence unavailable");
        return entry;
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

        /** Offline only: verify the entire legacy staging location, not a guessed attempt directory. */
        default boolean legacyStagingEmpty(final Path home, final boolean apply) {
            return false;
        }
    }

    private void acceptCompletion(final Run run, final WorkerProtocol.Completion completion) {
        require(
                completion != null && completion.terminationQualified(),
                "reconciliation-required",
                "Runtime closure is unqualified");
        final var blockers = new ArrayList<String>();
        final var unknownEffects = new ArrayList<String>();
        checkCustomRecoveryEffects(run, requiresMutationReconciliation(run), false, blockers, unknownEffects);
        require(
                !completion.effectsResolved() || customEffectsResolved(run),
                "reconciliation-required",
                "Completion contradicts custom invocation receipts");
        require(blockers.isEmpty(), "reconciliation-required", "Effect history requires reconciliation");
        final var effectsUnknown = !completion.effectsResolved() || !unknownEffects.isEmpty();
        require(httpsDrained(run), "reconciliation-required", "Managed HTTPS drainage unconfirmed");
        require(completion.checkpoints().size() <= 1, "invalid-definition", "Checkpoint capacity exceeded");
        final var blobs = new LinkedHashMap<String, TaskOutcomeValidator.Blob>();
        completion.checkpoints().forEach((id, content) -> {
            TaskValidationService.identifier(id, "checkpoint reference");
            final var size = content.getBytes(StandardCharsets.UTF_8).length;
            // Unreferenced content is still persisted and replayed to a later invocation.
            require(size > 0 && size <= 65536, "invalid-definition", "Checkpoint size exceeded");
            blobs.put(id, new TaskOutcomeValidator.Blob(run.id(), "checkpoint", size, 0, 0));
        });
        final var budget = ledger.state(run.id());
        final TaskOutcomeValidator.ValidatedOutcome validated;
        try {
            final var bytes = mapper.toBytes(completion.outcome()).length;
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
                                    continuationBudgetDenial(budget),
                                    bytes,
                                    run.spec().task().limits().maxResultBytes(),
                                    blobs));
        } catch (final TaskValidationService.ValidationException invalid) {
            if (invalid instanceof TaskOutcomeValidator.BudgetDenied denied) {
                recordContinuationDenial(run, denied.denial());
            }
            if (!effectsUnknown && invalid instanceof TaskOutcomeValidator.BudgetDenied denied) {
                change(
                        run,
                        result(
                                run,
                                RunStatus.FINISHING,
                                true,
                                null,
                                completion.outcome(),
                                completion.checkpoints(),
                                denied.denial().code()));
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
                    null,
                    completion.outcome() != null && completion.outcome().failure() != null
                            ? completion.outcome().failure()
                            : classifyOutcomeRejection(invalid.field()));
            change(
                    run,
                    result(
                            run,
                            RunStatus.FINISHING,
                            true,
                            null,
                            failed,
                            Map.of(),
                            effectsUnknown ? "effects-unconfirmed" : invalid.code()));
            return;
        }
        if (validated.outcome().status() == TaskOutcome.Status.COMPLETED
                && run.spec().task().reports() != null
                && Boolean.TRUE.equals(run.spec().task().reports().required())
                && (reportFactory == null || !reportFactory.published(run))) {
            LOGGER.warning(() -> "REQUIRED_REPORT_UNAVAILABLE run=" + run.id() + " generation=" + run.generation()
                    + " code=required-report-unavailable; no durable report was found for this invocation; "
                    + "check report publication diagnostics before starting a new run");
            final var failed = new TaskOutcome(
                    TaskOutcome.Status.FAILED,
                    "Required report was not published",
                    List.of(),
                    List.of(),
                    null,
                    "required-report-unavailable",
                    null,
                    TaskFailure.REQUIRED_REPORT_UNAVAILABLE);
            change(
                    run,
                    result(
                            run,
                            RunStatus.FINISHING,
                            true,
                            null,
                            failed,
                            Map.of(),
                            effectsUnknown ? "effects-unconfirmed" : "required-report-unavailable"));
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
                        effectsUnknown
                                ? "effects-unconfirmed"
                                : validated.outcome().status() == TaskOutcome.Status.FAILED
                                                && io.yupiik.ia.agent.bestie.runtime.BestieTaskCompletion
                                                        .INVALID_COMPLETION
                                                        .equals(validated
                                                        .outcome()
                                                        .reason())
                                        ? io.yupiik.ia.agent.bestie.runtime.BestieTaskCompletion.INVALID_COMPLETION
                                        : null));
    }

    private static TaskFailure classifyOutcomeRejection(final String field) {
        return switch (field) {
            case "outcome bytes" -> TaskFailure.OUTCOME_BYTES;
            case "outcome.summary" -> TaskFailure.OUTCOME_SUMMARY;
            case "outcome.reason", "blocked.reason", "waiting.reason" -> TaskFailure.OUTCOME_REASON;
            case "outcome.artifacts", "outcome.artifacts duplicate" -> TaskFailure.ARTIFACTS;
            case "outcome.evidence", "evidence.qualification" -> TaskFailure.EVIDENCE;
            case "checkpoint bounds" -> TaskFailure.CHECKPOINT_SIZE;
            case "waiting.checkpoint" -> TaskFailure.CHECKPOINT_REQUIRED;
            case "blob reference", "blob ownership/kind" -> TaskFailure.OUTCOME_REFERENCE;
            case "nextEvaluation only for waiting", "nextEvaluation UTC", "nextEvaluation", "nextEvaluation future" ->
                TaskFailure.OUTCOME_NEXT_EVALUATION;
            case "continuation root only", "continuation disabled" -> TaskFailure.OUTCOME_CONTINUATION;
            default -> TaskFailure.OUTCOME_REJECTED;
        };
    }

    private boolean occupiesWorkerSlot(final Run run) {
        if (!run.status().active() && run.status() != RunStatus.RECONCILIATION_REQUIRED) {
            return false;
        }
        // Capacity is separate from effects, accounting, and conflict claims. Unknown or
        // merely dead workers still occupy their slot until resource closure is proved.
        return drainedWorkerEvidence(run) == null
                && (run.attempt() == null
                        || run.boot() == null
                        || !serviceGate.workerNeverStarted(run.id(), run.boot(), run.attempt(), run.generation())
                        || !localAttemptResourcesDrained(run));
    }

    private boolean attemptResourcesClosed(final Run run) {
        if (run.attempt() == null) {
            return false;
        }
        return drainedWorkerEvidence(run) != null
                || (run.boot() != null
                        && serviceGate.workerNeverStarted(run.id(), run.boot(), run.attempt(), run.generation())
                        && localAttemptResourcesDrained(run));
    }

    private boolean localAttemptResourcesDrained(final Run run) {
        return resourceDrainBlockers(run).isEmpty();
    }

    private List<String> resourceDrainBlockers(final Run run) {
        final var blockers = new ArrayList<String>();
        final var process = processes.get(run.attempt());
        final var custom = customInvocations.get(run.attempt());
        if ((process != null && process.isAlive())
                || (custom != null && custom.execution().isAlive())) {
            blockers.add("resources-not-drained");
        }
        if (!httpsDrained(run)) {
            blockers.add("https-drain-unverified");
        }
        if (git != null && !git.attemptResourcesDrained(run)) {
            blockers.add("git-drain-unverified");
        }
        return blockers;
    }

    /** Local observation only. Unknown effects prevent replay, but only a recorded possible mutation
     * invokes the strict policy. Neither the worker flag nor run configuration proves a mutation. */
    private void checkRecoveryEffects(
            final Run run,
            final boolean workerUnknown,
            final boolean acknowledging,
            final List<String> blockers,
            final List<String> unknownEffects) {
        final var strict = requiresMutationReconciliation(run);
        if (workerUnknown) {
            unknownEffects.add("worker-effects-unknown");
        }
        checkCustomRecoveryEffects(run, strict, acknowledging, blockers, unknownEffects);
        final var account = new BestieGitPublicationLedger(journal, mapper, clock).inspect(run.id());
        final var ambiguousPublication = account != null
                && account.publications().values().stream()
                        .anyMatch(p -> p.state() == BestieGitPublicationLedger.State.UNCERTAIN);
        if (ambiguousPublication || (git != null && !git.attemptEffectsRecordedAsResolved(run))) {
            unknownEffects.add("git-effects-unknown");
        }
        if (strict && ambiguousPublication && !acknowledging) {
            blockers.add("git-effects-acknowledgment-required");
        }
    }

    private static boolean requiresMutationReconciliation(final Run run) {
        final var policy = run.spec().task().recovery();
        return policy == null || policy.onUnconfirmedEffects() != TaskDefinition.UnconfirmedEffects.ALLOW_NEXT_RUN;
    }

    private void checkCustomRecoveryEffects(
            final Run run,
            final boolean strict,
            final boolean acknowledging,
            final List<String> blockers,
            final List<String> unknownEffects) {
        if (!customEffectsResolved(run, CustomEffectCheck.RECOVERY_RESOLVED)) {
            if (!customEffectsResolved(run, CustomEffectCheck.ACKNOWLEDGMENT)) {
                blockers.add("custom-effect-history-unverified");
            } else {
                unknownEffects.add("custom-effects-unknown");
                if (strict && !acknowledging && !customEffectsResolved(run, CustomEffectCheck.NO_AMBIGUOUS_MUTATION)) {
                    blockers.add("custom-effects-acknowledgment-required");
                }
            }
        }
    }

    private WorkerEvidence recoveryEvidence(final Run run, final long generation) {
        final var evidence = serviceGate.workerEvidence(run.id(), run.boot(), run.attempt(), generation);
        if (evidence.status() != WorkerEvidenceStatus.TERMINATION_UNVERIFIED) {
            return evidence;
        }
        final var drain = serviceGate.workerLocalDrain(run.id(), run.boot(), run.attempt(), generation);
        // A recovered resource receipt proves termination, not a successful exit.
        return drain.resourcesDrained()
                ? new WorkerEvidence(
                        WorkerEvidenceStatus.VERIFIED,
                        null,
                        drain.effectsResolved(),
                        "service-worker-local-drain:" + run.attempt())
                : evidence;
    }

    private WorkerEvidence drainedWorkerEvidence(final Run run) {
        if (run.attempt() == null || run.boot() == null || !localAttemptResourcesDrained(run)) {
            return null;
        }
        final var evidence = recoveryEvidence(run, run.generation());
        return evidence.status() == WorkerEvidenceStatus.VERIFIED ? evidence : null;
    }

    /** Returns the validated observation only when all runs were already terminal. */
    private CoordinatorRecords.Loaded reconcile(final RecoveryOrigin origin) {
        workers.reconcileClosures();
        final var observed = load();
        final var automaticRecovery = origin == RecoveryOrigin.TICK;
        if (automaticRecovery) {
            final var runs = observed.state().runs();
            recoveryWarnings.entrySet().removeIf(entry -> {
                final var run = runs.get(entry.getKey());
                return run == null
                        || (!run.status().active() && run.status() != RunStatus.RECONCILIATION_REQUIRED)
                        || run.generation() != entry.getValue().generation();
            });
        }
        boolean allTerminal = true;
        for (final var run : observed.state().runs().values()) {
            if (run.status().terminal()) {
                continue;
            }
            allTerminal = false;
            final var recheckHold = automaticRecovery && automaticallyRecheckedHold(run);
            if (recheckHold || (automaticRecovery && run.status().active())) {
                try {
                    reconcileRun(run, origin);
                } catch (final RuntimeException unavailable) {
                    // A cleanup failure can also occur before we publish the hold. Leave
                    // its durable claims and worker slot intact and let other runs reconcile.
                    logRecoveryWarning(run, RecoveryOrigin.TICK, "RECOVERY_CHECK_FAILED", code(unavailable), List.of());
                }
            } else {
                reconcileRun(run, origin);
            }
        }
        return allTerminal ? observed : null;
    }

    private boolean automaticallyRecheckedHold(final Run run) {
        return run.status() == RunStatus.RECONCILIATION_REQUIRED
                && run.claimsHeld()
                && run.outcome() == null
                && run.attempt() != null
                && run.boot() != null;
    }

    private void reconcileRun(final Run run, final RecoveryOrigin origin) {
        final var now = clock.instant();
        final var expired = expired(run, now);
        if (run.attempt() != null && httpsCalls.containsKey(run.attempt())) {
            try {
                checkGitAuthority(run);
                managedHttps.requireCurrent(run.spec());
            } catch (final RuntimeException revoked) {
                closeHttps(run.attempt());
            }
        }
        if (run.cancelRequested()
                && run.attempt() != null
                && Objects.equals(run.boot(), workers.boot())
                && (run.status().active() || run.status() == RunStatus.RECONCILIATION_REQUIRED)) {
            // A local CLI can record the fence, but only the owning launcher can stop its worker.
            workers.cancel(run.attempt());
            closeGit(run.attempt());
            closeReportsBestEffort(run.attempt());
        }
        if (run.status() == RunStatus.FINISHING) {
            reconcileFinishing(run, now, expired, origin);
            return;
        }
        if (automaticallyRecheckedHold(run)) {
            if (origin == RecoveryOrigin.TICK
                    || ((closing || origin == RecoveryOrigin.DRAIN) && Objects.equals(run.boot(), workers.boot()))) {
                recoverAutomatically(run, origin == null ? RecoveryOrigin.DRAIN : origin);
            }
            return;
        }
        if (run.status().active() && !Objects.equals(run.boot(), workers.boot())) {
            return;
        }
        // Older recovery may already have erased FINISHING. An outcome is not permission
        // to replay ambiguous accepted work (nor proof that this attempt accepted it).
        if (run.status() == RunStatus.RECONCILIATION_REQUIRED && run.outcome() != null) {
            return;
        }
        if ((run.status().active() || run.status() == RunStatus.RECONCILIATION_REQUIRED)
                && attemptResourcesClosed(run)) {
            reconcileClosedAttempt(run, now, expired, origin == null ? RecoveryOrigin.DRAIN : origin);
            return;
        }
        if (run.status() == RunStatus.RECONCILIATION_REQUIRED) {
            return;
        }
        if (run.status().active()) {
            reconcileActiveAttempt(run, now, expired);
        } else if (expired && !run.status().terminal()) {
            change(
                    run,
                    transition(
                            run,
                            RunStatus.FAILED,
                            false,
                            run.cancelRequested(),
                            null,
                            ControllerBudgetDenial.LIFETIME_EXPIRED.code()));
        }
    }

    private void reconcileFinishing(
            final Run run, final Instant now, final boolean expired, final RecoveryOrigin origin) {
        // Acceptance is already durable: use the same release decision as an owner check.
        if (drainedWorkerEvidence(run) == null
                && Objects.equals(run.boot(), workers.boot())
                && (run.cancelRequested()
                        || expired
                        || !now.isBefore(Instant.parse(run.invocationDeadline()))
                        || !now.isBefore(Instant.parse(run.leaseUntil())))) {
            workers.cancel(run.attempt());
        }
        recoverAutomatically(run, origin == null ? RecoveryOrigin.DRAIN : origin);
    }

    private static boolean expired(final Run run, final Instant now) {
        return !now.isBefore(Instant.parse(run.spec().budget().expiresAt()));
    }

    private Run settledOutcome(
            final Run run,
            final WorkerEvidence evidence,
            final boolean expired,
            final boolean acknowledged,
            final boolean effectsUnknown) {
        final var exit = evidence.exitCode();
        // Acknowledgment settles the hold, not the result: no success or continuation from unknown effects.
        final RunStatus status;
        if (acknowledged) {
            status = RunStatus.FAILED;
        } else if (run.cancelRequested()) {
            status = RunStatus.CANCELLED;
        } else if (exit == null
                || exit != 0
                || expired
                || (effectsUnknown && run.outcome().status() != TaskOutcome.Status.COMPLETED)
                || ControllerBudgetDenial.fromCode(run.reason()) != null) {
            status = RunStatus.FAILED;
        } else {
            status = switch (run.outcome().status()) {
                case COMPLETED -> RunStatus.SUCCEEDED;
                case WAITING -> RunStatus.WAITING;
                case BLOCKED -> RunStatus.BLOCKED;
                case FAILED -> RunStatus.FAILED;
            };
        }
        final var reason = acknowledged
                ? "unknown-effects-acknowledged"
                : effectsUnknown
                        ? "effects-unconfirmed"
                        : expired
                                ? ControllerBudgetDenial.LIFETIME_EXPIRED.code()
                                : exit == null
                                        ? "worker-exit-unknown"
                                        : exit != 0 ? "worker-exit-" + exit : run.reason();
        return result(
                run,
                status,
                status == RunStatus.WAITING || status == RunStatus.BLOCKED,
                acknowledged ? null : run.nextEligible(),
                run.outcome(),
                run.checkpoints(),
                reason);
    }

    private void reconcileClosedAttempt(
            final Run run, final Instant now, final boolean expired, final RecoveryOrigin origin) {
        final var evidence = drainedWorkerEvidence(run);
        final var neverStarted = evidence == null
                && serviceGate.workerNeverStarted(run.id(), run.boot(), run.attempt(), run.generation());
        final var blockers = new ArrayList<String>();
        final var unknownEffects = new ArrayList<String>();
        checkRecoveryEffects(
                run,
                !neverStarted && (evidence == null || !evidence.effectsResolved()),
                false,
                blockers,
                unknownEffects);
        if (!unknownEffects.isEmpty() || !blockers.isEmpty() || "effects-unconfirmed".equals(run.reason())) {
            change(
                    run,
                    transition(
                            run,
                            RunStatus.RECONCILIATION_REQUIRED,
                            true,
                            run.cancelRequested(),
                            null,
                            "effects-unconfirmed"));
            recoverAutomatically(run, origin);
            return;
        } else if (run.cancelRequested()) {
            change(run, transition(run, RunStatus.CANCELLED, false, true, null, "cancelled"));
        } else if (!closing
                && (run.status().active() || neverStarted)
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
                            run,
                            RunStatus.FAILED,
                            false,
                            false,
                            null,
                            expired ? ControllerBudgetDenial.LIFETIME_EXPIRED.code() : "worker-failed"));
        }
        processes.remove(run.attempt());
    }

    private void reconcileActiveAttempt(final Run run, final Instant now, final boolean expired) {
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
    }

    private static boolean safeReadOnly(final Run run) {
        final var restrictions = run.spec().task().restrictions();
        final var tools = restrictions == null ? null : restrictions.tools();
        return tools != null
                && tools.stream().allMatch(Set.of("read", "glob", "grep")::contains)
                && (run.spec().task().reports() == null
                        || !Boolean.TRUE.equals(run.spec().task().reports().enabled()));
    }

    private static boolean reportsEnabled(final Run run) {
        final var reports = run.spec().task().reports();
        return reports != null && Boolean.TRUE.equals(reports.enabled());
    }

    private Catalog scheduleCatalog(final Consumer<Instant> wakeAt) {
        try {
            return catalog.get();
        } catch (final RuntimeException unavailable) {
            // An invalid edit pauses new scheduled admissions, not reconciliation of admitted runs.
            // Configuration exceptions may contain private paths or values.
            LOGGER.warning("SCHEDULE_CATALOG_UNAVAILABLE: scheduled admissions deferred; "
                    + "check the current Bestie configuration; reconciliation of admitted runs continues");
            retryScheduleAt(wakeAt, clock.instant());
            return null;
        }
    }

    private static void retryScheduleAt(final Consumer<Instant> wakeAt, final Instant now) {
        if (wakeAt != null) {
            wakeAt.accept(now.plusSeconds(60));
        }
    }

    private void evaluateSchedules(final Catalog definitions, final Consumer<Instant> wakeAt) {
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
            final var now = clock.instant();
            final ScheduleCalculator.Evaluation evaluated;
            try {
                evaluated = schedules.evaluate(
                        id,
                        automation.revision(),
                        automation.definition().trigger(),
                        Instant.parse(activation),
                        sameRevision && previous.evaluatedThrough() != null
                                ? Instant.parse(previous.evaluatedThrough())
                                : null,
                        now,
                        null);
            } catch (final TaskValidationService.ValidationException invalid) {
                LOGGER.warning(() -> "SCHEDULE_EVALUATION_UNAVAILABLE automation=" + hash(id) + " revision="
                        + hash(Objects.toString(automation.revision(), ""))
                        + " code=invalid-definition; check the automation trigger and definition");
                retryScheduleAt(wakeAt, now);
                continue;
            }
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
            // With no new occurrence, the old watermark still describes the same consumed
            // occurrences. Keep activation and real transitions durable, including expiration.
            final var samePending = sameRevision && Objects.equals(previous.pendingOccurrence(), pending);
            final var pendingReason = pending != null && samePending ? previous.pendingReason() : null;
            final var watermark = (wakeAt != null || pendingReason != null)
                            && sameRevision
                            && previous.evaluatedThrough() != null
                            && evaluated.due() == null
                            && evaluated.expired() == null
                            && samePending
                    ? previous.evaluatedThrough()
                    : evaluated.evaluatedThrough();
            final var next = new Schedule(
                    id,
                    automation.revision(),
                    activation,
                    watermark,
                    pending,
                    pendingInstant,
                    expired,
                    evaluated.coalesced() || (pendingReason != null && previous.coalesced()),
                    pendingReason);
            try {
                if (!next.equals(previous)) {
                    update(state -> new State(state.runs(), replace(state.schedules(), id, next), state.receipts()));
                }
                if (pending != null && !admitScheduledOccurrence(definitions, automation, next)) {
                    retryScheduleAt(wakeAt, now);
                }
            } catch (final BestieJournal.JournalException full) {
                if (!"capacity-exhausted".equals(full.code())) {
                    throw full;
                }
                // Retry from the last durable watermark if publishing pending ran out of space.
                retryScheduleAt(wakeAt, now);
                continue;
            }
            if (wakeAt != null) {
                schedules
                        .preview(
                                id,
                                automation.revision(),
                                automation.definition().trigger(),
                                Instant.parse(activation),
                                Instant.parse(evaluated.evaluatedThrough()),
                                1)
                        .forEach(occurrence -> wakeAt.accept(Instant.parse(occurrence.instant())));
            }
        }
    }

    private boolean admitScheduledOccurrence(
            final Catalog definitions, final Automation automation, final Schedule next) {
        final var id = next.id();
        final var key = hash("schedule|" + id + "|" + next.revision() + "|" + next.pendingOccurrence());
        if (load().state().receipts().containsKey(key) || terminalReceipt(key, key) != null) {
            clearPending(id, next);
            return true;
        }
        final RunSpec spec;
        try {
            spec = automationSpec(definitions, id, automation);
        } catch (final AdmissionRejection rejected) {
            return holdScheduledOccurrence(next, rejected.reason());
        } catch (final TaskValidationService.ValidationException invalid) {
            return holdScheduledOccurrence(next, AdmissionRejection.Reason.INVALID_TASK);
        } catch (final BestieJournal.JournalException rejected) {
            if (!"invalid-definition".equals(rejected.code()) && !"unsupported-capability".equals(rejected.code())) {
                throw rejected;
            }
            return holdScheduledOccurrence(next, AdmissionRejection.Reason.INVALID_TASK);
        }
        update(state -> {
            final var admitted = admit(state, key, key, queued(key, spec, "scheduled", next.pendingOccurrence()));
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
        return true;
    }

    private boolean holdScheduledOccurrence(final Schedule next, final AdmissionRejection.Reason reason) {
        // Keep the occurrence visible and eligible for normal catch-up if admission is restored.
        if (reason != next.pendingReason()) {
            final var blocked = new Schedule(
                    next.id(),
                    next.revision(),
                    next.activatedAt(),
                    next.evaluatedThrough(),
                    next.pendingOccurrence(),
                    next.pendingInstant(),
                    next.expiredOccurrence(),
                    next.coalesced(),
                    reason);
            update(state -> new State(state.runs(), replace(state.schedules(), next.id(), blocked), state.receipts()));
            LOGGER.warning(() -> "SCHEDULE_ADMISSION_DEFERRED automation=" + hash(next.id()) + " revision="
                    + hash(next.revision()) + " occurrence=" + hash(next.pendingOccurrence())
                    + " code=" + reason.code() + "; " + reason.detail());
        }
        return false;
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
                            action.delivery(),
                            null,
                            action.compactionModelRef()));
        }
        final var privateProject = definitions.privateProject(taskId, task.definition());
        if (!privateProject
                && task.definition().workspace() != null
                && Boolean.TRUE.equals(task.definition().independentRuns())) {
            throw new AdmissionRejection(AdmissionRejection.Reason.PRIVATE_PROJECT_REQUIRED);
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
                                                task.definition().withDefaultLimits(),
                                                action.inputs() == null ? Map.of() : action.inputs())
                                        .bindings()
                                        .withPrivateProjectTask(privateProject ? taskId : null),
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
                pinned.text(),
                pinned.independentRuns());
    }

    private RunSpec pin(
            final Catalog definitions,
            final String taskId,
            final Task task,
            final Map<String, TaskDefinition.Value> inputs) {
        final var definition = task.definition().withDefaultLimits();
        require(
                definition.reports() == null
                        || !Boolean.TRUE.equals(definition.reports().required())
                        || reportFactory != null,
                "unsupported-capability",
                "Worker report publication requires a controller-owned report factory");
        final var authorized = authority.authorize(definitions, taskId, definition, Map.copyOf(inputs));
        final var pins = new LinkedHashMap<>(authorized.content());
        require(!pins.containsKey(ManagedHttpsPolicy.PIN), "invalid-definition", "Reserved managed HTTPS pin");
        if (ManagedHttpsPolicy.selected(definition)) {
            pins.put(ManagedHttpsPolicy.PIN, managedHttps.pin(taskId, task.revision()));
        }
        final var privateProject = definitions.privateProject(taskId, definition);
        final var validated = tasks.validate(
                taskId,
                definition,
                inputs,
                authorized.bindings().withPrivateProjectTask(privateProject ? taskId : null));
        final var now = clock.instant();
        final var limits = definition.limits();
        final var continuation = definition.continuation();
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
                                .costBudgetDisabled(),
                definition.usesEstimatedTokens());
        final var claims = new ArrayList<>(authorized.claims());
        claims.add("task:" + taskId); // Same task cannot overlap its waiting or uncertain predecessor.
        if (definition.conflicts() != null) {
            claims.addAll(definition.conflicts());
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
                pins,
                claims,
                now.toString(),
                budget,
                "agent-task",
                null,
                definition.permitsIndependentRuns(privateProject));
    }

    private Run denial(final Run run, final RuntimeException denied) {
        if (denied instanceof BudgetDenied budget) {
            recordContinuationDenial(run, budget.denial);
        }
        final var code = denied instanceof BudgetDenied budget ? budget.denial.code() : code(denied);
        final var terminal = ControllerBudgetDenial.fromCode(code) != null;
        return transition(
                run, terminal ? RunStatus.FAILED : RunStatus.BLOCKED, !terminal && run.claimsHeld(), false, null, code);
    }

    private void ensureLedger(final Run run) {
        final var monetary = run.spec().pins().get(BestieTaskSpending.PIN);
        require(
                monetary == null || !run.spec().budget().estimatedTokenBudget(),
                "invalid-definition",
                "Estimated tokens cannot support a monetary reservation");
        ledger.open(hash("budget|" + run.id()), run.id(), run.spec().budget());
        if (monetary != null && !run.spec().budget().costBudgetDisabled()) {
            ledger.pinMonetaryLimits(
                    hash("budget-money|" + run.id()),
                    run.id(),
                    mapper.fromString(RunBudgetLedger.MonetaryLimits.class, monetary));
        }
    }

    private void remaining(final Run run) {
        if (!clock.instant().isBefore(Instant.parse(run.spec().budget().expiresAt()))) {
            throw new BudgetDenied(ControllerBudgetDenial.LIFETIME_EXPIRED);
        }
        final var budget = ledger.state(run.id());
        if ((budget == null ? run.invocation() : budget.invocations())
                >= run.spec().budget().maxInvocations()) {
            throw new BudgetDenied(ControllerBudgetDenial.INVOCATION_LIMIT);
        }
        final var denial = budget == null ? null : continuationBudgetDenial(budget);
        if (denial != null) {
            throw new BudgetDenied(denial);
        }
    }

    private ControllerBudgetDenial continuationBudgetDenial(final RunBudgetLedger.State state) {
        if (state.requests().size() >= state.limits().maxRequests()) {
            return ControllerBudgetDenial.REQUEST_LIMIT;
        }
        if (!state.tokenBudgetRemaining()) {
            return state.limits().observedTokens()
                    ? ControllerBudgetDenial.OBSERVED_TOKEN_TARGET
                    : ControllerBudgetDenial.TOKEN_LIMIT;
        }
        return null;
    }

    private static final class BudgetDenied extends BestieJournal.JournalException {
        private final ControllerBudgetDenial denial;

        private BudgetDenied(final ControllerBudgetDenial denial) {
            super(denial.legacyCode(), denial.detail());
            this.denial = denial;
        }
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
        // Check under the service gate, after the durable idempotency check on every CAS retry.
        // Existing runs and their reconciliation must still be able to use the journal reserve.
        final var retired = terminalReceipt(key, key);
        if (retired != null) {
            checkBinding(retired, binding);
            return state;
        }
        journal.requireAdmissionCapacity();
        require(
                mapper.toBytes(run.spec()).length <= 900 * 1024,
                "capacity-exhausted",
                "Pinned specification exceeds control capacity");
        require(
                run.spec().budget().maxRequests() <= 10000
                        && run.spec().budget().maxInvocations() <= 1024,
                "unsupported-capability",
                "Budget exceeds accounting qualification");
        return new State(
                replace(state.runs(), run.id(), run),
                state.schedules(),
                replace(state.receipts(), key, new Receipt(binding, run.id())));
    }

    private Run retainedRun(final String id) {
        final var state = load().state();
        final var live = state.runs().get(id);
        if (live != null) {
            return live;
        }
        final var retained = terminalReceipt(id, null);
        return retained == null ? required(state, id) : retained.run();
    }

    private void checkBinding(final TerminalReceipt retained, final String binding) {
        require(retained.receipt().binding().equals(binding), "invalid-definition", "Idempotency key was reused");
    }

    /** A preparation cannot answer replay while its owner is still present in coordinator authority. */
    private TerminalReceipt terminalReceipt(final String runId, final String key) {
        return journal.readSelected(
                Set.of(TERMINAL_RECEIPT_KIND, KIND, "run-retention", "run-content"), (snapshot, read) -> {
                    State current = null;
                    final var seen = new HashSet<String>();
                    for (final var entry : snapshot.entries().reversed()) {
                        if (entry.operation() != BestieJournal.Operation.PUT
                                || !entry.kind().equals(TERMINAL_RECEIPT_KIND)
                                || (runId != null && !runId.equals(entry.entityId()))
                                || !seen.add(entry.entityId())) {
                            continue;
                        }
                        if (current == null) {
                            require(
                                    snapshot.entries().stream()
                                            .anyMatch(candidate -> candidate.operation() == BestieJournal.Operation.PUT
                                                    && KIND.equals(candidate.kind())
                                                    && "runtime".equals(candidate.entityId())),
                                    "reconciliation-required",
                                    "Coordinator authority is unavailable");
                            current = records.read(snapshot, read).state();
                        }
                        final var live = current.runs().get(entry.entityId());
                        if (live != null) {
                            if (key == null) {
                                return new TerminalReceipt(live, null);
                            }
                            continue;
                        }
                        final var bytes = read.apply(entry.digests().getFirst());
                        require(bytes != null, "reconciliation-required", "Terminal receipt is unavailable");
                        final var tombstone = records.terminalReplayTombstone(entry.entityId(), bytes);
                        if (tombstone != null) {
                            require(
                                    key != null && !tombstone.receiptKeys().contains(key),
                                    "receipt-expired",
                                    "Terminal replay payload has expired");
                            continue;
                        }
                        final var archive = records.qualifiedTerminalArchive(entry.entityId(), bytes);
                        require(
                                archive != null,
                                "reconciliation-required",
                                "Terminal receipt identity or format is unavailable");
                        final var receipt =
                                key == null ? null : archive.receipts().get(key);
                        if (key == null || receipt != null) {
                            return new TerminalReceipt(archive.runs().get(entry.entityId()), receipt);
                        }
                    }
                    return null;
                });
    }

    private record TerminalReceipt(Run run, Receipt receipt) {}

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
            closeReportsBestEffort(old.attempt());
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
        update(false, operation);
    }

    private void update(final boolean reusePublicationRead, final UnaryOperator<State> operation) {
        for (int retry = 0; retry < 32; retry++) {
            // Observe again under the service gate, not from the optimistic control read. Retry
            // from scratch on conflict so newly committed receipts and privacy fences take effect.
            final var publication = reusePublicationRead ? records.readForPublish() : null;
            final var loaded = publication == null ? load() : publication.loaded();
            var next = operation.apply(loaded.state());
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
                long revision = loaded.revision();
                final var addedRun = next.runs().size() > loaded.state().runs().size();
                final var addedReceipt =
                        next.receipts().size() > loaded.state().receipts().size();
                if ((addedRun && next.runs().size() > Math.min(maxRuns, 1000))
                        || (addedReceipt && next.receipts().size() > maxRuns * 8)) {
                    final var proposed = next;
                    final var counts = new LinkedHashMap<String, Integer>();
                    proposed.receipts().values().forEach(receipt -> counts.merge(receipt.runId(), 1, Integer::sum));
                    final var protectedOwners = new HashSet<String>();
                    proposed.receipts().forEach((key, receipt) -> {
                        if (!loaded.state().receipts().containsKey(key)) {
                            protectedOwners.add(receipt.runId());
                        }
                    });
                    proposed.runs().values().forEach(run -> {
                        if (!loaded.state().runs().containsKey(run.id())) {
                            protectedOwners.addAll(run.spec().pins().values());
                        }
                    });
                    final var id = new BestieRunRetention(journal, mapper, clock, 1000)
                            .rolloverCandidate(
                                    revision,
                                    owner -> !protectedOwners.contains(owner)
                                            && Objects.equals(
                                                    proposed.runs().get(owner),
                                                    loaded.state().runs().get(owner))
                                            && proposed.schedules().values().stream()
                                                    .noneMatch(schedule -> schedule.pendingOccurrence() != null
                                                            && schedule.pendingOccurrence()
                                                                    .equals(proposed.runs()
                                                                            .get(owner)
                                                                            .intent()))
                                            && proposed.runs().size() - 1 <= Math.min(maxRuns, 1000)
                                            && proposed.receipts().size() - counts.getOrDefault(owner, 0)
                                                    <= maxRuns * 8);
                    require(id != null, "capacity-exhausted", "Protected run/receipt capacity exhausted");
                    require(
                            settledReportStaging(journal, proposed.runs().get(id), revision, false),
                            "capacity-exhausted",
                            "Report staging cleanup is unverified");
                    final var retirement = prepareRetirement(records, revision, proposed, terminals, id);
                    revision = retirement.archive().sequence();
                    next = retirement.remaining();
                }
                final var commit = new Commit(next.runs(), next.schedules(), next.receipts(), terminals);
                if (publication == null || revision != loaded.revision()) {
                    records.publish(revision, commit);
                } else {
                    records.publish(publication, commit);
                }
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

    private Retirement prepareRetirement(
            final CoordinatorRecords records,
            final long revision,
            final State proposed,
            final Map<String, TerminalTransition> terminals,
            final String id) {
        final var runs = new LinkedHashMap<>(proposed.runs());
        final var retired = runs.remove(id);
        final var terminal = terminals.remove(id);
        final var receipts = new LinkedHashMap<>(proposed.receipts());
        final var retained = new LinkedHashMap<String, Receipt>();
        receipts.entrySet().removeIf(entry -> {
            if (!id.equals(entry.getValue().runId())) {
                return false;
            }
            retained.put(entry.getKey(), entry.getValue());
            return true;
        });
        // Archive first. The replay reader ignores this preparation until the CAS removes its hot
        // owner. Any intervening hold or receipt invalidates the CAS; retries must requalify.
        final var archive = records.prepareTerminalArchive(
                revision, id, new Commit(Map.of(id, retired), Map.of(), retained, Map.of(id, terminal)));
        return new Retirement(
                new State(runs, proposed.schedules(), receipts), archive, terminal, Set.copyOf(retained.keySet()));
    }

    private void expireRetiredArchive(
            final CoordinatorRecords records, final long revision, final Retirement retirement) {
        if (clock.instant()
                .isBefore(Instant.parse(retirement.terminal().terminalAt()).plus(RetentionRules.TERMINAL_REPLAY_AGE))) {
            return;
        }
        try {
            // Only the revision just published inherits rollover's hold checks. The journal checks
            // exclusions, aliases and dependents; routine maintenance can retry a blocked cleanup.
            records.expireRetiredArchive(revision, retirement.archive(), retirement.receiptKeys());
        } catch (final BestieJournal.JournalException deferred) {
            if (!"stale-revision".equals(deferred.code()) && !"capacity-exhausted".equals(deferred.code())) {
                throw deferred;
            }
        }
    }

    private record Retirement(
            State remaining, BestieJournal.Entry archive, TerminalTransition terminal, Set<String> receiptKeys) {}

    private void observeDenial(final Run run, final String operationKey, final Runnable operation) {
        try {
            operation.run();
        } catch (final RunBudgetLedger.BudgetDenied denied) {
            recordBudgetDenial(
                    run, operationKey, denied.limit(), denied.used(), denied.cap(), denied.requested(), null);
            throw denied;
        }
    }

    private void recordContinuationDenial(final Run run, final ControllerBudgetDenial denial) {
        final var attempt = "continuation|" + run.generation() + "|" + denial.code();
        try {
            final var state = ledger.state(run.id());
            if (denial == ControllerBudgetDenial.INVOCATION_LIMIT) {
                recordBudgetDenial(
                        run,
                        attempt,
                        denial.code(),
                        (long) (state == null ? run.invocation() : state.invocations()),
                        (long) run.spec().budget().maxInvocations(),
                        1L,
                        null);
            } else if (denial == ControllerBudgetDenial.REQUEST_LIMIT && state != null) {
                recordBudgetDenial(
                        run,
                        attempt,
                        denial.code(),
                        (long) state.requests().size(),
                        (long) state.limits().maxRequests(),
                        null,
                        null);
            } else {
                recordBudgetDenial(run, attempt, denial.code(), null, null, null, null);
            }
        } catch (final RuntimeException unavailable) {
            // Optional history must not replace the original denial.
        }
    }

    private void recordBudgetDenial(
            final Run run,
            final String operationKey,
            final String limit,
            final Long used,
            final Long cap,
            final Long requested,
            final String currency) {
        try {
            new BudgetDenialHistory(journal, mapper)
                    .record(
                            hash("budget-denial|" + run.id() + "|" + operationKey),
                            new BudgetDenialHistory.Receipt(
                                    run.id(),
                                    run.spec().taskId(),
                                    run.generation(),
                                    clock.instant().toString(),
                                    limit,
                                    used,
                                    cap,
                                    requested,
                                    currency));
        } catch (final RuntimeException unavailable) {
            // A telemetry failure must not change the denial or grant dispatch.
        }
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
        return serviceWorkersKnownEmpty(false);
    }

    private boolean serviceWorkersKnownEmpty(final boolean administrativeDrain) {
        workers.reconcileClosures();
        return serviceResourcesClosed(administrativeDrain);
    }

    /** A live reopen only inspects closure evidence; it never runs the stop or recovery machinery. */
    public boolean serviceRestorationReady() {
        if (!lock.tryLock()) {
            return false;
        }
        try {
            return serving
                    && !closing
                    && !closed
                    && workers.noActiveOwnership()
                    && processes.values().stream().noneMatch(Process::isAlive)
                    && registrations.isEmpty()
                    && customReservations.isEmpty()
                    && customInvocations.isEmpty()
                    && httpsCalls.isEmpty()
                    && reportAttempts.isEmpty()
                    // Verified administrative closure is resource evidence, not effect resolution or replay authority.
                    && serviceResourcesClosed(true);
        } finally {
            lock.unlock();
        }
    }

    private boolean serviceResourcesClosed(final boolean administrativeDrain) {
        if (!lock.tryLock()) {
            return false;
        }
        try {
            if (customInvocations.values().stream()
                    .anyMatch(invocation -> invocation.execution().isAlive())) {
                return false;
            }
            if (load().state().runs().values().stream().anyMatch(run -> !httpsDrained(run))) {
                return false;
            }
        } finally {
            lock.unlock();
        }
        if (git != null && !git.resourcesDrained()) {
            return false;
        }
        return load().state().runs().values().stream()
                .noneMatch(run -> ((!serviceGate.workerKnownClosed(run.attempt(), run.generation())
                                        && !independentWorkerTermination(run)
                                        && !(administrativeDrain
                                                && LegacyOrphanAbandonment.hasDispositionStatus(run)
                                                && journal.inspect(
                                                        inspection -> LegacyOrphanAbandonment.resolvesForDrain(
                                                                mapper, inspection, run))))
                                || (git != null && !git.attemptResourcesDrained(run)))
                        && (run.attempt() != null
                                || run.generation() != 0
                                || run.status().active()
                                || run.status() == RunStatus.RECONCILIATION_REQUIRED));
    }

    private boolean independentWorkerTermination(final Run run) {
        return run.attempt() != null
                && run.boot() != null
                && recoveryEvidence(run, run.generation()).status() == WorkerEvidenceStatus.VERIFIED;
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
                    || !serviceWorkersKnownEmpty(true)) {
                return false;
            }
            for (final var attempt : List.copyOf(reportAttempts.keySet())) {
                closeReports(attempt);
            }
            reconcile(RecoveryOrigin.DRAIN); // Settle qualified holds before lending the gate to the stop client.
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
            workers.start(this::dispatch, this::closeHttps, serviceGate);
            return workers.boot();
        } finally {
            lock.unlock();
        }
    }

    /** Startup maintenance only: no admission, scheduling, requeue, or changes to the service fence. */
    public void recoverOrphanedRuns() {
        lock.lock();
        try (final var admission = serviceGate.exclusive()) {
            verifyAdmission(admission);
            open();
            verifyServiceOwnership();
            if (serving) {
                return;
            }
            serving = true;
            update(state -> {
                final var runs = new LinkedHashMap<>(state.runs());
                runs.replaceAll((id, run) -> run.status().active()
                                && run.status() != RunStatus.FINISHING
                                && !Objects.equals(run.boot(), workers.boot())
                        ? transition(
                                run,
                                RunStatus.RECONCILIATION_REQUIRED,
                                true,
                                run.cancelRequested(),
                                run.nextEligible(),
                                "effects-unconfirmed".equals(run.reason()) ? run.reason() : "owner-restarted")
                        : run);
                return new State(runs, state.schedules(), state.receipts());
            });
            for (final var run : load().state().runs().values()) {
                if (run.boot() == null || Objects.equals(run.boot(), workers.boot())) {
                    continue;
                }
                if (run.status() == RunStatus.FINISHING
                        || (run.status() == RunStatus.RECONCILIATION_REQUIRED && run.claimsHeld())) {
                    try {
                        if (run.status() == RunStatus.FINISHING) {
                            final var now = clock.instant();
                            reconcileFinishing(
                                    run,
                                    now,
                                    !now.isBefore(
                                            Instant.parse(run.spec().budget().expiresAt())),
                                    RecoveryOrigin.STARTUP);
                        } else {
                            recoverAutomatically(run, RecoveryOrigin.STARTUP);
                        }
                    } catch (final RuntimeException unavailable) {
                        logRecoveryWarning(
                                run, RecoveryOrigin.STARTUP, "RECOVERY_CHECK_FAILED", code(unavailable), List.of());
                    }
                }
            }
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Service ownership unavailable", unavailable);
        } finally {
            lock.unlock();
        }
    }

    private void recoverAutomatically(final Run run, final RecoveryOrigin origin) {
        final var result = recoverFailedRun(run.id(), run.generation(), true, null, null, origin);
        if ("held".equals(result.status())) {
            logRecoveryWarning(run, origin, "RECOVERY_HELD", "held", result.blockers());
        } else {
            recoveryWarnings.remove(run.id());
        }
    }

    private void logRecoveryWarning(
            final Run run,
            final RecoveryOrigin origin,
            final String event,
            final String code,
            final List<String> blockers) {
        final var warning =
                new RecoveryWarning(run.generation(), run.attempt(), run.status(), event, code, Set.copyOf(blockers));
        if (!recoveryWarnings.containsKey(run.id()) && recoveryWarnings.size() >= 1024) {
            recoveryWarnings.pollFirstEntry();
        }
        if (!warning.equals(recoveryWarnings.put(run.id(), warning))) {
            final var source =
                    switch (Objects.toString(run.source(), "")) {
                        case "manual" -> "manual";
                        case "scheduled" -> "scheduled";
                        default -> "other";
                    };
            LOGGER.warning(() -> event + " run=" + run.id() + " generation=" + run.generation()
                    + " code=" + code + " origin=" + origin.name().toLowerCase(java.util.Locale.ROOT)
                    + " source=" + source
                    + " status=" + run.status().toJsonString()
                    + " attempt=" + (run.attempt() == null ? "none" : hash(run.attempt()))
                    + " blockers=" + blockers);
        }
    }

    private record RecoveryWarning(
            long generation, String attempt, RunStatus status, String event, String code, Set<String> blockers) {}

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
            List.copyOf(httpsCalls.keySet()).forEach(this::closeHttps);
            update(state -> {
                final var runs = new LinkedHashMap<>(state.runs());
                runs.replaceAll((id, run) -> {
                    if (run.status().terminal() || run.status() == RunStatus.FINISHING) {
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

    static String hash(final String value) {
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
            List.copyOf(httpsCalls.keySet()).forEach(this::closeHttps);
            customInvocations.values().forEach(invocation -> invocation.task().cancel(true));
            // The stop client may now be holding the home gate while waiting for this process.
            // A matching closed drain already fenced/drained Git and reconciled under that gate.
            if (!drained && git != null) {
                git.close();
            }
            if (!drained && serving) {
                reconcile(null);
                update(state -> {
                    final var runs = new LinkedHashMap<>(state.runs());
                    // A durably accepted outcome still needs closure projection, not failed-attempt recovery.
                    runs.replaceAll((id, run) -> run.status().active() && run.status() != RunStatus.FINISHING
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
                    reconcile(null);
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
