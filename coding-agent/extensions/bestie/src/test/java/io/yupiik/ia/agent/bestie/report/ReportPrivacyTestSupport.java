/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Explicit typed composition for page fixtures. No owning runtime is silently invented. */
public final class ReportPrivacyTestSupport {
    private ReportPrivacyTestSupport() {}

    public static ReportPrivacyService privacy(
            final ArtifactTestSupport support, final ReportService reports, final Path home) {
        return new ReportPrivacyService(
                support.journal(),
                support.mapper(),
                reports,
                inbox(support),
                new BestieOwnedSessionPurge(
                        new KnowledgeRecords(support.journal(), support.mapper()),
                        new ServiceAdmissionGate(home, support.journal(), support.mapper())),
                request -> new ReportPrivacyService.Cancellation(
                        false, false, ReportPrivacyService.PendingReason.OWNER_UNAVAILABLE));
    }

    public static InboxService inbox(final ArtifactTestSupport support) {
        return new InboxService(
                support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(1));
    }

    public static CoordinatorModels.Run run(final ArtifactTestSupport support, final Path home, final String id) {
        final var task = support.mapper()
                .fromString(
                        TaskDefinition.class,
                        support.mapper().toString(Map.of("project", home.toString(), "modelRef", "$p/m")));
        final var spec = new CoordinatorModels.RunSpec(
                "task",
                "v1",
                "1-" + id,
                task,
                Map.of(),
                Map.of(),
                List.of(),
                support.clock().instant().toString(),
                null,
                "agent-task",
                "");
        final var run = new CoordinatorModels.Run(
                id,
                spec,
                "manual",
                "intent",
                RunStatus.RUNNING,
                1,
                1,
                true,
                false,
                "attempt",
                "boot",
                123,
                "start",
                "lease",
                "deadline",
                null,
                null,
                Map.of("checkpoint", "private checkpoint"),
                "running");
        final var records = new CoordinatorRecords(support.journal(), support.mapper());
        final var loaded = records.read();
        final var runs = new HashMap<>(loaded.state().runs());
        runs.put(id, run);
        records.publish(loaded.revision(), new CoordinatorModels.Commit(runs, Map.of(), Map.of(), Map.of()));
        return run;
    }

    public static ReportService.Reference publish(
            final ArtifactTestSupport support, final ReportService reports, final Path home, final String transaction) {
        final var runId = transaction.contains("expiry") ? "expiry-run" : "run";
        run(support, home, runId);
        final var context = new ReportService.Context("task", runId, "g1-i1", "attempt", "v1");
        reserve(support, context, transaction);
        return reports.publish(
                transaction,
                support.journal().snapshot().revision(),
                context,
                "Report title",
                "Metadata only",
                null,
                "<html><body>renderer-only-payload</body></html>".getBytes(UTF_8));
    }

    public static void reserve(
            final ArtifactTestSupport support, final ReportService.Context context, final String transaction) {
        final var id = claimDigest(
                        context.runId() + ":" + context.invocationId() + ":" + context.attemptId() + ":" + transaction)
                .substring(0, 48);
        support.journal()
                .commit(
                        "reservation-" + transaction,
                        support.journal().snapshot().revision(),
                        "run-report-budget",
                        context.runId(),
                        support.mapper().toBytes(new ReportRunBudget.Charge(context, 8192, 1, id)));
    }
}
