/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.ui.BestieTuiContribution.escape;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/** Drafts literals only. Admission and final input validation remain server-owned. */
record BestieTuiRunInputs(JsonMapper mapper, ShellEnv env) {
    private static final String REVIEW = "Review exact run request";
    private static final String ADVANCED = "Advanced JSON";
    private static final String UNSET = "Unset (use task default if configured)";
    private static final Map<String, String> VALUE_KEYS =
            Map.of("string", "stringValue", "integer", "integerValue", "boolean", "booleanValue");

    CompletionStage<Optional<Map<String, Object>>> edit(final Object declarations) {
        return declarations instanceof Map<?, ?> declared
                ? fields(declared, new LinkedHashMap<>())
                : advanced(Map.of());
    }

    private CompletionStage<Optional<Map<String, Object>>> fields(
            final Map<?, ?> declared, final Map<String, Object> values) {
        final var editable = new LinkedHashMap<String, Map.Entry<String, Map<?, ?>>>();
        declared.forEach((key, declaration) -> {
            if (key instanceof String name
                    && declaration instanceof Map<?, ?> spec
                    && spec.get("type") instanceof String type
                    && VALUE_KEYS.containsKey(type)) {
                final var label = "Input " + escape(name) + " - " + type
                        + (Boolean.TRUE.equals(spec.get("required")) ? ", required" : ", optional")
                        + (spec.get("defaultValue") != null ? ", task default configured" : "")
                        + (values.containsKey(name) ? " (set)" : " (unset)");
                editable.put(label, Map.entry(name, spec));
            }
        });
        final var options = new ArrayList<String>();
        options.add(REVIEW);
        options.addAll(editable.keySet());
        options.add(ADVANCED);
        final var title = declared.isEmpty()
                ? "This task declares no inputs"
                : "Run inputs - omitted values use task defaults. "
                        + (editable.size() < declared.size() ? "Unsupported declarations require Advanced JSON. " : "")
                        + "Esc cancels";
        return env.io().pick(title, options).thenCompose(selection -> {
            if (selection.isEmpty()) {
                return completedFuture(Optional.empty());
            }
            if (ADVANCED.equals(selection.get())) {
                return advanced(values);
            }
            if (REVIEW.equals(selection.get())) {
                final var missing = editable.values().stream()
                        .filter(field -> Boolean.TRUE.equals(field.getValue().get("required"))
                                && field.getValue().get("defaultValue") == null
                                && !values.containsKey(field.getKey()))
                        .map(field -> escape(field.getKey()))
                        .toList();
                if (!missing.isEmpty()) {
                    env.frontend().transcript("Set required Run inputs before review: " + String.join(", ", missing));
                    return fields(declared, values);
                }
                return completedFuture(Optional.of(Map.of("values", values)));
            }
            final var field = editable.get(selection.get());
            if (field == null) {
                return completedFuture(Optional.empty());
            }
            return literal(field.getKey(), field.getValue(), values)
                    .thenCompose(updated -> updated ? fields(declared, values) : completedFuture(Optional.empty()));
        });
    }

    private CompletionStage<Boolean> literal(
            final String name, final Map<?, ?> spec, final Map<String, Object> values) {
        final var type = (String) spec.get("type");
        final var options = "boolean".equals(type) ? List.of("True", "False", UNSET) : List.of("Enter literal", UNSET);
        return env.io()
                .pick("Input " + escape(name) + " - Esc cancels the draft", options)
                .thenCompose(selected -> {
                    if (selected.isEmpty() || !options.contains(selected.get())) {
                        return completedFuture(false);
                    }
                    if (UNSET.equals(selected.get())) {
                        values.remove(name);
                        return completedFuture(true);
                    }
                    if ("boolean".equals(type)) {
                        values.put(name, Map.of("type", type, "booleanValue", "True".equals(selected.get())));
                        return completedFuture(true);
                    }
                    return text(name, type, spec).thenApply(value -> {
                        value.ifPresent(item -> values.put(name, Map.of("type", type, VALUE_KEYS.get(type), item)));
                        return value.isPresent();
                    });
                });
    }

    private CompletionStage<Optional<Object>> text(final String name, final String type, final Map<?, ?> spec) {
        final var string = "string".equals(type);
        final long maxBytes = spec.get("maxBytes") instanceof Number max ? max.longValue() : Long.MAX_VALUE;
        final long minimum = spec.get("minimum") instanceof Number min ? min.longValue() : Long.MIN_VALUE;
        final long maximum = spec.get("maximum") instanceof Number max ? max.longValue() : Long.MAX_VALUE;
        final var hint = string
                ? "empty line sets empty text; use Advanced JSON for multiline"
                        + (maxBytes == Long.MAX_VALUE ? "" : "; max " + maxBytes + " UTF-8 bytes")
                : "whole number from " + minimum + " to " + maximum;
        return env.io()
                .readLine(escape(name) + " (" + hint + "; Esc cancels): ")
                .thenCompose(value -> {
                    if (value.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    try {
                        final var raw = value.get();
                        if (string && raw.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
                            return completedFuture(Optional.of(raw));
                        }
                        if (!string) {
                            final var number = Long.parseLong(raw);
                            if (number >= minimum && number <= maximum) {
                                return completedFuture(Optional.of(number));
                            }
                        }
                    } catch (final NumberFormatException invalid) {
                        // Retry the local field, never an admission request.
                    }
                    env.frontend().transcript("Invalid literal; " + hint + ".");
                    return text(name, type, spec);
                });
    }

    private CompletionStage<Optional<Map<String, Object>>> advanced(final Map<String, Object> values) {
        final var current = Map.<String, Object>of("values", values);
        env.frontend().transcript("Current Run JSON: " + escape(mapper.toString(current)));
        return env.io()
                .readLine("Explicit JSON input (RUN: values; Enter keeps current; Esc cancels): ")
                .thenCompose(value -> {
                    if (value.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    if (value.get().isBlank()) {
                        return completedFuture(Optional.of(current));
                    }
                    try {
                        return completedFuture(Optional.of(parse(mapper, value.get())));
                    } catch (final IllegalArgumentException | IllegalStateException invalid) {
                        env.frontend().transcript("Invalid Run JSON object. No request was made.");
                        return advanced(values);
                    }
                });
    }
}
