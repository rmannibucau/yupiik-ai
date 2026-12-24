/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** A preparation has no authority until its exact coordinator or configuration publication commits. */
public final class TaskRunCleanup {
    private static final Logger LOGGER = Logger.getLogger(TaskRunCleanup.class.getName());
    private static final String ADMISSION = "task-gc-admit";
    private static final String DELETION = "task-gc-delete";
    private static final String DONE = "task-gc-done";
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final BestieRunRetention retention;
    private final BestieCoordinator coordinator;
    private final BooleanSupplier pendingExecution;
    private final ReportService reports;
    private final InboxService inbox;
    private final BestieOwnedSessionPurge transcripts;
    private long observed;
    private final Map<String, BestieJournal.Entry> preparing = new LinkedHashMap<>();
    private final Map<String, BestieJournal.Entry> pending = new LinkedHashMap<>();
    private final Map<String, Long> history = new LinkedHashMap<>();
    private final Set<String> historyHolds = new HashSet<>();
    private final Map<String, BestieJournal.Entry> deletions = new LinkedHashMap<>();
    private final Map<String, ArrayDeque<Map.Entry<String, String>>> work = new LinkedHashMap<>();

    public TaskRunCleanup(
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieRunRetention retention,
            final BestieCoordinator coordinator,
            final ReportService reports,
            final InboxService inbox,
            final BestieOwnedSessionPurge transcripts) {
        this(journal, mapper, retention, coordinator, reports, inbox, transcripts, null);
    }

    public TaskRunCleanup(
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieRunRetention retention,
            final BestieCoordinator coordinator,
            final ReportService reports,
            final InboxService inbox,
            final BestieOwnedSessionPurge transcripts,
            final BooleanSupplier pendingExecution) {
        this.pendingExecution = pendingExecution;
        this.journal = journal;
        this.mapper = mapper;
        this.retention = retention;
        this.coordinator = coordinator;
        this.reports = reports;
        this.inbox = inbox;
        this.transcripts = transcripts;
    }

    @JsonModel
    public record Selection(Map<String, String> candidates) {}

    public static long prepare(
            final BestieJournal journal,
            final JsonMapper mapper,
            final long revision,
            final String transaction,
            final Map<String, String> candidates,
            final boolean deletion) {
        if (candidates.isEmpty()) {
            return revision;
        }
        return journal.commit(
                        UUID.randomUUID().toString(),
                        revision,
                        deletion ? DELETION : ADMISSION,
                        transaction,
                        mapper.toBytes(new Selection(candidates)))
                .sequence();
    }

    public static long prepareDeletion(
            final BestieJournal journal, final JsonMapper mapper, final String identity, final String task) {
        final var loaded = new CoordinatorRecords(journal, mapper).read();
        final var candidates = new TreeMap<String, String>();
        loaded.state().runs().forEach((id, run) -> {
            if (task.equals(run.spec().taskId())) {
                candidates.put(id, task);
            }
        });
        return candidates.isEmpty() ? 0 : prepare(journal, mapper, loaded.revision(), identity, candidates, true);
    }

    // Invoked under the maintenance lock. Only consume new journal metadata on idle ticks.
    public boolean resume(final BestieJournal.Snapshot snapshot, final RetentionRules rules) {
        for (final var entry : snapshot.entries().reversed().stream()
                .takeWhile(e -> e.sequence() > observed)
                .toList()
                .reversed()) {
            switch (entry.kind()) {
                case ADMISSION, DELETION -> preparing.put(entry.entityId(), entry);
                case "coordinator" -> {
                    final var trigger = preparing.remove(entry.transactionId());
                    if (trigger != null && ADMISSION.equals(trigger.kind())) {
                        pending.put(trigger.entityId(), trigger);
                    }
                }
                case "config-intent" -> {
                    // A crash before configuration intent publication leaves the request ID reusable.
                    final var trigger = preparing.get(entry.entityId());
                    if (trigger != null && DELETION.equals(trigger.kind())) {
                        final var intent = mapper.fromBytes(
                                Map.class, journal.readBlob(entry.digests().getFirst()));
                        if (Long.toString(trigger.sequence()).equals(String.valueOf(intent.get("cleanupSequence")))) {
                            deletions.put(entry.entityId(), trigger);
                        }
                        preparing.remove(entry.entityId());
                    }
                }
                case "config-result" -> {
                    final var trigger = deletions.get(entry.entityId());
                    if (trigger != null && DELETION.equals(trigger.kind())) {
                        if ("applied"
                                .equals(mapper.fromBytes(
                                                Map.class,
                                                journal.readBlob(entry.digests().getFirst()))
                                        .get("status"))) {
                            pending.put(trigger.entityId(), trigger);
                        }
                        deletions.remove(entry.entityId());
                    }
                }
                case DONE -> {
                    pending.remove(entry.entityId());
                    work.remove(entry.entityId());
                }
                default -> {}
            }
            observed = entry.sequence();
        }
        if (pending.isEmpty()) {
            return false;
        }
        final var trigger = pending.values().iterator().next();
        final var key = trigger.entityId();
        pending.remove(key);
        pending.put(key, trigger);
        final var queue = work.computeIfAbsent(
                key,
                ignored -> new ArrayDeque<>(mapper.fromBytes(
                                Selection.class,
                                journal.readBlob(trigger.digests().getFirst()))
                        .candidates()
                        .entrySet()));
        final var loaded = new CoordinatorRecords(journal, mapper).read();
        final var deletion = DELETION.equals(trigger.kind());
        final var batch = Math.min(8, queue.size());
        for (int i = 0; i < batch; i++) {
            final var candidate = queue.removeFirst();
            // Rotate before calling any participant. A failed or held owner must not starve the next one.
            queue.addLast(candidate);
            final var id = candidate.getKey();
            final var run = loaded.state().runs().get(id);
            if (run == null) {
                if (snapshot.entries().stream()
                        .anyMatch(
                                e -> e.entityId().equals(id) && BestieJournal.TERMINAL_ARCHIVE_KIND.equals(e.kind()))) {
                    if (!finish(id, rules)) {
                        continue;
                    }
                }
                queue.removeLast();
                continue;
            }
            final var terminal = loaded.terminals().get(id);
            if (!deletion
                    && (terminal == null
                            || Instant.parse(terminal.terminalAt())
                                    .plus(rules.effectiveAge(null))
                                    .isAfter(Instant.parse(candidate.getValue())))) {
                queue.removeLast();
                continue;
            }
            final var task = run.spec().taskId();
            if ((deletion && !task.equals(candidate.getValue()))
                    || terminal == null
                    || !retention.expireTask(task, Set.of(id), rules, deletion).contains(id)) {
                continue;
            }
            final var specification = BestieConfigurationFingerprint.digest(mapper, run.spec());
            if (loaded.state().runs().values().stream()
                            .filter(other ->
                                    specification.equals(BestieConfigurationFingerprint.digest(mapper, other.spec())))
                            .count()
                    != 1) {
                continue;
            }
            if (!coordinator.cleanupSettledReportStaging(id, terminal.generation(), specification, pendingExecution)) {
                continue;
            }
            transcripts.cleanupTask(id, specification);
            for (final var report : reports.list()) {
                if (report.context() != null
                        && id.equals(report.context().runId())
                        && "published".equals(report.status())) {
                    reports.remove(
                            PrivateArtifacts.transactionKey("gc-report", report.reportId()),
                            journal.snapshot().revision(),
                            report.reportId());
                }
            }
            reports.recover();
            if (!coordinator.retireExpiredRun(id, deletion, pendingExecution)) {
                continue;
            }
            if (finish(id, rules)) {
                queue.removeLast();
            }
        }
        if (!queue.isEmpty()) {
            LOGGER.warning("TASK_RETENTION_HELD: settlement, ownership or delivery proof outstanding");
        } else {
            journal.commit(UUID.randomUUID().toString(), journal.snapshot().revision(), DONE, key, mapper.toBytes(key));
            pending.remove(key);
            work.remove(key);
        }
        return !pending.isEmpty();
    }

    private boolean finish(final String id, final RetentionRules rules) {
        final var state = journal.snapshot();
        final var inboxId = PrivateArtifacts.transactionKey("run-inbox", id);
        if (inbox.previewPurge(state.revision(), inboxId).stream()
                .flatMap(e -> e.digests().stream())
                .anyMatch(d -> !state.exclusions().contains(d))) {
            inbox.purge(PrivateArtifacts.transactionKey("gc-inbox", id), state.revision(), inboxId);
        }
        final var diagnostic = state.entries().stream()
                .filter(e -> DiagnosticService.RUN_DIAGNOSTIC_SOURCE.equals(e.kind()) && id.equals(e.entityId()))
                .flatMap(e -> e.digests().stream())
                .filter(d -> !state.exclusions().contains(d))
                .collect(Collectors.toSet());
        if (!diagnostic.isEmpty()) {
            journal.purge(
                    PrivateArtifacts.transactionKey("gc-diagnostic", id),
                    journal.snapshot().revision(),
                    diagnostic);
        }
        final var records = new CoordinatorRecords(journal, mapper);
        // One history page per owner per turn. Restart safely skips already excluded snapshots.
        final var result =
                records.reclaimRetiredSnapshots(journal.snapshot().revision(), id, history.getOrDefault(id, 0L), rules);
        if (result.held()) {
            historyHolds.add(id);
        }
        if (result.complete()) {
            history.remove(id);
            return !historyHolds.remove(id);
        }
        history.put(id, result.cursor());
        return false;
    }
}
