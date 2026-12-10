/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO.SecretForm;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.tui.TuiUiContribution.ManagementFrontend;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Separate write-only path: no generic JSON editor, preview, receipt rendering or replay state. */
public final class BestieTuiSecrets {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final String NAME_ERROR =
            "Start the name with a letter or underscore; use only letters, digits and underscores (up to 128 characters).";
    private final BestieManagement management;
    private final Supplier<BestieManagement.Owner> authenticate;
    private final Executor executor;
    private final BiConsumer<Long, Runnable> schedule;
    private final Function<BestieManagement.View, CompletionStage<ShellOutcome>> onUnlocked;

    public BestieTuiSecrets(
            final BestieManagement management,
            final Supplier<BestieManagement.Owner> authenticate,
            final Executor executor,
            final BiConsumer<Long, Runnable> schedule) {
        this(
                management,
                authenticate,
                executor,
                schedule,
                ignored -> CompletableFuture.completedStage(
                        ShellOutcome.status("Vault unlocked. Open Secrets to add a secret.")));
    }

    public BestieTuiSecrets(
            final BestieManagement management,
            final Supplier<BestieManagement.Owner> authenticate,
            final Executor executor,
            final BiConsumer<Long, Runnable> schedule,
            final Function<BestieManagement.View, CompletionStage<ShellOutcome>> onUnlocked) {
        this.management = management;
        this.authenticate = authenticate;
        this.executor = executor;
        this.schedule = schedule;
        this.onUnlocked = onUnlocked;
    }

    public CompletionStage<ShellOutcome> apply(
            final ShellEnv env,
            final BestieManagement.View view,
            final BestieManagement.Action action,
            final String target) {
        if ((action == BestieManagement.Action.SAVE
                        || action == BestieManagement.Action.DELETE
                        || action == BestieManagement.Action.UNLOCK)
                && !env.io().hiddenInputAvailable()) {
            return CompletableFuture.completedFuture(ShellOutcome.error(
                    "Hidden input unavailable in this frontend. No unlock or secret write was requested. Use"
                            + " the owner web Secrets page."));
        }
        if (action == BestieManagement.Action.SAVE && env.io().secretFormAvailable()) {
            return edit(env, view, target);
        }
        final CompletionStage<Optional<String>> name = action == BestieManagement.Action.SAVE && target.isEmpty()
                ? BestieTuiEditor.prompt(env, "New secret name - Enter to continue, Esc to cancel.")
                : CompletableFuture.completedFuture(Optional.of(target));
        return name.thenCompose(selected -> {
                    if (selected.isEmpty()) {
                        return CompletableFuture.completedFuture(
                                ShellOutcome.status("Secret entry cancelled. No value was saved."));
                    }
                    final var id = selected.get();
                    if ((action == BestieManagement.Action.SAVE || action == BestieManagement.Action.DELETE)
                            && !NAME.matcher(id).matches()) {
                        return CompletableFuture.completedFuture(ShellOutcome.error(NAME_ERROR));
                    }
                    final var row = view.rows().stream()
                            .filter(entry -> entry.id().equals(id))
                            .findFirst();
                    if (target.isEmpty() && row.isPresent() && action == BestieManagement.Action.SAVE) {
                        return CompletableFuture.completedFuture(
                                ShellOutcome.error("Select SAVE on the existing entry to confirm its exact revision."));
                    }
                    final var revision = row.map(BestieManagement.Row::revision).orElse(view.revision());
                    final var explicit = "Confirm " + action.name() + " " + BestieTuiContribution.escape(id)
                            + " at catalog " + BestieTuiContribution.escape(view.revision())
                            + " / entry " + BestieTuiContribution.escape(revision);
                    return env.io()
                            .pick(
                                    "Explicit owner secret operation; values are never previewed",
                                    List.of("Cancel", explicit))
                            .thenCompose(answer -> {
                                if (answer.filter(explicit::equals).isEmpty()) {
                                    return CompletableFuture.completedFuture(
                                            action == BestieManagement.Action.UNLOCK
                                                    ? ShellOutcome.status(
                                                            "Vault unlock cancelled. No secret was added.")
                                                    : ShellOutcome.none());
                                }
                                if (action == BestieManagement.Action.SAVE) {
                                    return readValue(env, target.isEmpty(), id).thenCompose(secret -> {
                                        if (secret.isEmpty()) {
                                            return CompletableFuture.completedFuture(
                                                    ShellOutcome.status("Secret entry cancelled. No value was saved."));
                                        }
                                        final var chars = secret.get();
                                        return write(env, view, id, revision, chars);
                                    });
                                }
                                return dispatch(env, view, action, id, revision, Map.of());
                            });
                })
                .exceptionally(failure ->
                        ShellOutcome.error("Secret operation not confirmed. Reload metadata; nothing was retried."));
    }

    private CompletionStage<Optional<char[]>> readValue(final ShellEnv env, final boolean adding, final String id) {
        final var pane = env.frontend() instanceof ManagementFrontend frontend ? frontend : null;
        if (pane != null) {
            pane.management("# Secrets / " + (adding ? "Add secret" : "Replace value")
                    + "\n\nName: " + BestieTuiContribution.escape(id)
                    + "\n\nValue: hidden input. Enter submits this change; Esc cancels.\n");
        }
        return env.io()
                .readHidden("Secret value (hidden; cancel leaves unchanged): ")
                .whenComplete((value, failure) -> {
                    if (pane != null) {
                        pane.management(null);
                    }
                });
    }

    private CompletionStage<ShellOutcome> edit(
            final ShellEnv env, final BestieManagement.View view, final String target) {
        final var adding = target.isEmpty();
        final var revision = adding
                ? Optional.of(view.revision())
                : view.rows().stream()
                        .filter(row -> row.id().equals(target) && row.actions().contains(BestieManagement.Action.SAVE))
                        .map(BestieManagement.Row::revision)
                        .findFirst();
        if (!"available".equals(view.status())
                || revision.isEmpty()
                || (adding && !view.actions().contains(BestieManagement.Action.SAVE))
                || (!adding && !NAME.matcher(target).matches())) {
            return CompletableFuture.completedStage(ShellOutcome.error("Secret action unavailable. Reload Secrets."));
        }
        final var label = adding ? "Add secret" : "Replace value";
        final var spec = new SecretForm(
                "Secrets / " + label,
                label,
                target,
                view.revision(),
                revision.orElseThrow(),
                name -> nameError(view, target, name));
        return env.io()
                .readSecretForm(spec)
                .thenCompose(answer -> {
                    if (answer.isEmpty()) {
                        return CompletableFuture.completedStage(ShellOutcome.none());
                    }
                    final var draft = answer.orElseThrow();
                    final var error = nameError(view, target, draft.name());
                    if (error.isPresent() || draft.value().length == 0) {
                        Arrays.fill(draft.value(), '\0');
                        return CompletableFuture.completedStage(ShellOutcome.error(error.orElse("Enter a new value.")));
                    }
                    return write(env, view, draft.name(), revision.orElseThrow(), draft.value(), label);
                })
                .exceptionally(failure -> unknown());
    }

    private Optional<String> nameError(final BestieManagement.View view, final String target, final String name) {
        if (!NAME.matcher(name).matches()) {
            return Optional.of(NAME_ERROR);
        }
        if (target.isEmpty() && view.rows().stream().anyMatch(row -> row.id().equals(name))) {
            return Optional.of("Name already exists. Choose Replace value on the existing entry.");
        }
        return !target.isEmpty() && !target.equals(name)
                ? Optional.of("The entry name cannot be changed.")
                : Optional.empty();
    }

    private CompletionStage<ShellOutcome> write(
            final ShellEnv env,
            final BestieManagement.View view,
            final String id,
            final String revision,
            final char[] chars) {
        return write(env, view, id, revision, chars, null);
    }

    private CompletionStage<ShellOutcome> write(
            final ShellEnv env,
            final BestieManagement.View view,
            final String id,
            final String revision,
            final char[] chars,
            final String label) {
        final Map<String, Object> input;
        try {
            input = Map.of("value", new String(chars));
        } finally {
            Arrays.fill(chars, '\0');
        }
        if (label != null) {
            context(env, "Submitting " + label + "...");
        }
        return dispatch(env, view, BestieManagement.Action.SAVE, id, revision, input);
    }

    private static void context(final ShellEnv env, final String status) {
        if (env.frontend() instanceof ManagementFrontend pane) {
            pane.management("# Secrets\n\n" + status + "\n");
        }
    }

    private static ShellOutcome.Error unknown() {
        return new ShellOutcome.Error(
                "Secret operation outcome unknown. Reload Secrets and inspect before submitting again. Nothing was retried.");
    }

    private CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.View view,
            final BestieManagement.Action action,
            final String target,
            final String revision,
            final Map<String, Object> input) {
        final var command = new BestieManagement.Command(
                "secrets",
                action,
                target,
                view.revision(),
                revision,
                UUID.randomUUID().toString(),
                true,
                input);
        return CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.mutate(owner, command), executor);
    }

    private CompletionStage<ShellOutcome> dispatch(
            final ShellEnv env,
            final BestieManagement.View view,
            final BestieManagement.Action action,
            final String target,
            final String revision,
            final Map<String, Object> input) {
        final var operation = action == BestieManagement.Action.UNLOCK
                        && view.rows().stream().anyMatch(row -> row.fields().get("challengeId") instanceof String)
                ? CompletableFuture.completedFuture(new BestieManagement.Result("unlock-pending", "", Map.of()))
                : mutate(view, action, target, revision, input).toCompletableFuture();
        if (action == BestieManagement.Action.LOCK) {
            return operation.thenApply(ignored -> ShellOutcome.status("Vault lock answered. Reload metadata."));
        }
        final var done = new CompletableFuture<ShellOutcome>();
        // Poll independently of the write: PERSIST can require a password while SAVE is still pending.
        poll(env, view, operation, action == BestieManagement.Action.UNLOCK, done, 0);
        return done;
    }

    private void poll(
            final ShellEnv env,
            final BestieManagement.View initial,
            final CompletableFuture<BestieManagement.Result> operation,
            final boolean unlocking,
            final CompletableFuture<ShellOutcome> done,
            final int attempts) {
        if (done.isDone()) {
            return;
        }
        CompletableFuture.supplyAsync(authenticate, executor)
                .thenComposeAsync(owner -> management.read(owner, "secrets", ""), executor)
                .whenComplete((view, failure) -> {
                    if (failure != null || attempts >= 100 || operation.isCompletedExceptionally()) {
                        mutate(initial, BestieManagement.Action.LOCK, "", initial.revision(), Map.of())
                                .whenComplete((ignored, lockFailure) -> done.complete(ShellOutcome.error(
                                        unlocking
                                                ? "Vault unlock could not be confirmed. Open Secrets to check its status."
                                                : unknown().message())));
                        return;
                    }
                    if (operation.isDone() && !unlocking) {
                        // Only fixed status labels may be shown; never echo a result message or data.
                        done.complete(
                                switch (operation.join().status()) {
                                    case "saved" ->
                                        ShellOutcome.status("Secret change saved. Reload Secrets to inspect metadata.");
                                    case "stale-revision" ->
                                        ShellOutcome.error(
                                                "Secrets changed. Reload and review before submitting again.");
                                    case "locked" -> ShellOutcome.error("Vault is locked. No change was saved.");
                                    case "answered" ->
                                        ShellOutcome.status(
                                                "Secret operation answered. Reload metadata; no values are returned.");
                                    default -> unknown();
                                });
                        return;
                    }
                    final var challenge = view.rows().stream()
                            .filter(row -> row.fields().get("challengeId") instanceof String)
                            .findFirst();
                    if (challenge.isPresent()) {
                        final var row = challenge.get();
                        final var challengeId = (String) row.fields().get("challengeId");
                        if (env.io().secretFormAvailable()) {
                            context(
                                    env,
                                    unlocking
                                            ? "Unlock vault: vault password required."
                                            : "Save secret: vault password required to persist the change.");
                        }
                        final CompletionStage<Optional<char[]>> hidden = CompletableFuture.completedFuture(true)
                                .thenCompose(ignored -> env.io().hiddenInputAvailable()
                                        ? env.io().readHidden("Vault password required (hidden; cancel aborts): ")
                                        : CompletableFuture.completedFuture(Optional.empty()));
                        hidden.handle((password, inputFailure) ->
                                        inputFailure == null ? password : Optional.<char[]>empty())
                                .thenCompose(password -> {
                                    final Map<String, Object> answer;
                                    if (password.isEmpty()) {
                                        answer = Map.of("challengeId", challengeId, "cancel", true);
                                    } else {
                                        final var chars = password.get();
                                        try {
                                            answer = Map.of("challengeId", challengeId, "password", new String(chars));
                                        } finally {
                                            Arrays.fill(chars, '\0');
                                        }
                                    }
                                    return mutate(view, BestieManagement.Action.UNLOCK, "", row.revision(), answer)
                                            .thenApply(ignored -> password.isEmpty());
                                })
                                .whenComplete((cancelled, answerFailure) -> {
                                    if (answerFailure != null || Boolean.TRUE.equals(cancelled)) {
                                        done.complete(ShellOutcome.status(
                                                "Vault input cancelled or unavailable. Reload metadata."));
                                    } else {
                                        schedule.accept(
                                                100L,
                                                () -> poll(env, initial, operation, unlocking, done, attempts + 1));
                                    }
                                });
                    } else if (operation.isDone() && unlocking && view.status().equals("available")) {
                        CompletableFuture.completedStage(view)
                                .thenCompose(onUnlocked)
                                .whenComplete((outcome, reopenFailure) -> {
                                    if (reopenFailure == null) {
                                        done.complete(outcome);
                                    } else {
                                        done.complete(
                                                ShellOutcome.error("Vault unlocked, but Secrets could not be opened."));
                                    }
                                });
                    } else {
                        schedule.accept(100L, () -> poll(env, initial, operation, unlocking, done, attempts + 1));
                    }
                });
    }
}
