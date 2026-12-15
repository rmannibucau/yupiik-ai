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
package io.yupiik.ia.agent.github.model;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.json.JsonOthers;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent-produced result; semantic and head/diff validation remains host-owned. */
@JsonModel
public record AgentResult(
        @Property(documentation = "Structured result schema version.")
        BigDecimal schemaVersion,

        @Property(documentation = "Task correlation identifier.")
        String taskId,

        @Property(documentation = "Agent outcome summary.") String summary,

        @Property(documentation = "Failure explanation, when unsuccessful.")
        String failure,

        @Property(documentation = "Proposed pull request URL, independently verified by the host.")
        String prUrl,

        @Property(documentation = "Proposed native review pinned to a pull head.")
        Review review,

        @Property(documentation = "Credential-free solve changes pinned to a host-selected base.")
        StrictSolve strictSolve,

        @Property(documentation = "Agent-reported test evidence, never trusted as host validation.")
        List<String> tests,

        @Property(documentation = "Previously published native review identifier.")
        BigDecimal reviewId,

        @Property(documentation = "Advisory issue or Discussion assessment, validated before publication.")
        Assessment assessment,

        @Property(documentation = "Versioned linear replay proposal for an existing pull request fix.")
        Replay replay,

        @JsonOthers @Property(documentation = "Unknown agent evidence preserved for diagnostics.")
        Map<String, Object> evidence) {

    public AgentResult {
        evidence = snapshot(evidence);
        tests = tests == null ? null : List.copyOf(tests);
    }

    /** Source compatibility for callers which do not produce advisory assessments. */
    public AgentResult(
            final BigDecimal schemaVersion,
            final String taskId,
            final String summary,
            final String failure,
            final String prUrl,
            final Review review,
            final StrictSolve strictSolve,
            final List<String> tests,
            final BigDecimal reviewId,
            final Map<String, Object> evidence) {
        this(
                schemaVersion,
                taskId,
                summary,
                failure,
                prUrl,
                review,
                strictSolve,
                tests,
                reviewId,
                null,
                null,
                evidence);
    }

    public AgentResult(
            final BigDecimal schemaVersion,
            final String taskId,
            final String summary,
            final String failure,
            final String prUrl,
            final Review review,
            final StrictSolve strictSolve,
            final List<String> tests,
            final BigDecimal reviewId,
            final Assessment assessment,
            final Map<String, Object> evidence) {
        this(
                schemaVersion,
                taskId,
                summary,
                failure,
                prUrl,
                review,
                strictSolve,
                tests,
                reviewId,
                assessment,
                null,
                evidence);
    }

    @JsonModel
    public record Replay(
            @Property(documentation = "Replay manifest version, currently 1.")
            Integer version,

            @Property(documentation = "Original pinned PR head SHA.")
            String originalHead,

            @Property(documentation = "Task-scoped broker snapshot ID for the actual PR target.")
            String snapshot,

            @Property(documentation = "Every original PR commit in oldest-first order.")
            List<ReplayCommit> commits,

            @Property(documentation = "Optional test outcomes for the resulting checkout; absent means none reported.")
            List<ReviewCheck> tests) {
        public Replay {
            commits = reviewList(commits);
            tests = tests == null ? List.of() : reviewList(tests);
        }
    }

    @JsonModel
    public record ReplayCommit(
            @Property(documentation = "Original commit SHA.")
            String original,

            @Property(documentation = "Replayed commit subject.")
            String title,

            @Property(documentation = "Expected tree SHA of the replayed commit.")
            String tree,

            @Property(documentation = "Complete regular file changes relative to the preceding replay tree.")
            List<Change> changes) {
        public ReplayCommit {
            changes = reviewList(changes);
        }
    }

    @JsonModel
    public record Assessment(
            @Property(
                    documentation =
                            "Recommendation: proceed, proceed_with_conditions, reconsider or clarification_needed.")
            String recommendation,

            @Property(documentation = "Advisory assessment Markdown, required and bounded by the renderer.")
            String assessment,

            @Property(documentation = "Optional bounded concerns.")
            List<String> concerns,

            @Property(documentation = "Optional bounded suggested approach steps.")
            List<String> suggestedApproach,

            @Property(documentation = "Optional bounded acceptance criteria.")
            List<String> acceptanceCriteria,

            @Property(documentation = "Optional bounded open questions.")
            List<String> openQuestions) {
        public Assessment {
            concerns = assessmentList(concerns);
            suggestedApproach = assessmentList(suggestedApproach);
            acceptanceCriteria = assessmentList(acceptanceCriteria);
            openQuestions = assessmentList(openQuestions);
        }

        private static List<String> assessmentList(final List<String> values) {
            // Keep malformed entries for renderer validation rather than failing during JSON decoding.
            return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
        }
    }

    private static Map<String, Object> snapshot(final Map<String, Object> values) {
        if (values == null) {
            return null;
        }
        final var copy = values.entrySet().stream()
                .collect(
                        LinkedHashMap<String, Object>::new,
                        (collected, entry) -> collected.put(entry.getKey(), snapshotValue(entry.getValue())),
                        Map::putAll);
        return Collections.unmodifiableMap(copy);
    }

    private static Object snapshotValue(final Object value) {
        if (value instanceof Map<?, ?> values) {
            final var copy = values.entrySet().stream()
                    .collect(
                            LinkedHashMap<String, Object>::new,
                            (collected, entry) ->
                                    collected.put((String) entry.getKey(), snapshotValue(entry.getValue())),
                            Map::putAll);
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> values) {
            return values.stream().map(AgentResult::snapshotValue).toList();
        }
        return value;
    }

    @JsonModel
    public record Review(
            @Property(documentation = "Pull request head SHA used during analysis.")
            String headSha,

            @Property(documentation = "Required substantive conclusion, qualified by the inspection scope.")
            String conclusion,

            @Property(documentation = "Required nonempty static inspections with concrete conclusions and evidence.")
            List<Inspection> inspections,

            @Property(documentation = "Required structured checks; empty means no commands were executed.")
            List<ReviewCheck> checks,

            @Property(
                    documentation =
                            "Required explicit gaps and their unverified consequences; may be empty only when none are reported.")
            List<String> limitations,

            @Property(
                    documentation = "Required proposed inline findings, each validated against the diff; may be empty.")
            List<Finding> comments,

            @JsonOthers @Property(documentation = "Unknown review fields are rejected, including obsolete body fields.")
            Map<String, Object> unknown) {
        public Review {
            inspections = reviewList(inspections);
            checks = reviewList(checks);
            limitations = reviewList(limitations);
            comments = reviewList(comments);
            unknown = snapshot(unknown);
        }
    }

    @JsonModel
    public record Inspection(
            @Property(documentation = "Concrete review question, not an activity label.")
            String question,

            @Property(
                    documentation =
                            "Required nonempty inspected repository references; these are agent-reported, not proof of access.")
            List<ReviewReference> references,

            @Property(documentation = "What the inspection established within its scope.")
            String conclusion,

            @Property(documentation = "Specific supporting code/configuration facts, not a completion status.")
            String evidence) {
        public Inspection {
            references = reviewList(references);
        }
    }

    @JsonModel
    public record ReviewReference(
            @Property(documentation = "Canonical repository-relative file path, without traversal or a URL.")
            String path,

            @Property(documentation = "Optional inspected symbol within that file.")
            String symbol) {}

    @JsonModel
    public record ReviewCheck(
            @Property(documentation = "Concrete check name.")
            String name,

            @Property(documentation = "Exact command; required for passed/failed checks.")
            String command,

            @Property(documentation = "Repository-relative working directory, or '.', required for executed checks.")
            String workingDirectory,

            @Property(
                    documentation =
                            "Exactly passed, failed, skipped or blocked. Blocked means execution could not start.")
            String status,

            @Property(
                    documentation = "Observed result details; required for passed/failed, absent for skipped/blocked.")
            String outcome,

            @Property(
                    documentation =
                            "Specific blocker or skip reason; required for skipped/blocked, absent for passed/failed.")
            String reason) {}

    private static <T> List<T> reviewList(final List<T> values) {
        // Preserve malformed entries for bounded host validation and task diagnostics.
        return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
    }

    @JsonModel
    public record Finding(
            @Property(documentation = "Exact changed file path.")
            String path,

            @Property(documentation = "Diff side: LEFT or RIGHT.")
            String side,

            @Property(documentation = "Proposed integral diff line, validated before publication.")
            BigDecimal line,

            @Property(documentation = "Finding Markdown body.")
            String body) {}

    @JsonModel
    public record StrictSolve(
            @Property(documentation = "Host-selected upstream base SHA.")
            String baseSha,

            @Property(documentation = "Pull request title.") String title,

            @Property(documentation = "Pull request Markdown body.")
            String body,

            @Property(documentation = "Proposed file changes, bounded and validated by the host.")
            List<Change> changes) {
        public StrictSolve {
            changes = changes == null ? null : List.copyOf(changes);
        }
    }

    @JsonModel
    public record Change(
            @Property(documentation = "Repository-relative regular file path.")
            String path,

            @Property(documentation = "Canonical base64 contents, empty for deletion.")
            String content,

            @Property(documentation = "Explicit deletion flag; absence is invalid.")
            Boolean delete,

            @JsonOthers
            @Property(documentation = "Unknown change attributes are retained so validation can reject them.")
            Map<String, Object> unknown) {
        public Change {
            unknown = snapshot(unknown);
        }
    }
}
