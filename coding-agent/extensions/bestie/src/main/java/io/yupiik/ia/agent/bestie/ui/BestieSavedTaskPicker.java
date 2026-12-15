/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.core.shell.ShellIO;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** Advisory reference selection, not task admission. Only the exact identity is copied. */
record BestieSavedTaskPicker(
        Supplier<CompletionStage<BestieManagement.View>> choices, Supplier<CompletionStage<Optional<String>>> create) {
    static final Object KEEP_REFERENCE = new Object();
    private static final String MANUAL = "Enter exact task identity manually";
    private static final String CREATE = "Create saved task";

    CompletionStage<Optional<Object>> edit(final ShellIO io, final Object current) {
        return choices.get().exceptionally(failure -> null).thenCompose(view -> {
            final var available = view != null && "available".equals(view.status());
            final var options = new ArrayList<String>();
            options.add(MANUAL);
            if (available && view.actions().contains(BestieManagement.Action.SAVE)) {
                options.add(CREATE);
            }
            if (available) {
                view.rows().stream()
                        .filter(row -> !"removed-by-overlay".equals(row.fields().get("status")))
                        .map(BestieManagement.Row::id)
                        .distinct()
                        .sorted()
                        .forEach(options::add);
            }
            return io.pick(
                            "Saved tasks (type to filter; " + (available ? "advisory" : "choices unavailable")
                                    + "; current=" + BestieTuiContribution.escape(String.valueOf(current))
                                    + "; Esc discards draft)",
                            options,
                            12)
                    .thenCompose(selected -> {
                        if (selected.isEmpty()) {
                            return completedFuture(Optional.empty());
                        }
                        final var label = selected.get();
                        if (!options.contains(label)) {
                            throw new IllegalArgumentException("Invalid saved task selection");
                        }
                        return switch (label) {
                            case MANUAL ->
                                io.readLine("Exact task identity (literal; Esc discards draft): ")
                                        .thenApply(answer -> answer.map(text -> (Object) text));
                            case CREATE ->
                                create.get()
                                        .thenApply(result -> Optional.of(
                                                result.<Object>map(id -> id).orElse(KEEP_REFERENCE)));
                            default -> completedFuture(Optional.of(label));
                        };
                    });
        });
    }
}
