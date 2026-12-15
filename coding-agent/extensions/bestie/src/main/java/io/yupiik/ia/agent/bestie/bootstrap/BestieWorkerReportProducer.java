/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.report.ReportOutputService;
import io.yupiik.ia.agent.bestie.report.ReportRevocation;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Controller-only composition; no worker-writable staging and no second transport/listener. */
@DefaultScoped
public class BestieWorkerReportProducer {
    private static final Pattern STAGING_DIRECTORY =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    @Bean
    @ApplicationScoped
    public BestieCoordinator.ReportFactory workerReports(
            final BestieJournal journal,
            final ReportRunBudget budget,
            final ReportService reports,
            final ReportService.Policy policy,
            final Clock clock,
            final BestieProductProfile profile) {
        return factory(journal, budget, reports, policy, clock, profile.home().resolve("report-staging"));
    }

    /** Explicit composition also usable by embedded controllers without a Fusion container. */
    public BestieCoordinator.ReportFactory factory(
            final BestieJournal journal,
            final ReportRunBudget budget,
            final ReportService reports,
            final ReportService.Policy policy,
            final Clock clock,
            final Path stagingRoot) {
        final var output = new ReportOutputService(reports, budget, clock);
        return new BestieCoordinator.ReportFactory() {
            @Override
            public boolean legacyStagingEmpty(final Path home, final boolean apply) {
                return stagingRoot.equals(home.resolve("report-staging")) && emptyLegacyStaging(home, apply);
            }

            @Override
            public void validate(final Run run) {
                parents(journal, run);
            }

            @Override
            public boolean published(final Run run) {
                final var context = budget.context(run.id(), run.generation());
                final var references = Set.copyOf(budget.references(run.id()));
                for (final var entry : journal.snapshot().entries()) {
                    if (entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("report")
                            && references.contains(entry.entityId())) {
                        try {
                            if (reports.receipt(entry.transactionId(), context) != null) {
                                return true;
                            }
                        } catch (final BestieJournal.JournalException unavailable) {
                            if (!Set.of("expired", "revoked").contains(unavailable.code())) {
                                throw unavailable;
                            }
                        }
                    }
                }
                return false;
            }

            @Override
            public WorkerReportProtocol admit(
                    final Run run,
                    final WorkerProtocol.Request registration,
                    final WorkerReportProtocol.Authenticator authenticator,
                    final LongSupplier revision) {
                final var parents = parents(journal, run);
                final var taskReports = run.spec().task().reports();
                final var retention = Math.min(
                        policy.retentionMillis(),
                        taskReports.retention() == null
                                ? policy.retentionMillis()
                                : Duration.parse(taskReports.retention()).toMillis());
                final var limits = new ReportOutputService.OutputContext(
                        true,
                        "/reports",
                        ReportService.MEDIA_TYPE,
                        Math.toIntExact(Math.min(
                                WorkerReportProtocol.MAX_HTML_BYTES,
                                Math.min(
                                        policy.maxReportBytes(),
                                        taskReports.maxReportBytes() == null
                                                ? policy.maxReportBytes()
                                                : taskReports.maxReportBytes()))),
                        run.spec().task().limits().maxArtifactBytes(),
                        policy.maxReportsPerRun(),
                        Math.addExact(clock.millis(), retention),
                        null,
                        "controller-authenticated");
                // Binding is copied from the REAL authenticated registration, not from model output.
                // Socket is unused by the controller-side adapter: no new connection is made.
                final var binding = new WorkerProtocol.Launch(
                        registration.version(),
                        null,
                        registration.credential(),
                        registration.boot(),
                        registration.runId(),
                        registration.attempt(),
                        registration.generation(),
                        registration.revision());
                return new WorkerReportProtocol(
                        binding,
                        budget,
                        output,
                        stagingRoot.resolve(UUID.randomUUID().toString()),
                        limits,
                        parents,
                        envelope -> {
                            authenticator.authenticate(envelope);
                            available(journal.snapshot(), parents);
                        },
                        () -> {
                            // Capture the revision BEFORE checking fences, not after cancellation/purge.
                            final var expected = revision.getAsLong();
                            available(journal.snapshot(), parents);
                            return expected;
                        });
            }
        };
    }

    /** Caller holds the service admission lease after a completed drain. No deletion or path guessing. */
    static boolean emptyLegacyStaging(final Path home, final boolean apply) {
        final var root = home.resolve("report-staging");
        try {
            final var rootKey = ServiceAdmissionGate.privatePath(root, true).fileKey();
            final var store = Files.getFileStore(home);
            if (rootKey == null || !store.equals(Files.getFileStore(root))) {
                return false;
            }
            try (final var children = Files.newDirectoryStream(root)) {
                int count = 0;
                for (final var child : children) {
                    if (++count > 10_000
                            || !STAGING_DIRECTORY
                                    .matcher(child.getFileName().toString())
                                    .matches()) {
                        return false;
                    }
                    final var childKey =
                            ServiceAdmissionGate.privatePath(child, true).fileKey();
                    if (childKey == null || !store.equals(Files.getFileStore(child))) {
                        return false;
                    }
                    try (final var entries = Files.newDirectoryStream(child)) {
                        if (entries.iterator().hasNext()) {
                            return false;
                        }
                        if (apply) {
                            syncDirectory(child);
                        }
                        if (!childKey.equals(
                                ServiceAdmissionGate.privatePath(child, true).fileKey())) {
                            return false;
                        }
                    }
                }
            }
            if (apply) {
                syncDirectory(root);
            }
            return rootKey.equals(ServiceAdmissionGate.privatePath(root, true).fileKey());
        } catch (final IOException
                | DirectoryIteratorException
                | SecurityException
                | UnsupportedOperationException unsafe) {
            return false;
        }
    }

    private static void syncDirectory(final Path directory) throws IOException {
        try (final var channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private Set<String> parents(final BestieJournal journal, final Run run) {
        final var snapshot = journal.snapshot();
        final var parents = new HashSet<String>();
        final var pin = run.spec().pins().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY);
        if (pin == null) {
            throw new BestieJournal.JournalException("not-ready", "Admitted canonical knowledge pin unavailable");
        }
        final var entry = snapshot.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("knowledge-pin")
                        && e.entityId().equals(pin))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new ReportRevocation(ReportRevocation.Reason.KNOWLEDGE_PIN_UNAVAILABLE));
        // A pin already depends on the exact canonical publications and source registrations it used.
        // Do not depend on the entire catalog: unrelated source reports must remain independent.
        parents.addAll(entry.digests());
        if (!run.checkpoints().isEmpty()) {
            final var checkpoint = snapshot.entries().reversed().stream()
                    .filter(e -> e.operation() == BestieJournal.Operation.PUT
                            && e.kind().equals("coordinator"))
                    .findFirst()
                    .orElseThrow(() -> new ReportRevocation(ReportRevocation.Reason.CHECKPOINT_UNAVAILABLE));
            // Checkpoints currently live in the coordinator's immutable state blob, not worker paths.
            parents.addAll(checkpoint.digests());
        }
        available(snapshot, parents);
        return Set.copyOf(parents);
    }

    private void available(final BestieJournal.Snapshot snapshot, final Set<String> parents) {
        if (parents.stream().anyMatch(snapshot.exclusions()::contains)) {
            throw new ReportRevocation(ReportRevocation.Reason.INPUT_PURGED);
        }
    }
}
