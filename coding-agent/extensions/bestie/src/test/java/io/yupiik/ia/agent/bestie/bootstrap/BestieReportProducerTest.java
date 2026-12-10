/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportProducerTest {
    @TempDir
    Path temporary;

    @Test
    void defaultReportPolicyUsesSevenDaysAndClipsToNarrowerGlobalAge() throws Exception {
        try (final var configuration = new BestieConfigurationTestSupport()) {
            final var profile = profile();
            final var service = configuration.service(profile);
            final var producer = new BestieReportProducer();
            final var defaults = ReportService.Policy.defaults();
            for (final var retention : List.of("", "\"retention\":{},", "\"retention\":{\"maxAge\":\"P3D\"},")) {
                Files.writeString(profile.baseConfiguration(), "{\"bestie\":{" + retention + "\"reports\":{}}}");
                final var policy = producer.reportPolicy(service);
                assertEquals(
                        new ReportService.Policy(
                                defaults.maxReportBytes(),
                                defaults.maxReportsPerRun(),
                                defaults.maxStoredBytes(),
                                defaults.maxStoredReports(),
                                Duration.ofDays(retention.contains("P3D") ? 3 : 7)
                                        .toMillis(),
                                service.resolve().snapshot().revision()),
                        policy);
            }
        }
    }

    @Test
    void explicitNarrowerReportLimitsAndRetentionArePreserved() throws Exception {
        try (final var configuration = new BestieConfigurationTestSupport()) {
            final var profile = profile();
            Files.writeString(profile.baseConfiguration(), """
                {"bestie":{"retention":{"maxAge":"P7D"},"reports":{
                  "maxReportBytes":1024,"maxReportsPerRun":2,"maxStoredBytes":4096,
                  "maxStoredReports":3,"retention":"P2D"}}}
                """);
            final var service = configuration.service(profile);
            assertEquals(
                    new ReportService.Policy(
                            1024,
                            2,
                            4096,
                            3,
                            Duration.ofDays(2).toMillis(),
                            service.resolve().snapshot().revision()),
                    new BestieReportProducer().reportPolicy(service));
        }
    }

    @Test
    void policyLookupNeedsNoChatClientWorkerOrListenerAndDoesNotCreateRuntimeState() throws Exception {
        try (final var configuration = new BestieConfigurationTestSupport()) {
            final var profile = profile();
            final var document = "{\"bestie\":{\"reports\":{\"enabled\":true}}}";
            Files.writeString(profile.baseConfiguration(), document);
            final var service = configuration.service(profile);
            final var revision = service.resolve().snapshot().revision();
            // Only the real configuration service is supplied: no ChatClient, worker or listener is wired.
            final var producer = new BestieReportProducer();
            final var policy = producer.reportPolicy(service);
            assertEquals(revision, policy.revision());
            assertEquals(policy, producer.reportPolicy(service));
            assertEquals(document, Files.readString(profile.baseConfiguration()));
            assertFalse(Files.exists(profile.home()));
            assertFalse(Files.exists(profile.overlay()));
            assertFalse(Files.exists(profile.baseHome()));
        }
    }

    private BestieProductProfile profile() {
        return new BestieProductProfile(
                temporary.resolve("yca"),
                temporary.resolve("base.json"),
                temporary.resolve("bestie"),
                temporary.resolve("overlay.json"));
    }
}
