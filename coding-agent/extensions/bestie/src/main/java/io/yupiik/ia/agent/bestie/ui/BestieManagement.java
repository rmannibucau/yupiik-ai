/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.freeze;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/** Shared, model-free management boundary for HTTP and ShellEnv. No runtime is started by a read. */
public final class BestieManagement {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern SECRET_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern CUSTOM_TOOL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");
    private static final Pattern REPORT_USERNAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.@-]{0,127}");
    public static final List<String> PAGES = List.copyOf(Page.BY_ID.keySet());

    public enum Page {
        TASKS("tasks"),
        AUTOMATIONS("automations"),
        RUNS("runs"),
        INBOX("inbox"),
        KNOWLEDGE("knowledge"),
        SETTINGS("settings"),
        REPORTS("reports"),
        DIAGNOSTICS("diagnostics"),
        ACTIVITY("activity"),
        CUSTOM_TOOLS("custom-tools"),
        SECRETS("secrets"),
        REPORT_USERS("report-users"),
        TASK_CHOICES("task-choices");

        private static final Map<String, Page> BY_ID = index();
        private final String id;

        private static Map<String, Page> index() {
            final var pages = new LinkedHashMap<String, Page>();
            for (final var page : values()) {
                if (pages.putIfAbsent(page.id, page) != null) {
                    throw new IllegalStateException("Duplicate management page ID: " + page.id);
                }
            }
            return Collections.unmodifiableMap(pages);
        }

        Page(final String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public static Page fromId(final String id) {
            final var page = BY_ID.get(id);
            if (page == null) {
                throw new IllegalArgumentException("Unknown management page");
            }
            return page;
        }
    }

    private final Map<String, Port> ports;

    public BestieManagement(final Map<String, Port> ports) {
        if (!Page.BY_ID.keySet().containsAll(ports.keySet())) {
            throw new IllegalArgumentException("Unknown management page");
        }
        this.ports = Map.copyOf(ports);
    }

    /** Explicit product composition, never accepted as a client-selected implementation. */
    public BestieManagement withPort(final String page, final Port port) {
        final var updated = new LinkedHashMap<>(ports);
        updated.put(page, Objects.requireNonNull(port));
        return new BestieManagement(updated);
    }

    /** Construct only after transport authentication. Never accept owner identity from JSON or a URL. */
    public record Owner(String id) {
        public Owner {
            identifier(id);
        }
    }

    /** Explicit integration port for the coordinator/learner. Implementations must use their durable CAS/receipt APIs.
     * Reads and previews MUST NOT invoke a provider, activate a listener/scheduler or acknowledge inbox content.
     * Mutation must bind requestId to the service command and check current policy/revocation and its CAS fence:
     * configuration expectedRevision, task definition targetRevision, or run generation targetRevision.
     * For coordinator actions expectedRevision is the enclosing observation, not a global journal write fence.
     * and recover the existing receipt on retry; UI consent is not a replacement for runtime admission.
     */
    public interface Port {
        CompletionStage<View> read(Owner owner, String target);

        default CompletionStage<View> latestRunForTask(final Owner owner, final String taskId) {
            throw new UnavailableException();
        }

        default CompletionStage<View> runsByLogCorrelation(final Owner owner, final String correlationId) {
            throw new UnavailableException();
        }

        CompletionStage<Result> mutate(Owner owner, Command command);
    }

    public enum Action {
        SAVE(false, true, true),
        CHANGE_ROLE(false, true, true),
        DELETE(false, true, false),
        RESET(false, true, false),
        PREVIEW(false, false, false),
        RUN(true, false, true),
        CANCEL(false, false, false),
        RESUME(true, false, false),
        CHECK_RECOVERY(false, false, false),
        RECONCILE(false, true, false),
        ACKNOWLEDGE_UNKNOWN_EFFECTS(false, true, false),
        ACKNOWLEDGE(false, false, false),
        PURGE(false, true, false),
        REMEMBER(false, false, true),
        IMPORT(false, true, true),
        ACCEPT(false, true, true),
        REJECT(false, false, true),
        FORGET(false, true, false),
        REVOKE_SOURCE(false, true, true),
        LEARN(true, false, false),
        REVERT(false, true, false),
        UNLOCK(false, false, true),
        LOCK(false, false, false);
        private final boolean paid;
        private final boolean destructive;
        private final boolean input;

        Action(final boolean paid, final boolean destructive, final boolean input) {
            this.paid = paid;
            this.destructive = destructive;
            this.input = input;
        }

        public boolean paid() {
            return paid;
        }

        public boolean destructive() {
            return destructive;
        }

        public boolean input() {
            return input;
        }
    }

    public record Command(
            String page,
            Action action,
            String target,
            String expectedRevision,
            String targetRevision,
            String requestId,
            boolean consent,
            Map<String, Object> input) {
        public Command {
            if (!allowed(page).contains(action)) {
                throw new IllegalArgumentException("Unknown management action");
            }
            identifier(requestId);
            if (!target.isEmpty()) {
                if (!("secrets".equals(page) && SECRET_NAME.matcher(target).matches())
                        && !("report-users".equals(page)
                                && REPORT_USERNAME.matcher(target).matches())) {
                    identifier(target);
                }
            }
            bounded(expectedRevision);
            bounded(targetRevision);
            input = object(freeze(input));
            if ((action.paid() || action.destructive()) && !consent) {
                throw new SecurityException("Explicit action consent required");
            }
        }

        @Override
        public String toString() {
            return "Command[page=" + page + ", action=" + action + ", requestId=" + requestId + ", input=<redacted>]";
        }
    }

    public record Row(String id, String revision, String title, Map<String, Object> fields, List<Action> actions) {
        public Row {
            if (id == null
                    || !SECRET_NAME.matcher(id).matches()
                            && !CUSTOM_TOOL_NAME.matcher(id).matches()
                            && !REPORT_USERNAME.matcher(id).matches()) {
                identifier(id);
            }
            bounded(revision);
            Objects.requireNonNull(title);
            fields = object(jsonValue(fields));
            actions = List.copyOf(actions);
        }
    }

    public record View(
            String page,
            String revision,
            String status,
            String message,
            List<Row> rows,
            List<Action> actions,
            List<String> resolvedProjectIds) {
        public View(
                final String page,
                final String revision,
                final String status,
                final String message,
                final List<Row> rows,
                final List<Action> actions) {
            this(page, revision, status, message, rows, actions, null);
        }

        public View {
            final var permitted = allowed(Page.fromId(page));
            bounded(revision);
            rows = List.copyOf(rows);
            actions = List.copyOf(actions);
            resolvedProjectIds = resolvedProjectIds == null ? null : List.copyOf(resolvedProjectIds);
            if (rows.size() > 1000
                    || !permitted.containsAll(actions)
                    || rows.stream().anyMatch(row -> !permitted.containsAll(row.actions()))) {
                throw new IllegalArgumentException("Invalid management projection");
            }
        }

        public Map<String, Object> json() {
            final Map<String, Object> json = Map.of(
                    "page",
                    page,
                    "revision",
                    revision,
                    "status",
                    status,
                    "message",
                    message,
                    "rows",
                    rows.stream()
                            .map(row -> Map.of(
                                    "id",
                                    row.id(),
                                    "revision",
                                    row.revision(),
                                    "title",
                                    row.title(),
                                    "fields",
                                    row.fields(),
                                    "actions",
                                    actionJson(row.actions())))
                            .toList(),
                    "actions",
                    actionJson(actions));
            if (resolvedProjectIds == null) {
                return json;
            }
            final var withProjects = new LinkedHashMap<>(json);
            withProjects.put("resolvedProjectIds", resolvedProjectIds);
            return withProjects;
        }
    }

    public record Result(String status, String message, Map<String, Object> data) {
        public Result {
            data = object(jsonValue(data));
        }

        public Map<String, Object> json() {
            return Map.of("status", status, "message", message, "data", data);
        }
    }

    public CompletionStage<View> read(final Owner owner, final String page, final String target) {
        Objects.requireNonNull(owner);
        final var destination = Page.fromId(page);
        if (!target.isEmpty()) {
            if (destination != Page.SECRETS || !SECRET_NAME.matcher(target).matches()) {
                identifier(target);
            }
        }
        final var port = ports.get(page);
        if (port == null) {
            return CompletableFuture.completedFuture(new View(
                    page,
                    "unavailable",
                    "unavailable",
                    "Controller adapter is not connected. No work was started; unknown is not zero.",
                    List.of(),
                    List.of()));
        }
        return port.read(owner, target).thenApply(view -> {
            if (!view.page().equals(page)) {
                throw new IllegalStateException("Incorrect management projection");
            }
            return view;
        });
    }

    Map<String, Object> reportPreview(final Owner owner, final String target, final boolean includeContent) {
        identifier(target);
        if (!(ports.get(Page.REPORTS.id()) instanceof BestieReportPage page)) {
            throw new BestieJournal.JournalException("not-found", "Report preview is unavailable");
        }
        return page.preview(owner, target, includeContent);
    }

    /** Optional agent and model selection are specific to the read-only task choice projection. */
    public CompletionStage<View> readTaskChoices(final Owner owner, final String policy, final String agent) {
        return readTaskChoices(owner, policy, agent, "");
    }

    public CompletionStage<View> readTaskChoices(
            final Owner owner, final String policy, final String agent, final String modelRef) {
        Objects.requireNonNull(owner);
        if (!agent.isEmpty()) {
            identifier(agent);
        }
        if ((agent.isEmpty() && modelRef.isEmpty()) || !ports.containsKey(BestieTaskChoices.PAGE)) {
            return read(owner, BestieTaskChoices.PAGE, policy);
        }
        if (!policy.isEmpty()) {
            identifier(policy);
        }
        if (ports.get(BestieTaskChoices.PAGE) instanceof BestieTaskChoices choices) {
            return choices.read(owner, policy, agent, modelRef);
        }
        throw new UnavailableException();
    }

    public CompletionStage<Result> mutate(final Owner owner, final Command command) {
        Objects.requireNonNull(owner);
        final var port = ports.get(command.page());
        if (port == null) {
            throw new UnavailableException();
        }
        return port.mutate(owner, command);
    }

    public CompletionStage<View> latestRunForTask(final Owner owner, final String taskId) {
        Objects.requireNonNull(owner);
        identifier(taskId);
        final var port = ports.get(Page.RUNS.id());
        if (port == null) {
            throw new UnavailableException();
        }
        return port.latestRunForTask(owner, taskId);
    }

    public CompletionStage<View> runsByLogCorrelation(final Owner owner, final String correlationId) {
        Objects.requireNonNull(owner);
        if (!CoordinatorRecords.isLogCorrelationId(correlationId)) {
            throw new IllegalArgumentException("Exact log correlation ID required");
        }
        final var port = ports.get(Page.RUNS.id());
        if (port == null) {
            return read(owner, Page.RUNS.id(), ""); // Standard unavailable projection.
        }
        return port.runsByLogCorrelation(owner, correlationId);
    }

    static String logCorrelationId(final String input) {
        final var text = input.strip();
        final var candidate = text.startsWith("run=") ? text.substring(4) : text;
        return CoordinatorRecords.isLogCorrelationId(candidate) ? candidate : "";
    }

    public static Set<Action> allowed(final String page) {
        final var destination = Page.BY_ID.get(page);
        return destination == null ? Set.of() : allowed(destination);
    }

    private static Set<Action> allowed(final Page page) {
        return switch (page) {
            case TASKS -> Set.of(Action.SAVE, Action.DELETE, Action.RESET, Action.PREVIEW, Action.RUN);
            case AUTOMATIONS -> Set.of(Action.SAVE, Action.DELETE, Action.RESET, Action.PREVIEW);
            case RUNS ->
                Set.of(
                        Action.CANCEL,
                        Action.RESUME,
                        Action.CHECK_RECOVERY,
                        Action.RECONCILE,
                        Action.ACKNOWLEDGE_UNKNOWN_EFFECTS);
            case INBOX -> Set.of(Action.ACKNOWLEDGE, Action.PURGE);
            case KNOWLEDGE ->
                Set.of(
                        Action.REMEMBER,
                        Action.IMPORT,
                        Action.ACCEPT,
                        Action.REJECT,
                        Action.FORGET,
                        Action.REVOKE_SOURCE,
                        Action.LEARN,
                        Action.REVERT);
            case SETTINGS -> Set.of(Action.SAVE, Action.RESET);
            case SECRETS -> Set.of(Action.SAVE, Action.DELETE, Action.UNLOCK, Action.LOCK);
            case REPORT_USERS -> Set.of(Action.SAVE, Action.DELETE, Action.CHANGE_ROLE);
            case REPORTS -> Set.of(Action.DELETE, Action.PURGE);
            case DIAGNOSTICS -> Set.of(Action.PURGE);
            case ACTIVITY, CUSTOM_TOOLS, TASK_CHOICES -> Set.of();
        };
    }

    /** Projections preserve JSON null for unknown telemetry; configuration input deliberately forbids it. */
    private static Object jsonValue(final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            final var copy = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> {
                if (!(key instanceof String text)) {
                    throw new IllegalArgumentException("JSON key required");
                }
                copy.put(text, jsonValue(item));
            });
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            return Collections.unmodifiableList(
                    list.stream().map(BestieManagement::jsonValue).toList());
        }
        return freeze(value);
    }

    private static List<Map<String, Object>> actionJson(final List<Action> actions) {
        return actions.stream()
                .map(action -> Map.<String, Object>of(
                        "id",
                        action.name(),
                        "paid",
                        action.paid(),
                        "destructive",
                        action.destructive(),
                        "input",
                        action.input()))
                .toList();
    }

    private static void identifier(final String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid management identity");
        }
    }

    private static void bounded(final String value) {
        if (value == null || value.isBlank() || value.length() > 256) {
            throw new IllegalArgumentException("Revision required");
        }
    }

    public static final class UnavailableException extends IllegalStateException {
        public UnavailableException() {
            super("Management adapter unavailable");
        }
    }
}
