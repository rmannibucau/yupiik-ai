/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.tui.TuiUiContribution;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One contribution replaces the old Activity-only contribution; all interaction uses asynchronous ShellIO. */
public final class BestieTuiContribution implements TuiUiContribution {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private final BestieManagement management;
    private final Supplier<BestieManagement.Owner> authenticate;
    private final Executor executor;
    private final JsonMapper mapper;
    private final BiConsumer<Long, Runnable> schedule;

    /** authenticate must revalidate local instance ownership/capabilities on each read and mutation. */
    public BestieTuiContribution(
            final BestieManagement management,
            final Supplier<BestieManagement.Owner> authenticate,
            final Executor executor,
            final JsonMapper mapper,
            final BiConsumer<Long, Runnable> schedule) {
        this.mapper = mapper;
        this.management = management;
        this.authenticate = authenticate;
        this.executor = executor;
        this.schedule = schedule;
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
        return BestieManagement.PAGES.stream()
                .map(page -> new Page(page, label(page), env -> open(env, page)))
                .toList();
    }

    private CompletionStage<ShellOutcome> open(final ShellEnv env, final String page) {
        final CompletionStage<java.util.Optional<String>> target =
                page.equals("diagnostics") || page.equals("custom-tools")
                        ? env.io()
                                .readLine(
                                        page.equals("custom-tools")
                                                ? "Execution policy identity (empty cancels): "
                                                : "Run identity (empty cancels): ")
                        : completedFuture(java.util.Optional.of(""));
        return target.thenCompose(selected -> {
                    if (selected.isEmpty()
                            || page.equals("diagnostics") && selected.get().isBlank()) {
                        return completedFuture(ShellOutcome.none());
                    }
                    return CompletableFuture.supplyAsync(authenticate, executor)
                            .thenComposeAsync(owner -> management.read(owner, page, selected.get()), executor)
                            .thenCompose(view -> show(env, view, selected.get(), ""));
                })
                .exceptionally(failure -> ShellOutcome.error(
                        "Management unavailable or command status unknown. Reload and inspect receipts before"
                                + " a new action; nothing was automatically retried."));
    }

    private CompletionStage<ShellOutcome> inspect(final ShellEnv env, final String page, final String target) {
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.read(owner, page, target), executor)
                .thenCompose(view -> show(env, view, target, ""));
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
        for (final var row : view.rows()) {
            final var fields = exact || !query.isEmpty() ? mapper.toString(row.fields()) : "";
            if (!query.isEmpty()
                    && !(row.id() + row.title() + fields)
                            .toLowerCase(Locale.ROOT)
                            .contains(query)) {
                continue;
            }
            shown++;
            text.append("## ")
                    .append(escape(row.title()))
                    .append("\n\n")
                    .append(escape(row.id()))
                    .append(" (revision ")
                    .append(escape(row.revision()))
                    .append(")\n\n");
            if (exact) {
                text.append(escape(fields)).append("\n\n");
            } else {
                appendSummary(text, page, row.fields());
            }
        }
        if (shown == 0 && !exact) {
            text.append(view.rows().isEmpty() ? "No records in this observation.\n\n" : "No matching records.\n\n");
        }
        return text.toString();
    }

    private void appendSummary(
            final StringBuilder text, final BestieManagement.Page page, final Map<String, Object> fields) {
        final var labels =
                switch (page) {
                    case ACTIVITY -> List.of("sampledAt", "runRecordsStatus", "storageStatus");
                    case TASKS -> List.of("status", "mode", "agent", "executionPolicy");
                    case AUTOMATIONS -> List.of("status", "enabled", "task");
                    case RUNS -> List.of("status", "taskId", "generation", "cancelRequested");
                    case INBOX -> List.of("kind", "unread", "needsAttention", "taskId", "runId");
                    case REPORTS -> List.of("status", "taskId", "runId");
                    case DIAGNOSTICS -> List.of("status", "runId", "generation");
                    case KNOWLEDGE -> List.of("kind", "scope", "status");
                    case CUSTOM_TOOLS -> List.of("description", "enabled", "readonly");
                    case SETTINGS, SECRETS -> List.<String>of();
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
        final var legacyUnlock = justUnlocked && !nativeSecrets;
        if (pane == null) {
            env.frontend().transcript(render(view, search));
        } else {
            pane.management(legacyUnlock ? render(view, search) : paneText(view, search));
        }
        final var choices = new ArrayList<Choice>();
        view.actions().forEach(action -> choices.add(new Choice("", view.revision(), action)));
        view.rows()
                .forEach(row ->
                        row.actions().forEach(action -> choices.add(new Choice(row.id(), row.revision(), action))));
        final var labels = new ArrayList<>(choices.stream()
                .map(choice -> actionLabel(view, choice)
                        + (choice.action().paid() ? " [PAID - explicit consent]" : "")
                        + (choice.action().destructive() ? " [changes/deletes data]" : ""))
                .toList());
        labels.add("Refresh observation (model-free)");
        labels.add("Search this bounded projection");
        labels.add("Inspect exact record identity");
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
                                        : inspect(env, view.page(), observedTarget));
                    }
                    final var index = labels.indexOf(selection.get());
                    if (index < 0) {
                        return completedFuture(ShellOutcome.error("Invalid action selection"));
                    }
                    final var navigation = index - choices.size();
                    if (navigation == 0) {
                        return inspect(env, view.page(), observedTarget);
                    }
                    if (navigation == 1) {
                        return env.io()
                                .readLine("Search (empty shows all): ")
                                .thenCompose(query -> query.map(value -> show(env, view, observedTarget, value))
                                        .orElseGet(() -> completedFuture(ShellOutcome.none())));
                    }
                    if (navigation == 2) {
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
                                return input(env, view, boundChoice, target.get())
                                        .thenCompose(input -> {
                                            if (input.isEmpty()) {
                                                return completedFuture(ShellOutcome.none());
                                            }
                                            final var data = parse(mapper, mapper.toString(input.get()));
                                            return confirmPreview(env, view, boundChoice, target.get(), data)
                                                    .thenCompose(consent -> {
                                                        if (!consent) {
                                                            return completedFuture(ShellOutcome.none());
                                                        }
                                                        final var command = new BestieManagement.Command(
                                                                view.page(),
                                                                choice.action(),
                                                                target.get(),
                                                                view.revision(),
                                                                boundChoice.revision(),
                                                                UUID.randomUUID()
                                                                        .toString(),
                                                                true,
                                                                data);
                                                        // Make the identity inspectable even if authority revalidation
                                                        // or the response fails after a durable commit.
                                                        env.frontend().transcript("Request " + command.requestId());
                                                        return CompletableFuture.supplyAsync(authenticate, executor)
                                                                .thenComposeAsync(
                                                                        owner -> management.mutate(owner, command),
                                                                        executor)
                                                                .thenApply(result -> ShellOutcome.status(
                                                                        escape("Request " + command.requestId() + "\n"
                                                                                + result.status() + ": "
                                                                                + result.message()
                                                                                + "\n"
                                                                                + mapper.toString(result.data()))))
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

    private CompletionStage<java.util.Optional<Map<String, Object>>> input(
            final ShellEnv env, final BestieManagement.View view, final Choice choice, final String target) {
        if (choice.action() == BestieManagement.Action.SAVE
                && List.of("tasks", "automations", "settings").contains(view.page())) {
            final var existing = view.rows().stream()
                    .filter(row -> row.id().equals(target))
                    .findFirst()
                    .map(BestieManagement.Row::fields)
                    .orElse(Map.of());
            return new BestieTuiEditor(mapper)
                    .edit(
                            env,
                            view.page(),
                            existing,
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
                                            executor));
        }
        return choice.action().input()
                ? env.io()
                        .readLine("Explicit JSON input (RUN: values; Esc cancels): ")
                        .thenApply(value -> value.map(text -> parse(mapper, text)))
                : completedFuture(java.util.Optional.of(Map.of()));
    }

    private CompletionStage<Boolean> confirmPreview(
            final ShellEnv env,
            final BestieManagement.View view,
            final Choice choice,
            final String target,
            final Map<String, Object> data) {
        final var preview = new StringBuilder("Exact proposed command (not yet applied)\nPage: ")
                .append(view.page())
                .append("\nAction: ")
                .append(choice.action().name())
                .append("\nTarget: ")
                .append(target.isEmpty() ? "complete settings overlay" : target)
                .append("\nConfiguration/observation revision: ")
                .append(view.revision())
                .append("\nTarget revision: ")
                .append(choice.revision())
                .append("\nInput: ")
                .append(mapper.toString(data));
        if (choice.action() == BestieManagement.Action.SAVE && view.page().equals("automations")) {
            preview.append('\n').append(new BestieTuiEditor(mapper).schedulePreview(target, choice.revision(), data));
        }
        if (choice.action() == BestieManagement.Action.SAVE && view.page().equals("settings")) {
            preview.append("\n"
                    + "Replaces the COMPLETE partial overlay; omitted overrides are reset. Redacted effective"
                    + " settings were not copied.");
        }
        if (choice.action() == BestieManagement.Action.DELETE || choice.action() == BestieManagement.Action.RESET) {
            preview.append("\n"
                    + "DELETE hides this exact definition; RESET restores inheritance/removes its override."
                    + " Neither proves active work stopped.");
        }
        preview.append(
                choice.action().paid()
                        ? "\nPAID: this explicit action may call models/use tools; admission must still authorize it."
                        : "\n"
                                + "No paid model action or activation. SAVE does not RUN or activate a schedule."
                                + " Existing runtime/session unchanged.");
        final var pane = env.frontend() instanceof TuiUiContribution.ManagementFrontend frontend ? frontend : null;
        if (pane == null) {
            env.frontend().transcript(escape(preview.toString()));
        } else {
            pane.management(escape(preview.toString()));
        }
        final var question = "Apply " + choice.action().name() + " to "
                + escape(target.isEmpty() ? "complete settings overlay" : target)
                + " at configuration/observation revision " + escape(view.revision())
                + " and target revision " + escape(choice.revision())
                + "? Explicit confirmation required; cancel/No makes no changes. "
                + (choice.action().paid() ? "This may call paid models/use tools. " : "No paid action or activation. ")
                + "Cancellation/acknowledgment never proves remote effects stopped; purge excludes external copies.";
        final CompletionStage<Boolean> confirmation;
        if (List.of("tasks", "automations", "settings").contains(view.page())
                && List.of(BestieManagement.Action.SAVE, BestieManagement.Action.DELETE, BestieManagement.Action.RESET)
                        .contains(choice.action())) {
            final var explicit = "Confirm " + choice.action().name() + " "
                    + escape(target.isEmpty() ? "complete settings overlay" : target)
                    + " at " + escape(view.revision()) + " / " + escape(choice.revision());
            confirmation = env.io()
                    .pick(question, List.of("Cancel - no changes", explicit))
                    .thenApply(answer -> answer.filter(explicit::equals).isPresent());
        } else {
            confirmation = env.io().confirm(question);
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
            case DIAGNOSTICS -> "Inspect the diagnostic evidence recorded for a run.";
            case ACTIVITY -> "Review recent activity and freshness of observations.";
            case CUSTOM_TOOLS -> "Inspect the tools exposed by the selected execution policy.";
            case SECRETS -> "";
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
                case RESET -> "Reset overrides" + target;
                case PREVIEW -> "Preview schedule" + target;
                case ACKNOWLEDGE -> "Acknowledge item" + target;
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
                            && Set.of("127.0.0.1", "[::1]", "::1").contains(url.getHost())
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
