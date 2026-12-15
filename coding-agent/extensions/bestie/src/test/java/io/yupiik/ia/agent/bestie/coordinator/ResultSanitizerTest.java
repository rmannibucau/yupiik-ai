/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.WellKnownPrefixesSecretMatcher;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResultSanitizerTest {
    @Test
    void irreversiblyRedactsResultsEvidenceAndCheckpointsWithoutChangingAuthorityOrIdentities() {
        final var token = "sk-" + "a".repeat(32);
        final var text = "Known exact-secret, Bearer transient-value, https://owner:password@example.test, " + token
                + ", "
                + String.join(
                        "\n", "-----BEGIN " + "PRIVATE KEY-----", "not-a-real-key", "-----END " + "PRIVATE KEY-----")
                + "\u001b";
        final var outcome = new TaskOutcome(
                TaskOutcome.Status.WAITING,
                text,
                List.of("artifact"),
                List.of(new TaskOutcome.Evidence("artifact", text)),
                "checkpoint",
                text,
                "2026-11-26T20:00:00Z");
        final var registry = new SecretRegistry(
                null, List.of(new WellKnownPrefixesSecretMatcher()), null, List.of(() -> List.of("exact-secret")));
        final var sanitizer = new ResultSanitizer(new PersistentContentSecrets(registry));
        final var sanitized =
                sanitizer.sanitize(new WorkerProtocol.Completion(outcome, Map.of("checkpoint", text), true, false));
        for (final var value : List.of(
                sanitized.outcome().summary(),
                sanitized.outcome().reason(),
                sanitized.outcome().evidence().getFirst().qualification(),
                sanitized.checkpoints().get("checkpoint"))) {
            for (final var secret :
                    List.of("exact-secret", "transient-value", "owner:password", token, "PRIVATE", "\u001b")) {
                assertFalse(value.contains(secret), value);
            }
            assertTrue(value.contains("[redacted]"));
        }
        assertEquals(TaskOutcome.Status.WAITING, sanitized.outcome().status());
        assertEquals("checkpoint", sanitized.outcome().checkpoint());
        assertEquals(List.of("artifact"), sanitized.outcome().artifacts());
        assertEquals(outcome.nextEvaluation(), sanitized.outcome().nextEvaluation());
        assertTrue(sanitized.terminationQualified());
        assertFalse(sanitized.effectsResolved());
        assertEquals(sanitized, sanitizer.sanitize(sanitized));
        registry.registerValues("credential-added-later");
        final var later = new TaskOutcome(
                TaskOutcome.Status.COMPLETED, "credential-added-later", List.of(), List.of(), null, null, null);
        assertEquals(
                "[redacted]",
                sanitizer
                        .sanitize(new WorkerProtocol.Completion(later, Map.of(), true, true))
                        .outcome()
                        .summary());
        assertNull(registry.vault());
    }
}
