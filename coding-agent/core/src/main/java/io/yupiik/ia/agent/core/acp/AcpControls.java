/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Immutable snapshot of the selectors advertised for an ACP session. */
public final class AcpControls {
    private static final String MODE = "mode";
    private static final String COLLABORATION_MODE = "collaboration_mode";
    private static final String APPROVAL_MODE = "_approval_mode";
    private static final String BOOLEAN = "boolean";
    private static final List<Choice> BOOLEAN_CHOICES =
            List.of(new Choice("false", "False"), new Choice("true", "True"));
    private static final AcpControls EMPTY = new AcpControls(List.of(), null);

    private final List<Config> config;
    private final Option legacyMode;
    private final List<Option> options;
    private final Map<String, String> staged;

    private AcpControls(final List<Config> config, final Option legacyMode) {
        this(config, legacyMode, null);
    }

    private AcpControls(final List<Config> config, final Option legacyMode, final Map<String, String> staged) {
        this.config = config;
        this.legacyMode = legacyMode;
        this.staged = staged;
        final var visible = new ArrayList<Option>();
        config.forEach(entry -> {
            final var option = entry.option();
            visible.add(
                    staged != null && staged.containsKey(option.id())
                            ? new Option(
                                    option.id(),
                                    option.category(),
                                    option.name(),
                                    staged.get(option.id()),
                                    option.choices())
                            : option);
        });
        if (legacyMode != null && visible.stream().noneMatch(o -> MODE.equals(o.category()) || MODE.equals(o.id()))) {
            visible.add(legacyMode);
        }
        this.options = List.copyOf(visible);
    }

    public static AcpControls empty() {
        return EMPTY;
    }

    /** Selectors in peer order, with normalized UI categories and unchanged wire IDs. */
    public List<Option> options() {
        return options;
    }

    public record Option(String id, String category, String name, String value, List<Choice> choices) {
        public Option {
            choices = List.copyOf(choices);
        }
    }

    public record Choice(String id, String name) {}

    /** True for advisory model/variant choices before setup; values may be locally staged. */
    public boolean isPreview() {
        return staged != null;
    }

    static AcpControls preview(final Map<String, Object> response) {
        final var selectors = EMPTY.configuration(response.get("configOptions")).config.stream()
                .filter(it -> !it.booleanValue()
                        && !it.option().choices().isEmpty()
                        && ("model".equals(it.option().category())
                                || "thought_level".equals(it.option().category())))
                .toList();
        return selectors.isEmpty() ? EMPTY : new AcpControls(selectors, null, Map.of());
    }

    AcpControls stage(final String id, final String value) {
        choice(id, value);
        final var next = new LinkedHashMap<>(staged);
        next.put(id, value);
        return new AcpControls(config, null, Map.copyOf(next));
    }

    List<Map<String, Object>> initialSettings() {
        // Preserve peer order: selecting a model can change which variants are available.
        return config.stream()
                .map(it -> it.option().id())
                .filter(id -> staged != null && staged.containsKey(id))
                .map(id -> Map.<String, Object>of("configId", id, "value", staged.get(id)))
                .toList();
    }

    static AcpControls initial(final Map<String, Object> response) {
        Option mode = null;
        if (response.get("modes") instanceof Map<?, ?> modes
                && modes.get("currentModeId") instanceof String current
                && modes.get("availableModes") instanceof List<?> available) {
            final var choices = new LinkedHashMap<String, Choice>();
            available.forEach(item -> addChoice(choices, item, "id"));
            if (!choices.isEmpty()) {
                mode = new Option(MODE, MODE, "Mode", current, List.copyOf(choices.values()));
            }
        }
        return (mode == null ? EMPTY : new AcpControls(List.of(), mode)).configuration(response.get("configOptions"));
    }

    AcpControls configuration(final Object snapshot) {
        if (!(snapshot instanceof List<?> entries)) {
            return this;
        }
        final var next = new LinkedHashMap<String, Config>();
        for (final var entry : entries) {
            if (!(entry instanceof Map<?, ?> fields)
                    || !(fields.get("id") instanceof String id)
                    || id.isBlank()
                    || !(fields.get("name") instanceof String name)) {
                continue;
            }
            final var category = fields.get("category") instanceof String value ? value : null;
            if ("select".equals(fields.get("type"))
                    && fields.get("currentValue") instanceof String current
                    && fields.get("options") instanceof List<?> available) {
                final var choices = new LinkedHashMap<String, Choice>();
                for (final var item : available) {
                    if (item instanceof Map<?, ?> group && group.get("options") instanceof List<?> grouped) {
                        grouped.forEach(choice -> addChoice(choices, choice, "value"));
                    } else {
                        addChoice(choices, item, "value");
                    }
                }
                next.putIfAbsent(
                        id, new Config(new Option(id, category, name, current, List.copyOf(choices.values())), false));
            } else if (BOOLEAN.equals(fields.get("type")) && fields.get("currentValue") instanceof Boolean current) {
                next.putIfAbsent(
                        id, new Config(new Option(id, category, name, current.toString(), BOOLEAN_CHOICES), true));
            }
        }
        // Codex advertises collaboration (Default/Plan) separately from its approval and sandbox preset.
        // Normalize the paired selectors here so every UI sees the same session mode; keep both wire IDs.
        final var collaboration = next.get(COLLABORATION_MODE);
        if (hasSelectCategory(collaboration, COLLABORATION_MODE)) {
            next.put(COLLABORATION_MODE, withCategory(collaboration, MODE));
            final var approval = next.get(MODE);
            if (hasSelectCategory(approval, MODE)) {
                next.put(MODE, withCategory(approval, APPROVAL_MODE));
            }
        }
        return new AcpControls(List.copyOf(next.values()), legacyMode);
    }

    private static boolean hasSelectCategory(final Config config, final String category) {
        return config != null
                && !config.booleanValue()
                && category.equals(config.option().category());
    }

    private static Config withCategory(final Config config, final String category) {
        final var option = config.option();
        return new Config(new Option(option.id(), category, option.name(), option.value(), option.choices()), false);
    }

    AcpControls mode(final String value) {
        return legacyMode == null || legacyMode.value().equals(value)
                ? this
                : new AcpControls(config, new Option(MODE, MODE, legacyMode.name(), value, legacyMode.choices()));
    }

    Selection select(final String id, final String value, final String sessionId) {
        final var option = choice(id, value);
        if (option == legacyMode) {
            return new Selection(true, Map.of("sessionId", sessionId, "modeId", value));
        }
        if (config.stream().anyMatch(it -> it.option() == option && it.booleanValue())) {
            return new Selection(
                    false,
                    Map.of("sessionId", sessionId, "configId", id, "type", BOOLEAN, "value", Boolean.valueOf(value)));
        }
        // In v1, an omitted type means the value is a select ID.
        return new Selection(false, Map.of("sessionId", sessionId, "configId", id, "value", value));
    }

    private Option choice(final String id, final String value) {
        final var option = options.stream()
                .filter(it -> it.id().equals(id))
                .findFirst()
                .orElseThrow(() -> AcpClient.failure("ACP session does not advertise this option"));
        if (option.choices().stream().noneMatch(it -> it.id().equals(value))) {
            throw AcpClient.failure("ACP session does not advertise this option value");
        }
        return option;
    }

    private static void addChoice(final Map<String, Choice> choices, final Object item, final String key) {
        if (item instanceof Map<?, ?> fields
                && fields.get(key) instanceof String id
                && fields.get("name") instanceof String name) {
            choices.putIfAbsent(id, new Choice(id, name));
        }
    }

    record Selection(boolean legacyMode, Map<String, Object> params) {}

    private record Config(Option option, boolean booleanValue) {}
}
