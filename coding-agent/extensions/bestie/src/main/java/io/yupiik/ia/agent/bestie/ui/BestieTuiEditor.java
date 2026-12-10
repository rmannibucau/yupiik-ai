/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.tui.TuiUiContribution.ManagementFrontend;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Model-free schema forms. Drafts have no authority and are never persisted by this editor.
 * Cancellation at any depth discards the entire draft, including previously completed fields.
 * No reflection, executable expressions, interpolation or generated/model-provided field labels.
 */
public final class BestieTuiEditor {
    private static final String DONE = "Done - review draft";
    private static final String REMOVE = "Remove field (inherit/default)";
    private static final String EDIT = "Set/edit field";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}");
    private static final Pattern SECRET_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern SECRET_REFERENCE = Pattern.compile("\\$\\{secrets\\.[A-Za-z_][A-Za-z0-9_]{0,127}\\}");
    private static final Node TEXT = new Node(Kind.TEXT, Map.of(), List.of(), null);
    private static final Node INTEGER = new Node(Kind.INTEGER, Map.of(), List.of(), null);
    private static final Node BOOLEAN = choices("true", "false");
    private static final Node STRINGS = list(TEXT);
    private static final Node DELIVERY = fields("type", choices("agent-inbox"));
    private static final Node VALUE = union(
            "string", fields("stringValue", TEXT),
            "integer", fields("integerValue", INTEGER),
            "boolean", fields("booleanValue", BOOLEAN));
    private static final Node LIMITS = fields(
            "maxDuration",
            TEXT,
            "maxInvocationDuration",
            TEXT,
            "maxModelRoundsPerInvocation",
            INTEGER,
            "maxRequests",
            INTEGER,
            "maxInputTokens",
            INTEGER,
            "maxOutputTokens",
            INTEGER,
            "maxToolCalls",
            INTEGER,
            "maxResultBytes",
            INTEGER,
            "maxArtifactBytes",
            INTEGER);
    private static final Node REPORTS =
            fields("enabled", BOOLEAN, "required", BOOLEAN, "maxReportBytes", INTEGER, "retention", TEXT);
    private static final Node RESTRICTIONS = fields(
            "environment",
            dictionary(new Node(Kind.SECRET_REFERENCE, Map.of(), List.of(), null)),
            "tools",
            STRINGS,
            "integrations",
            STRINGS,
            "credentials",
            STRINGS,
            "filesystem",
            fields("allowRead", STRINGS, "allowWrite", STRINGS, "denyRead", STRINGS, "denyWrite", STRINGS),
            "network",
            fields("allowedDomains", STRINGS));
    private static final Node KNOWLEDGE = fields(
            "scopes", list(fields("kind", choices("owner-global", "project"), "id", TEXT)),
            "references",
                    list(fields("kind", choices("skill", "instruction", "memory"), "id", TEXT, "required", BOOLEAN)),
            "providerExceptions",
                    list(fields(
                            "sourceId", TEXT, "policyId", TEXT, "policyRevision", TEXT, "allowedModelRefs", STRINGS)));
    private static final Node TASK = fields(
            "name",
            TEXT,
            "agent",
            TEXT,
            "skills",
            STRINGS,
            "instructions",
            STRINGS,
            "project",
            TEXT,
            "workspace",
            fields("path", TEXT),
            "prompt",
            TEXT,
            "executionPolicy",
            TEXT,
            "mode",
            choices("PLAN", "BUILD"),
            "inputs",
            dictionary(fields(
                    "type",
                    choices("string", "integer", "boolean"),
                    "required",
                    BOOLEAN,
                    "defaultValue",
                    VALUE,
                    "maxBytes",
                    INTEGER,
                    "minimum",
                    INTEGER,
                    "maximum",
                    INTEGER)),
            "restrictions",
            RESTRICTIONS,
            "modelRef",
            TEXT,
            "fallbackModelRefs",
            STRINGS,
            "knowledge",
            KNOWLEDGE,
            "limits",
            LIMITS,
            "continuation",
            fields("maxInvocations", INTEGER, "minDelay", TEXT, "defaultDelay", TEXT),
            "reports",
            REPORTS,
            "conflicts",
            STRINGS,
            "delivery",
            DELIVERY);
    // Manual is deliberately NOT a trigger: a saved task is invoked only by a separate explicit RUN.
    private static final Node TRIGGER = union(
            "once", fields("instant", TEXT),
            "interval", fields("anchor", TEXT, "interval", TEXT),
            "daily",
                    fields(
                            "time",
                            TEXT,
                            "timezone",
                            TEXT,
                            "weekdays",
                            list(choices("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"))),
            "cron", fields("expression", TEXT, "timezone", TEXT));
    private static final Node INLINE_TASK = inlineTask();
    private static final Node ACTION = union(
            "reminder", fields("text", TEXT),
            "learn", fields(),
            "agent-task", fields("task", TEXT, "inputs", dictionary(VALUE), "inline", INLINE_TASK));
    private static final Node AUTOMATION =
            fields("enabled", BOOLEAN, "trigger", TRIGGER, "action", ACTION, "delivery", DELIVERY);
    private static final Node RESOURCE_RETENTION = fields("maxAge", TEXT, "maxCount", INTEGER, "maxBytes", INTEGER);
    private static final Node SETTINGS = fields(
            "schemaVersion", INTEGER,
            "customTools", fields("enabled", BOOLEAN),
            "execution",
                    fields(
                            "tempRoot",
                            TEXT,
                            "dailyLimits",
                            fields(
                                    "timezone",
                                    TEXT,
                                    "maxRequests",
                                    INTEGER,
                                    "maxInputTokens",
                                    INTEGER,
                                    "maxOutputTokens",
                                    INTEGER),
                            "money",
                            fields(
                                    "currency",
                                    choices("USD"),
                                    "maxRunMicros",
                                    INTEGER,
                                    "maxDailyMicros",
                                    INTEGER,
                                    "routes",
                                    dictionary(fields(
                                            "providerFingerprint",
                                            TEXT,
                                            "maximumMicrosPerToken",
                                            INTEGER,
                                            "validUntil",
                                            TEXT,
                                            "qualification",
                                            TEXT))),
                            "foregroundTools",
                            STRINGS,
                            "foregroundMode",
                            choices("PLAN", "BUILD")),
            "retention",
                    fields(
                            "maxAge",
                            TEXT,
                            "runs",
                            RESOURCE_RETENTION,
                            "inbox",
                            RESOURCE_RETENTION,
                            "sessions",
                            RESOURCE_RETENTION,
                            "diagnostics",
                            RESOURCE_RETENTION,
                            "proposals",
                            RESOURCE_RETENTION,
                            "backups",
                            RESOURCE_RETENTION),
            "monitoring", fields("refreshInterval", TEXT),
            "knowledge", fields("defaultDataPolicy", TEXT),
            "reports",
                    fields(
                            "enabled",
                            BOOLEAN,
                            "maxReportBytes",
                            INTEGER,
                            "maxReportsPerRun",
                            INTEGER,
                            "maxStoredBytes",
                            INTEGER,
                            "maxStoredReports",
                            INTEGER,
                            "retention",
                            TEXT,
                            "http",
                            fields("enabled", BOOLEAN, "host", TEXT, "port", INTEGER)),
            "learning",
                    fields(
                            "sources",
                            dictionary(
                                    fields("path", TEXT, "dataPolicy", TEXT, "projects", STRINGS, "sessions", STRINGS)),
                            "publication",
                            choices("off", "review", "automatic"),
                            "modelRef",
                            TEXT,
                            "fallbackModelRefs",
                            STRINGS,
                            "enabled",
                            BOOLEAN,
                            "idleGrace",
                            TEXT,
                            "budgetTimezone",
                            TEXT,
                            "limits",
                            fields(
                                    "maxAttempts",
                                    INTEGER,
                                    "maxInputTokens",
                                    INTEGER,
                                    "maxOutputTokens",
                                    INTEGER,
                                    "maxDailyAttempts",
                                    INTEGER,
                                    "maxDailyInputTokens",
                                    INTEGER,
                                    "maxDailyOutputTokens",
                                    INTEGER,
                                    "maxDuration",
                                    TEXT,
                                    "maxScanBytes",
                                    INTEGER,
                                    "maxScanDuration",
                                    TEXT,
                                    "maxDailyMicros",
                                    INTEGER,
                                    "priceUpperBound",
                                    fields(
                                            "modelRef",
                                            TEXT,
                                            "providerFingerprint",
                                            TEXT,
                                            "currency",
                                            choices("USD"),
                                            "maximumMicrosPerToken",
                                            INTEGER,
                                            "validUntil",
                                            TEXT))),
            "dataPolicies", dictionary(fields("allowedModelRefs", STRINGS)));

    private final JsonMapper mapper;
    private final Map<BestieManagement.Page, BestieFormSpec> forms;

    public BestieTuiEditor(final JsonMapper mapper) {
        this.mapper = mapper;
        this.forms = BestieFormSpec.load(mapper);
    }

    /** Only SAVE definitions/settings use this form; other commands retain their existing input contract. */
    public CompletionStage<Optional<Map<String, Object>>> edit(
            final ShellEnv env,
            final String page,
            final Map<String, Object> existing,
            final Supplier<CompletionStage<List<String>>> secretNames) {
        return edit(
                env,
                page,
                existing,
                secretNames,
                policy -> completedFuture(new BestieManagement.View(
                        BestieCustomToolChoices.PAGE,
                        "unavailable",
                        "unavailable",
                        "Discovery is not connected",
                        List.of(),
                        List.of())));
    }

    public CompletionStage<Optional<Map<String, Object>>> edit(
            final ShellEnv env,
            final String page,
            final Map<String, Object> existing,
            final Supplier<CompletionStage<List<String>>> secretNames,
            final Function<String, CompletionStage<BestieManagement.View>> toolChoices) {
        final var destination = BestieManagement.Page.fromId(page);
        final var form = forms.get(destination);
        if (form == null) {
            throw new IllegalArgumentException("Not a definition/settings page");
        }
        final var io = new FormIO(env, secretNames, toolChoices, "");
        final var modes = List.of("Structured fields (model-free)", "Advanced JSON import");
        return io.pick(
                        destination == BestieManagement.Page.SETTINGS
                                ? form.title()
                                        + ": author a COMPLETE replacement partial overlay; omitted overrides are"
                                        + " reset. Never seed from redacted effective settings."
                                : destination == BestieManagement.Page.TASKS
                                        ? form.title() + " - SAVE does not RUN"
                                        : form.title() + " - SAVE does not activate",
                        modes)
                .thenCompose(mode -> {
                    if (mode.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    if (mode.get().equals(modes.get(1))) {
                        return io.readLine("Advanced JSON input (definition or complete overlay; Esc cancels): ")
                                .thenApply(input -> input.map(text -> parse(mapper, text)));
                    }
                    if (!mode.get().equals(modes.getFirst())) {
                        throw new IllegalArgumentException("Invalid editor selection");
                    }
                    final var schema =
                            switch (destination) {
                                case TASKS -> TASK;
                                case AUTOMATIONS -> AUTOMATION;
                                case SETTINGS -> SETTINGS;
                                default -> throw new IllegalArgumentException("Not a definition/settings page");
                            };
                    // Effective settings are redacted and are not the owner-authored partial overlay.
                    final var seed =
                            destination == BestieManagement.Page.SETTINGS ? Map.<String, Object>of() : existing;
                    return editNode(io, page, schema, seed)
                            .thenApply(draft -> draft.map(value -> {
                                final var data = object(value);
                                if (destination == BestieManagement.Page.TASKS) {
                                    return Map.<String, Object>of("definition", data);
                                }
                                if (destination == BestieManagement.Page.AUTOMATIONS) {
                                    return Map.<String, Object>of("definition", flattenAction(data));
                                }
                                return Map.<String, Object>of("overlay", Map.of("bestie", data));
                            }));
                });
    }

    /** Pure prospective calendar preview, not admission/activation. The caller binds it to the exact draft and base revisions. */
    public String schedulePreview(final String target, final String revision, final Map<String, Object> input) {
        final var definition = object(input.get("definition"));
        final var trigger =
                mapper.fromString(AutomationDefinition.Trigger.class, mapper.toString(definition.get("trigger")));
        final var calculator = new ScheduleCalculator();
        calculator.validate(trigger, null);
        final var now = Instant.now();
        return "Prospective next occurrences from now (not activation; disabled definitions do not run): "
                + mapper.toString(calculator.preview(target, revision, trigger, now, now, 5));
    }

    private CompletionStage<Optional<Object>> editNode(
            final FormIO io, final String path, final Node node, final Object current) {
        if (node.kind() == Kind.TEXT && path.contains(".restrictions.tools[")) {
            return editTool(io, path);
        }
        return switch (node.kind()) {
            case SECRET_REFERENCE -> editSecretReference(io, path);
            case OBJECT -> editFields(io, path, node, copy(current));
            case DICTIONARY -> editDictionary(io, path, node, copy(current));
            case LIST ->
                editList(io, path, node, current instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>());
            case UNION ->
                io.pick(
                                path + ".type (changing type discards incompatible fields)",
                                pickOptions(
                                        path + ".type",
                                        List.copyOf(node.fields().keySet())))
                        .thenCompose(type -> {
                            if (type.isEmpty()) {
                                return completedFuture(Optional.empty());
                            }
                            final var branch = node.fields().get(type.get());
                            if (branch == null) {
                                throw new IllegalArgumentException("Invalid type");
                            }
                            final var previous = copy(current);
                            final var seed = type.get().equals(previous.remove("type"))
                                    ? previous
                                    : new LinkedHashMap<String, Object>();
                            if (path.endsWith(".action") && "agent-task".equals(type.get())) {
                                inflateAction(seed);
                            }
                            return editFields(io, path, branch, seed)
                                    .thenApply(value -> value.map(fields -> {
                                        final var result = copy(fields);
                                        result.put("type", type.get());
                                        return result;
                                    }));
                        });
            case CHOICE ->
                io.pick(path + " (literal choice; no activation)", pickOptions(path, node.choices()))
                        .thenApply(value -> value.map(text -> {
                            if (!pickOptions(path, node.choices()).contains(text)) {
                                throw new IllegalArgumentException("Invalid choice");
                            }
                            return (Object) (node == BOOLEAN ? Boolean.valueOf(text) : text);
                        }));
            case TEXT, INTEGER ->
                io.readLine(path + (node.kind() == Kind.INTEGER ? " (integer)" : " (literal text)") + fieldHelp(path)
                                + "; current=" + BestieTuiContribution.escape(String.valueOf(current))
                                + "; Esc cancels: ")
                        .thenApply(value -> value.map(text -> {
                            if (text.length() > 65536) {
                                throw new IllegalArgumentException("Field exceeds limit");
                            }
                            return node.kind() == Kind.INTEGER ? Long.valueOf(text) : (Object) text;
                        }));
        };
    }

    private CompletionStage<Optional<Object>> editFields(
            final FormIO io, final String path, final Node node, final LinkedHashMap<String, Object> draft) {
        final var options = new ArrayList<String>();
        options.add(DONE);
        final var keys = orderedFields(path, node);
        keys.forEach(key -> {
            final var field = field(path + "." + key);
            options.add("Field " + key + (field == null ? "" : " - " + field.label()));
        });
        return io.pick(
                        path
                                + " fields (Esc discards entire draft). Redacted values must be re-entered or"
                                + " explicitly removed; no hidden value is copied.",
                        options)
                .thenCompose(selected -> {
                    if (selected.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    final var index = options.indexOf(selected.get());
                    if (index == 0) {
                        if (hasRedaction(draft)) {
                            return io.pick(
                                            "Draft still contains redacted values. Re-enter/remove them before review"
                                                    + " (Esc discards draft).",
                                            List.of("Continue editing"))
                                    .thenCompose(answer -> answer.filter("Continue editing"::equals)
                                                    .isPresent()
                                            ? editFields(io, path, node, draft)
                                            : completedFuture(Optional.empty()));
                        }
                        return completedFuture(Optional.of(draft));
                    }
                    if (index < 1) {
                        throw new IllegalArgumentException("Invalid field selection");
                    }
                    final var key = keys.get(index - 1);
                    final var scoped = node == TASK || node == INLINE_TASK
                            ? new FormIO(
                                    io.env(),
                                    io.secretNames(),
                                    io.toolChoices(),
                                    draft.get("executionPolicy") instanceof String policy ? policy : "")
                            : io;
                    return editEntry(scoped, path, key, node.fields().get(key), draft)
                            .thenCompose(keep ->
                                    keep ? editFields(io, path, node, draft) : completedFuture(Optional.empty()));
                });
    }

    private CompletionStage<Boolean> editEntry(
            final FormIO io, final String path, final String key, final Node child, final Map<String, Object> draft) {
        return io.pick(
                        path + "." + BestieTuiContribution.escape(key) + " = "
                                + BestieTuiContribution.escape(mapper.toString(draft.get(key))),
                        List.of(EDIT, REMOVE))
                .thenCompose(operation -> {
                    if (operation.isEmpty()) {
                        return completedFuture(false);
                    }
                    if (REMOVE.equals(operation.get())) {
                        draft.remove(key);
                        return completedFuture(true);
                    }
                    if (!EDIT.equals(operation.get())) {
                        throw new IllegalArgumentException("Invalid field operation");
                    }
                    return editNode(io, path + "." + BestieTuiContribution.escape(key), child, draft.get(key))
                            .thenApply(value -> {
                                value.ifPresent(item -> draft.put(key, item));
                                return value.isPresent();
                            });
                });
    }

    private CompletionStage<Optional<Object>> editDictionary(
            final FormIO io, final String path, final Node node, final LinkedHashMap<String, Object> draft) {
        final var keys = new ArrayList<>(draft.keySet());
        final var options = new ArrayList<>(List.of(DONE, "Add named entry"));
        for (int i = 0; i < keys.size(); i++) {
            options.add("Entry " + i + " " + BestieTuiContribution.escape(keys.get(i)));
        }
        return io.pick(path + " named entries", options).thenCompose(selected -> {
            if (selected.isEmpty()) {
                return completedFuture(Optional.empty());
            }
            final var index = options.indexOf(selected.get());
            if (index == 0) {
                return completedFuture(Optional.of(draft));
            }
            final CompletionStage<Optional<String>> key;
            if (index == 1) {
                if (draft.size() >= (node.element().kind() == Kind.SECRET_REFERENCE ? 32 : 256)) {
                    throw new IllegalArgumentException("Too many entries");
                }
                key = io.readLine(path + " literal entry name (Esc cancels): ");
            } else if (index >= 2) {
                key = completedFuture(Optional.of(keys.get(index - 2)));
            } else {
                throw new IllegalArgumentException("Invalid entry selection");
            }
            return key.thenCompose(name -> {
                if (name.isEmpty()) {
                    return completedFuture(Optional.empty());
                }
                if (node.element().kind() == Kind.SECRET_REFERENCE) {
                    if (!SECRET_NAME.matcher(name.get()).matches()) {
                        throw new IllegalArgumentException("Invalid environment variable");
                    }
                } else if (!KEY.matcher(name.get()).matches()) {
                    throw new IllegalArgumentException("Invalid entry name");
                }
                return editEntry(io, path, name.get(), node.element(), draft)
                        .thenCompose(keep ->
                                keep ? editDictionary(io, path, node, draft) : completedFuture(Optional.empty()));
            });
        });
    }

    private CompletionStage<Optional<Object>> editList(
            final FormIO io, final String path, final Node node, final ArrayList<Object> draft) {
        final var options = new ArrayList<>(List.of(DONE, "Add item"));
        for (int i = 0; i < draft.size(); i++) {
            options.add("Item " + i);
        }
        return io.pick(path + " list", options).thenCompose(selected -> {
            if (selected.isEmpty()) {
                return completedFuture(Optional.empty());
            }
            final var index = options.indexOf(selected.get());
            if (index == 0) {
                return completedFuture(Optional.of(draft));
            }
            if (index < 1 || index == 1 && draft.size() >= 256) {
                throw new IllegalArgumentException("Invalid list selection or limit");
            }
            final var item = index == 1 ? draft.size() : index - 2;
            return io.pick(path + " item " + item, index == 1 ? List.of(EDIT) : List.of(EDIT, REMOVE))
                    .thenCompose(operation -> {
                        if (operation.isEmpty()) {
                            return completedFuture(Optional.empty());
                        }
                        if (index != 1 && REMOVE.equals(operation.get())) {
                            draft.remove(item);
                            return editList(io, path, node, draft);
                        }
                        if (!EDIT.equals(operation.get())) {
                            throw new IllegalArgumentException("Invalid list operation");
                        }
                        return editNode(
                                        io,
                                        path + "[" + item + "]",
                                        node.element(),
                                        item < draft.size() ? draft.get(item) : null)
                                .thenCompose(value -> {
                                    if (value.isEmpty()) {
                                        return completedFuture(Optional.empty());
                                    }
                                    if (item == draft.size()) {
                                        draft.add(value.get());
                                    } else {
                                        draft.set(item, value.get());
                                    }
                                    return editList(io, path, node, draft);
                                });
                    });
        });
    }

    private BestieFormSpec.Field field(final String path) {
        final var separator = path.indexOf('.');
        if (separator < 0) {
            return null;
        }
        final var form = forms.get(BestieManagement.Page.fromId(path.substring(0, separator)));
        final var index = path.indexOf('[', separator);
        return form == null
                ? null
                : form.fields().get(path.substring(separator + 1, index < 0 ? path.length() : index));
    }

    private List<String> pickOptions(final String path, final List<String> fallback) {
        final var field = field(path);
        return field == null || field.options().isEmpty() ? fallback : field.options();
    }

    private String fieldHelp(final String path) {
        final var field = field(path);
        return field == null || field.help().isEmpty() ? "" : " - " + field.help();
    }

    private List<String> orderedFields(final String path, final Node node) {
        final var separator = path.indexOf('.');
        final var page = separator < 0 ? path : path.substring(0, separator);
        final var prefix = separator < 0 ? "" : path.substring(separator + 1) + ".";
        final var ordered = new LinkedHashSet<String>();
        forms.get(BestieManagement.Page.fromId(page)).fields().keySet().forEach(id -> {
            if (id.startsWith(prefix)) {
                final var relative = id.substring(prefix.length());
                final var dot = relative.indexOf('.');
                final var key = dot < 0 ? relative : relative.substring(0, dot);
                if (node.fields().containsKey(key)) {
                    ordered.add(key);
                }
            }
        });
        ordered.addAll(node.fields().keySet());
        return List.copyOf(ordered);
    }

    private static boolean hasRedaction(final Object value) {
        if ("<redacted>".equals(value)) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(BestieTuiEditor::hasRedaction);
        }
        return value instanceof List<?> list && list.stream().anyMatch(BestieTuiEditor::hasRedaction);
    }

    private static LinkedHashMap<String, Object> copy(final Object value) {
        return new LinkedHashMap<>(value instanceof Map<?, ?> ? object(value) : Map.of());
    }

    private static Node inlineTask() {
        final var fields = new LinkedHashMap<>(TASK.fields());
        fields.remove("name");
        fields.remove("inputs");
        return new Node(Kind.OBJECT, Collections.unmodifiableMap(fields), List.of(), null);
    }

    private static void inflateAction(final Map<String, Object> action) {
        final var inline = new LinkedHashMap<String, Object>();
        INLINE_TASK.fields().keySet().forEach(key -> {
            if (action.containsKey(key)) {
                inline.put(key, action.remove(key));
            }
        });
        if (!inline.isEmpty()) {
            action.put("inline", inline);
        }
    }

    private static Map<String, Object> flattenAction(final Map<String, Object> definition) {
        final var result = copy(definition);
        final var action = copy(result.get("action"));
        if (action.containsKey("inline")) {
            final var inline = object(action.remove("inline"));
            if (action.containsKey("task")) {
                throw new IllegalArgumentException("Select either a task reference or inline fields, not both");
            }
            action.putAll(inline);
        }
        result.put("action", action);
        return result;
    }

    private static Node fields(final Object... pairs) {
        return named(Kind.OBJECT, pairs);
    }

    private static Node union(final Object... pairs) {
        return named(Kind.UNION, pairs);
    }

    private static Node named(final Kind kind, final Object... pairs) {
        final var fields = new LinkedHashMap<String, Node>();
        for (int i = 0; i < pairs.length; i += 2) {
            fields.put((String) pairs[i], (Node) pairs[i + 1]);
        }
        return new Node(kind, Collections.unmodifiableMap(fields), List.of(), null);
    }

    private static Node list(final Node element) {
        return new Node(Kind.LIST, Map.of(), List.of(), element);
    }

    private static Node dictionary(final Node element) {
        return new Node(Kind.DICTIONARY, Map.of(), List.of(), element);
    }

    private static Node choices(final String... values) {
        return new Node(Kind.CHOICE, Map.of(), List.of(values), null);
    }

    /** Shared ShellIO's line prompt is not rendered by the full-screen frontend.
     * Present it transiently here instead of changing shared rendering or appending to conversation.
     */
    public static CompletionStage<Optional<String>> prompt(final ShellEnv env, final String text) {
        final var pane = env.frontend() instanceof ManagementFrontend frontend ? frontend : null;
        if (pane != null) {
            pane.management(BestieTuiContribution.escape(text));
        } else {
            env.frontend().transcript(BestieTuiContribution.escape(text));
        }
        return env.io().readLine(text).whenComplete((value, failure) -> {
            if (pane != null) {
                pane.management(null);
            }
        });
    }

    private CompletionStage<Optional<Object>> editSecretReference(final FormIO io, final String path) {
        // This is an explicit form action, never navigation or task admission. Metadata cannot grant use.
        return io.secretNames().get().exceptionally(failure -> List.of()).thenCompose(names -> {
            final var manual = "Enter whole reference manually";
            final var options = new ArrayList<String>();
            options.add(manual);
            names.stream()
                    .filter(name -> SECRET_NAME.matcher(name).matches())
                    .distinct()
                    .sorted()
                    .limit(256)
                    .map(name -> "${secrets." + name + "}")
                    .forEach(options::add);
            return io.pick(path + " (names only; no unlock; suggestions are not policy grants)", options)
                    .thenCompose(selected -> {
                        if (selected.isEmpty()) {
                            return completedFuture(Optional.empty());
                        }
                        if (!options.contains(selected.get())) {
                            throw new IllegalArgumentException("Invalid secret suggestion");
                        }
                        final var expression = manual.equals(selected.get())
                                ? io.readLine(
                                        "Whole ${secrets.NAME} reference only (not the secret value; Esc cancels): ")
                                : completedFuture(selected);
                        return expression.thenApply(value -> value.map(text -> {
                            if (!SECRET_REFERENCE.matcher(text).matches()) {
                                throw new IllegalArgumentException("Whole secret reference required");
                            }
                            return (Object) text;
                        }));
                    });
        });
    }

    private CompletionStage<Optional<Object>> editTool(final FormIO io, final String path) {
        final var manual = "Enter exact tool name manually";
        final CompletionStage<BestieManagement.View> observation = io.policy().isBlank()
                ? completedFuture(null)
                : io.toolChoices().apply(io.policy()).exceptionally(failure -> null);
        return observation.thenCompose(view -> {
            final var choices = new LinkedHashMap<String, String>();
            if (view != null && "available".equals(view.status())) {
                for (final var row : view.rows()) {
                    if (Boolean.TRUE.equals(row.fields().get("enabled"))
                            && row.id().equals(row.fields().get("name"))
                            && ("custom:" + row.id()).equals(row.fields().get("trust"))) {
                        final var label = row.id() + " - "
                                + BestieTuiContribution.escape(
                                        String.valueOf(row.fields().get("description")))
                                + (Boolean.TRUE.equals(row.fields().get("readonly")) ? " [readonly" : " [may write")
                                + "; enabled; exact owner trust: custom:" + row.id() + "]";
                        choices.put(label, row.id());
                    }
                }
            }
            final var options = new ArrayList<String>();
            options.add(manual);
            options.addAll(choices.keySet());
            return io.pick(
                            path + " - policy-filtered custom tools (no grant; readonly is a declaration; "
                                    + "trust is a separate owner opt-in)",
                            options)
                    .thenCompose(selected -> {
                        if (selected.isEmpty()) {
                            return completedFuture(Optional.empty());
                        }
                        if (manual.equals(selected.get())) {
                            return io.readLine("Exact tool name (literal; no grant; Esc cancels): ")
                                    .thenApply(value -> value.map(text -> (Object) text));
                        }
                        final var name = choices.get(selected.get());
                        if (name == null) {
                            throw new IllegalArgumentException("Invalid tool selection");
                        }
                        return completedFuture(Optional.of((Object) name));
                    });
        });
    }

    private record FormIO(
            ShellEnv env,
            Supplier<CompletionStage<List<String>>> secretNames,
            Function<String, CompletionStage<BestieManagement.View>> toolChoices,
            String policy)
            implements ShellIO {
        @Override
        public CompletionStage<Optional<String>> readLine(final String text) {
            return prompt(env, text);
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
            return env.io().pick(title, options);
        }

        @Override
        public CompletionStage<Boolean> confirm(final String question) {
            return env.io().confirm(question);
        }

        @Override
        public ApprovalGate approvalGate() {
            return env.io().approvalGate();
        }

        @Override
        public FeedbackGate feedbackGate() {
            return env.io().feedbackGate();
        }
    }

    private enum Kind {
        SECRET_REFERENCE,
        TEXT,
        INTEGER,
        CHOICE,
        OBJECT,
        DICTIONARY,
        LIST,
        UNION
    }

    private record Node(Kind kind, Map<String, Node> fields, List<String> choices, Node element) {}
}
