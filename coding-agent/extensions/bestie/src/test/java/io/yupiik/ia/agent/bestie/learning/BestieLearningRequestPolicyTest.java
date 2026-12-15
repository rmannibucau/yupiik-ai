/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy.Billing;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy.Mode;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BestieLearningRequestPolicyTest {
    @Test
    void missingModeWithAnyGrantIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        null, "provider", null, null, null, false, 0, 0, 0, 0, null, null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        null, null, null, null, null, true, 0, 0, 0, 0, null, null, null));
    }

    @Test
    void freeRequiresLiteralEndpointHttpOptInAndExplicitFreeDeclaration() {
        assertDoesNotThrow(() -> new BestieLearningRequestPolicy(
                Mode.FREE_REQUEST_COUNT,
                "provider",
                "literal",
                "http://example.test/v1/chat/completions",
                Billing.FREE,
                true,
                32768,
                90,
                0,
                0,
                null,
                null,
                null));
        for (final var endpoint : List.of(
                "http://example.test/v1/chat/completions",
                "https://user:password@example.test/v1/chat/completions",
                "https://example.test/v1/chat/completions?q=1",
                "https://example.test/v1/chat/completions#fragment")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningRequestPolicy(
                            Mode.FREE_REQUEST_COUNT,
                            "provider",
                            "literal",
                            endpoint,
                            Billing.FREE,
                            false,
                            32768,
                            90,
                            0,
                            0,
                            null,
                            null,
                            null),
                    endpoint);
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        Mode.FREE_REQUEST_COUNT,
                        "provider",
                        "$fallback/model",
                        "https://example.test/v1/chat/completions",
                        Billing.FREE,
                        false,
                        32768,
                        90,
                        0,
                        0,
                        null,
                        null,
                        null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        Mode.FREE_REQUEST_COUNT,
                        "provider",
                        "literal",
                        "https://example.test/v1/chat/completions",
                        Billing.OWNER_PRICED,
                        false,
                        32768,
                        90,
                        0,
                        0,
                        null,
                        null,
                        null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        Mode.FREE_REQUEST_COUNT,
                        "provider",
                        "literal",
                        "https://example.test/v1/chat/completions",
                        Billing.FREE,
                        false,
                        32768,
                        90,
                        1,
                        1,
                        "invented",
                        "not free",
                        "2026-12-02T00:00:00Z"));
    }

    @Test
    void freeResponsesPolicyRequiresAnExactProviderModelAndConfiguredEndpoint() {
        final var endpoint = "https://example.test/v1/responses";
        final var policy = new BestieLearningRequestPolicy(
                Mode.FREE_REQUEST_COUNT,
                "provider",
                "literal",
                endpoint,
                Billing.FREE,
                false,
                32768,
                90,
                0,
                0,
                null,
                null,
                null);
        final var provider = responsesProvider("provider", endpoint);
        assertDoesNotThrow(() -> policy.checkRoute(provider, "literal"));
        assertThrows(IllegalArgumentException.class, () -> policy.checkRoute(provider, "other-model"));
        assertThrows(
                IllegalArgumentException.class,
                () -> policy.checkRoute(responsesProvider("other-provider", endpoint), "literal"));
        // A trailing slash resolves to the same wire endpoint, but the configured address must still match exactly.
        assertThrows(
                IllegalArgumentException.class,
                () -> policy.checkRoute(responsesProvider("provider", endpoint + "/"), "literal"));
    }

    private ProviderConfiguration responsesProvider(final String id, final String endpoint) {
        return new ProviderConfiguration(
                id,
                endpoint,
                "",
                "literal",
                ApiFlavor.RESPONSES,
                32000,
                1024,
                "",
                null,
                List.of(),
                1,
                5,
                "",
                Map.of(),
                Map.of(),
                "",
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void requestBytesAndBatchDeadlineMustBeFiniteAndPositive() {
        for (final var bytes : List.of(-1L, 0L, 32769L, Long.MAX_VALUE)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningRequestPolicy(
                            Mode.FREE_REQUEST_COUNT,
                            "provider",
                            "literal",
                            "https://example.test/v1/chat/completions",
                            Billing.FREE,
                            false,
                            bytes,
                            90,
                            0,
                            0,
                            null,
                            null,
                            null));
        }
        for (final var seconds : List.of(-1L, 0L, 86401L, Long.MAX_VALUE)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningRequestPolicy(
                            Mode.FREE_REQUEST_COUNT,
                            "provider",
                            "literal",
                            "https://example.test/v1/chat/completions",
                            Billing.FREE,
                            false,
                            32768,
                            seconds,
                            0,
                            0L,
                            null,
                            null,
                            null));
        }
    }

    @Test
    void paidReservationIsOwnerReviewedUsdEvidenceNotATokenPriceOrServerCap() {
        final var policy = new BestieLearningRequestPolicy(
                Mode.PAID_REQUEST_BUDGET,
                "provider",
                "literal",
                "https://example.test/v1/chat/completions",
                Billing.OWNER_PRICED,
                false,
                32768,
                90,
                17,
                34,
                "synthetic-test-v1",
                "Synthetic all-charge USD reservation; no real price claim",
                "2026-12-02T00:00:00Z");
        assertDoesNotThrow(() -> policy.checkTime(Instant.parse("2026-12-01T00:00:00Z")));
        assertThrows(IllegalArgumentException.class, () -> policy.checkTime(Instant.parse("2026-12-02T00:00:00Z")));
        for (final var assumption : List.of("", " ")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningRequestPolicy(
                            Mode.PAID_REQUEST_BUDGET,
                            "provider",
                            "literal",
                            "https://example.test/v1/chat/completions",
                            Billing.OWNER_PRICED,
                            false,
                            32768,
                            90,
                            17,
                            34,
                            "synthetic-test-v1",
                            assumption,
                            "2026-12-02T00:00:00Z"));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieLearningRequestPolicy(
                        Mode.PAID_REQUEST_BUDGET,
                        "provider",
                        "literal",
                        "https://example.test/v1/chat/completions",
                        Billing.OWNER_PRICED,
                        false,
                        32768,
                        90,
                        17,
                        16,
                        "synthetic-test-v1",
                        "Synthetic USD",
                        "2026-12-02T00:00:00Z"));
    }
}
