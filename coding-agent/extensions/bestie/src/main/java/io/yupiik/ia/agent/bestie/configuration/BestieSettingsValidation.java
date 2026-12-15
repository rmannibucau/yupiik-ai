/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.ia.agent.bestie.execution.BestieTaskSpending;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** Semantic validation of merged typed settings; document shape and presence belong to the boundary. */
public final class BestieSettingsValidation {
    public void validate(final BestieConfiguration bestie) {
        if (bestie.schemaVersion() != 1) {
            throw invalid("Unsupported Bestie schemaVersion");
        }
        if (bestie.execution() != null && bestie.execution().dailyLimits() != null) {
            final var daily = bestie.execution().dailyLimits();
            if (daily.timezone() == null
                    || daily.maxRequests() < 1
                    || daily.maxInputTokens() < 1
                    || daily.maxOutputTokens() < 1) {
                throw invalid("Daily task limits require a timezone and positive request/input/output ceilings");
            }
            ZoneId.of(daily.timezone());
        }
        final var retention = bestie.retention();
        final var maximum = retention == null ? Duration.ofDays(7) : duration(retention.maxAge(), "retention.maxAge");
        if (retention != null) {
            retention(retention.runs(), maximum);
            retention(retention.inbox(), maximum);
            retention(retention.sessions(), maximum);
            retention(retention.diagnostics(), maximum);
            retention(retention.proposals(), maximum);
            retention(retention.backups(), maximum);
        }
        if (bestie.monitoring() != null && bestie.monitoring().refreshInterval() != null) {
            final var refresh = duration(bestie.monitoring().refreshInterval(), "monitoring.refreshInterval");
            if (refresh.compareTo(Duration.ofSeconds(1)) < 0 || refresh.compareTo(Duration.ofMinutes(1)) > 0) {
                throw invalid("Monitoring refresh must be between one and sixty seconds");
            }
        }
        if (bestie.knowledge() != null) {
            string(bestie.knowledge().defaultDataPolicy(), "knowledge.defaultDataPolicy");
        }
        if (bestie.execution() != null && bestie.execution().money() != null) {
            BestieTaskSpending.validate(bestie.execution().money());
        }
        reports(bestie.reports(), maximum);
        learning(bestie.learning());
        bestie.dataPolicies()
                .values()
                .forEach(policy -> strings(policy.allowedModelRefs(), "dataPolicies.allowedModelRefs"));
        foreground(bestie);
    }

    private void foreground(final BestieConfiguration bestie) {
        final var foreground = bestie.foreground();
        bestie.projects().forEach((id, project) -> {
            if (project.path() != null) {
                project.directory(); // Validate the path syntax without requiring the directory at settings load time.
            } else if (foreground != null || project.foreground()) {
                throw invalid("Missing path for Bestie project " + id);
            }
        });
        if (foreground == null) {
            return;
        }
        if (foreground.dataPolicy() == null || !bestie.dataPolicies().containsKey(foreground.dataPolicy())) {
            throw invalid("Bestie foreground.dataPolicy must reference a configured data policy");
        }
        if (foreground.defaultProject() != null) {
            final var project = bestie.projects().get(foreground.defaultProject());
            if (project == null || !project.foreground()) {
                throw invalid("Bestie foreground.defaultProject must reference a foreground-enabled project");
            }
        }
    }

    private void retention(final BestieResourceRetentionConfiguration scoped, final Duration maximum) {
        if (scoped == null) {
            return;
        }
        ceiling(scoped.maxAge(), maximum, "Resource retention cannot exceed the global ceiling");
        positive(scoped.maxCount(), "retention.maxCount");
        positive(scoped.maxBytes(), "retention.maxBytes");
    }

    private void reports(final BestieReportsConfiguration reports, final Duration maximum) {
        if (reports == null) {
            return;
        }
        positive(reports.maxReportBytes(), "reports.maxReportBytes");
        positive(reports.maxReportsPerRun(), "reports.maxReportsPerRun");
        positive(reports.maxStoredBytes(), "reports.maxStoredBytes");
        positive(reports.maxStoredReports(), "reports.maxStoredReports");
        ceiling(reports.retention(), maximum, "Report retention cannot exceed the global ceiling");
        final var http = reports.http();
        if (http != null) {
            if (http.host() != null && !Set.of("127.0.0.1", "::1", "[::1]").contains(http.host())) {
                throw invalid("Report serving is loopback-only");
            }
            if (http.port() != null && (http.port() < 0 || http.port() > 65535)) {
                throw invalid("Report port must be between zero and 65535; zero selects an available port");
            }
            if (http.maxFailedAuthChecksPerMinute() != null && http.maxFailedAuthChecksPerMinute() < 1) {
                throw invalid("reports.http.maxFailedAuthChecksPerMinute must be positive");
            }
            if (http.maxConcurrentAuthChecks() != null && http.maxConcurrentAuthChecks() < 1) {
                throw invalid("reports.http.maxConcurrentAuthChecks must be positive");
            }
        }
    }

    private void learning(final BestieLearningConfiguration learning) {
        if (learning == null) {
            return;
        }
        BestieLearningSchedule.validate(learning.schedule());
        string(learning.modelRef(), "learning.modelRef");
        strings(learning.fallbackModelRefs(), "learning.fallbackModelRefs");
        if (learning.idleGrace() != null) {
            duration(learning.idleGrace(), "learning.idleGrace");
        }
        if (learning.budgetTimezone() != null) {
            ZoneId.of(learning.budgetTimezone());
        }
        final var limits = learning.limits();
        if (limits != null) {
            positive(limits.maxAttempts(), "learning.limits.maxAttempts");
            positive(limits.maxInputTokens(), "learning.limits.maxInputTokens");
            positive(limits.maxOutputTokens(), "learning.limits.maxOutputTokens");
            positive(limits.maxDailyAttempts(), "learning.limits.maxDailyAttempts");
            positive(limits.maxDailyInputTokens(), "learning.limits.maxDailyInputTokens");
            positive(limits.maxDailyOutputTokens(), "learning.limits.maxDailyOutputTokens");
            positive(limits.maxScanBytes(), "learning.limits.maxScanBytes");
            if (limits.maxDailyMicros() != null && limits.maxDailyMicros() < 0) {
                throw invalid("learning.limits.maxDailyMicros must be nonnegative");
            }
            final var price = limits.priceUpperBound();
            if (price != null) {
                string(price.modelRef(), "learning.limits.priceUpperBound.modelRef");
                string(price.providerFingerprint(), "learning.limits.priceUpperBound.providerFingerprint");
                if (!"USD".equals(price.currency())
                        || price.maximumMicrosPerToken() == null
                        || price.maximumMicrosPerToken() < 0
                        || price.validUntil() == null) {
                    throw invalid("Price upper bound requires USD, a nonnegative finite rate and validUntil");
                }
                Instant.parse(price.validUntil());
            }
            if (limits.maxDuration() != null) {
                duration(limits.maxDuration(), "learning.limits.maxDuration");
            }
            if (limits.maxScanDuration() != null) {
                duration(limits.maxScanDuration(), "learning.limits.maxScanDuration");
            }
        }
        learning.sources().values().forEach(source -> {
            string(source.path(), "learning.sources.path");
            string(source.dataPolicy(), "learning.sources.dataPolicy");
            strings(source.projects(), "learning.sources.projects");
            strings(source.sessions(), "learning.sources.sessions");
        });
    }

    private void ceiling(final String age, final Duration maximum, final String message) {
        if (age != null && duration(age, "retention").compareTo(maximum) > 0) {
            throw invalid(message);
        }
    }

    private Duration duration(final String value, final String property) {
        final var duration = Duration.parse(value);
        if (duration.isZero() || duration.isNegative()) {
            throw invalid(property + " must be positive");
        }
        return duration;
    }

    private void positive(final Long value, final String property) {
        if (value != null && value < 1) {
            throw invalid(property + " must be positive");
        }
    }

    private void string(final String value, final String property) {
        if (value != null && value.isBlank()) {
            throw invalid(property + " must be a nonempty string");
        }
    }

    private void strings(final List<String> values, final String property) {
        if (values.size() > 256
                || values.stream().anyMatch(String::isBlank)
                || Set.copyOf(values).size() != values.size()) {
            throw invalid(property + " requires at most 256 distinct literal strings");
        }
    }

    private IllegalArgumentException invalid(final String message) {
        return new IllegalArgumentException(message);
    }
}
