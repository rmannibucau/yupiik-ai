/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BestieInvocationPolicyTest {
    @Test
    void ownerCommandsDefaultToInteractiveButServerDefaultsToUnattended() {
        assertTrue(resolve("bestie", "tui").interactive());
        assertTrue(resolve("bestie", "status").interactive());
        assertFalse(resolve("bestie", "serve").interactive());
        assertTrue(resolve("bestie", "serve", "--interactive", "true").interactive());
        assertFalse(resolve("bestie", "tui", "--interactive", "false").interactive());
        assertTrue(resolve("bestie", "tui", "--interactive=true").interactive());
        assertFalse(resolve("bestie", "tui", "--interactive=false").interactive());
    }

    @Test
    void workerCannotReenableInteractionAndEveryDescendantSuffixDisablesIt() {
        assertFalse(resolve("bestie", "worker").interactive());
        assertFalse(resolve("bestie", "worker", "--interactive", "true").interactive());
        assertFalse(resolve("bestie", "worker", "--interactive=true").interactive());
        for (final var command : List.of("worker", "serve", "learn")) {
            final var argv = new ArrayList<>(List.of("bestie", command));
            argv.addAll(BestieInvocationPolicy.unattendedArguments());
            assertFalse(BestieInvocationPolicy.resolve(argv).interactive());
        }
    }

    @Test
    void malformedMissingAndDuplicateValuesAreNotBooleanParseFalseOrLastWins() {
        for (final var tail : List.of(
                List.of("--interactive"),
                List.of("--interactive", "--help"),
                List.of("--interactive", "yes"),
                List.of("--interactive", "TRUE"),
                List.of("--interactive="),
                List.of("--interactive", " true"),
                List.of("--interactive", "true,false"),
                List.of("--interactive", "false", "--interactive", "true"),
                List.of("--interactive=false", "--interactive=false"))) {
            final var argv = new ArrayList<>(List.of("bestie", "worker"));
            argv.addAll(tail);
            assertThrows(IllegalArgumentException.class, () -> BestieInvocationPolicy.resolve(argv), argv.toString());
        }
    }

    @Test
    void delimiterAndOptionValuesAreNotPolicyOrWorkerIdentity() {
        assertTrue(resolve("bestie", "tui", "--", "--interactive", "false").interactive());
        assertFalse(resolve("bestie", "worker", "--", "--interactive", "true").interactive());
        assertTrue(resolve("bestie", "tui", "--label", "bestie", "worker").interactive());
        assertTrue(resolve("bestie", "tui", "--label=bestie", "worker").interactive());
        assertFalse(resolve("bestie", "--interactive", "true", "worker").interactive());
        assertFalse(resolve("--interactive", "true", "bestie", "worker").interactive());
    }

    @Test
    void resolutionIsASnapshotNotARetainedArgvOrMutableOverride() {
        final var argv = new ArrayList<>(List.of("bestie", "tui", "--interactive", "false"));
        final var policy = BestieInvocationPolicy.resolve(argv);
        argv.set(3, "true");
        assertFalse(policy.interactive());
        assertThrows(
                UnsupportedOperationException.class,
                () -> BestieInvocationPolicy.unattendedArguments().set(1, "true"));
    }

    private BestieInvocationPolicy resolve(final String... argv) {
        return BestieInvocationPolicy.resolve(List.of(argv));
    }
}
