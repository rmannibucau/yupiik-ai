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
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.tui.TuiUiContribution;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One contribution replaces the old Activity-only contribution; all interaction uses asynchronous ShellIO. */
public final class BestieTuiContribution implements TuiUiContribution {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final String MANAGED_WORKSPACE = "Use a managed workspace instead";
    private static final String REUSE_WORKSPACE = "Set a reusable workspace path";
    private static final String DISABLE_INDEPENDENT = "Turn off independent runs for this task";
    private static final String ENABLE_INDEPENDENT = "Opt in to independent runs for this task";
    private final BestieManagement management;
    private final Supplier<BestieManagement.Owner> authenticate;
    private final Executor executor;
    private final JsonMapper mapper;
    private final BiConsumer<Long, Runnable> schedule;
    private final BestieConfigurationService configuration;

    private enum Definition {
        AGENT("agents", "Agent"),
        PROJECT("projects", "Project"),
        EXECUTION_POLICY("executionPolicies", "Execution policy"),
        DATA_POLICY("dataPolicies", "Data policy");

        private final String key;
        private final String label;

        Definition(final String key, final String label) {
            this.key = key;
            this.label = label;
        }
    }

    /** authenticate must revalidate local instance ownership/capabilities on each read and mutation. */
    public BestieTuiContribution(
            final BestieManagement management,
            final Supplier<BestieManagement.Owner> authenticate,
            final Executor executor,
            final JsonMapper mapper,
            final BiConsumer<Long, Runnable> schedule) {
        this(management, authenticate, executor, mapper, schedule, null);
    }

    public BestieTuiContribution(
            final BestieManagement management,
            final Supplier<BestieManagement.Owner> authenticate,
            final Executor executor,
            final JsonMapper mapper,
            final BiConsumer<Long, Runnable> schedule,
            final BestieConfigurationService configuration) {
        this.mapper = mapper;
        this.management = management;
        this.authenticate = authenticate;
        this.executor = executor;
        this.schedule = schedule;
        this.configuration = configuration;
    }

    @Override
    public String title() {
        return "Bestie";
    }

    @Override
    public String welcome() {
        return "Model-free management. Paid work requires an explicit action; unavailable is not idle.";
    }

    @Override
    public List<Page> pages() {
        final var pages = new ArrayList<>(BestieManagement.PAGES.stream()
                .map(page -> new Page(page, label(page), env -> open(env, page)))
                .toList());
        if (configuration != null) {
            pages.add(new Page("configuration", "Owner configuration", this::openConfiguration));
        }
        return List.copyOf(pages);
    }

    private CompletionStage<ShellOutcome> openConfiguration(final ShellEnv env) {
        final var options =
                java.util.Arrays.stream(Definition.values()).map(it -> it.label).toList();
        return env.io()
                .pick("Owner configuration (model-free; does not activate work)", options)
                .thenCompose(selected -> {
                    final var index = selected.map(options::indexOf).orElse(-1);
                    if (index < 0) {
                        return completedFuture(ShellOutcome.none());
                    }
                    return configure(env, Definition.values()[index], null)
                            .thenApply(result -> result.<ShellOutcome>map(saved -> ShellOutcome.status(
                                            "Saved " + escape(saved.id()) + " at " + escape(saved.revision())
                                                    + ". No work was activated. " + escape(saved.notice())))
                                    .orElseGet(ShellOutcome::none));
                })
                .exceptionally(BestieTuiContribution::configurationFailure);
    }

    private CompletionStage<Optional<SavedDefinition>> configure(
            final ShellEnv env, final Definition kind, final String parentRevision) {
        return configurationCall(configuration::configurationDraft).thenCompose(draft -> {
            final var revision = (String) draft.get("revision");
            if (parentRevision != null && !parentRevision.equals(revision)) {
                throw new IllegalStateException("Stale Bestie configuration revision");
            }
            final var definitions = object(object(draft.get("guided")).get("definitions"));
            final var overlay = "Bestie override";
            final var base = "Owner base configuration";
            final var layers =
                    Boolean.TRUE.equals(draft.get("baseEditable")) ? List.of(overlay, base) : List.of(overlay);
            return env.io()
                    .pick(kind.label + " - select the file to change", layers)
                    .thenCompose(selected -> {
                        if (selected.isEmpty() || !layers.contains(selected.get())) {
                            return completedFuture(Optional.empty());
                        }
                        final var layer = base.equals(selected.get()) ? "base" : "overlay";
                        final var inherited = kind == Definition.AGENT
                                && "overlay".equals(layer)
                                && Boolean.TRUE.equals(definitions.get("overlayInheritsAgents"));
                        if (inherited) {
                            final var message =
                                    "This file inherits the base agent list. Edit the defining file; adding an "
                                            + "overlay list would replace the inherited agents.";
                            return env.io().pick(message, List.of("Back")).thenApply(ignored -> Optional.empty());
                        }
                        final var create = "Create " + kind.label;
                        final var options = new ArrayList<>(List.of(create));
                        if (parentRevision == null) {
                            ((List<?>) object(definitions.get(layer)).get(kind.key))
                                    .forEach(id -> options.add("Edit " + id));
                        }
                        return env.io()
                                .pick(kind.label + " definitions in " + selected.get(), options, 12)
                                .thenCompose(action -> {
                                    if (action.isEmpty() || !options.contains(action.get())) {
                                        return completedFuture(Optional.empty());
                                    }
                                    final var creating = create.equals(action.get());
                                    final var id = creating
                                            ? BestieTuiEditor.prompt(
                                                    env, kind.label + " ID (letters, digits, _ or -; Esc cancels): ")
                                            : completedFuture(
                                                    Optional.of(action.get().substring("Edit ".length())));
                                    return id.thenCompose(name -> {
                                        if (name.isEmpty() || name.get().isBlank()) {
                                            return completedFuture(Optional.empty());
                                        }
                                        if (!ID.matcher(name.get()).matches()
                                                || name.get().length() > 64) {
                                            throw new IllegalArgumentException("Invalid definition ID");
                                        }
                                        return new BestieTuiEditor(mapper)
                                                .ownerDefinition(env, kind.key, creating)
                                                .thenCompose(value -> value.filter(it -> !it.isEmpty())
                                                        .map(patch -> approveDefinition(
                                                                env,
                                                                revision,
                                                                kind,
                                                                layer,
                                                                name.get(),
                                                                creating,
                                                                patch,
                                                                parentRevision != null))
                                                        .orElseGet(() -> completedFuture(Optional.empty())));
                                    });
                                });
                    });
        });
    }

    private CompletionStage<Optional<SavedDefinition>> approveDefinition(
            final ShellEnv env,
            final String revision,
            final Definition kind,
            final String layer,
            final String id,
            final boolean create,
            final Map<String, Object> patch,
            final boolean nested) {
        final var edit = Map.<String, Object>of(
                "op",
                create ? "create-definition" : "edit-definition",
                "layer",
                layer,
                "kind",
                kind.key,
                "id",
                id,
                "value",
                patch);
        return configurationCall(() -> configuration.previewGuidedConfiguration(revision, null, null, edit))
                .thenCompose(preview -> {
                    final var title = (create ? "Create " : "Edit ") + kind.label + " " + escape(id);
                    final var review = title + " in " + layer + " at revision " + escape(revision)
                            + "\nProposed field changes: " + escape(mapper.toString(patch))
                            + "\n" + escape((String) preview.get("restartNotice"))
                            + " No work is activated and no running session is changed."
                            + (nested
                                    ? " This save is separate from the enclosing draft and persists if it is canceled."
                                    : "");
                    final var pane =
                            env.frontend() instanceof TuiUiContribution.ManagementFrontend frontend ? frontend : null;
                    if (pane != null) {
                        pane.management(review);
                    }
                    final var approve = "Confirm " + title;
                    return env.io()
                            .pick(
                                    pane == null ? review : title + "? Explicit confirmation required.",
                                    List.of("Cancel - no changes", approve))
                            .whenComplete((selected, failure) -> {
                                if (pane != null) {
                                    pane.management(null);
                                }
                            })
                            .thenCompose(selected ->
                                    selected.filter(approve::equals).isEmpty()
                                            ? completedFuture(Optional.empty())
                                            : configurationCall(() -> configuration.saveConfiguration(
                                                            revision, null, null, List.of(edit)))
                                                    .thenApply(saved -> Optional.of(new SavedDefinition(
                                                            id, (String) saved.get("revision"), (String)
                                                                    saved.get("restartNotice")))));
                });
    }

    private <T> CompletionStage<T> configurationCall(final Supplier<T> action) {
        return CompletableFuture.supplyAsync(
                () -> {
                    Objects.requireNonNull(authenticate.get(), "Owner authentication required");
                    return action.get();
                },
                executor);
    }

    private static ShellOutcome configurationFailure(final Throwable cause) {
        final var failure = cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null
                ? cause.getCause()
                : cause;
        if (failure instanceof IllegalStateException
                && "Stale Bestie configuration revision".equals(failure.getMessage())) {
            return ShellOutcome.error(
                    "Configuration changed. Reopen the editor to review the current revision; nothing was retried.");
        }
        if (failure instanceof IllegalArgumentException) {
            return ShellOutcome.error(
                    "Invalid configuration draft. Check required fields, unique IDs and policy values.");
        }
        return ShellOutcome.error(
                "Configuration unavailable or save status unknown. Reload before trying again; nothing was retried.");
    }

    private record SavedDefinition(String id, String revision, String notice) {}

    private CompletionStage<ShellOutcome> open(final ShellEnv env, final String page) {
        final CompletionStage<java.util.Optional<String>> target = page.equals("custom-tools")
                ? env.io().readLine("Execution policy identity (empty cancels): ")
                : completedFuture(java.util.Optional.of(""));
        return target.thenCompose(selected -> {
                    if (selected.isEmpty()) {
                        return completedFuture(ShellOutcome.none());
                    }
                    return CompletableFuture.supplyAsync(authenticate, executor)
                            .thenComposeAsync(owner -> management.read(owner, page, selected.get()), executor)
                            .thenCompose(view -> show(env, view, selected.get(), ""));
                })
                .exceptionally(failure -> {
                    if (failure.getCause() instanceof TaskDraftFailure draft) {
                        return ShellOutcome.error(escape(draft.getMessage()));
                    }
                    return failure.getCause() instanceof NestedConfigurationFailure nested
                            ? configurationFailure(nested.getCause())
                            : ShellOutcome.error("Management unavailable or command status unknown. Reload and inspect"
                                    + " receipts before a new action; nothing was automatically retried.");
                });
    }

    private CompletionStage<ShellOutcome> inspect(final ShellEnv env, final String page, final String target) {
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.read(owner, page, target), executor)
                .thenCompose(view -> show(env, view, target, ""));
    }

    private CompletionStage<ShellOutcome> searchRuns(final ShellEnv env, final String correlationId) {
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.runsByLogCorrelation(owner, correlationId), executor)
                .thenCompose(view -> show(env, view, "", correlationId));
    }

    private CompletionStage<ShellOutcome> promptRunSearch(
            final ShellEnv env,
            final TuiUiContribution.ManagementFrontend pane,
            final BestieManagement.View view,
            final boolean showingCorrelation) {
        final var prompt = "Enter a full log correlation ID (or run=<ID>) to search all retained runs. "
                + "Other text filters the recent list; blank reloads it. Esc cancels.";
        if (pane != null) {
            pane.management("# Runs\n\n" + escape(prompt) + "\n");
        }
        return env.io()
                .readLine(prompt)
                .whenComplete((answer, failure) -> {
                    if (pane != null) {
                        pane.management(null);
                    }
                })
                .thenCompose(answer -> {
                    if (answer.isEmpty()) {
                        return completedFuture(ShellOutcome.none());
                    }
                    final var input = answer.get();
                    final var id = BestieManagement.logCorrelationId(input);
                    if (!id.isEmpty()) {
                        return searchRuns(env, id);
                    }
                    if (input.strip().startsWith("run=")) {
                        return completedFuture(ShellOutcome.error("Enter the full 64-character log correlation ID."));
                    }
                    if (input.isBlank()) {
                        return inspect(env, "runs", "");
                    }
                    if (!showingCorrelation) {
                        return show(env, view, "", input);
                    }
                    return CompletableFuture.supplyAsync(authenticate, executor)
                            .thenComposeAsync(owner -> management.read(owner, "runs", ""), executor)
                            .thenCompose(recent -> show(env, recent, "", input));
                });
    }

    private CompletionStage<Optional<String>> diagnosticInput(
            final ShellEnv env, final TuiUiContribution.ManagementFrontend pane, final String prompt) {
        // The native line editor does not render the ShellIO prompt itself.
        if (pane != null) {
            pane.management("# Diagnostics\n\n" + prompt + "\n");
        }
        return env.io().readLine(prompt).whenComplete((answer, failure) -> {
            if (pane != null) {
                pane.management(null);
            }
        });
    }

    private CompletionStage<ShellOutcome> selectDiagnosticRun(
            final ShellEnv env, final TuiUiContribution.ManagementFrontend pane) {
        return diagnosticInput(env, pane, "Enter an exact run ID, or press Enter on blank to browse Runs. Esc cancels.")
                .thenCompose(id -> {
                    if (id.isEmpty()) {
                        return completedFuture(ShellOutcome.none());
                    }
                    final var run = id.get().strip();
                    if (run.isEmpty()) {
                        return inspect(env, "runs", "");
                    }
                    if (!ID.matcher(run).matches()) {
                        return completedFuture(
                                ShellOutcome.error("Invalid run ID. Use up to 128 letters, digits, hyphens or"
                                        + " underscores, starting with a letter or digit."));
                    }
                    return inspect(env, "diagnostics", run);
                });
    }

    private String render(final BestieManagement.View view, final String search) {
        return render(view, search, true);
    }

    private String render(final BestieManagement.View view, final String search, final boolean exact) {
        final var page = BestieManagement.Page.fromId(view.page());
        final var text = new StringBuilder("# ")
                .append(label(view.page()))
                .append("\n\n")
                .append(escape(view.status()))
                .append(": ")
                .append(escape(view.message()))
                .append("\n\n");
        if (page != BestieManagement.Page.SECRETS) {
            text.append(pagePurpose(page)).append("\n\n");
            if (!view.actions().isEmpty()) {
                text.append("Page actions: ");
                text.append(String.join(
                        " / ",
                        view.actions().stream()
                                .map(action -> actionLabel(view, new Choice("", view.revision(), action)))
                                .toList()));
                text.append("\n\n");
            }
        }
        if (page == BestieManagement.Page.ACTIVITY && exact) {
            text.append("Source freshness is recorded under budgets.learning.sources, with safe source, observed chunk "
                    + "revision, assessment identity, last progress and qualified state. These are bounded last-recorded "
                    + "chunk observations, not current whole-source completion or retention. Unknown is not zero.\n\n"
                    + "Queued, staged or assessing work is not successful retention. Automatic learning requires a "
                    + "stable source (default 15-minute grace) and finite batch budgets; continuously active conversations may "
                    + "remain ineligible. Refresh does not scan sources.\n\n"
                    + "For immediate retention, Open Knowledge and use the model-free explicit remember action. "
                    + "Published knowledge is for a new or explicitly refreshed compatible snapshot; an unrelated "
                    + "active prompt keeps its existing pin.\n\n");
        } else if (page == BestieManagement.Page.ACTIVITY) {
            text.append("Recorded status is not controller liveness or termination. Unknown is not zero.\n\n");
        }
        int shown = 0;
        final var query = search.toLowerCase(Locale.ROOT);
        final var correlation = page == BestieManagement.Page.RUNS ? BestieManagement.logCorrelationId(search) : "";
        for (final var row : view.rows()) {
            if (!correlation.isEmpty()) {
                if (!correlation.equals(row.fields().get("logCorrelationId"))) {
                    continue;
                }
            } else if (!query.isEmpty()) {
                final var searchable = new LinkedHashMap<>(row.fields());
                if (page == BestieManagement.Page.RUNS) {
                    searchable.remove("logCorrelationId");
                }
                if (!(row.id() + row.title() + mapper.toString(searchable))
                        .toLowerCase(Locale.ROOT)
                        .contains(query)) {
                    continue;
                }
            }
            shown++;
            text.append("## ")
                    .append(escape(row.title()))
                    .append("\n\n")
                    .append(escape(row.id()))
                    .append(" (revision ")
                    .append(escape(row.revision()))
                    .append(")\n\n");
            if (page == BestieManagement.Page.RUNS
                    && row.fields().get("logCorrelationId") instanceof String id
                    && id.equals(BestieManagement.logCorrelationId(id))) {
                text.append("Log correlation ID:\n\n```text\n").append(id).append("\n```\n\n");
            }
            if (page == BestieManagement.Page.RUNS) {
                appendPendingRetention(text, row.fields().get("pendingRetention"));
            }
            if (exact && page != BestieManagement.Page.DIAGNOSTICS) {
                if (page == BestieManagement.Page.AUTOMATIONS) {
                    appendSummary(text, page, row.fields());
                }
                text.append(escape(mapper.toString(row.fields()))).append("\n\n");
            } else {
                appendSummary(text, page, row.fields());
            }
        }
        if (shown == 0
                && page == BestieManagement.Page.DIAGNOSTICS
                && !view.rows().isEmpty()) {
            text.append("No loaded events match. Submit an empty filter to show all loaded events.\n\n");
        } else if (shown == 0 && !correlation.isEmpty() && !"unavailable".equals(view.status())) {
            text.append("No retained run matches this log correlation ID.\n\n");
        } else if (shown == 0 && !exact) {
            text.append(view.rows().isEmpty() ? "No records in this observation.\n\n" : "No matching records.\n\n");
        }
        return text.toString();
    }

    private void appendPendingRetention(final StringBuilder text, final Object value) {
        if (!(value instanceof Map<?, ?> retention)) {
            return;
        }
        final var trigger = retention.get("trigger");
        if (!"task-deletion".equals(trigger) && !"same-task-admission".equals(trigger)) {
            return;
        }
        text.append("Pending retention: ")
                .append("task-deletion".equals(trigger) ? "task deletion" : "later admission of the same task")
                .append(" queued a retention check for this run.\n\n");
        if (retention.get("holds") instanceof List<?> holds) {
            for (final var hold : holds) {
                if (!(hold instanceof String code)) {
                    continue;
                }
                final var label =
                        switch (code) {
                            case "recorded-expiry-pending" -> "Recorded retention expiry has not been reached";
                            case "terminal-transition-required" -> "Verified terminal transition required";
                            case "claims-held" -> "Run claims still held";
                            case "isolation-unverified" -> "Run content isolation unverified";
                            case "schedule-occurrence-pending" -> "Scheduled occurrence still pending";
                            case "pinned" -> "Run pinned by another run";
                            case "retention-hold-recorded" -> "Retention hold recorded";
                            case "outcome-references" ->
                                "Run outcome still references artifacts, evidence, or a checkpoint";
                            case "accounting-unsettled" -> "Usage accounting unsettled";
                            case "delivery-unverified" -> "Terminal delivery unverified";
                            case "retention-evidence-unavailable" -> "Some retention evidence is unavailable";
                            default -> null;
                        };
                if (label != null) {
                    text.append("- ").append(label).append('\n');
                }
            }
        }
        text.append("\nRead-only observation. This does not establish eligibility or remove any data.\n\n");
    }

    private void appendSummary(
            final StringBuilder text, final BestieManagement.Page page, final Map<String, Object> fields) {
        final var labels =
                switch (page) {
                    case ACTIVITY -> List.of("sampledAt", "runRecordsStatus", "storageStatus");
                    case TASKS -> List.of("status", "mode", "agent", "executionPolicy");
                    case AUTOMATIONS -> List.of("status", "enabled", "task");
                    case RUNS ->
                        List.of(
                                "admittedAt",
                                "expiresAt",
                                "status",
                                "reason",
                                "taskId",
                                "generation",
                                "cancelRequested");
                    case INBOX -> List.of("kind", "unread", "needsAttention", "taskId", "runId");
                    case REPORTS -> List.of("status", "taskId", "runId");
                    case DIAGNOSTICS -> List.of("phase", "outcome", "detail", "policyRule");
                    case KNOWLEDGE -> List.of("kind", "scope", "status");
                    case CUSTOM_TOOLS -> List.of("description", "enabled", "readonly");
                    case TASK_CHOICES -> List.of("values");
                    case SETTINGS, SECRETS, REPORT_USERS -> List.<String>of();
                };
        for (final var key : labels) {
            final var value = fields.get(key);
            if (value instanceof String || value instanceof Boolean || value instanceof Number) {
                text.append("- ")
                        .append(key)
                        .append(": ")
                        .append(escape(String.valueOf(value)))
                        .append('\n');
            }
        }
        if (page == BestieManagement.Page.ACTIVITY && fields.get("journalStorage") instanceof Map<?, ?> usage) {
            text.append("- Journal storage: ");
            if ("measured".equals(usage.get("status"))) {
                text.append(escape(String.valueOf(usage.get("usedBytes"))))
                        .append(" bytes used of ")
                        .append(escape(String.valueOf(usage.get("limitBytes"))))
                        .append(" bytes; ")
                        .append(escape(String.valueOf(usage.get("reservedBytes"))))
                        .append(" bytes reserved; at least ")
                        .append(escape(String.valueOf(usage.get("reclaimableBytes"))))
                        .append(" bytes reclaimable");
            } else {
                text.append(escape(String.valueOf(usage.get("status"))));
            }
            text.append('\n');
        }
        if (page == BestieManagement.Page.RUNS && "worker-failed".equals(fields.get("reason"))) {
            text.append("The worker ended without an accepted completion. Inspect diagnostics for this run.\n");
        }
        if (page == BestieManagement.Page.AUTOMATIONS && fields.get("scheduleForecast") instanceof Map<?, ?> forecast) {
            if (fields.get("triggerDetails") instanceof Map<?, ?> trigger) {
                final var type = String.valueOf(trigger.get("type"));
                final var details =
                        switch (type) {
                            case "once" -> " at " + trigger.get("instant");
                            case "interval" ->
                                " every " + trigger.get("interval") + ", anchored at " + trigger.get("anchor");
                            case "daily" ->
                                " at " + trigger.get("time") + " " + trigger.get("timezone")
                                        + (trigger.get("weekdays") instanceof List<?> days
                                                ? " " + days
                                                : " (every day)");
                            case "cron" -> " " + trigger.get("expression") + " (" + trigger.get("timezone") + ")";
                            default -> "";
                        };
                text.append("- Trigger: ").append(escape(type + details)).append('\n');
            }
            final var next =
                    switch (String.valueOf(forecast.get("status"))) {
                        case "calculated" -> forecast.get("nextInstant") + " (calculated, not a dispatch guarantee)";
                        case "disabled" -> "Disabled";
                        case "no-upcoming" -> "No upcoming occurrence found";
                        default -> "Unavailable";
                    };
            text.append("- Next scheduled occurrence: ").append(escape(next)).append('\n');
            if (fields.get("scheduleObservation") instanceof Map<?, ?> schedule
                    && schedule.get("pendingOccurrence") instanceof String pending) {
                text.append("- Recorded pending occurrence: ")
                        .append(escape(pending))
                        .append('\n');
            }
        }
        text.append('\n');
    }

    private CompletionStage<ShellOutcome> show(
            final ShellEnv env, final BestieManagement.View view, final String observedTarget, final String search) {
        return show(env, view, observedTarget, search, false);
    }

    private CompletionStage<ShellOutcome> show(
            final ShellEnv env,
            final BestieManagement.View view,
            final String observedTarget,
            final String search,
            final boolean justUnlocked) {
        // A transient pane must not append repeated observations to conversation/evidence.
        final var pane = env.frontend() instanceof TuiUiContribution.ManagementFrontend frontend ? frontend : null;
        final var nativeSecrets = view.page().equals("secrets") && env.io().secretFormAvailable();
        final var diagnostics = view.page().equals("diagnostics");
        final var runs = view.page().equals("runs") && observedTarget.isEmpty();
        final var correlation = runs ? BestieManagement.logCorrelationId(search) : "";
        final var legacyUnlock = justUnlocked && !nativeSecrets;
        if (pane == null) {
            env.frontend().transcript(render(view, search));
        } else {
            pane.management(legacyUnlock ? render(view, search) : paneText(view, search));
        }
        final var choices = new ArrayList<Choice>();
        // Report account passwords must never pass through the generic JSON editor/transcript.
        if (!view.page().equals("report-users")) {
            view.actions().stream()
                    .filter(action -> action != BestieManagement.Action.CHECK_RECOVERY)
                    .forEach(action -> choices.add(new Choice("", view.revision(), action)));
            view.rows()
                    .forEach(row -> row.actions().stream()
                            .filter(action -> action != BestieManagement.Action.CHECK_RECOVERY
                                    || canCheckRecovery(view, row, observedTarget))
                            .forEach(action -> choices.add(new Choice(row.id(), row.revision(), action))));
        }
        final var labels = new ArrayList<>(choices.stream()
                .map(choice -> actionLabel(view, choice)
                        + (choice.action().paid() ? " [PAID - explicit consent]" : "")
                        + (choice.action().destructive() ? " [changes/deletes data]" : ""))
                .toList());
        labels.add("Refresh observation (model-free)");
        labels.add(
                diagnostics
                        ? "Filter loaded events (optional)"
                        : runs ? "Search Runs" : "Search this bounded projection");
        labels.add(diagnostics ? "Load diagnostics by run ID" : "Inspect exact record identity");
        for (final var page : BestieManagement.PAGES) {
            labels.add("Open " + label(page));
        }
        final var links = new ArrayList<Link>();
        final var viewers = new ArrayList<String>();
        for (final var row : view.rows()) {
            for (final var field : List.of("taskId", "runId")) {
                if (row.fields().get(field) instanceof String id
                        && ID.matcher(id).matches()) {
                    links.add(new Link(field.equals("taskId") ? "tasks" : "runs", id));
                    labels.add("Inspect referenced " + field + " " + id + " from " + row.id());
                }
            }
            if (view.page().equals("runs")) {
                if (!correlation.isEmpty()) {
                    links.add(new Link("runs", row.id()));
                    labels.add("Inspect run " + row.id());
                }
                links.add(new Link("diagnostics", row.id()));
                labels.add("Inspect diagnostics for " + row.id());
            }
        }
        if (view.page().equals("activity")) {
            for (final var row : view.rows()) {
                if (row.fields().get("runRecords") instanceof List<?> records) {
                    for (final var record : records) {
                        if (record instanceof Map<?, ?> fields
                                && fields.get("runId") instanceof String id
                                && ID.matcher(id).matches()) {
                            links.add(new Link("runs", id));
                            labels.add("Inspect run " + id + " at recorded stage "
                                    + escape(String.valueOf(fields.get("status"))));
                        }
                    }
                }
            }
        }
        if (view.page().equals("reports")) {
            for (final var row : view.rows()) {
                if (viewerUrl(row) != null) {
                    viewers.add(row.id());
                    labels.add("Open separately paired report viewer for " + row.id());
                }
            }
        }
        final var exactObservation = "Show exact management observation";
        if (pane != null && !view.page().equals("secrets") && !view.rows().isEmpty()) {
            labels.add(exactObservation);
        }
        final var actionTitle = label(view.page()) + " actions - Esc returns without changes";
        final var picker = legacyUnlock
                ? env.io().pick("Secrets - Vault unlocked", labels)
                : pane == null
                        ? env.io().pick(actionTitle, labels)
                        : env.io()
                                .readLine("Enter opens actions/navigation; Esc returns without changes")
                                .thenCompose(answer -> answer.isEmpty()
                                        ? completedFuture(java.util.Optional.<String>empty())
                                        : env.io().pick(actionTitle, labels));
        final var monitor = pane != null && view.page().equals("activity")
                ? new ActivityMonitor(pane, view, observedTarget, search)
                : null;
        if (monitor != null) {
            monitor.schedule();
        }
        return picker.whenComplete((selection, failure) -> {
                    if (monitor != null) {
                        monitor.close();
                    } else if (pane != null
                            && (!nativeSecrets
                                    || failure != null
                                    || selection.isEmpty()
                                    || !labels.subList(0, choices.size()).contains(selection.orElseThrow()))) {
                        pane.management(null);
                    }
                })
                .thenCompose(selection -> {
                    if (selection.isEmpty()) {
                        return completedFuture(ShellOutcome.none());
                    }
                    if (pane != null && exactObservation.equals(selection.get()) && labels.contains(exactObservation)) {
                        pane.management(render(view, search) + "\nEnter returns to the summary; Esc closes.\n");
                        return env.io()
                                .readLine("Enter returns to the summary; Esc closes")
                                .whenComplete((answer, failure) -> pane.management(null))
                                .thenCompose(answer -> answer.isEmpty()
                                        ? completedFuture(ShellOutcome.none())
                                        : correlation.isEmpty()
                                                ? inspect(env, view.page(), observedTarget)
                                                : searchRuns(env, correlation));
                    }
                    final var index = labels.indexOf(selection.get());
                    if (index < 0) {
                        return completedFuture(ShellOutcome.error("Invalid action selection"));
                    }
                    final var navigation = index - choices.size();
                    if (navigation == 0) {
                        return correlation.isEmpty()
                                ? inspect(env, view.page(), observedTarget)
                                : searchRuns(env, correlation);
                    }
                    if (navigation == 1) {
                        if (diagnostics) {
                            if (view.rows().isEmpty()) {
                                return show(env, view, observedTarget, "");
                            }
                            return diagnosticInput(
                                            env,
                                            pane,
                                            "Filter loaded events by reason code, phase or outcome. "
                                                    + "Enter on blank shows all loaded events; Esc cancels.")
                                    .thenCompose(
                                            query -> query.map(value -> show(env, view, observedTarget, value.strip()))
                                                    .orElseGet(() -> completedFuture(ShellOutcome.none())));
                        }
                        if (runs) {
                            return promptRunSearch(env, pane, view, !correlation.isEmpty());
                        }
                        return env.io()
                                .readLine("Search (empty shows all): ")
                                .thenCompose(query -> query.map(value -> show(env, view, observedTarget, value))
                                        .orElseGet(() -> completedFuture(ShellOutcome.none())));
                    }
                    if (navigation == 2) {
                        if (diagnostics) {
                            return selectDiagnosticRun(env, pane);
                        }
                        return env.io()
                                .readLine("Exact record identity (empty lists all): ")
                                .thenCompose(id -> id.map(value -> inspect(env, view.page(), value))
                                        .orElseGet(() -> completedFuture(ShellOutcome.none())));
                    }
                    if (navigation >= 3 && navigation < 3 + BestieManagement.PAGES.size()) {
                        return open(env, BestieManagement.PAGES.get(navigation - 3));
                    }
                    if (navigation >= 3 + BestieManagement.PAGES.size() + links.size()) {
                        final var reportId = viewers.get(navigation - 3 - BestieManagement.PAGES.size() - links.size());
                        // Read current authority again: the picker can remain open past expiry/revocation.
                        return CompletableFuture.supplyAsync(authenticate, executor)
                                .thenComposeAsync(owner -> management.read(owner, "reports", reportId), executor)
                                .thenApply(current -> {
                                    final var url = current.rows().stream()
                                            .filter(row -> row.id().equals(reportId))
                                            .map(this::viewerUrl)
                                            .filter(Objects::nonNull)
                                            .findFirst()
                                            .orElse(null);
                                    if (url == null) {
                                        return ShellOutcome.error(
                                                "Report viewer unavailable or report expired. No listener was"
                                                        + " started.");
                                    }
                                    env.frontend().openExternalUrl(url);
                                    return ShellOutcome.status(
                                            "Viewer URL offered to the terminal frontend; use Alt+O if browser"
                                                    + " auto-open is disabled. Pair separately there. Unverified task"
                                                    + " output; navigation is not task approval.");
                                });
                    }
                    if (navigation >= 3 + BestieManagement.PAGES.size()) {
                        final var link = links.get(navigation - 3 - BestieManagement.PAGES.size());
                        return inspect(env, link.page(), link.target());
                    }
                    final var choice = choices.get(index);
                    if (choice.action() == BestieManagement.Action.CHECK_RECOVERY) {
                        return checkRecovery(env, view, choice);
                    }
                    if (view.page().equals("secrets")) {
                        final var operation = new BestieTuiSecrets(
                                        management,
                                        authenticate,
                                        executor,
                                        schedule,
                                        unlocked -> show(env, unlocked, "", "", true))
                                .apply(env, view, choice.action(), choice.target());
                        if (!nativeSecrets) {
                            return operation;
                        }
                        return operation
                                .thenCompose(outcome -> {
                                    if (choice.action() == BestieManagement.Action.SAVE
                                            && outcome.equals(ShellOutcome.none())
                                            && env.io().secretFormAvailable()) {
                                        // Return to the observation; a fresh action selection is always required.
                                        return show(env, view, observedTarget, search);
                                    }
                                    return completedFuture(outcome);
                                })
                                .whenComplete((outcome, failure) -> {
                                    if (pane != null) {
                                        pane.management(null);
                                    }
                                });
                    }
                    final var needTarget =
                            choice.target().isEmpty() && !view.page().equals("settings");
                    return (needTarget
                                    ? BestieTuiEditor.prompt(env, "Target identity (Esc cancels): ")
                                    : completedFuture(java.util.Optional.of(choice.target())))
                            .thenCompose(target -> {
                                if (target.isEmpty()
                                        || needTarget && target.get().isBlank()) {
                                    return completedFuture(ShellOutcome.none());
                                }
                                final var boundChoice = choice.target().isEmpty()
                                        ? view.rows().stream()
                                                .filter(row -> row.id().equals(target.get()))
                                                .findFirst()
                                                .map(row -> new Choice(row.id(), row.revision(), choice.action()))
                                                .orElse(choice)
                                        : choice;
                                final var revision = new AtomicReference<>(view.revision());
                                return input(env, view, boundChoice, target.get(), revision)
                                        .thenCompose(input -> {
                                            if (input.isEmpty()) {
                                                return completedFuture(ShellOutcome.none());
                                            }
                                            final var data = parse(mapper, mapper.toString(input.get()));
                                            final var expectedRevision = revision.get();
                                            final var targetRevision =
                                                    boundChoice.revision().equals(view.revision())
                                                            ? expectedRevision
                                                            : boundChoice.revision();
                                            return approveInput(
                                                            env,
                                                            view,
                                                            observedTarget.isEmpty(),
                                                            expectedRevision,
                                                            new Choice(
                                                                    boundChoice.target(),
                                                                    targetRevision,
                                                                    boundChoice.action()),
                                                            target.get(),
                                                            data)
                                                    .thenCompose(approved -> {
                                                        if (approved.isEmpty()) {
                                                            return completedFuture(ShellOutcome.none());
                                                        }
                                                        final var command = new BestieManagement.Command(
                                                                view.page(),
                                                                choice.action(),
                                                                target.get(),
                                                                expectedRevision,
                                                                targetRevision,
                                                                UUID.randomUUID()
                                                                        .toString(),
                                                                true,
                                                                approved.get());
                                                        // Make the identity inspectable even if authority revalidation
                                                        // or the response fails after a durable commit.
                                                        env.frontend().transcript("Request " + command.requestId());
                                                        return CompletableFuture.supplyAsync(authenticate, executor)
                                                                .thenComposeAsync(
                                                                        owner -> management.mutate(owner, command),
                                                                        executor)
                                                                .thenCompose(result -> {
                                                                    if (view.page()
                                                                                    .equals("tasks")
                                                                            && choice.action()
                                                                                    == BestieManagement.Action.SAVE
                                                                            && result.status()
                                                                                    .equals("applied")) {
                                                                        return savedTask(env, command, result);
                                                                    }
                                                                    return completedFuture(ShellOutcome.status(escape(
                                                                            "Request " + command.requestId() + "\n"
                                                                                    + result.status() + ": "
                                                                                    + result.message()
                                                                                    + "\n"
                                                                                    + mapper.toString(result.data()))));
                                                                })
                                                                .exceptionally(failure -> ShellOutcome.error(
                                                                        "Request " + command.requestId()
                                                                                + ": management unavailable or"
                                                                                + " command status unknown."
                                                                                + " Reload and inspect"
                                                                                + " receipts before a new"
                                                                                + " action; nothing was"
                                                                                + " automatically retried."));
                                                    });
                                        });
                            });
                });
    }

    private boolean canCheckRecovery(
            final BestieManagement.View view, final BestieManagement.Row row, final String observedTarget) {
        return view.page().equals("runs")
                && ("observed".equals(view.status()) || "available".equals(view.status()))
                && (observedTarget.isEmpty() || observedTarget.equals(row.id()))
                && ID.matcher(row.id()).matches()
                && canonicalGeneration(row.revision())
                && Boolean.TRUE.equals(row.fields().get("claimsHeld"))
                && "reconciliation-required".equals(row.fields().get("status"));
    }

    private boolean canonicalGeneration(final String revision) {
        try {
            final var generation = Long.parseLong(revision);
            return generation >= 0 && Long.toString(generation).equals(revision);
        } catch (final NumberFormatException invalid) {
            return false;
        }
    }

    private CompletionStage<ShellOutcome> checkRecovery(
            final ShellEnv env, final BestieManagement.View view, final Choice choice) {
        final var command = new BestieManagement.Command(
                view.page(),
                choice.action(),
                choice.target(),
                view.revision(),
                choice.revision(),
                UUID.randomUUID().toString(),
                false,
                Map.of());
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.mutate(owner, command), executor)
                .thenApply(result -> {
                    if (!choice.target().equals(result.data().get("runId"))
                            || !choice.revision().equals(result.data().get("generation"))) {
                        return ShellOutcome.error(
                                "Recovery check did not match the selected attempt. No release was requested.");
                    }
                    final var status =
                            switch (result.status()) {
                                case "held",
                                        "ready",
                                        "released",
                                        "unchanged",
                                        "active",
                                        "blocked-by-claims",
                                        "unknown" -> result.message();
                                default -> null;
                            };
                    if (status == null) {
                        return ShellOutcome.error("Recovery check could not be verified. No release was requested.");
                    }
                    final var text = new StringBuilder("Recovery check for run ")
                            .append(escape(choice.target()))
                            .append(", generation ")
                            .append(choice.revision())
                            .append(": ")
                            .append(escape(status));
                    final var guidance = result.data().get("guidance") instanceof List<?> entries ? entries : List.of();
                    if (result.data().get("blockers") instanceof List<?> blockers) {
                        for (var index = 0; index < blockers.size(); index++) {
                            if (blockers.get(index) instanceof String blocker) {
                                text.append("\n- ").append(escape(blocker));
                                if (index < guidance.size() && guidance.get(index) instanceof String detail) {
                                    text.append(": ").append(escape(detail));
                                }
                            }
                        }
                    }
                    return ShellOutcome.transcript(
                            text.append("\n\nThis check did not release claims or verify external effects."
                                            + " Any release requires a separate action and a fresh backend check.")
                                    .toString());
                })
                .exceptionally(
                        failure -> ShellOutcome.error(
                                "Recovery check unavailable or the attempt changed. Refresh the run observation. No release was requested."));
    }

    private CompletionStage<ShellOutcome> savedTask(
            final ShellEnv env, final BestieManagement.Command command, final BestieManagement.Result result) {
        final var definition = command.input().get("definition");
        final var name = definition instanceof Map<?, ?> fields && fields.get("name") instanceof String title
                ? title
                : command.target();
        final var saved = "Saved task definition " + escape(name) + " (" + escape(command.target())
                + "). This did not run the task. Request " + command.requestId() + ": " + escape(result.message());
        final var open = "Open saved task " + escape(command.target());
        return env.io()
                .pick(saved, List.of(open, "Back to task list", "Close"))
                .thenCompose(answer -> {
                    if (answer.filter(open::equals).isPresent()) {
                        env.frontend().transcript(saved);
                        return inspect(env, "tasks", command.target());
                    }
                    if (answer.filter("Back to task list"::equals).isPresent()) {
                        env.frontend().transcript(saved);
                        return inspect(env, "tasks", "");
                    }
                    return completedFuture(ShellOutcome.status(saved));
                })
                .exceptionally(failure -> ShellOutcome.status(saved + " Current observation could not be opened."));
    }

    private CompletionStage<java.util.Optional<Map<String, Object>>> input(
            final ShellEnv env,
            final BestieManagement.View view,
            final Choice choice,
            final String target,
            final AtomicReference<String> revision) {
        if (view.page().equals("tasks") && choice.action() == BestieManagement.Action.RUN) {
            final var declaration = view.rows().stream()
                    .filter(row -> row.id().equals(target))
                    .findFirst()
                    .map(row -> row.fields().get("inputs"));
            return new BestieTuiRunInputs(mapper, env).edit(declaration.orElse(null));
        }
        if (view.page().equals("knowledge")
                && switch (choice.action()) {
                    case REMEMBER, IMPORT, ACCEPT, REJECT, REVOKE_SOURCE -> true;
                    default -> false;
                }) {
            return new BestieTuiEditor(mapper).knowledge(env, choice.action(), this::taskChoices);
        }
        if (choice.action() == BestieManagement.Action.SAVE
                && List.of("tasks", "automations", "settings").contains(view.page())) {
            final var row = view.rows().stream()
                    .filter(item -> item.id().equals(target) && item.actions().contains(BestieManagement.Action.SAVE))
                    .findFirst();
            final var protectedEdit = configuration != null && ("settings".equals(view.page()) || row.isPresent());
            final var saved = protectedEdit
                    ? configurationCall(() -> configuration.managementDraft(view.revision(), view.page(), target))
                    : completedFuture(Map.<String, Object>of());
            final var key = "settings".equals(view.page()) ? "overlay" : "definition";
            return saved.thenCompose(draft -> new BestieTuiEditor(mapper)
                    .edit(
                            env,
                            view.page(),
                            protectedEdit
                                    ? object(draft.get(key))
                                    : row.map(item -> editableFields(view.page(), item.fields()))
                                            .orElse(Map.of()),
                            () -> CompletableFuture.supplyAsync(authenticate, executor)
                                    .thenComposeAsync(owner -> management.read(owner, "secrets", "names"), executor)
                                    .thenApply(names -> "available".equals(names.status())
                                            ? names.rows().stream()
                                                    .map(BestieManagement.Row::id)
                                                    .toList()
                                            : List.of()),
                            policy -> CompletableFuture.supplyAsync(authenticate, executor)
                                    .thenComposeAsync(
                                            owner -> management.read(owner, BestieCustomToolChoices.PAGE, policy),
                                            executor),
                            this::taskChoices,
                            configuration == null || "settings".equals(view.page())
                                    ? null
                                    : kind -> createReference(env, kind, revision),
                            "automations".equals(view.page())
                                    ? new BestieSavedTaskPicker(
                                            () -> savedTasks(""), () -> createSavedTask(env, revision))
                                    : null)
                    .thenApply(edited -> edited.map(values -> {
                        if (!protectedEdit) {
                            if ("tasks".equals(view.page()) && values.containsKey("preserveHidden")) {
                                throw new TaskDraftFailure("preserveHidden is reserved for protected task edits.");
                            }
                            return values;
                        }
                        final var input = new LinkedHashMap<>(values);
                        input.put("preserveHidden", true);
                        return input;
                    })));
        }
        return choice.action().input()
                ? env.io()
                        .readLine("Explicit JSON input (Esc cancels): ")
                        .thenApply(value -> value.map(text -> parse(mapper, text)))
                : completedFuture(Optional.of(Map.of()));
    }

    private CompletionStage<BestieManagement.View> savedTasks(final String target) {
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.read(owner, "tasks", target), executor);
    }

    private static Map<String, Object> editableFields(final String page, final Map<String, Object> fields) {
        if (!"tasks".equals(page)) {
            return fields;
        }
        final var editable = new LinkedHashMap<>(fields);
        List.of(
                        "workspaceMode",
                        "projectAliases",
                        "projectMembershipUncertain",
                        "permitsIndependentRuns",
                        "independentRunsIneligibilityReasons")
                .forEach(editable::remove);
        return editable;
    }

    private CompletionStage<Optional<Map<String, Object>>> approveInput(
            final ShellEnv env,
            final BestieManagement.View view,
            final boolean fullView,
            final String revision,
            final Choice choice,
            final String target,
            final Map<String, Object> data) {
        if (!"tasks".equals(view.page()) || choice.action() != BestieManagement.Action.SAVE) {
            return confirmPreview(env, view.page(), revision, choice, target, data, TaskReview.NONE)
                    .thenApply(answer ->
                            answer.filter(it -> it.startsWith("Confirm ")).map(it -> data));
        }
        final var tasks = fullView && revision.equals(view.revision()) ? completedFuture(view) : savedTasks("");
        return tasks.thenCompose(current -> {
            if (!"available".equals(current.status()) || !revision.equals(current.revision())) {
                throw new TaskDraftFailure("Task assignments changed or are unavailable. Reopen Tasks and review"
                        + " the draft before saving. Nothing was saved.");
            }
            final var rows = current.rows().stream()
                    .filter(row -> !"removed-by-overlay".equals(row.fields().get("status")))
                    .toList();
            final var project = projectId(object(data.get("definition")).get("project"));
            final var unobservedProjectUnresolved = project != null
                    && current.resolvedProjectIds() != null
                    && !current.resolvedProjectIds().contains(project);
            return approveTask(env, revision, choice, target, data, rows, unobservedProjectUnresolved);
        });
    }

    private CompletionStage<Optional<Map<String, Object>>> approveTask(
            final ShellEnv env,
            final String revision,
            final Choice choice,
            final String target,
            final Map<String, Object> input,
            final List<BestieManagement.Row> rows,
            final boolean unobservedProjectUnresolved) {
        final var saved = rows.stream()
                .filter(row -> target.equals(row.id()))
                .findFirst()
                .map(BestieManagement.Row::fields)
                .orElse(Map.of());
        final var protectedEdit = Boolean.TRUE.equals(input.get("preserveHidden"));
        final var definition = new LinkedHashMap<>(object(input.get("definition")));
        final var savedReusable = "reusable".equals(saved.get("workspaceMode"));
        final boolean reusable;
        if (protectedEdit) {
            if (definition.containsKey("workspace")) {
                throw new TaskDraftFailure("A protected task edit cannot set a workspace path. Remove the workspace"
                        + " field from the draft. To set a new reusable path, edit the trusted configuration.");
            }
            if (definition.containsKey("workspaceMode")
                    && !(savedReusable && "managed".equals(definition.get("workspaceMode")))) {
                throw new TaskDraftFailure("A protected task edit can only switch a reusable workspace to managed.");
            }
            reusable = savedReusable && !definition.containsKey("workspaceMode");
        } else {
            if (definition.containsKey("workspaceMode")) {
                throw new TaskDraftFailure("Use workspace.path for reuse, or omit workspace for managed mode.");
            }
            normalizeWorkspace(definition);
            reusable = definition.containsKey("workspace");
        }

        final var review =
                taskReview(target, definition, saved, rows, protectedEdit, reusable, unobservedProjectUnresolved);
        final var data = new LinkedHashMap<>(input);
        data.put("definition", definition);
        return confirmPreview(env, "tasks", revision, choice, target, data, review)
                .thenCompose(answer -> {
                    final var selection = answer.orElse("");
                    if (selection.startsWith("Confirm ")) {
                        return completedFuture(Optional.of(data));
                    }
                    switch (selection) {
                        case MANAGED_WORKSPACE -> {
                            if (protectedEdit) {
                                definition.put("workspaceMode", "managed");
                            } else {
                                definition.remove("workspace");
                            }
                        }
                        case ENABLE_INDEPENDENT -> definition.put("independentRuns", true);
                        case DISABLE_INDEPENDENT -> definition.put("independentRuns", false);
                        case REUSE_WORKSPACE -> {
                            return BestieTuiEditor.prompt(
                                            env, "Reusable workspace path (blank clears it; Esc returns to review): ")
                                    .thenCompose(path -> {
                                        path.ifPresent(value -> definition.put("workspace", Map.of("path", value)));
                                        return approveTask(
                                                env, revision, choice, target, data, rows, unobservedProjectUnresolved);
                                    });
                        }
                        default -> {
                            return completedFuture(Optional.empty());
                        }
                    }
                    return approveTask(env, revision, choice, target, data, rows, unobservedProjectUnresolved);
                });
    }

    private static void normalizeWorkspace(final Map<String, Object> definition) {
        final var workspace = definition.get("workspace");
        if (workspace == null || workspace instanceof Map<?, ?> fields && fields.isEmpty()) {
            definition.remove("workspace");
            return;
        }
        if (workspace instanceof Map<?, ?> fields && fields.size() == 1 && fields.containsKey("path")) {
            final var value = fields.get("path");
            if (value == null || value instanceof String path && path.isBlank()) {
                definition.remove("workspace");
                return;
            }
            if (value instanceof String path && !"<redacted>".equals(path)) {
                return;
            }
        }
        throw new TaskDraftFailure(
                "Set workspace.path to an explicit reusable path, or clear workspace" + " for managed mode.");
    }

    private static TaskReview taskReview(
            final String target,
            final Map<String, Object> definition,
            final Map<String, Object> saved,
            final List<BestieManagement.Row> rows,
            final boolean protectedEdit,
            final boolean reusable,
            final boolean unobservedProjectUnresolved) {
        final var selected = projectId(definition.get("project"));
        final var previous = projectId(saved.get("project"));
        final var previousUncertain = uncertainProject(saved);
        final var others = rows.stream().filter(row -> !target.equals(row.id())).toList();
        final var shared = selected == null
                ? List.<BestieManagement.Row>of()
                : others.stream()
                        .filter(row -> matchesProject(row.fields(), selected))
                        .toList();
        final var newlyShared = shared.stream()
                .filter(row -> previous == null || !matchesProject(row.fields(), previous))
                .toList();
        final var selectedUncertain = unobservedProjectUnresolved
                || (selected == null
                        ? (protectedEdit && previous == null && previousUncertain) || definition.get("project") != null
                        : rows.stream()
                                .anyMatch(row ->
                                        matchesProject(row.fields(), selected) && uncertainProject(row.fields())));
        final var invalidated = (selectedUncertain ? others : newlyShared)
                .stream()
                        .filter(row -> "reusable".equals(row.fields().get("workspaceMode")))
                        .filter(row -> Boolean.TRUE.equals(row.fields().get("independentRuns")))
                        .filter(row -> !selectedUncertain
                                || !previousUncertain
                                        && !savedReasons(row.fields()).contains("workspace"))
                        .toList();

        final var reasons = new LinkedHashSet<String>();
        if (protectedEdit) {
            reasons.addAll(savedReasons(saved));
            reasons.remove("workspace");
            // Opaque conflicts and git grants survive protected edits. Visible continuation can be cleared.
            if (saved.get("continuation") instanceof Map<?, ?> fields && !fields.containsValue("<redacted>")) {
                reasons.remove("continuation");
            }
        }
        if (reusable
                && (selected == null
                        || selectedUncertain
                        || !shared.isEmpty()
                        || others.stream().anyMatch(row -> uncertainProject(row.fields())))) {
            reasons.add("workspace");
        }
        if (definition.get("continuation") != null) {
            reasons.add("continuation");
        }
        if (nonEmptyList(definition.get("conflicts"))) {
            reasons.add("conflicts");
        }
        if (definition.get("restrictions") instanceof Map<?, ?> restrictions
                && nonEmptyList(restrictions.get("gitGrants"))) {
            reasons.add("restrictions.gitGrants");
        }
        final var optedIn = Boolean.TRUE.equals(definition.get("independentRuns"));
        final var notes = new ArrayList<String>();
        if (!newlyShared.isEmpty()) {
            notes.add("Warning: this assignment makes project " + selected + " shared with " + taskIds(newlyShared)
                    + " (including disabled tasks). Saving does not change those tasks.");
        }
        if (!invalidated.isEmpty()) {
            notes.add((selectedUncertain
                            ? "Cannot save: this unresolved assignment would invalidate independent runs (workspace) for "
                            : "Cannot save: this assignment would invalidate independent runs (workspace) for ")
                    + taskIds(invalidated) + ". Choose another resolved project, or separately edit the listed tasks"
                    + " to use managed workspaces or turn off independent runs, then reopen this draft.");
        }
        if (reusable || optedIn || !reasons.isEmpty()) {
            notes.add("Workspace: " + (reusable ? "reusable" : "managed") + ". Independent runs: "
                    + (optedIn ? "opted in" : "off") + "."
                    + (reasons.isEmpty()
                            ? ""
                            : " " + (optedIn ? "Cannot save with independent runs: " : "Ineligible: ")
                                    + String.join(", ", reasons) + "."));
        }
        if (reasons.contains("workspace")) {
            notes.add("A reusable workspace needs a resolved, single-task project for independent runs. Choose"
                    + " an unshared resolved project, use managed mode, or leave independent runs off.");
        }
        final var controls = new ArrayList<String>();
        if (invalidated.isEmpty()) {
            if (reusable) {
                controls.add(MANAGED_WORKSPACE);
            } else if (!protectedEdit) {
                controls.add(REUSE_WORKSPACE);
            }
            if (optedIn) {
                controls.add(DISABLE_INDEPENDENT);
            } else if (reasons.isEmpty()) {
                controls.add(ENABLE_INDEPENDENT);
            }
        }
        return new TaskReview(!invalidated.isEmpty() || optedIn && !reasons.isEmpty(), notes, controls);
    }

    private static String projectId(final Object value) {
        return value instanceof String id && ID.matcher(id).matches() ? id : null;
    }

    private static boolean uncertainProject(final Map<String, Object> fields) {
        return Boolean.TRUE.equals(fields.get("projectMembershipUncertain"));
    }

    private static boolean matchesProject(final Map<String, Object> fields, final String project) {
        return project.equals(fields.get("project"))
                || fields.get("projectAliases") instanceof List<?> aliases && aliases.contains(project);
    }

    private static boolean nonEmptyList(final Object value) {
        return value instanceof List<?> list && !list.isEmpty();
    }

    private static List<String> savedReasons(final Map<String, Object> fields) {
        return fields.get("independentRunsIneligibilityReasons") instanceof List<?> reasons
                ? reasons.stream()
                        .filter(String.class::isInstance)
                        .map(String.class::cast)
                        .toList()
                : List.of();
    }

    private static List<String> taskIds(final List<BestieManagement.Row> rows) {
        return rows.stream().map(BestieManagement.Row::id).sorted().toList();
    }

    private record TaskReview(boolean blocked, List<String> notes, List<String> controls) {
        private static final TaskReview NONE = new TaskReview(false, List.of(), List.of());
    }

    private static final class TaskDraftFailure extends IllegalArgumentException {
        private TaskDraftFailure(final String message) {
            super(message);
        }
    }

    private CompletionStage<Optional<String>> createSavedTask(
            final ShellEnv env, final AtomicReference<String> revision) {
        return BestieTuiEditor.prompt(env, "New saved task identity (Esc returns to automation): ")
                .thenCompose(answer -> {
                    if (answer.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    final var id = answer.get();
                    if (!ID.matcher(id).matches()) {
                        env.frontend().transcript("Invalid saved task identity. No task was created.");
                        return completedFuture(Optional.empty());
                    }
                    return savedTasks("").thenCompose(view -> {
                        if (!"available".equals(view.status())
                                || !view.actions().contains(BestieManagement.Action.SAVE)
                                || !revision.get().equals(view.revision())) {
                            throw new IllegalStateException(
                                    "Task definitions unavailable or automation draft is stale");
                        }
                        if (view.rows().stream().anyMatch(row -> id.equals(row.id()))) {
                            env.frontend()
                                    .transcript("That task identity is already defined or removed by the overlay."
                                            + " No task was overwritten.");
                            return completedFuture(Optional.empty());
                        }
                        final var choice = new Choice(id, view.revision(), BestieManagement.Action.SAVE);
                        return input(env, view, choice, id, revision).thenCompose(draft -> {
                            if (draft.isEmpty()) {
                                return completedFuture(Optional.empty());
                            }
                            // Nested owner-definition creation may have advanced the same draft's CAS fence.
                            final var expected = revision.get();
                            final var save = new Choice(id, expected, BestieManagement.Action.SAVE);
                            return approveInput(env, view, true, expected, save, id, draft.get())
                                    .thenCompose(approved -> {
                                        if (approved.isEmpty()) {
                                            return completedFuture(Optional.empty());
                                        }
                                        final var command = new BestieManagement.Command(
                                                "tasks",
                                                save.action(),
                                                id,
                                                expected,
                                                expected,
                                                UUID.randomUUID().toString(),
                                                true,
                                                approved.get());
                                        env.frontend().transcript("Request " + command.requestId());
                                        return CompletableFuture.supplyAsync(authenticate, executor)
                                                .thenComposeAsync(owner -> management.mutate(owner, command), executor)
                                                .thenApply(result -> {
                                                    if (!"applied".equals(result.status())
                                                            || !(result.data().get("revision")
                                                                    instanceof String saved)) {
                                                        throw new IllegalStateException(
                                                                "Saved task revision unavailable");
                                                    }
                                                    // Never rebase from a fresh read: it could include an unrelated
                                                    // edit.
                                                    revision.set(saved);
                                                    env.frontend()
                                                            .transcript("Saved task " + escape(id)
                                                                    + " separately. This did not run the task.");
                                                    return Optional.of(id);
                                                });
                                    });
                        });
                    });
                });
    }

    private CompletionStage<Optional<String>> createReference(
            final ShellEnv env, final String kind, final AtomicReference<String> revision) {
        final var definition = java.util.Arrays.stream(Definition.values())
                .filter(it -> kind.equals(it.key))
                .findFirst()
                .orElseThrow();
        // Move the draft's CAS fence only across our own confirmed write. Any unrelated revision stays stale.
        return configure(env, definition, revision.get())
                .thenApply(saved -> saved.map(record -> {
                    revision.set(record.revision());
                    env.frontend()
                            .transcript("Saved " + escape(definition.label) + " " + escape(record.id())
                                    + " separately. No work was activated.");
                    return record.id();
                }))
                .exceptionally(failure -> {
                    throw new NestedConfigurationFailure(failure);
                });
    }

    private static final class NestedConfigurationFailure extends RuntimeException {
        private NestedConfigurationFailure(final Throwable cause) {
            super(cause);
        }
    }

    private CompletionStage<BestieManagement.View> taskChoices(final String policy) {
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.read(owner, BestieTaskChoices.PAGE, policy), executor);
    }

    private CompletionStage<Optional<String>> confirmPreview(
            final ShellEnv env,
            final String page,
            final String revision,
            final Choice choice,
            final String target,
            final Map<String, Object> data,
            final TaskReview review) {
        final var preview = new StringBuilder("Exact proposed command (not yet applied)\nPage: ")
                .append(page)
                .append("\nAction: ")
                .append(choice.action().name())
                .append("\nTarget: ")
                .append(target.isEmpty() ? "complete settings overlay" : target)
                .append("\nConfiguration/observation revision: ")
                .append(revision)
                .append("\nTarget revision: ")
                .append(choice.revision())
                .append("\nInput: ")
                .append(mapper.toString(data));
        if (choice.action() == BestieManagement.Action.SAVE && page.equals("automations")) {
            preview.append('\n').append(new BestieTuiEditor(mapper).schedulePreview(target, choice.revision(), data));
        }
        if (choice.action() == BestieManagement.Action.SAVE && page.equals("settings")) {
            preview.append("\n"
                    + "Replaces the COMPLETE partial overlay; omitted overrides are reset. Redacted effective"
                    + " settings were not copied.");
        }
        if (choice.action() == BestieManagement.Action.DELETE || choice.action() == BestieManagement.Action.RESET) {
            if (page.equals("tasks") && choice.action() == BestieManagement.Action.DELETE) {
                preview.append(
                        "\nDeleting the task queues removal of settled runs, reports, inbox items and owned transcripts regardless of age. Protected data stays on hold.");
            }
            preview.append("\n"
                    + "DELETE hides this exact definition; RESET restores inheritance/removes its override."
                    + " Neither proves active work stopped.");
        }
        final var consequence =
                switch (choice.action()) {
                    case RUN -> "Admission is not execution or delivery. No audit guarantee is added by this action.";
                    case CANCEL -> "Cancellation does not prove remote effects stopped.";
                    case RECONCILE ->
                        "Requests release only if the controller verifies its prerequisites. Claim release does not establish what happened externally.";
                    case ACKNOWLEDGE_UNKNOWN_EFFECTS ->
                        "Check recovery and inspect the external system first. Prior effects may already have happened. A queued successor may start immediately and cause duplicate effects. Owner acknowledgment is not safety evidence and cannot override other recovery blockers.";
                    case RESUME ->
                        "Requests continuation of this recorded run, not a new task run. It does not prove execution started.";
                    case ACKNOWLEDGE -> "Marking an item read does not resolve attention or outcomes.";
                    case PURGE -> "Purge does not delete external copies.";
                    default -> "";
                };
        if (!consequence.isEmpty()) {
            preview.append('\n').append(consequence);
        }
        review.notes().forEach(note -> preview.append('\n').append(note));
        preview.append(
                choice.action().paid()
                        ? "\nPAID: this explicit action may call models/use tools; admission must still authorize it."
                        : choice.action() == BestieManagement.Action.SAVE
                                ? "\nNo paid model action or activation. SAVE does not RUN or activate a schedule."
                                        + " Existing runtime/session unchanged."
                                : "\nThis action does not request a paid model call.");
        final var pane = env.frontend() instanceof TuiUiContribution.ManagementFrontend frontend ? frontend : null;
        if (pane == null) {
            env.frontend().transcript(escape(preview.toString()));
        } else {
            pane.management(escape(preview.toString()));
        }
        final var question = (review.blocked() ? "Review blocked " : "Apply ")
                + choice.action().name() + " to "
                + escape(target.isEmpty() ? "complete settings overlay" : target)
                + " at configuration/observation revision " + escape(revision)
                + " and target revision " + escape(choice.revision())
                + (review.blocked()
                        ? ". Resolve the issues below before applying; cancel makes no changes. "
                        : "? Explicit confirmation required; cancel/No makes no changes. ")
                + (choice.action().paid() ? "This may call paid models/use tools. " : "No paid model call requested. ")
                + consequence
                + (review.notes().isEmpty() ? "" : " " + escape(String.join(" ", review.notes())));
        final CompletionStage<Optional<String>> confirmation;
        if (List.of("tasks", "automations", "settings").contains(page)
                && List.of(BestieManagement.Action.SAVE, BestieManagement.Action.DELETE, BestieManagement.Action.RESET)
                        .contains(choice.action())) {
            final var explicit = "Confirm " + choice.action().name() + " "
                    + escape(target.isEmpty() ? "complete settings overlay" : target)
                    + " at " + escape(revision) + " / " + escape(choice.revision());
            final var options = new ArrayList<String>();
            options.add("Cancel - no changes");
            if (!review.blocked()) {
                options.add(explicit);
            }
            options.addAll(review.controls());
            confirmation = env.io().pick(question, options).thenApply(answer -> answer.filter(options::contains));
        } else {
            confirmation = env.io()
                    .confirm(question)
                    .thenApply(confirmed -> confirmed ? Optional.of("Confirm action") : Optional.empty());
        }
        return confirmation.whenComplete((confirmed, failure) -> {
            if (pane != null) {
                pane.management(null);
            }
        });
    }

    private String paneText(final BestieManagement.View view, final String search) {
        if (view.page().equals("secrets")) {
            final var next =
                    switch (view.status()) {
                        case "locked" -> "Vault locked. Choose Unlock vault.";
                        case "available" -> "Vault unlocked. Choose Add secret.";
                        default -> "Vault unavailable. Refresh to check its status.";
                    };
            return render(view, search) + "\n" + next
                    + " Enter opens Refresh observation and actions. Esc returns without changes.\n";
        }
        return render(view, search, false)
                + "\n\n"
                + (view.page().equals("runs") && !view.rows().isEmpty()
                        ? "Select a log correlation ID to copy it, or use Alt+C for the last code block.\n\n"
                        : "")
                + "Enter opens Refresh observation / Search / navigation and explicit actions. Esc returns without"
                + " changes.\n";
    }

    private String label(final String page) {
        if (BestieManagement.Page.fromId(page) == BestieManagement.Page.CUSTOM_TOOLS) {
            return "Custom tools";
        }
        return Character.toUpperCase(page.charAt(0)) + page.substring(1);
    }

    private String pagePurpose(final BestieManagement.Page page) {
        return switch (page) {
            case TASKS -> "Edit reusable task definitions. Saving does not run a task.";
            case AUTOMATIONS -> "Configure when a task runs. Preview the schedule before saving.";
            case SETTINGS ->
                "Inspect effective settings or replace the complete override. Omitted overrides are reset.";
            case RUNS -> "Inspect recorded runs and their available controls.";
            case INBOX -> "Review delivered items. Acknowledging an item does not resolve its underlying issue.";
            case KNOWLEDGE -> "Review retained knowledge and choose what to remember or remove.";
            case REPORTS -> "Review published reports and open their separately paired viewers.";
            case DIAGNOSTICS ->
                "Load diagnostics by run ID, or Open Runs and choose Inspect diagnostics for a run. "
                        + "The optional filter searches only the loaded sanitized events.";
            case ACTIVITY -> "Review recent activity and freshness of observations.";
            case CUSTOM_TOOLS -> "Inspect the tools exposed by the selected execution policy.";
            case TASK_CHOICES -> "Inspect configured task references and restrictions.";
            case SECRETS -> "";
            case REPORT_USERS -> "Manage read-only report accounts in the web management UI.";
        };
    }

    private String actionLabel(final BestieManagement.View view, final Choice choice) {
        final var page = BestieManagement.Page.fromId(view.page());
        if (page != BestieManagement.Page.SECRETS) {
            final var target = choice.target().isEmpty() ? "" : " " + escape(choice.target());
            return switch (choice.action()) {
                case SAVE ->
                    switch (page) {
                        case TASKS -> target.isEmpty() ? "Save task by identity" : "Edit task" + target;
                        case AUTOMATIONS ->
                            target.isEmpty() ? "Save automation by identity" : "Edit automation" + target;
                        case SETTINGS -> "Replace settings override";
                        default -> "Save" + target;
                    };
                case RUN -> (page == BestieManagement.Page.AUTOMATIONS ? "Run automation" : "Run task") + target;
                case CANCEL -> "Cancel run" + target;
                case RESUME -> "Resume run" + target;
                case CHECK_RECOVERY -> "Check recovery for run" + target + " (generation " + choice.revision() + ")";
                case RECONCILE -> "Reconcile run" + target;
                case ACKNOWLEDGE_UNKNOWN_EFFECTS -> "Acknowledge unknown effects for run" + target;
                case RESET -> "Reset overrides" + target;
                case PREVIEW -> "Preview schedule" + target;
                case ACKNOWLEDGE -> "Mark as read" + target;
                case PURGE ->
                    (page == BestieManagement.Page.REPORTS ? "Privacy purge report" : "Purge controlled content")
                            + target;
                case REVOKE_SOURCE -> "Revoke source" + target;
                default -> {
                    final var name = choice.action().name().toLowerCase(Locale.ROOT);
                    yield Character.toUpperCase(name.charAt(0)) + name.substring(1) + target;
                }
            };
        }
        return switch (choice.action()) {
            case UNLOCK -> "Unlock vault";
            case LOCK -> "Lock vault";
            case SAVE -> choice.target().isEmpty() ? "Add secret" : "Replace value for " + escape(choice.target());
            case DELETE -> "Remove " + escape(choice.target());
            default -> choice.action().name();
        };
    }

    private String viewerUrl(final BestieManagement.Row row) {
        if (!"published".equals(row.fields().get("status"))
                || !(row.fields().get("expiresAt") instanceof Number expiry)
                || expiry.longValue() <= System.currentTimeMillis()
                || !(row.fields().get("location") instanceof Map<?, ?> location)
                || !"ready".equals(location.get("servingStatus"))
                || !(location.get("viewerUrl") instanceof String value)) {
            return null;
        }
        try {
            final var url = URI.create(value);
            return "http".equals(url.getScheme())
                            && Set.of("127.0.0.1", "[::1]", "::1", "localhost").contains(url.getHost())
                            && url.getPort() > 0
                            && url.getPort() <= 65535
                            && ("/reports/" + row.id()).equals(url.getRawPath())
                            && url.getRawUserInfo() == null
                            && url.getRawQuery() == null
                            && url.getRawFragment() == null
                    ? value
                    : null;
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
    }
    /** Neutralize ANSI/control bytes, HTML and markdown links, fences and formatting in untrusted metadata. */
    public static String escape(final String text) {
        final var out = new StringBuilder();
        text.codePoints().forEach(code -> {
            if (Character.isISOControl(code) || Character.getType(code) == Character.FORMAT) {
                out.append(' ');
            } else if ("&<>[]()!*_`#|:\\".indexOf(code) >= 0) {
                out.append("&#").append(code).append(';');
            } else {
                out.appendCodePoint(code);
            }
        });
        return out.toString();
    }

    private record Choice(String target, String revision, BestieManagement.Action action) {}

    private record Link(String page, String target) {}

    /** One sequential observer per visible Activity picker. Closure fences late delivery under the same
     * lock as pane publication; it cancels presentation only, never the observed work.
     */
    private final class ActivityMonitor implements AutoCloseable {
        private final ReentrantLock lock = new ReentrantLock();
        private final TuiUiContribution.ManagementFrontend pane;
        private final String target;
        private final String search;
        private BestieManagement.View last;
        private boolean closed;

        private ActivityMonitor(
                final TuiUiContribution.ManagementFrontend pane,
                final BestieManagement.View initial,
                final String target,
                final String search) {
            this.pane = pane;
            this.last = initial;
            this.target = target;
            this.search = search;
        }

        private void schedule() {
            long interval = 2000;
            for (final var row : last.rows()) {
                if (row.fields().get("refreshIntervalMillis") instanceof Number value
                        && value.longValue() >= 1000
                        && value.longValue() <= 60000) {
                    interval = value.longValue();
                }
            }
            BestieTuiContribution.this.schedule.accept(interval, this::refresh);
        }

        private void refresh() {
            lock.lock();
            try {
                if (closed) {
                    return;
                }
                CompletableFuture.supplyAsync(authenticate, executor)
                        .thenComposeAsync(owner -> management.read(owner, "activity", target), executor)
                        .whenComplete((current, failure) -> {
                            lock.lock();
                            try {
                                if (closed) {
                                    return;
                                }
                                if (failure == null) {
                                    last = current;
                                }
                                pane.management(paneText(last, search)
                                        + (failure == null
                                                ? ""
                                                : "\n\n"
                                                        + "Unavailable: retained observations are stale, not"
                                                        + " proof of idle or termination.\n"));
                                schedule();
                            } finally {
                                lock.unlock();
                            }
                        });
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                closed = true;
                pane.management(null);
            } finally {
                lock.unlock();
            }
        }
    }
}
