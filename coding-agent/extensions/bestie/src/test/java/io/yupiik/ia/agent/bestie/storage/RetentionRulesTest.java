/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RetentionRulesTest {
    private final Instant created = Instant.parse("2026-11-19T10:00:00Z");

    @Test
    void sevenDayCeilingCanOnlyBeShortenedByAResource() {
        final var rules = RetentionRules.defaults();
        assertEquals(Duration.ofDays(7), rules.effectiveAge(null));
        assertEquals(Duration.ofDays(1), rules.effectiveAge(Duration.ofDays(1)));
        assertThrows(BestieJournal.JournalException.class, () -> rules.effectiveAge(Duration.ofDays(8)));
        assertThrows(BestieJournal.JournalException.class, () -> rules.effectiveAge(Duration.ZERO));
        assertThrows(BestieJournal.JournalException.class, () -> new RetentionRules(Duration.ofDays(-1)));
        assertFalse(rules.evaluate(
                        RetentionRules.Category.ROUTINE_HISTORY,
                        created,
                        null,
                        created.plus(Duration.ofDays(7)).minusNanos(1),
                        false,
                        false)
                .eligible());
        assertTrue(rules.evaluate(
                        RetentionRules.Category.ROUTINE_HISTORY,
                        created,
                        null,
                        created.plus(Duration.ofDays(7)),
                        false,
                        false)
                .eligible());
    }

    @Test
    void routineExpiryDoesNotPruneSourcesWorkspacesKnowledgeOrSafety() {
        final var rules = RetentionRules.defaults();
        final var now = created.plus(Duration.ofDays(365));
        for (final var category : new RetentionRules.Category[] {
            RetentionRules.Category.ACTIVE_KNOWLEDGE, RetentionRules.Category.APPROVED_SETUP,
            RetentionRules.Category.REUSABLE_WORKSPACE, RetentionRules.Category.IMPORTED_SOURCE,
            RetentionRules.Category.SAFETY_RECEIPT
        }) {
            assertFalse(
                    rules.evaluate(category, created, null, now, false, false).eligible(), category.toString());
        }
        assertFalse(rules.evaluate(RetentionRules.Category.ROUTINE_HISTORY, created, null, now, true, false)
                .eligible());
        assertFalse(rules.evaluate(RetentionRules.Category.ROUTINE_HISTORY, created, null, now, false, true)
                .eligible());
        assertTrue(
                rules.evaluate(RetentionRules.Category.REPORT, created, null, now, true, true)
                        .eligible(),
                "Independent safety receipts cannot extend report-byte retention");
    }

    @Test
    void overflowDoesNotCreateAnInfiniteRetentionException() {
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> RetentionRules.defaults()
                                        .evaluate(
                                                RetentionRules.Category.ROUTINE_HISTORY,
                                                Instant.MAX,
                                                null,
                                                Instant.MAX,
                                                false,
                                                false))
                        .code());
    }
}
