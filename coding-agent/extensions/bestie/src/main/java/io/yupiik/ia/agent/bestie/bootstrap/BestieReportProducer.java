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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.report.ReportController;
import io.yupiik.ia.agent.bestie.report.ReportRevocation;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.time.Clock;
import java.time.Duration;

/** Shared journal/admission composition. Lookup never activates a worker, provider or listener. */
@DefaultScoped
public class BestieReportProducer {
    @Bean
    @ApplicationScoped
    public ReportService.Policy reportPolicy(final BestieConfigurationService configuration) {
        final var resolved = configuration.resolve();
        final var reports = resolved.settings().reports();
        final var defaults = ReportService.Policy.defaults();
        final var retention = resolved.settings().retention();
        final var maximum = retention == null || retention.maxAge() == null
                ? RetentionRules.DEFAULT_MAX_AGE
                : Duration.parse(retention.maxAge());
        final var age = reports == null || reports.retention() == null ? null : Duration.parse(reports.retention());
        return new ReportService.Policy(
                reports == null || reports.maxReportBytes() == null
                        ? defaults.maxReportBytes()
                        : Math.toIntExact(reports.maxReportBytes()),
                reports == null || reports.maxReportsPerRun() == null
                        ? defaults.maxReportsPerRun()
                        : Math.toIntExact(reports.maxReportsPerRun()),
                reports == null || reports.maxStoredBytes() == null
                        ? defaults.maxStoredBytes()
                        : reports.maxStoredBytes(),
                reports == null || reports.maxStoredReports() == null
                        ? defaults.maxStoredReports()
                        : Math.toIntExact(reports.maxStoredReports()),
                new RetentionRules(maximum).effectiveAge(age).toMillis(),
                resolved.snapshot().revision());
    }

    @Bean
    @ApplicationScoped
    public ReportRunBudget reportBudget(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final AdmissionAuthority authority,
            final BestieConfigurationService configuration,
            final ReportService.Policy policy) {
        return new ReportRunBudget(
                journal,
                mapper,
                clock,
                authority,
                () -> {
                    final var resolved = configuration.resolve();
                    return reportEnabled(
                            policy.revision(),
                            resolved.snapshot().revision(),
                            resolved.settings().reports() != null
                                    && Boolean.TRUE.equals(
                                            resolved.settings().reports().enabled()));
                },
                policy);
    }

    static boolean reportEnabled(final String pinned, final String live, final boolean enabled) {
        ReportRevocation.require(pinned.equals(live), ReportRevocation.Reason.POLICY_REVISION_MISMATCH);
        ReportRevocation.require(enabled, ReportRevocation.Reason.REPORTS_DISABLED);
        return true;
    }

    @Bean
    @ApplicationScoped
    public ReportService reports(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final ReportService.Policy policy,
            final ReportRunBudget budget,
            final BestieProductProfile profile,
            final BestieConfigurationService configuration) {
        return new ReportService(
                journal,
                mapper,
                clock,
                sanitizer,
                policy,
                budget,
                profile.home(),
                () -> Duration.ofMillis(reportPolicy(configuration).retentionMillis()));
    }

    @Bean
    @ApplicationScoped
    public ReportController reportController(
            final BestieJournal journal,
            final JsonMapper mapper,
            final ReportRunBudget budget,
            final ReportService reports) {
        return new ReportController(journal, mapper, budget, reports);
    }
}
