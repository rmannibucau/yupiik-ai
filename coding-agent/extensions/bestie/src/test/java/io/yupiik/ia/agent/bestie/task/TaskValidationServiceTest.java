/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TaskValidationServiceTest {
    @Test
    void enrichmentRequiresMatchingExplicitToolSelections() {
        final var off = new TaskDefinition.Enrichment(false, false);
        final var graph = new TaskDefinition.Enrichment(true, false);
        final var maven = new TaskDefinition.Enrichment(false, true);
        final var both = new TaskDefinition.Enrichment(true, true);
        TaskValidationService.validateEnrichment(null, null);
        TaskValidationService.validateEnrichment(off, List.of("read"));
        TaskValidationService.validateEnrichment(graph, List.of("code_resolve"));
        TaskValidationService.validateEnrichment(maven, List.of("maven_knowledge_content"));
        TaskValidationService.validateEnrichment(both, List.of("code_resolve", "maven_knowledge_content"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskValidationService.validateEnrichment(null, List.of("code_resolve")));
        assertThrows(
                IllegalArgumentException.class, () -> TaskValidationService.validateEnrichment(graph, List.of("read")));
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskValidationService.validateEnrichment(both, List.of("maven_knowledge_content")));
    }

    private final TaskValidationService validator = new TaskValidationService();

    @Test
    void opaqueIdentifiersHaveExactAsciiAndLengthBoundaries() {
        for (final var id : List.of("a", "A0_-", "a".repeat(64))) {
            assertDoesNotThrow(() -> TaskValidationService.identifier(id, "id"));
        }
        for (final var id : List.of("", "_a", "-a", "a".repeat(65), "../a", "a/b", "a.b", "a\\b", "é", "a\n", "a b")) {
            assertThrows(
                    TaskValidationService.ValidationException.class,
                    () -> TaskValidationService.identifier(id, "id"),
                    id);
        }
    }

    @Test
    void transitiveOwnershipPreservesOmittedVersusExplicitEmptySelections() {
        final var models = new ArrayList<>(List.of("model"));
        final var exceptions =
                new ArrayList<>(List.of(new TaskDefinition.ProviderException("source", "policy", "revision", models)));
        final var refs = new ArrayList<>(List.of(new TaskDefinition.Reference("skill", "skill", false)));
        final var scopes = new ArrayList<TaskDefinition.Scope>();
        final var knowledge = new TaskDefinition.Knowledge(scopes, refs, exceptions);
        final var skills = new ArrayList<>(List.of("skill"));
        final var inputs =
                new HashMap<>(Map.of("flag", new TaskDefinition.Input("boolean", false, null, null, null, null)));
        final var task = task(skills, knowledge, inputs, limits(10), null);
        models.clear();
        refs.clear();
        exceptions.clear();
        scopes.add(new TaskDefinition.Scope("owner-global", null));
        skills.clear();
        inputs.clear();
        assertEquals(List.of("skill"), task.skills());
        assertEquals(1, task.inputs().size());
        assertEquals(List.of(), task.knowledge().scopes());
        assertEquals(
                List.of("model"),
                task.knowledge().providerExceptions().getFirst().allowedModelRefs());
        assertThrows(
                UnsupportedOperationException.class,
                () -> task.knowledge()
                        .providerExceptions()
                        .getFirst()
                        .allowedModelRefs()
                        .clear());
        assertThrows(UnsupportedOperationException.class, () -> task.inputs().clear());
        assertThrows(UnsupportedOperationException.class, () -> task.skills().clear());
        assertNull(task(null, null, null, limits(10), null).knowledge());
        final var set = new HashSet<>(Set.of("agent"));
        final var catalog = new HashMap<String, TaskValidationService.KnowledgeItem>();
        final var bindings = new TaskValidationService.Bindings(
                set,
                Set.of("project"),
                Set.of("policy"),
                Set.of("model"),
                Set.of(),
                Set.of(),
                Map.of(),
                catalog,
                "definition");
        set.clear();
        catalog.put("skill", new TaskValidationService.KnowledgeItem("skill", "available"));
        assertEquals(Set.of("agent"), bindings.agents());
        assertTrue(bindings.knowledge().isEmpty());
    }

    @Test
    void requiredDefaultsLegacyOverrideDuplicatesAndReferenceBounds() {
        final var declaration = new TaskDefinition.Knowledge(
                null,
                List.of(
                        new TaskDefinition.Reference("skill", "skill", false),
                        new TaskDefinition.Reference("memory", "memory", null)),
                null);
        final var normalized =
                validator.normalizeKnowledge(task(List.of("skill"), declaration, null, limits(10), null));
        assertEquals(
                List.of(
                        new TaskDefinition.Reference("skill", "skill", false),
                        new TaskDefinition.Reference("memory", "memory", true)),
                normalized);
        assertTrue(validator
                .normalizeKnowledge(task(List.of("skill"), null, null, limits(10), null))
                .getFirst()
                .required());
        final var duplicate = new TaskDefinition.Knowledge(
                null,
                List.of(
                        new TaskDefinition.Reference("skill", "skill", true),
                        new TaskDefinition.Reference("skill", "skill", false)),
                null);
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.normalizeKnowledge(task(null, duplicate, null, limits(10), null)));
        final var conflict = new TaskDefinition.Knowledge(
                null, List.of(new TaskDefinition.Reference("memory", "skill", false)), null);
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.normalizeKnowledge(task(List.of("skill"), conflict, null, limits(10), null)));
        final var refs = new ArrayList<TaskDefinition.Reference>();
        for (int i = 0; i < 256; i++) {
            refs.add(new TaskDefinition.Reference("memory", "m" + i, false));
        }
        final var boundary = new TaskDefinition.Knowledge(null, refs, null);
        assertEquals(
                256,
                validator
                        .normalizeKnowledge(task(null, boundary, null, limits(10), null))
                        .size());
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.normalizeKnowledge(task(List.of("skill"), boundary, null, limits(10), null)));
        refs.add(new TaskDefinition.Reference("memory", "extra", false));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.normalizeKnowledge(
                        task(null, new TaskDefinition.Knowledge(null, refs, null), null, limits(10), null)));
    }

    @Test
    void optionalOmissionsNeverWeakenRequiredOrRevokedAdmittedPins() {
        final var required = task(List.of("skill"), null, null, limits(10), null);
        assertCode(
                "invalid-definition",
                () -> validator.validate("task", required, Map.of(), bindings(Map.of(), "definition")));
        assertCode("not-ready", () -> validator.validate("task", required, Map.of(), bindings(Map.of(), "admission")));
        assertCode(
                "incompatible-knowledge",
                () -> validator.validate(
                        "task",
                        required,
                        Map.of(),
                        bindings(
                                Map.of("skill", new TaskValidationService.KnowledgeItem("skill", "incompatible")),
                                "admission")));
        final var optional = task(
                List.of("skill"),
                new TaskDefinition.Knowledge(
                        null, List.of(new TaskDefinition.Reference("skill", "skill", false)), null),
                null,
                limits(10),
                null);
        final var omitted = validator.validate("task", optional, Map.of(), bindings(Map.of(), "definition"));
        assertEquals(1, omitted.warnings().size());
        assertFalse(omitted.references().getFirst().required());
        assertCode(
                "invalid-definition",
                () -> validator.validate(
                        "task",
                        optional,
                        Map.of(),
                        bindings(
                                Map.of("skill", new TaskValidationService.KnowledgeItem("memory", "available")),
                                "definition")));
        assertCode(
                "revoked",
                () -> validator.validate(
                        "task",
                        optional,
                        Map.of(),
                        bindings(
                                Map.of("skill", new TaskValidationService.KnowledgeItem("skill", "revoked")),
                                "admitted")));
        assertTrue(validator
                .validate(
                        "task",
                        optional,
                        Map.of(),
                        bindings(
                                Map.of("skill", new TaskValidationService.KnowledgeItem("skill", "available")),
                                "definition"))
                .warnings()
                .isEmpty());
    }

    @Test
    void literalTypedInputsHaveUtf8AndLongBoundariesWithoutExpressionsOrAuthority() {
        final var schema = Map.of(
                "text", new TaskDefinition.Input("string", true, null, 4L, null, null),
                "number", new TaskDefinition.Input("integer", true, null, null, Long.MIN_VALUE, Long.MAX_VALUE),
                "flag",
                        new TaskDefinition.Input(
                                "boolean",
                                false,
                                new TaskDefinition.Value("boolean", null, null, false),
                                null,
                                null,
                                null));
        final var values = Map.of(
                "text",
                new TaskDefinition.Value("string", "éé", null, null),
                "number",
                new TaskDefinition.Value("integer", null, Long.MAX_VALUE, null));
        final var result = validator.validateInputs(schema, values);
        assertEquals(Long.MAX_VALUE, result.get("number").integerValue());
        assertEquals(false, result.get("flag").booleanValue());
        assertThrows(UnsupportedOperationException.class, () -> result.clear());
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateInputs(
                        schema,
                        Map.of(
                                "text",
                                new TaskDefinition.Value("string", "ééa", null, null),
                                "number",
                                values.get("number"))));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateInputs(
                        schema,
                        Map.of(
                                "text",
                                new TaskDefinition.Value("string", "ok", 1L, null),
                                "number",
                                values.get("number"))));
        assertThrows(TaskValidationService.ValidationException.class, () -> validator.validateInputs(schema, Map.of()));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateInputs(
                        schema, Map.of("executionPolicy", new TaskDefinition.Value("string", "admin", null, null))));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateInputs(
                        Map.of("x", new TaskDefinition.Input("expression", false, null, null, null, null)), Map.of()));
        final var nulls = new HashMap<String, TaskDefinition.Value>();
        nulls.put("flag", null);
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateInputs(Map.of("flag", schema.get("flag")), nulls));
    }

    @Test
    void durationsContinuationAndBudgetsAreFinitePositiveAndCannotWidenCeilings() {
        assertDoesNotThrow(() -> validator.validateWithinCeiling(limits(Long.MAX_VALUE), limits(Long.MAX_VALUE)));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateWithinCeiling(limits(11), limits(10)));
        for (final var duration : List.of("", "0", "PT0S", "-PT1S", "PT-1S", "P1M", "P999999999999999999999D")) {
            assertThrows(
                    TaskValidationService.ValidationException.class,
                    () -> TaskValidationService.duration(duration, "duration"));
        }
        assertThrows(TaskValidationService.ValidationException.class, () -> validator.validateLimits(limits(0)));
        assertDoesNotThrow(
                () -> validator.validateContinuation(new TaskDefinition.Continuation(4L, "PT1M", "PT5M"), limits(10)));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateContinuation(new TaskDefinition.Continuation(0L, "PT1M", "PT5M"), limits(10)));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateContinuation(new TaskDefinition.Continuation(4L, "PT1M", "PT30S"), limits(10)));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateContinuation(new TaskDefinition.Continuation(4L, "PT1H", null), limits(10)));
        assertDoesNotThrow(() -> validator.validateReportCeiling(
                new TaskDefinition.Reports(true, true, 5242880L, "P3D"), true, 5242880, "P7D"));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateReportCeiling(
                        new TaskDefinition.Reports(true, true, 5242881L, "P3D"), true, 5242880, "P7D"));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateReportCeiling(
                        new TaskDefinition.Reports(true, true, 1L, "P8D"), true, 5242880, "P7D"));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validateReportCeiling(
                        new TaskDefinition.Reports(true, true, 1L, null), false, 5242880, "P7D"));
    }

    private TaskDefinition task(
            final List<String> skills,
            final TaskDefinition.Knowledge knowledge,
            final Map<String, TaskDefinition.Input> inputs,
            final TaskDefinition.Limits limits,
            final TaskDefinition.Continuation continuation) {
        return new TaskDefinition(
                "Task",
                "agent",
                skills,
                null,
                "project",
                null,
                "Do the authorized work",
                "policy",
                "BUILD",
                inputs,
                null,
                "model",
                List.of(),
                knowledge,
                limits,
                continuation,
                null,
                List.of(),
                new TaskDefinition.Delivery("agent-inbox"));
    }

    private TaskDefinition.Limits limits(final long requests) {
        return new TaskDefinition.Limits("PT1H", null, null, requests, 1000L, 1000L, 100L, 65536L, 16777216L);
    }

    private TaskValidationService.Bindings bindings(
            final Map<String, TaskValidationService.KnowledgeItem> knowledge, final String phase) {
        return new TaskValidationService.Bindings(
                Set.of("agent"),
                Set.of("project"),
                Set.of("policy"),
                Set.of("model"),
                Set.of(),
                Set.of(),
                Map.of(),
                knowledge,
                phase);
    }

    private void assertCode(final String code, final Runnable action) {
        assertEquals(
                code,
                assertThrows(TaskValidationService.ValidationException.class, action::run)
                        .code());
    }
}
