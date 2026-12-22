/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitResourceReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding.InvocationIdentity;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.tools.custom.CustomToolDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LegacyOrphanObligationsTest {
    @Test
    void checksAccountingAndRunWideHttpsInTheHeldInspection(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var run = run(support, false);
            final var ledger = open(support, run);
            ledger.reserveRequest("reserve", run.id(), "request", 1, 1);
            assertEquals("request-accounting-unsettled", verify(home, support, run));

            ledger.settleRequest("settle", run.id(), "request", 1, 1);
            final var bytes = Files.readAllBytes(home.resolve("journal/journal.bin"));
            assertNull(verify(home, support, run));
            assertArrayEquals(bytes, Files.readAllBytes(home.resolve("journal/journal.bin")));

            final var pendingKind = "managed-https-run-pending-v1";
            final var drainedKind = "managed-https-drained-v1";
            final var entity = digest(pendingKind + "\n" + run.id());
            final var exact = digest("dispatch").getBytes(UTF_8);
            commit(support, "pending", pendingKind, entity, exact);
            assertEquals("https-drain-unverified", verify(home, support, run));
            commit(support, digest(drainedKind + "\npending"), drainedKind, entity, exact);
            assertNull(verify(home, support, run));
        }
    }

    @Test
    void legacyStagingRequiresPrivateEmptyDirectoriesButTrackedIntentRequiresReceipt(@TempDir final Path home)
            throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var run = run(support, true);
            open(support, run);
            final var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            final var root = Files.createDirectory(home.resolve("report-staging"), permissions);
            final var attempt =
                    Files.createDirectory(root.resolve("12345678-9abc-4def-8abc-123456789abc"), permissions);
            assertNull(verify(home, support, run));
            final var residue = Files.writeString(attempt.resolve("report.html"), "not removed by verification");
            assertEquals("report-staging-cleanup-unverified", verify(home, support, run));
            assertEquals("not removed by verification", Files.readString(residue));
            Files.delete(residue);

            final var fingerprint = BestieConfigurationFingerprint.digest(support.mapper(), run.spec());
            final var binding = digest(support.mapper()
                    .toString(List.of(
                            "report-staging-cleanup-v1",
                            run.id(),
                            run.generation(),
                            run.invocation(),
                            run.attempt(),
                            fingerprint)));
            final var intent = "report-staging-intent";
            final var cleanup = "report-staging-cleanup";
            commit(
                    support,
                    digest(intent + ":" + binding),
                    intent,
                    binding,
                    support.mapper().toBytes(Map.of("version", 1, "binding", binding)));
            assertEquals("report-staging-cleanup-unverified", verify(home, support, run));
            commit(
                    support,
                    digest(cleanup + ":" + binding),
                    cleanup,
                    binding,
                    support.mapper().toBytes(Map.of("version", 1, "binding", binding, "deleted", true)));
            assertNull(verify(home, support, run));
            Files.writeString(residue, "staging residue even with a receipt");
            assertEquals("report-staging-cleanup-unverified", verify(home, support, run));
        }
    }

    @Test
    void unrelatedGitControllerResourcesStillVetoAbandonment(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var run = run(support, false);
            open(support, run);
            final var other =
                    new InvocationIdentity("other-run", "other-attempt", 1, "old-boot", 124, run.processStart());
            commit(
                    support,
                    "other-open",
                    BestieGitResourceReceipt.KIND,
                    other.attempt(),
                    support.mapper().toBytes(new BestieGitResourceReceipt(1, other, false)));
            assertEquals("git-drain-unverified", verify(home, support, run));
            commit(
                    support,
                    "other-closed",
                    BestieGitResourceReceipt.KIND,
                    other.attempt(),
                    support.mapper().toBytes(new BestieGitResourceReceipt(1, other, true)));
            assertNull(verify(home, support, run));
        }
    }

    @Test
    void unclosedGitAndUnpairedCustomEvidenceVetoAbandonment(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var run = run(support, false);
            open(support, run);
            final var identity = new InvocationIdentity(
                    run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
            commit(
                    support,
                    "git-open",
                    BestieGitResourceReceipt.KIND,
                    run.attempt(),
                    support.mapper().toBytes(new BestieGitResourceReceipt(1, identity, false)));
            assertEquals("git-drain-unverified", verify(home, support, run));

            commit(
                    support,
                    "git-close",
                    BestieGitResourceReceipt.KIND,
                    run.attempt(),
                    support.mapper().toBytes(new BestieGitResourceReceipt(1, identity, true)));
            assertEquals("git-effects-unsettled", verify(home, support, run));

            final var fingerprint = BestieConfigurationFingerprint.digest(support.mapper(), run.spec());
            final var binding = digest(support.mapper()
                    .toString(List.of(
                            "custom-simple-json",
                            run.id(),
                            run.generation(),
                            run.invocation(),
                            run.attempt(),
                            fingerprint)));
            commit(support, "custom-launch", "custom-launch-intent", binding, new byte[] {1});
            assertEquals("custom-effect-history-unverified", verify(home, support, run));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void acceptsValidUnconfirmedCustomHistoryButNeverMalformedAcceptance(final int version, @TempDir final Path home)
            throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var selection = new BestieCustomTools.Selection(
                    List.of(new CustomToolDescriptor("custom", "Custom action", Map.of(), false, "v1")), "v1");
            final var run = run(
                    support,
                    false,
                    Map.of(BestieCustomTools.PIN, support.mapper().toString(selection)));
            open(support, run);
            final var binding = digest(support.mapper()
                    .toString(List.of(
                            "custom-simple-json",
                            run.id(),
                            run.generation(),
                            run.invocation(),
                            run.attempt(),
                            BestieConfigurationFingerprint.digest(support.mapper(), run.spec()))));
            final var invocation = digest("invocation");
            commit(
                    support,
                    invocation,
                    "custom-invocation",
                    binding,
                    support.mapper()
                            .toBytes(Map.of(
                                    "version",
                                    version,
                                    "binding",
                                    binding,
                                    "invocation",
                                    invocation,
                                    "consumed",
                                    true)));
            if (version == 2) {
                final var launch = "custom-launch-intent";
                commit(
                        support,
                        digest(launch + "|" + invocation),
                        launch,
                        binding,
                        support.mapper()
                                .toBytes(Map.of(
                                        "version",
                                        1,
                                        "binding",
                                        binding,
                                        "invocation",
                                        invocation,
                                        "launchIntent",
                                        true)));
            }
            assertNull(verify(home, support, run));
            final var acceptance = "custom-effect-acceptance";
            commit(
                    support,
                    digest(acceptance + "|" + invocation),
                    acceptance,
                    binding,
                    support.mapper()
                            .toBytes(Map.of(
                                    "version",
                                    1,
                                    "binding",
                                    binding,
                                    "invocation",
                                    invocation,
                                    "success",
                                    false,
                                    "accepted",
                                    true)));
            assertEquals("custom-effect-history-unverified", verify(home, support, run));
        }
    }

    private Run run(final ArtifactTestSupport support, final boolean reports) {
        return run(support, reports, Map.of());
    }

    private Run run(final ArtifactTestSupport support, final boolean reports, final Map<String, String> pins) {
        final var task = support.mapper()
                .fromString(TaskDefinition.class, "{\"name\":\"Task\",\"reports\":{\"enabled\":" + reports + "}}");
        final var now = support.clock().instant();
        final var expires = now.plusSeconds(60).toString();
        final var budget = new RunBudgetLedger.Limits(expires, 2, 2, 10, 10, 2);
        final var spec = new RunSpec(
                "task",
                "task-v1",
                "cfg-v1",
                task,
                Map.of(),
                pins,
                List.of("claim"),
                now.toString(),
                budget,
                "run",
                "prompt");
        return new Run(
                "run",
                spec,
                "manual",
                "intent",
                RunStatus.RECONCILIATION_REQUIRED,
                1,
                1,
                true,
                true,
                "attempt",
                "boot",
                123,
                now.toString(),
                expires,
                expires,
                null,
                null,
                Map.of(),
                "service-drain-termination-unconfirmed");
    }

    private RunBudgetLedger open(final ArtifactTestSupport support, final Run run) {
        final var ledger = new RunBudgetLedger(support.journal(), support.clock());
        ledger.open("budget", run.id(), run.spec().budget());
        ledger.beginInvocation("invocation", run.id());
        return ledger;
    }

    private String verify(final Path home, final ArtifactTestSupport support, final Run run) {
        return support.journal().inspect(observation -> {
            try {
                LegacyOrphanObligations.verify(home, support.mapper(), observation, run);
                return null;
            } catch (final IOException blocked) {
                return blocked.getMessage();
            }
        });
    }

    private void commit(
            final ArtifactTestSupport support,
            final String id,
            final String kind,
            final String entity,
            final byte[] bytes) {
        final var journal = support.journal();
        journal.commit(id, journal.snapshot().revision(), kind, entity, bytes);
    }

    private String digest(final String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
    }
}
