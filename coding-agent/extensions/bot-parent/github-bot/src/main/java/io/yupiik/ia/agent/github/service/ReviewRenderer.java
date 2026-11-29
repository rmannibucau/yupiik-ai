/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.github.service;

import io.yupiik.ia.agent.github.configuration.ReviewPresentationConfiguration;
import io.yupiik.ia.agent.github.execution.BotTemplates;
import io.yupiik.ia.agent.github.model.AgentResult;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Bounded review reporting; agent Markdown is template data, never template source or host evidence. */
public final class ReviewRenderer {
    private final BotTemplates templates;

    public ReviewRenderer(final ReviewPresentationConfiguration configuration) {
        templates = new BotTemplates(Map.of(
                "report", configuration.reportTemplate(),
                "finding", configuration.findingTemplate()));
    }

    /** Render findings in the report only when they have not been posted as native comments. */
    public String render(final AgentResult result, final boolean nativeCommentsPosted) {
        final var review = result.review();
        validate(review);
        if (result.reviewId() != null) {
            throw new IllegalArgumentException("Reviews must use the structured report contract");
        }
        final var proposed = review.comments();
        final var findings = new ArrayList<Map<String, Object>>(proposed.size());
        for (int i = 0; i < proposed.size(); i++) {
            findings.add(findingModel(proposed.get(i), i + 1));
        }
        final var body = templates.render(
                "report",
                Map.of(
                        "conclusion",
                        review.conclusion(),
                        "inspections",
                        review.inspections().stream()
                                .map(inspection -> Map.of(
                                        "question", inspection.question(),
                                        "conclusion", inspection.conclusion(),
                                        "evidence", inspection.evidence(),
                                        "references",
                                                inspection.references().stream()
                                                        .map(reference -> Map.of(
                                                                "path",
                                                                reference.path(),
                                                                "symbol",
                                                                reference.symbol() == null ? "" : reference.symbol()))
                                                        .toList()))
                                .toList(),
                        "checks",
                        review.checks().stream()
                                .map(check -> Map.of(
                                        "name",
                                        check.name(),
                                        "command",
                                        orEmpty(check.command()),
                                        "workingDirectory",
                                        orEmpty(check.workingDirectory()),
                                        "status",
                                        check.status(),
                                        "outcome",
                                        orEmpty(check.outcome()),
                                        "reason",
                                        orEmpty(check.reason())))
                                .toList(),
                        "limitations",
                        review.limitations(),
                        "executedChecks",
                        review.checks().stream().anyMatch(check -> executed(check.status())),
                        "findings",
                        findings,
                        "findingCount",
                        findings.size(),
                        "nativeCommentsPosted",
                        nativeCommentsPosted));
        if (body.length() > 30000) {
            throw new IllegalArgumentException("Review report too large; nothing published");
        }
        return body;
    }

    private void validate(final AgentResult.Review review) {
        if (review == null || (review.unknown() != null && !review.unknown().isEmpty())) {
            throw new IllegalArgumentException("Missing review report or unsupported review fields");
        }
        text(review.headSha(), 200);
        text(review.conclusion(), 4000);
        entries(review.inspections(), 1, 32);
        for (final var inspection : review.inspections()) {
            text(inspection.question(), 2000);
            text(inspection.conclusion(), 2000);
            text(inspection.evidence(), 2000);
            entries(inspection.references(), 1, 16);
            for (final var reference : inspection.references()) {
                path(reference.path(), false);
                if (reference.symbol() != null) {
                    text(reference.symbol(), 2000);
                }
            }
        }
        entries(review.checks(), 0, 32);
        for (final var check : review.checks()) {
            text(check.name(), 2000);
            if (check.status() == null
                    || !Set.of("passed", "failed", "skipped", "blocked").contains(check.status())) {
                throw new IllegalArgumentException("Invalid review check status");
            }
            if (executed(check.status())) {
                text(check.command(), 2000);
                path(check.workingDirectory(), true);
                text(check.outcome(), 2000);
                if (check.reason() != null) {
                    throw new IllegalArgumentException(
                            "Executed review checks must report an outcome, not a skip reason");
                }
            } else {
                text(check.reason(), 2000);
                if (check.outcome() != null) {
                    throw new IllegalArgumentException("Unexecuted review checks cannot report an outcome");
                }
                if (check.command() != null) {
                    text(check.command(), 2000);
                }
                if (check.workingDirectory() != null) {
                    path(check.workingDirectory(), true);
                }
            }
        }
        entries(review.limitations(), 0, 32);
        for (final var limitation : review.limitations()) {
            text(limitation, 2000);
        }
        if (review.checks().stream().noneMatch(check -> executed(check.status()))
                && review.limitations().isEmpty()) {
            throw new IllegalArgumentException("Static-only review must explain its execution limitations");
        }
        entries(review.comments(), 0, 30);
        for (final var finding : review.comments()) {
            path(finding.path(), false);
            text(finding.body(), 10000);
            if (finding.side() == null
                    || !Set.of("LEFT", "RIGHT").contains(finding.side())
                    || finding.line() == null
                    || finding.line().signum() <= 0
                    || finding.line()
                                    .compareTo(BigDecimal.valueOf(finding.line().intValue()))
                            != 0) {
                throw new IllegalArgumentException("Invalid review finding location");
            }
        }
    }

    private void text(final String value, final int limit) {
        if (value == null || value.isBlank() || value.length() > limit) {
            throw new IllegalArgumentException("Missing or oversized review report text");
        }
    }

    private void entries(final List<?> values, final int minimum, final int maximum) {
        if (values == null
                || values.size() < minimum
                || values.size() > maximum
                || values.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Missing, null or oversized review report entries");
        }
    }

    private void path(final String value, final boolean directory) {
        text(value, 2000);
        if (directory && ".".equals(value)) {
            return;
        }
        if (value.startsWith("/")
                || value.contains("\\")
                || value.contains(":")
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid repository-relative review path");
        }
        for (final var segment : value.split("/", -1)) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment) || ".git".equalsIgnoreCase(segment)) {
                throw new IllegalArgumentException("Invalid repository-relative review path");
            }
        }
    }

    private boolean executed(final String status) {
        return "passed".equals(status) || "failed".equals(status);
    }

    private String orEmpty(final String value) {
        return value == null ? "" : value;
    }

    public String renderFinding(final AgentResult.Finding finding, final int number) {
        return templates.render("finding", findingModel(finding, number));
    }

    private Map<String, Object> findingModel(final AgentResult.Finding finding, final int number) {
        return Map.of(
                "number", number,
                "path", finding.path() == null ? "" : finding.path(),
                "side", finding.side() == null ? "" : finding.side(),
                "line", finding.line() == null ? "" : finding.line().toPlainString(),
                "body", finding.body() == null ? "" : finding.body());
    }
}
