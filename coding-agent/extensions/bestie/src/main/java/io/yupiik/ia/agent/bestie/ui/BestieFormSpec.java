/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.fusion.json.JsonMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Presentation metadata shared with the Web. Never used to grant authority or to validate commands. */
record BestieFormSpec(String title, Map<String, Field> fields) {
    enum Type {
        TEXT,
        MULTILINE,
        BOOLEAN,
        CHOICE,
        TEXT_LIST,
        CHOICE_LIST,
        FUTURE_INSTANT,
        ANCHOR_INSTANT,
        TIMEZONE,
        LOCAL_TIME,
        OBJECT,
        LIST,
        DICTIONARY,
        INTEGER,
        SECRET_REFERENCE,
        TYPED_VALUE
    }

    record Field(String label, Type type, List<String> options, List<String> when, String help, String choiceKey) {}

    static Map<BestieManagement.Page, BestieFormSpec> load(final JsonMapper mapper) {
        final var forms = new EnumMap<BestieManagement.Page, BestieFormSpec>(BestieManagement.Page.class);
        try (final var stream = Objects.requireNonNull(
                BestieFormSpec.class.getResourceAsStream("/META-INF/bestie/form-spec.json"), "Bestie form metadata")) {
            object(mapper.fromString(Object.class, new String(stream.readAllBytes(), UTF_8)))
                    .forEach((id, raw) -> {
                        final var form = object(raw);
                        final var fields = new LinkedHashMap<String, Field>();
                        final var candidates = new ArrayList<Object>((List<?>) form.get("fields"));
                        candidates.addAll((List<?>) form.getOrDefault("detailFields", List.of()));
                        for (final var candidate : candidates) {
                            final var field = object(candidate);
                            final var key = (String) field.get("id");
                            if (fields.putIfAbsent(
                                            key,
                                            new Field(
                                                    (String) field.get("label"),
                                                    Type.valueOf((String) field.get("type")),
                                                    strings(field, "options"),
                                                    strings(field, "when"),
                                                    (String) field.getOrDefault("help", ""),
                                                    (String) field.get("choiceKey")))
                                    != null) {
                                throw new IllegalStateException("Duplicate form field: " + id + '.' + key);
                            }
                        }
                        forms.put(
                                BestieManagement.Page.fromId(id),
                                new BestieFormSpec((String) form.get("title"), Collections.unmodifiableMap(fields)));
                    });
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return Map.copyOf(forms);
    }

    private static List<String> strings(final Map<String, Object> field, final String key) {
        return ((List<?>) field.getOrDefault(key, List.of()))
                .stream().map(String.class::cast).toList();
    }
}
