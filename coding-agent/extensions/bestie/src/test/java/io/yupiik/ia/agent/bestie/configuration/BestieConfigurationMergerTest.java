/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;

class BestieConfigurationMergerTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    private final BestieConfigurationMerger merger = new BestieConfigurationMerger();

    @Test
    void recoveryPolicyOnlyAcceptsKnownValues() {
        for (final var value : List.of("allow-next-run", "require-reconciliation", "typo", true)) {
            final var task = Map.<String, Object>of("recovery", Map.of("onUnconfirmedEffects", value));
            final var config = Map.<String, Object>of("bestie", Map.of("tasks", Map.of("audit", task)));
            if (value.equals("typo") || value.equals(true)) {
                assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), config));
                assertThrows(
                        IllegalArgumentException.class, () -> BestieTaskEdit.replaceVisible(Map.of(), Map.of(), task));
            } else {
                assertEquals(config, merger.merge(Map.of(), config));
                assertEquals(task, BestieTaskEdit.draft(config, task));
                assertEquals(task, BestieTaskEdit.replaceVisible(config, Map.of(), task));
            }
        }
    }

    @Test
    void compactionRouteShapeAndExplicitOptOutArePreservedForBothDefinitionKinds() {
        final var base = compaction("$local/small");
        assertEquals(base, merger.merge(base, Map.of()));
        assertEquals(compaction(""), merger.merge(base, compaction("")));
        for (final var invalid : List.of(42, "small", "$local/", " $local/small")) {
            assertThrows(IllegalArgumentException.class, () -> merger.merge(base, compaction(invalid)));
            final var inline = Map.of("type", "agent-task", "compactionModelRef", invalid);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            Map.of(),
                            Map.of("bestie", Map.of("automations", Map.of("scheduled", Map.of("action", inline))))));
        }
        final var saved = Map.<String, Object>of("compactionModelRef", "$local/small", "enabled", true);
        assertEquals("<redacted>", BestieTaskEdit.project(base, saved).get("compactionModelRef"));
        assertEquals(
                "$local/small",
                BestieTaskEdit.replaceVisible(base, saved, Map.of("enabled", false))
                        .get("compactionModelRef"));
    }

    private Map<String, Object> compaction(final Object value) {
        return Map.of(
                "bestie",
                Map.of(
                        "tasks", Map.of("audit", Map.of("compactionModelRef", value)),
                        "automations",
                                Map.of(
                                        "scheduled",
                                        Map.of("action", Map.of("type", "agent-task", "compactionModelRef", value)))));
    }

    @Test
    void stylesheetApprovalsAreProjectedAndReplaceableInProtectedTaskEdits() {
        final var url = "https://cdn.example.com/Report.css";
        final var stylesheets = Map.of(url, Map.of("css", "p{color:red}", "auto", true));
        final var saved = Map.<String, Object>of("reports", Map.of("enabled", true, "stylesheets", stylesheets));
        final var base = Map.<String, Object>of("bestie", Map.of("tasks", Map.of("audit", saved)));
        assertEquals(base, merger.merge(base, Map.of()));
        assertEquals(saved, BestieTaskEdit.project(base, saved));
        assertEquals(saved, BestieTaskEdit.replaceVisible(base, saved, saved));
        final var task = Map.<String, Object>of(
                "reports", Map.of("enabled", true, "stylesheets", stylesheets, "internal", "private"));
        assertEquals(saved, BestieTaskEdit.project(base, task));
        final var replacement = Map.of("https://cdn.example.com/New.css", Map.of("css", "p{color:blue}"));
        assertEquals(
                Map.of("reports", Map.of("enabled", true, "stylesheets", replacement, "internal", "private")),
                BestieTaskEdit.replaceVisible(
                        base, task, Map.of("reports", Map.of("enabled", true, "stylesheets", replacement))));
        assertEquals(
                Map.of("reports", Map.of("internal", "private")), BestieTaskEdit.replaceVisible(base, task, Map.of()));
        assertEquals(saved, BestieTaskEdit.replaceVisible(base, Map.of(), saved));
    }

    @Test
    void invalidStylesheetsAreRejectedOnImportAndProtectedEditAndWithheldFromProjection() {
        final var url = "https://cdn.example.com/Report.css";

        for (final var invalid : List.of(
                List.of(),
                Map.of(url, Map.of("css", "p{color:red}", "auto", "true")),
                Map.of(url, Map.of("css", "p{color:red}", "internal", "private")),
                Map.of(url, Map.of("css", 1)),
                Map.of(url, Map.of("css", "invalid")),
                Map.of(url, Map.of("css", "p{color:red;position:fixed}")),
                Map.of(url + "?version=1", Map.of("css", "p{color:red}")))) {
            final var reports = Map.<String, Object>of("reports", Map.of("stylesheets", invalid));
            assertEquals(
                    Map.of("reports", Map.of("stylesheets", "<redacted>")), BestieTaskEdit.project(Map.of(), reports));
            assertEquals(reports, BestieTaskEdit.replaceVisible(Map.of(), reports, Map.of()));
            assertThrows(
                    IllegalArgumentException.class, () -> BestieTaskEdit.replaceVisible(Map.of(), Map.of(), reports));
            final var taskSettings = Map.<String, Object>of("bestie", Map.of("tasks", Map.of("audit", reports)));
            final var inlineSettings = Map.<String, Object>of(
                    "bestie", Map.of("automations", Map.of("scheduled", Map.of("action", reports))));
            for (final var settings : List.of(taskSettings, inlineSettings)) {
                final var failure =
                        assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), settings));
                assertTrue(failure.getMessage().contains("reports.stylesheets"));
            }
        }
    }

    @Test
    void schemaHintMustBeAStringAtTheRoot() {
        final var valid = Map.<String, Object>of("$schema", "./schema.json");
        for (final var value : List.of(1, false, List.of(), Map.of())) {
            final var invalid = Map.<String, Object>of("$schema", value);
            assertThrows(IllegalArgumentException.class, () -> merger.merge(invalid, valid));
            assertThrows(IllegalArgumentException.class, () -> merger.merge(valid, invalid));
            assertThrows(IllegalArgumentException.class, () -> merger.admitForeground(valid, invalid));
        }
        for (final var nested : List.of(
                Map.of("$schema", "./schema.json"),
                Map.of("execution", Map.of("$schema", "./schema.json")),
                Map.of("tasks", Map.of("review", Map.of("$schema", "./schema.json"))))) {
            assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), Map.of("bestie", nested)));
        }
    }

    @Test
    void customToolEnablementIsAnExplicitBooleanSetting() {
        final var base = Map.<String, Object>of("bestie", Map.of("customTools", Map.of("enabled", true)));
        final var merged = merger.merge(base, Map.of("bestie", Map.of("customTools", Map.of("enabled", false))));
        assertEquals(Map.of("enabled", false), object(merged.get("bestie")).get("customTools"));
        assertEquals(base, merger.merge(base, Map.of("bestie", Map.of("customTools", Map.of()))));
        for (final var value : List.of("true", 1, List.of())) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(Map.of(), Map.of("bestie", Map.of("customTools", Map.of("enabled", value)))));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(
                        Map.of(), Map.of("bestie", Map.of("customTools", Map.of("binary", "/private/tool")))));
    }

    @Test
    void reportAuthLimitsRejectInvalidValuesBeforeTypedDecoding() {
        for (final var key : List.of("maxFailedAuthChecksPerMinute", "maxConcurrentAuthChecks")) {
            for (final var value : List.of("0", "-1", "1.5", "2147483648", "\"16\"", "true")) {
                final var invalid = parse(
                        support.mapper(), "{\"bestie\":{\"reports\":{\"http\":{\"" + key + "\":" + value + "}}}}");
                final var failure = assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), invalid));
                assertTrue(failure.getMessage().contains("reports.http." + key));
            }
        }
    }

    @Test
    void typedObjectsUsePresenceAndSecurityListsReplace() {
        final var base = parse(support.mapper(), """
            {"provider":{"model":"base","apiKey":"reference"},
             "sandbox":{"enabled":true,"filesystem":{"read":["/a","/b"],"write":["/c"]}},
             "maxLineLength":12,"resumeAliases":["go"]}
            """);
        final var merged = merger.merge(base, parse(support.mapper(), """
            {"provider":{"model":""},"sandbox":{"enabled":false,"filesystem":{"read":[]}},
             "maxLineLength":0,"resumeAliases":[]}
            """));
        assertEquals("", object(merged.get("provider")).get("model"));
        assertEquals("reference", object(merged.get("provider")).get("apiKey"));
        assertEquals(false, object(merged.get("sandbox")).get("enabled"));
        assertEquals(
                List.of(),
                object(object(merged.get("sandbox")).get("filesystem")).get("read"));
        assertEquals(
                List.of("/c"),
                object(object(merged.get("sandbox")).get("filesystem")).get("write"));
        assertEquals("0", merged.get("maxLineLength").toString());
        assertEquals(List.of(), merged.get("resumeAliases"));
    }

    @Test
    void providersMergeByStableIdAndDefinitionsReplaceCompletely() {
        final var merged = merger.merge(parse(support.mapper(), """
            {"provider":{"providers":[{"id":"a","model":"old","apiKey":"ref"},{"id":"b","model":"b"}]},
             "bestie":{"tasks":{"review":{"enabled":true,"extra":"old"},"other":{}}}}
            """), parse(support.mapper(), """
                    {"provider":{"providers":[{"id":"a","model":"new"}]},
                     "bestie":{"tasks":{"review":{"enabled":false}},"inheritance":{"removeProviderIds":["b"]}}}
                    """));
        final var providers = (List<?>) object(merged.get("provider")).get("providers");
        assertEquals(1, providers.size());
        assertEquals("new", object(providers.getFirst()).get("model"));
        assertEquals("ref", object(providers.getFirst()).get("apiKey"));
        final var tasks = object(object(merged.get("bestie")).get("tasks"));
        assertEquals(Map.of("enabled", false), tasks.get("review"));
        assertTrue(tasks.containsKey("other"));
    }

    @Test
    void removesInheritedDefinitionsButRejectsUnknownAndDuplicateIds() {
        final var base = parse(support.mapper(), "{\"bestie\":{\"tasks\":{\"a\":{},\"b\":{}}}}");
        final var merged = merger.merge(
                base, parse(support.mapper(), "{\"bestie\":{\"inheritance\":{\"removeTaskIds\":[\"a\"]}}}"));
        assertEquals(Map.of("b", Map.of()), object(object(merged.get("bestie")).get("tasks")));
        for (final var bad : List.of(
                "{\"bestie\":{\"inheritance\":{\"removeTaskIds\":[\"unknown\"]}}}",
                "{\"bestie\":{\"inheritance\":{\"removeTaskIds\":[\"a\",\"a\"]}}}",
                "{\"bestie\":{\"typo\":false}}",
                "{\"bestie\":{\"tasks\":{\"a\":{\"id\":\"b\"}}}}",
                "{\"provider\":{\"providers\":[{\"id\":\"a\"},{\"id\":\"a\"}]}}",
                "{\"provider-model\":\"bad\"}")) {
            assertThrows(IllegalArgumentException.class, () -> merger.merge(base, parse(support.mapper(), bad)), bad);
        }
    }

    @Test
    void bestieIdsAreStrict64ButProviderIdsKeepTheirLegacyGrammar() {
        final var longest = "a".repeat(64);
        final var legacy = "provider." + "a".repeat(119);
        final var base = Map.<String, Object>of(
                "bestie", Map.of("tasks", Map.of(longest, Map.of())),
                "provider", Map.of("providers", List.of(Map.of("id", legacy))));
        assertEquals(base, merger.merge(base, Map.of()));
        final var removed = merger.merge(
                base,
                Map.of(
                        "bestie",
                        Map.of(
                                "inheritance",
                                Map.of("removeTaskIds", List.of(longest), "removeProviderIds", List.of(legacy)))));
        assertEquals(Map.of(), object(object(removed.get("bestie")).get("tasks")));
        assertEquals(List.of(), object(removed.get("provider")).get("providers"));
        for (final var invalid : List.of("a".repeat(65), "task.name", "_task", "../task")) {
            for (final var collection :
                    List.of("projects", "executionPolicies", "tasks", "automations", "dataPolicies")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> merger.merge(Map.of(), Map.of("bestie", Map.of(collection, Map.of(invalid, Map.of())))));
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            Map.of(),
                            Map.of("bestie", Map.of("learning", Map.of("sources", Map.of(invalid, Map.of()))))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            base, Map.of("bestie", Map.of("inheritance", Map.of("removeTaskIds", List.of(invalid))))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            base,
                            Map.of("bestie", Map.of("tasks", Map.of(longest, Map.of("conflicts", List.of(invalid)))))));
        }
    }

    @Test
    void danglingReferencesAreRejectedAfterOverlayAndRemoval() {
        final var base = parse(
                support.mapper(),
                "{\"bestie\":{\"tasks\":{\"review\":{\"project\":\"p\",\"executionPolicy\":\"policy\"}}}}");
        assertThrows(IllegalArgumentException.class, () -> merger.merge(base, Map.of()));
        final var complete = merger.merge(
                base,
                parse(
                        support.mapper(),
                        "{\"bestie\":{\"projects\":{\"p\":{}},\"executionPolicies\":{\"policy\":{}}}}"));
        assertTrue(object(object(complete.get("bestie")).get("tasks")).containsKey("review"));
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(
                        complete,
                        parse(support.mapper(), "{\"bestie\":{\"inheritance\":{\"removeProjectIds\":[\"p\"]}}}")));
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(
                        Map.of(),
                        parse(
                                support.mapper(),
                                "{\"provider\":{\"providers\":[{\"id\":\"a\"}],\"defaultProvider\":\"unknown\"}}")));
    }

    @Test
    void rejectsDuplicateKeysNullAliasesAndExcessiveDepth() {
        for (final var bad : List.of(
                "[]",
                "{\"a\":null}",
                "{\"a\":1,\"a\":2}",
                "{\"a\":{\"x\":1,\"x\":2}}",
                "[null]",
                "{\"a\":".repeat(66) + "0" + "}".repeat(66))) {
            assertThrows(RuntimeException.class, () -> parse(support.mapper(), bad));
        }
        assertThrows(IllegalArgumentException.class, () -> parse(support.mapper(), "{\"a\":1,\"\\u0061\":2}"));
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(Map.of(), parse(support.mapper(), "{\"yca.bestie.home\":\"/tmp\"}")));
    }
}
