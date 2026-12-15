/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Action;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Command;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Row;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.View;
import io.yupiik.ia.agent.core.llm.Tool;
import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Metadata and confirmation boundary for embedded chat; no generic management, runner or content tools. */
public final class BestieChatTools {
    private static final int LIMIT = 30;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Set<String> VIEW_STATES =
            Set.of("available", "observed", "last-recorded", "definitions-only", "partial");
    private static final Set<String> RUN_STATES = Set.of(
            "queued",
            "preparing",
            "running",
            "finishing",
            "cancellation-pending",
            "waiting",
            "blocked",
            "reconciliation-required",
            "succeeded",
            "failed",
            "cancelled");
    private static final Set<String> REPORT_STATES =
            Set.of("published", "expired", "deleted", "revoked", "unavailable");
    private static final Set<String> INBOX_OUTCOMES =
            Set.of("succeeded", "failed", "cancelled", "rejected", "expired", "blocked", "skipped");
    private final BestieManagement management;
    private final BestieManagement.Owner owner;

    public BestieChatTools(final BestieManagement management, final BestieManagement.Owner owner) {
        this.management = Objects.requireNonNull(management);
        this.owner = Objects.requireNonNull(owner);
    }

    public static List<Tool> definitions(final boolean admin) {
        final var tools = new ArrayList<>(List.of(
                tool("bestie_tasks", "List task metadata, or inspect a specific task.", "taskId", false),
                tool("bestie_latest_run", "Most recently admitted recorded run for a task.", "taskId", true),
                tool("bestie_run", "Inspect metadata for a specific run.", "runId", true),
                tool(
                        "bestie_reports",
                        "List report metadata (omit reportId), or inspect a specific report by ID. Does not read the report.",
                        "reportId",
                        false),
                tool(
                        "bestie_automations",
                        "List automation enabled flags, or inspect a specific automation.",
                        "automationId",
                        false),
                tool("bestie_activity", "Summarize last recorded activity counts, not worker liveness.", "", false),
                tool(
                        "bestie_inbox",
                        "List inbox metadata without reading content or acknowledging it.",
                        "inboxId",
                        false)));
        if (admin) {
            tools.add(tool(
                    "bestie_propose_cancel",
                    "Propose cancellation of an existing run. Requires explicit approval.",
                    "runId",
                    true));
            tools.add(tool(
                    "bestie_propose_pause",
                    "Propose disabling an existing automation, without cancelling its runs. Requires explicit approval.",
                    "automationId",
                    true));
            tools.add(tool(
                    "bestie_propose_acknowledge",
                    "Propose marking one inbox item read. Requires explicit approval.",
                    "inboxId",
                    true));
        }
        return List.copyOf(tools);
    }

    private static Tool tool(final String name, final String description, final String key, final boolean required) {
        return Tool.function(
                name,
                description,
                Map.of(
                        "type",
                        "object",
                        "properties",
                        key.isEmpty() ? Map.of() : Map.of(key, Map.of("type", "string", "maxLength", 128)),
                        "required",
                        required ? List.of(key) : List.of(),
                        "additionalProperties",
                        false));
    }

    public Result call(final String name, final Map<String, Object> args, final boolean admin) {
        if (name == null || args == null) {
            return result("invalid-arguments");
        }
        if (!admin && name.startsWith("bestie_propose_")) {
            return result("forbidden");
        }
        try {
            return switch (name) {
                case "bestie_tasks" -> inspect("tasks", argument(args, "taskId", false));
                case "bestie_latest_run" -> {
                    final var task = argument(args, "taskId", true);
                    yield project(
                            "runs",
                            management
                                    .latestRunForTask(owner, task)
                                    .toCompletableFuture()
                                    .join(),
                            "",
                            task);
                }
                case "bestie_run" -> inspect("runs", argument(args, "runId", true));
                case "bestie_reports" -> inspect("reports", reportFilter(args));
                case "bestie_automations" -> inspect("automations", argument(args, "automationId", false));
                case "bestie_activity" -> inspect("activity", argument(args, "", false));
                case "bestie_inbox" -> inspect("inbox", argument(args, "inboxId", false));
                case "bestie_propose_cancel" -> propose("runs", Action.CANCEL, argument(args, "runId", true));
                case "bestie_propose_pause" ->
                    propose("automations", Action.SAVE, argument(args, "automationId", true));
                case "bestie_propose_acknowledge" ->
                    propose("inbox", Action.ACKNOWLEDGE, argument(args, "inboxId", true));
                default -> result("unknown-tool");
            };
        } catch (final InvalidArguments invalid) {
            return result("invalid-arguments");
        } catch (final RuntimeException failure) {
            return result(error(failure));
        }
    }

    private static String argument(final Map<String, Object> args, final String key, final boolean required) {
        if (args.isEmpty() && !required) {
            return "";
        }
        if (!key.isEmpty() && args.size() == 1 && args.get(key) instanceof String id && identifier(id)) {
            return id;
        }
        throw new InvalidArguments();
    }

    /** Empty string selects the report list; a nonempty ID selects exactly one report. */
    public static String reportFilter(final Map<String, Object> args) {
        if (args.isEmpty()) {
            return "";
        }
        if (args.size() == 1 && args.containsKey("reportId")) {
            final var id = args.get("reportId");
            if (id == null || (id instanceof String text && text.isBlank())) {
                return "";
            }
        }
        return argument(args, "reportId", false);
    }

    private View read(final String page, final String target) {
        return management.read(owner, page, target).toCompletableFuture().join();
    }

    private Result inspect(final String page, final String target) {
        return project(page, read(page, target), target, "");
    }

    private Result project(final String page, final View view, final String target, final String task) {
        if (!page.equals(view.page()) || !VIEW_STATES.contains(view.status())) {
            return result("unavailable");
        }
        final var rows = view.rows().stream()
                .filter(row -> identifier(row.id()) && (target.isEmpty() || target.equals(row.id())))
                .filter(row -> task.isEmpty() || task.equals(row.fields().get("taskId")))
                .limit(LIMIT + 1L)
                .toList();
        final var links = new ArrayList<Link>();
        final var items = rows.stream()
                .limit(LIMIT)
                .map(row -> {
                    if (page.equals("reports")) {
                        final var url = reportUrl(row);
                        if (url != null) {
                            links.add(new Link("Open report " + row.id(), url));
                        }
                    }
                    return metadata(page, row);
                })
                .toList();
        return new Result(
                Map.of("status", view.status(), "items", items, "truncated", rows.size() > LIMIT), links, null);
    }

    private static Map<String, Object> metadata(final String page, final Row row) {
        final var input = row.fields();
        final var result = new LinkedHashMap<String, Object>();
        result.put("id", row.id());
        switch (page) {
            case "tasks" -> {
                id(input, result, "executionPolicy");
                choice(input, result, "status", Set.of("removed-by-overlay"));
            }
            case "runs" -> {
                id(input, result, "taskId");
                choice(input, result, "status", RUN_STATES);
                numbers(input, result, "generation", "invocation");
                flags(input, result, "claimsHeld", "cancelRequested");
                times(input, result, "admittedAt", "nextEligible", "expiresAt");
            }
            case "automations" -> {
                flags(input, result, "enabled");
                choice(input, result, "status", Set.of("removed-by-overlay"));
                final var action = map(input.get("action"));
                id(action.isEmpty() ? input : action, result, "task");
            }
            case "reports" -> {
                choice(input, result, "status", REPORT_STATES);
                numbers(input, result, "publishedAt", "expiresAt", "publishedBytes");
                final var context = map(input.get("context"));
                id(context.isEmpty() ? input : context, result, "taskId");
                id(context.isEmpty() ? input : context, result, "runId");
            }
            case "inbox" -> {
                flags(input, result, "unread");
                numbers(input, result, "expiresAt");
                final var content = map(input.get("content"));
                id(content, result, "runId");
                flags(content, result, "needsAttention");
                choice(content, result, "outcome", INBOX_OUTCOMES);
            }
            case "activity" -> {
                times(input, result, "sampledAt");
                final var work = map(input.get("work"));
                final var counts = new LinkedHashMap<String, Object>();
                choice(work, counts, "status", Set.of("last-recorded", "unavailable"));
                numbers(work, counts, "active", "queued", "waiting", "blocked", "uncertain");
                result.put("work", Map.copyOf(counts));
            }
            default -> throw new IllegalArgumentException("Unknown metadata projection");
        }
        return Map.copyOf(result);
    }

    private Result propose(final String page, final Action action, final String target) {
        final var view = read(page, target);
        if (!VIEW_STATES.contains(view.status())) {
            return result("unavailable");
        }
        final var row = view.rows().stream()
                .filter(item -> target.equals(item.id()))
                .findFirst()
                .orElse(null);
        if (row == null || !eligible(row, action)) {
            return result("not-eligible");
        }
        final var proposal = new Proposal(this, page, action, target, view.revision(), row.revision());
        return new Result(Map.of("status", "confirmation-required"), List.of(), proposal);
    }

    private static boolean eligible(final Row row, final Action action) {
        return row.actions().contains(action)
                && switch (action) {
                    case CANCEL -> true;
                    case SAVE -> Boolean.TRUE.equals(row.fields().get("enabled"));
                    case ACKNOWLEDGE -> Boolean.TRUE.equals(row.fields().get("unread"));
                    default -> false;
                };
    }

    /** Call only from the authenticated admin confirmation path, with the original server-side proposal. */
    public String confirm(final Proposal proposal) {
        return confirm(proposal, () -> true);
    }

    /** The transport can re-check its admin binding after the revision read, immediately before submitting. */
    public String confirm(final Proposal proposal, final BooleanSupplier authorized) {
        if (proposal == null || proposal.issuer != this) {
            return "Invalid proposal.";
        }
        synchronized (proposal) {
            if (!authorized.getAsBoolean()) {
                return "Admin authorization is no longer current.";
            }
            if (proposal.outcome == null) {
                proposal.outcome = execute(proposal, authorized);
            }
            return proposal.outcome;
        }
    }

    private String execute(final Proposal proposal, final BooleanSupplier authorized) {
        try {
            final var view = read(proposal.page, proposal.target);
            final var matches = VIEW_STATES.contains(view.status())
                    && (proposal.action == Action.CANCEL || proposal.expectedRevision.equals(view.revision()))
                    && view.rows().stream()
                            .anyMatch(row -> proposal.target.equals(row.id())
                                    && proposal.targetRevision.equals(row.revision())
                                    && eligible(row, proposal.action));
            if (!matches) {
                return "The target changed or is no longer eligible. Nothing was submitted.";
            }
            if (!authorized.getAsBoolean()) {
                return "Admin authorization is no longer current.";
            }
            final var input = proposal.action == Action.SAVE
                    ? Map.<String, Object>of("pauseOnly", true)
                    : Map.<String, Object>of();
            final var outcome = management
                    .mutate(
                            owner,
                            new Command(
                                    proposal.page,
                                    proposal.action,
                                    proposal.target,
                                    proposal.expectedRevision,
                                    proposal.targetRevision,
                                    proposal.id,
                                    true,
                                    input))
                    .toCompletableFuture()
                    .join();
            return switch (proposal.action) {
                case CANCEL ->
                    "recorded".equals(outcome.status())
                            ? "Cancellation request recorded; termination is not confirmed."
                            : "Cancellation was not confirmed.";
                case SAVE ->
                    "applied".equals(outcome.status())
                            ? "Automation definition paused. Existing runs were not cancelled."
                            : "Automation pause was not confirmed.";
                case ACKNOWLEDGE ->
                    "applied".equals(outcome.status())
                            ? "Inbox item marked read."
                            : "Inbox acknowledgment was not confirmed.";
                default -> "Action unavailable.";
            };
        } catch (final RuntimeException failure) {
            return "Action could not be confirmed (" + error(failure) + "). Inspect the current state before retrying.";
        }
    }

    private static String reportUrl(final Row row) {
        final var location = map(row.fields().get("location"));
        if (!"published".equals(row.fields().get("status"))
                || !"ready".equals(location.get("servingStatus"))
                || !row.id().equals(location.get("reportId"))
                || !(location.get("viewerUrl") instanceof String url)) {
            return null;
        }
        try {
            final var uri = URI.create(url);
            final var host = uri.getHost();
            return "http".equals(uri.getScheme())
                            && host != null
                            && Set.of("127.0.0.1", "localhost", "[::1]").contains(host)
                            && uri.getPort() > 0
                            && uri.getPort() <= 65535
                            && ("/reports/" + row.id()).equals(uri.getRawPath())
                            && uri.getRawUserInfo() == null
                            && uri.getRawQuery() == null
                            && uri.getRawFragment() == null
                    ? url
                    : null;
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
    }

    private static String error(final RuntimeException failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof SecurityException) {
            return "forbidden";
        }
        if (cause instanceof JournalException journal) {
            final var code = journal.code();
            if (List.of("stale-revision", "not-found", "revoked", "expired", "not-ready")
                    .contains(code)) {
                return code;
            }
        }
        return "unavailable";
    }

    private static Result result(final String status) {
        return new Result(Map.of("status", status), List.of(), null);
    }

    private static Map<?, ?> map(final Object value) {
        return value instanceof Map<?, ?> fields ? fields : Map.of();
    }

    private static boolean identifier(final String text) {
        return ID.matcher(text).matches();
    }

    private static void id(final Map<?, ?> from, final Map<String, Object> to, final String key) {
        if (from.get(key) instanceof String text && identifier(text)) {
            to.put(key, text);
        }
    }

    private static void choice(
            final Map<?, ?> from, final Map<String, Object> to, final String key, final Set<String> allowed) {
        if (from.get(key) instanceof String text && allowed.contains(text)) {
            to.put(key, text);
        }
    }

    private static void numbers(final Map<?, ?> from, final Map<String, Object> to, final String... keys) {
        for (final var key : keys) {
            if (from.get(key) instanceof Number number) {
                to.put(key, number.longValue());
            }
        }
    }

    private static void flags(final Map<?, ?> from, final Map<String, Object> to, final String... keys) {
        for (final var key : keys) {
            if (from.get(key) instanceof Boolean flag) {
                to.put(key, flag);
            }
        }
    }

    private static void times(final Map<?, ?> from, final Map<String, Object> to, final String... keys) {
        for (final var key : keys) {
            if (from.get(key) instanceof String time && time.length() <= 40) {
                try {
                    to.put(key, Instant.parse(time).toString());
                } catch (final DateTimeParseException invalid) {
                    // No raw field value in the projection.
                }
            }
        }
    }

    /** Only data is model-visible. Links and pending proposals belong to the authenticated UI. */
    public record Result(Map<String, Object> data, List<Link> links, Proposal proposal) {
        public Result {
            data = Map.copyOf(data);
            links = List.copyOf(links);
        }
    }

    public record Link(String label, String url) {}

    /** Opaque issuer-bound capability; never reconstruct from model output or client JSON. */
    public static final class Proposal {
        private final BestieChatTools issuer;
        private final String id = UUID.randomUUID().toString();
        private final String page;
        private final Action action;
        private final String target;
        private final String expectedRevision;
        private final String targetRevision;
        private String outcome;

        private Proposal(
                final BestieChatTools issuer,
                final String page,
                final Action action,
                final String target,
                final String expectedRevision,
                final String targetRevision) {
            this.issuer = issuer;
            this.page = page;
            this.action = action;
            this.target = target;
            this.expectedRevision = expectedRevision;
            this.targetRevision = targetRevision;
        }

        public String id() {
            return id;
        }

        public String summary() {
            return switch (action) {
                case CANCEL -> "Request cancellation of run " + target + "?";
                case SAVE -> "Pause automation " + target + "?";
                case ACKNOWLEDGE -> "Mark inbox item " + target + " as read?";
                default -> throw new IllegalStateException("Unsupported proposal");
            };
        }
    }

    private static final class InvalidArguments extends IllegalArgumentException {}
}
