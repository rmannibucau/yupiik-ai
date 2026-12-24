/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.core.event.EventSender;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieSettingsValidationTest {
    private RuntimeContainer container() {
        return containerBuilder().start();
    }

    private ConfiguringContainer containerBuilder() {
        final var builder = ConfiguringContainer.of();
        builder.register(new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) ->
                        (bean.type() instanceof ParameterizedType type && type.getRawType() == JsonCodec.class)
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean.type() == BestieConfiguration.class
                                || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (runtime, listener) -> false;
            }
        });
        return builder;
    }

    @Test
    void generatedRootFactoryDoesNotActivateAnAbsentSchedule() {
        try (final var container = container();
                final var settings = container.lookup(BestieConfiguration.class)) {
            final var learning = settings.instance().learning();
            assertNotNull(learning);
            assertFalse(Boolean.TRUE.equals(learning.schedule().enabled()));
            assertNull(BestieLearningSchedule.configured("r1", learning));
        }
    }

    @Test
    void generatedRootFactoryDefaultsEachOmittedHttpsLimit() {
        assertEquals(new BestieHttpsConfiguration(10, 65_536), generatedHttpsLimits(Map.of()));
        assertEquals(new BestieHttpsConfiguration(3, 65_536), generatedHttpsLimits(Map.of("maxTimeoutSeconds", "3")));
        assertEquals(new BestieHttpsConfiguration(10, 1024), generatedHttpsLimits(Map.of("maxResponseBytes", "1024")));
    }

    @Test
    void generatedRootFactoryAcceptsHttpsLimitsAboveDefaults() {
        assertEquals(
                new BestieHttpsConfiguration(30, 131_072),
                generatedHttpsLimits(Map.of("maxTimeoutSeconds", "30", "maxResponseBytes", "131072")));
    }

    @Test
    void generatedRootFactoryRejectsExplicitInvalidHttpsLimits() {
        for (final var limit : List.of("maxTimeoutSeconds", "maxResponseBytes")) {
            for (final var invalid : List.of("0", "-1")) {
                final var failure = assertThrows(
                        IllegalArgumentException.class, () -> generatedHttpsLimits(Map.of(limit, invalid)));
                assertTrue(failure.getMessage().contains("bestie.execution.https." + limit));
            }
        }
    }

    private BestieHttpsConfiguration generatedHttpsLimits(final Map<String, String> limits) {
        final var values = new HashMap<String, String>();
        limits.forEach((key, value) -> values.put("yca.bestie.execution.https." + key, value));
        try (final var container = containerBuilder()
                        .register(
                                new ProvidedInstanceBean<>(
                                        DefaultScoped.class,
                                        Configuration.class,
                                        () -> key -> Optional.ofNullable(values.get(key))) {
                                    @Override
                                    public int priority() {
                                        return 2000;
                                    }
                                })
                        .start();
                final var settings = container.lookup(BestieConfiguration.class)) {
            return settings.instance().execution().https();
        }
    }

    @Test
    void generatedCodecUsesCanonicalRootAndPreservesAllSettings() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var settings = mapper.fromString(BestieConfiguration.class, """
                {"schemaVersion":1,"execution":{"tempRoot":"/tmp/private",
                   "dailyLimits":{"timezone":"Europe/Paris","maxRequests":10,"maxInputTokens":2000,"maxOutputTokens":1000},
                   "money":{"currency":"USD","maxRunMicros":100,"maxDailyMicros":1000,
                     "routes":{"$p/m":{"providerFingerprint":"%s","maximumMicrosPerToken":2,
                       "validUntil":"2026-12-01T00:00:00Z","qualification":"reviewed-route"}}}},
                 "retention":{"maxAge":"P5D","runs":{"maxAge":"P4D","maxCount":2,"maxBytes":3}},
                 "monitoring":{"refreshInterval":"PT2S"},"knowledge":{"defaultDataPolicy":"local"},
                 "reports":{"enabled":false,"maxReportBytes":50,"maxReportsPerRun":2,
                   "maxStoredBytes":100,"maxStoredReports":3,"retention":"P3D",
                   "http":{"enabled":false,"host":"::1","port":1234}},
                 "learning":{"enabled":false,"publication":"review","modelRef":"provider/model",
                   "fallbackModelRefs":["provider/other"],"idleGrace":"PT5M","budgetTimezone":"UTC",
                   "sources":{"local":{"path":"/private","dataPolicy":"local","projects":["one"],"sessions":["two"]}},
                   "limits":{"maxAttempts":1,"maxInputTokens":2,"maxOutputTokens":3,"maxDailyAttempts":4,
                     "maxDailyInputTokens":5,"maxDailyOutputTokens":6,"maxDuration":"PT1M",
                     "maxScanBytes":7,"maxScanDuration":"PT2M"}},
                 "dataPolicies":{"local":{"allowedModelRefs":["provider/model"]}}}
                """.formatted("a".repeat(64)));
            new BestieSettingsValidation().validate(settings);
            assertEquals("/tmp/private", settings.execution().tempRoot());
            assertEquals(
                    new BestieDailyExecutionLimits("Europe/Paris", 10, 2000, 1000),
                    settings.execution().dailyLimits());
            assertEquals(2L, settings.execution().money().routes().get("$p/m").maximumMicrosPerToken());
            assertEquals(2L, settings.retention().runs().maxCount());
            assertEquals(BestieLearningPublication.review, settings.learning().publication());
            assertEquals(6L, settings.learning().limits().maxDailyOutputTokens());
            assertEquals(
                    List.of("one"), settings.learning().sources().get("local").projects());
            assertFalse(settings.reports().enabled());
            assertEquals(settings, mapper.fromString(BestieConfiguration.class, mapper.toString(settings)));
        }
    }

    @Test
    void dailyExecutionDefaultsApplyToOmittedAndPartialSettings() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            for (final var json : List.of("{}", "{\"execution\":{}}", "{\"execution\":{\"dailyLimits\":{}}}")) {
                final var settings = mapper.fromString(BestieConfiguration.class, json);
                new BestieSettingsValidation().validate(settings);
                assertEquals(
                        new BestieDailyExecutionLimits("UTC", 480, 500_000_000, 10_000_000),
                        settings.execution().dailyLimits());
                assertNull(settings.execution().money());
            }
            final var partial = mapper.fromString(BestieConfiguration.class, """
                    {"execution":{"dailyLimits":{"timezone":"Europe/Paris","maxRequests":5}}}
                    """);
            new BestieSettingsValidation().validate(partial);
            assertEquals(
                    new BestieDailyExecutionLimits("Europe/Paris", 5, 500_000_000, 10_000_000),
                    partial.execution().dailyLimits());
        }
    }

    @Test
    void omissionIsNotActivationAndLegacyConstructorsStillWork() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var settings = mapper.fromString(BestieConfiguration.class, "{}");
            new BestieSettingsValidation().validate(settings);
            assertEquals(1, settings.schemaVersion());
            assertNull(settings.learning());
            assertNull(settings.reports());
            assertNull(settings.monitoring());
            final var partial =
                    mapper.fromString(BestieConfiguration.class, "{\"learning\":{},\"reports\":{},\"retention\":{}}");
            assertNull(partial.learning().enabled());
            assertNull(partial.learning().publication());
            assertNull(partial.reports().enabled());
            assertEquals("P7D", partial.retention().maxAge());
            assertEquals(new BestieConfiguration(1, null), settings);
            assertEquals(new BestieConfiguration((BestieExecutionConfiguration) null), settings);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"schemaVersion\":0}",
                "{\"execution\":{\"dailyLimits\":{\"timezone\":\"not-a-zone\",\"maxRequests\":1,\"maxInputTokens\":1,\"maxOutputTokens\":1}}}",
                "{\"execution\":{\"dailyLimits\":{\"timezone\":\"UTC\",\"maxRequests\":0,\"maxInputTokens\":1,\"maxOutputTokens\":1}}}",
                "{\"retention\":{\"maxAge\":\"PT0S\"}}",
                "{\"retention\":{\"runs\":{\"maxAge\":\"P8D\"}}}",
                "{\"retention\":{\"maxAge\":\"P2D\",\"backups\":{\"maxAge\":\"P3D\"}}}",
                "{\"retention\":{\"sessions\":{\"maxCount\":0}}}",
                "{\"retention\":{\"diagnostics\":{\"maxBytes\":-1}}}",
                "{\"monitoring\":{\"refreshInterval\":\"PT0.5S\"}}",
                "{\"monitoring\":{\"refreshInterval\":\"PT61S\"}}",
                "{\"knowledge\":{\"defaultDataPolicy\":\" \"}}",
                "{\"reports\":{\"retention\":\"P8D\"}}",
                "{\"reports\":{\"maxReportBytes\":0}}",
                "{\"reports\":{\"maxReportsPerRun\":0}}",
                "{\"reports\":{\"maxStoredBytes\":0}}",
                "{\"reports\":{\"maxStoredReports\":0}}",
                "{\"reports\":{\"http\":{\"host\":\"0.0.0.0\"}}}",
                "{\"reports\":{\"http\":{\"port\":-1}}}",
                "{\"reports\":{\"http\":{\"port\":65536}}}",
                "{\"reports\":{\"http\":{\"maxFailedAuthChecksPerMinute\":0}}}",
                "{\"reports\":{\"http\":{\"maxConcurrentAuthChecks\":-1}}}",
                "{\"learning\":{\"modelRef\":\" \"}}",
                "{\"learning\":{\"fallbackModelRefs\":[\"a\",\"a\"]}}",
                "{\"learning\":{\"idleGrace\":\"-PT1S\"}}",
                "{\"learning\":{\"budgetTimezone\":\"not-a-zone\"}}",
                "{\"learning\":{\"limits\":{\"maxAttempts\":0}}}",
                "{\"learning\":{\"limits\":{\"maxInputTokens\":0}}}",
                "{\"learning\":{\"limits\":{\"maxOutputTokens\":0}}}",
                "{\"learning\":{\"limits\":{\"maxDailyAttempts\":0}}}",
                "{\"learning\":{\"limits\":{\"maxDailyInputTokens\":0}}}",
                "{\"learning\":{\"limits\":{\"maxDailyOutputTokens\":0}}}",
                "{\"learning\":{\"limits\":{\"maxScanBytes\":0}}}",
                "{\"learning\":{\"limits\":{\"maxDuration\":\"PT0S\"}}}",
                "{\"learning\":{\"limits\":{\"maxScanDuration\":\"PT0S\"}}}",
                "{\"learning\":{\"sources\":{\"one\":{\"path\":\" \"}}}}",
                "{\"learning\":{\"sources\":{\"one\":{\"dataPolicy\":\" \"}}}}",
                "{\"learning\":{\"sources\":{\"one\":{\"projects\":[\"a\",\"a\"]}}}}",
                "{\"learning\":{\"sources\":{\"one\":{\"sessions\":[\"\"]}}}}",
                "{\"dataPolicies\":{\"one\":{\"allowedModelRefs\":[\"\"]}}}"
            })
    void rejectsInvalidTypedSemantics(final String json) {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var settings = mapper.fromString(BestieConfiguration.class, json);
            assertThrows(RuntimeException.class, () -> new BestieSettingsValidation().validate(settings));
        }
    }

    @Test
    void zeroReportPortSelectsAnAvailablePortWithoutActivatingHttp() {
        try (final var container = container();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var settings = mapper.fromString(BestieConfiguration.class, "{\"reports\":{\"http\":{\"port\":0}}}");
            new BestieSettingsValidation().validate(settings);
            assertEquals(0, settings.reports().http().port());
            assertNull(settings.reports().http().enabled());
            assertEquals(settings, mapper.fromString(BestieConfiguration.class, mapper.toString(settings)));
        }
    }

    @Test
    void collectionBoundsAndDefensiveCopies() {
        final var refs = new ArrayList<>(List.of("model"));
        final var policy = new BestieDataPolicyConfiguration(refs);
        final var source = new BestieLearningSourceConfiguration("/path", "local", refs, refs);
        final var sources = new HashMap<>(Map.of("one", source));
        final var learning =
                new BestieLearningConfiguration(sources, null, null, refs, null, null, null, null, null, null);
        final var policies = new HashMap<>(Map.of("one", policy));
        final var root = new BestieConfiguration(1, null, null, null, null, null, learning, policies);
        refs.clear();
        sources.clear();
        policies.clear();
        assertEquals(List.of("model"), policy.allowedModelRefs());
        assertEquals(List.of("model"), source.projects());
        assertEquals(List.of("model"), source.sessions());
        assertEquals(List.of("model"), learning.fallbackModelRefs());
        assertEquals(Map.of("one", source), learning.sources());
        assertEquals(Map.of("one", policy), root.dataPolicies());
        assertThrows(
                UnsupportedOperationException.class, () -> source.projects().clear());
        assertThrows(
                UnsupportedOperationException.class, () -> learning.sources().clear());
        assertThrows(
                UnsupportedOperationException.class, () -> root.dataPolicies().clear());
        final var tooMany = IntStream.range(0, 257).mapToObj(Integer::toString).toList();
        final var oversized = new BestieConfiguration(
                1, null, null, null, null, null, null, Map.of("one", new BestieDataPolicyConfiguration(tooMany)));
        assertThrows(IllegalArgumentException.class, () -> new BestieSettingsValidation().validate(oversized));
    }
}
