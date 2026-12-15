/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieTaskMoneyConfiguration;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTaskSpendingTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void selectsOnlyCurrentExactAccountEndpointAndModelQualification() {
        final var config = configuration("2026-12-01T00:00:00Z");
        final var selected = BestieTaskSpending.select(config, "$p/m", FINGERPRINT, CLOCK);
        assertEquals(100, selected.maxRunMicros());
        assertEquals(1000, selected.maxDailyMicros());
        assertEquals(2, selected.maximumMicrosPerToken());
        assertEquals("USD", selected.currency());
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieTaskSpending.select(config, "$p/other", FINGERPRINT, CLOCK));
        assertThrows(
                IllegalArgumentException.class, () -> BestieTaskSpending.select(config, "$p/m", "b".repeat(64), CLOCK));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieTaskSpending.select(configuration("2026-11-27T00:00:00Z"), "$p/m", FINGERPRINT, CLOCK));
        assertThrows(IllegalArgumentException.class, () -> BestieTaskSpending.select(null, "$p/m", FINGERPRINT, CLOCK));
    }

    @Test
    void configurationAndMonetaryPinSurviveFusionCodecRoundTrip(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var config = configuration("2026-12-01T00:00:00Z");
            assertEquals(
                    config,
                    support.mapper()
                            .fromString(
                                    BestieTaskMoneyConfiguration.class,
                                    support.mapper().toString(config)));
            final var money = BestieTaskSpending.select(config, "$p/m", FINGERPRINT, CLOCK);
            assertEquals(
                    money,
                    support.mapper()
                            .fromString(
                                    RunBudgetLedger.MonetaryLimits.class,
                                    support.mapper().toString(money)));
            assertEquals(0, support.journal().snapshot().revision());
        }
    }

    @Test
    void malformedAndUnqualifiedPricesAreRejectedWithoutDefaultPrice() {
        for (final var price : List.of(
                new BestieTaskMoneyConfiguration.Price("alias", 2L, "2026-12-01T00:00:00Z", "review"),
                new BestieTaskMoneyConfiguration.Price(FINGERPRINT, null, "2026-12-01T00:00:00Z", "review"),
                new BestieTaskMoneyConfiguration.Price(FINGERPRINT, -1L, "2026-12-01T00:00:00Z", "review"),
                new BestieTaskMoneyConfiguration.Price(FINGERPRINT, 2L, null, "review"),
                new BestieTaskMoneyConfiguration.Price(FINGERPRINT, 2L, "2026-12-01T00:00:00Z", ""))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> BestieTaskSpending.validate(
                            new BestieTaskMoneyConfiguration("USD", 100L, 1000L, Map.of("$p/m", price))));
        }
    }

    private BestieTaskMoneyConfiguration configuration(final String expiry) {
        return new BestieTaskMoneyConfiguration(
                "USD",
                100L,
                1000L,
                Map.of("$p/m", new BestieTaskMoneyConfiguration.Price(FINGERPRINT, 2L, expiry, "reviewed-route-v1")));
    }
}
