/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.question.Question;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Narrow, owner-confirmed task management; runtime admission remains with management. */
public final class BestieTaskTool implements EmbeddedTool {
    private static final Set<String> FIELDS =
            Set.of("operation", "page", "target", "expected_revision", "target_revision", "request_id", "input");
    private static final Set<String> PAGES = Set.of("tasks", "runs", "inbox", "reports");
    private static final String FAILURE = "bestie_tasks could not complete the request. Do not retry automatically; "
            + "inspect the receipt using the original requestId (request_id) before taking further action.";
    private final JsonMapper mapper;
    private final Supplier<BestieManagement> management;
    private final Supplier<BestieManagement.Owner> authenticate;

    public BestieTaskTool(
            final JsonMapper mapper,
            final Supplier<BestieManagement> management,
            final Supplier<BestieManagement.Owner> authenticate) {
        this.mapper = Objects.requireNonNull(mapper);
        this.management = Objects.requireNonNull(management);
        this.authenticate = Objects.requireNonNull(authenticate);
    }

    @Override
    public String name() {
        return "bestie_tasks";
    }

    @Override
    public String description(final Path workdir) {
        return "Read tasks, runs, inbox or reports without starting work. Save or run tasks, or cancel runs, "
                + "only after separate explicit user confirmation of the exact command. RUN can spend money "
                + "and start background work, subject to runtime admission. Read first, preserve the observed "
                + "view/row revisions, and reload after SAVE before requesting RUN. SAVE input is "
                + "{\"definition\":{...}}; RUN input is {\"values\":{...}}. Both are JSON strings, not nested tool arguments. "
                + "A definition uses enabled, project, workspace:{path}, executionPolicy, prompt, mode (PLAN/BUILD), "
                + "restrictions and optional limits (maxDuration/maxInvocationDuration are ISO-8601 durations). "
                + "Omitted limits use finite defaults; owner policy and accounting requirements still apply. "
                + "Copy an existing approved definition's policy structure when available. RUN values are typed scalars, "
                + "for example {\"values\":{\"topic\":{\"type\":\"string\",\"stringValue\":\"tests\"}}}; "
                + "integer and boolean use integerValue and booleanValue. No inputs means {\"values\":{}}. "
                + "Ask the owner for missing policy choices; never invent credential grants or spending authority.";
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.AGENT;
    }

    @Override
    public boolean readonly() {
        return false;
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "operation", Schemas.strEnum("Exact operation.", "read", "save", "run", "cancel"),
                        "page", Schemas.strEnum("Management page.", "tasks", "runs", "inbox", "reports"),
                        "target", Schemas.str("Target id; empty only for a page read. SAVE requires the new task id."),
                        "expected_revision", Schemas.str("Required enclosing observation revision for writes."),
                        "target_revision", Schemas.str("Required target revision for writes."),
                        "request_id", Schemas.str("Required caller-supplied receipt identity for writes."),
                        "input", Schemas.str("JSON object string: SAVE {definition:{...}}, RUN {values:{...}}.")),
                "operation",
                "page");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        if (context == null || context.subagentId() != null || context.subagentName() != null) {
            return ToolResult.error("bestie_tasks requires an owner context, not a subagent.");
        }
        final String page;
        final String target;
        final BestieManagement.Command command;
        try {
            if (args == null || !FIELDS.containsAll(args.keySet())) {
                throw new IllegalArgumentException();
            }
            final var operation = text(args, "operation");
            page = text(args, "page");
            if (!PAGES.contains(page)) {
                throw new IllegalArgumentException();
            }
            target = args.containsKey("target") ? text(args, "target") : "";
            if ("read".equals(operation)) {
                command = null;
            } else {
                final var action =
                        switch (operation) {
                            case "save" -> BestieManagement.Action.SAVE;
                            case "run" -> BestieManagement.Action.RUN;
                            case "cancel" -> BestieManagement.Action.CANCEL;
                            default -> throw new IllegalArgumentException();
                        };
                if (!("tasks".equals(page)
                                && (action == BestieManagement.Action.SAVE || action == BestieManagement.Action.RUN))
                        && !("runs".equals(page) && action == BestieManagement.Action.CANCEL)) {
                    throw new IllegalArgumentException();
                }
                // Prospective consent is never dispatched until the exact feedback answer is checked.
                command = new BestieManagement.Command(
                        page,
                        action,
                        text(args, "target"),
                        text(args, "expected_revision"),
                        text(args, "target_revision"),
                        text(args, "request_id"),
                        true,
                        args.containsKey("input") || action.input()
                                ? BestieConfigurationDocument.parse(mapper, text(args, "input"))
                                : Map.of());
            }
        } catch (final RuntimeException invalid) {
            return ToolResult.error("Invalid bestie_tasks input. Use the exact supported fields, pages and operations; "
                    + "writes require target, revisions, request_id and a valid JSON object input where applicable.");
        }
        try {
            if (cancelled(context)) {
                return cancelled();
            }
            final var owner = Objects.requireNonNull(authenticate.get());
            final var service = Objects.requireNonNull(management.get());
            if (command == null) {
                return ToolResult.ok(mapper.toString(service.read(owner, page, target)
                        .toCompletableFuture()
                        .get(30, TimeUnit.SECONDS)
                        .json()));
            }
            if (context.feedback() == null || cancelled(context)) {
                return cancelled();
            }
            final var id = "bestie-task-" + UUID.randomUUID();
            final var json = mapper.toString(Map.of(
                    "page",
                    command.page(),
                    "action",
                    command.action().name(),
                    "target",
                    command.target(),
                    "expected_revision",
                    command.expectedRevision(),
                    "target_revision",
                    command.targetRevision(),
                    "request_id",
                    command.requestId(),
                    "consent",
                    command.consent(),
                    "input",
                    command.input()));
            final var prompt = "Confirm this exact immutable management command for owner " + owner.id() + ". "
                    + (command.action() == BestieManagement.Action.RUN
                            ? "RUN may spend money and start background work. This is separate RUN consent, "
                                    + "not SAVE consent, and remains subject to background runtime admission. "
                            : "This consent applies only to this command, not to any subsequent RUN. ")
                    + "\n" + json;
            if (cancelled(context)) {
                return cancelled();
            }
            final var answers =
                    context.feedback().ask(List.of(new Question(id, prompt, List.of("Confirm", "Cancel"), false)));
            if (cancelled(context) || answers == null || !"Confirm".equals(answers.get(id))) {
                return cancelled();
            }
            final var currentOwner = Objects.requireNonNull(authenticate.get());
            if (!owner.equals(currentOwner)) {
                return ToolResult.error(FAILURE);
            }
            if (cancelled(context)) {
                return cancelled();
            }
            return ToolResult.ok(mapper.toString(service.mutate(currentOwner, command)
                    .toCompletableFuture()
                    .get(30, TimeUnit.SECONDS)
                    .json()));
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolResult.error(FAILURE);
        } catch (final Exception failure) {
            return ToolResult.error(FAILURE);
        }
    }

    private static String text(final Map<String, Object> args, final String field) {
        if (!(args.get(field) instanceof String value)) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static boolean cancelled(final ToolContext context) {
        return Thread.currentThread().isInterrupted() || context.isCancelled() || context.isCallCancelled();
    }

    private static ToolResult cancelled() {
        return ToolResult.ok("{\"cancelled\":true,\"message\":\"No mutation dispatched.\"}");
    }
}
