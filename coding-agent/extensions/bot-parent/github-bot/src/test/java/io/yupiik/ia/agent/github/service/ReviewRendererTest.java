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

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.github.configuration.ReviewPresentationConfiguration;
import io.yupiik.ia.agent.github.model.AgentResult;
import io.yupiik.ia.agent.github.support.GithubConfigurationTestModule;
import io.yupiik.ia.agent.github.support.TaskFixtures;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ReviewRendererTest {
    @Nested
    @FusionSupport(modules = GithubConfigurationTestModule.class)
    class Defaults {
        @Fusion
        private ReviewPresentationConfiguration presentation;

        @Test
        void fallbackIncludesEveryFindingButNativeReportDoesNotDuplicateInlineBodies() {
            final var renderer = new ReviewRenderer(presentation);
            final var findings = List.of(
                    new AgentResult.Finding("src/A.java", "LEFT", BigDecimal.TEN, "First **defect** & <T> {{summary}}"),
                    new AgentResult.Finding("src/B.java", "RIGHT", BigDecimal.ONE, "Second defect: `a < b`"));
            final var tests = List.of("runtime compatibility unverified", "integration tests not run");
            final var result = result("Review summary", findings, tests);
            final var fallback = renderer.render(result, false);
            assertTrue(fallback.contains("### 1. `src/A.java:10` (LEFT)"));
            assertTrue(fallback.contains("### 2. `src/B.java:1` (RIGHT)"));
            assertTrue(fallback.contains("First **defect** & <T> {{summary}}\n\n### 2."), fallback);
            assertTrue(
                    fallback.contains("\n- runtime compatibility unverified\n- integration tests not run"), fallback);
            final var nativeReport = renderer.render(result, true);
            assertTrue(nativeReport.contains("2 finding(s) posted as inline review comments."));
            for (int i = 0; i < findings.size(); i++) {
                final var finding = findings.get(i);
                assertEquals(1, occurrences(fallback, finding.body()));
                assertFalse(nativeReport.contains(finding.body()));
                assertEquals(1, occurrences(renderer.renderFinding(finding, i + 1), finding.body()));
            }
            for (final var test : tests) {
                assertEquals(1, occurrences(fallback, test));
                assertEquals(1, occurrences(nativeReport, test));
            }
            assertFalse(fallback.contains("passed"));
            assertFalse(fallback.contains("&amp;"));
            assertFalse(fallback.contains("&lt;"));
        }

        @Test
        void absentReviewIsRejectedButStaticOnlyReviewExplainsScopeAndGaps() {
            final var renderer = new ReviewRenderer(presentation);
            final var result = new AgentResult(null, null, null, null, null, null, null, List.of(), null, null);
            for (final var nativeCommentsPosted : List.of(false, true)) {
                assertThrows(IllegalArgumentException.class, () -> renderer.render(result, nativeCommentsPosted));
                final var report = renderer.render(
                        result(
                                "No actionable issue in the inspected launcher path.",
                                List.of(),
                                List.of("No execution environment; runtime behavior unverified.")),
                        nativeCommentsPosted);
                assertTrue(report.contains("No actionable issue in the inspected launcher path."));
                assertTrue(report.contains("No inline findings were reported within the stated inspection scope"));
                assertTrue(report.contains("No commands were executed."));
                assertTrue(report.contains("not an approval or proof"));
                assertTrue(report.contains("App#main"));
                assertTrue(report.contains("runtime behavior unverified"));
                assertFalse(report.contains("posted as inline"));
                assertFalse(report.contains("passed"));
            }
        }

        @Test
        void structuredChecksDistinguishExecutionFromSkippedOrBlockedWork() {
            final var review =
                    new LinkedHashMap<>(TaskFixtures.review("Static checks found no new launcher defect.", List.of()));
            review.put(
                    "checks",
                    List.of(
                            Map.of(
                                    "name",
                                    "Unit tests",
                                    "status",
                                    "passed",
                                    "command",
                                    "mvn test",
                                    "workingDirectory",
                                    "module",
                                    "outcome",
                                    "Tests run: 12, Failures: 0, Errors: 0"),
                            Map.of(
                                    "name",
                                    "Package",
                                    "status",
                                    "failed",
                                    "command",
                                    "mvn package",
                                    "workingDirectory",
                                    ".",
                                    "outcome",
                                    "Compiler reported missing Launcher symbol"),
                            Map.of(
                                    "name",
                                    "End to end",
                                    "status",
                                    "skipped",
                                    "reason",
                                    "Package failed; deployed behavior remains unverified"),
                            Map.of(
                                    "name",
                                    "Native build",
                                    "status",
                                    "blocked",
                                    "command",
                                    "native-image --version",
                                    "reason",
                                    "Executable not installed; native build not started")));
            final var report =
                    new ReviewRenderer(presentation).render(TaskFixtures.result(Map.of("review", review)), false);
            for (final var status : List.of("passed", "failed", "skipped", "blocked")) {
                assertTrue(report.contains(": " + status), report);
            }
            assertTrue(report.contains("`mvn test` (directory: `module`)"), report);
            assertTrue(report.contains("Tests run: 12, Failures: 0, Errors: 0"), report);
            assertFalse(report.contains("No commands were executed."));
            assertTrue(report.contains("not independently verified by the host"));
        }

        @Test
        void rejectsMissingNullUnboundedAndInconsistentReportFields() {
            final var renderer = new ReviewRenderer(presentation);
            for (final var field :
                    List.of("headSha", "conclusion", "inspections", "checks", "limitations", "comments")) {
                final var review = new LinkedHashMap<>(TaskFixtures.review("Scoped conclusion", List.of()));
                review.remove(field);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> renderer.render(TaskFixtures.result(Map.of("review", review)), false),
                        field);
            }
            for (final var invalidInspections : List.of(
                    List.of(),
                    Arrays.asList((Object) null),
                    Collections.nCopies(33, Map.of()),
                    List.of(Map.of(
                            "question",
                            "completed",
                            "conclusion",
                            "completed",
                            "references",
                            List.of(Map.of("path", "pom.xml")))))) {
                final var review = new LinkedHashMap<>(TaskFixtures.review("Scoped conclusion", List.of()));
                review.put("inspections", invalidInspections);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> renderer.render(TaskFixtures.result(Map.of("review", review)), false));
            }
            for (final var check : List.of(
                    Map.of("name", "Tests", "status", "completed"),
                    Map.of("name", "Tests", "status", "passed", "outcome", "12 passed"),
                    Map.of("name", "Tests", "status", "failed", "command", "mvn test", "workingDirectory", "."),
                    Map.of(
                            "name",
                            "Tests",
                            "status",
                            "passed",
                            "command",
                            "mvn test",
                            "workingDirectory",
                            ".",
                            "outcome",
                            "12 passed",
                            "reason",
                            "No tools"),
                    Map.of("name", "Tests", "status", "skipped"),
                    Map.of("name", "Tests", "status", "blocked", "reason", "No JDK", "outcome", "passed"))) {
                final var review = new LinkedHashMap<>(TaskFixtures.review("Scoped conclusion", List.of()));
                review.put("checks", List.of(check));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> renderer.render(TaskFixtures.result(Map.of("review", review)), false),
                        check.toString());
            }
            for (final var updates : List.of(
                    Map.of("conclusion", " "),
                    Map.of("conclusion", "x".repeat(4001)),
                    Map.of("checks", Collections.nCopies(33, Map.of())),
                    Map.of("checks", Arrays.asList((Object) null)),
                    Map.of("limitations", List.of()),
                    Map.of("limitations", List.of(" ")),
                    Map.of("limitations", List.of("x".repeat(2001))),
                    Map.of("limitations", Collections.nCopies(33, "gap")),
                    Map.of("comments", Arrays.asList((Object) null)))) {
                final var review = new LinkedHashMap<>(TaskFixtures.review("Scoped conclusion", List.of()));
                review.putAll(updates);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> renderer.render(TaskFixtures.result(Map.of("review", review)), false));
            }
        }

        @Test
        void repositoryReferencesRejectUrlsTraversalAndMalformedPaths() {
            for (final var path : List.of(
                    "../pom.xml",
                    "/etc/passwd",
                    "https://example.test/pom.xml",
                    "a//b",
                    "a/./b",
                    "a\\b",
                    ".git/config",
                    "a\nb")) {
                final var review = new LinkedHashMap<>(TaskFixtures.review("Scoped conclusion", List.of()));
                review.put(
                        "inspections",
                        List.of(Map.of(
                                "question",
                                "Does the entry point exist?",
                                "conclusion",
                                "A main method is present",
                                "evidence",
                                "App declares public static void main",
                                "references",
                                List.of(Map.of("path", path)))));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new ReviewRenderer(presentation)
                                .render(TaskFixtures.result(Map.of("review", review)), false),
                        path);
            }
        }
    }

    @Nested
    @FusionSupport(modules = CustomModule.class)
    class Custom {
        @Fusion
        private ReviewPresentationConfiguration presentation;

        @Test
        void customReportReceivesExplicitFindingModelAndNeverReinterpretsData() {
            final var renderer = new ReviewRenderer(presentation);
            final var literal = "{{summary}} & <code> **literal**";
            final var finding = new AgentResult.Finding("{{path}}.java", "RIGHT", BigDecimal.ONE, literal);
            final var result = result(literal, List.of(finding), List.of("{{tests}} not run"));
            assertEquals(
                    literal + "\n1 {{path}}.java:1 RIGHT " + literal + "\n1 false {{tests}} not run",
                    renderer.render(result, false));
            assertEquals("1 " + literal, renderer.renderFinding(finding, 1));
        }
    }

    public static class CustomModule extends GithubConfigurationTestModule {
        public CustomModule() {
            super(Map.of(
                    "github.review.presentation.reportTemplate",
                    "{{{conclusion}}}\n{{#each findings}}{{number}} {{{path}}}:{{line}} {{side}} {{{body}}}{{/each}}\n"
                            + "{{findingCount}} {{nativeCommentsPosted}} {{#each limitations}}{{{this}}}{{/each}}",
                    "github.review.presentation.findingTemplate",
                    "{{number}} {{{body}}}"));
        }
    }

    private AgentResult result(
            final String summary, final List<AgentResult.Finding> findings, final List<String> tests) {
        final var review = new LinkedHashMap<>(TaskFixtures.review(summary, findings));
        review.put("limitations", tests);
        return TaskFixtures.result(
                Map.of("summary", "unused fallback", "review", review, "tests", List.of("unused top-level tests")));
    }

    private int occurrences(final String value, final String token) {
        return (value.length() - value.replace(token, "").length()) / token.length();
    }
}
