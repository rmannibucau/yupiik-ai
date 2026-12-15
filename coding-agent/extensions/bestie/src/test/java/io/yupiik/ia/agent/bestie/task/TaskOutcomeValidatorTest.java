/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class TaskOutcomeValidatorTest {
    private final TaskOutcomeValidator validator = new TaskOutcomeValidator();
    private final Instant now = Instant.parse("2026-11-26T10:00:00Z");
    private final TaskDefinition.Continuation continuation = new TaskDefinition.Continuation(4L, "PT1M", "PT5M");

    @Test
    void waitingIsOnlyValidatedIntentAndRespectsMinimumDelayAndExpiry() {
        final var waiting = waiting("2026-11-26T10:00:01Z");
        final var result = validator.validate(waiting, context(true, 1, true, 65536, blobs()));
        assertEquals("2026-11-26T10:01:00Z", result.nextEligible());
        assertSame(waiting, result.outcome());
        final var later = validator.validate(waiting("2026-11-26T10:05:00Z"), context(true, 1, true, 65536, blobs()));
        assertEquals("2026-11-26T10:05:00Z", later.nextEligible());
        for (final var timestamp :
                List.of("", "tomorrow", "2026-11-26T10:00:00Z", "2026-11-26T09:59:59Z", "2026-11-26T11:00:00+01:00")) {
            assertCode(
                    "invalid-definition",
                    () -> validator.validate(waiting(timestamp), context(true, 1, true, 65536, blobs())));
        }
        assertDenial(
                ControllerBudgetDenial.NEXT_EVALUATION_EXPIRED,
                () -> validator.validate(waiting("2026-11-26T11:00:00Z"), context(true, 1, true, 65536, blobs())));
        assertCode("invalid-definition", () -> validator.validate(waiting, context(false, 1, true, 65536, blobs())));
        final var nearExpiry = new TaskOutcomeValidator.Context(
                "run", true, now, now.plusSeconds(30), continuation, 1, true, 65536, 65536, blobs());
        assertDenial(ControllerBudgetDenial.MINIMUM_DELAY_EXPIRED, () -> validator.validate(waiting, nearExpiry));
    }

    @Test
    void exhaustedWaitingAndBlockedFailButLastSlotCompletionIsValid() {
        assertDenial(
                ControllerBudgetDenial.INVOCATION_LIMIT,
                () -> validator.validate(waiting("2026-11-26T10:05:00Z"), context(true, 4, true, 1, blobs())));
        assertDenial(
                ControllerBudgetDenial.BUDGET_EXHAUSTED,
                () -> validator.validate(waiting("2026-11-26T10:05:00Z"), context(true, 1, false, 1, blobs())));
        final var blocked = new TaskOutcome(
                TaskOutcome.Status.BLOCKED,
                "Needs owner input",
                List.of(),
                List.of(),
                "checkpoint",
                "External blocker",
                null);
        assertDenial(
                ControllerBudgetDenial.INVOCATION_LIMIT,
                () -> validator.validate(blocked, context(true, 4, true, 1, blobs())));
        assertNull(
                validator.validate(blocked, context(true, 1, true, 1, blobs())).nextEligible());
        for (final var status : List.of(TaskOutcome.Status.COMPLETED, TaskOutcome.Status.FAILED)) {
            final var outcome = new TaskOutcome(
                    status,
                    "Scope ended",
                    List.of("artifact"),
                    List.of(new TaskOutcome.Evidence("artifact", "agent-reported; not authoritative effect evidence")),
                    null,
                    null,
                    null);
            assertNull(validator
                    .validate(outcome, context(true, 4, false, 1, blobs()))
                    .nextEligible());
        }
        final var expired =
                new TaskOutcomeValidator.Context("run", true, now, now, continuation, 1, true, 1, 65536, blobs());
        assertDenial(ControllerBudgetDenial.LIFETIME_EXPIRED, () -> validator.validate(blocked, expired));
        final var disabled = new TaskOutcomeValidator.Context(
                "run", true, now, now.plusSeconds(3600), null, 1, true, 1, 65536, blobs());
        assertCode("invalid-definition", () -> validator.validate(waiting("2026-11-26T10:05:00Z"), disabled));
        assertDenial(ControllerBudgetDenial.CONTINUATION_DISABLED, () -> validator.validate(blocked, disabled));
    }

    @Test
    void preservesControllerBudgetClassificationAndDecodesOnlyAllowlistedRetainedCodes() {
        for (final var denial : List.of(
                ControllerBudgetDenial.REQUEST_LIMIT,
                ControllerBudgetDenial.TOKEN_LIMIT,
                ControllerBudgetDenial.OBSERVED_TOKEN_TARGET)) {
            final var context = new TaskOutcomeValidator.Context(
                    "run", true, now, now.plusSeconds(3600), continuation, 1, denial, 1, 65536, blobs());
            assertDenial(denial, () -> validator.validate(waiting("2026-11-26T10:05:00Z"), context));
            assertSame(denial, ControllerBudgetDenial.fromCode(denial.code()));
        }
        assertSame(ControllerBudgetDenial.BUDGET_EXHAUSTED, ControllerBudgetDenial.fromCode("budget-exhausted"));
        assertSame(ControllerBudgetDenial.EXPIRED, ControllerBudgetDenial.fromCode("expired"));
        assertNull(ControllerBudgetDenial.fromCode("budget-exhausted: provider text"));
        assertNull(ControllerBudgetDenial.fromCode(null));
    }

    private void assertDenial(final ControllerBudgetDenial expected, final Executable action) {
        final var failure = assertThrows(TaskOutcomeValidator.BudgetDenied.class, action);
        assertSame(expected, failure.denial());
        assertEquals(expected.legacyCode(), failure.code());
    }

    @Test
    void referencesAreOpaqueOwnedAndOfTheCorrectKind() {
        for (final var reference : List.of("../checkpoint", "other", "artifact")) {
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.WAITING,
                    "Summary",
                    List.of(),
                    List.of(),
                    reference,
                    "Wait",
                    "2026-11-26T10:05:00Z");
            assertCode("invalid-definition", () -> validator.validate(outcome, context(true, 1, true, 1, blobs())));
        }
        final var other = new HashMap<>(blobs());
        other.put("checkpoint", new TaskOutcomeValidator.Blob("other-run", "checkpoint", 1, 1, 0));
        assertCode(
                "invalid-definition",
                () -> validator.validate(waiting("2026-11-26T10:05:00Z"), context(true, 1, true, 1, other)));
        final var missingEvidence = new TaskOutcome(
                TaskOutcome.Status.COMPLETED,
                "Summary",
                List.of(),
                List.of(new TaskOutcome.Evidence("missing", "agent report")),
                null,
                null,
                null);
        assertCode("invalid-definition", () -> validator.validate(missingEvidence, context(true, 1, true, 1, blobs())));
        final var wrongTimeField = new TaskOutcome(
                TaskOutcome.Status.COMPLETED, "Summary", List.of(), List.of(), null, null, "2026-11-26T10:05:00Z");
        assertCode("invalid-definition", () -> validator.validate(wrongTimeField, context(true, 1, true, 1, blobs())));
    }

    @Test
    void utf8OutputAndCheckpointEnvelopeBoundsAreInclusiveAndOwnedCollectionsAreImmutable() {
        final var summary = "é".repeat(8192);
        final var artifacts = new ArrayList<>(List.of("artifact"));
        final var evidence = new ArrayList<>(List.of(new TaskOutcome.Evidence("artifact", "agent evidence")));
        final var outcome =
                new TaskOutcome(TaskOutcome.Status.COMPLETED, summary, artifacts, evidence, "checkpoint", null, null);
        artifacts.clear();
        evidence.clear();
        assertEquals(1, outcome.artifacts().size());
        assertEquals(1, outcome.evidence().size());
        assertDoesNotThrow(() -> validator.validate(outcome, context(true, 1, true, 65536, blobs())));
        assertCode("invalid-definition", () -> validator.validate(outcome, context(true, 1, true, 65537, blobs())));
        assertThrows(
                UnsupportedOperationException.class, () -> outcome.artifacts().clear());
        final var oversized =
                new TaskOutcome(TaskOutcome.Status.COMPLETED, summary + "a", List.of(), List.of(), null, null, null);
        assertCode("invalid-definition", () -> validator.validate(oversized, context(true, 1, true, 1, blobs())));
        for (final var blob : List.of(
                new TaskOutcomeValidator.Blob("run", "checkpoint", 65537, 16384, 256),
                new TaskOutcomeValidator.Blob("run", "checkpoint", 65536, 16385, 256),
                new TaskOutcomeValidator.Blob("run", "checkpoint", 65536, 16384, 257))) {
            final var bad = new HashMap<>(blobs());
            bad.put("checkpoint", blob);
            assertCode("invalid-definition", () -> validator.validate(outcome, context(true, 1, true, 1, bad)));
        }
        final var refs = new ArrayList<String>();
        final var owned = new HashMap<>(blobs());
        for (int i = 0; i < 256; i++) {
            refs.add("a" + i);
            owned.put("a" + i, new TaskOutcomeValidator.Blob("run", "artifact", 1, 0, 0));
        }
        assertDoesNotThrow(() -> validator.validate(
                new TaskOutcome(TaskOutcome.Status.COMPLETED, "Summary", refs, List.of(), null, null, null),
                context(true, 1, true, 1, owned)));
        refs.add("extra");
        assertCode(
                "invalid-definition",
                () -> validator.validate(
                        new TaskOutcome(TaskOutcome.Status.COMPLETED, "Summary", refs, List.of(), null, null, null),
                        context(true, 1, true, 1, owned)));
    }

    private TaskOutcome waiting(final String time) {
        return new TaskOutcome(
                TaskOutcome.Status.WAITING,
                "Awaiting feedback",
                List.of("artifact"),
                List.of(new TaskOutcome.Evidence("artifact", "agent-reported")),
                "checkpoint",
                "Wait for feedback",
                time);
    }

    private Map<String, TaskOutcomeValidator.Blob> blobs() {
        return Map.of(
                "checkpoint",
                new TaskOutcomeValidator.Blob("run", "checkpoint", 65536, 16384, 256),
                "artifact",
                new TaskOutcomeValidator.Blob("run", "artifact", 1, 0, 0));
    }

    private TaskOutcomeValidator.Context context(
            final boolean root,
            final long reserved,
            final boolean budget,
            final long bytes,
            final Map<String, TaskOutcomeValidator.Blob> blobs) {
        return new TaskOutcomeValidator.Context(
                "run", root, now, now.plusSeconds(3600), continuation, reserved, budget, bytes, 65536, blobs);
    }

    private void assertCode(final String code, final Runnable action) {
        assertEquals(
                code,
                assertThrows(TaskValidationService.ValidationException.class, action::run)
                        .code());
    }
}
