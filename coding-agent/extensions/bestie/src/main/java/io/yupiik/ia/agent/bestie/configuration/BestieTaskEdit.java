/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.freeze;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger.validateReportStylesheetApprovals;

import io.yupiik.ia.agent.bestie.task.TaskDefinition.Recovery;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A deliberately narrow management projection, not a redacted copy of arbitrary owner data. */
public final class BestieTaskEdit {
    private static final String HIDDEN = "<redacted>";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern DURATION = Pattern.compile(
            "P(?:[0-9]{1,14}D)?(?:T(?:[0-9]{1,14}H)?(?:[0-9]{1,14}M)?(?:[0-9]{1,14}(?:\\.[0-9]{1,9})?S)?)?");
    private static final Set<String> MODES = Set.of("PLAN", "BUILD");
    private static final Set<String> EDITABLE =
            Set.of("mode", "agent", "project", "executionPolicy", "enabled", "independentRuns");
    private static final Set<String> DRAFT_TEXT = Set.of("name", "prompt");
    private static final Set<String> DURATIONS =
            Set.of("maxDuration", "maxInvocationDuration", "minDelay", "defaultDelay", "retention");
    private static final Set<String> OPAQUE = Set.of(
            "name",
            "prompt",
            "workspace",
            "inputs",
            "restrictions",
            "knowledge",
            "delivery",
            "modelRef",
            "compactionModelRef",
            "fallbackModelRefs",
            "skills",
            "instructions",
            "conflicts");
    private static final Map<String, Set<String>> CONTROLS = Map.of(
            "limits",
                    Set.of(
                            "maxDuration",
                            "maxInvocationDuration",
                            "maxModelRoundsPerInvocation",
                            "maxRequests",
                            "maxInputTokens",
                            "maxOutputTokens",
                            "estimatedTokenBudget",
                            "maxToolCalls",
                            "maxResultBytes",
                            "maxArtifactBytes"),
            "continuation", Set.of("maxInvocations", "minDelay", "defaultDelay"),
            "recovery", Set.of("onUnconfirmedEffects"),
            "reports", Set.of("enabled", "required", "maxReportBytes", "retention", "stylesheets"),
            "enrichment", Set.of("structuralCodeGraph", "mavenRepositoryKnowledge"));

    private BestieTaskEdit() {}

    public static Map<String, Object> project(final Map<String, Object> effective, final Map<String, Object> task) {
        final var bestie = section(effective.get("bestie"));
        final var result = new LinkedHashMap<String, Object>();
        task.forEach((key, value) -> {
            switch (key) {
                case "mode" -> result.put(key, value instanceof String mode && MODES.contains(mode) ? mode : HIDDEN);
                case "agent", "project", "executionPolicy" ->
                    result.put(key, knownReference(effective, bestie, key, value) ? value : HIDDEN);
                case "enabled", "independentRuns" -> result.put(key, value instanceof Boolean ? value : HIDDEN);
                default -> {
                    if (CONTROLS.containsKey(key)) {
                        result.put(key, projectControls(CONTROLS.get(key), value));
                    } else if (OPAQUE.contains(key)) {
                        result.put(key, HIDDEN);
                    }
                    // Unknown properties, including their keys, are never projected.
                }
            }
        });
        return result;
    }

    /** The explicit editor can read saved instructions; ordinary observations still withhold them. */
    static Map<String, Object> draft(final Map<String, Object> effective, final Map<String, Object> task) {
        final var result = new LinkedHashMap<String, Object>();
        project(effective, task).forEach((key, value) -> {
            if (DRAFT_TEXT.contains(key)) {
                if (task.get(key) instanceof String text && !text.isBlank() && !HIDDEN.equals(text)) {
                    result.put(key, text);
                }
            } else if (!HIDDEN.equals(value)) {
                if (CONTROLS.containsKey(key)) {
                    final var fields = new LinkedHashMap<>(object(value));
                    fields.values().removeIf(HIDDEN::equals);
                    result.put(key, fields);
                } else {
                    result.put(key, value);
                }
            }
        });
        return result;
    }

    static Map<String, Object> replaceVisible(
            final Map<String, Object> effective, final Map<String, Object> task, final Map<String, Object> draft) {
        final var visible = project(effective, task);
        final var result = new LinkedHashMap<>(task);
        visible.forEach((key, value) -> {
            if (!HIDDEN.equals(value) && !CONTROLS.containsKey(key)) {
                result.remove(key);
            }
        });
        draft.forEach((key, value) -> {
            if ("workspaceMode".equals(key)) {
                if (!"managed".equals(value) || task.get("workspace") == null) {
                    throw withheld();
                }
                result.remove("workspace");
                return;
            }
            if (DRAFT_TEXT.contains(key)) {
                if (!(value instanceof String text) || text.isBlank() || HIDDEN.equals(text)) {
                    throw withheld();
                }
                result.put(key, value);
                return;
            }
            if (HIDDEN.equals(visible.get(key)) || !(CONTROLS.containsKey(key) || EDITABLE.contains(key))) {
                throw withheld();
            }
            if (!CONTROLS.containsKey(key)) {
                if ("independentRuns".equals(key) && !(value instanceof Boolean)) {
                    throw new IllegalArgumentException("Expected boolean independentRuns");
                }
                result.put(key, value);
            }
        });
        CONTROLS.forEach((key, controls) -> {
            if (HIDDEN.equals(visible.get(key)) || (!task.containsKey(key) && !draft.containsKey(key))) {
                return;
            }
            final var next = new LinkedHashMap<>(section(task.get(key)));
            final var shown = section(visible.get(key));
            shown.forEach((field, value) -> {
                if (!HIDDEN.equals(value)) {
                    next.remove(field);
                }
            });
            if (draft.containsKey(key)) {
                object(draft.get(key)).forEach((field, value) -> {
                    if (!controls.contains(field)
                            || HIDDEN.equals(shown.get(field))
                            || ("onUnconfirmedEffects".equals(field) && !Recovery.valid(value))) {
                        throw withheld();
                    }
                    if ("stylesheets".equals(field)) {
                        validateReportStylesheetApprovals(value);
                    }
                    next.put(field, value);
                });
            }
            if (!next.isEmpty() || draft.containsKey(key)) {
                result.put(key, next);
            } else {
                result.remove(key);
            }
        });
        return result;
    }

    private static IllegalArgumentException withheld() {
        return new IllegalArgumentException("This task field is not editable in a protected management edit");
    }

    private static boolean knownReference(
            final Map<String, Object> effective,
            final Map<String, Object> bestie,
            final String key,
            final Object value) {
        if (!(value instanceof String id) || !ID.matcher(id).matches()) {
            return false;
        }
        return switch (key) {
            case "agent" ->
                effective.get("agents") instanceof List<?> agents
                        && agents.stream()
                                .anyMatch(agent -> id.equals(section(agent).get("name")));
            case "project" -> section(bestie.get("projects")).containsKey(id);
            default -> section(bestie.get("executionPolicies")).containsKey(id);
        };
    }

    private static Object projectControls(final Set<String> keys, final Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return HIDDEN;
        }
        final var result = new LinkedHashMap<String, Object>();
        keys.stream().sorted().filter(map::containsKey).forEach(key -> {
            final var field = map.get(key);
            if ("onUnconfirmedEffects".equals(key)) {
                result.put(key, Recovery.valid(field) ? field : HIDDEN);
                return;
            }
            if ("stylesheets".equals(key)) {
                // Never expose malformed approvals or any of their nested keys.
                try {
                    validateReportStylesheetApprovals(field);
                    result.put(key, freeze(field));
                } catch (final IllegalArgumentException invalid) {
                    result.put(key, HIDDEN);
                }
                return;
            }
            result.put(
                    key,
                    field instanceof Boolean
                                    || (field instanceof Number number && safeNumber(number))
                                    || (DURATIONS.contains(key)
                                            && field instanceof String text
                                            && DURATION.matcher(text).matches())
                            ? field
                            : HIDDEN);
        });
        return result;
    }

    private static boolean safeNumber(final Number number) {
        final var decimal = new BigDecimal(number.toString());
        return Double.isFinite(number.doubleValue())
                && decimal.abs().compareTo(BigDecimal.valueOf(9_007_199_254_740_991L)) <= 0
                && decimal.compareTo(BigDecimal.valueOf(number.doubleValue())) == 0;
    }

    private static Map<String, Object> section(final Object value) {
        return value instanceof Map<?, ?> ? object(value) : Map.of();
    }
}
