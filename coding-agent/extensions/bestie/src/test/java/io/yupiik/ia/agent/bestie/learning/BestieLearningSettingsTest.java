/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningSettingsTest {
    @TempDir
    Path temporary;

    @Test
    void outputDefaultsTo4096AndCanGrowWithinProviderCapacity() throws Exception {
        try (final var artifacts = new ArtifactTestSupport(temporary);
                final var configuration = new BestieConfigurationTestSupport()) {
            final var profile = profile();
            final var providers = new ProviderListConfiguration(
                    List.of(),
                    "default",
                    "https://example.test/v1/chat/completions",
                    "",
                    "literal-model",
                    ApiFlavor.COMPLETIONS,
                    50_000,
                    45_000,
                    1,
                    10,
                    "");
            final var settings = new BestieLearningSettings(
                    configuration.service(profile), providers, artifacts.mapper(), artifacts.clock());
            final var base = """
                    {"bestie":{"providerOverrides":{"default":{"enforceCostBudget":false}},
                      "learning":{"enabled":true,"publication":"review","modelRef":"$default/literal-model",
                      "limits":{"maxInputTokens":6000,"maxDailyAttempts":8,"maxDailyInputTokens":100000,
                        "maxDailyOutputTokens":100000%s}}}}
                    """;
            Files.writeString(profile.baseConfiguration(), base.formatted(""));
            assertEquals(4096, settings.authorization().maxOutputTokens());
            Files.writeString(profile.baseConfiguration(), base.formatted(",\"maxOutputTokens\":40096"));
            assertEquals(40096, settings.authorization().maxOutputTokens());
            Files.writeString(profile.baseConfiguration(), base.formatted(",\"maxOutputTokens\":0"));
            assertThrows(IllegalArgumentException.class, settings::authorization);
            for (final var invalid : List.of(44_001L, 45_001L, 2_147_483_648L)) {
                Files.writeString(profile.baseConfiguration(), base.formatted(",\"maxOutputTokens\":" + invalid));
                assertNull(settings.authorization(), "Invalid output size: " + invalid);
            }
        }
    }

    @Test
    void explicitPaidAndFreePoliciesAreReviewableWithoutTokenQualificationButStillNeedConsent() throws Exception {
        try (final var artifacts = new ArtifactTestSupport(temporary);
                final var configuration = new BestieConfigurationTestSupport()) {
            final var profile = profile();
            final var settings = new BestieLearningSettings(
                    configuration.service(profile), providers(), artifacts.mapper(), artifacts.clock());
            final var records = new KnowledgeRecords(artifacts.journal(), artifacts.mapper());
            final var authority = new BestieLearningAuthority(records, artifacts.clock(), settings::authorization);
            for (final var paid : List.of(false, true)) {
                final var policy = paid
                        ? "\"mode\":\"PAID_REQUEST_BUDGET\",\"billing\":\"OWNER_PRICED\",\"requestReservationMicros\":17,\"maxBatchMicros\":34,\"priceRevision\":\"synthetic-v1\",\"priceAssumptions\":\"Test"
                                + " USD all-charge fixture\",\"priceValidUntil\":\"1970-01-01T01:00:00Z\""
                        : "\"mode\":\"FREE_REQUEST_COUNT\",\"billing\":\"FREE\"";
                final var document = """
                    {"bestie":{"learning":{"enabled":true,"publication":"review","modelRef":"$default/literal-model",
                      "limits":{"maxAttempts":2,"maxInputTokens":9223372036854775807,"maxOutputTokens":512,
                      "maxDailyAttempts":8,"maxDailyInputTokens":9223372036854775807,
                      "maxDailyOutputTokens":9223372036854775807,"maxDailyMicros":1000},
                      "requestPolicy":{%s,"providerId":"default","model":"literal-model",
                      "endpoint":"http://127.0.0.1:1/v1/chat/completions","allowHttp":true,
                      "maxRequestBytes":32768,"maxBatchSeconds":90}}}}
                    """.formatted(policy);
                Files.writeString(profile.baseConfiguration(), document);
                final var reviewed = settings.review();
                assertNotNull(reviewed.authorization(), reviewed.reason());
                assertTrue(reviewed.reason().contains("UNQUALIFIED"));
                assertEquals(Long.MAX_VALUE, reviewed.authorization().dailyTokens());
                if (paid) {
                    final var bypassDocument =
                            document.replace("\"bestie\":{", """
                            "bestie":{"providerOverrides":{"default":{"enforceCostBudget":false}},
                            """).replace(",\"maxDailyMicros\":1000", "");
                    Files.writeString(profile.baseConfiguration(), bypassDocument);
                    final var bypass = settings.review();
                    assertNotNull(bypass.authorization(), bypass.reason());
                    assertEquals(0, bypass.authorization().dailyMicros());
                    final var unpriced = bypass.authorization().requestPolicy();
                    assertEquals(0, unpriced.requestReservationMicros());
                    assertEquals(90L, unpriced.maxBatchSeconds());
                    assertEquals(reviewed.authorization().requestPolicy().endpoint(), unpriced.endpoint());
                    assertNull(authority.get());
                    Files.writeString(
                            profile.baseConfiguration(),
                            bypassDocument.replace("\"maxBatchSeconds\":90", "\"maxBatchSeconds\":1"));
                    assertEquals(
                            "Provider timeout exceeds learning batch deadline",
                            settings.review().reason());
                    assertNull(settings.authorization());
                    Files.writeString(profile.baseConfiguration(), document);
                }
                assertNull(authority.get());
                authority.authorize(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        "human",
                        reviewed.authorization(),
                        artifacts.clock().instant().plusSeconds(120));
                assertNotNull(authority.get());
                assertEquals(
                        artifacts.clock().millis() + 120000, authority.get().expiresAtEpochMilli());
                Files.writeString(profile.baseConfiguration(), document.replace("32768", "32000"));
                assertNull(authority.get(), "Changed accounting bounds require fresh consent");
                Files.writeString(profile.baseConfiguration(), document.replace("9223372036854775807", "6000"));
                assertNull(settings.authorization(), "Count mode must reject hard token demands");
                Files.writeString(profile.baseConfiguration(), document.replace("127.0.0.1:1", "127.0.0.1:2"));
                assertNull(settings.authorization(), "Exact route changes must fail");
                Files.writeString(
                        profile.baseConfiguration(),
                        document.replace(
                                "\"maxBatchSeconds\":90", "\"maxBatchSeconds\":90,\"unexpectedCapability\":true"));
                assertThrows(
                        IllegalArgumentException.class,
                        settings::review,
                        "Unknown request-policy capabilities must not silently disappear in typed decoding");
            }
        }
    }

    @Test
    void qualifiedOwnerPriceBoundIsEligibilityNotConsent() throws Exception {
        try (final var artifacts = new ArtifactTestSupport(temporary);
                final var configuration = new BestieConfigurationTestSupport()) {
            final var providers = providers();
            final var fingerprint =
                    BestieLearningSettings.fingerprint(providers.asSingleProvider(), artifacts.mapper());
            assertEquals(
                    BestieConfigurationFingerprint.digest(artifacts.mapper(), providers.asSingleProvider()),
                    fingerprint);
            final var profile = profile();
            Files.writeString(
                    profile.baseConfiguration(),
                    document("$default/literal-model", fingerprint, "1970-01-01T01:00:00Z"));
            final var service = configuration.service(profile);
            final var settings = new BestieLearningSettings(service, providers, artifacts.mapper(), artifacts.clock());
            final var records = new KnowledgeRecords(artifacts.journal(), artifacts.mapper());
            final var revision = records.revision();
            final var review = settings.review();
            assertEquals("eligible-not-consent", review.reason());
            assertEquals(service.resolve().snapshot().revision(), review.settingsRevision());
            assertEquals(fingerprint, review.providerFingerprint());
            final var authorization = review.authorization();
            assertNotNull(authorization);
            assertEquals(review.settingsRevision() + ":" + fingerprint, authorization.revision());
            assertTrue(authorization.enabled());
            assertEquals(BestieKnowledgeService.Mode.REVIEW, authorization.mode());
            assertEquals(
                    BestieWorkerSessionFactory.knowledgeDestination("default", fingerprint, "literal-model"),
                    authorization.destination());
            assertEquals(8, authorization.dailyRequests());
            assertEquals(12000, authorization.dailyTokens());
            assertEquals(100000, authorization.dailyMicros());
            assertEquals(2, authorization.maximumMicrosPerToken());
            assertEquals(2, authorization.maxRequestsPerTick());
            assertEquals(512, authorization.maxOutputTokens());
            assertEquals(authorization, settings.authorization());
            assertNull(new BestieLearningAuthority(records, artifacts.clock(), settings::authorization).get());
            assertEquals(revision, records.revision());
            assertTrue(records.entries("learner-authorization").isEmpty());
        }
    }

    @Test
    void expiredWrongFingerprintAndWrongModelPriceBoundsDenyEligibility() throws Exception {
        try (final var artifacts = new ArtifactTestSupport(temporary);
                final var configuration = new BestieConfigurationTestSupport()) {
            final var providers = providers();
            final var fingerprint =
                    BestieLearningSettings.fingerprint(providers.asSingleProvider(), artifacts.mapper());
            final var profile = profile();
            final var settings = new BestieLearningSettings(
                    configuration.service(profile), providers, artifacts.mapper(), artifacts.clock());
            final var records = new KnowledgeRecords(artifacts.journal(), artifacts.mapper());
            final var revision = records.revision();
            for (final var bound : List.of(
                    document("$default/literal-model", fingerprint, "1970-01-01T00:00:00Z"),
                    document("$default/literal-model", fingerprint, "1970-01-01T00:00:01Z"),
                    document("$default/literal-model", "wrong-fingerprint", "1970-01-01T01:00:00Z"),
                    document("$default/other-model", fingerprint, "1970-01-01T01:00:00Z"))) {
                Files.writeString(profile.baseConfiguration(), bound);
                final var review = settings.review();
                assertEquals("price upper bound expired or does not qualify this exact route", review.reason());
                assertEquals(fingerprint, review.providerFingerprint());
                assertNull(review.authorization());
                assertNull(new BestieLearningAuthority(records, artifacts.clock(), settings::authorization).get());
                assertEquals(revision, records.revision());
            }
        }
    }

    private BestieProductProfile profile() {
        return new BestieProductProfile(
                temporary.resolve("yca"),
                temporary.resolve("base.json"),
                temporary.resolve("bestie"),
                temporary.resolve("overlay.json"));
    }

    private ProviderListConfiguration providers() {
        return new ProviderListConfiguration(
                List.of(),
                "default",
                "http://127.0.0.1:1/v1/chat/completions",
                "",
                "unused-default",
                ApiFlavor.COMPLETIONS,
                16000,
                1024,
                1,
                10,
                "");
    }

    private String document(final String priceRoute, final String fingerprint, final String validUntil) {
        return """
            {"bestie":{"learning":{"enabled":true,"publication":"review","modelRef":"$default/literal-model",
              "budgetTimezone":"UTC","limits":{"maxAttempts":2,"maxInputTokens":6000,"maxOutputTokens":512,
              "maxDailyAttempts":8,"maxDailyInputTokens":24000,"maxDailyOutputTokens":12000,"maxDailyMicros":100000,
              "priceUpperBound":{"modelRef":"%s","providerFingerprint":"%s","currency":"USD",
              "maximumMicrosPerToken":2,"validUntil":"%s"}}}}}
            """.formatted(priceRoute, fingerprint, validUntil);
    }
}
