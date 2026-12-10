/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;

import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import io.yupiik.ia.agent.core.llm.TaskTransportQualification;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Closed paths and allowlisted choices; never projects provider credentials or learning source paths. */
final class BestieGuidedConfiguration {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/@+-]{0,255}");
    private static final Pattern INTEGER = Pattern.compile("0|[1-9][0-9]{0,18}");
    private static final List<String> PROVIDERS = List.of("provider", "providers");
    private static final List<String> SOURCES = List.of("bestie", "learning", "sources");
    private static final List<String> DATA_POLICIES = List.of("bestie", "dataPolicies");
    private static final List<String> LEARNING_ROUTE = List.of("bestie", "learning", "modelRef");
    private static final List<String> REQUEST_POLICY = List.of("bestie", "learning", "requestPolicy");
    private static final List<String> API_FLAVORS = List.of("AUTO", "COMPLETIONS", "RESPONSES", "ANTHROPIC");
    private static final Set<String> REQUEST_FIELDS = Set.of("mode", "maxRequestBytes", "maxBatchSeconds");
    private static final Set<String> PAID_FIELDS = Set.of(
            "mode",
            "maxRequestBytes",
            "maxBatchSeconds",
            "requestReservationMicros",
            "maxBatchMicros",
            "priceRevision",
            "priceAssumptions",
            "priceValidUntil");
    private static final Object MISSING = new Object();
    private static final Object OPAQUE = new Object();
    private static final List<Field> FIELDS = List.of(
            choiceField(
                    List.of("bestie", "monitoring", "refreshInterval"),
                    "Activity refresh interval",
                    "Defaults to 2 seconds. This does not start monitoring.",
                    List.of(
                            choice("PT1S", "1 second"),
                            choice("PT2S", "2 seconds"),
                            choice("PT5S", "5 seconds"),
                            choice("PT15S", "15 seconds"),
                            choice("PT60S", "1 minute"))),
            choiceField(
                    List.of("bestie", "retention", "maxAge"),
                    "Maximum history age",
                    "Overall age limit for routine history and reports. Defaults to 7 days; category limits may be shorter.",
                    List.of(
                            choice("P1D", "1 day"),
                            choice("P7D", "7 days"),
                            choice("P14D", "14 days"),
                            choice("P30D", "30 days"))),
            choiceField(
                    List.of("bestie", "reports", "enabled"),
                    "Report generation",
                    "Off by default. This does not start a report viewer or run a task.",
                    switches()),
            choiceField(
                    List.of("bestie", "learning", "enabled"),
                    "Learning eligibility",
                    "Off by default. This does not grant consent to read, send, or publish data, or start a run.",
                    switches()),
            choiceField(
                    List.of("bestie", "learning", "publication"),
                    "Learning publication mode",
                    "Off by default. Review proposes results for approval; automatic still requires separate consent.",
                    List.of(choice("off", "Off"), choice("review", "Review"), choice("automatic", "Automatic"))),
            limit("maxAttempts", "Maximum attempts per learning batch", 1, 32),
            limit("maxInputTokens", "Maximum input tokens per learning request", 6000, Long.MAX_VALUE),
            limit("maxOutputTokens", "Maximum output tokens per learning request", 1, Integer.MAX_VALUE),
            limit("maxDailyAttempts", "Maximum daily learning attempts", 1, Integer.MAX_VALUE),
            limit("maxDailyInputTokens", "Maximum daily learning input tokens", 1, Long.MAX_VALUE),
            limit("maxDailyOutputTokens", "Maximum daily learning output tokens", 1, Long.MAX_VALUE),
            limit("maxDailyMicros", "Daily learning budget (millionths of a US dollar)", 0, Long.MAX_VALUE));

    private BestieGuidedConfiguration() {
        // utility
    }

    static List<Map<String, Object>> fields(
            final Map<String, Object> base, final Map<String, Object> overlay, final Map<String, Object> effective) {
        final var fields = new ArrayList<>(FIELDS);
        final var providerIds = new LinkedHashSet<String>();
        if (at(effective, PROVIDERS) instanceof List<?> providers) {
            for (final var entry : providers) {
                if (entry instanceof Map<?, ?> provider
                        && provider.get("id") instanceof String id
                        && PROVIDER_ID.matcher(id).matches()
                        && namedIndex(providers, id) >= 0) {
                    providerIds.add(id);
                }
            }
        }
        if (!providerIds.isEmpty()) {
            fields.add(choiceField(
                    List.of("provider", "defaultProvider"),
                    "Default provider",
                    "Provider for new chats without an explicit route.",
                    choices(providerIds)));
        }
        final var layers = List.of(effective, base, overlay);
        final var learningRoutes = new LinkedHashSet<String>();
        for (final var id : providerIds) {
            final var path = List.of("provider", "providers", id, "model");
            final var models = new LinkedHashSet<String>();
            for (final var layer : layers) {
                addModel(models, at(layer, path));
            }
            // Alias names are not model IDs. Only their exact targets are eligible.
            if (effective.get("model") instanceof Map<?, ?> aliases) {
                aliases.values().forEach(target -> addAliasTarget(models, id, target));
            }
            if (!models.isEmpty()) {
                fields.add(choiceField(
                        path,
                        id + ": default model",
                        "Choose an exact configured model for this provider.",
                        choices(models)));
                models.forEach(model -> learningRoutes.add("$" + id + "/" + model));
            }
            fields.add(choiceField(
                    List.of("bestie", "providerOverrides", id, "enforceCostBudget"),
                    id + ": Bestie cost budget",
                    "Disabling skips Bestie monetary checks and reservations. The provider can still bill you.",
                    List.of(choice(true, "Enforce"), choice(false, "Ignore"))));
        }
        if (!learningRoutes.isEmpty()) {
            fields.add(choiceField(
                    LEARNING_ROUTE,
                    "Learning route",
                    "Choose an exact provider and model. This does not qualify the route or grant consent.",
                    choices(learningRoutes)));
        }
        final var policies = choices(definitionIds(effective, DATA_POLICIES));
        if (!policies.isEmpty()) {
            for (final var id : definitionIds(effective, SOURCES)) {
                fields.add(choiceField(
                        List.of("bestie", "learning", "sources", id, "dataPolicy"),
                        id + ": learning source data policy",
                        "Choose an existing data policy for this source.",
                        policies));
            }
        }
        return fields.stream()
                .map(field -> metadata(field, base, overlay, effective))
                .toList();
    }

    static Edit parseEdit(final Map<String, Object> input, final List<Map<String, Object>> fields) {
        final var set = "set".equals(input.get("op"));
        final var base = "base".equals(input.get("layer"));
        if (!(set || "unset".equals(input.get("op")))
                || !input.keySet().equals(set ? Set.of("layer", "path", "op", "value") : Set.of("layer", "path", "op"))
                || !(base || "overlay".equals(input.get("layer")))) {
            throw new IllegalArgumentException("Invalid guided configuration edit");
        }
        // The metadata must be generated server-side for the current configuration revision.
        final var field = fields.stream()
                .filter(it -> it.get("path").equals(input.get("path")))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported guided configuration field"));
        if (!Boolean.TRUE.equals(field.get(base ? "baseEditable" : "overlayEditable"))) {
            throw new IllegalArgumentException("Guided configuration field is unavailable in this layer");
        }
        final var value = set ? parseValue(field, input.get("value")) : null;
        if (set && value == null) {
            throw new IllegalArgumentException("Unsupported guided configuration choice");
        }
        final var path =
                ((List<?>) field.get("path")).stream().map(String.class::cast).toList();
        return new Edit(base, path, value, false);
    }

    static Map<String, Object> creation(final Map<String, Object> effective) {
        return Map.of("apiFlavors", API_FLAVORS, "dataPolicies", definitionIds(effective, DATA_POLICIES));
    }

    static Edit parseSetup(
            final Map<String, Object> input,
            final Map<String, Object> effective,
            final List<Map<String, Object>> fields) {
        final var base = "base".equals(input.get("layer"));
        if (!input.keySet().equals(Set.of("layer", "path", "op", "value"))
                || !(base || "overlay".equals(input.get("layer")))
                || !(input.get("path") instanceof List<?> parts)
                || parts.isEmpty()
                || !parts.stream().allMatch(String.class::isInstance)
                || !(input.get("value") instanceof Map<?, ?>)) {
            throw invalidSetup();
        }
        final var path = parts.stream().map(String.class::cast).toList();
        final var value = object(input.get("value"));
        if ("configure".equals(input.get("op")) && REQUEST_POLICY.equals(path)) {
            return new Edit(base, path, requestPolicy(value, effective, fields), false);
        }
        if (!"create".equals(input.get("op")) || at(effective, path) != MISSING) {
            throw invalidSetup();
        }
        final var id = path.getLast();
        if (providerCreation(path) && PROVIDER_ID.matcher(id).matches()) {
            return new Edit(base, path, provider(id, value, effective), true);
        }
        if (path.size() == 2
                && "model".equals(path.getFirst())
                && ID.matcher(id).matches()
                && value.keySet().equals(Set.of("modelRef"))) {
            return new Edit(base, path, route(value.get("modelRef"), fields), true);
        }
        if (path.size() == 4
                && path.subList(0, 3).equals(SOURCES)
                && ID.matcher(id).matches()
                && value.keySet().equals(Set.of("path", "dataPolicy"))) {
            final var source = text(value, "path", 4096);
            final var policy = text(value, "dataPolicy", 64);
            Path.of(source); // Syntax only; do not resolve or read it.
            if (definitionIds(effective, DATA_POLICIES).contains(policy)) {
                return new Edit(base, path, Map.of("path", source, "dataPolicy", policy), true);
            }
        }
        throw invalidSetup();
    }

    private static Map<String, Object> provider(
            final String id, final Map<String, Object> value, final Map<String, Object> effective) {
        // A named list supersedes the legacy flat route. Do not silently displace a configured route.
        final var providers = at(effective, PROVIDERS);
        if ((providers == MISSING || providers instanceof List<?> list && list.isEmpty())
                && effective.get("provider") instanceof Map<?, ?> provider
                && provider.keySet().stream().anyMatch(key -> !"providers".equals(key))) {
            throw invalidSetup();
        }
        if (!(value.keySet().equals(Set.of("model", "baseUrl", "apiFlavor"))
                || value.keySet().equals(Set.of("model", "baseUrl", "apiFlavor", "apiKey")))) {
            throw invalidSetup();
        }
        final var model = text(value, "model", 256);
        final var endpoint = httpsEndpoint(value, "baseUrl");
        final var api = text(value, "apiFlavor", 20);
        if (!MODEL.matcher(model).matches()
                || model.contains("://")
                || !API_FLAVORS.contains(api)
                || !supportedDialect(ApiFlavor.valueOf(api), endpoint)) {
            throw invalidSetup();
        }
        final var key = value.containsKey("apiKey") ? literal(value.get("apiKey"), 4096) : "";
        return Map.of("id", id, "model", model, "baseUrl", endpoint, "api", api, "apiKey", key, "maxConcurrent", 1);
    }

    private static Map<String, Object> requestPolicy(
            final Map<String, Object> input,
            final Map<String, Object> effective,
            final List<Map<String, Object>> fields) {
        final var mode = input.get("mode");
        final var paid = "PAID_REQUEST_BUDGET".equals(mode);
        if (!(paid || "FREE_REQUEST_COUNT".equals(mode))
                || !input.keySet().equals(paid ? PAID_FIELDS : REQUEST_FIELDS)) {
            throw invalidSetup();
        }
        final var ref = route(at(effective, LEARNING_ROUTE), fields);
        final var separator = ref.indexOf('/');
        final var id = ref.substring(1, separator);
        final var provider = object(at(effective, List.of("provider", "providers", id)));
        final var policy = new LinkedHashMap<String, Object>();
        policy.put("mode", mode);
        policy.put("providerId", id);
        policy.put("model", ref.substring(separator + 1));
        policy.put("endpoint", httpsEndpoint(provider, "baseUrl"));
        policy.put("billing", paid ? "OWNER_PRICED" : "FREE");
        policy.put("allowHttp", false);
        policy.put("maxRequestBytes", number(input.get("maxRequestBytes")));
        policy.put("maxBatchSeconds", number(input.get("maxBatchSeconds")));
        policy.put("requestReservationMicros", paid ? number(input.get("requestReservationMicros")) : 0L);
        policy.put("maxBatchMicros", paid ? number(input.get("maxBatchMicros")) : 0L);
        if (paid) {
            policy.put("priceRevision", text(input, "priceRevision", 128));
            policy.put("priceAssumptions", text(input, "priceAssumptions", 4096));
            policy.put("priceValidUntil", text(input, "priceValidUntil", 64));
        }
        return Map.copyOf(policy);
    }

    private static String httpsEndpoint(final Map<String, Object> value, final String key) {
        final var endpoint = text(value, key, 2048);
        final var uri = URI.create(endpoint);
        if (!"https".equals(uri.getScheme()) || TaskTransportQualification.endpointRejectionReason(uri) != null) {
            throw invalidSetup();
        }
        return endpoint;
    }

    static boolean supportedDialect(final ApiFlavor api, final String endpoint) {
        return (api == null || API_FLAVORS.contains(api.name()))
                && API_FLAVORS.contains(
                        ChatRoutes.taskFlavor(ApiFlavor.AUTO, endpoint).name());
    }

    private static String route(final Object value, final List<Map<String, Object>> fields) {
        for (final var field : fields) {
            if (LEARNING_ROUTE.equals(field.get("path")) && parseValue(field, value) instanceof String ref) {
                return ref;
            }
        }
        throw invalidSetup();
    }

    private static long number(final Object value) {
        if (!(value instanceof String text) || !INTEGER.matcher(text).matches()) {
            throw invalidSetup();
        }
        return Long.parseLong(text);
    }

    private static String text(final Map<String, Object> value, final String key, final int max) {
        final var text = literal(value.get(key), max);
        if (text.isBlank()) {
            throw invalidSetup();
        }
        return text;
    }

    private static String literal(final Object value, final int max) {
        if (!(value instanceof String text)
                || text.length() > max
                || !text.equals(text.strip())
                || text.chars().anyMatch(Character::isISOControl)
                || text.contains("${")
                || "<redacted>".equals(text)) {
            throw invalidSetup();
        }
        return text;
    }

    private static IllegalArgumentException invalidSetup() {
        return new IllegalArgumentException("Invalid guided setup");
    }

    private static boolean providerCreation(final List<String> path) {
        return path.size() == 3 && path.subList(0, 2).equals(PROVIDERS);
    }

    private static Map<String, Object> metadata(
            final Field field,
            final Map<String, Object> base,
            final Map<String, Object> overlay,
            final Map<String, Object> effective) {
        final var path = field.path();
        final var result = new LinkedHashMap<String, Object>();
        result.put("path", path);
        result.put("label", field.label());
        result.put("description", field.description());
        result.put("choices", field.choices());
        result.put("kind", field.range() == null ? "choice" : "integer");
        if (field.range() != null) {
            result.put("min", Long.toString(field.range().min()));
            result.put("max", Long.toString(field.range().max()));
        }
        result.put("baseEditable", editable(base, path));
        result.put("overlayEditable", editable(overlay, path));
        result.put("base", value(base, field));
        result.put("overlay", value(overlay, field));
        result.put("effective", value(effective, field));
        return Map.copyOf(result);
    }

    private static boolean editable(final Map<String, Object> root, final List<String> path) {
        final var parent = at(root, path.subList(0, path.size() - 1));
        final var existingParentRequired =
                namedProvider(path) || path.size() == 5 && path.subList(0, 3).equals(SOURCES);
        return parent instanceof Map<?, ?> || parent == MISSING && !existingParentRequired;
    }

    private static boolean namedProvider(final List<String> path) {
        return path.size() == 4 && path.subList(0, 2).equals(PROVIDERS);
    }

    private static Object at(final Map<String, Object> root, final List<String> path) {
        Object current = root;
        for (int i = 0; i < path.size(); i++) {
            final var part = path.get(i);
            if (i == 2 && path.subList(0, 2).equals(PROVIDERS)) {
                if (!(current instanceof List<?> list)) {
                    return OPAQUE;
                }
                final var index = namedIndex(list, part);
                if (index < 0) {
                    return MISSING;
                }
                current = list.get(index);
            } else if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(part)) {
                    return MISSING;
                }
                current = map.get(part);
            } else {
                return OPAQUE;
            }
        }
        return current;
    }

    private static int namedIndex(final List<?> list, final String id) {
        int index = -1;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof Map<?, ?> entry && id.equals(entry.get("id"))) {
                if (index >= 0) {
                    return -1;
                }
                index = i;
            }
        }
        return index;
    }

    private static Map<String, Object> value(final Map<String, Object> root, final Field field) {
        final var current = at(root, field.path());
        if (current == MISSING) {
            return Map.of("state", "unset");
        }
        if (field.range() != null && current instanceof Number number) {
            try {
                final var exact = new BigDecimal(number.toString()).longValueExact();
                if (field.range().min() <= exact && exact <= field.range().max()) {
                    return Map.of("state", "value", "value", Long.toString(exact));
                }
            } catch (final IllegalArgumentException | ArithmeticException invalid) {
                return Map.of("state", "opaque");
            }
        }
        return field.choices().stream().anyMatch(choice -> choice.get("value").equals(current))
                ? Map.of("state", "value", "value", current)
                : Map.of("state", "opaque");
    }

    private static Object parseValue(final Map<String, Object> field, final Object value) {
        if ("integer".equals(field.get("kind"))) {
            if (!(value instanceof String text) || !INTEGER.matcher(text).matches()) {
                return null;
            }
            try {
                final var number = Long.parseLong(text);
                return number >= Long.parseLong((String) field.get("min"))
                                && number <= Long.parseLong((String) field.get("max"))
                        ? number
                        : null;
            } catch (final NumberFormatException invalid) {
                return null;
            }
        }
        return ((List<?>) field.get("choices"))
                        .stream()
                                .anyMatch(choice ->
                                        ((Map<?, ?>) choice).get("value").equals(value))
                ? value
                : null;
    }

    private static Field limit(final String key, final String label, final long min, final long max) {
        return new Field(
                List.of("bestie", "learning", "limits", key),
                label,
                "Set a whole number. Effective limits also depend on the learning accounting policy.",
                List.of(),
                new Range(min, max));
    }

    private static void addModel(final Set<String> models, final Object candidate) {
        if (candidate instanceof String model && MODEL.matcher(model).matches() && !model.contains("://")) {
            models.add(model);
        }
    }

    private static void addAliasTarget(final Set<String> models, final String id, final Object target) {
        if (target instanceof String reference) {
            final var prefix = id + "/";
            final var route = reference.startsWith("$") ? reference.substring(1) : reference;
            if (route.startsWith(prefix)) {
                addModel(models, route.substring(prefix.length()));
            }
        }
    }

    private static List<String> definitionIds(final Map<String, Object> root, final List<String> path) {
        if (!(at(root, path) instanceof Map<?, ?> definitions)) {
            return List.of();
        }
        return definitions.entrySet().stream()
                .filter(entry -> entry.getKey() instanceof String id
                        && ID.matcher(id).matches()
                        && entry.getValue() instanceof Map<?, ?>)
                .map(entry -> (String) entry.getKey())
                .sorted()
                .toList();
    }

    private static List<Map<String, Object>> choices(final Iterable<String> values) {
        final var options = new ArrayList<Map<String, Object>>();
        values.forEach(value -> options.add(choice(value, value)));
        return List.copyOf(options);
    }

    private static Map<String, Object> choice(final Object value, final String label) {
        return Map.of("value", value, "label", label);
    }

    private static List<Map<String, Object>> switches() {
        return List.of(choice(false, "Disabled"), choice(true, "Enabled"));
    }

    private static Field choiceField(
            final List<String> path,
            final String label,
            final String description,
            final List<Map<String, Object>> choices) {
        return new Field(path, label, description, choices, null);
    }

    private record Range(long min, long max) {}

    private record Field(
            List<String> path, String label, String description, List<Map<String, Object>> choices, Range range) {}

    record Edit(boolean base, List<String> path, Object value, boolean create) {
        boolean configuresRequestPolicy() {
            return REQUEST_POLICY.equals(path);
        }

        void requireEffective(final Map<String, Object> effective) {
            if (!value.equals(at(effective, path))) {
                throw invalidSetup();
            }
        }

        void preserveDefault(final Map<String, Object> previous, final Map<String, Object> effective) {
            final var defaultProvider = at(previous, List.of("provider", "defaultProvider"));
            if (create
                    && providerCreation(path)
                    && at(previous, PROVIDERS) instanceof List<?> before
                    && !before.isEmpty()
                    && (!(defaultProvider instanceof String id) || id.isBlank())
                    && at(effective, PROVIDERS) instanceof List<?> after
                    && !before.getFirst().equals(after.getFirst())) {
                throw invalidSetup();
            }
        }

        /** Copy just the edited spine. Opaque siblings and explicit empty objects stay in place. */
        Map<String, Object> apply(final Map<String, Object> source) {
            if (create && at(source, path) != MISSING) {
                throw invalidSetup();
            }
            if (!editable(source, path)) {
                throw new IllegalArgumentException("Guided configuration field is unavailable in this layer");
            }
            if (create && providerCreation(path)) {
                final var provider = new LinkedHashMap<>(object(source.getOrDefault("provider", Map.of())));
                final var providers = new ArrayList<Object>((List<?>) provider.getOrDefault("providers", List.of()));
                providers.add(value);
                provider.put("providers", providers);
                final var root = new LinkedHashMap<>(source);
                root.put("provider", provider);
                return root;
            }
            if (namedProvider(path)) {
                final var provider = new LinkedHashMap<>(object(source.get("provider")));
                final var providers = new ArrayList<Object>((List<?>) provider.get("providers"));
                final var index = namedIndex(providers, path.get(2));
                final var entry = new LinkedHashMap<>(object(providers.get(index)));
                applyValue(entry);
                providers.set(index, entry);
                provider.put("providers", providers);
                final var root = new LinkedHashMap<>(source);
                root.put("provider", provider);
                return root;
            }
            final var root = new LinkedHashMap<>(source);
            var parent = root;
            for (final var key : path.subList(0, path.size() - 1)) {
                if (value == null && !parent.containsKey(key)) {
                    return source;
                }
                final var child = new LinkedHashMap<>(object(parent.getOrDefault(key, Map.of())));
                parent.put(key, child);
                parent = child;
            }
            applyValue(parent);
            return root;
        }

        private void applyValue(final Map<String, Object> parent) {
            if (value == null) {
                parent.remove(path.getLast());
            } else {
                parent.put(path.getLast(), value);
            }
        }
    }
}
