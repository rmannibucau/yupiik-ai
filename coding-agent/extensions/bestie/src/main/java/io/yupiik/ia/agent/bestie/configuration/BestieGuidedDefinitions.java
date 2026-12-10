/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Surgical edits of owner definitions, including agent lists that cannot round-trip through a redacted draft. */
final class BestieGuidedDefinitions {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern MODEL_REF = Pattern.compile("\\$[A-Za-z0-9_.-]+/[^\\s]+");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "agents", Set.of("prompt", "description"),
            "projects", Set.of("path", "foreground"),
            "executionPolicies", Set.of("tools"),
            "dataPolicies", Set.of("allowedModelRefs"));

    private BestieGuidedDefinitions() {
        // utility
    }

    static boolean accepts(final Object op) {
        return "create-definition".equals(op) || "edit-definition".equals(op);
    }

    static Map<String, Object> metadata(final Map<String, Object> base, final Map<String, Object> overlay) {
        return Map.of(
                "base",
                ids(base),
                "overlay",
                ids(overlay),
                "overlayInheritsAgents",
                !overlay.containsKey("agents") && base.get("agents") instanceof List<?> agents && !agents.isEmpty());
    }

    private static Map<String, List<String>> ids(final Map<String, Object> document) {
        final var ids = new LinkedHashMap<String, List<String>>();
        for (final var kind : FIELDS.keySet()) {
            final var keys = "agents".equals(kind)
                    ? agents(document).stream().map(agent -> object(agent).get("name"))
                    : records(document, kind).keySet().stream();
            ids.put(
                    kind,
                    keys.filter(it -> it instanceof String id && ID.matcher(id).matches())
                            .map(String.class::cast)
                            .distinct()
                            .sorted()
                            .limit(1000)
                            .toList());
        }
        return ids;
    }

    record Operation(boolean base, boolean create, String kind, String id, Map<String, Object> patch) {
        static Operation parse(final Map<String, Object> operation) {
            if (!operation.keySet().equals(Set.of("op", "layer", "kind", "id", "value"))
                    || !(operation.get("kind") instanceof String kind)
                    || !FIELDS.containsKey(kind)
                    || !(operation.get("id") instanceof String id)
                    || !ID.matcher(id).matches()
                    || !("base".equals(operation.get("layer")) || "overlay".equals(operation.get("layer")))) {
                throw invalid();
            }
            final var patch = object(operation.get("value"));
            final var create = "create-definition".equals(operation.get("op"));
            if (patch.isEmpty()
                    || !FIELDS.get(kind).containsAll(patch.keySet())
                    || (create
                            && !patch.containsKey(
                                    switch (kind) {
                                        case "agents" -> "prompt";
                                        case "projects" -> "path";
                                        case "executionPolicies" -> "tools";
                                        default -> "allowedModelRefs";
                                    }))) {
                throw invalid();
            }
            patch.forEach((key, value) -> {
                final var valid =
                        switch (key) {
                            case "prompt", "path" -> text(value) && !((String) value).isBlank();
                            case "description" -> text(value);
                            case "foreground" -> value instanceof Boolean;
                            case "tools", "allowedModelRefs" ->
                                value instanceof List<?> list
                                        && list.size() <= 256
                                        && list.stream()
                                                .allMatch(item -> text(item)
                                                        && !((String) item).isBlank()
                                                        && (!"allowedModelRefs".equals(key)
                                                                || MODEL_REF
                                                                        .matcher((String) item)
                                                                        .matches()));
                            default -> false;
                        };
                if (!valid) {
                    throw invalid();
                }
            });
            return new Operation("base".equals(operation.get("layer")), create, kind, id, patch);
        }

        Map<String, Object> apply(final Map<String, Object> source, final Map<String, Object> effective) {
            if (create && find(effective) != null) {
                throw invalid();
            }
            final var current = find(source);
            if (create != (current == null)) {
                throw invalid();
            }
            final var root = new LinkedHashMap<>(source);
            final var replacement = new LinkedHashMap<>(current == null ? Map.<String, Object>of() : current);
            replacement.putAll(patch);
            if ("agents".equals(kind)) {
                if (!source.containsKey("agents") && !base && !agents(effective).isEmpty()) {
                    throw invalid(); // Adding an overlay list must not erase inherited agents.
                }
                replacement.put("name", id);
                if ("".equals(replacement.get("description"))) {
                    replacement.remove("description");
                }
                final var entries = new ArrayList<Object>(agents(source));
                if (create) {
                    entries.add(replacement);
                } else {
                    entries.set(entries.indexOf(current), replacement);
                }
                root.put("agents", entries);
            } else {
                final var bestie = new LinkedHashMap<>(object(source.getOrDefault("bestie", Map.of())));
                final var entries = new LinkedHashMap<>(records(source, kind));
                entries.put(id, replacement);
                bestie.put(kind, entries);
                root.put("bestie", bestie);
            }
            return root;
        }

        void requireEffectiveCreation(final Map<String, Object> source, final Map<String, Object> effective) {
            if (create && !find(source).equals(find(effective))) {
                throw invalid();
            }
        }

        private Map<String, Object> find(final Map<String, Object> source) {
            if ("agents".equals(kind)) {
                final var matching = agents(source).stream()
                        .map(BestieConfigurationDocument::object)
                        .filter(it -> id.equals(it.get("name")))
                        .limit(2)
                        .toList();
                if (matching.size() > 1) {
                    throw invalid();
                }
                return matching.isEmpty() ? null : matching.getFirst();
            }
            final var entry = records(source, kind).get(id);
            return entry == null ? null : object(entry);
        }
    }

    private static List<?> agents(final Map<String, Object> document) {
        if (document.getOrDefault("agents", List.of()) instanceof List<?> list) {
            return list;
        }
        throw invalid();
    }

    private static Map<String, Object> records(final Map<String, Object> source, final String kind) {
        return object(object(source.getOrDefault("bestie", Map.of())).getOrDefault(kind, Map.of()));
    }

    private static boolean text(final Object value) {
        return value instanceof String text
                && !"<redacted>".equals(text)
                && text.length() <= 65536
                && text.indexOf('\0') < 0;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid guided definition");
    }
}
